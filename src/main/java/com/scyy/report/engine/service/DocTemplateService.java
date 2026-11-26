package com.scyy.report.engine.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scyy.report.engine.model.DocTemplate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 文档格式模板服务。
 *
 * <p>读取库表 {@code COMM_DOC_TEMPLATE}（达梦 DM8）。约定 {@code BSFLAG='0'} 为有效数据。
 *
 * <p><b>降级策略（重要）</b>：模板表属于新增表，用户可能尚未手工建表。因此本服务在
 * 「表不存在 / 查询异常 / 查无该编码」时，一律回退到内置模板
 * {@code classpath:doc-template-default.json}，保证导出功能永远可用。
 * 这样建表 SQL 是否执行都不会让功能挂掉。
 */
@Slf4j
@Service
public class DocTemplateService {

    /** 默认用户（与 WorkbenchTreeService 保持一致） */
    public static final String DEFAULT_USER = "default";

    /** 内置默认模板编码 */
    public static final String BUILTIN_CODE = "FRACTURING";

    /** 内置模板资源路径 */
    private static final String BUILTIN_RESOURCE = "doc-template-default.json";

    /**
     * 「模板批注生成」模板的编码前缀。
     *
     * <p>批注模板与射孔方式模板共用 {@code COMM_DOC_TEMPLATE} 表，靠 code 前缀区分：
     * 射孔是 {@code PERF-<射孔方式>}，批注是 {@code ANNO-<毫秒时间戳>}。
     * <b>列表查询必须按此前缀过滤</b>，否则用户会在批注生成页选到射孔模板。
     */
    public static final String ANNO_CODE_PREFIX = "ANNO-";

    /**
     * 平台内置压裂设计模板的编码前缀（全程固井 / 半程固井 / 滑套压裂）。
     *
     * <p>这批模板最初是给射孔方案用的，但文件本身就是整本压裂工程设计
     * （{@code 马平206井压裂工程设计-全程固井-融合版.docx} 等），
     * 章节结构完整，因此「模板批注生成」允许直接引用它们，
     * 不必要求用户再上传一份。
     */
    public static final String PERF_CODE_PREFIX = "PERF-";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 内置模板 JSON 原文（启动时载入一次） */
    private String builtinJson;

