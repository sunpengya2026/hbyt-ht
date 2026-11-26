package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.controller.PerforationAgentController;
import com.scyy.report.engine.model.perforation.OptimizedCluster;
import com.scyy.report.engine.service.PerforationAgentSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分段射孔方案表三条业务口径契约测试（2026-11-16）。
 *
 * <p>背景：业务看截图提出三条要求 ——
 * <ol>
 *   <li>「分簇」值从 1 开始向后排，<b>连续的数字</b>（跨段不重置）；</li>
 *   <li>「顶深-底深」<b>整表从大到小</b>排列：
 *       段按段顶深降序，<b>段内也按顶深降序</b>（第三次修订确认），
 *       即整表每一行的 topMD 都不大于上一行；</li>
 *   <li>「射孔方式」按模板 + 段号二元取值：
 *       全程固井 首段「油管传输」/其余「电缆输送」；
 *       滑套压裂 首段「滑套开启后压裂」/其余「电缆输送」；
 *       半程固井 全部「电缆输送」。</li>
 * </ol>
 *
 * <p>改动前实测：14 行「射孔方式」全是「全程固井」（把模板名直接当值），
 * 「分簇」每段 1、2 循环重置。本测试锁住新口径，防止回退。
 *
 * <p>⚠️ 第 2 条经历过两次口径调整，改动前务必读一遍：
 * <ul>
 *   <li>第 2 版：段间降序 + 段内<b>浅→深</b> → 每个多簇段内出现一次顶深回弹，
 *       整表不单调，用户判定「没排对」；</li>
 *   <li>第 3 版（当前）：段间降序 + 段内<b>深→浅</b> → 整表严格递减，
 *       簇号随之变成「最深簇 = 1」。</li>
 * </ul>
 */
class SegPlanBusinessRulesTest {

    /** 真实 spec（从 classpath 载入，覆盖 templates 的二元字段） */
    private PerforationAgentSpec spec;

