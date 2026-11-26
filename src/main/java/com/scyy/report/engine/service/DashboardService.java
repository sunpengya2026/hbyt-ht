package com.scyy.report.engine.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 首页驾驶舱聚合服务。
 *
 * <p>把一个看板需要的三块数据（工作台井 / 文档进度 / 知识库）
 * 在服务端一次算好返回，避免前端为「知识库文档数」这类指标打十几个请求。
 *
 * <p><b>已下线</b>：原来的「压裂日动态」「机组作业动态」「区块覆盖」三块已于
 * 2026-11-14 按业务要求移除，不再查询也不再返回（详见文末「四、」注释）。
 *
 * <p>所有查询都对异常做了兜底：单个块失败只把该块置空并记录原因，
 * 不连带整张看板 500。这是看板类接口的底线要求。
 */
@Slf4j
@Service
public class DashboardService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RagFlowService ragFlowService;

    /** 有效行标记（各表统一：0 有效 / 1 逻辑删除） */
    private static final String BSFLAG_VALID = "0";

    private static final SimpleDateFormat DATE_FMT = new SimpleDateFormat("yyyy-MM-dd");

    /* ============================================================
     *  对外主入口
     * ============================================================ */

    /**
     * 驾驶舱总览。
     *
     * <p>只聚合三块：工作台井数 / 文档进度 / 知识库。原来的「压裂日动态」「机组作业动态」
     * 「区块覆盖」已按要求从前端首页移除，此处同步不再查询，省掉
     * DH_RPT_AF_DAILY（大表全表扫描 + 两次聚合）、机组动态表以及按区块 GROUP BY
     * 三份 SQL —— 原来每次刷新（含 30 秒自动刷新）都要跑一遍。
     *
     * <p>返回体不再包含 {@code fracturing} 键；{@code well.byBlock} 也不再下发。
     *
     * @return 三块数据 + 各自的取数状态，任何一块失败都不影响其它块
     */
    public Map<String, Object> overview() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", new Date());
        out.put("well", safe("工作台井数统计", this::wellStats));
        out.put("doc", safe("文档进度统计", this::docStats));
        out.put("knowledge", safe("知识库概览", this::knowledgeStats));
        return out;
    }

    /** 统一异常兜底：失败返回带 error 的空结构，而不是抛出去让整个接口挂掉 */
    private <T> Object safe(String what, java.util.function.Supplier<T> fn) {
        try {
            return fn.get();
        } catch (Exception e) {
            log.warn("{} 失败: {}", what, e.getMessage(), e);
            Map<String, Object> err = new LinkedHashMap<>();
            // ★ M-03：不回显异常原文（达梦异常会带表名/列名/约束名，等于免费数据字典）
            err.put("error", what + "失败，请稍后重试（错误码 E-DASHBOARD-" + what + "）");
            return err;
        }
    }

    /* ============================================================
     *  一、工作台井数
     * ============================================================ */

    /**
     * 井数总量 + 按状态分布 + 按区块分布 + 最近新增的几口井。
     *
     * <p>状态取值见 COMM_WB_WELL.WELL_STATUS 注释：待生成/生成中/已生成/生成失败。
     * 老数据可能存在 NULL 或其它自定义值，这里统一归到「未标注」，
     * 保证「各状态之和 == 总数」这一眼能对得上。
     */
    private Map<String, Object> wellStats() {
        Map<String, Object> out = new LinkedHashMap<>();

        Integer total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM COMM_WB_WELL WHERE BSFLAG = ?",
                Integer.class, BSFLAG_VALID);
        out.put("total", total == null ? 0 : total);

        // 按状态分组。注意 WELL_STATUS 是 VARCHAR2，可能为 NULL
        List<Map<String, Object>> byStatus = jdbcTemplate.queryForList(
                "SELECT NVL(WELL_STATUS, '未标注') AS ST, COUNT(*) AS CNT "
                        + "FROM COMM_WB_WELL WHERE BSFLAG = ? GROUP BY WELL_STATUS",
                BSFLAG_VALID);
        List<Map<String, Object>> statusList = new ArrayList<>();
        int pending = 0, generating = 0, done = 0, failed = 0;
        for (Map<String, Object> r : byStatus) {
            String st = str(r.get("ST"));
            int cnt = num(r.get("CNT")).intValue();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("status", st);
            item.put("count", cnt);
            statusList.add(item);

            // 归类到四个看板口径里。老数据里「已生成」「已完成」混用过，一起算完成
            if (st.contains("失败")) failed += cnt;
            else if (st.contains("生成中")) generating += cnt;
            else if (st.contains("已生成") || st.contains("已完成") || st.contains("完成")) done += cnt;
            else pending += cnt;
        }
        // 排序：待生成 → 生成中 → 已生成 → 失败 → 其它，让看板顺序稳定
        statusList.sort(Comparator.comparingInt(m -> statusOrder(str(m.get("status")))));
        out.put("byStatus", statusList);
        out.put("pending", pending);
        out.put("generating", generating);
        out.put("done", done);
        out.put("failed", failed);

        // 注释掉「区块覆盖」：首页已不展示该面板，省一次 GROUP BY 查询。
        // 若以后要恢复，把下面这段放开即可（前端 well.byBlock 已同步删除）。
        // List<Map<String, Object>> byBlock = jdbcTemplate.queryForList(
        //         "SELECT NVL(WELL_BLOCK, '未标注') AS BLK, COUNT(*) AS CNT "
        //                 + "FROM COMM_WB_WELL WHERE BSFLAG = ? GROUP BY WELL_BLOCK "
        //                 + "ORDER BY COUNT(*) DESC",
        //         BSFLAG_VALID);
        // List<Map<String, Object>> blockList = new ArrayList<>();
        // for (int i = 0; i < byBlock.size() && i < 8; i++) {
        //     Map<String, Object> r = byBlock.get(i);
        //     String blk = str(r.get("BLK"));
        //     Map<String, Object> item = new LinkedHashMap<>();
        //     item.put("block", blk.isEmpty() ? "未标注区块" : blk);
        //     item.put("count", num(r.get("CNT")).intValue());
        //     blockList.add(item);
        // }
        // out.put("byBlock", blockList);

        // 最近加入工作台的井（列表里给个「最新动态」用）
        List<Map<String, Object>> recent = jdbcTemplate.queryForList(
                "SELECT WELL_NAME, WELL_BLOCK, WELL_TYPE, WELL_STATUS, CREATE_DATE "
                        + "FROM COMM_WB_WELL WHERE BSFLAG = ? ORDER BY CREATE_DATE DESC",
                BSFLAG_VALID);
        List<Map<String, Object>> recentList = new ArrayList<>();
        for (int i = 0; i < recent.size() && i < 5; i++) {
            Map<String, Object> r = recent.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("wellName", str(r.get("WELL_NAME")));
            item.put("wellBlock", str(r.get("WELL_BLOCK")));
            item.put("wellType", str(r.get("WELL_TYPE")));
            item.put("wellStatus", str(r.get("WELL_STATUS")));
            item.put("createDate", fmt(r.get("CREATE_DATE")));
            recentList.add(item);
        }
        out.put("recent", recentList);
        return out;
    }

    private int statusOrder(String st) {
        if (st.contains("待生成")) return 0;
        if (st.contains("生成中")) return 1;
        if (st.contains("已生成") || st.contains("已完成")) return 2;
        if (st.contains("失败")) return 3;
        return 9;
    }

    /* ============================================================
     *  二、文档进度
     * ============================================================ */

    /**
     * 文档数量统计。
     *
     * <p>两个口径一起给：
     * <ul>
     *   <li><b>按类型</b>（COMM_WB_WELL_DOC.DOC_TYPE）—— 地质设计 / 工程设计 / 模板 / 生成件 / 其它</li>
     *   <li><b>按来源</b>（DOC_SOURCE）—— MANUAL 手工上传 / GENERATED 系统生成 / MIGRATED 迁移。
     *       其中 GENERATED 就是「系统已生成完成的文档」数</li>
     * </ul>
     * 「待生成多少」用「井数 - 已产出生成件的井数」，而不是拿井状态硬凑——
     * 因为一口井可能有多份生成件、也可能被重复生成，按文档计数会重复。
     */
    private Map<String, Object> docStats() {
        Map<String, Object> out = new LinkedHashMap<>();

        // 只统计当前版本，历史版本不算「现有文档」
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM COMM_WB_WELL_DOC WHERE IS_CURRENT = '1'",
                Integer.class);
        out.put("total", total == null ? 0 : total);

        // 按类型
        List<Map<String, Object>> byType = jdbcTemplate.queryForList(
                "SELECT NVL(DOC_TYPE, 'OTHER') AS T, COUNT(*) AS CNT "
                        + "FROM COMM_WB_WELL_DOC WHERE IS_CURRENT = '1' GROUP BY DOC_TYPE");
        List<Map<String, Object>> typeList = new ArrayList<>();
        int generated = 0, manual = 0;
        for (Map<String, Object> r : byType) {
            String code = str(r.get("T"));
            int cnt = num(r.get("CNT")).intValue();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", code);
            // 类型中文名复用 WellDocumentService 的字典，避免两处维护
            item.put("label", WellDocumentService.DOC_TYPES.getOrDefault(code, code));
            item.put("count", cnt);
            typeList.add(item);
        }
        out.put("byType", typeList);

        // 按来源
        List<Map<String, Object>> bySource = jdbcTemplate.queryForList(
                "SELECT NVL(DOC_SOURCE, 'MANUAL') AS S, COUNT(*) AS CNT "
                        + "FROM COMM_WB_WELL_DOC WHERE IS_CURRENT = '1' GROUP BY DOC_SOURCE");
        List<Map<String, Object>> sourceList = new ArrayList<>();
        for (Map<String, Object> r : bySource) {
            String code = str(r.get("S"));
            int cnt = num(r.get("CNT")).intValue();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("source", code);
            item.put("label", sourceLabel(code));
            item.put("count", cnt);
            sourceList.add(item);
            if ("GENERATED".equalsIgnoreCase(code)) generated += cnt;
            else manual += cnt;
        }
        out.put("bySource", sourceList);
        out.put("generated", generated);
        out.put("manual", manual);

        // 已有「系统生成」文档的井数（去重）—— 这是驾驶舱「已完成」的唯一口径。
        //
        // 为什么必须是 DOC_SOURCE='GENERATED' 而不是「文档表里有记录就算完成」：
        //   · 手工上传的地质设计只是输入材料，不代表这份井的设计已经产出；
        //   · 文档表里存在无主记录（WB_WELL_ID 为空）和其它井的历史数据，
        //     若不与 COMM_WB_WELL 关联，会把测试井（如 WBTEST001）也算成已完成井，
        //     出现「已完成 3 口 / 总共 5 口」这种与工作台实际状态对不上的数字。
        // 因此这里用 IN 子查询限定为「工作台里真实存在的井」，口径才闭合。
        Integer wellWithDoc = jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT WB_WELL_ID) FROM COMM_WB_WELL_DOC "
                        + "WHERE IS_CURRENT = '1' AND DOC_SOURCE = 'GENERATED' "
                        + "AND WB_WELL_ID IN (SELECT WB_WELL_ID FROM COMM_WB_WELL WHERE BSFLAG = ?)",
                Integer.class, BSFLAG_VALID);
        int doneWells = wellWithDoc == null ? 0 : wellWithDoc;
        out.put("doneWells", doneWells);

        Integer wellTotal = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM COMM_WB_WELL WHERE BSFLAG = ?",
                Integer.class, BSFLAG_VALID);
        int wt = wellTotal == null ? 0 : wellTotal;
        out.put("wellTotal", wt);
        // 还没产出任何设计文档的井数 = 待生成
        out.put("pendingWells", Math.max(0, wt - doneWells));
        // 完成率按井算（按文档算会因为一井多件而虚高）
        out.put("doneRate", wt == 0 ? 0 : Math.round(doneWells * 1000.0 / wt) / 10.0);

        return out;
    }

    private String sourceLabel(String code) {
        if (code == null) return "未知";
        switch (code.toUpperCase()) {
            case "MANUAL": return "手工上传";
            case "GENERATED": return "系统生成";
            case "MIGRATED": return "迁移导入";
            default: return code;
        }
    }

    /* ============================================================
     *  三、知识库概览
     * ============================================================ */

    /**
     * 知识库数量 / 文档总数 / 分块总数 + 各库明细。
     *
     * <p>直接复用 {@link RagFlowService#listDatasets()} 的 documentCount / chunkCount，
     * 不再逐库拉文档列表——驾驶舱是首屏接口，多打十几个 HTTP 请求会把响应拖到几秒以上。
     * 知识库服务不可用时返回 available=false，前端展示「知识库服务不可用」而不是空白。
     */
    private Map<String, Object> knowledgeStats() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", ragFlowService.providerName());

        if (!ragFlowService.isEnabled()) {
            out.put("available", false);
            out.put("message", "知识库服务未启用（knowledge.provider 配置为空或 ragflow.enabled=false）");
            out.put("datasetCount", 0);
            out.put("docTotal", 0);
            out.put("chunkTotal", 0);
            out.put("datasets", new ArrayList<>());
            return out;
        }

        List<RagFlowService.RagDataset> list;
        try {
            list = ragFlowService.listDatasets();
        } catch (Exception e) {
            log.warn("读取知识库列表失败: {}", e.getMessage(), e);
            out.put("available", false);
            // ★ M-03：不回显异常原文（可能含内网 URL/凭据/栈信息）
            out.put("message", "知识库服务暂不可用，请稍后重试（错误码 E-KB-UNAVAILABLE）");
            out.put("datasetCount", 0);
            out.put("docTotal", 0);
            out.put("chunkTotal", 0);
            out.put("datasets", new ArrayList<>());
            return out;
        }

        int docTotal = 0, chunkTotal = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        for (RagFlowService.RagDataset d : list) {
            if (d == null) continue;
            int dc = d.getDocumentCount() == null ? 0 : d.getDocumentCount();
            int cc = d.getChunkCount() == null ? 0 : d.getChunkCount();
            docTotal += dc;
            chunkTotal += cc;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", d.getId());
            item.put("name", d.getName());
            item.put("documentCount", dc);
            item.put("chunkCount", cc);
            item.put("owner", d.getOwner());
            item.put("updateDate", d.getUpdateDate());
            items.add(item);
        }
        // 按文档数倒序，看板上最活跃的库排前面
        items.sort((a, b) -> Integer.compare(
                ((Number) b.get("documentCount")).intValue(),
                ((Number) a.get("documentCount")).intValue()));

        out.put("available", true);
        out.put("datasetCount", items.size());
        out.put("docTotal", docTotal);
        out.put("chunkTotal", chunkTotal);
        out.put("datasets", items);
        return out;
    }

    /* ============================================================
     *  四、压裂日动态 / 机组作业动态 —— 已下线
     * ============================================================
     *
     * 2026-11-14：按业务要求，首页「压裂日动态」「机组作业动态」「区块覆盖」
     * 三个面板全部移除，不再统计。原来的两个取数方法一并删除，避免 30 秒
     * 自动刷新时仍去打 DH_RPT_AF_DAILY / DH_UNIT_DAY_DYNAMIC 这两张大表。
     *
     * 若以后要恢复：从 git 历史找回 fracturingDaily() / buildUnitDynamics()，
     * 在 overview() 里重新 put("fracturing", safe("压裂日动态", this::fracturingDaily))，
     * 前端再从 cockpit.vue 的历史版本恢复对应面板即可。
     */

    /* ============================================================
     *  工具
     * ============================================================ */

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static BigDecimal num(Object o) {
        if (o == null) return BigDecimal.ZERO;
        if (o instanceof BigDecimal) return (BigDecimal) o;
        if (o instanceof Number) return new BigDecimal(o.toString());
        try {
            return new BigDecimal(String.valueOf(o).trim());
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }

    private static String fmt(Object o) {
        if (o == null) return "";
        if (o instanceof Timestamp) return DATE_FMT.format((Timestamp) o);
        if (o instanceof Date) return DATE_FMT.format((Date) o);
        return String.valueOf(o);
    }
}
