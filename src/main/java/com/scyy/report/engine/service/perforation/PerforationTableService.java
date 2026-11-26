package com.scyy.report.engine.service.perforation;

import com.alibaba.fastjson.JSON;
import com.scyy.report.engine.model.perforation.PerforationTableRecord;
import com.scyy.report.engine.model.perforation.PerforationTableSaveRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 分段射孔方案两张表的持久化服务。
 *
 * <p>主存储是结构化表（COMM_WB_POR_TABLE / COMM_WB_POR_ROW），xlsx/docx/csv
 * 都在下载时按需从结构化数据渲染，不做二次存储。
 *
 * <p>两张表：
 * <ul>
 *   <li>{@code SEG_PLAN}  —— 分段射孔方案计算（按段，9 列）</li>
 *   <li>{@code CRUSH_IDX} —— 煤岩破碎指数（按簇，12 列）</li>
 * </ul>
 *
 * <p>版本约定：同井同表类型每次保存 VERSION_NO + 1，并把上一版 IS_CURRENT 置 0。
 * 删除一律逻辑删除（BSFLAG = '1'）。
 */
@Slf4j
@Service
public class PerforationTableService {

    public static final String TYPE_SEG_PLAN = "SEG_PLAN";
    public static final String TYPE_CRUSH_IDX = "CRUSH_IDX";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /* ============================================================
     *  保存
     * ============================================================ */

    /**
     * 保存两张表（一次事务）。
     *
     * @param req 保存请求
     * @return 保存后的表头信息（两条记录：SEG_PLAN / CRUSH_IDX）
     */
    @Transactional
    public List<PerforationTableRecord> save(PerforationTableSaveRequest req) {
        if (req == null) throw new IllegalArgumentException("保存内容不能为空");
        if (blank(req.getWbWellId())) throw new IllegalArgumentException("工作台井号 ID 不能为空");

        boolean emptySeg = req.getSegPlan() == null || req.getSegPlan().isEmpty();
        boolean emptyCrush = req.getCrushIdx() == null || req.getCrushIdx().isEmpty();
        if (emptySeg && emptyCrush) {
            throw new IllegalArgumentException("两张表都没有数据，无需保存");
        }

        String uid = normUser(req.getUserId());
        Timestamp now = new Timestamp(System.currentTimeMillis());
        List<PerforationTableRecord> saved = new ArrayList<>();

        if (!emptySeg) {
            saved.add(saveOne(req, TYPE_SEG_PLAN, req.getSegPlan().size(), uid, now));
        }
        if (!emptyCrush) {
            saved.add(saveOne(req, TYPE_CRUSH_IDX, req.getCrushIdx().size(), uid, now));
        }

        log.info("保存射孔方案表: well={}, segPlan={}行, crushIdx={}行",
                req.getWellName(), req.getSegPlan() == null ? 0 : req.getSegPlan().size(),
                req.getCrushIdx() == null ? 0 : req.getCrushIdx().size());
        return saved;
    }

