package com.scyy.report.engine.service.pump;

import com.alibaba.fastjson.JSON;
import com.scyy.report.engine.model.pump.PumpTableRecord;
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
 * 泵注程序结构化表（COMM_WB_PUMP_TABLE / COMM_WB_PUMP_ROW）的持久化服务。
 *
 * <p>与射孔两张表同一套路：结构化表是主存储，Word / Excel 都在渲染时按需生成。
 * 版本约定也一致：同井每次保存 VERSION_NO + 1，上一版 IS_CURRENT 置 0，删除是逻辑删除。
 *
 * <p>与射孔表的关键差异 —— <b>引用段不存明细行</b>：
 * <pre>
 *   STAGE_NO=7, REF_STAGE_NO=2  → COMM_WB_PUMP_ROW 里没有 STAGE_NO=7 的行
 *   只保留 PLUG_DEPTH=1340 这个本段深度，顶替液由它单独算
 * </pre>
 * 报告渲染时把「引用同一段」的段合并成一句话，明细只出被引用的那一段。
 */
@Slf4j
@Service
public class PumpTableService {

    /** 数据来源：公式派生 */
    public static final String SOURCE_FORMULA = "FORMULA";
    /** 数据来源：上传表还原 */
    public static final String SOURCE_UPLOAD = "UPLOAD";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /* ============================================================
     *  保存
     * ============================================================ */

    /**
     * 保存某井的一版泵注程序（全部段，一次事务）。
     *
     * <p>保存前做两件必要的收敛：
     * <ol>
     *   <li>引用段的 rows 强制清空 —— 前端可能因为「先填了数据、后来才改成引用」
     *       而带上来一份残留明细，落库就会和引用段产生两份互相矛盾的数据</li>
     *   <li>引用指向自身或指向不存在的段，视为无效引用，退化成普通段（保留自己的行）</li>
     * </ol>
     */
    @Transactional
    public PumpTableRecord save(PumpTableRecord req) {
        if (req == null) throw new IllegalArgumentException("保存内容不能为空");
        if (blank(req.getWbWellId())) throw new IllegalArgumentException("工作台井号 ID 不能为空");
        if (req.getStages() == null || req.getStages().isEmpty()) {
            throw new IllegalArgumentException("没有任何泵注段，无需保存");
        }

        // 按段号升序，保证 ROW_NO 与段内行序稳定
        List<PumpTableRecord.Stage> stages = new ArrayList<>(req.getStages());
        stages.sort((a, b) -> {
            int x = a.getStageNo() == null ? 0 : a.getStageNo();
            int y = b.getStageNo() == null ? 0 : b.getStageNo();
            return Integer.compare(x, y);
        });

        java.util.Set<Integer> existing = new java.util.HashSet<>();
        for (PumpTableRecord.Stage s : stages) {
            if (s.getStageNo() != null) existing.add(s.getStageNo());
        }

        int totalRows = 0;
        for (PumpTableRecord.Stage s : stages) {
            Integer ref = s.getRefStageNo();
            boolean self = ref != null && ref.equals(s.getStageNo());
            boolean dangling = ref != null && !existing.contains(ref);
            if (self || dangling) {
                log.warn("泵注引用无效，退化为普通段: stageNo={}, refStageNo={}", s.getStageNo(), ref);
                s.setRefStageNo(null);
            }
            if (s.getRefStageNo() != null) {
                // 引用段不留明细：明细由被引用段提供
                s.setRows(new ArrayList<>());
            } else if (s.getRows() == null) {
                s.setRows(new ArrayList<>());
            }
            totalRows += s.getRows().size();
        }

        String uid = normUser(req.getCreateUser());
        Timestamp now = new Timestamp(System.currentTimeMillis());
        int nextVer = currentVersion(req.getWbWellId()) + 1;

        // 旧的当前版本 → 历史版本
        jdbcTemplate.update(
                "UPDATE COMM_WB_PUMP_TABLE SET IS_CURRENT = '0', UPDATE_DATE = ? " +
                        "WHERE WB_WELL_ID = ? AND IS_CURRENT = '1' AND BSFLAG = '0'",
                now, req.getWbWellId());

        String tableId = genId("PMP");
        jdbcTemplate.update(
                "INSERT INTO COMM_WB_PUMP_TABLE (TABLE_ID, WB_WELL_ID, WELL_NAME, VERSION_NO, IS_CURRENT, " +
                        " STAGE_COUNT, ROW_COUNT, MAX_RATE, MAX_RATIO, PAD_FLUID, CARRY_FLUID, PROPPANT, " +
                        " SOURCE_TYPE, PRETEST_VARIANT, STAGE_JSON, REMARK, BSFLAG, CREATE_USER, CREATE_DATE, UPDATE_DATE) " +
                        "VALUES (?, ?, ?, ?, '1', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '0', ?, ?, ?)",
                tableId, req.getWbWellId(), blankToNull(req.getWellName()), nextVer,
                stages.size(), totalRows, req.getMaxRate(), req.getMaxRatio(),
                req.getPadFluid(), req.getCarryFluid(), blankToNull(req.getProppant()),
                blankToNull(req.getSourceType()) == null ? SOURCE_FORMULA : req.getSourceType(),
                // 小压测试档位（12方/15方）：只是「这口井选了哪一档」的记号，
                // 表数据本身仍在 spec 里，不落库
                blankToNull(req.getPretestVariant()),
                // STAGE_JSON 存段级元信息（引用关系/桥塞深度/起止深度），
                // 明细行走 COMM_WB_PUMP_ROW；引用段没有明细行，靠这段 JSON 才能还原
                JSON.toJSONString(stages.stream().map(s -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("stageNo", s.getStageNo());
                    m.put("refStageNo", s.getRefStageNo());
                    m.put("plugDepth", s.getPlugDepth());
                    m.put("startDepth", s.getStartDepth());
                    m.put("endDepth", s.getEndDepth());
                    return m;
                }).toArray()),
                blankToNull(req.getRemark()), uid, now, now);

