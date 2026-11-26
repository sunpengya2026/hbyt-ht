package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.model.perforation.OptimizedCluster;
import com.scyy.report.engine.service.PerforationAgentSpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 压裂段表组装器。
 *
 * <p>把优化后的簇列表转成工程设计格式的输出表。
 */
@Slf4j
@Service
public class FractureStageTableBuilder {

    @Autowired
    private PerforationAgentSpec spec;

    /**
     * 构建输出表。
     *
     * @param clusters           优化后的簇列表
     * @param perforationMethod  射孔方式（全程固井/半程固井/滑套压裂）
     * @return 输出表行列表（每行一个 Map）
     */
    public List<Map<String, Object>> build(List<OptimizedCluster> clusters, String perforationMethod) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (clusters == null || clusters.isEmpty()) {
            return rows;
        }

        Map<String, Object> templateRules = spec.templateRules(perforationMethod);
        String direction = templateRules != null ? (String) templateRules.getOrDefault("perforationDirection", "") : "";
        String type = templateRules != null ? (String) templateRules.getOrDefault("perforationType", perforationMethod) : perforationMethod;

        for (OptimizedCluster c : clusters) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("段号", c.getStageNo());
            row.put("簇号", c.getClusterNo());
            row.put("簇顶深(m)", fmt1(c.getOptimizedMD()));
            row.put("簇底深(m)", fmt1(c.getClusterBottomMD()));
            row.put("厚度(m)", fmt1(c.getThickness()));
            row.put("MSE(MPa·m^(1/2))", c.getMseValue() != null ? fmt2(c.getMseValue()) : "");
            row.put("破碎指数", c.getMseValue() != null ? fmt2(c.getMseValue()) : "");
            row.put("封隔器位置(m)", fmt1OrDash(c.getPackerPosition()));
            row.put("射孔方式", type);
            row.put("射孔方向", direction);
            row.put("全烃值(%)", c.getTotalHydrocarbon() != null ? fmt2(c.getTotalHydrocarbon()) : "");
            row.put("伽马(API)", c.getGammaValue() != null ? fmt2(c.getGammaValue()) : "");
            rows.add(row);
        }

        return rows;
    }

    /**
     * 构建输出表的 HTML 表示（供前端展示）。
     */
    public String buildHtml(List<OptimizedCluster> clusters, String perforationMethod) {
        List<Map<String, Object>> rows = build(clusters, perforationMethod);
        if (rows.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("<table><thead><tr>");
        String[] headers = {"段号", "簇号", "簇顶深(m)", "簇底深(m)", "厚度(m)",
                "MSE(MPa·m^(1/2))", "破碎指数", "封隔器位置(m)", "射孔方式", "射孔方向",
                "全烃值(%)", "伽马(API)"};
        for (String h : headers) {
            sb.append("<th>").append(esc(h)).append("</th>");
        }
        sb.append("</tr></thead><tbody>");

        for (Map<String, Object> row : rows) {
            sb.append("<tr>");
            for (String h : headers) {
                Object v = row.get(h);
                sb.append("<td>").append(esc(v == null ? "" : String.valueOf(v))).append("</td>");
            }
            sb.append("</tr>");
        }
        sb.append("</tbody></table>");
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String fmt1(double d) {
        if (Math.abs(d - Math.rint(d)) < 1e-9) return String.valueOf((long) Math.rint(d));
        return String.valueOf(Math.round(d * 10) / 10.0);
    }

    /**
     * 可空版 fmt1。
     *
     * <p>封隔器位置自 2026-11-15 第三次修订起，第一段为 {@code null}（业务要求「第一段空着」）。
     * 直接调 {@code fmt1(Double)} 会在自动拆箱时抛 NPE，且抛出点在生成流程内，
     * 前端只看到「生成失败」、拿不到任何线索。null 一律渲染成 "-"。
     */
    private static String fmt1OrDash(Double v) {
        return v == null ? "-" : fmt1(v);
    }

    private static String fmt2(double d) {
        if (Math.abs(d - Math.rint(d)) < 1e-9) return String.valueOf((long) Math.rint(d));
        return String.valueOf(Math.round(d * 100) / 100.0);
    }
}