    /**
     * 保存单张表：先把旧的当前版本置为历史，再插入新的表头 + 明细。
     */
    private PerforationTableRecord saveOne(PerforationTableSaveRequest req, String tableType,
                                          int rowCount, String uid, Timestamp now) {
        int nextVer = currentVersion(req.getWbWellId(), tableType) + 1;

        // 旧的当前版本 → 历史版本
        jdbcTemplate.update(
                "UPDATE COMM_WB_POR_TABLE SET IS_CURRENT = '0', UPDATE_USER = ?, UPDATE_DATE = ? " +
                        "WHERE WB_WELL_ID = ? AND TABLE_TYPE = ? AND IS_CURRENT = '1' AND BSFLAG = '0'",
                uid, now, req.getWbWellId(), tableType);

        String tableId = genId("POR");
        int adjMse = TYPE_SEG_PLAN.equals(tableType)
                ? (int) req.getSegPlan().stream().filter(r -> Boolean.TRUE.equals(r.getMseAdjusted())).count()
                : countCrushAdjusted(req);
        int adjPkr = TYPE_SEG_PLAN.equals(tableType)
                ? (int) req.getSegPlan().stream().filter(r -> Boolean.TRUE.equals(r.getPackerAdjusted())).count()
                : 0;

        String dataJson = JSON.toJSONString(TYPE_SEG_PLAN.equals(tableType) ? req.getSegPlan() : req.getCrushIdx());

        jdbcTemplate.update(
                "INSERT INTO COMM_WB_POR_TABLE (TABLE_ID, WB_WELL_ID, WELL_NAME, TABLE_TYPE, VERSION_NO, IS_CURRENT, " +
                        " PERF_METHOD, AVOID_DISTANCE, MSE_THRESHOLD, MAX_SHIFT, ADJUST_MSE_CNT, ADJUST_PKR_CNT, " +
                        " ROW_COUNT, DATA_JSON, CRUSH_CHART_DOC_ID, CRUSH_CHART_FILE_NAME, REMARK, BSFLAG, CREATE_USER, CREATE_DATE) " +
                        "VALUES (?, ?, ?, ?, ?, '1', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '0', ?, ?)",
                tableId, req.getWbWellId(), blankToNull(req.getWellName()), tableType, nextVer,
                blankToNull(req.getPerforationMethod()), req.getAvoidDistance(), req.getMseThreshold(),
                req.getMaxShift(), adjMse, adjPkr, rowCount, dataJson,
                // 煤岩破碎指数图（用户上传）的文档引用：两张表都写同一份，
                // 这样任一表回读都能拿到图，不依赖「先读哪张表」
                blankToNull(req.getCrushChartDocId()), blankToNull(req.getCrushChartFileName()),
                blankToNull(req.getRemark()), uid, now);

        if (TYPE_SEG_PLAN.equals(tableType)) {
            insertSegPlanRows(tableId, req.getSegPlan(), uid, now);
        } else {
            insertCrushIdxRows(tableId, req.getCrushIdx(), uid, now);
        }

        PerforationTableRecord rec = new PerforationTableRecord();
        rec.setTableId(tableId);
        rec.setWbWellId(req.getWbWellId());
        rec.setWellName(req.getWellName());
        rec.setTableType(tableType);
        rec.setTableTypeName(typeName(tableType));
        rec.setVersionNo(nextVer);
        rec.setIsCurrent("1");
        rec.setPerforationMethod(req.getPerforationMethod());
        rec.setAvoidDistance(req.getAvoidDistance());
        rec.setMseThreshold(req.getMseThreshold());
        rec.setMaxShift(req.getMaxShift());
        rec.setAdjustMseCnt(adjMse);
        rec.setAdjustPackerCnt(adjPkr);
        rec.setRowCount(rowCount);
        rec.setCrushChartDocId(req.getCrushChartDocId());
        rec.setCrushChartFileName(req.getCrushChartFileName());
        rec.setRemark(req.getRemark());
        rec.setCreateUser(uid);
        rec.setCreateDate(fmt(now));
        rec.setUpdateDate(fmt(now));
        return rec;
    }

    private void insertSegPlanRows(String tableId, List<PerforationTableSaveRequest.SegPlanRow> rows,
                                   String uid, Timestamp now) {
        List<Object[]> batch = new ArrayList<>();
        int no = 0;
        for (PerforationTableSaveRequest.SegPlanRow r : rows) {
            no++;
            /*
             * 列顺序必须与 batchInsert 的 INSERT 严格一一对应：
             *   ROW_ID TABLE_ID TABLE_TYPE ROW_NO
             *   STAGE_NO CLUSTER_NO START_DEPTH END_DEPTH PERF_LENGTH CLUSTER_CNT
             *   CLUSTER_SPACING STAGE_SPACING MSE_ADJUSTED PKR_ADJUSTED ADJUST_REASON
             *   CASING_COLLAR
             *   TOP_MD BOTTOM_MD TVD THICKNESS MSE_VALUE CRUSH_INDEX PACKER_POS
             *   PERF_TYPE PERF_DIRECTION TOTAL_HC GAMMA_VALUE
             *   HOLE_DENSITY GUN_TYPE CHARGE_TYPE
             *   CREATE_USER CREATE_DATE
             *
             * ⚠️ PERF_TYPE / PERF_DIRECTION 在 SEG_PLAN 行里也要落：
             *   前端表 1「射孔方向 / 射孔方式」两列是可编辑的，用户改完保存，
             *   如果只存在 DATA_JSON 里而列上留空，回读（按列还原）时就丢了。
             *
             * ⚠️ PACKER_POS 同理，也必须落在段级行上：
             *   泵注程序要按段取「桥塞位置 = 封隔器位置」，而簇明细（CRUSH_IDX）
             *   在只做分段方案时是空的，段级再不存整条链路就断了。
             */
            batch.add(new Object[]{
                    genId("PR"), tableId, TYPE_SEG_PLAN, no,
                    r.getStageNo(), null,
                    r.getStartDepth(), r.getEndDepth(), r.getPerforationLength(),
                    r.getClusters(), r.getClusterSpacing(), r.getStageSpacing(),
                    yn(r.getMseAdjusted()), yn(r.getPackerAdjusted()), truncate(r.getRemark(), 500),
                    r.getCasingCollar(),
                    null, null, null, null, null, null, r.getPackerPosition(),
                    blankToNull(r.getPerforationType()), blankToNull(r.getPerforationDirection()),
                    null, null,
                    null, null, null,
                    uid, now,
                    // CLUSTER_SPACING_M（簇级间距）：段级行没有逐簇值，写 null
                    null
            });
        }
        batchInsert(batch);
    }

