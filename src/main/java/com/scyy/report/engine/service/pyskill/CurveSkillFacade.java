package com.scyy.report.engine.service.pyskill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scyy.report.engine.config.PySkillProperties;
import com.scyy.report.engine.model.perforation.ClusterCurveData;
import com.scyy.report.engine.model.perforation.CurvePoint;
import com.scyy.report.engine.service.perforation.CurveDataParser;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.*;

/**
 * 煤岩破碎指数解析的「Python 优先 + Java 兜底」门面。
 *
 * <h3>为什么是这个分工</h3>
 *
 * <p><b>文件解析留在 Java（POI），计算交给 Python。</b>
 * 理由不是「Java 解析更好」，而是「换解析器风险太高」：
 * 现有 {@link CurveDataParser} 里那些列名归一化规则（全角空格、下深、pressure_mse 抢占）
 * 是几个月线上问题堆出来的，Python 重新实现一遍必然出现分歧，
 * 而分歧的表现是「曲线少一条」「接箍为空」这种**静默错误**。
 *
 * <p>Python 侧承担的增量价值是它擅长而 Java 不擅长的部分：
 * <ul>
 *   <li>分段统计（均值/中位/极值）—— Java 侧要手写循环</li>
 *   <li>3σ 异常点检测 —— 需要统计库</li>
 *   <li>恒值 vs 缺数据 的区分 —— 需要全集扫描</li>
 * </ul>
 *
 * <h3>降级策略</h3>
 *
 * <p>Python 不可用 → 只返回 POI 抽出的原始曲线，<b>不阻塞</b>射孔主链路。
 * 射孔表只需要曲线点与接箍深度，分段统计是「增强信息」，不是「必需信息」。
 */
@Slf4j
@Service
public class CurveSkillFacade {

    @Autowired
    private PySkillClient client;

    @Autowired
    private PySkillProperties props;

    @Autowired
    private CurveDataParser javaParser;

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 解析结果包装：POI 抽的原始数据 + Python 算的增强统计。
     */
    public static class CurveAnalysis {
        /** Java 侧 POI 解析出的完整曲线数据（含接箍），永不为 null */
        public ClusterCurveData curveData;

        /** Python 侧返回的增强信息（分段统计/异常点/质量警告），失败时为 null */
        public JsonNode enhance;

        /** 增强信息是否来自 Python */
        public boolean enhanced;

        /** Python 调用失败原因，成功时为 null */
        public String fallbackReason;

        public List<String> warnings() {
            List<String> out = new ArrayList<>();
            if (fallbackReason != null) {
                out.add("Python 曲线技能未生效：" + fallbackReason);
            }
            if (enhance != null) {
                JsonNode ws = enhance.path("warnings");
                if (ws.isArray()) {
                    for (JsonNode w : ws) {
                        out.add(w.asText());
                    }
                }
            }
            return out;
        }
    }

    /**
     * 解析上传的曲线文件。
     *
     * @param in       文件流
     * @param fileName 文件名（用于判格式，行为与 {@link CurveDataParser#parse} 一致）
     * @param stages   可选：压裂分段，给了才算分段统计
     */
    public CurveAnalysis parse(InputStream in, String fileName, List<Map<String, Object>> stages) {
        CurveAnalysis out = new CurveAnalysis();

        // 第一步：Java 侧 POI 解析（这一步不依赖 Python，必须成功）
        out.curveData = javaParser.parse(in, fileName);

        // 第二步：把已解析的数据回传给 Python 算增强信息。
        // ⚠️ 注意这里没有「把文件流再传一遍」—— Python 不碰二进制，
        //    它拿到的就是 POI 抽好的结构化表格，见 python-skills 的 README。
        // 技能关闭时直接返回 POI 结果，连一次网络请求都不发
        if (!props.isSkillOn("curve")) {
            out.fallbackReason = "技能未启用（py-skill.skills.curve=false）";
            return out;
        }

        Map<String, Object> payload = buildPayload(out.curveData, stages);
        PySkillClient.SkillResult r = client.call("curve", payload);
        if (r.isOk()) {
            out.enhance = r.getData();
            out.enhanced = true;
            mergeWarnings(out.curveData, out.enhance);
        } else {
            out.fallbackReason = r.getError();
            log.debug("曲线增强技能未生效，仅返回 POI 解析结果：{}", out);
        }
        return out;
    }

