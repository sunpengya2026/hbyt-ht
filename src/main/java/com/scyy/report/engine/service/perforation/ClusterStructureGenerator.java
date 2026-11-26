package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.model.perforation.OptimizedCluster;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 段簇结构生成器。
 *
 * <p>基于地质设计压裂点参数表生成初始段簇结构。核心规则（业务口径）：
 * <ul>
 *   <li><b>分段</b>：直接取压裂点参数表的「分段」列；</li>
 *   <li><b>分簇</b>：一行压裂点明细 = 一簇；</li>
 *   <li><b>簇顶深</b>：取该压裂点明细行的 MD；</li>
 *   <li><b>簇底深</b>：该段<b>多簇</b>时 = 簇顶深 + 1（厚 1m）；
 *       该段<b>只有一簇</b>时 = 簇顶深 + 2（厚 2m）。</li>
 * </ul>
 *
 * <p>⚠️ 深度方向（2026-11-14 业务口径纠正）：<b>数值越大越深</b>。
 * 业务原话「底深是顶深 +1 或者 +2」就是字面意思，实现上直接相加。
 * 早期实现误写「顶深 − 厚度」，页面会印出底比顶还浅的自相矛盾井段。
 *
 * <p>单簇段为什么给 2m：水平井改造若该段只布一个压裂点，靠单簇 2m 射孔
 * 保证足够的改造体积；多簇段每簇各 1m。这是业务明确的口径，不能统一成 1m。
 */
@Slf4j
@Service
public class ClusterStructureGenerator {

    /** 多簇段里，每个簇的射孔厚度（m） */
    private static final double CLUSTER_THICKNESS_M = 1.0;

    /** 单簇段的射孔厚度（m）：该段只有一个压裂点时射孔段加长到 2m */
    private static final double SINGLE_CLUSTER_THICKNESS_M = 2.0;

    /** 把 clusterTops 之类的集合安全转换为 Double 列表 */
    private List<Double> asDoubleList(Object obj) {
        List<Double> out = new ArrayList<>();
        if (obj instanceof Iterable) {
            for (Object o : (Iterable<?>) obj) {
                Double d = parseDouble(o);
                if (d != null) out.add(d);
            }
        }
        return out;
    }