    private void insertCrushIdxRows(String tableId, List<PerforationTableSaveRequest.CrushIdxRow> rows,
                                    String uid, Timestamp now) {
        List<Object[]> batch = new ArrayList<>();
        int no = 0;
        for (PerforationTableSaveRequest.CrushIdxRow r : rows) {
            no++;
            // 破碎指数口径：等于 MSE 值（用户已确认延续现状）
            // 这里做一次兜底：前端没传 crushIndex 时用 mseValue 补上
            Double crush = r.getCrushIndex() != null ? r.getCrushIndex() : r.getMseValue();
            batch.add(new Object[]{
                    genId("PR"), tableId, TYPE_CRUSH_IDX, no,
                    r.getStageNo(), r.getClusterNo(),
                    null, null, null, null, null, null, null, null, null,
                    /*
                     * ⚠️ 这一位是 CASING_COLLAR，之前写死 null 是错的。
                     * 表 1「套管接箍位置」列按簇取值（每簇避让后落点邻近的那个接箍），
                     * 簇级不落库 → 回读只能拿段级值均摊，增删簇或换排序就错位。
                     */
                    r.getCasingCollar(),
                    r.getTopMD(), r.getBottomMD(), r.getTvd(), r.getThickness(),
                    r.getMseValue(), crush, r.getPackerPosition(),
                    blankToNull(r.getPerforationType()), blankToNull(r.getPerforationDirection()),
                    r.getTotalHydrocarbon(), r.getGammaValue(),
                    // 孔密/射孔枪/射孔弹：模板固定值兜底，前端未采集时也要落库，
                    // 否则导出回填后这三列会变成空。
                    r.getHoleDensity() != null ? r.getHoleDensity()
                            : PerforationTableSaveRequest.DEFAULT_HOLE_DENSITY,
                    blankToNull(r.getGunType()) != null ? r.getGunType()
                            : PerforationTableSaveRequest.DEFAULT_GUN_TYPE,
                    blankToNull(r.getChargeType()) != null ? r.getChargeType()
                            : PerforationTableSaveRequest.DEFAULT_CHARGE_TYPE,
                    uid, now,
                    /*
                     * CLUSTER_SPACING_M（簇级间距）—— 2026-11-15 第三次修订新增。
                     *
                     * 段级的 CLUSTER_SPACING 一段只有一个值，而逐簇口径下同段各簇
                     * 值本来就不同，必须簇级单独存一列；否则「生成 → 保存 → 重进页面」
                     * 会把逐簇值压成段级单值，用户看到的间距列全变成同一个数。
                     *
                     * 全表第 1 簇为 null → 页面/导出渲染「/」，与生成时一致。
                     */
                    r.getClusterSpacing()
            });
        }
        batchInsert(batch);
    }

