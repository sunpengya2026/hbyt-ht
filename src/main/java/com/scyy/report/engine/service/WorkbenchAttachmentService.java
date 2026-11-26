package com.scyy.report.engine.service;

import com.scyy.report.engine.model.WorkbenchAttachment;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 工作台附件服务。
 *
 * <p>约定：BSFLAG = '0' 为有效数据，删除统一走逻辑删除（置 '1'）。
 *
 * <p><b>2026-11-17 存储改造（重要）</b>：附件从此<b>和文档一样的存法</b> ——
 * 先传文档中心，{@code COMM_WB_ATTACHMENT.FILE_PATH} 存文档中心的 fileId
 * （形如 {@code ZB_xxx}），下载时再按 fileId 从文档中心取回。
 *
 * <p>改造原因：旧实现直接把文件 {@code transferTo} 到
 * {@code user.dir/data/attachments/{wbWellId}/} 并把<b>绝对路径</b>写进库。
 * 线上容器里 {@code user.dir=/home/app}，而 {@code /home/app/data} 不是持久化卷
 * —— 重新部署或容器重启后文件全部消失，库里的路径却还在，
 * 于是「列表能看到附件、点下载全部 500」，一次性丢了 31 条附件。
 *
 * <p>降级策略：只有本机/联调环境（{@code LOCAL_DEBUG=1}，且非生产 profile）
 * 连不上文档中心时才落本地；生产环境<b>一律拒绝</b>落本地，
 * 上传直接失败让用户重试（护栏见 {@link DocCenterService#isProductionEnv()}）。
 */
@Slf4j
@Service
public class WorkbenchAttachmentService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 文档中心客户端；附件与文档走同一套存储，口径统一 */
    @Autowired
    private DocCenterService docCenterService;

    private final RowMapper<WorkbenchAttachment> rowMapper = new RowMapper<WorkbenchAttachment>() {
        @Override
        public WorkbenchAttachment mapRow(ResultSet rs, int rowNum) throws SQLException {
            WorkbenchAttachment a = new WorkbenchAttachment();
            a.setAttachmentId(rs.getString("ATTACHMENT_ID"));
            a.setWbWellId(rs.getString("WB_WELL_ID"));
            a.setAttachmentType(rs.getString("ATTACHMENT_TYPE"));
            a.setFileName(rs.getString("FILE_NAME"));
            a.setFileSize(rs.getLong("FILE_SIZE"));
            a.setFilePath(rs.getString("FILE_PATH"));
            a.setUploadTime(rs.getTimestamp("UPLOAD_TIME"));
            a.setBsflag(rs.getString("BSFLAG"));
            a.setCreateUser(rs.getString("CREATE_USER"));
            a.setCreateDate(rs.getTimestamp("CREATE_DATE"));
            a.setUpdateUser(rs.getString("UPDATE_USER"));
            a.setUpdateDate(rs.getTimestamp("UPDATE_DATE"));
            a.setRemark(rs.getString("REMARK"));
            return a;
        }
    };

    /**
     * 上传附件：保存到文档中心，写入数据库元数据。
     *
     * <p>{@code FILE_PATH} 列存的是文档中心 fileId（{@code ZB_xxx}）。
     * 列名沿用 {@code FILE_PATH} 是为了不动表结构和平台侧读取逻辑 ——
     * 平台本就用「值是否以 {@code ZB_} 开头」来判断文件在哪
     * （见 {@code WellDocumentService.saveFileIndex} 注释）。
     *
     * @param file           上传的文件
     * @param wbWellId       关联工作台井号
     * @param attachmentType 附件类型
     * @param userId         用户标识
     * @return 已持久化的附件记录
     */
    @Transactional
    public WorkbenchAttachment upload(MultipartFile file, String wbWellId,
                                      String attachmentType, String userId) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件不能为空");
        }
        if (blank(wbWellId)) {
            throw new IllegalArgumentException("井号 ID 不能为空");
        }

        String uid = normUser(userId);
        String attachmentId = genId("A");
        String originalName = file.getOriginalFilename();
        if (blank(originalName)) originalName = "unknown";
        String contentType = file.getContentType();
        if (blank(contentType) || contentType.startsWith("application/octet-stream")) {
            contentType = guessContentType(originalName);
        }
        long fileSize = file.getSize();

        // 1) 先传文档中心 —— 失败则整体失败，不产生「库里有记录、文件却没有」的脏数据
        String storeRef;
        try (java.io.InputStream in = file.getInputStream()) {
            DocCenterService.UploadResult up =
                    docCenterService.uploadWithFallback(originalName, in, fileSize, contentType);
            storeRef = up.getFileId();
            if (!up.isRemote()) {
                // 仅本机/联调会出现：文档中心不可达且允许降级
                log.warn("文档中心不可达，附件落本地存储（重启会丢失，仅限联调）：{} → {}",
                        originalName, storeRef);
            }
        } catch (Exception e) {
            log.error("上传附件到文档中心失败：fileName={}, wbWellId={}", originalName, wbWellId, e);
            String hint = DocCenterService.isUnreachable(e)
                    ? "文档中心连接不可用，附件未保存成功，请稍后重新上传；若持续失败请联系运维"
                    : "文档中心拒绝该请求（非网络问题），附件未保存成功，请检查鉴权配置或联系运维";
            throw new IllegalStateException(
                    "上传附件失败：" + DocCenterService.rootMessage(e) + "。" + hint, e);
        }

        // 2) 落库；失败则补偿删除文档中心文件，避免孤儿
        Timestamp now = new Timestamp(System.currentTimeMillis());
        try {
            String sql = "INSERT INTO COMM_WB_ATTACHMENT " +
                    "(ATTACHMENT_ID, WB_WELL_ID, ATTACHMENT_TYPE, FILE_NAME, FILE_SIZE, FILE_PATH, " +
                    " UPLOAD_TIME, BSFLAG, CREATE_USER, CREATE_DATE) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, '0', ?, ?)";
            jdbcTemplate.update(sql, attachmentId, wbWellId, blankToNull(attachmentType),
                    originalName, fileSize, storeRef, now, uid, now);
        } catch (Exception e) {
            log.error("附件落库失败，补偿删除文档中心文件：{}", storeRef, e);
            try {
                docCenterService.delete(storeRef);
            } catch (Exception ignore) {
                log.warn("补偿删除文档中心附件失败，需人工清理：{}", storeRef);
            }
            throw e;
        }

        log.info("上传工作台附件: {} ({}, {} bytes) → storeRef={}", originalName, attachmentType, fileSize, storeRef);

        WorkbenchAttachment result = new WorkbenchAttachment();
        result.setAttachmentId(attachmentId);
        result.setWbWellId(wbWellId);
        result.setAttachmentType(attachmentType);
        result.setFileName(originalName);
        result.setFileSize(fileSize);
        result.setFilePath(storeRef);
        result.setUploadTime(now);
        result.setBsflag("0");
        result.setCreateUser(uid);
        result.setCreateDate(now);
        return result;
    }

    /**
     * 查询井号下的有效附件列表（按上传时间倒序）。
     */
    public List<WorkbenchAttachment> listByWell(String wbWellId) {
        if (blank(wbWellId)) return new ArrayList<>();
        String sql = "SELECT * FROM COMM_WB_ATTACHMENT WHERE WB_WELL_ID = ? AND BSFLAG = '0' " +
                "ORDER BY UPLOAD_TIME DESC";
        try {
            return jdbcTemplate.query(sql, rowMapper, wbWellId);
        } catch (Exception e) {
            log.error("查询井号附件列表失败: {}", e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    /**
     * 删除附件：逻辑删除 + 尝试删除物理文件。
     */
    @Transactional
    public void delete(String attachmentId) {
        if (blank(attachmentId)) {
            throw new IllegalArgumentException("附件 ID 不能为空");
        }

        // 先查路径
        String findSql = "SELECT FILE_PATH FROM COMM_WB_ATTACHMENT WHERE ATTACHMENT_ID = ? AND BSFLAG = '0'";
        List<String> paths = jdbcTemplate.queryForList(findSql, String.class, attachmentId);
        if (paths.isEmpty()) {
            throw new IllegalArgumentException("附件不存在或已删除");
        }

        String sql = "UPDATE COMM_WB_ATTACHMENT SET BSFLAG = '1', UPDATE_DATE = ? WHERE ATTACHMENT_ID = ?";
        jdbcTemplate.update(sql, new Timestamp(System.currentTimeMillis()), attachmentId);

        // 删除文档中心文件（失败不抛异常，只记日志）
        for (String path : paths) {
            if (!blank(path)) {
                try {
                    docCenterService.delete(path);
                    log.info("删除附件存储对象: {}", path);
                } catch (Exception e) {
                    log.warn("删除附件存储对象失败: {}（原因：{}）", path, e.getMessage());
                }
            }
        }
    }

    /**
     * 下载附件：从文档中心按 fileId 取回字节。
     *
     * <p>兼容历史数据：改造前入库的是绝对磁盘路径
     * （{@code /home/app/data/attachments/...} 或 {@code D:\...}），
     * 这些文件在线上早已随容器重建丢失。这里仍会尝试本地兜底，
     * 能救回一条是一条；救不回来就明确报「文件已丢失，请重新上传」，
     * 而不是抛一个用户看不懂的空 500。
     */
    public byte[] download(String attachmentId) {
        if (blank(attachmentId)) {
            throw new IllegalArgumentException("附件 ID 不能为空");
        }
        String sql = "SELECT FILE_PATH, FILE_NAME FROM COMM_WB_ATTACHMENT " +
                "WHERE ATTACHMENT_ID = ? AND BSFLAG = '0'";
        List<java.util.Map<String, Object>> list = jdbcTemplate.queryForList(sql, attachmentId);
        if (list.isEmpty()) {
            throw new IllegalArgumentException("附件不存在或已删除");
        }
        Object rawPath = list.get(0).get("FILE_PATH");
        Object rawName = list.get(0).get("FILE_NAME");
        String path = rawPath == null ? "" : String.valueOf(rawPath);
        String fileName = rawName == null ? "" : String.valueOf(rawName);

        // 1) 新数据：FILE_PATH 是文档中心 fileId（ZB_xxx 等），直接取回
        if (isDocCenterRef(path)) {
            try {
                DocCenterService.DownloadedFile f = docCenterService.download(path);
                byte[] bytes = f.getContent();
                if (bytes != null && bytes.length > 0) {
                    return bytes;
                }
                log.warn("文档中心返回空内容，转本地兜底：attachmentId={}, fileId={}", attachmentId, path);
            } catch (Exception e) {
                log.warn("文档中心取附件失败，转本地兜底：attachmentId={}, fileId={}，原因={}",
                        attachmentId, path, e.getMessage());
            }
        }

        // 2) 历史数据 / 兜底：磁盘路径
        Path p = resolveExisting(blank(path) ? null : Paths.get(path));
        if (p != null) {
            try {
                return Files.readAllBytes(p);
            } catch (IOException e) {
                log.warn("读取本地附件失败：{}", p, e);
            }
        }

        // 3) 最后再试一次「本地存储目录里按原文件名找」（历史降级上传的文件）
        if (!blank(fileName)) {
            try {
                DocCenterService.DownloadedFile f = docCenterService.downloadLocalByName(fileName);
                byte[] bytes = f == null ? null : f.getContent();
                if (bytes != null && bytes.length > 0) {
                    log.info("本地存储命中历史附件：{}", fileName);
                    return bytes;
                }
            } catch (Exception e) {
                log.debug("本地存储也未命中：{}", fileName);
            }
        }

        // ★ 审计 L-05：原实现把 path（DB 里的绝对路径）拼进异常消息回显给前端，
        //   泄漏服务器目录结构。改为只回附件标识，路径仅进日志。
        log.warn("附件文件已丢失，存储标识: {}", path);
        throw new RuntimeException("附件文件已丢失，请重新上传");
    }

    /**
     * 定位实际存在的附件文件。
     *
     * <p>兼容历史遗留：早期版本把附件存在 {@code target/attachments/} 下，而 {@code mvn clean}
     * 会清空 target。这里在磁盘路径不存在时，按「井号目录 + 文件名」去 {@code data/attachments/}
     * 下再找一次。
     *
     * @param dbPath 数据库里记录的绝对路径
     * @return 真实存在的路径，找不到返回 null
     */
    private Path resolveExisting(Path dbPath) {
        if (dbPath != null && Files.exists(dbPath)) {
            return dbPath;
        }
        if (dbPath == null || dbPath.getFileName() == null) return null;
        Path parent = dbPath.getParent();
        if (parent == null || parent.getFileName() == null) return null;
        // 期望结构：.../attachments/{wbWellId}/{fileName}
        String wellDirName = parent.getFileName().toString();
        String fileName = dbPath.getFileName().toString();
        String baseDir = System.getProperty("user.dir");
        Path candidate = Paths.get(baseDir, "data", "attachments", wellDirName, fileName);
        return Files.exists(candidate) ? candidate : null;
    }

    /**
     * 获取附件文件名（用于下载时设置 Content-Disposition）。
     */
    public String getFileName(String attachmentId) {
        String sql = "SELECT FILE_NAME FROM COMM_WB_ATTACHMENT WHERE ATTACHMENT_ID = ? AND BSFLAG = '0'";
        List<String> list = jdbcTemplate.queryForList(sql, String.class, attachmentId);
        return list.isEmpty() ? "attachment" : list.get(0);
    }

    /**
     * 按类型查询最新上传的附件。
     */
    public WorkbenchAttachment findByType(String wbWellId, String attachmentType) {
        if (blank(wbWellId) || blank(attachmentType)) return null;
        String sql = "SELECT * FROM COMM_WB_ATTACHMENT WHERE WB_WELL_ID = ? AND ATTACHMENT_TYPE = ? " +
                "AND BSFLAG = '0' ORDER BY UPLOAD_TIME DESC FETCH FIRST 1 ROWS ONLY";
        try {
            List<WorkbenchAttachment> list = jdbcTemplate.query(sql, rowMapper, wbWellId, attachmentType);
            return list.isEmpty() ? null : list.get(0);
        } catch (Exception e) {
            log.error("按类型查询附件失败: {}", e.getMessage(), e);
            return null;
        }
    }

    /* ------------------------- 内部工具 ------------------------- */

    /**
     * 判断 {@code COMM_WB_ATTACHMENT.FILE_PATH} 的值是不是文档中心标识。
     *
     * <p>口径与平台侧一致：{@code ZB_} 开头 = 文档中心可寻址 ID。
     * 不含路径分隔符也算（新上传的 32 位 hex fileId 同样走文档中心）。
     * 历史数据里的 {@code /home/app/data/...} 或 {@code D:\...} 会被判为「不是」，
     * 从而走磁盘兜底分支。
     */
    static boolean isDocCenterRef(String v) {
        if (blank(v)) {
            return false;
        }
        String s = v.trim();
        if (s.startsWith("ZB_")) {
            return true;
        }
        // 含路径分隔符 / 盘符的一律当磁盘路径
        return !(s.contains("/") || s.contains("\\") || s.matches("^[A-Za-z]:.*"));
    }

    /** 按扩展名猜 Content-Type（浏览器常把 MIME 报成 octet-stream） */
    private static String guessContentType(String fileName) {
        String lower = fileName == null ? "" : fileName.toLowerCase();
        if (lower.endsWith(".doc")) return "application/msword";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".xls")) return "application/vnd.ms-excel";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".zip")) return "application/zip";
        if (lower.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    private static String genId(String prefix) {
        return prefix + "_" + Long.toString(System.currentTimeMillis(), 36)
                + "_" + Long.toString(Math.abs(new Random().nextLong()), 36).substring(0, 6);
    }

    private static String normUser(String userId) {
        return blank(userId) ? "default" : userId.trim();
    }

    private static boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String blankToNull(String s) {
        return blank(s) ? null : s.trim();
    }
}
