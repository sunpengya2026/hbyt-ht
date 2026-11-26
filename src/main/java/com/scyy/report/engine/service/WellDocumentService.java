package com.scyy.report.engine.service;

import com.scyy.report.engine.config.DocCenterProperties;
import com.scyy.report.engine.model.WbWellDoc;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 工作台井文档服务。
 *
 * <p>一次上传要落两处：
 * <ol>
 *   <li>文件本体 → 文档中心，拿到 fileId，写入 {@code COMM_FILE_INDEX}（与平台文件索引表对齐，
 *       其它系统按 FILE_ID 即可下载同一份文件）；</li>
 *   <li>业务归属 → {@code COMM_WB_WELL_DOC}，记录它属于哪个井号、什么类型的文档。</li>
 * </ol>
 *
 * <p>上传失败的组合（文档中心成功但业务表失败）通过补偿删除文档中心文件来避免孤儿。
 */
@Slf4j
@Service
public class WellDocumentService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DocCenterService docCenterService;

    @Autowired
    private DocCenterProperties docCenterProperties;

    /** 文档类型编码 → 中文名 */
    public static final Map<String, String> DOC_TYPES;

    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("GEOLOGICAL_DESIGN", "压裂地质设计");
        m.put("ENGINEERING_DESIGN", "压裂工程设计");
        m.put("DESIGN_TEMPLATE", "设计模板（含批注）");
        m.put("GENERATED_REPORT", "系统生成文档");
        m.put("OTHER", "其他资料");
        DOC_TYPES = Collections.unmodifiableMap(m);
    }

    private static final String SELECT_COLS =
            "DOC_ID, WB_WELL_ID, WELL_NAME, FILE_ID, FILE_NAME, FILE_EXT, FILE_SIZE, CONTENT_TYPE, "
                    + "DOC_TYPE, DOC_SOURCE, VERSION_NO, VERSION_TAG, IS_CURRENT, PARENT_DIR_CODE, GEN_TASK_ID, "
                    + "UPLOAD_STATUS, PREVIEW_STATUS, PREVIEW_FILE_ID, SORT_NO, REMARK, "
                    + "TO_CHAR(CREATE_DATE,'YYYY-MM-DD HH24:MI:SS') CREATE_DATE, "
                    + "TO_CHAR(UPDATE_DATE,'YYYY-MM-DD HH24:MI:SS') UPDATE_DATE, "
                    + "TO_CHAR(GENERATED_AT,'YYYY-MM-DD HH24:MI:SS') GENERATED_AT ";

    /** 老库还没执行 VERSION_TAG / GENERATED_AT 的 DDL 时用的列清单（不带这两列）。 */
    private static final String SELECT_COLS_LEGACY =
            "DOC_ID, WB_WELL_ID, WELL_NAME, FILE_ID, FILE_NAME, FILE_EXT, FILE_SIZE, CONTENT_TYPE, "
                    + "DOC_TYPE, DOC_SOURCE, VERSION_NO, IS_CURRENT, PARENT_DIR_CODE, GEN_TASK_ID, "
                    + "UPLOAD_STATUS, PREVIEW_STATUS, PREVIEW_FILE_ID, SORT_NO, REMARK, "
                    + "TO_CHAR(CREATE_DATE,'YYYY-MM-DD HH24:MI:SS') CREATE_DATE, "
                    + "TO_CHAR(UPDATE_DATE,'YYYY-MM-DD HH24:MI:SS') UPDATE_DATE ";

    /**
     * 整数版本序号 → 三段式展示版本号。
     *
     * <p>{@code 1 → "1.0.0"}、{@code 2 → "1.0.1"}、{@code 11 → "1.0.10"}。
     * 用户要求「从 1.0.0 开始」，而 {@code VERSION_NO} 仍按 1、2、3 递增用于排序，
     * 两者在这里做唯一的一次换算 —— 全项目只留这一个映射点，
     * 避免前端、导出、列表各自拼字符串拼出不一致的版本号。
     */
    public static String tagOf(Integer versionNo) {
        if (versionNo == null || versionNo < 1) return "1.0.0";
        return "1.0." + (versionNo - 1);
    }

    private final RowMapper<WbWellDoc> rowMapper = (ResultSet rs, int rowNum) -> {
        WbWellDoc d = new WbWellDoc();
        d.setDocId(rs.getString("DOC_ID"));
        d.setWbWellId(rs.getString("WB_WELL_ID"));
        d.setWellName(rs.getString("WELL_NAME"));
        d.setFileId(rs.getString("FILE_ID"));
        d.setFileName(rs.getString("FILE_NAME"));
        d.setFileExt(rs.getString("FILE_EXT"));
        d.setFileSize(rs.getLong("FILE_SIZE"));
        d.setContentType(rs.getString("CONTENT_TYPE"));
        d.setDocType(rs.getString("DOC_TYPE"));
        d.setDocSource(rs.getString("DOC_SOURCE"));
        d.setVersionNo(rs.getInt("VERSION_NO"));
        // VERSION_TAG 可能不存在（老库未执行 DDL）或为 NULL（脚本未回填），
        // 两种情况都退回用整数序号推导，保证界面上永远有可读的版本号。
        String tag = null;
        try {
            tag = rs.getString("VERSION_TAG");
        } catch (Exception ignore) {
            tag = null;
        }
        d.setVersionTag(blank(tag) ? tagOf(d.getVersionNo()) : tag);
        try {
            d.setGeneratedAt(rs.getString("GENERATED_AT"));
        } catch (Exception ignore) {
            d.setGeneratedAt(null);
        }
        d.setIsCurrent(rs.getString("IS_CURRENT"));
        d.setParentDirCode(rs.getString("PARENT_DIR_CODE"));
        d.setGenTaskId(rs.getString("GEN_TASK_ID"));
        d.setUploadStatus(rs.getString("UPLOAD_STATUS"));
        d.setPreviewStatus(rs.getString("PREVIEW_STATUS"));
        d.setPreviewFileId(rs.getString("PREVIEW_FILE_ID"));
        d.setSortNo(rs.getInt("SORT_NO"));
        d.setRemark(rs.getString("REMARK"));
        d.setCreateDate(rs.getString("CREATE_DATE"));
        d.setUpdateDate(rs.getString("UPDATE_DATE"));
        d.setDocTypeName(DOC_TYPES.getOrDefault(d.getDocType(), d.getDocType()));
        d.setPreviewable(isPreviewableExt(d.getFileExt()));
        return d;
    };

    /* ============================================================
     *  查询
     * ============================================================ */

    /**
     * 带降级的查询出口：先按新列（VERSION_TAG / GENERATED_AT）查，
     * 老库还没执行 {@code tmp/sql_doc_version_tag.sql} 时报「无效列名」，
     * 自动退回不带这两列的 SQL。
     *
     * <p><b>为什么必须降级</b>：DDL 是交给用户执行的，用户可能先更新代码再跑脚本。
     * 若新代码硬依赖新列，脚本没跑的那段时间「整个文档列表 / 单井工作台」全挂，
     * 而报错是 ORA/DM 的「无效的列名」—— 看起来像代码 bug，实际只是脚本没跑。
     * 降级后功能退化为「版本号仍能显示（由 versionNo 推导）、生成时间不显示」，
     * 不至于整页不可用。
     */
    /**
     * 老库标记：数据库是否缺少 VERSION_TAG / GENERATED_AT 两列。
     *
     * <p>{@code null} = 还没探测过；{@code true} = 已确认缺列，后续查询直接走旧列。
     *
     * <p><b>为什么要缓存这个判断</b>：每次查询都「先按新列查失败 → 再按旧列重查」
     * 意味着老库环境下每个列表接口都要多付一次异常+一次 SQL 的开销，
     * 而「列存不存在」在一次应用生命周期内不会变。探测到一次就够了。
     *
     * <p>用 {@code volatile} 是因为这是多线程共享状态，Spring 容器里会有并发请求。
     */
    private volatile Boolean legacySchema = null;

    /**
     * 带降级的查询出口：先按新列（VERSION_TAG / GENERATED_AT）查，
     * 老库还没执行 {@code tmp/sql_doc_version_tag.sql} 时报「无效列名」，
     * 自动退回不带这两列的 SQL。
     *
     * <p><b>为什么必须降级</b>：DDL 是交给用户执行的，用户可能先更新代码再跑脚本。
     * 若新代码硬依赖新列，脚本没跑的那段时间「整个文档列表 / 单井工作台」全挂，
     * 而报错是 ORA/DM 的「无效的列名」—— 看起来像代码 bug，实际只是脚本没跑。
     * 降级后功能退化为「版本号仍能显示（由 versionNo 推导）、生成时间不显示」，
     * 不至于整页不可用。
     *
     * <p><b>注意「缺一列」的情况</b>：脚本可能只执行了一半（加了 VERSION_TAG
     * 没加 GENERATED_AT）。所以这里对新列名的匹配要把两列都认出来，
     * 只认 VERSION_TAG 会让「只缺 GENERATED_AT」的库直接抛错。
     */
    private List<WbWellDoc> queryWithFallback(String sqlNew, String sqlLegacy, Object... args) {
        if (Boolean.TRUE.equals(legacySchema)) {
            return jdbcTemplate.query(sqlLegacy, rowMapper, args);
        }
        try {
            List<WbWellDoc> list = jdbcTemplate.query(sqlNew, rowMapper, args);
            // 新列查询成功：记住这张库是新的，后续不用再走异常分支
            if (legacySchema == null) {
                legacySchema = Boolean.FALSE;
            }
            return list;
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("VERSION_TAG") || msg.contains("GENERATED_AT")) {
                legacySchema = Boolean.TRUE;
                log.warn("文档查询命中老库（VERSION_TAG / GENERATED_AT 列不存在），"
                        + "请执行 tmp/sql_doc_version_tag.sql；本次起退回旧列查询（版本号由 versionNo 推导）");
                return jdbcTemplate.query(sqlLegacy, rowMapper, args);
            }
            // 其它异常交给上层，别把真错误吞成「空列表」
            throw e;
        }
    }

    /**
     * 供上传后重新探测：脚本可能在应用启动之后才执行，此时缓存的 {@code legacySchema=true}
     * 会让新写入的 VERSION_TAG 读不回来。写入路径调用一次即可让下次查询重新探测。
     */
    private void invalidateSchemaProbe() {
        legacySchema = null;
    }


    /**
     * 按井号查询文档列表。
     *
     * @param wbWellId 工作台井号 ID
     * @param docType  文档类型过滤，空则全部
     * @param onlyCurrent 是否只看当前版本
     */
    public List<WbWellDoc> listByWell(String wbWellId, String docType, boolean onlyCurrent) {
        return listByWell(wbWellId, docType, null, onlyCurrent);
    }

    /**
     * 按井 + 类型 + 来源查询文档列表。
     *
     * <p><b>为什么需要 docSource 过滤（2026-11-10）</b>：{@code DOC_TYPE='GENERATED_REPORT'}
     * 下面混着两种来源 —— {@code DOC_SOURCE='GENERATED'} 是系统真正生成的设计成果，
     * {@code DOC_SOURCE='MANUAL'} 是用户在工作台手工导出的单张图（如煤岩破碎指数图）。
     * 工作台「工程设计成果」入口要展示的是**成果**，只按 docType 过滤会把手工导出的
     * 散图一并列进来，用户点开看到的不是设计文档。
     *
     * <p>口径必须与 {@link #latestGeneratedByWell} / {@link #findLatestGenerated}
     * 保持一致（都只认 {@code DOC_SOURCE='GENERATED'}），否则会出现
     * 「列表上标着已生成 v1.0.2、点进去成果列表里是另一堆东西」的自相矛盾。
     *
     * @param docSource 来源过滤，{@code null} 或空表示不过滤
     */
    public List<WbWellDoc> listByWell(String wbWellId, String docType, String docSource,
                                      boolean onlyCurrent) {
        String where = "FROM COMM_WB_WELL_DOC WHERE BSFLAG = '0' AND WB_WELL_ID = ? ";
        StringBuilder tail = new StringBuilder(where);
        List<Object> args = new ArrayList<>();
        args.add(wbWellId);
        if (docType != null && !docType.trim().isEmpty()) {
            tail.append("AND DOC_TYPE = ? ");
            args.add(docType.trim());
        }
        if (docSource != null && !docSource.trim().isEmpty()) {
            tail.append("AND DOC_SOURCE = ? ");
            args.add(docSource.trim());
        }
        if (onlyCurrent) {
            tail.append("AND IS_CURRENT = '1' ");
        }
        tail.append("ORDER BY SORT_NO, CREATE_DATE DESC");
        return queryWithFallback(
                "SELECT " + SELECT_COLS + tail,
                "SELECT " + SELECT_COLS_LEGACY + tail,
                args.toArray());
    }

    /**
     * 按井名查询（兼容未关联井库的井号，前端只传井名时使用）。
     *
     * <p>🔴 <b>必须传 wbWellId（2026-11-16）</b>：删除井号是逻辑删除，同名井「删了再建」
     * 会留下多条 {@code COMM_WB_WELL_DOC}。只按 WELL_NAME 查会把**上一轮已删除井**的
     * 历史文档一起捞出来 —— 表现就是「新建的井一进去就有一堆旧文档」。
     * 优先按 WB_WELL_ID 精确匹配；只有调用方给不出 id（真·未关联井库）时才回退井名查询。
     *
     * @param wbWellId 工作台井主键，可为空
     * @param wellName 井号
     */
    public List<WbWellDoc> listByWellName(String wbWellId, String wellName) {
        if (wbWellId != null && !wbWellId.trim().isEmpty()) {
            return listByWell(wbWellId.trim(), null, null, false);
        }
        String tail = "FROM COMM_WB_WELL_DOC WHERE BSFLAG = '0' AND WELL_NAME = ? "
                + "ORDER BY DOC_TYPE, SORT_NO, CREATE_DATE DESC";
        return queryWithFallback("SELECT " + SELECT_COLS + tail,
                "SELECT " + SELECT_COLS_LEGACY + tail, wellName);
    }

    /** 单条 */
    public WbWellDoc get(String docId) {
        List<WbWellDoc> list = queryWithFallback(
                "SELECT " + SELECT_COLS + "FROM COMM_WB_WELL_DOC WHERE BSFLAG = '0' AND DOC_ID = ?",
                "SELECT " + SELECT_COLS_LEGACY + "FROM COMM_WB_WELL_DOC WHERE BSFLAG = '0' AND DOC_ID = ?",
                docId);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 查询某井某类型的最新一条（用于「生成后回填」场景）。
     */
    public WbWellDoc findLatest(String wbWellId, String docType) {
        String tail = "FROM COMM_WB_WELL_DOC WHERE BSFLAG = '0' AND WB_WELL_ID = ? AND DOC_TYPE = ? "
                + "ORDER BY VERSION_NO DESC, CREATE_DATE DESC";
        List<WbWellDoc> list = queryWithFallback("SELECT " + SELECT_COLS + tail,
                "SELECT " + SELECT_COLS_LEGACY + tail, wbWellId, docType);
        return list.isEmpty() ? null : list.get(0);
    }

    /* ============================================================
     *  上传
     * ============================================================ */

    /**
     * 上传文档并建立井号关联。
     *
     * @param wbWellId  工作台井号 ID，可为空（仅按井名归档）
     * @param wellName  井号名称
     * @param docType   文档类型编码，空则 OTHER
     * @param remark    备注
     * @param userId    上传人
     */
    public WbWellDoc upload(String wbWellId, String wellName, String docType, String remark,
                            String userId, MultipartFile file) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件为空");
        }
        String fileName = sanitizeFileName(file.getOriginalFilename());
        String ext = extOf(fileName);
        // 浏览器/curl 常把 MIME 报成 octet-stream，按扩展名兜底，保证预览接口能给出正确类型
        String contentType = file.getContentType();
        if (contentType == null || contentType.isEmpty()
                || contentType.startsWith("application/octet-stream")) {
            contentType = guessContentType(ext);
        }
        String type = normalizeDocType(docType);
        String uid = blank(userId) ? "default" : userId.trim();

        // 1) 先传文档中心，失败则整体失败，不产生业务脏记录
        //    2026-11-05：改用 uploadWithFallback —— 办公网/本地调试时
        //    zt.prd.hbyt.petrochina（UAA 取 token）不可解析，直接 upload 会 500，
        //    导致「从知识库提取」「上传文档」在本机完全不可用。
        //    uploadWithFallback 只在「网络层不可达」时落本地存储，
        //    鉴权、配置类错误仍然如实抛出，不会掩盖真问题。
        String fileId;
        boolean remote;
        try (java.io.InputStream in = file.getInputStream()) {
            DocCenterService.UploadResult up =
                    docCenterService.uploadWithFallback(fileName, in, file.getSize(), contentType);
            fileId = up.getFileId();
            remote = up.isRemote();
            if (!remote) {
                log.warn("文档中心不可达，文档已落本地存储：{} → fileId={}", fileName, fileId);
            }
        } catch (Exception e) {
            log.error("上传文档中心失败：fileName={}, wellName={}", fileName, wellName, e);
            // 2026-11-10：把「技术异常」翻译成「用户能照着做的动作」。
            // 线上曾只显示 "500 Internal Server Error: Connection reset"，
            // 用户完全不知道是网络抖动还是文件有问题、也不知道要不要重试。
            // 业务决策：**明确报错让用户重试**，不做静默降级（详见 DocCenterService.canFallback）。
            String hint = DocCenterService.isUnreachable(e)
                    ? "文档中心连接被重置或暂时不可达，文件未保存成功，请稍后重新上传；"
                    + "若持续失败请联系运维检查文档中心服务"
                    : "文档中心拒绝该请求（非网络问题），文件未保存成功，"
                    + "请检查文档中心鉴权配置或联系运维";
            throw new IllegalStateException(
                    "上传文档中心失败：" + DocCenterService.rootMessage(e) + "。" + hint, e);
        }

        // 2) 落 COMM_FILE_INDEX + 业务表；任一失败则补偿删除文档中心文件
        try {
            String docId = genId("WD");
            saveFileIndex(fileId, fileName, file.getSize(), contentType, uid, docId);
            WbWellDoc doc = saveDoc(docId, wbWellId, wellName, fileId, fileName, ext,
                    file.getSize(), contentType, type, "MANUAL", remark, uid, null);
            log.info("工作台文档上传完成：{} → docId={}, fileId={}, remote={}", fileName, doc.getDocId(), fileId, remote);
            return doc;
        } catch (Exception e) {
            log.error("落库失败，补偿删除文档中心文件 fileId={}", fileId, e);
            // 本地兜底文件同样要清，否则本地缓存目录会留孤儿
            try {
                docCenterService.delete(fileId);
            } catch (Exception ignore) {
                log.warn("补偿删除文档中心文件失败，需人工清理：fileId={}", fileId);
            }
            throw e;
        }
    }

    /**
     * 登记到平台统一文件索引表 COMM_FILE_INDEX。
     * 这张表是平台其它系统（工作台、附件组件、数据湖迁移任务）识别文件的依据。
     *
     * <p>注意字段宽度：{@code FILE_ID / FILE_GROUP_ID} 均为 VARCHAR2(32)，
     * {@code FILE_NAME} 为 VARCHAR2(500)，{@code CONTENT_TYPE} 为 VARCHAR2(128)，
     * 超长会被达梦直接拒绝（「列长度超出定义」），因此这里做截断保护。
     *
     * <p><b>2026-11-10 补充 STORE_PATH（关键）</b>：原先 INSERT 完全没有这一列，
     * 导致本系统写入的记录 {@code STORE_PATH} 恒为 {@code null}。
     * 而平台侧（{@code 4365dh-fresh-service} 的 {@code FileService.getInputStream}）
     * 判断文件在哪、怎么取，靠的正是 {@code STORE_PATH}：
     * <pre>
     *   storePath.startsWith("ZB_")       → 数据湖文档中心
     *   storePath.startsWith("CNLC_")     → 测井文件桶
     *   storePath.startsWith("/20")       → 本地磁盘
     * </pre>
     * 不写这一列，其它系统拿到我们的记录也无法定位文件。
     * 这里写入的 {@code storePath} 与 {@code fileId} 同值（都取文档中心可寻址 ID），
     * 因为新版上传已保证 fileId 就是 {@code ZB_xxx}。
     *
     * @param groupId 文件组 ID（可用业务主键），空则用 fileId
     */
    public void saveFileIndex(String fileId, String fileName, long size, String contentType,
                              String userId, String groupId) {
        saveFileIndex(fileId, fileName, size, contentType, userId, groupId, fileId);
    }

    /**
     * 登记文件索引，可单独指定 {@code STORE_PATH}。
     *
     * @param storePath 文档中心可寻址标识（{@code ZB_xxx}）。为空时退回 {@code fileId}
     */
    public void saveFileIndex(String fileId, String fileName, long size, String contentType,
                              String userId, String groupId, String storePath) {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM COMM_FILE_INDEX WHERE FILE_ID = ?", Integer.class, fileId);
            if (cnt != null && cnt > 0) {
                // 已存在：补写缺失的 STORE_PATH（历史记录都是 null，重传同名文件时顺手补上）
                updateStorePathIfBlank(fileId, storePath);
                return;
            }
            String gid = blank(groupId) ? fileId : groupId;
            String sp = blank(storePath) ? fileId : storePath;
            jdbcTemplate.update(
                    "INSERT INTO COMM_FILE_INDEX (FILE_ID, FILE_NAME, FILE_SIZE, CONTENT_TYPE, "
                            + "FILE_GROUP_ID, STORE_PATH, ORDER_NUM, BSFLAG, CREATE_USER, UPDATE_USER, "
                            + "CREATE_DATE, UPDATE_DATE) VALUES (?, ?, ?, ?, ?, ?, 0, '0', ?, ?, SYSDATE, SYSDATE)",
                    cut(fileId, 32), cut(fileName, 500), size, cut(contentType, 128),
                    cut(gid, 32), cut(sp, 500), cut(userId, 64), cut(userId, 64));
            log.info("已登记文件索引：fileId={}, storePath={}, fileName={}", fileId, sp, fileName);
        } catch (DataAccessException e) {
            // 索引表不可写不应静默，否则其它系统查不到文件
            log.error("登记 COMM_FILE_INDEX 失败：fileId={}", fileId, e);
            throw new IllegalStateException("登记文件索引失败：" + e.getMessage(), e);
        }
    }

    /**
     * 记录已存在时补写 STORE_PATH —— 只在原值为空时补，不覆盖别人写好的值。
     *
     * <p>说明：{@code STORE_PATH_HB} 是另一套并行字段，这里不动它，
     * 交给平台自己的迁移任务维护（{@code UPDATE_DATE_STORE_PATH} 记录其更新时间）。
     */
    private void updateStorePathIfBlank(String fileId, String storePath) {
        if (blank(storePath)) {
            return;
        }
        try {
            int n = jdbcTemplate.update(
                    "UPDATE COMM_FILE_INDEX SET STORE_PATH = ?, UPDATE_DATE = SYSDATE "
                            + "WHERE FILE_ID = ? AND (STORE_PATH IS NULL OR STORE_PATH = '')",
                    cut(storePath, 500), cut(fileId, 32));
            if (n > 0) {
                log.info("已补写文件索引的 STORE_PATH：fileId={}, storePath={}", fileId, storePath);
            }
        } catch (DataAccessException e) {
            // 补写失败不影响主流程（记录本身可下载）
            log.warn("补写 STORE_PATH 失败（不影响主流程）：fileId={}，原因={}", fileId, e.getMessage());
        }
    }

    /** 兼容旧调用：文件组 ID 缺省用 fileId */
    public void saveFileIndex(String fileId, String fileName, long size, String contentType, String userId) {
        saveFileIndex(fileId, fileName, size, contentType, userId, fileId);
    }

    private static String cut(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max);
    }

    /**
     * 写入业务关联表，处理版本互斥（同井同类型只保留一条当前版本）。
     *
     * @param docId 预先分配的文档记录 ID（同时用作 COMM_FILE_INDEX 的文件组 ID）
     */
    @Transactional
    public WbWellDoc saveDoc(String docId, String wbWellId, String wellName, String fileId, String fileName,
                             String ext, long size, String contentType, String docType, String docSource,
                             String remark, String userId, String genTaskId) {
        String uid = blank(userId) ? "default" : userId.trim();
        int version = 1;
        if (!blank(wbWellId)) {
            // 旧版本降级
            jdbcTemplate.update(
                    "UPDATE COMM_WB_WELL_DOC SET IS_CURRENT = '0', UPDATE_USER = ?, UPDATE_DATE = SYSDATE "
                            + "WHERE BSFLAG = '0' AND WB_WELL_ID = ? AND DOC_TYPE = ? AND IS_CURRENT = '1'",
                    uid, wbWellId, docType);
            // 只统计有效记录（BSFLAG='0'）：否则删掉的旧文档仍占着版本号，
            // 用户上传第一份就会看到「v2」，以为漏掉了 v1。
            Integer maxVer = jdbcTemplate.queryForObject(
                    "SELECT NVL(MAX(VERSION_NO), 0) FROM COMM_WB_WELL_DOC "
                            + "WHERE BSFLAG = '0' AND WB_WELL_ID = ? AND DOC_TYPE = ?",
                    Integer.class, wbWellId, docType);
            version = (maxVer == null ? 0 : maxVer) + 1;
        }

        if (docId == null || docId.trim().isEmpty()) {
            docId = genId("WD");
        }
        Integer sortNo;
        if (blank(wbWellId)) {
            sortNo = jdbcTemplate.queryForObject(
                    "SELECT NVL(MAX(SORT_NO), 0) + 1 FROM COMM_WB_WELL_DOC WHERE BSFLAG = '0'",
                    Integer.class);
        } else {
            sortNo = jdbcTemplate.queryForObject(
                    "SELECT NVL(MAX(SORT_NO), 0) + 1 FROM COMM_WB_WELL_DOC WHERE BSFLAG = '0' AND WB_WELL_ID = ?",
                    Integer.class, wbWellId);
        }

        // 生成类文档才记「生成时间」：手工上传的同一列留 NULL，
        // 列表状态列据此区分「已生成」与「已上传」，见 WbWellDoc#generatedAt。
        //
        // ⚠️ 判据必须与 findLatestGenerated / latestGeneratedByWell 完全一致（只认 DOC_SOURCE），
        //    不能写成 `|| "GENERATED_REPORT".equals(docType)`：
        //    导出煤岩破碎指数图时 docType 也是 GENERATED_REPORT 但 docSource=MANUAL，
        //    用 || 会让「手工导出的一张图」被标成「已生成工程设计」，
        //    而列表那边又查不到它（列表只认 DOC_SOURCE='GENERATED'），
        //    出现「状态说已生成、点进去列表里没有」的自相矛盾。
        boolean generated = "GENERATED".equalsIgnoreCase(docSource);

        // ⚠️ 老库（未执行 tmp/sql_doc_version_tag.sql）没有 VERSION_TAG / GENERATED_AT 两列，
        //    这条 INSERT 会整条失败 → 「保存到文档中心」彻底不能用，比列表显示不了严重得多。
        //    所以写入路径也要降级：先按新列插，命中「无效的列名」再退回旧列 INSERT。
        //    降级期间版本号仍靠 VERSION_NO 保证正确，只是没有 GENERATED_AT、列表状态列不亮。
        String sqlNew = "INSERT INTO COMM_WB_WELL_DOC (DOC_ID, WB_WELL_ID, WELL_NAME, FILE_ID, FILE_NAME, FILE_EXT, "
                + "FILE_SIZE, CONTENT_TYPE, DOC_TYPE, DOC_SOURCE, VERSION_NO, VERSION_TAG, IS_CURRENT, "
                + "PARENT_DIR_CODE, GEN_TASK_ID, UPLOAD_STATUS, PREVIEW_STATUS, SORT_NO, REMARK, "
                + "GENERATED_AT, BSFLAG, CREATE_USER, UPDATE_USER, CREATE_DATE, UPDATE_DATE) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '1', ?, ?, 'SUCCESS', 'NONE', ?, ?, "
                + (generated ? "SYSDATE" : "NULL") + ", '0', ?, ?, SYSDATE, SYSDATE)";
        String sqlLegacy = "INSERT INTO COMM_WB_WELL_DOC (DOC_ID, WB_WELL_ID, WELL_NAME, FILE_ID, FILE_NAME, FILE_EXT, "
                + "FILE_SIZE, CONTENT_TYPE, DOC_TYPE, DOC_SOURCE, VERSION_NO, IS_CURRENT, "
                + "PARENT_DIR_CODE, GEN_TASK_ID, UPLOAD_STATUS, PREVIEW_STATUS, SORT_NO, REMARK, "
                + "BSFLAG, CREATE_USER, UPDATE_USER, CREATE_DATE, UPDATE_DATE) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '1', ?, ?, 'SUCCESS', 'NONE', ?, ?, "
                + "'0', ?, ?, SYSDATE, SYSDATE)";

        try {
            if (Boolean.TRUE.equals(legacySchema)) throw new IllegalStateException("VERSION_TAG 列不存在（老库）");
            jdbcTemplate.update(sqlNew,
                    docId, blank(wbWellId) ? null : wbWellId, wellName, fileId, fileName, ext,
                    size, contentType, docType, docSource, version, tagOf(version),
                    docCenterProperties.getParentDirCode(), genTaskId, sortNo, remark, uid, uid);
            if (legacySchema == null) legacySchema = Boolean.FALSE;
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (!msg.contains("VERSION_TAG") && !msg.contains("GENERATED_AT")) throw e;
            legacySchema = Boolean.TRUE;
            log.warn("写入文档命中老库（VERSION_TAG / GENERATED_AT 列不存在），"
                    + "已退回旧列 INSERT，请尽快执行 tmp/sql_doc_version_tag.sql");
            jdbcTemplate.update(sqlLegacy,
                    docId, blank(wbWellId) ? null : wbWellId, wellName, fileId, fileName, ext,
                    size, contentType, docType, docSource, version,
                    docCenterProperties.getParentDirCode(), genTaskId, sortNo, remark, uid, uid);
        }

        return get(docId);
    }

    /**
     * 某井某类型「已生成」的最新版本（列表状态列用）。
     *
     * <p>只认 {@code DOC_SOURCE='GENERATED'}：手上有压裂地质设计不等于「已生成工程设计」，
     * 只看「表里有没有记录」会把上传的地质设计误当成生成结果。
     *
     * @return 没有生成记录时返回 {@code null}
     */
    public WbWellDoc findLatestGenerated(String wbWellId) {
        if (blank(wbWellId)) return null;
        String tail = "FROM COMM_WB_WELL_DOC "
                + "WHERE BSFLAG = '0' AND WB_WELL_ID = ? AND DOC_TYPE = 'GENERATED_REPORT' "
                + "AND DOC_SOURCE = 'GENERATED' "
                + "ORDER BY VERSION_NO DESC, CREATE_DATE DESC";
        List<WbWellDoc> list = queryWithFallback("SELECT " + SELECT_COLS + tail,
                "SELECT " + SELECT_COLS_LEGACY + tail, wbWellId);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 按 wbWellId 取井名（{@code COMM_WB_WELL.WELL_NAME}）。
     *
     * <p>给「按井号筛表」这类场景用：井名是中文，从 URL query 传要额外处理二次编码，
     * 直接从库里查最稳，也保证与工作台列表显示的是同一个名字。
     *
     * @return 查不到返回空串
     */
    public String queryWellName(String wbWellId) {
        if (blank(wbWellId)) return "";
        try {
            List<String> names = jdbcTemplate.queryForList(
                    "SELECT WELL_NAME FROM COMM_WB_WELL WHERE BSFLAG = '0' AND WB_WELL_ID = ?",
                    String.class, wbWellId);
            return names.isEmpty() || names.get(0) == null ? "" : names.get(0).trim();
        } catch (Exception e) {
            log.warn("查井名失败 wbWellId={}, msg={}", wbWellId, e.getMessage());
            return "";
        }
    }

    /**
     * 某井最新一份「压裂地质设计」（单井版）。
     *
     * <p>与 {@link #latestGeologicalByWell} 是同一口径（{@code DOC_TYPE='GEOLOGICAL_DESIGN'}、
     * 按版本倒序），只是那个是批量版、给列表页用；泵注程序要按单井取地质设计里的压裂点参数表，
     * 走批量版得自己包一个单元素集合再拆 map，读起来别扭，所以单独开一个。
     *
     * <p>不限定 {@code DOC_SOURCE}：地质设计本来就是用户上传的（MANUAL），
     * 加了 SOURCE 条件会一条都查不到。
     *
     * @return 该井没有地质设计时返回 {@code null}
     */
    public WbWellDoc findLatestGeological(String wbWellId) {
        if (blank(wbWellId)) return null;
        String tail = "FROM COMM_WB_WELL_DOC "
                + "WHERE BSFLAG = '0' AND WB_WELL_ID = ? AND DOC_TYPE = 'GEOLOGICAL_DESIGN' "
                + "ORDER BY VERSION_NO DESC, CREATE_DATE DESC";
        List<WbWellDoc> list = queryWithFallback("SELECT " + SELECT_COLS + tail,
                "SELECT " + SELECT_COLS_LEGACY + tail, wbWellId);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 批量取「每口井已生成的最新版本」，一次查完，避免井号列表 N+1 查询。
     *
     * <p>列表页一次要显示几十口井，逐口查会变成几十次 SQL；
     * 这里按 {@code WB_WELL_ID} 分组取每组 {@code VERSION_NO} 最大的一条。
     *
     * @return key = wbWellId，value = 最新生成版本及其版本总数
     */
    public Map<String, WbWellDoc> latestGeneratedByWell(java.util.Collection<String> wbWellIds) {
        Map<String, WbWellDoc> result = new LinkedHashMap<>();
        if (wbWellIds == null || wbWellIds.isEmpty()) return result;

        StringBuilder in = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (String id : wbWellIds) {
            if (blank(id)) continue;
            if (in.length() > 0) in.append(',');
            in.append('?');
            args.add(id);
        }
        if (in.length() == 0) return result;

        String tail = "FROM COMM_WB_WELL_DOC "
                + "WHERE BSFLAG = '0' AND DOC_TYPE = 'GENERATED_REPORT' AND DOC_SOURCE = 'GENERATED' "
                + "AND WB_WELL_ID IN (" + in + ") "
                + "ORDER BY WB_WELL_ID, VERSION_NO DESC, CREATE_DATE DESC";
        List<WbWellDoc> all = queryWithFallback("SELECT " + SELECT_COLS + tail,
                "SELECT " + SELECT_COLS_LEGACY + tail, args.toArray());

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (WbWellDoc d : all) {
            String w = d.getWbWellId();
            if (blank(w)) continue;
            counts.put(w, (counts.containsKey(w) ? counts.get(w) : 0) + 1);
            // 已按版本倒序排好，每组第一次出现的就是最新版
            if (!result.containsKey(w)) result.put(w, d);
        }
        for (Map.Entry<String, WbWellDoc> e : result.entrySet()) {
            e.getValue().setVersionCount(counts.get(e.getKey()));
        }
        return result;
    }

    /**
     * 批量取「每口井最新一份压裂地质设计」，一次查完，供井号列表 / 对象树显示入口。
     *
     * <p><b>为什么不复用 latestGeneratedByWell</b>：那个方法写死了
     * {@code DOC_TYPE='GENERATED_REPORT' AND DOC_SOURCE='GENERATED'}，只认「系统生成的成果」；
     * 地质设计是用户上传的**输入资料**（{@code DOC_TYPE='GEOLOGICAL_DESIGN'}），
     * 两者口径不同，混在一个方法里迟早会把「有地质设计」误算成「已生成工程设计」。
     *
     * <p><b>为什么按版本取最新而不是按时间</b>：与 {@link #listByWell} 的排序口径保持一致
     * （{@code SORT_NO, CREATE_DATE DESC}），否则列表上显示的那份和点开看到的第一份不是同一个。
     *
     * @return key = wbWellId，value = 最新地质设计记录（含 geologicalCount 用的 totalCount）
     */
    public Map<String, WbWellDoc> latestGeologicalByWell(java.util.Collection<String> wbWellIds) {
        Map<String, WbWellDoc> result = new LinkedHashMap<>();
        if (wbWellIds == null || wbWellIds.isEmpty()) return result;

        StringBuilder in = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (String id : wbWellIds) {
            if (blank(id)) continue;
            if (in.length() > 0) in.append(',');
            in.append('?');
            args.add(id);
        }
        if (in.length() == 0) return result;

        String tail = "FROM COMM_WB_WELL_DOC "
                + "WHERE BSFLAG = '0' AND DOC_TYPE = 'GEOLOGICAL_DESIGN' "
                + "AND WB_WELL_ID IN (" + in + ") "
                + "ORDER BY WB_WELL_ID, VERSION_NO DESC, CREATE_DATE DESC";
        List<WbWellDoc> all = queryWithFallback("SELECT " + SELECT_COLS + tail,
                "SELECT " + SELECT_COLS_LEGACY + tail, args.toArray());

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (WbWellDoc d : all) {
            String w = d.getWbWellId();
            if (blank(w)) continue;
            counts.put(w, (counts.containsKey(w) ? counts.get(w) : 0) + 1);
            // 已按版本倒序，每组第一次出现的就是最新那份
            if (!result.containsKey(w)) result.put(w, d);
        }
        for (Map.Entry<String, WbWellDoc> e : result.entrySet()) {
            e.getValue().setVersionCount(counts.get(e.getKey()));
        }
        return result;
    }

    /* ============================================================
     *  删除 / 下载
     * ============================================================ */
    /**
     * 逻辑删除：只置 BSFLAG=1，不删文档中心文件（保留可追溯）。
     * 物理清理交由平台文件治理任务处理。
     */
    public void delete(String docId, String userId) {
        WbWellDoc doc = get(docId);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在或已删除：" + docId);
        }
        String uid = blank(userId) ? "default" : userId.trim();
        jdbcTemplate.update(
                "UPDATE COMM_WB_WELL_DOC SET BSFLAG = '1', UPDATE_USER = ?, UPDATE_DATE = SYSDATE WHERE DOC_ID = ?",
                uid, docId);
        log.info("工作台文档已逻辑删除：docId={}, fileId={}", docId, doc.getFileId());
    }

    /**
     * 下载：业务表 fileId + 索引表 STORE_PATH 双候选。
     *
     * <p><b>为什么要有备用 id（2026-11-10 线上 404 根因）</b>：
     * 历史上传时取的 fileId 可能是 32 位 hex（文档中心内部主键），
     * 拿它去 {@code GET /sys/file/{id}} 必然 404「文件不存在」，
     * 而前端看到的是统一的「文档中心不可达」——排查方向被完全带偏。
     * 真正可寻址的 {@code ZB_xxx} 若出现在 {@code COMM_FILE_INDEX.STORE_PATH}
     * （平台侧正常记录都写这里），就用它救回这批历史文档。
     */
    public DocCenterService.DownloadedFile download(String docId) {
        WbWellDoc doc = get(docId);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在或已删除：" + docId);
        }
        String storePath = findStorePath(doc.getFileId());
        DocCenterService.DownloadedFile f;
        try {
            f = docCenterService.download(doc.getFileId(), storePath);
        } catch (Exception e) {
            // ── 文档中心不可达时回落本地存储 ──
            //
            // 2026-11-17：这里原先**只有**文档中心一条路。后果是「上传能落本地
            // （uploadWithFallback），下载却死**——本机/办公网环境上传的文件
            // 永远读不回来。表现最典型的就是压裂智能体的破碎指数图：
            // CRUSH_CHART_DOC_ID 已经指向一张 png，但取字节时抛「文档中心下载失败」，
            // 该字段 found=false → 报告里图不见了，看起来像「图没插入」。
            //
            // controller 层本来就有 loadLocalFallback（三级：fileId → docId → 文件名），
            // 但那是 controller 私有方法，service 的其它调用方（智能体、导出）
            // 全享受不到。这里下沉一份，保证「上传能落本地，下载就能取回」。
            f = downloadLocalFallback(doc, e);
            if (f == null) throw e;
        }
        // 用库里的文件名覆盖（文档中心可能返回带时间戳的存储名）
        return new DocCenterService.DownloadedFile(
                blank(doc.getFileName()) ? f.getFileName() : doc.getFileName(),
                f.getContent(), null, f.getContentType());
    }

    /**
     * 本地存储兜底（三级）：按 fileId → docId → 原始文件名依次找。
     *
     * <p>与 {@code WellDocumentController.loadLocalFallback} 同一套口径，
     * 唯一区别是这里已经拿到了 {@link WbWellDoc}，不必再回查库。
     *
     * @return 本地找到了就返回，找不到返回 {@code null}（调用方继续抛原异常）
     */
    private DocCenterService.DownloadedFile downloadLocalFallback(WbWellDoc doc, Exception cause) {
        log.warn("文档中心下载失败，尝试本地兜底：docId={}, fileId={}，原因={}",
                doc.getDocId(), doc.getFileId(), cause.getMessage());
        try {
            if (!blank(doc.getFileId())) {
                DocCenterService.DownloadedFile f = docCenterService.downloadLocal(doc.getFileId());
                if (f != null) {
                    log.info("[本地兜底] 按 fileId 取到：docId={}, fileId={}, {} 字节",
                            doc.getDocId(), doc.getFileId(), f.getContent() == null ? 0 : f.getContent().length);
                    return f;
                }
            }
            DocCenterService.DownloadedFile f = docCenterService.downloadLocal(doc.getDocId());
            if (f != null) {
                log.info("[本地兜底] 按 docId 取到：docId={}, {} 字节",
                        doc.getDocId(), f.getContent() == null ? 0 : f.getContent().length);
                return f;
            }
            if (!blank(doc.getFileName())) {
                f = docCenterService.downloadLocalByName(doc.getFileName());
                if (f != null) {
                    log.info("[本地兜底] 按文件名「{}」取到：docId={}, {} 字节",
                            doc.getFileName(), doc.getDocId(),
                            f.getContent() == null ? 0 : f.getContent().length);
                    return f;
                }
            }
            log.warn("[本地兜底] 本地存储中也没有：docId={}, fileId={}, fileName={}",
                    doc.getDocId(), doc.getFileId(), doc.getFileName());
        } catch (Exception e) {
            log.warn("[本地兜底] 失败：docId={}，{}", doc.getDocId(), e.getMessage());
        }
        return null;
    }

    /**
     * 从 {@code COMM_FILE_INDEX} 取 {@code STORE_PATH}（其次 {@code STORE_PATH_HB}）。
     *
     * @return 可寻址的备用 id，查不到返回 {@code null}
     */
    public String findStorePath(String fileId) {
        if (blank(fileId)) {
            return null;
        }
        try {
            java.util.List<String> rows = jdbcTemplate.queryForList(
                    "SELECT STORE_PATH FROM COMM_FILE_INDEX WHERE FILE_ID = ?",
                    String.class, cut(fileId, 32));
            for (String sp : rows) {
                if (!blank(sp)) {
                    return sp.trim();
                }
            }
        } catch (DataAccessException e) {
            log.warn("查询 STORE_PATH 失败（忽略，退回按 fileId 下载）：fileId={}，原因={}",
                    fileId, e.getMessage());
        }
        return null;
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    public static boolean isPreviewableExt(String ext) {
        if (ext == null) {
            return false;
        }
        String e = ext.toLowerCase();
        return "pdf".equals(e) || "docx".equals(e) || "doc".equals(e)
                || "png".equals(e) || "jpg".equals(e) || "jpeg".equals(e)
                || "gif".equals(e) || "bmp".equals(e) || "txt".equals(e)
                // Excel：前端用 ExcelSheetPreview 组件解析，支持多 sheet 切换
                || "xls".equals(e) || "xlsx".equals(e) || "csv".equals(e);
    }

    public static String normalizeDocType(String docType) {
        if (docType == null || docType.trim().isEmpty()) {
            return "OTHER";
        }
        String t = docType.trim().toUpperCase();
        return DOC_TYPES.containsKey(t) ? t : "OTHER";
    }

    private static String sanitizeFileName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "unnamed";
        }
        // 去掉路径分隔符，防止目录穿越
        String n = name.replace("\\", "/");
        int idx = n.lastIndexOf('/');
        if (idx >= 0) {
            n = n.substring(idx + 1);
        }
        return n.trim();
    }

    private static String extOf(String fileName) {
        int idx = fileName == null ? -1 : fileName.lastIndexOf('.');
        return idx >= 0 ? fileName.substring(idx + 1).toLowerCase() : "";
    }

    /** 按扩展名推断 MIME（浏览器常把 MIME 报成 octet-stream） */
    public static String guessContentType(String ext) {
        if (ext == null) {
            return "application/octet-stream";
        }
        switch (ext.toLowerCase()) {
            case "docx":
                return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "doc":
                return "application/msword";
            case "xlsx":
                return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "xls":
                return "application/vnd.ms-excel";
            case "pdf":
                return "application/pdf";
            case "png":
                return "image/png";
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "gif":
                return "image/gif";
            case "txt":
                return "text/plain";
            default:
                return "application/octet-stream";
        }
    }

    private static String genId(String prefix) {
        return prefix + "_" + Long.toString(System.currentTimeMillis(), 36)
                + "_" + Long.toString(Math.abs(new Random().nextLong()), 36).substring(0, 6);
    }

    private static boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** 供控制器返回文档类型下拉项 */
    public List<Map<String, String>> docTypeOptions() {
        List<Map<String, String>> list = new ArrayList<>();
        DOC_TYPES.forEach((code, name) -> {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("code", code);
            m.put("name", name);
            list.add(m);
        });
        return list;
    }

    /** 时间戳格式化（备用） */
    public static String fmt(Timestamp ts) {
        return ts == null ? null : new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(ts);
    }
}