    private void batchInsert(List<Object[]> batch) {
        if (batch.isEmpty()) return;
        String sql = "INSERT INTO COMM_WB_POR_ROW (ROW_ID, TABLE_ID, TABLE_TYPE, ROW_NO, " +
                " STAGE_NO, CLUSTER_NO, START_DEPTH, END_DEPTH, PERF_LENGTH, CLUSTER_CNT, " +
                " CLUSTER_SPACING, STAGE_SPACING, MSE_ADJUSTED, PKR_ADJUSTED, ADJUST_REASON, " +
                " CASING_COLLAR, " +
                " TOP_MD, BOTTOM_MD, TVD, THICKNESS, MSE_VALUE, CRUSH_INDEX, PACKER_POS, " +
                " PERF_TYPE, PERF_DIRECTION, TOTAL_HC, GAMMA_VALUE, " +
                " HOLE_DENSITY, GUN_TYPE, CHARGE_TYPE, " +
                " CREATE_USER, CREATE_DATE, CLUSTER_SPACING_M) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        jdbcTemplate.batchUpdate(sql, batch);
    }

    /* ============================================================
     *  查询
     * ============================================================ */

    /**
     * 查询某井当前版本的两张表（用于进页面自动回填）。
     *
     * @param wbWellId 工作台井号 ID
     * @return 最多两条记录（SEG_PLAN / CRUSH_IDX），没有则为空列表
     */
    public List<PerforationTableRecord> loadCurrent(String wbWellId) {
        List<PerforationTableRecord> result = new ArrayList<>();
        if (blank(wbWellId)) return result;

        List<Map<String, Object>> heads = jdbcTemplate.queryForList(
                "SELECT * FROM COMM_WB_POR_TABLE WHERE WB_WELL_ID = ? AND IS_CURRENT = '1' AND BSFLAG = '0' " +
                        "ORDER BY TABLE_TYPE", wbWellId);
        for (Map<String, Object> h : heads) {
            String tableId = str(h.get("TABLE_ID"));
            PerforationTableRecord rec = mapHead(h);
            // 只回填明细，DATA_JSON 不需要（前端要的是行）
            if (TYPE_SEG_PLAN.equals(rec.getTableType())) {
                rec.setSegPlan(loadSegPlanRows(tableId));
            } else if (TYPE_CRUSH_IDX.equals(rec.getTableType())) {
                rec.setCrushIdx(loadCrushIdxRows(tableId));
            }
            result.add(rec);
        }
        return result;
    }

    /**
     * 查询某井的保存历史（只有表头，不含明细）。
     */
    public List<PerforationTableRecord> listHistory(String wbWellId) {
        if (blank(wbWellId)) return new ArrayList<>();
        List<Map<String, Object>> heads = jdbcTemplate.queryForList(
                "SELECT * FROM COMM_WB_POR_TABLE WHERE WB_WELL_ID = ? AND BSFLAG = '0' " +
                        "ORDER BY CREATE_DATE DESC, TABLE_TYPE", wbWellId);
        List<PerforationTableRecord> list = new ArrayList<>();
        for (Map<String, Object> h : heads) list.add(mapHead(h));
        return list;
    }

    /**
     * 按表头 ID 加载完整记录（含明细），用于下载。
     */
    public PerforationTableRecord loadById(String tableId) {
        if (blank(tableId)) throw new IllegalArgumentException("表 ID 不能为空");
        List<Map<String, Object>> heads = jdbcTemplate.queryForList(
                "SELECT * FROM COMM_WB_POR_TABLE WHERE TABLE_ID = ? AND BSFLAG = '0'", tableId);
        if (heads.isEmpty()) throw new IllegalArgumentException("表格不存在或已删除: " + tableId);
        PerforationTableRecord rec = mapHead(heads.get(0));
        if (TYPE_SEG_PLAN.equals(rec.getTableType())) {
            rec.setSegPlan(loadSegPlanRows(tableId));
        } else {
            rec.setCrushIdx(loadCrushIdxRows(tableId));
        }
        return rec;
    }