    /**
     * 生成初始簇结构。
     *
     * <p><b>两阶段处理</b>（这是「分段 + 分簇联合判断」的落点）：
     * <ol>
     *   <li><b>第一阶段：先摸清每段有几个簇</b> —— 把整张压裂点表按「段号」汇总，
     *       统计每个段号下共有多少个压裂点（簇）。这一步必须在建簇之前完成；</li>
     *   <li><b>第二阶段：按段簇数定厚度，再建簇</b> —— 该段 1 簇 → 厚 2m；
     *       该段 ≥2 簇 → 每簇各 1m。</li>
     * </ol>
     *
     * <p>⚠️ 为什么不能「逐行判断」：{@code clusterTops.size()} 只是<b>当前这一行</b>
     * 收集到的簇数。若源表里同一个段号被拆成多行（段号重复出现，而不是靠空白
     * 继承段号），每行都只带 1 个 clusterTops，逐行判断会把「2 簇的段」误判成
     * 两个「单簇段」，各给 2m —— 页面上看不出错，只是每簇厚度多 1m。
     * 所以必须先按段号做一次全局汇总。
     *
     * @param sourceData 地质设计压裂点参数表（从 {@code FracturingDesignAgent.extractSourceData} 格式）
     * @return 初始 OptimizedCluster 列表
     */
    public List<OptimizedCluster> generateStructure(List<Map<String, Object>> sourceData) {
        List<OptimizedCluster> clusters = new ArrayList<>();
        if (sourceData == null || sourceData.isEmpty()) {
            return clusters;
        }

        // ============ 第一阶段：按段号汇总簇数 ============
        // 段号 → 该段的压裂点（簇）总数。两处来源都要算进来：
        //   ① 明细表路径的 clusterTops.size()
        //   ② 兜底路径按 MD 区间切出的簇数
        Map<Integer, Integer> clusterCountByStage = countClustersByStage(sourceData);
        log.info("各段簇数汇总：{}", clusterCountByStage);

        // ============ 第二阶段：按段簇数定厚度，建簇 ============
        for (Map<String, Object> row : sourceData) {
            Integer stageNo = parseInt(row.get("stageNo"));
            if (stageNo == null) stageNo = parseInt(row.get("段号"));
            if (stageNo == null) continue;

            Object clusteringObj = row.get("clustering");
            if (clusteringObj == null) clusteringObj = row.get("是否分簇");
            boolean clustering = parseBoolean(clusteringObj, true);

            Double mdTop = parseDouble(row.get("mdTop"));
            if (mdTop == null) mdTop = parseDouble(row.get("MD顶"));
            if (mdTop == null) mdTop = parseDouble(row.get("段顶深"));

            Double mdBottom = parseDouble(row.get("mdBottom"));
            if (mdBottom == null) mdBottom = parseDouble(row.get("MD底"));
            if (mdBottom == null) mdBottom = parseDouble(row.get("段底深"));

            if (mdTop == null) continue;

            // 该段总簇数（第一阶段结果）。取不到时按 1 处理，即单簇段口径。
            int stageClusterCount = clusterCountByStage.getOrDefault(stageNo, 1);
            double thickness = thicknessOfStage(stageClusterCount);

            // 优先：源表已给出每个压裂点（簇）的顶深，直接按点建簇
            // 依据设计文档「总体依照一段两簇的原则」——一行明细 = 一个簇
            List<Double> clusterTops = asDoubleList(row.get("clusterTops"));
            if (!clusterTops.isEmpty()) {
                // 逐簇垂深：与 clusterTops 严格同序（同一行明细既是簇顶 MD 也是 TVD）
                List<Double> clusterTvds = asDoubleList(row.get("clusterTvds"));
                // 簇号接续该段已有的簇数，避免同一段被拆成多行时簇号又从 1 开始
                int clusterNo = countExisting(clusters, stageNo) + 1;
                for (int i = 0; i < clusterTops.size(); i++) {
                    Double ct = clusterTops.get(i);
                    if (ct == null) continue;
                    Double tvd = i < clusterTvds.size() ? clusterTvds.get(i) : null;
                    clusters.add(OptimizedCluster.initial(stageNo, clusterNo++, ct, thickness, tvd));
                }
                continue;
            }

            // 源表没给逐簇明细时的兜底：段级 TVD（若有）直接沿用给该段所有簇
            Double stageTvd = parseDouble(row.get("tvd"));
            if (stageTvd == null) stageTvd = parseDouble(row.get("TVD"));

            if (clustering) {
                // 分簇：每个 MD 区间 → 1 簇，厚度由该段总簇数决定
                // 深度方向：数值越大越深 → 段底 = 段顶 + 厚度（不是减）
                double top = mdTop;
                double bottom = mdBottom != null ? mdBottom : top + CLUSTER_THICKNESS_M;
                if (bottom < top) bottom = top + CLUSTER_THICKNESS_M;   // 源表底深给反了也纠正过来
                double current = top;
                int clusterNo = countExisting(clusters, stageNo) + 1;
                while (current < bottom) {
                    double clusterBottom = Math.min(current + CLUSTER_THICKNESS_M, bottom);
                    clusters.add(OptimizedCluster.initial(stageNo, clusterNo, current,
                            clusterBottom - current, stageTvd));
                    current = clusterBottom;
                    clusterNo++;
                }
            } else {
                // 不分簇：整段 → 1 簇，厚度由该段总簇数决定（正常就是 2m）
                double top = mdTop;
                double bottom = mdBottom != null ? mdBottom : top + SINGLE_CLUSTER_THICKNESS_M;
                double th = bottom - top;
                if (th <= 0 || th > thickness) th = thickness;
                clusters.add(OptimizedCluster.initial(stageNo,
                        countExisting(clusters, stageNo) + 1, top, th, stageTvd));
            }
        }

        log.info("段簇结构生成完成：共 {} 个簇，{} 段", clusters.size(), clusterCountByStage.size());
        return clusters;
    }