    @PostConstruct
    void loadBuiltin() {
        try (InputStream in = new ClassPathResource(BUILTIN_RESOURCE).getInputStream()) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            this.builtinJson = new String(bo.toByteArray(), StandardCharsets.UTF_8);
            log.info("内置文档模板已载入: {} 字节", builtinJson.length());
        } catch (Exception e) {
            log.error("载入内置文档模板失败: {}", e.getMessage());
            this.builtinJson = null;
        }
    }

    /* ============================================================
     *  RowMapper
     * ============================================================ */

    private final RowMapper<DocTemplate> rowMapper = new RowMapper<DocTemplate>() {
        @Override
        public DocTemplate mapRow(ResultSet rs, int rowNum) throws SQLException {
            DocTemplate t = new DocTemplate();
            t.setTemplateId(rs.getString("TEMPLATE_ID"));
            t.setTemplateCode(rs.getString("TEMPLATE_CODE"));
            t.setTemplateName(rs.getString("TEMPLATE_NAME"));
            t.setDocType(rs.getString("DOC_TYPE"));
            t.setSectionsJson(rs.getString("SECTIONS_JSON"));
            t.setFontsJson(rs.getString("FONTS_JSON"));
            t.setCoverJson(rs.getString("COVER_JSON"));
            t.setPageJson(rs.getString("PAGE_JSON"));
            t.setHeaderText(rs.getString("HEADER_TEXT"));
            t.setFooterText(rs.getString("FOOTER_TEXT"));
            t.setTocEnabled(rs.getString("TOC_ENABLED"));
            t.setTocDepth(rs.getInt("TOC_DEPTH"));
            t.setSortNo(rs.getInt("SORT_NO"));
            t.setIsDefault(rs.getString("IS_DEFAULT"));
            t.setUserId(rs.getString("USER_ID"));
            t.setRemark(rs.getString("REMARK"));
            t.setBsflag(rs.getString("BSFLAG"));
            t.setCreateUser(rs.getString("CREATE_USER"));
            t.setUpdateUser(rs.getString("UPDATE_USER"));
            t.setCreateDate(rs.getTimestamp("CREATE_DATE"));
            t.setUpdateDate(rs.getTimestamp("UPDATE_DATE"));
            // 射孔方式模板扩展列：老库可能尚未执行 ALTER，逐列 try 读取避免整表查询失败
            t.setPerforationMethod(readString(rs, "PERFORATION_METHOD"));
            t.setFileId(readString(rs, "FILE_ID"));
            t.setFileName(readString(rs, "FILE_NAME"));
            t.setFileSize(readLong(rs, "FILE_SIZE"));
            String st = readString(rs, "STATUS");
            t.setStatus(st == null ? "1" : st);
            Long uc = readLong(rs, "USE_COUNT");
            t.setUseCount(uc == null ? 0 : uc.intValue());
            return t;
        }

        /** 列不存在时返回 null，不抛异常（兼容未执行 ALTER 的老库） */
        private String readString(ResultSet rs, String col) {
            try {
                return rs.getString(col);
            } catch (SQLException e) {
                return null;
            }
        }

        /** 列不存在时返回 null */
        private Long readLong(ResultSet rs, String col) {
            try {
                long v = rs.getLong(col);
                return rs.wasNull() ? null : v;
            } catch (SQLException e) {
                return null;
            }
        }
    };

    /* ============================================================
     *  对外查询
     * ============================================================ */

    /**
     * 列出全部有效模板。表不存在时返回内置模板的单元素列表。
     *
     * <p><b>必须排除 {@code ANNO-} 前缀</b>：批注模板与射孔模板同表存储，
     * 这个方法是射孔/文档排版页用的「通用模板列表」。若不排除，用户会在射孔模板
     * 下拉里看到「批注测试模板」，选中后按射孔方式去套一个不相干的文档结构，
     * 生成结果会整篇错位且没有任何报错。
     */
    public List<DocTemplate> listTemplates() {
        String sql = "SELECT * FROM COMM_DOC_TEMPLATE WHERE BSFLAG = '0' "
                + "AND (TEMPLATE_CODE IS NULL OR TEMPLATE_CODE NOT LIKE '" + ANNO_CODE_PREFIX + "%') "
                + "ORDER BY SORT_NO, TEMPLATE_CODE";
        try {
            List<DocTemplate> list = jdbcTemplate.query(sql, rowMapper);
            if (list == null || list.isEmpty()) {
                return Collections.singletonList(builtinTemplate());
            }
            for (DocTemplate t : list) {
                t.setNodeCount(parseSections(t.getSectionsJson()).size());
            }
            return list;
        } catch (DataAccessException e) {
            log.warn("查询 COMM_DOC_TEMPLATE 失败（可能尚未建表），回退内置模板: {}", e.getMessage());
            return Collections.singletonList(builtinTemplate());
        }
    }

    /**
     * 按模板编码取模板。
     *
     * <p>解析顺序（逐级降级，任一命中即返回）：
     * <ol>
     *   <li>精确匹配 {@code TEMPLATE_CODE = ?}；</li>
     *   <li>按 {@code DOC_TYPE} 匹配（大小写不敏感）—— 用户手工建表时编码常写成
     *       {@code FRACTURING-1} / {@code fracturing_01} 之类，与前端约定的
     *       {@code FRACTURING} 不一致，此级兜住这种「同族不同码」的情况；</li>
     *   <li>{@code TEMPLATE_CODE} 前缀匹配（{@code FRACTURING%}）；</li>
     *   <li>全都未命中 → 回退内置模板。</li>
     * </ol>
     *
     * @param templateCode 模板编码，可为空（为空则取默认模板）
     */
    public DocTemplate getTemplate(String templateCode) {
        if (templateCode == null || templateCode.trim().isEmpty()) {
            return getDefaultTemplate();
        }
        String code = templateCode.trim();

        // 1) 精确匹配
        DocTemplate t = queryOne(
                "SELECT * FROM COMM_DOC_TEMPLATE WHERE BSFLAG = '0' AND TEMPLATE_CODE = ?",
                "精确匹配", code);
        if (t != null) return fillMissing(t);

        // 2) 按 DOC_TYPE 匹配（忽略大小写）；DOC_TYPE 与请求码同值时也接受
        t = queryOne(
                "SELECT * FROM COMM_DOC_TEMPLATE WHERE BSFLAG = '0' "
                        + "AND (UPPER(DOC_TYPE) = UPPER(?) OR UPPER(TEMPLATE_CODE) = UPPER(?)) "
                        + "ORDER BY IS_DEFAULT DESC, SORT_NO",
                "DOC_TYPE 匹配", code, code);
        if (t != null) return fillMissing(t);

        // 3) 前缀匹配（FRACTURING 命中 FRACTURING-1 / FRACTURING_01）
        t = queryOne(
                "SELECT * FROM COMM_DOC_TEMPLATE WHERE BSFLAG = '0' "
                        + "AND (TEMPLATE_CODE LIKE ? OR DOC_TYPE LIKE ?) "
                        + "ORDER BY IS_DEFAULT DESC, SORT_NO",
                "前缀匹配", code + "%", code + "%");
        if (t != null) return fillMissing(t);

        log.warn("未找到模板编码 {}（含 DOC_TYPE/前缀降级），回退内置模板", code);
        return builtinTemplate();
    }

    /* ------------------------------------------------------------
     *  查询辅助
     * ------------------------------------------------------------ */

    /** 单条查询，命中返回首行；异常/空则返回 null。 */
    private DocTemplate queryOne(String sql, String tag, Object... params) {
        try {
            List<DocTemplate> list = jdbcTemplate.query(sql, rowMapper, params);
            if (list != null && !list.isEmpty()) {
                log.debug("模板解析命中[{}]: {}", tag, list.get(0).getTemplateCode());
                return list.get(0);
            }
        } catch (DataAccessException e) {
            log.warn("查询模板失败[{}]: {}", tag, e.getMessage());
        }
        return null;
    }

    /**
     * 取默认模板（IS_DEFAULT='1' 优先，否则任意一条），失败回退内置。
     */
    public DocTemplate getDefaultTemplate() {
        String sql = "SELECT * FROM COMM_DOC_TEMPLATE WHERE BSFLAG = '0' "
                + "ORDER BY IS_DEFAULT DESC, SORT_NO, TEMPLATE_CODE";
        try {
            List<DocTemplate> list = jdbcTemplate.query(sql, rowMapper);
            if (list != null && !list.isEmpty()) {
                return fillMissing(list.get(0));
            }
        } catch (DataAccessException e) {
            log.warn("查询默认模板失败（可能尚未建表），回退内置模板: {}", e.getMessage());
        }
        return builtinTemplate();
    }

    /* ============================================================
     *  射孔方式模板（全程固井 / 半程固井 / 滑套压裂）
     * ============================================================ */

    /** 支持的射孔方式（顺序即前端下拉顺序） */
    public static final List<String> PERFORATION_METHODS = Collections.unmodifiableList(
            java.util.Arrays.asList("全程固井", "半程固井", "滑套压裂"));

    /**
     * 按射孔方式取模板。
     *
     * <p>只认 {@code PERFORATION_METHOD} 精确匹配 + {@code STATUS='1'}；
     * 命中后把 {@code USE_COUNT} 加一（调用方也可关掉计数）。
     *
     * @param method 射孔方式，如「全程固井」
     * @return 命中模板；未命中返回 {@code null}（调用方自行回退默认模板）
     */
    public DocTemplate getByPerforationMethod(String method) {
        if (isBlank(method)) return null;
        try {
            List<DocTemplate> list = jdbcTemplate.query(
                    "SELECT * FROM COMM_DOC_TEMPLATE WHERE BSFLAG = '0' AND PERFORATION_METHOD = ? "
                            + "ORDER BY USE_COUNT DESC, SORT_NO",
                    rowMapper, method.trim());
            if (list != null && !list.isEmpty()) {
                DocTemplate t = fillMissing(list.get(0));
                t.setNodeCount(parseSections(t.getSectionsJson()).size());
                return t;
            }
        } catch (DataAccessException e) {
            log.warn("按射孔方式查询模板失败（可能尚未执行 ALTER）: {}", e.getMessage());
        }
        return null;
    }

    /** 使用次数 +1（失败不抛，计数不是关键路径） */
    public void increaseUseCount(String templateId) {
        if (isBlank(templateId)) return;
        try {
            jdbcTemplate.update(
                    "UPDATE COMM_DOC_TEMPLATE SET USE_COUNT = NVL(USE_COUNT, 0) + 1 "
                            + "WHERE TEMPLATE_ID = ?", templateId);
        } catch (DataAccessException e) {
            log.warn("模板使用次数自增失败 templateId={}: {}", templateId, e.getMessage());
        }
    }

    /**
     * 新增/更新射孔方式模板的元信息（文件上传成功后由控制器调用）。
     *
     * <p>同一射孔方式已有有效模板时做「覆盖更新」：复用原 {@code TEMPLATE_ID}，
     * 只替换 FILE_ID / FILE_NAME / FILE_SIZE 与可编辑字段，避免列表出现多条。
     *
     * @param method        射孔方式
     * @param templateName  模板名称
     * @param fileId        文档中心 fileId
     * @param fileName      文件名
     * @param fileSize      字节数
     * @param remark        备注
     * @param userId        操作人
     * @return 落库后的模板
     */
    public DocTemplate savePerforationTemplate(String method, String templateName,
                                               String fileId, String fileName, long fileSize,
                                               String remark, String userId) {
        String m = method == null ? "" : method.trim();
        if (!PERFORATION_METHODS.contains(m)) {
            throw new IllegalArgumentException("不支持的射孔方式：" + method
                    + "，可选：" + String.join("/", PERFORATION_METHODS));
        }
        String uid = isBlank(userId) ? DEFAULT_USER : userId.trim();
        String name = isBlank(templateName) ? (m + "压裂工程设计模板") : templateName.trim();

        DocTemplate exist = getByPerforationMethod(m);
        if (exist != null) {
            jdbcTemplate.update(
                    "UPDATE COMM_DOC_TEMPLATE SET TEMPLATE_NAME = ?, FILE_ID = ?, FILE_NAME = ?, "
                            + "FILE_SIZE = ?, REMARK = ?, STATUS = '1', USE_COUNT = 0, "
                            + "UPDATE_USER = ?, UPDATE_DATE = SYSDATE, BSFLAG = '0' "
                            + "WHERE TEMPLATE_ID = ?",
                    cut(name, 200), cut(fileId, 32), cut(fileName, 255), fileSize,
                    cut(remark, 500), cut(uid, 64), exist.getTemplateId());
            log.info("射孔方式模板已更新：method={}, templateId={}, fileId={}",
                    m, exist.getTemplateId(), fileId);
            return getByPerforationMethod(m);
        }

        String templateId = genTemplateId();
        // TEMPLATE_CODE 用 PERF-<序号>，与 FRACTURING-1 之类互不冲突
        String code = "PERF-" + m;
        jdbcTemplate.update(
                "INSERT INTO COMM_DOC_TEMPLATE (TEMPLATE_ID, TEMPLATE_CODE, TEMPLATE_NAME, DOC_TYPE, "
                        + "HEADER_TEXT, FOOTER_TEXT, TOC_ENABLED, TOC_DEPTH, SORT_NO, IS_DEFAULT, "
                        + "USER_ID, REMARK, BSFLAG, CREATE_USER, UPDATE_USER, CREATE_DATE, UPDATE_DATE, "
                        + "PERFORATION_METHOD, FILE_ID, FILE_NAME, FILE_SIZE, STATUS, USE_COUNT) "
                        + "VALUES (?, ?, ?, 'FRACTURING', ?, ?, '1', 3, ?, '0', ?, ?, '0', ?, ?, SYSDATE, SYSDATE, "
                        + "?, ?, ?, ?, '1', 0)",
                cut(templateId, 64), cut(code, 64), cut(name, 200),
                "{#wellName}井压裂工程设计", "第 {#page} 页 共 {#pages} 页",
                10 + PERFORATION_METHODS.indexOf(m),
                cut(uid, 64), cut(remark, 500), cut(uid, 64), cut(uid, 64),
                cut(m, 32), cut(fileId, 32), cut(fileName, 255), fileSize);
        log.info("射孔方式模板已新增：method={}, templateId={}, fileId={}", m, templateId, fileId);
        return getByPerforationMethod(m);
    }

    /**
     * 保存「模板批注生成」用的模板（落 {@code COMM_DOC_TEMPLATE}，TEMPLATE_CODE 前缀 {@code ANNO-}）。
     *
     * <p>为什么不复用 {@link #savePerforationTemplate}：那个方法按射孔方式去重
     * （同一种射孔方式只保留一份），而批注模板是「用户可以有多份」的 ——
     * 不同井组、不同版式都要共存。这里每次上传都新增一条，
     * 用 {@link #ANNO_CODE_PREFIX} 与射孔模板在列表里区分开。
     *
     * @param templateName 模板名称，空则用文件名去扩展名
     * @param fileId       文档中心 FILE_ID
     * @param nodeCount    该模板识别到的章节数（前端展示用，可为 null）
     * @param remark       备注
     * @param userId       上传人
     */
    public DocTemplate saveAnnotationTemplate(String templateName, String fileId, String fileName,
                                              long fileSize, Integer nodeCount,
                                              String remark, String userId) {
        if (isBlank(fileId)) throw new IllegalArgumentException("fileId 不能为空");
        String uid = isBlank(userId) ? DEFAULT_USER : userId.trim();
        String name = isBlank(templateName)
                ? (isBlank(fileName) ? "批注模板" : fileName.replaceAll("\\.[Dd][Oo][Cc][Xx]$", ""))
                : templateName.trim();

        String templateId = genTemplateId();
        String code = ANNO_CODE_PREFIX + System.currentTimeMillis();

        // ⚠️ COMM_DOC_TEMPLATE 里**没有 NODE_COUNT / SECTION_COUNT 列**（实测列清单：27 列，
        // 章节相关只有 SECTIONS_JSON / FONTS_JSON / COVER_JSON / PAGE_JSON）。
        // 直接插 NODE_COUNT 会被达梦报「无效的列名[NODE_COUNT]」，异常还要绕一圈才到前端。
        // 这里把章节数塞进 SECTIONS_JSON 的一个极简结构里，既不建新列，也能给列表页显示用。
        String sectionsJson = "{\"nodeCount\":" + (nodeCount == null ? 0 : nodeCount) + "}";

        jdbcTemplate.update(
                "INSERT INTO COMM_DOC_TEMPLATE (TEMPLATE_ID, TEMPLATE_CODE, TEMPLATE_NAME, DOC_TYPE, "
                        + "SECTIONS_JSON, HEADER_TEXT, FOOTER_TEXT, TOC_ENABLED, TOC_DEPTH, SORT_NO, IS_DEFAULT, "
                        + "USER_ID, REMARK, BSFLAG, CREATE_USER, UPDATE_USER, CREATE_DATE, UPDATE_DATE, "
                        + "FILE_ID, FILE_NAME, FILE_SIZE, STATUS, USE_COUNT) "
                        + "VALUES (?, ?, ?, 'FRACTURING', ?, ?, ?, '1', 3, 900, '0', "
                        + "?, ?, '0', ?, ?, SYSDATE, SYSDATE, ?, ?, ?, '1', 0)",
                cut(templateId, 64), cut(code, 64), cut(name, 200), sectionsJson,
                "{#wellName}井压裂工程设计", "第 {#page} 页 共 {#pages} 页",
                cut(uid, 64), cut(remark, 500), cut(uid, 64), cut(uid, 64),
                cut(fileId, 32), cut(fileName, 255), fileSize);
        log.info("批注模板已新增：templateId={}, code={}, fileId={}, 章节数={}",
                templateId, code, fileId, nodeCount);
        return queryOne(
                "SELECT * FROM COMM_DOC_TEMPLATE WHERE TEMPLATE_ID = ?", "批注模板按主键回查", templateId);
    }

    /**
     * 只列「批注模板」，供批注生成页选模板用。
     *
     * <p>双重过滤：code 前缀 {@code ANNO-} + {@code PERFORATION_METHOD IS NULL}。
     * 射孔模板一定带射孔方式（PERF-全程固井 等），批注模板不带；
     * 只按前缀过滤的话，万一有人手工往库里塞了条 PERF- 前缀的批注模板，
     * 用户在批注页就会选到射孔模板，生成的文档结构完全对不上。
     */
    public List<DocTemplate> listAnnotationTemplates() {
        try {
            List<DocTemplate> list = jdbcTemplate.query(
                    "SELECT * FROM COMM_DOC_TEMPLATE WHERE BSFLAG = '0' "
                            + "AND TEMPLATE_CODE LIKE ? AND PERFORATION_METHOD IS NULL "
                            + "ORDER BY CREATE_DATE DESC",
                    rowMapper, ANNO_CODE_PREFIX + "%");
            if (list != null) {
                for (DocTemplate t : list) {
                    // 章节数存在 SECTIONS_JSON 里（表无 NODE_COUNT 列），这里回填给前端显示
                    t.setNodeCount(parseSections(t.getSectionsJson()).size());
                }
            }
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            log.warn("查询批注模板失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 列出「平台内置压裂设计模板」—— 即模板管理里那 3 份整本压裂工程设计：
     * 全程固井 / 半程固井 / 滑套压裂。
     *
     * <p>与 {@link #listAnnotationTemplates()} 互为补集：
     * <ul>
     *   <li>本方法：{@code TEMPLATE_CODE LIKE 'PERF-%'} <b>且</b> {@code PERFORATION_METHOD 非空}；</li>
     *   <li>批注模板：{@code LIKE 'ANNO-%'} 且 {@code PERFORATION_METHOD IS NULL}。</li>
     * </ul>
     * 两个条件都要判 —— 只按前缀会漏掉「以后有人手工塞进来的 PERF- 批注模板」，
     * 只按射孔方式会漏掉「射孔方式留空的历史数据」。
     *
     * <p>用途：批注生成页的「平台模板」来源。用户不必先上传模板，
     * 直接选一份内置的整本压裂设计即可开始逐章节批注生成。
     */
    public List<DocTemplate> listPresetFracturingTemplates() {
        try {
            List<DocTemplate> list = jdbcTemplate.query(
                    "SELECT * FROM COMM_DOC_TEMPLATE WHERE BSFLAG = '0' "
                            + "AND TEMPLATE_CODE LIKE ? AND PERFORATION_METHOD IS NOT NULL "
                            + "ORDER BY SORT_NO, CREATE_DATE",
                    rowMapper, PERF_CODE_PREFIX + "%");
            if (list != null) {
                for (DocTemplate t : list) {
                    // 章节数存在 SECTIONS_JSON 里（表无 NODE_COUNT 列），回填给前端显示。
                    // 内置模板的 SECTIONS_JSON 通常是空的（没人解析过），此时保持 0，
                    // 前端不要拿 0 当「没有章节」拦生成 —— 只有真正解析后才知道节数。
                    t.setNodeCount(parseSections(t.getSectionsJson()).size());
                }
            }
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            log.warn("查询平台压裂模板失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    /** 更新模板可编辑字段（名称 / 状态 / 备注 / 排序） */
    public void updateMeta(String templateId, String templateName, String status,
                           String remark, Integer sortNo, String userId) {
        if (isBlank(templateId)) throw new IllegalArgumentException("templateId 不能为空");
        String uid = isBlank(userId) ? DEFAULT_USER : userId.trim();
        jdbcTemplate.update(
                "UPDATE COMM_DOC_TEMPLATE SET TEMPLATE_NAME = NVL(?, TEMPLATE_NAME), "
                        + "STATUS = NVL(?, STATUS), REMARK = NVL(?, REMARK), "
                        + "SORT_NO = NVL(?, SORT_NO), UPDATE_USER = ?, UPDATE_DATE = SYSDATE "
                        + "WHERE TEMPLATE_ID = ?",
                isBlank(templateName) ? null : cut(templateName, 200),
                isBlank(status) ? null : status,
                remark == null ? null : cut(remark, 500),
                sortNo, cut(uid, 64), templateId);
    }

    /** 逻辑删除 */
    public void delete(String templateId, String userId) {
        if (isBlank(templateId)) throw new IllegalArgumentException("templateId 不能为空");
        String uid = isBlank(userId) ? DEFAULT_USER : userId.trim();
        jdbcTemplate.update(
                "UPDATE COMM_DOC_TEMPLATE SET BSFLAG = '1', UPDATE_USER = ?, UPDATE_DATE = SYSDATE "
                        + "WHERE TEMPLATE_ID = ?", cut(uid, 64), templateId);
    }

    /** 按主键取模板（含扩展列），查不到返回 null */
    public DocTemplate getById(String templateId) {
        if (isBlank(templateId)) return null;
        try {
            List<DocTemplate> list = jdbcTemplate.query(
                    "SELECT * FROM COMM_DOC_TEMPLATE WHERE BSFLAG = '0' AND TEMPLATE_ID = ?",
                    rowMapper, templateId);
            if (list != null && !list.isEmpty()) return list.get(0);
        } catch (DataAccessException e) {
            log.warn("按 ID 查询模板失败: {}", e.getMessage());
        }
        return null;
    }

    /** TEMPLATE_ID 生成：TPL + 12 位时间 + 4 位随机 */
    private String genTemplateId() {
        String ts = new java.text.SimpleDateFormat("yyyyMMddHHmm").format(new java.util.Date());
        String rnd = String.format("%04d", new java.util.Random().nextInt(10000));
        return "TPL" + ts + rnd;
    }

    private static String cut(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, max);
    }

    /* ============================================================
     *  内置模板
     * ============================================================ */

    /**
     * 把内置 JSON 反序列化成 {@link DocTemplate}。
     */
    public DocTemplate builtinTemplate() {
        DocTemplate t = new DocTemplate();
        t.setTemplateId("TPL_fracturing_builtin");
        t.setTemplateCode(BUILTIN_CODE);
        t.setTemplateName("水力压裂分段改造工程设计书（内置默认）");
        t.setDocType("FRACTURING");
        t.setTocEnabled("1");
        t.setTocDepth(3);
        t.setSortNo(0);
        t.setIsDefault("1");
        t.setUserId(DEFAULT_USER);
        t.setBsflag("0");
        t.setHeaderText("{#wellName}井压裂工程设计");
        t.setFooterText("第 {#page} 页 共 {#pages} 页");
        if (builtinJson != null) {
            try {
                JsonNode root = objectMapper.readTree(builtinJson);
                t.setSectionsJson(nodeToStr(root.get("sections")));
                t.setFontsJson(nodeToStr(root.get("fonts")));
                t.setCoverJson(nodeToStr(root.get("cover")));
                t.setPageJson(nodeToStr(root.get("page")));
                if (root.hasNonNull("headerText")) t.setHeaderText(root.get("headerText").asText());
                if (root.hasNonNull("footerText")) t.setFooterText(root.get("footerText").asText());
                if (root.hasNonNull("tocEnabled")) t.setTocEnabled(root.get("tocEnabled").asText());
                if (root.hasNonNull("tocDepth")) t.setTocDepth(root.get("tocDepth").asInt());
            } catch (Exception e) {
                log.error("解析内置模板 JSON 失败: {}", e.getMessage());
            }
        }
        return t;
    }

    /**
     * 用内置模板补齐库里为空的 JSON 字段，并**补全缺失的章节节点**。
     *
     * <p>为什么需要补节点：{@code COMM_DOC_TEMPLATE.SECTIONS_JSON} 是历史快照，
     * 早于批注模板（{@code 压裂工程设计方案智能生成-模板梳理-1011-批注优化版-v2.docx}）
     * 的最近一次结构调整。实测库里 FRACTURING-1 只有 31 个节点，缺
     * {@code C1-6 效果预测}、{@code C8-4-1 井控提示}、{@code C8-4-2 现场井控风险提示}、
     * {@code C8-4-3 压裂井口与管线应急处置}，且一级标题写成「基础数据」（批注模板是「基本数据」）。
     * 缺节点会直接导致：语义路由把内容投递到一个**不存在的骨架章节**，
     * 该内容被静默丢弃 → 导出成品里「效果预测」「井控提示」整节消失（实测）。
     *
     * <p>处理方式：以内置（批注）骨架为准 ——
     * <ol>
     *   <li>库里缺的 key 按内置骨架的顺序插回原位；</li>
     *   <li>库里某 key 的标题为内置标题的「子串」（{@code 基础数据} ⊂ {@code 基本数据}）时，
     *       以内置标题为准；</li>
     *   <li>库里有、内置没有的节点保留（业务可能自加了章节）；</li>
     *   <li>最后统一重排 {@code order}，保证与文档顺序一致。</li>
     * </ol>
     * 数据库只读（SQL 执行接口仅放行 SELECT），因此用「读取时自愈」代替改库。
     */
    private DocTemplate fillMissing(DocTemplate t) {
        DocTemplate b = builtinTemplate();
        if (isBlank(t.getSectionsJson())) t.setSectionsJson(b.getSectionsJson());
        if (isBlank(t.getFontsJson())) t.setFontsJson(b.getFontsJson());
        if (isBlank(t.getCoverJson())) t.setCoverJson(b.getCoverJson());
        if (isBlank(t.getPageJson())) t.setPageJson(b.getPageJson());
        if (isBlank(t.getHeaderText())) t.setHeaderText(b.getHeaderText());
        if (isBlank(t.getFooterText())) t.setFooterText(b.getFooterText());
        if (isBlank(t.getTocEnabled())) t.setTocEnabled(b.getTocEnabled());
        if (t.getTocDepth() == null || t.getTocDepth() <= 0) t.setTocDepth(b.getTocDepth());
        t.setSectionsJson(mergeSectionsWithBuiltin(t.getSectionsJson(), b.getSectionsJson()));
        return t;
    }

    /**
     * 把库里骨架与内置（批注）骨架合并：以库里顺序为骨架，插入缺失节点、修正被截断的标题。
     *
     * @param dbJson      库里的 SECTIONS_JSON
     * @param builtinJson 内置（== 批注模板）SECTIONS_JSON
     * @return 合并后的 JSON；任一侧解析失败则原样返回 {@code dbJson}
     */
    private String mergeSectionsWithBuiltin(String dbJson, String builtinJson) {
        if (isBlank(dbJson) || isBlank(builtinJson) || dbJson.equals(builtinJson)) return dbJson;
        try {
            JsonNode dbRoot = objectMapper.readTree(dbJson);
            JsonNode biRoot = objectMapper.readTree(builtinJson);
            if (!dbRoot.isArray() || !biRoot.isArray()) return dbJson;

            List<JsonNode> dbList = new ArrayList<>();
            for (JsonNode n : dbRoot) dbList.add(n);
            List<JsonNode> biList = new ArrayList<>();
            for (JsonNode n : biRoot) biList.add(n);

            // 内置 key → 节点
            java.util.Map<String, JsonNode> biByKey = new java.util.LinkedHashMap<>();
            for (JsonNode n : biList) {
                String k = n.path("key").asText("");
                if (!k.isEmpty()) biByKey.put(k, n);
            }
            // 库 key → 原节点
            java.util.Map<String, JsonNode> dbByKey = new java.util.LinkedHashMap<>();
            for (JsonNode n : dbList) {
                String k = n.path("key").asText("");
                if (!k.isEmpty()) dbByKey.put(k, n);
            }

            List<ObjectNode> merged = new ArrayList<>();
            int added = 0, fixed = 0;
            // 以**内置骨架的先后顺序**为主干逐个回放：
            //   内置有、库里也有 → 用库里的节点（保留库里自定义字段），标题/编号按内置校正；
            //   内置有、库里没有 → 整棵子树按内置原位置补进来（这才是「补在正确位置」）。
            // 旧实现按「库里顺序遍历 + 找内置下一个已有 key」插入，新节点会被挂到
            // 上一个已存在节点之后（实测 6、效果预测 被插到 一、基础数据 紧后），
            // 导致目录与正文顺序错乱。
            for (JsonNode biNode : biList) {
                String k = biNode.path("key").asText("");
                if (k.isEmpty()) continue;
                JsonNode dbNode = dbByKey.get(k);
                if (dbNode != null) {
                    ObjectNode copy = ((ObjectNode) dbNode).deepCopy();
                    String biTitle = biNode.path("title").asText("");
                    String dbTitle = copy.path("title").asText("");
                    // 标题不一致（「基础数据」↔「基本数据」）→ 以批注模板为准
                    if (!biTitle.isEmpty() && !dbTitle.equals(biTitle)) {
                        copy.put("title", biTitle);
                        fixed++;
                    }
                    // 编号 / 级别若与批注模板不一致，以批注模板为准
                    if (biNode.has("no") && !biNode.path("no").asText("").equals(copy.path("no").asText(""))) {
                        copy.put("no", biNode.path("no").asText(""));
                    }
                    if (biNode.has("level") && biNode.path("level").asInt() != copy.path("level").asInt(0)) {
                        copy.put("level", biNode.path("level").asInt());
                    }
                    merged.add(copy);
                } else {
                    merged.add(((ObjectNode) biNode).deepCopy());
                    added++;
                }
            }
            // 库里存在但内置没有的节点（人工新增章节）→ 追加到末尾，不丢失
            for (JsonNode dbNode : dbList) {
                String k = dbNode.path("key").asText("");
                if (k.isEmpty() || biByKey.containsKey(k)) continue;
                merged.add(((ObjectNode) dbNode).deepCopy());
            }

            for (int i = 0; i < merged.size(); i++) merged.get(i).put("order", i + 1);
            log.info("模板骨架自愈: 补入 {} 个缺失节点、修正 {} 个标题（库 {} → 合并后 {}）",
                    added, fixed, dbList.size(), merged.size());
            ArrayNode arr = objectMapper.createArrayNode();
            for (ObjectNode o : merged) arr.add(o);
            return arr.toString();
        } catch (Exception e) {
            log.warn("模板骨架合并失败，原样使用库中定义: {}", e.getMessage());
            return dbJson;
        }
    }

    /** 在节点列表中按 key 找下标，未找到返回 -1。 */
    private static int indexOfKey(List<JsonNode> list, String key) {
        if (key == null || key.isEmpty()) return -1;
        for (int i = 0; i < list.size(); i++) {
            if (key.equals(list.get(i).path("key").asText(""))) return i;
        }
        return -1;
    }

    /** 由 key 推父 key：{@code C8-4-1 → C8-4}，{@code C8-4 → C8}，{@code C8 → null}。 */
    @SuppressWarnings("unused")
    private static String parentKeyOf(String key) {
        if (key == null) return null;
        int i = key.lastIndexOf('-');
        return i <= 0 ? null : key.substring(0, i);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String nodeToStr(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return node.toString();
    }

    /* ============================================================
     *  JSON 解析辅助（供 WordExportService 复用）
     * ============================================================ */

    /**
     * 把章节骨架 JSON 解析为有序节点列表；解析失败返回空列表。
     * 每个节点保留 {@code key / no / title / level / order / boilerplate}。
     *
     * <p>除标准数组形态（{@code [{...},{...}]}）外，还兼容一种极简对象形态
     * {@code {"nodeCount":N}} —— 批注模板上传时把「章节数」存在这里（表里没有
     * NODE_COUNT 列），此时生成 N 个空节点占位，让调用方拿到的
     * {@code .size()} 就是正确的章节数。不兼容这一支的话，批注模板在列表里
     * 章节数恒定显示 0，用户会以为模板没解析成功。
     */
    public List<JsonNode> parseSections(String sectionsJson) {
        List<JsonNode> out = new ArrayList<>();
        if (isBlank(sectionsJson)) return out;
        try {
            JsonNode root = objectMapper.readTree(sectionsJson);
            if (root != null && root.isArray()) {
                for (JsonNode n : root) out.add(n);
            } else if (root != null && root.isObject() && root.has("nodeCount")) {
                int cnt = root.path("nodeCount").asInt(0);
                for (int i = 0; i < cnt; i++) {
                    out.add(objectMapper.createObjectNode());
                }
            }
        } catch (Exception e) {
            log.error("解析章节骨架 JSON 失败: {}", e.getMessage());
        }
        return out;
    }

    /** 解析 JSON 对象；失败返回空对象（不会返回 null，调用方免判空）。 */
    public ObjectNode parseObject(String json) {
        if (isBlank(json)) return objectMapper.createObjectNode();
        try {
            JsonNode n = objectMapper.readTree(json);
            if (n instanceof ObjectNode) return (ObjectNode) n;
        } catch (Exception e) {
            log.error("解析模板 JSON 失败: {}", e.getMessage());
        }
        return objectMapper.createObjectNode();
    }

    public ObjectMapper mapper() {
        return objectMapper;
    }
}