    private List<PerforationTableSaveRequest.SegPlanRow> loadSegPlanRows(String tableId) {
        List<Map<String, Object>> list = jdbcTemplate.queryForList(
                "SELECT * FROM COMM_WB_POR_ROW WHERE TABLE_ID = ? AND BSFLAG = '0' ORDER BY ROW_NO", tableId);
        List<PerforationTableSaveRequest.SegPlanRow> rows = new ArrayList<>();
        for (Map<String, Object> m : list) {
            PerforationTableSaveRequest.SegPlanRow r = new PerforationTableSaveRequest.SegPlanRow();
            r.setStageNo(intOf(m.get("STAGE_NO")));
            r.setStartDepth(dbl(m.get("START_DEPTH")));
            r.setEndDepth(dbl(m.get("END_DEPTH")));
            r.setPerforationLength(dbl(m.get("PERF_LENGTH")));
            r.setClusters(intOf(m.get("CLUSTER_CNT")));
            r.setClusterSpacing(dbl(m.get("CLUSTER_SPACING")));
            r.setStageSpacing(dbl(m.get("STAGE_SPACING")));
            r.setMseAdjusted("1".equals(str(m.get("MSE_ADJUSTED"))));
            r.setPackerAdjusted("1".equals(str(m.get("PKR_ADJUSTED"))));
            r.setCasingCollar(dbl(m.get("CASING_COLLAR")));
            /*
             * 封隔器位置（段级）：PACKER_POS 这一列两种行类型都在用 ——
             * CRUSH_IDX 行存簇级封隔器位置（一簇一个），SEG_PLAN 行存段级
             * （该段首簇的值，供泵注程序取桥塞深度）。同一个列名，按行类型解释。
             */
            r.setPackerPosition(dbl(m.get("PACKER_POS")));
            // 表 1 的「射孔方向 / 射孔方式」两列：列级还原（历史数据列上为空时，
            // 由 AgentFieldExtractor 回落簇级值，不会因为老数据缺列就丢这一列）
            r.setPerforationType(str(m.get("PERF_TYPE")));
            r.setPerforationDirection(str(m.get("PERF_DIRECTION")));
            r.setRemark(str(m.get("ADJUST_REASON")));
            rows.add(r);
        }
        return rows;
    }

    private List<PerforationTableSaveRequest.CrushIdxRow> loadCrushIdxRows(String tableId) {
        List<Map<String, Object>> list = jdbcTemplate.queryForList(
                "SELECT * FROM COMM_WB_POR_ROW WHERE TABLE_ID = ? AND BSFLAG = '0' ORDER BY ROW_NO", tableId);
        List<PerforationTableSaveRequest.CrushIdxRow> rows = new ArrayList<>();
        for (Map<String, Object> m : list) {
            PerforationTableSaveRequest.CrushIdxRow r = new PerforationTableSaveRequest.CrushIdxRow();
            r.setStageNo(intOf(m.get("STAGE_NO")));
            r.setClusterNo(intOf(m.get("CLUSTER_NO")));
            r.setTopMD(dbl(m.get("TOP_MD")));
            r.setBottomMD(dbl(m.get("BOTTOM_MD")));
            r.setTvd(dbl(m.get("TVD")));
            r.setThickness(dbl(m.get("THICKNESS")));
            r.setMseValue(dbl(m.get("MSE_VALUE")));
            r.setCrushIndex(dbl(m.get("CRUSH_INDEX")));
            r.setPackerPosition(dbl(m.get("PACKER_POS")));
            r.setCasingCollar(dbl(m.get("CASING_COLLAR")));
            /*
             * 簇（段）间距（簇级）—— COMM_WB_POR_ROW.CLUSTER_SPACING_M。
             *
             * 2026-11-15 第三次修订新增列。历史行（该列加之前保存的）这里是 null，
             * 前端会回落为「/」；不要用段级 CLUSTER_SPACING 去兜底 ——
             * 段级值是「本段首簇」的间距，铺到段内每一簇等于把逐簇口径又压回段级，
             * 反而把「同段各簇间距不同」这个正确结果覆盖成错的。
             */
            r.setClusterSpacing(dbl(m.get("CLUSTER_SPACING_M")));
            r.setPerforationType(str(m.get("PERF_TYPE")));
            r.setPerforationDirection(str(m.get("PERF_DIRECTION")));
            r.setTotalHydrocarbon(dbl(m.get("TOTAL_HC")));
            r.setGammaValue(dbl(m.get("GAMMA_VALUE")));
            Double hd = dbl(m.get("HOLE_DENSITY"));
            r.setHoleDensity(hd != null ? hd : PerforationTableSaveRequest.DEFAULT_HOLE_DENSITY);
            String gun = str(m.get("GUN_TYPE"));
            r.setGunType(gun != null && !gun.trim().isEmpty()
                    ? gun : PerforationTableSaveRequest.DEFAULT_GUN_TYPE);
            String charge = str(m.get("CHARGE_TYPE"));
            r.setChargeType(charge != null && !charge.trim().isEmpty()
                    ? charge : PerforationTableSaveRequest.DEFAULT_CHARGE_TYPE);
            r.setRemark(str(m.get("REMARK")));
            rows.add(r);
        }
        return rows;
    }