    /**
     * 按「段号」汇总整张表的簇数（第一阶段）。
     *
     * <p>判定口径：以 {@code clusterTops} 的条数为准（一行明细 = 一簇）；
     * 若该行没有 clusterTops（走兜底路径），则按 MD 区间以 1m 步长切分后计数。
     * 同一段号出现在多行时<b>累加</b>，这样「段号重复出现」和「空白继承段号」
     * 两种源表写法都能得到正确的段级簇数。
     */
    private Map<Integer, Integer> countClustersByStage(List<Map<String, Object>> sourceData) {
        Map<Integer, Integer> count = new java.util.LinkedHashMap<>();
        if (sourceData == null) return count;

        for (Map<String, Object> row : sourceData) {
            Integer stageNo = parseInt(row.get("stageNo"));
            if (stageNo == null) stageNo = parseInt(row.get("段号"));
            if (stageNo == null) continue;

            List<Double> clusterTops = asDoubleList(row.get("clusterTops"));
            int n;
            if (!clusterTops.isEmpty()) {
                // 明细表路径：有几个压裂点就是几簇
                n = clusterTops.size();
            } else {
                // 兜底路径：按 MD 区间 1m 步长估算
                Double mdTop = parseDouble(row.get("mdTop"));
                if (mdTop == null) mdTop = parseDouble(row.get("MD顶"));
                if (mdTop == null) mdTop = parseDouble(row.get("段顶深"));
                Double mdBottom = parseDouble(row.get("mdBottom"));
                if (mdBottom == null) mdBottom = parseDouble(row.get("MD底"));
                if (mdBottom == null) mdBottom = parseDouble(row.get("段底深"));
                if (mdTop == null) continue;

                Object clusteringObj = row.get("clustering");
                if (clusteringObj == null) clusteringObj = row.get("是否分簇");
                boolean clustering = parseBoolean(clusteringObj, true);
                if (!clustering) {
                    n = 1;   // 不分簇 → 整段 1 簇
                } else {
                    double bottom = mdBottom != null ? mdBottom : mdTop + CLUSTER_THICKNESS_M;
                    double span = bottom - mdTop;
                    n = span <= 0 ? 1 : (int) Math.ceil(span / CLUSTER_THICKNESS_M);
                }
            }
            count.merge(stageNo, n, Integer::sum);
        }
        return count;
    }

    /**
     * 「分段 + 分簇」联合判定厚度：<b>该段只有 1 簇 → 2m；该段 2 簇及以上 → 每簇 1m</b>。
     *
     * <p>⚠️ 深度方向：数值越大越深，所以「厚度 +2」在实现上是「簇底深 = 簇顶深 + 2」。
     */
    private static double thicknessOfStage(int clusterCountInStage) {
        return clusterCountInStage <= 1 ? SINGLE_CLUSTER_THICKNESS_M : CLUSTER_THICKNESS_M;
    }

    /** 该段已经在结果里建了多少个簇（用于同一段号被拆成多行时接续簇号） */
    private static int countExisting(List<OptimizedCluster> clusters, int stageNo) {
        int n = 0;
        for (OptimizedCluster c : clusters) {
            if (c.getStageNo() == stageNo) n++;
        }
        return n;
    }

    private Integer parseInt(Object obj) {
        if (obj == null) return null;
        if (obj instanceof Number) return ((Number) obj).intValue();
        try {
            return Integer.parseInt(obj.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Double parseDouble(Object obj) {
        if (obj == null) return null;
        if (obj instanceof Number) return ((Number) obj).doubleValue();
        try {
            return Double.parseDouble(obj.toString().trim().replaceAll("[^0-9.\\-]", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean parseBoolean(Object obj, boolean def) {
        if (obj == null) return def;
        if (obj instanceof Boolean) return (Boolean) obj;
        String s = obj.toString().trim();
        if (s.equals("1") || s.equalsIgnoreCase("true") || s.equalsIgnoreCase("是") || s.equalsIgnoreCase("分簇")) return true;
        if (s.equals("0") || s.equalsIgnoreCase("false") || s.equalsIgnoreCase("否") || s.equalsIgnoreCase("不分簇")) return false;
        return def;
    }
}