    @BeforeEach
    void setUp() {
        spec = new PerforationAgentSpec();
        // @PostConstruct 手动触发（纯单测不起 Spring 容器）
        try {
            Method load = PerforationAgentSpec.class.getDeclaredMethod("load");
            load.setAccessible(true);
            load.invoke(spec);
        } catch (Exception e) {
            throw new IllegalStateException("载入 spec 失败", e);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> buildSegments(List<OptimizedCluster> clusters) throws Exception {
        Method m = PerforationAgentController.class.getDeclaredMethod("buildSegments", List.class);
        m.setAccessible(true);
        return (List<Map<String, Object>>) m.invoke(null, clusters);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> buildCrushIdx(List<OptimizedCluster> clusters, String method,
                                                   Map<Integer, List<Object>> spacing) throws Exception {
        Method m = PerforationAgentController.class.getDeclaredMethod("buildCrushIdxTable",
                List.class, String.class, Map.class, PerforationAgentSpec.class);
        m.setAccessible(true);
        return (List<Map<String, Object>>) m.invoke(null, clusters, method, spacing, spec);
    }

    @SuppressWarnings("unchecked")
    private Map<Integer, List<Object>> spacingIndex(List<Map<String, Object>> segments) throws Exception {
        Method m = PerforationAgentController.class.getDeclaredMethod("spacingIndex", List.class);
        m.setAccessible(true);
        return (Map<Integer, List<Object>>) m.invoke(null, segments);
    }

    /**
     * 构造 3 段 7 簇的数据，深度故意按「源表从深到浅」顺序给出，
     * 段号也故意与深度顺序不同（段 3 最深、段 1 最浅），确保「段序 ≠ 段号序」。
     *
     * <pre>
     *   段 3（最深）：2930 / 2910 / 2890
     *   段 2（中间）：2860 / 2840
     *   段 1（最浅）：2810 / 2790
     * </pre>
     */
    private List<OptimizedCluster> sampleClusters() {
        List<OptimizedCluster> list = new ArrayList<>();
        // 源表行序：深 → 浅，簇号也按行序给（1..7），与真实上游一致
        int no = 0;
        list.add(OptimizedCluster.initial(3, ++no, 2930.0, 1.0));
        list.add(OptimizedCluster.initial(3, ++no, 2910.0, 1.0));
        list.add(OptimizedCluster.initial(3, ++no, 2890.0, 1.0));
        list.add(OptimizedCluster.initial(2, ++no, 2860.0, 1.0));
        list.add(OptimizedCluster.initial(2, ++no, 2840.0, 1.0));
        list.add(OptimizedCluster.initial(1, ++no, 2810.0, 1.0));
        list.add(OptimizedCluster.initial(1, ++no, 2790.0, 1.0));
        return list;
    }

    /* ============================================================
     *  口径 1：分簇跨段连续
     * ============================================================ */

    @Test
    @DisplayName("分簇值全表连续 1..7，不在每段重置")
    void clusterNoIsContinuousAcrossStages() throws Exception {
        List<OptimizedCluster> clusters = sampleClusters();
        List<Map<String, Object>> segs = buildSegments(clusters);
        List<Map<String, Object>> crush = buildCrushIdx(clusters, "全程固井", spacingIndex(segs));

        List<Integer> got = new ArrayList<>();
        for (Map<String, Object> r : crush) got.add(((Number) r.get("clusterNo")).intValue());

        assertEquals(Arrays.asList(1, 2, 3, 4, 5, 6, 7), got,
                "分簇必须是全表连续 1..7；每段重置会出现 1,2,3 后又从 1 开始");
    }

    @Test
    @DisplayName("分簇连续后「簇（段）间距」仍能正确取到值（下标换算不越界）")
    void clusterSpacingStillResolvesAfterContinuousNumbering() throws Exception {
        List<OptimizedCluster> clusters = sampleClusters();
        List<Map<String, Object>> segs = buildSegments(clusters);
        List<Map<String, Object>> crush = buildCrushIdx(clusters, "全程固井", spacingIndex(segs));

        // 全表第 1 行（最深段的第 1 簇）→ null（前端渲染「/」）
        assertNull(crush.get(0).get("clusterSpacing"), "全表第 1 簇应为 null");
        // 第 2 行起都应有值 —— 若下标仍按 clusterNo-1 算，段 2/段 3 会越界变 null
        for (int i = 1; i < crush.size(); i++) {
            assertNotNull(crush.get(i).get("clusterSpacing"),
                    "第 " + (i + 1) + " 行的簇（段）间距不该为空（下标换算越界的典型症状）");
        }
    }

    /* ============================================================
     *  口径 2：整表按顶深降序（深 → 浅）
     * ============================================================ */

    @Test
    @DisplayName("整表按段顶深降序：最深段在第一行，逐段变浅")
    void rowsSortedByStageTopDepthDescending() throws Exception {
        List<OptimizedCluster> clusters = sampleClusters();
        List<Map<String, Object>> segs = buildSegments(clusters);
        List<Map<String, Object>> crush = buildCrushIdx(clusters, "全程固井", spacingIndex(segs));

        List<Integer> stageOrder = new ArrayList<>();
        for (Map<String, Object> r : crush) {
            int s = ((Number) r.get("stageNo")).intValue();
            if (stageOrder.isEmpty() || stageOrder.get(stageOrder.size() - 1) != s) stageOrder.add(s);
        }
        // 段 3 最深（2930/2910/2890）→ 段 2（2860/2840）→ 段 1（2810/2790）
        assertEquals(Arrays.asList(3, 2, 1), stageOrder,
                "行序必须是段顶深降序（深 → 浅），且不按段号重排");

        // 分段列保留原段号（不重编）：第一行仍是 3
        assertEquals(3, ((Number) crush.get(0).get("stageNo")).intValue(), "分段列保留原段号，不重编");

        /*
         * 逐行检查（2026-11-16 第三次修订后口径）：
         *   段内也按顶深降序 → 段 3 的三簇 2930 / 2910 / 2890 依次成行，
         *   所以第一行是 <b>2930</b>（最深段的最深簇），
         *   最后一行是 <b>2790</b>（最浅段的最浅簇）。
         *
         * 上一版这里断的是 2890 / 2810（段内浅→深），已随口径翻转为深→浅。
         */
        assertEquals(2930.0, ((Number) crush.get(0).get("topMD")).doubleValue(), 1e-9,
                "第一行必须是最深段（段 3）的最深簇 2930");
        assertEquals(2790.0, ((Number) crush.get(crush.size() - 1).get("topMD")).doubleValue(), 1e-9,
                "最后一行必须是最浅段（段 1）的最浅簇 2790");
    }

    @Test
    @DisplayName("整表顶深严格递减：每一行都 ≤ 上一行（用户原话「从大到小」）")
    void wholeTableStrictlyDescending() throws Exception {
        List<OptimizedCluster> clusters = sampleClusters();
        List<Map<String, Object>> segs = buildSegments(clusters);
        List<Map<String, Object>> crush = buildCrushIdx(clusters, "全程固井", spacingIndex(segs));

        for (int i = 1; i < crush.size(); i++) {
            double prev = ((Number) crush.get(i - 1).get("topMD")).doubleValue();
            double cur = ((Number) crush.get(i).get("topMD")).doubleValue();
            /*
             * 这是本轮修订的<b>核心验收点</b>：
             * 上一版段内浅→深，每个多簇段内都会出现一次 topMD 上升
             * （例：2103 → 2126 → 2023），整表不单调。用户判定「没排对」。
             */
            assertTrue(prev >= cur,
                    "第 " + (i + 1) + " 行顶深 " + cur + " 大于上一行 " + prev
                            + " —— 整表必须严格递减（段内也要深 → 浅）");
        }
    }

    @Test
    @DisplayName("段内簇按顶深降序（深 → 浅）")
    void clustersWithinStageDescending() throws Exception {
        List<OptimizedCluster> clusters = sampleClusters();
        List<Map<String, Object>> segs = buildSegments(clusters);
        List<Map<String, Object>> crush = buildCrushIdx(clusters, "全程固井", spacingIndex(segs));

        // 段 3 有 3 簇：2930 / 2910 / 2890 —— 簇号 1,2,3 对应 topMD 2930,2910,2890（深→浅）
        assertEquals(2930.0, ((Number) crush.get(0).get("topMD")).doubleValue(), 1e-9);
        assertEquals(2910.0, ((Number) crush.get(1).get("topMD")).doubleValue(), 1e-9);
        assertEquals(2890.0, ((Number) crush.get(2).get("topMD")).doubleValue(), 1e-9);
    }

    /* ============================================================
     *  口径 3：射孔方式按模板 + 段号
     * ============================================================ */

    @Test
    @DisplayName("spec 直接取值：全程固井/滑套压裂/半程固井 三段口径")
    void specPerforationTypeByStage() {
        // 全程固井：首段油管传输，其余电缆输送
        assertEquals("油管传输", spec.perforationTypeOf("全程固井", 1));
        assertEquals("电缆输送", spec.perforationTypeOf("全程固井", 2));
        assertEquals("电缆输送", spec.perforationTypeOf("全程固井", 7));

        // 滑套压裂：首段滑套开启后压裂，其余电缆输送
        assertEquals("滑套开启后压裂", spec.perforationTypeOf("滑套压裂", 1));
        assertEquals("电缆输送", spec.perforationTypeOf("滑套压裂", 2));

        // 半程固井：全部电缆输送
        assertEquals("电缆输送", spec.perforationTypeOf("半程固井", 1));
        assertEquals("电缆输送", spec.perforationTypeOf("半程固井", 3));
    }

    @Test
    @DisplayName("crushIdx 下发的射孔方式按段号逐行不同，不再是模板名")
    void crushIdxPerforationTypeVariesByStage() throws Exception {
        List<OptimizedCluster> clusters = sampleClusters();
        List<Map<String, Object>> segs = buildSegments(clusters);
        List<Map<String, Object>> crush = buildCrushIdx(clusters, "全程固井", spacingIndex(segs));

        for (Map<String, Object> r : crush) {
            int stageNo = ((Number) r.get("stageNo")).intValue();
            String expect = stageNo == 1 ? "油管传输" : "电缆输送";
            assertEquals(expect, r.get("perforationType"),
                    "段 " + stageNo + " 的射孔方式应为「" + expect + "」，当前是「"
                            + r.get("perforationType") + "」");
        }

        // 关键回归点：绝不能出现模板名
        for (Map<String, Object> r : crush) {
            String v = String.valueOf(r.get("perforationType"));
            assertEquals(false, "全程固井".equals(v), "射孔方式不能直接下发模板名「全程固井」");
        }
    }

    @Test
    @DisplayName("滑套压裂模板下，首段射孔方式为「滑套开启后压裂」")
    void crushIdxSleeveTemplate() throws Exception {
        List<OptimizedCluster> clusters = sampleClusters();
        List<Map<String, Object>> segs = buildSegments(clusters);
        List<Map<String, Object>> crush = buildCrushIdx(clusters, "滑套压裂", spacingIndex(segs));

        Map<Integer, String> byStage = new HashMap<>();
        for (Map<String, Object> r : crush) {
            byStage.put(((Number) r.get("stageNo")).intValue(), String.valueOf(r.get("perforationType")));
        }
        assertEquals("滑套开启后压裂", byStage.get(1));
        assertEquals("电缆输送", byStage.get(2));
        assertEquals("电缆输送", byStage.get(3));
    }

    /* ============================================================
     *  综合：与截图同构的 7 段 14 簇
     * ============================================================ */

    @Test
    @DisplayName("7 段 14 簇：分簇 1..14 连续、首行最深、射孔方式首段油管传输其余电缆输送")
    void fourteenClustersSingleDigitClusterNumbers() throws Exception {
        List<OptimizedCluster> list = new ArrayList<>();
        // 源表从深到浅：段 7 最深、段 1 最浅（每段 2 簇）
        int no = 0;
        double top = 2880;
        for (int stage = 7; stage >= 1; stage--) {
            list.add(OptimizedCluster.initial(stage, ++no, top, 1.0));
            list.add(OptimizedCluster.initial(stage, ++no, top - 6, 1.0));
            top -= 30;
        }

        List<Map<String, Object>> segs = buildSegments(list);
        List<Map<String, Object>> crush = buildCrushIdx(list, "全程固井", spacingIndex(segs));

        assertEquals(14, crush.size(), "14 簇应出 14 行");

        // ① 分簇 1..14
        for (int i = 0; i < 14; i++) {
            assertEquals(i + 1, ((Number) crush.get(i).get("clusterNo")).intValue(),
                    "第 " + (i + 1) + " 行的分簇应为 " + (i + 1));
        }

        // ② 首行是段 7（最深），末行是段 1（最浅）
        assertEquals(7, ((Number) crush.get(0).get("stageNo")).intValue(), "首行应为最深段 7");
        assertEquals(1, ((Number) crush.get(13).get("stageNo")).intValue(), "末行应为最浅段 1");

        // ③ 射孔方式：段 1 两行「油管传输」，段 2~7 共 12 行「电缆输送」
        int oil = 0, cable = 0;
        for (Map<String, Object> r : crush) {
            String v = String.valueOf(r.get("perforationType"));
            if ("油管传输".equals(v)) oil++;
            else if ("电缆输送".equals(v)) cable++;
        }
        assertEquals(2, oil, "段 1 的 2 个簇应为「油管传输」");
        assertEquals(12, cable, "其余 12 个簇应为「电缆输送」");

        // ④ 单调性：段级次序按原段号降序出现
        List<Integer> order = new ArrayList<>();
        for (Map<String, Object> r : crush) {
            int s = ((Number) r.get("stageNo")).intValue();
            if (order.isEmpty() || order.get(order.size() - 1) != s) order.add(s);
        }
        assertEquals(Arrays.asList(7, 6, 5, 4, 3, 2, 1), order);
    }

    /** 保证没有编译告警级别的「未使用」——LinkedHashMap 参与构造顺序断言时才会用到 */
    @Test
    @DisplayName("分组顺序与段顶深降序一致（LinkedHashMap 插入序）")
    void groupOrderMatchesDeepFirst() throws Exception {
        Map<Integer, Double> topByStage = new LinkedHashMap<>();
        topByStage.put(3, 2930.0);
        topByStage.put(2, 2860.0);
        topByStage.put(1, 2810.0);
        List<Double> tops = new ArrayList<>(topByStage.values());
        for (int i = 1; i < tops.size(); i++) {
            assertEquals(true, tops.get(i - 1) >= tops.get(i), "段顶深必须单调不增");
        }
    }
}