    /**
     * 补齐「两张表」的明细数据。
     *
     * <p>{@link #loadById} 只按 tableType 加载其中一张（省一次查询）；
     * 但分段射孔方案表的渲染/导出同时要用到另一张表的数据：
     * <ul>
     *   <li>表 1 的行集来自 crushIdx（一簇一行）</li>
     *   <li>表 1 的段级属性（簇间距/段间距/接箍/方式）来自 segPlan</li>
     * </ul>
     * 单表导出时如果只加载了一张，另一张就是空 —— 表 1 会退化成「一段一行」
     * 并丢掉簇级列。这里按需把缺失的那张补上。
     *
     * <p>⚠️ 2026-11-14 修 bug：原判据写的是 {@code rec.getCrushIdx() == null}，
     * 而 {@link PerforationTableRecord} 里这两个字段<b>默认初始化为空 ArrayList</b>，
     * 永远不为 null → 整个补齐逻辑成了死代码。表现：按 SEG_PLAN 的 tableId 下载，
     * 表 1 退化成 12 段 12 行、簇号恒为 1、垂深/封隔器全空。
     * 现改为 {@code isEmpty()} 判空。
     *
     * <p>定位口径：优先取<b>同一版本号</b>的另一张表（一次保存产生一对）；
     * 同版本找不到时退回该井当前的另一张表。
     */
    public void fillBothTables(PerforationTableRecord rec) {
        if (rec == null) throw new IllegalArgumentException("表格记录不能为空");
        if (blank(rec.getWbWellId())) return;

        boolean needSeg = rec.getSegPlan() == null || rec.getSegPlan().isEmpty();
        boolean needCrush = rec.getCrushIdx() == null || rec.getCrushIdx().isEmpty();
        // 破碎指数图（用户上传）的引用也可能需要从另一张表补过来
        boolean needChart = blank(rec.getCrushChartDocId());
        if (!needSeg && !needCrush && !needChart) return;
        log.debug("[fillBoth] 需补齐: tableId={}, type={}, v={}, needSeg={}, needCrush={}, needChart={}",
                rec.getTableId(), rec.getTableType(), rec.getVersionNo(), needSeg, needCrush, needChart);

        /*
         * 先按「同井 + 同版本号」定位同一次保存的另一张表，再按「该井当前版本」兜底。
         *
         * 🔴 2026-11-16 修（两次踩坑，务必按此顺序写）：
         *   VERSION_NO 是<b>按 TABLE_TYPE 分别自增</b>的（saveOne 里
         *   currentVersion(wbWellId, tableType) + 1），所以同一次保存产出的
         *   SEG_PLAN 与 CRUSH_IDX 版本号天然不同（实测 12 与 9）。
         *
         *   坑 A：只查同版本号 → 命中的永远只有<b>本表自己</b> → 另一张表补不上。
         *   坑 B：先判 heads.isEmpty() 再滤自己 → 同版本查到自己时 heads 非空，
         *         兜底分支进不去；滤完变空 → 一条候选都没有，表现与坑 A 完全相同。
         *         这正是第二次踩的坑：日志打出「候选表(已滤本表)=0 条」。
         *
         *   正确顺序 = 查同版本 → <b>立即滤掉自己</b> → 还为空才查当前版本 → 再滤自己。
         */
        List<Map<String, Object>> heads = new ArrayList<>();
        if (rec.getVersionNo() != null) {
            heads = jdbcTemplate.queryForList(
                    "SELECT * FROM COMM_WB_POR_TABLE WHERE WB_WELL_ID = ? AND VERSION_NO = ? AND BSFLAG = '0'",
                    rec.getWbWellId(), rec.getVersionNo());
        }
        removeSelf(heads, rec.getTableId());

        if (heads.isEmpty()) {
            heads = jdbcTemplate.queryForList(
                    "SELECT * FROM COMM_WB_POR_TABLE WHERE WB_WELL_ID = ? AND IS_CURRENT = '1' AND BSFLAG = '0'",
                    rec.getWbWellId());
            removeSelf(heads, rec.getTableId());
        }
        /*
         * 留着这行日志：本方法最难的坑就是「候选表 0 条」，而它在页面上
         * 看不出来（页面簇级列由前端从 segPlan 回填），只有导出时才露馅。
         * 一行日志能直接把「候选为 0」和「候选有但类型不匹配」区分开。
         */
        log.debug("[fillBoth] 候选表(已滤本表)={} 条: {}", heads.size(),
                heads.stream().map(h -> str(h.get("TABLE_ID")) + "/" + str(h.get("TABLE_TYPE")))
                        .collect(java.util.stream.Collectors.toList()));

        for (Map<String, Object> h : heads) {
            String tableId = str(h.get("TABLE_ID"));
            String tableType = str(h.get("TABLE_TYPE"));
            if (tableId == null || tableId.equals(rec.getTableId())) continue;

            /*
             * 煤岩破碎指数图（用户上传）的引用：本次读到的表头没有图、
             * 而同一次保存的另一张表有时，补过来。
             *
             * 正常保存两张表都会写同一份，这里只在「历史数据 / 两次分开保存」
             * 的情况下兜底 —— 否则用户会看到「表 2 有图、表 1 没图」的割裂状态。
             */
            if (blank(rec.getCrushChartDocId())) {
                String docId = str(h.get("CRUSH_CHART_DOC_ID"));
                if (!blank(docId)) {
                    rec.setCrushChartDocId(docId);
                    rec.setCrushChartFileName(str(h.get("CRUSH_CHART_FILE_NAME")));
                    needChart = false;
                    log.info("[fillBoth] 已补齐破碎指数图引用（{}，来自 {}）", docId, tableId);
                }
            }

            if (TYPE_SEG_PLAN.equals(tableType) && needSeg) {
                rec.setSegPlan(loadSegPlanRows(tableId));
                needSeg = false;
                log.info("[fillBoth] 已补齐 segPlan（{} 行，来自 {}）",
                        rec.getSegPlan().size(), tableId);
            } else if (TYPE_CRUSH_IDX.equals(tableType) && needCrush) {
                rec.setCrushIdx(loadCrushIdxRows(tableId));
                needCrush = false;
                log.info("[fillBoth] 已补齐 crushIdx（{} 行，来自 {}）",
                        rec.getCrushIdx().size(), tableId);
            }
            if (!needSeg && !needCrush && !needChart) break;
        }
    }