    /**
     * 把 {@link ClusterCurveData} 转成 Python 技能期望的表格形态。
     *
     * <p>⚠️ 这里刻意「逆向还原」成 headers + rows，而不是直接传
     * {@code {mse: [[md,v],...]}}。因为 Python 侧的列名识别规则必须被复用
     * （它要报「哪些列没认出来」），传解析好的曲线就失去了诊断能力。
     *
     * <p>还原时表头用**中文标准名**，不是原始文件名 —— 原始表头已经在 POI 侧
     * 丢失了。若要更精确的诊断，需要让 CurveDataParser 额外返回原始表头，
     * 那是下一步的事（已在 TODO 里记着）。
     */
    private Map<String, Object> buildPayload(ClusterCurveData d, List<Map<String, Object>> stages) {
        Map<String, Object> p = new LinkedHashMap<>();

        // 用统一的深度轴构造行：把所有曲线的 MD 并起来
        TreeSet<Double> mdSet = new TreeSet<>();
        addMd(mdSet, d.getMseCurve());
        addMd(mdSet, d.getPressureMseCurve());
        addMd(mdSet, d.getTotalHydrocarbon());
        addMd(mdSet, d.getGammaCurve());
        addMd(mdSet, d.getAcCurve());
        addMd(mdSet, d.getStressCurve());
        addMd(mdSet, d.getRopCurve());
        addMd(mdSet, d.getWobCurve());
        addMd(mdSet, d.getRpmCurve());
        addMd(mdSet, d.getInclinationCurve());

        List<String> headers = Arrays.asList(
                "井深(m)", "MSE", "压力型MSE", "全烃", "伽马", "夹层时差",
                "地层应力", "钻速", "钻压", "转速", "井斜");

        // 预先建索引，避免每行都做一次线性查找
        Map<String, Map<Double, Double>> index = new LinkedHashMap<>();
        index.put("MSE", toMap(d.getMseCurve()));
        index.put("压力型MSE", toMap(d.getPressureMseCurve()));
        index.put("全烃", toMap(d.getTotalHydrocarbon()));
        index.put("伽马", toMap(d.getGammaCurve()));
        index.put("夹层时差", toMap(d.getAcCurve()));
        index.put("地层应力", toMap(d.getStressCurve()));
        index.put("钻速", toMap(d.getRopCurve()));
        index.put("钻压", toMap(d.getWobCurve()));
        index.put("转速", toMap(d.getRpmCurve()));
        index.put("井斜", toMap(d.getInclinationCurve()));

        List<List<Object>> rows = new ArrayList<>();
        for (Double md : mdSet) {
            List<Object> row = new ArrayList<>(headers.size());
            row.add(md);
            for (int i = 1; i < headers.size(); i++) {
                row.add(index.get(headers.get(i)).get(md));
            }
            rows.add(row);
        }

        p.put("headers", headers);
        p.put("rows", rows);
        if (stages != null && !stages.isEmpty()) {
            p.put("stages", stages);
        }

        // 接箍单独给一份：POI 侧可能只读到了深度列表（无上/下夹持信息）
        List<Double> collars = d.collarDepths();
        p.put("collarDepths", collars);

        return p;
    }

    private static void addMd(TreeSet<Double> set, List<CurvePoint> curve) {
        if (curve == null) {
            return;
        }
        for (CurvePoint p : curve) {
            if (p != null) {
                set.add(round(p.getMd()));
            }
        }
    }

    private static Map<Double, Double> toMap(List<CurvePoint> curve) {
        Map<Double, Double> m = new HashMap<>();
        if (curve == null) {
            return m;
        }
        for (CurvePoint p : curve) {
            if (p != null) {
                m.put(round(p.getMd()), p.getValue());
            }
        }
        return m;
    }

    /** 统一小数位，保证 TreeSet 里同一个 MD 不会因浮点误差被当成两个 */
    private static double round(double v) {
        return Math.round(v * 1_000_000d) / 1_000_000d;
    }

    /**
     * 把 Python 报的警告并入 Java 侧日志。
     *
     * <p>不写进 {@code ClusterCurveData}（它是纯数据模型，没有 warnings 字段），
     * 而是打日志 + 由 {@link CurveAnalysis#warnings()} 暴露给上层。
     */
    private void mergeWarnings(ClusterCurveData d, JsonNode enhance) {
        JsonNode ws = enhance.path("warnings");
        if (!ws.isArray() || ws.size() == 0) {
            return;
        }
        for (JsonNode w : ws) {
            log.warn("[曲线技能] {}", w.asText());
        }
    }

    /**
     * 只做 Python 侧的接箍夹持计算（射孔表「套管接箍位置」列）。
     *
     * <p>这是对现有 {@code PackerPositionCalculator} 的**补充**而非替代：
     * 业务口径是「夹住封隔器的上/下接箍」，与「离簇顶最近」不是一回事，
     * Python 侧的 {@code locate_collars} 实现了前者。
     *
     * @return {upper, lower, gapUpper, gapLower}，失败返回 null
     */
    public Map<String, Object> locateCollars(List<Double> collarDepths, double top, double bottom) {
        if (collarDepths == null || collarDepths.isEmpty()) {
            return null;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("collarDepths", collarDepths);
        payload.put("top", top);
        payload.put("bottom", bottom);
        payload.put("mode", "locate");

        PySkillClient.SkillResult r = client.call("curve", payload);
        if (!r.isOk()) {
            return null;
        }
        JsonNode n = r.getData();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("upper", n.path("upper").isNull() ? null : n.path("upper").asDouble());
        out.put("lower", n.path("lower").isNull() ? null : n.path("lower").asDouble());
        out.put("gapUpper", n.path("gapUpper").isNull() ? null : n.path("gapUpper").asDouble());
        out.put("gapLower", n.path("gapLower").isNull() ? null : n.path("gapLower").asDouble());
        return out;
    }
}
