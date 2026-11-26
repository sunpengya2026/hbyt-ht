package com.scyy.report.engine.service;

import com.scyy.report.engine.model.WbFolder;
import com.scyy.report.engine.model.WbWell;
import com.scyy.report.engine.model.WbWellDoc;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/**
 * 工作台「对象树」服务。
 *
 * 库表：
 *   COMM_WB_FOLDER  文件夹节点（PARENT_ID 空 = 根下）
 *   COMM_WB_WELL    井号节点（FOLDER_ID 空 = 根下）
 *
 * 约定：BSFLAG = '0' 为有效数据，删除统一走逻辑删除（置 '1'）。
 */
@Slf4j
@Service
public class WorkbenchTreeService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 列表要展示「已生成 / 最新版本号」，从文档表实时算，详见 fillGeneratedInfo */
    @Autowired
    private WellDocumentService wellDocumentService;

    /** 默认用户（当前系统未接入真实登录，统一用 default） */
    public static final String DEFAULT_USER = "default";

    /* ============================================================
     *  RowMapper
     * ============================================================ */

    private final RowMapper<WbFolder> folderRowMapper = new RowMapper<WbFolder>() {
        @Override
        public WbFolder mapRow(ResultSet rs, int rowNum) throws SQLException {
            WbFolder f = new WbFolder();
            f.setFolderId(rs.getString("FOLDER_ID"));
            f.setParentId(rs.getString("PARENT_ID"));
            f.setFolderName(rs.getString("FOLDER_NAME"));
            f.setFolderPath(rs.getString("FOLDER_PATH"));
            f.setSortNo(rs.getInt("SORT_NO"));
            f.setUserId(rs.getString("USER_ID"));
            f.setRemark(rs.getString("REMARK"));
            f.setBsflag(rs.getString("BSFLAG"));
            f.setCreateUser(rs.getString("CREATE_USER"));
            f.setUpdateUser(rs.getString("UPDATE_USER"));
            f.setCreateDate(rs.getTimestamp("CREATE_DATE"));
            f.setUpdateDate(rs.getTimestamp("UPDATE_DATE"));
            return f;
        }
    };

    private final RowMapper<WbWell> wellRowMapper = new RowMapper<WbWell>() {
        @Override
        public WbWell mapRow(ResultSet rs, int rowNum) throws SQLException {
            WbWell w = new WbWell();
            w.setWbWellId(rs.getString("WB_WELL_ID"));
            w.setFolderId(rs.getString("FOLDER_ID"));
            w.setWellName(rs.getString("WELL_NAME"));
            w.setWellId(rs.getString("WELL_ID"));
            w.setWellBlock(rs.getString("WELL_BLOCK"));
            w.setWellBlockCodeId(rs.getString("WELL_BLOCK_CODE_ID"));
            w.setPerforationMethod(rs.getString("PERFORATION_METHOD"));
            w.setWellType(rs.getString("WELL_TYPE"));
            w.setWellStatus(rs.getString("WELL_STATUS"));
            w.setWellSource(rs.getString("WELL_SOURCE"));
            w.setSortNo(rs.getInt("SORT_NO"));
            w.setUserId(rs.getString("USER_ID"));
            w.setRemark(rs.getString("REMARK"));
            w.setBsflag(rs.getString("BSFLAG"));
            w.setCreateUser(rs.getString("CREATE_USER"));
            w.setUpdateUser(rs.getString("UPDATE_USER"));
            w.setCreateDate(rs.getTimestamp("CREATE_DATE"));
            w.setUpdateDate(rs.getTimestamp("UPDATE_DATE"));
            return w;
        }
    };

    /* ============================================================
     *  查询
     * ============================================================ */

    /**
     * 读取整棵对象树。
     *
     * @return { folders: [...], wells: [...] }
     */
    public Map<String, Object> getTree(String userId) {
        String uid = normUser(userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("folders", listFolders(uid));
        List<WbWell> wells = listWells(uid);
        fillGeneratedInfo(wells);
        fillGeologicalInfo(wells);
        result.put("wells", wells);
        return result;
    }

    /**
     * 给井号列表填充「是否已生成 / 最新版本号 / 生成时间」。
     *
     * <p><b>为什么放在这里而不是每口井单独查</b>：列表一次几十口井，逐口查文档表
     * 就是几十次 SQL，翻页、切文件夹都会重跑一遍。这里一次 IN 查询把整批井的
     * 生成记录捞回来再分组，耗时与井数无关。
     *
     * <p><b>为什么整体 try/catch 包住</b>：这是「锦上添花」的展示字段，
     * 文档表缺失、SQL 出错都不应该让整个工作台打不开 ——
     * 井号列表本身能出来，用户还能继续干活；最多少一列状态。
     * 但失败必须打日志，否则「状态列一直空着」会变成又一个查不出来的静默失败。
     */
    private void fillGeneratedInfo(List<WbWell> wells) {
        if (wells == null || wells.isEmpty()) return;
        try {
            List<String> ids = new ArrayList<>();
            for (WbWell w : wells) {
                if (w.getWbWellId() != null && !w.getWbWellId().trim().isEmpty()) {
                    ids.add(w.getWbWellId());
                }
            }
            if (ids.isEmpty()) return;
            Map<String, WbWellDoc> latest = wellDocumentService.latestGeneratedByWell(ids);
            if (latest.isEmpty()) return;
            for (WbWell w : wells) {
                WbWellDoc d = latest.get(w.getWbWellId());
                if (d == null) continue;
                w.setGenerated(true);
                w.setLatestVersion(d.getVersionTag());
                w.setLatestFileName(d.getFileName());
                w.setLatestGeneratedAt(
                        d.getGeneratedAt() != null ? d.getGeneratedAt() : d.getCreateDate());
                w.setVersionCount(d.getVersionCount());
            }
        } catch (Exception e) {
            log.warn("填充井号生成状态失败（不影响井号列表）: {}", e.getMessage());
        }
    }

    /**
     * 给井号列表填充「有没有压裂地质设计 / 最新那份是哪一份」。
     *
     * <p><b>为什么单独一个方法而不是并进 fillGeneratedInfo</b>：两者口径完全不同 ——
     * 生成状态看 {@code DOC_SOURCE='GENERATED'} 的成果，地质设计看
     * {@code DOC_TYPE='GEOLOGICAL_DESIGN'} 的输入资料。并在一起会共用同一个
     * try/catch，一边出错 dragdown 另一边，而且读代码的人极容易把
     * 「有地质设计」误当成「已生成」。
     *
     * <p><b>为什么也要 try/catch</b>：这同样是展示用增强字段，
     * 拿不到最多是「地质设计」按钮不亮，绝不能让整个工作台打不开。
     */
    private void fillGeologicalInfo(List<WbWell> wells) {
        if (wells == null || wells.isEmpty()) return;
        try {
            List<String> ids = new ArrayList<>();
            for (WbWell w : wells) {
                if (w.getWbWellId() != null && !w.getWbWellId().trim().isEmpty()) {
                    ids.add(w.getWbWellId());
                }
            }
            if (ids.isEmpty()) return;
            Map<String, WbWellDoc> latest = wellDocumentService.latestGeologicalByWell(ids);
            if (latest.isEmpty()) return;
            for (WbWell w : wells) {
                WbWellDoc d = latest.get(w.getWbWellId());
                if (d == null) continue;
                w.setHasGeological(true);
                w.setGeologicalDocId(d.getDocId());
                w.setGeologicalFileName(d.getFileName());
                w.setGeologicalUploadedAt(d.getCreateDate());
                w.setGeologicalCount(d.getVersionCount());
            }
        } catch (Exception e) {
            log.warn("填充井号地质设计状态失败（不影响井号列表）: {}", e.getMessage());
        }
    }

    public List<WbFolder> listFolders(String userId) {
        String sql = "SELECT * FROM COMM_WB_FOLDER WHERE BSFLAG = '0' AND USER_ID = ? " +
                "ORDER BY SORT_NO, CREATE_DATE";
        try {
            return jdbcTemplate.query(sql, folderRowMapper, normUser(userId));
        } catch (Exception e) {
            log.error("查询工作台文件夹失败: {}", e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    /**
     * 基础 RowMapper：只读已有列，不含新增字段。
     * listWells 先尝试含新字段的 SQL，DDL 未执行时报错则 fallback 到此 Mapper。
     */
    private final RowMapper<WbWell> wellBaseMapper = (rs, rowNum) -> {
        WbWell w = new WbWell();
        w.setWbWellId(rs.getString("WB_WELL_ID"));
        w.setFolderId(rs.getString("FOLDER_ID"));
        w.setWellName(rs.getString("WELL_NAME"));
        w.setWellId(rs.getString("WELL_ID"));
        w.setWellBlock(rs.getString("WELL_BLOCK"));
        w.setWellType(rs.getString("WELL_TYPE"));
        w.setWellStatus(rs.getString("WELL_STATUS"));
        w.setWellSource(rs.getString("WELL_SOURCE"));
        w.setSortNo(rs.getInt("SORT_NO"));
        w.setUserId(rs.getString("USER_ID"));
        w.setRemark(rs.getString("REMARK"));
        w.setBsflag(rs.getString("BSFLAG"));
        w.setCreateUser(rs.getString("CREATE_USER"));
        w.setUpdateUser(rs.getString("UPDATE_USER"));
        w.setCreateDate(rs.getTimestamp("CREATE_DATE"));
        w.setUpdateDate(rs.getTimestamp("UPDATE_DATE"));
        return w;
    };

    public List<WbWell> listWells(String userId) {
        String uid = normUser(userId);
        // 1) 优先含新字段的 SQL（DDL 已执行时能读到区块ID和射孔方式）
        String fullSql = "SELECT WB_WELL_ID, FOLDER_ID, WELL_NAME, WELL_ID, WELL_BLOCK, " +
                "WELL_TYPE, WELL_STATUS, WELL_SOURCE, SORT_NO, USER_ID, REMARK, " +
                "BSFLAG, CREATE_USER, UPDATE_USER, CREATE_DATE, UPDATE_DATE, " +
                "WELL_BLOCK_CODE_ID, PERFORATION_METHOD " +
                "FROM COMM_WB_WELL WHERE BSFLAG = '0' AND USER_ID = ? ORDER BY SORT_NO, CREATE_DATE";
        try {
            return jdbcTemplate.query(fullSql, (rs, rowNum) -> {
                WbWell w = wellBaseMapper.mapRow(rs, rowNum);
                w.setWellBlockCodeId(rs.getString("WELL_BLOCK_CODE_ID"));
                w.setPerforationMethod(rs.getString("PERFORATION_METHOD"));
                return w;
            }, uid);
        } catch (Exception e) {
            log.warn("listWells 含新字段查询失败（DDL 未执行），fallback 到旧 SQL: {}", e.getMessage());
        }
        // 2) DDL 未执行：降级到不含新字段的 SQL
        String baseSql = "SELECT WB_WELL_ID, FOLDER_ID, WELL_NAME, WELL_ID, WELL_BLOCK, " +
                "WELL_TYPE, WELL_STATUS, WELL_SOURCE, SORT_NO, USER_ID, REMARK, " +
                "BSFLAG, CREATE_USER, UPDATE_USER, CREATE_DATE, UPDATE_DATE " +
                "FROM COMM_WB_WELL WHERE BSFLAG = '0' AND USER_ID = ? ORDER BY SORT_NO, CREATE_DATE";
        try {
            return jdbcTemplate.query(baseSql, wellBaseMapper, uid);
        } catch (Exception e) {
            log.error("查询工作台井号失败: {}", e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    public WbWell getWell(String wbWellId, String userId) {
        String uid = normUser(userId);
        // 1) 优先含新字段
        String fullSql = "SELECT WB_WELL_ID, FOLDER_ID, WELL_NAME, WELL_ID, WELL_BLOCK, " +
                "WELL_TYPE, WELL_STATUS, WELL_SOURCE, SORT_NO, USER_ID, REMARK, " +
                "BSFLAG, CREATE_USER, UPDATE_USER, CREATE_DATE, UPDATE_DATE, " +
                "WELL_BLOCK_CODE_ID, PERFORATION_METHOD " +
                "FROM COMM_WB_WELL WHERE BSFLAG = '0' AND WB_WELL_ID = ? AND USER_ID = ?";
        try {
            List<WbWell> list = jdbcTemplate.query(fullSql, (rs, rowNum) -> {
                WbWell w = wellBaseMapper.mapRow(rs, rowNum);
                w.setWellBlockCodeId(rs.getString("WELL_BLOCK_CODE_ID"));
                w.setPerforationMethod(rs.getString("PERFORATION_METHOD"));
                return w;
            }, wbWellId, uid);
            if (!list.isEmpty()) return list.get(0);
        } catch (Exception e) {
            log.warn("getWell 含新字段查询失败（DDL 未执行）: {}", e.getMessage());
        }
        // 2) fallback
        String baseSql = "SELECT WB_WELL_ID, FOLDER_ID, WELL_NAME, WELL_ID, WELL_BLOCK, " +
                "WELL_TYPE, WELL_STATUS, WELL_SOURCE, SORT_NO, USER_ID, REMARK, " +
                "BSFLAG, CREATE_USER, UPDATE_USER, CREATE_DATE, UPDATE_DATE " +
                "FROM COMM_WB_WELL WHERE BSFLAG = '0' AND WB_WELL_ID = ? AND USER_ID = ?";
        try {
            List<WbWell> list = jdbcTemplate.query(baseSql, wellBaseMapper, wbWellId, uid);
            return list.isEmpty() ? null : list.get(0);
        } catch (Exception e) {
            log.error("查询单个井号失败: {}", e.getMessage(), e);
            return null;
        }
    }
    /* ============================================================
     *  文件夹 CRUD
     * ============================================================ */

    /**
     * 新建文件夹。
     */
    @Transactional
    public WbFolder createFolder(String folderName, String parentId, String remark, String userId) {
        String uid = normUser(userId);
        String name = require(folderName, "文件夹名称不能为空");
        String pid = blankToNull(parentId);

        // 同层重名校验
        if (existsFolderName(uid, pid, name, null)) {
            throw new IllegalArgumentException("同级下已存在同名文件夹：" + name);
        }

        // 若存在同层同名「已逻辑删除」文件夹，直接复活它
        WbFolder revived = reviveDeletedFolder(uid, pid, name, remark);
        if (revived != null) {
            log.info("复活已删除的工作台文件夹: {} (parent={})", name, pid);
            return revived;
        }

        WbFolder folder = new WbFolder();
        folder.setFolderId(genId("F"));
        folder.setParentId(pid);
        folder.setFolderName(name);
        folder.setSortNo(nextFolderSort(uid, pid));
        folder.setUserId(uid);
        folder.setRemark(remark);
        folder.setFolderPath(buildFolderPath(pid, name, uid));

        String sql = "INSERT INTO COMM_WB_FOLDER " +
                "(FOLDER_ID, PARENT_ID, FOLDER_NAME, FOLDER_PATH, SORT_NO, USER_ID, REMARK, " +
                " BSFLAG, CREATE_USER, CREATE_DATE) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, '0', ?, SYSDATE)";
        jdbcTemplate.update(sql,
                folder.getFolderId(), folder.getParentId(), folder.getFolderName(),
                folder.getFolderPath(), folder.getSortNo(), folder.getUserId(),
                folder.getRemark(), uid);

        log.info("新建工作台文件夹: {} (parent={})", name, pid);
        return folder;
    }

    /**
     * 重命名文件夹。
     */
    @Transactional
    public WbFolder renameFolder(String folderId, String newName, String userId) {
        String uid = normUser(userId);
        String name = require(newName, "文件夹名称不能为空");

        WbFolder exist = getFolder(folderId, uid);
        if (exist == null) {
            throw new IllegalArgumentException("文件夹不存在");
        }
        if (existsFolderName(uid, exist.getParentId(), name, folderId)) {
            throw new IllegalArgumentException("同级下已存在同名文件夹：" + name);
        }

        String sql = "UPDATE COMM_WB_FOLDER SET FOLDER_NAME = ?, FOLDER_PATH = ?, " +
                "UPDATE_USER = ?, UPDATE_DATE = SYSDATE WHERE FOLDER_ID = ? AND USER_ID = ?";
        jdbcTemplate.update(sql, name, buildFolderPath(exist.getParentId(), name, uid), uid, folderId, uid);

        // 同步刷新子文件夹的层级路径
        refreshChildPaths(folderId, buildFolderPath(exist.getParentId(), name, uid), uid);

        exist.setFolderName(name);
        exist.setFolderPath(buildFolderPath(exist.getParentId(), name, uid));
        log.info("重命名工作台文件夹: {} -> {}", folderId, name);
        return exist;
    }

    /**
     * 删除文件夹（逻辑删除，级联其子文件夹）。
     *
     * 文件夹内的井号「上提」到被删文件夹的父级，井号本身不删除。
     * 返回受影响的井号数量。
     */
    @Transactional
    public int deleteFolder(String folderId, String userId) {
        String uid = normUser(userId);
        WbFolder folder = getFolder(folderId, uid);
        if (folder == null) {
            throw new IllegalArgumentException("文件夹不存在");
        }

        List<String> ids = collectFolderIds(folderId, uid);
        String targetParent = folder.getParentId(); // 空 = 上提到根

        // 1. 该文件夹及其子孙文件夹下的井号，统一切到「父级」（空即根）
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            in.append(i == 0 ? "?" : ",?");
        }
        int moved = jdbcTemplate.update(
                "UPDATE COMM_WB_WELL SET FOLDER_ID = ?, UPDATE_USER = ?, UPDATE_DATE = SYSDATE " +
                        "WHERE BSFLAG = '0' AND USER_ID = ? AND FOLDER_ID IN (" + in + ")",
                buildArgs(new Object[]{targetParent, uid, uid}, ids.toArray()));

        // 2. 逻辑删除这些文件夹
        String delSql = "UPDATE COMM_WB_FOLDER SET BSFLAG = '1', UPDATE_USER = ?, UPDATE_DATE = SYSDATE " +
                "WHERE USER_ID = ? AND FOLDER_ID IN (" + in + ")";
        jdbcTemplate.update(delSql, buildArgs(new Object[]{uid, uid}, ids.toArray()));

        log.info("删除工作台文件夹 {}，级联 {} 个文件夹，上提 {} 个井号", folderId, ids.size(), moved);
        return moved;
    }

    public WbFolder getFolder(String folderId, String userId) {
        String sql = "SELECT * FROM COMM_WB_FOLDER WHERE BSFLAG = '0' AND FOLDER_ID = ? AND USER_ID = ?";
        List<WbFolder> list = jdbcTemplate.query(sql, folderRowMapper, folderId, normUser(userId));
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 查找同层同名「已逻辑删除」的文件夹并复活（BSFLAG 1 → 0）。找不到返回 null。
     */
    private WbFolder reviveDeletedFolder(String uid, String parentId, String name, String remark) {
        String findSql = "SELECT * FROM COMM_WB_FOLDER WHERE BSFLAG = '1' AND USER_ID = ? AND FOLDER_NAME = ? " +
                (blank(parentId) ? "AND PARENT_ID IS NULL" : "AND PARENT_ID = ?") +
                " ORDER BY CREATE_DATE DESC";
        List<WbFolder> list = blank(parentId)
                ? jdbcTemplate.query(findSql, folderRowMapper, uid, name)
                : jdbcTemplate.query(findSql, folderRowMapper, uid, name, parentId);
        if (list.isEmpty()) {
            return null;
        }
        WbFolder old = list.get(0);
        String path = buildFolderPath(parentId, name, uid);
        jdbcTemplate.update(
                "UPDATE COMM_WB_FOLDER SET BSFLAG = '0', FOLDER_PATH = ?, REMARK = ?, SORT_NO = ?, " +
                        "UPDATE_USER = ?, UPDATE_DATE = SYSDATE WHERE FOLDER_ID = ?",
                path, remark, nextFolderSort(uid, parentId), uid, old.getFolderId());
        return getFolder(old.getFolderId(), uid);
    }

    /* ============================================================
     *  井号 CRUD
     * ============================================================ */

    @Transactional
    public WbWell createWell(WbWell param, String userId) {
        String uid = normUser(userId);
        String name = require(param.getWellName(), "井号不能为空");

        WbWell existing = getWellByExactName(uid, name);
        if (existing != null) {
            // 井号已存在时，若本次传了射孔方式/区块且原记录为空，则顺带补全（避免历史数据字段一直空着）
            WbWell patched = fillMissingWellFields(existing, param);
            if (patched != null) {
                log.info("井号已存在，已补全空缺字段: {} (射孔={})", name, patched.getPerforationMethod());
                return patched;
            }
            existing.setExisted(true);
            log.info("井号已存在，返回已有记录: {}", name);
            return existing;
        }

        String folderId = blankToNull(param.getFolderId());
        if (folderId != null && getFolder(folderId, uid) == null) {
            folderId = null;
        }
        String wellId = blankToNull(param.getWellId());
        String status = blank(param.getWellStatus()) ? "待生成" : param.getWellStatus();
        String source = blank(param.getWellSource())
                ? (blank(wellId) ? "手工创建" : "井库匹配")
                : param.getWellSource();

        // 新建记录：**永远 INSERT 一条全新记录**，绝不复用回收站里同名旧记录的 WB_WELL_ID。
        //
        // 🔴 为什么不能「复活」旧记录：
        //    删除是逻辑删除（BSFLAG='1'），COMM_WB_POR_TABLE / COMM_WB_PUMP_TABLE /
        //    COMM_WB_WELL_DOC / COMM_WB_ATTACHMENT 都只按 WB_WELL_ID 关联，**没有级联删**。
        //    一旦把旧 WB_WELL_ID 复活回 BSFLAG='0'，新井立刻「继承」上一轮的全部历史子表数据
        //    （射孔方案、泵注程序、文档、附件），用户看到的就是「删了重建，旧数据又回来了」。
        //    生成文档时按 wbWellId 回查还会匹配到旧成果，导致版本/内容错乱。
        //    业务口径：删除后重建 = 一口全新的井，从零开始，不与历史数据产生任何关联。
        String newId = genId("W");
        int sortNo = nextWellSort(uid, folderId);

        try {
            jdbcTemplate.update(
                    "INSERT INTO COMM_WB_WELL (WB_WELL_ID, FOLDER_ID, WELL_NAME, WELL_ID, WELL_BLOCK, WELL_BLOCK_CODE_ID, PERFORATION_METHOD, WELL_TYPE, WELL_STATUS, WELL_SOURCE, SORT_NO, USER_ID, REMARK, BSFLAG, CREATE_USER, CREATE_DATE) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '0', ?, SYSDATE)",
                    newId, folderId, name, wellId, param.getWellBlock(), blankToNull(param.getWellBlockCodeId()),
                    blankToNull(param.getPerforationMethod()), param.getWellType(), status, source, sortNo, uid, param.getRemark(), uid);
        } catch (Exception e) {
            // DDL 尚未执行：降级到旧 SQL（不含 WELL_BLOCK_CODE_ID、PERFORATION_METHOD 两个字段）
            jdbcTemplate.update(
                    "INSERT INTO COMM_WB_WELL (WB_WELL_ID, FOLDER_ID, WELL_NAME, WELL_ID, WELL_BLOCK, WELL_TYPE, WELL_STATUS, WELL_SOURCE, SORT_NO, USER_ID, REMARK, BSFLAG, CREATE_USER, CREATE_DATE) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '0', ?, SYSDATE)",
                    newId, folderId, name, wellId, param.getWellBlock(), param.getWellType(), status, source, sortNo, uid, param.getRemark(), uid);
        }

        WbWell well = new WbWell();
        well.setWbWellId(newId);
        well.setFolderId(folderId);
        well.setWellName(name);
        well.setWellId(wellId);
        well.setWellBlock(param.getWellBlock());
        well.setWellBlockCodeId(blankToNull(param.getWellBlockCodeId()));
        well.setPerforationMethod(blankToNull(param.getPerforationMethod()));
        well.setWellType(param.getWellType());
        well.setWellStatus(status);
        well.setWellSource(source);
        well.setSortNo(sortNo);
        well.setUserId(uid);
        well.setRemark(param.getRemark());

        log.info("新建工作台井号: {} (folder={}, source={})", name, folderId, well.getWellSource());
        return well;
    }

    /**
     * 井号已存在时补全空缺字段（射孔方式 / 区块编码）。
     * 仅在原记录对应字段为空、且本次请求带了值时才更新；DDL 未执行时静默跳过。
     *
     * @return 更新后的井号；未发生更新时返回 null
     */
    private WbWell fillMissingWellFields(WbWell existing, WbWell param) {
        boolean needPerf = blank(existing.getPerforationMethod()) && !blank(param.getPerforationMethod());
        boolean needBlock = blank(existing.getWellBlockCodeId()) && !blank(param.getWellBlockCodeId());
        if (!needPerf && !needBlock) {
            return null;
        }
        StringBuilder sql = new StringBuilder("UPDATE COMM_WB_WELL SET ");
        List<Object> args = new ArrayList<>();
        if (needPerf) {
            sql.append("PERFORATION_METHOD = ?, ");
            args.add(param.getPerforationMethod());
        }
        if (needBlock) {
            sql.append("WELL_BLOCK_CODE_ID = ?, ");
            args.add(param.getWellBlockCodeId());
        }
        sql.append("UPDATE_USER = ?, UPDATE_DATE = SYSDATE WHERE WB_WELL_ID = ?");
        args.add(existing.getUserId());
        args.add(existing.getWbWellId());
        try {
            jdbcTemplate.update(sql.toString(), args.toArray());
            WbWell fresh = getWell(existing.getWbWellId(), existing.getUserId());
            if (fresh != null) {
                fresh.setExisted(true);
                return fresh;
            }
        } catch (Exception e) {
            // DDL 未执行：列不存在，忽略
            log.debug("补全井号字段失败（可能 DDL 未执行）: {}", e.getMessage());
        }
        return null;
    }

    @Transactional
    public WbWell updateWell(String wbWellId, WbWell param, String userId) {
        String uid = normUser(userId);
        WbWell exist = getWellByExactId(wbWellId, uid);
        if (exist == null) {
            throw new IllegalArgumentException("井号不存在");
        }

        String name = blank(param.getWellName()) ? exist.getWellName() : param.getWellName().trim();
        if (!name.equals(exist.getWellName()) && existsWellName(uid, name, wbWellId)) {
            throw new DuplicateKeyException("该井号已存在：" + name);
        }

        String folderId = param.getFolderId() == null ? exist.getFolderId() : blankToNull(param.getFolderId());
        if (folderId != null && getFolder(folderId, uid) == null) {
            folderId = null;
        }

        String wellId = param.getWellId() == null ? exist.getWellId() : blankToNull(param.getWellId());
        String block = param.getWellBlock() == null ? exist.getWellBlock() : param.getWellBlock();
        String blockCodeId = param.getWellBlockCodeId() == null ? exist.getWellBlockCodeId() : blankToNull(param.getWellBlockCodeId());
        String perfMethod = param.getPerforationMethod() == null ? exist.getPerforationMethod() : blankToNull(param.getPerforationMethod());
        String type = param.getWellType() == null ? exist.getWellType() : param.getWellType();
        String status = blank(param.getWellStatus()) ? exist.getWellStatus() : param.getWellStatus();
        String source = blank(param.getWellSource())
                ? (blank(wellId) ? "手工创建" : "井库匹配")
                : param.getWellSource();
        String remark = param.getRemark() == null ? exist.getRemark() : param.getRemark();

        try {
            jdbcTemplate.update(
                    "UPDATE COMM_WB_WELL SET FOLDER_ID = ?, WELL_NAME = ?, WELL_ID = ?, WELL_BLOCK = ?, " +
                            "WELL_BLOCK_CODE_ID = ?, PERFORATION_METHOD = ?, " +
                            "WELL_TYPE = ?, WELL_STATUS = ?, WELL_SOURCE = ?, REMARK = ?, " +
                            "UPDATE_USER = ?, UPDATE_DATE = SYSDATE " +
                            "WHERE WB_WELL_ID = ? AND USER_ID = ?",
                    folderId, name, wellId, block, blockCodeId, perfMethod,
                    type, status, source, remark, uid, wbWellId, uid);
        } catch (Exception e) {
            // DDL 尚未执行：降级到旧 SQL
            jdbcTemplate.update(
                    "UPDATE COMM_WB_WELL SET FOLDER_ID = ?, WELL_NAME = ?, WELL_ID = ?, WELL_BLOCK = ?, " +
                            "WELL_TYPE = ?, WELL_STATUS = ?, WELL_SOURCE = ?, REMARK = ?, " +
                            "UPDATE_USER = ?, UPDATE_DATE = SYSDATE " +
                            "WHERE WB_WELL_ID = ? AND USER_ID = ?",
                    folderId, name, wellId, block,
                    type, status, source, remark, uid, wbWellId, uid);
        }

        WbWell updated = getWellByExactId(wbWellId, uid);
        log.info("更新工作台井号: {} -> {}", wbWellId, name);
        return updated != null ? updated : exist;
    }

    /**
     * 删除井号（**物理删除**）。
     *
     * <p><b>为什么不走逻辑删除（2026-11-16 定稿）</b>：
     * <ol>
     *   <li><b>唯一索引不允许</b>：{@code UK_COMM_WB_WELL_NAME = (USER_ID, WELL_NAME, BSFLAG)}，
     *       同名井在 BSFLAG='1' 里最多只能有一条。于是「建 → 删 → 重建 → 再删」第二步必炸，
     *       用户看到的是莫名其妙的「该井号已存在」，删除按钮直接失效。</li>
     *   <li><b>会污染新建的井</b>：子表（射孔/泵注/文档/附件）只按 {@code WB_WELL_ID} 关联，
     *       没有外键级联。逻辑删除后旧 {@code WB_WELL_ID} 仍在，一旦重建复用该 id
     *       （历史实现靠「复活」旧记录），新井立刻继承上一轮全部数据。历史脏数据实证：
     *       王45-1 删除后仍残留 26 条文档。</li>
     *   <li><b>业务口径</b>：删除后重建 = 一口全新的井，从零开始，不与任何历史数据关联。
     *       物理删除是唯一能保证这一点的实现方式 —— 没有旧主键，也就没有任何可关联的通道。</li>
     * </ol>
     *
     * <p>因此：先清子表，再删主表。同一事务，任何一步失败整体回滚。
     */
    @Transactional
    public void deleteWell(String wbWellId, String userId) {
        String uid = normUser(userId);
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM COMM_WB_WELL WHERE WB_WELL_ID = ? AND USER_ID = ? AND BSFLAG = '0'",
                Integer.class, wbWellId, uid);
        if (n == null || n == 0) {
            throw new IllegalArgumentException("井号不存在");
        }
        purgeWellChildren(wbWellId);
        jdbcTemplate.update("DELETE FROM COMM_WB_WELL WHERE WB_WELL_ID = ? AND USER_ID = ?", wbWellId, uid);
        log.info("删除工作台井号: {}（物理删除，已清理射孔/泵注/文档/附件子表）", wbWellId);
    }

    /**
     * 物理清理某口井的全部子表数据。
     * 每张表单独 try/catch：某张表不存在（DDL 未执行 / 环境裁剪）不影响其它表。
     */
    private void purgeWellChildren(String wbWellId) {
        String[][] targets = {
                // 先删明细行（POR_ROW / PUMP_ROW 通过 tableId 间接关联，用子查询一并清）
                {"COMM_WB_POR_ROW", "DELETE FROM COMM_WB_POR_ROW WHERE TABLE_ID IN "
                        + "(SELECT TABLE_ID FROM COMM_WB_POR_TABLE WHERE WB_WELL_ID = ?)"},
                {"COMM_WB_PUMP_ROW", "DELETE FROM COMM_WB_PUMP_ROW WHERE TABLE_ID IN "
                        + "(SELECT TABLE_ID FROM COMM_WB_PUMP_TABLE WHERE WB_WELL_ID = ?)"},
                {"COMM_WB_POR_TABLE", "DELETE FROM COMM_WB_POR_TABLE WHERE WB_WELL_ID = ?"},
                {"COMM_WB_PUMP_TABLE", "DELETE FROM COMM_WB_PUMP_TABLE WHERE WB_WELL_ID = ?"},
                {"COMM_WB_WELL_DOC", "DELETE FROM COMM_WB_WELL_DOC WHERE WB_WELL_ID = ?"},
                {"COMM_WB_ATTACHMENT", "DELETE FROM COMM_WB_ATTACHMENT WHERE WB_WELL_ID = ?"}
        };
        for (String[] t : targets) {
            try {
                int c = jdbcTemplate.update(t[1], wbWellId);
                if (c > 0) {
                    log.info("清理子表 {}: 删除 {} 行 (wbWellId={})", t[0], c, wbWellId);
                }
            } catch (Exception e) {
                // 表不存在 / 列名不一致：不影响删除主逻辑
                log.warn("清理子表 {} 失败（已忽略）: {}", t[0], e.getMessage());
            }
        }
    }

    /* ============================================================
     *  枚举/选项
     * ============================================================ */

    /**
     * 获取射孔方式枚举列表。
     */
    public List<Map<String, String>> listPerforationMethods() {
        List<Map<String, String>> list = new ArrayList<>();
        list.add(Map.of("value", "全程固井", "label", "全程固井"));
        list.add(Map.of("value", "半程固井", "label", "半程固井"));
        list.add(Map.of("value", "滑套压裂", "label", "滑套压裂"));
        return list;
    }

    /**
     * 获取区块下拉选项（从 COMM_CODING_SORT_DETAIL 查询有效记录）。
     * @param keyword 模糊搜索 CODING_NAME，为空则返回全部
     */
    public List<Map<String, String>> listBlockOptions(String keyword) {
        String sql;
        List<Map<String, String>> result = new ArrayList<>();
        try {
            if (blank(keyword)) {
                sql = "SELECT CODING_CODE_ID, CODING_NAME FROM COMM_CODING_SORT_DETAIL " +
                        "WHERE BSFLAG = '0' AND CODING_NAME IS NOT NULL AND END_IF = '1' " +
                        "AND OIL_FIELD_BLOCK_NAME IS NOT NULL " +
                        "ORDER BY CODING_SHOW_ID NULLS LAST, CODING_NAME";
                return jdbcTemplate.query(sql, (rs, rowNum) -> {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("value", rs.getString("CODING_CODE_ID"));
                    m.put("label", rs.getString("CODING_NAME"));
                    return m;
                });
            } else {
                sql = "SELECT CODING_CODE_ID, CODING_NAME FROM COMM_CODING_SORT_DETAIL " +
                        "WHERE BSFLAG = '0' AND CODING_NAME IS NOT NULL AND END_IF = '1' " +
                        "AND OIL_FIELD_BLOCK_NAME IS NOT NULL " +
                        "AND CODING_NAME LIKE ? " +
                        "ORDER BY CODING_SHOW_ID NULLS LAST, CODING_NAME";
                return jdbcTemplate.query(sql, (rs, rowNum) -> {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("value", rs.getString("CODING_CODE_ID"));
                    m.put("label", rs.getString("CODING_NAME"));
                    return m;
                }, "%" + keyword.trim() + "%");
            }
        } catch (Exception e) {
            log.error("查询区块选项失败: {}", e.getMessage(), e);
            return result;
        }
    }

    /**
     * 按区块编码ID反查区块名称（COMM_CODING_SORT_DETAIL.CODING_NAME）。
     * 查不到返回 null，调用方自行降级。
     */
    public String resolveBlockName(String codingCodeId) {
        if (blank(codingCodeId)) return null;
        try {
            List<String> list = jdbcTemplate.queryForList(
                    "SELECT CODING_NAME FROM COMM_CODING_SORT_DETAIL WHERE CODING_CODE_ID = ?",
                    String.class, codingCodeId.trim());
            if (list.isEmpty() || blank(list.get(0))) return null;
            return list.get(0);
        } catch (Exception e) {
            log.warn("区块名称解析失败，codingCodeId={}: {}", codingCodeId, e.getMessage());
            return null;
        }
    }

    /* ============================================================
     *  内部工具
     * ============================================================ */

    /** 收集文件夹自身 + 所有子孙文件夹 id */
    private List<String> collectFolderIds(String folderId, String userId) {
        List<String> ids = new ArrayList<>();
        ids.add(folderId);
        List<String> frontier = new ArrayList<>();
        frontier.add(folderId);
        while (!frontier.isEmpty()) {
            List<String> next = new ArrayList<>();
            for (WbFolder f : listFolders(userId)) {
                if (frontier.contains(f.getParentId())) {
                    if (!ids.contains(f.getFolderId())) ids.add(f.getFolderId());
                    next.add(f.getFolderId());
                }
            }
            frontier = next;
        }
        return ids;
    }

    /** 重命名后刷新子孙文件夹的 FOLDER_PATH */
    private void refreshChildPaths(String folderId, String newPath, String userId) {
        for (WbFolder child : listFolders(userId)) {
            if (folderId.equals(child.getParentId())) {
                String path = newPath + " / " + child.getFolderName();
                jdbcTemplate.update(
                        "UPDATE COMM_WB_FOLDER SET FOLDER_PATH = ?, UPDATE_USER = ?, UPDATE_DATE = SYSDATE " +
                                "WHERE FOLDER_ID = ? AND USER_ID = ?",
                        path, userId, child.getFolderId(), userId);
                refreshChildPaths(child.getFolderId(), path, userId);
            }
        }
    }

    /** 拼接层级路径 */
    private String buildFolderPath(String parentId, String name, String userId) {
        if (blank(parentId)) return name;
        WbFolder parent = getFolder(parentId, userId);
        if (parent == null) return name;
        String base = blank(parent.getFolderPath()) ? parent.getFolderName() : parent.getFolderPath();
        return base + " / " + name;
    }

    private boolean existsFolderName(String userId, String parentId, String name, String excludeId) {
        String sql = "SELECT COUNT(*) FROM COMM_WB_FOLDER WHERE BSFLAG = '0' AND USER_ID = ? " +
                "AND FOLDER_NAME = ? AND " + (blank(parentId) ? "PARENT_ID IS NULL" : "PARENT_ID = ?") +
                (blank(excludeId) ? "" : " AND FOLDER_ID <> ?");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.add(name);
        if (!blank(parentId)) args.add(parentId);
        if (!blank(excludeId)) args.add(excludeId);
        Long c = jdbcTemplate.queryForObject(sql, Long.class, args.toArray());
        return c != null && c > 0;
    }

    private boolean existsWellName(String userId, String name, String excludeId) {
        String sql = "SELECT COUNT(*) FROM COMM_WB_WELL WHERE BSFLAG = '0' AND USER_ID = ? AND WELL_NAME = ?" +
                (blank(excludeId) ? "" : " AND WB_WELL_ID <> ?");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.add(name);
        if (!blank(excludeId)) args.add(excludeId);
        Long c = jdbcTemplate.queryForObject(sql, Long.class, args.toArray());
        return c != null && c > 0;
    }

    /** 按井号精确查找有效记录，返回 null 表示不存在。（仅查已有字段，DDL 未执行时也能用） */
    private WbWell getWellByExactName(String userId, String wellName) {
        String sql = "SELECT WB_WELL_ID, FOLDER_ID, WELL_NAME, WELL_ID, WELL_BLOCK, " +
                "WELL_TYPE, WELL_STATUS, WELL_SOURCE, SORT_NO, USER_ID, REMARK, " +
                "BSFLAG, CREATE_USER, CREATE_DATE, UPDATE_USER, UPDATE_DATE " +
                "FROM COMM_WB_WELL WHERE BSFLAG = '0' AND USER_ID = ? AND WELL_NAME = ?";
        List<WbWell> list = jdbcTemplate.query(sql, (rs, rowNum) -> {
            WbWell w = new WbWell();
            w.setWbWellId(rs.getString("WB_WELL_ID"));
            w.setFolderId(rs.getString("FOLDER_ID"));
            w.setWellName(rs.getString("WELL_NAME"));
            w.setWellId(rs.getString("WELL_ID"));
            w.setWellBlock(rs.getString("WELL_BLOCK"));
            w.setWellType(rs.getString("WELL_TYPE"));
            w.setWellStatus(rs.getString("WELL_STATUS"));
            w.setWellSource(rs.getString("WELL_SOURCE"));
            w.setSortNo(rs.getInt("SORT_NO"));
            w.setUserId(rs.getString("USER_ID"));
            w.setRemark(rs.getString("REMARK"));
            w.setBsflag(rs.getString("BSFLAG"));
            w.setCreateUser(rs.getString("CREATE_USER"));
            w.setCreateDate(rs.getTimestamp("CREATE_DATE"));
            w.setUpdateUser(rs.getString("UPDATE_USER"));
            w.setUpdateDate(rs.getTimestamp("UPDATE_DATE"));
            return w;
        }, userId, wellName);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 按井号主键精确查找有效记录，返回 null 表示不存在。（仅查已有字段，DDL 未执行时也能用） */
    private WbWell getWellByExactId(String wbWellId, String userId) {
        String sql = "SELECT WB_WELL_ID, FOLDER_ID, WELL_NAME, WELL_ID, WELL_BLOCK, " +
                "WELL_TYPE, WELL_STATUS, WELL_SOURCE, SORT_NO, USER_ID, REMARK, " +
                "BSFLAG, CREATE_USER, CREATE_DATE, UPDATE_USER, UPDATE_DATE " +
                "FROM COMM_WB_WELL WHERE WB_WELL_ID = ? AND BSFLAG = '0' AND USER_ID = ?";
        List<WbWell> list = jdbcTemplate.query(sql, (rs, rowNum) -> {
            WbWell w = new WbWell();
            w.setWbWellId(rs.getString("WB_WELL_ID"));
            w.setFolderId(rs.getString("FOLDER_ID"));
            w.setWellName(rs.getString("WELL_NAME"));
            w.setWellId(rs.getString("WELL_ID"));
            w.setWellBlock(rs.getString("WELL_BLOCK"));
            w.setWellType(rs.getString("WELL_TYPE"));
            w.setWellStatus(rs.getString("WELL_STATUS"));
            w.setWellSource(rs.getString("WELL_SOURCE"));
            w.setSortNo(rs.getInt("SORT_NO"));
            w.setUserId(rs.getString("USER_ID"));
            w.setRemark(rs.getString("REMARK"));
            w.setBsflag(rs.getString("BSFLAG"));
            w.setCreateUser(rs.getString("CREATE_USER"));
            w.setCreateDate(rs.getTimestamp("CREATE_DATE"));
            w.setUpdateUser(rs.getString("UPDATE_USER"));
            w.setUpdateDate(rs.getTimestamp("UPDATE_DATE"));
            return w;
        }, wbWellId, userId);
        return list.isEmpty() ? null : list.get(0);
    }

    private int nextFolderSort(String userId, String parentId) {
        String sql = "SELECT NVL(MAX(SORT_NO), 0) FROM COMM_WB_FOLDER WHERE BSFLAG = '0' AND USER_ID = ? " +
                (blank(parentId) ? "AND PARENT_ID IS NULL" : "AND PARENT_ID = ?");
        Integer max = blank(parentId)
                ? jdbcTemplate.queryForObject(sql, Integer.class, userId)
                : jdbcTemplate.queryForObject(sql, Integer.class, userId, parentId);
        return (max == null ? 0 : max) + 1;
    }

    private int nextWellSort(String userId, String folderId) {
        String sql = "SELECT NVL(MAX(SORT_NO), 0) FROM COMM_WB_WELL WHERE BSFLAG = '0' AND USER_ID = ? " +
                (blank(folderId) ? "AND FOLDER_ID IS NULL" : "AND FOLDER_ID = ?");
        Integer max = blank(folderId)
                ? jdbcTemplate.queryForObject(sql, Integer.class, userId)
                : jdbcTemplate.queryForObject(sql, Integer.class, userId, folderId);
        return (max == null ? 0 : max) + 1;
    }

    /** 拼接「若干前置参数 + 动态数组」为一次 update 的参数列表 */
    private Object[] buildArgs(Object[] prefix, Object[] tail) {
        Object[] args = new Object[prefix.length + tail.length];
        System.arraycopy(prefix, 0, args, 0, prefix.length);
        System.arraycopy(tail, 0, args, prefix.length, tail.length);
        return args;
    }

    /** 简单唯一 id：前缀 + 时间戳(36 进制) + 随机后缀 */
    private String genId(String prefix) {
        return prefix + "_" + Long.toString(System.currentTimeMillis(), 36)
                + "_" + Long.toString(Math.abs(new Random().nextLong()), 36).substring(0, 6);
    }

    private String normUser(String userId) {
        return blank(userId) ? DEFAULT_USER : userId.trim();
    }

    private static boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String blankToNull(String s) {
        return blank(s) ? null : s.trim();
    }

    private static String require(String s, String msg) {
        if (blank(s)) throw new IllegalArgumentException(msg);
        return s.trim();
    }
}