    /**
     * 从表头列表里剔掉指定 tableId 的那一条（原地修改）。
     *
     * <p>抽成方法是为了让 {@link #fillBothTables} 里两次查询后都能<b>立即</b>过滤，
     * 避免「先判空、后过滤」导致兜底分支进不去（见该方法的注释）。
     */
    private void removeSelf(List<Map<String, Object>> heads, String selfTableId) {
        if (heads == null || heads.isEmpty() || blank(selfTableId)) return;
        heads.removeIf(h -> {
            String id = str(h.get("TABLE_ID"));
            return id != null && id.equals(selfTableId);
        });
    }

    private PerforationTableRecord mapHead(Map<String, Object> h) {
        PerforationTableRecord rec = new PerforationTableRecord();
        rec.setTableId(str(h.get("TABLE_ID")));
        rec.setWbWellId(str(h.get("WB_WELL_ID")));
        rec.setWellName(str(h.get("WELL_NAME")));
        rec.setTableType(str(h.get("TABLE_TYPE")));
        rec.setTableTypeName(typeName(rec.getTableType()));
        rec.setVersionNo(intOf(h.get("VERSION_NO")));
        rec.setIsCurrent(str(h.get("IS_CURRENT")));
        rec.setPerforationMethod(str(h.get("PERF_METHOD")));
        rec.setAvoidDistance(dbl(h.get("AVOID_DISTANCE")));
        rec.setMseThreshold(dbl(h.get("MSE_THRESHOLD")));
        rec.setMaxShift(dbl(h.get("MAX_SHIFT")));
        rec.setAdjustMseCnt(intOf(h.get("ADJUST_MSE_CNT")));
        rec.setAdjustPackerCnt(intOf(h.get("ADJUST_PKR_CNT")));
        rec.setRowCount(intOf(h.get("ROW_COUNT")));
        rec.setCrushChartDocId(str(h.get("CRUSH_CHART_DOC_ID")));
        rec.setCrushChartFileName(str(h.get("CRUSH_CHART_FILE_NAME")));
        rec.setRemark(str(h.get("REMARK")));
        rec.setCreateUser(str(h.get("CREATE_USER")));
        rec.setCreateDate(fmt(h.get("CREATE_DATE")));
        rec.setUpdateDate(fmt(h.get("UPDATE_DATE")));
        return rec;
    }