        insertRows(tableId, stages, uid, now);

        PumpTableRecord saved = loadById(tableId);
        log.info("保存泵注程序表: well={}, ver={}, 段数={}, 明细行数={}, 引用段数={}",
                req.getWellName(), nextVer, stages.size(), totalRows,
                stages.stream().filter(s -> s.getRefStageNo() != null).count());
        return saved;
    }

    private void insertRows(String tableId, List<PumpTableRecord.Stage> stages, String uid, Timestamp now) {
        List<Object[]> batch = new ArrayList<>();
        for (PumpTableRecord.Stage s : stages) {
            List<PumpTableRecord.Row> rows = s.getRows();
            if (rows == null || rows.isEmpty()) continue;
            int no = 0;
            for (PumpTableRecord.Row r : rows) {
                no++;
                batch.add(new Object[]{
                        genId("PMR"), tableId, s.getStageNo(),
                        r.getRowNo() == null ? no : r.getRowNo(),
                        blankToNull(r.getStageName()), blankToNull(r.getStageGroup()),
                        r.getFluid(), r.getRatio(), r.getRate(),
                        r.getLiquidVol(), r.getMinutes(),
                        truncate(r.getNote(), 200), blankToNull(r.getProppant()),
                        s.getPlugDepth(), s.getRefStageNo(),
                        uid, now
                });
            }
        }
        if (batch.isEmpty()) return;
        jdbcTemplate.batchUpdate(
                "INSERT INTO COMM_WB_PUMP_ROW (ROW_ID, TABLE_ID, STAGE_NO, ROW_NO, " +
                        " STAGE_NAME, STAGE_GROUP, FLUID, RATIO, RATE, LIQUID_VOL, MINUTES, NOTE, PROPPANT, " +
                        " PLUG_DEPTH, REF_STAGE_NO, BSFLAG, CREATE_USER, CREATE_DATE) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '0', ?, ?)", batch);
    }

    /* ============================================================
     *  查询
     * ============================================================ */

    /** 查某井当前版本（进页面自动回填）；没有保存过返回 null */
    public PumpTableRecord loadCurrent(String wbWellId) {
        if (blank(wbWellId)) return null;
        List<Map<String, Object>> heads = jdbcTemplate.queryForList(
                "SELECT * FROM COMM_WB_PUMP_TABLE WHERE WB_WELL_ID = ? AND IS_CURRENT = '1' AND BSFLAG = '0' " +
                        "ORDER BY VERSION_NO DESC FETCH FIRST 1 ROWS ONLY", wbWellId);
        if (heads.isEmpty()) return null;
        return full(mapHead(heads.get(0)));
    }

    /** 按表 ID 加载完整内容 */
    public PumpTableRecord loadById(String tableId) {
        if (blank(tableId)) throw new IllegalArgumentException("表 ID 不能为空");
        List<Map<String, Object>> heads = jdbcTemplate.queryForList(
                "SELECT * FROM COMM_WB_PUMP_TABLE WHERE TABLE_ID = ? AND BSFLAG = '0'", tableId);
        if (heads.isEmpty()) throw new IllegalArgumentException("泵注表不存在或已删除: " + tableId);
        return full(mapHead(heads.get(0)));
    }

    /** 某井保存历史（只有表头，不含明细） */
    public List<PumpTableRecord> listHistory(String wbWellId) {
        List<PumpTableRecord> out = new ArrayList<>();
        if (blank(wbWellId)) return out;
        for (Map<String, Object> h : jdbcTemplate.queryForList(
                "SELECT * FROM COMM_WB_PUMP_TABLE WHERE WB_WELL_ID = ? AND BSFLAG = '0' " +
                        "ORDER BY VERSION_NO DESC", wbWellId)) {
            out.add(mapHead(h));
        }
        return out;
    }

    /**
     * 把表头补成完整记录：段级元信息来自 STAGE_JSON，明细行来自 COMM_WB_PUMP_ROW。
     */
    private PumpTableRecord full(PumpTableRecord rec) {
        Map<Integer, PumpTableRecord.Stage> byStage = new LinkedHashMap<>();

        // 1) 段骨架（引用关系 / 桥塞深度都在这里，引用段只有骨架没有明细）
        String stageJson = null;
        List<Map<String, Object>> heads = jdbcTemplate.queryForList(
                "SELECT STAGE_JSON FROM COMM_WB_PUMP_TABLE WHERE TABLE_ID = ?", rec.getTableId());
        if (!heads.isEmpty()) stageJson = str(heads.get(0).get("STAGE_JSON"));
        if (stageJson != null && !stageJson.trim().isEmpty()) {
            try {
                List<Map> list = JSON.parseArray(stageJson, Map.class);
                for (Map m : list) {
                    PumpTableRecord.Stage s = new PumpTableRecord.Stage();
                    s.setStageNo(intOf(m.get("stageNo")));
                    s.setRefStageNo(intOf(m.get("refStageNo")));
                    s.setPlugDepth(dbl(m.get("plugDepth")));
                    s.setStartDepth(dbl(m.get("startDepth")));
                    s.setEndDepth(dbl(m.get("endDepth")));
                    if (s.getStageNo() != null) byStage.put(s.getStageNo(), s);
                }
            } catch (Exception e) {
                log.warn("解析 STAGE_JSON 失败 tableId={}, msg={}", rec.getTableId(), e.getMessage());
            }
        }

        // 2) 明细行挂回各自段
        for (Map<String, Object> m : jdbcTemplate.queryForList(
                "SELECT * FROM COMM_WB_PUMP_ROW WHERE TABLE_ID = ? AND BSFLAG = '0' " +
                        "ORDER BY STAGE_NO, ROW_NO", rec.getTableId())) {
            Integer st = intOf(m.get("STAGE_NO"));
            if (st == null) continue;
            PumpTableRecord.Stage s = byStage.get(st);
            if (s == null) {
                s = new PumpTableRecord.Stage();
                s.setStageNo(st);
                byStage.put(st, s);
            }
            PumpTableRecord.Row r = new PumpTableRecord.Row();
            r.setRowNo(intOf(m.get("ROW_NO")));
            r.setStageName(str(m.get("STAGE_NAME")));
            r.setStageGroup(str(m.get("STAGE_GROUP")));
            r.setFluid(dbl(m.get("FLUID")));
            r.setRatio(dbl(m.get("RATIO")));
            r.setRate(dbl(m.get("RATE")));
            r.setLiquidVol(dbl(m.get("LIQUID_VOL")));
            r.setMinutes(dbl(m.get("MINUTES")));
            r.setNote(str(m.get("NOTE")));
            r.setProppant(str(m.get("PROPPANT")));
            s.getRows().add(r);
            // 桥塞深度兜底：STAGE_JSON 缺这个字段时用行上的值补（老数据容错）
            if (s.getPlugDepth() == null) s.setPlugDepth(dbl(m.get("PLUG_DEPTH")));
            if (s.getRefStageNo() == null) s.setRefStageNo(intOf(m.get("REF_STAGE_NO")));
        }

        List<PumpTableRecord.Stage> stages = new ArrayList<>(byStage.values());
        stages.sort((a, b) -> Integer.compare(a.getStageNo(), b.getStageNo()));
        rec.setStages(stages);
        return rec;
    }

    /* ============================================================
     *  删除
     * ============================================================ */

    @Transactional
    public void delete(String tableId, String userId) {
        if (blank(tableId)) throw new IllegalArgumentException("表 ID 不能为空");
        Timestamp now = new Timestamp(System.currentTimeMillis());
        int n = jdbcTemplate.update(
                "UPDATE COMM_WB_PUMP_TABLE SET BSFLAG = '1', UPDATE_DATE = ? WHERE TABLE_ID = ? AND BSFLAG = '0'",
                now, tableId);
        if (n == 0) throw new IllegalArgumentException("泵注表不存在或已删除: " + tableId);
        jdbcTemplate.update("UPDATE COMM_WB_PUMP_ROW SET BSFLAG = '1' WHERE TABLE_ID = ?", tableId);
        log.info("逻辑删除泵注表: {}", tableId);
    }

    /* ============================================================
     *  内部工具
     * ============================================================ */

    private PumpTableRecord mapHead(Map<String, Object> h) {
        PumpTableRecord rec = new PumpTableRecord();
        rec.setTableId(str(h.get("TABLE_ID")));
        rec.setWbWellId(str(h.get("WB_WELL_ID")));
        rec.setWellName(str(h.get("WELL_NAME")));
        rec.setVersionNo(intOf(h.get("VERSION_NO")));
        rec.setIsCurrent(str(h.get("IS_CURRENT")));
        rec.setStageCount(intOf(h.get("STAGE_COUNT")));
        rec.setRowCount(intOf(h.get("ROW_COUNT")));
        rec.setMaxRate(dbl(h.get("MAX_RATE")));
        rec.setMaxRatio(dbl(h.get("MAX_RATIO")));
        rec.setPadFluid(dbl(h.get("PAD_FLUID")));
        rec.setCarryFluid(dbl(h.get("CARRY_FLUID")));
        rec.setProppant(str(h.get("PROPPANT")));
        rec.setSourceType(str(h.get("SOURCE_TYPE")));
        rec.setPretestVariant(str(h.get("PRETEST_VARIANT")));
        rec.setRemark(str(h.get("REMARK")));
        rec.setCreateUser(str(h.get("CREATE_USER")));
        rec.setCreateDate(fmt(h.get("CREATE_DATE")));
        rec.setUpdateDate(fmt(h.get("UPDATE_DATE")));
        return rec;
    }

    private int currentVersion(String wbWellId) {
        List<Integer> list = jdbcTemplate.queryForList(
                "SELECT VERSION_NO FROM COMM_WB_PUMP_TABLE WHERE WB_WELL_ID = ? AND BSFLAG = '0' " +
                        "ORDER BY VERSION_NO DESC FETCH FIRST 1 ROWS ONLY", Integer.class, wbWellId);
        return list.isEmpty() || list.get(0) == null ? 0 : list.get(0);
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
        if (o instanceof Timestamp) return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format((Timestamp) o);
        return String.valueOf(o);
    }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }

    private static Integer intOf(Object o) {
        if (o == null) return null;
        if (o instanceof Number) return ((Number) o).intValue();
        try {
            String s = String.valueOf(o).trim();
            return s.isEmpty() ? null : Integer.parseInt(s);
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

    private static String blankToNull(String s) {
        return blank(s) ? null : s.trim();
    }

    private static String normUser(String u) { return blank(u) ? "default" : u.trim(); }

    private static boolean blank(String s) { return s == null || s.trim().isEmpty(); }
}