    /* ============================================================
     *  删除（逻辑）
     * ============================================================ */

    /**
     * 逻辑删除一次保存（表头 + 明细一起作废）。
     */
    @Transactional
    public void delete(String tableId, String userId) {
        if (blank(tableId)) throw new IllegalArgumentException("表 ID 不能为空");
        String uid = normUser(userId);
        Timestamp now = new Timestamp(System.currentTimeMillis());
        int n = jdbcTemplate.update(
                "UPDATE COMM_WB_POR_TABLE SET BSFLAG = '1', UPDATE_USER = ?, UPDATE_DATE = ? " +
                        "WHERE TABLE_ID = ? AND BSFLAG = '0'", uid, now, tableId);
        if (n == 0) throw new IllegalArgumentException("表格不存在或已删除: " + tableId);
        jdbcTemplate.update(
                "UPDATE COMM_WB_POR_ROW SET BSFLAG = '1' WHERE TABLE_ID = ?", tableId);
        log.info("逻辑删除射孔方案表: {}", tableId);
    }

    /* ============================================================
     *  内部工具
     * ============================================================ */

    private int currentVersion(String wbWellId, String tableType) {
        List<Integer> list = jdbcTemplate.queryForList(
                "SELECT VERSION_NO FROM COMM_WB_POR_TABLE WHERE WB_WELL_ID = ? AND TABLE_TYPE = ? AND BSFLAG = '0' " +
                        "ORDER BY VERSION_NO DESC FETCH FIRST 1 ROWS ONLY", Integer.class, wbWellId, tableType);
        return list.isEmpty() || list.get(0) == null ? 0 : list.get(0);
    }

    private int countCrushAdjusted(PerforationTableSaveRequest req) {
        // 破碎指数表本身没有「调整」语义，用封隔器位置发生变化的口径暂不统计，恒 0
        return 0;
    }

    /** 表类型中文名（前端展示与文件名都用它） */
    public static String typeName(String tableType) {
        if (TYPE_SEG_PLAN.equals(tableType)) return "分段射孔方案计算";
        if (TYPE_CRUSH_IDX.equals(tableType)) return "煤岩破碎指数";
        return tableType;
    }

    private static String yn(Boolean b) {
        return Boolean.TRUE.equals(b) ? "1" : "0";
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String genId(String prefix) {
        return prefix + "_" + Long.toString(System.currentTimeMillis(), 36)
                + "_" + Long.toString(Math.abs(new Random().nextLong()), 36).substring(0, 6);
    }

    private static String fmt(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format((Timestamp) o);
        }
        return String.valueOf(o);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Integer intOf(Object o) {
        if (o == null) return null;
        if (o instanceof Number) return ((Number) o).intValue();
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double dbl(Object o) {
        if (o == null) return null;
        if (o instanceof Number) return ((Number) o).doubleValue();
        try {
            String s = String.valueOf(o).trim();
            return s.isEmpty() ? null : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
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

    /** 供下载服务复用：把两张表拼成「sheet 名 → 表头 + 行」的载体 */
    public static Map<String, Object> emptyTable(String title, List<String> headers) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("headers", headers);
        m.put("rows", new ArrayList<List<Object>>());
        return m;
    }
}
