package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.controller.PerforationAgentController;
import com.scyy.report.engine.model.perforation.OptimizedCluster;
import com.scyy.report.engine.service.PerforationAgentSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 段级「射孔井段顶深 / 底深」方向契约测试。
 *
 * <p>背景（2026-11-14 实测发现）：段顶/段底曾经取「本段第 1 簇的顶」和
 * 「本段最后 1 簇的底」，但<b>簇列表顺序跟随压裂点表原始行序</b>——
 * 源表通常从深往浅写，所以同段第 1 簇反而是最深的那一簇，结果印出
 * 例如 {@code 2788 ~ 2765} 这种「段底比段顶还浅」的反向井段。
 *
 * <p>本测试锁住两条契约：
 * <ol>
 *   <li>无论传入的簇是「深→浅」还是「浅→深」，段顶取最浅簇顶、段底取最深簇底；</li>
 *   <li>恒有 {@code startDepth < endDepth}，且 {@code endDepth} 等于全段簇底的最大值。</li>
 * </ol>
 */
class SegDepthDirectionTest {

    /** `buildSegments` 是 private static，用反射调用以绑定真实实现 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> invoke(List<OptimizedCluster> clusters) throws Exception {
        Method m = PerforationAgentController.class
                .getDeclaredMethod("buildSegments", List.class);
        m.setAccessible(true);
        return (List<Map<String, Object>>) m.invoke(null, clusters);
    }

    @Test
    @DisplayName("簇列表是「深 → 浅」时，段顶仍取最浅簇顶、段底取最深簇底")
    void deepToShallowOrderStillProducesAscendingRange() throws Exception {
        // 段 1，两簇：C1 顶 2788 底 2789（浅的是 2764 ~ 2765，注意这里深在前）
        OptimizedCluster c1 = OptimizedCluster.initial(1, 1, 2788.0, 1.0);
        OptimizedCluster c2 = OptimizedCluster.initial(1, 2, 2764.0, 1.0);

        // 故意按「深 → 浅」传入（复现压裂点表原始行序）
        List<Map<String, Object>> segs = invoke(new ArrayList<>(Arrays.asList(c1, c2)));

        assertEquals(1, segs.size(), "应只生成 1 段");
        Map<String, Object> s = segs.get(0);
        assertEquals(2764.0, ((Number) s.get("startDepth")).doubleValue(), 1e-9,
                "段顶深必须是最浅簇的顶深 2764");
        assertEquals(2789.0, ((Number) s.get("endDepth")).doubleValue(), 1e-9,
                "段底深必须是最深簇的底深 2789");
        assertTrue(((Number) s.get("startDepth")).doubleValue()
                        < ((Number) s.get("endDepth")).doubleValue(),
                "段顶深必须小于段底深（数值越大越深）");
    }

    @Test
    @DisplayName("簇列表是「浅 → 深」时结果一致（顺序无关）")
    void shallowToDeepOrderGivesSameResult() throws Exception {
        OptimizedCluster c1 = OptimizedCluster.initial(1, 1, 2788.0, 1.0);
        OptimizedCluster c2 = OptimizedCluster.initial(1, 2, 2764.0, 1.0);

        List<Map<String, Object>> segs = invoke(new ArrayList<>(Arrays.asList(c2, c1)));
        Map<String, Object> s = segs.get(0);
        assertEquals(2764.0, ((Number) s.get("startDepth")).doubleValue(), 1e-9);
        assertEquals(2789.0, ((Number) s.get("endDepth")).doubleValue(), 1e-9);
    }

    @Test
    @DisplayName("单簇 2m 段：段底 = 段顶 + 2")
    void singleClusterStageUsesTwoMeterThickness() throws Exception {
        OptimizedCluster c = OptimizedCluster.initial(2, 1, 3011.0, 2.0);
        List<Map<String, Object>> segs = invoke(new ArrayList<>(Arrays.asList(c)));
        Map<String, Object> s = segs.get(0);
        assertEquals(3011.0, ((Number) s.get("startDepth")).doubleValue(), 1e-9);
        assertEquals(3013.0, ((Number) s.get("endDepth")).doubleValue(), 1e-9,
                "单簇段厚 2m → 段底 3013");
    }

    @Test
    @DisplayName("多段时每段的 startDepth 都小于 endDepth")
    void everyStageHasAscendingRange() throws Exception {
        List<OptimizedCluster> all = new ArrayList<>();
        // 段 1（深）与段 2（浅），各 2 簇，均按深→浅传入
        all.add(OptimizedCluster.initial(1, 1, 2920.0, 1.0));
        all.add(OptimizedCluster.initial(1, 2, 2900.0, 1.0));
        all.add(OptimizedCluster.initial(2, 1, 2850.0, 1.0));
        all.add(OptimizedCluster.initial(2, 2, 2830.0, 1.0));

        List<Map<String, Object>> segs = invoke(all);
        assertEquals(2, segs.size());
        for (Map<String, Object> s : segs) {
            double st = ((Number) s.get("startDepth")).doubleValue();
            double en = ((Number) s.get("endDepth")).doubleValue();
            assertTrue(st < en, "段 " + s.get("segmentNo") + " 出现反向井段：" + st + " ~ " + en);
        }
    }

    @Test
    @DisplayName("射孔长度（厚度）= Σ 本段各簇厚度（单簇 2、多簇每簇 1）")
    void perforationLengthIsSumOfThicknesses() throws Exception {
        List<OptimizedCluster> all = new ArrayList<>(Arrays.asList(
                OptimizedCluster.initial(1, 1, 2788.0, 1.0),
                OptimizedCluster.initial(1, 2, 2764.0, 1.0)));
        List<Map<String, Object>> segs = invoke(all);
        Map<String, Object> s = segs.get(0);
        /*
         * 口径（2026-11-15 二次修订，业务最新原话）：
         *   「厚度：当前段如果只有1簇 底深等于2 如果是2簇 底深等于1」。
         * 本段 2 簇，各厚 1m → 段级厚度 = 1 + 1 = 2.0。
         *
         * ⚠️ 中途曾按「max底 − min顶 = 25.0（跨度）」实现，业务已否定 ——
         *   跨度是两簇之间的空白，不是射开的厚度。
         */
        assertEquals(2.0, ((Number) s.get("perforationLength")).doubleValue(), 1e-9,
                "两簇段：1 + 1 = 2.0（纯射孔厚度，不含簇间空白）");
    }

    @Test
    @DisplayName("单簇段：厚度 = 该簇厚度 = 2")
    void singleClusterStageThicknessIsTwo() throws Exception {
        OptimizedCluster c = OptimizedCluster.initial(1, 1, 3011.0, 2.0);
        List<Map<String, Object>> segs = invoke(new ArrayList<>(Arrays.asList(c)));
        Map<String, Object> s = segs.get(0);
        assertEquals(2.0, ((Number) s.get("perforationLength")).doubleValue(), 1e-9,
                "单簇段厚 2m");
    }

    @Test
    @DisplayName("簇（段）间距：第一段第 1 簇为 null（页面显示「/」），第 2 簇起按公式逐簇算")
    void firstStageFirstClusterSpacingIsNull() throws Exception {
        /*
         * 口径（2026-11-15 第三次修订，业务原话）：
         *   「簇（段）间距（m）：第一段第1簇 填写/ 后面的等于上一簇的顶深-本簇的底深」
         *
         * 注意「第一段第1簇」是**簇级**限定，不是段级。
         * 第一段的第 2 簇同样有「上一簇」（第 1 簇），必须按公式算，
         * 不能在整段上一起置 null —— 曾经按段级实现，导致第一段除首簇外全部空白。
         */
        List<OptimizedCluster> all = new ArrayList<>(Arrays.asList(
                OptimizedCluster.initial(1, 1, 2920.0, 1.0),   // 深
                OptimizedCluster.initial(1, 2, 2896.0, 1.0))); // 浅

        List<Map<String, Object>> segs = invoke(all);
        Map<String, Object> s = segs.get(0);

        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) s.get("clusterSpacingList");
        assertNotNull(list, "必须下发逐簇间距列表");
        assertEquals(2, list.size());

        assertNull(list.get(0), "第一段第 1 簇（最深簇，行序第一行）填「/」→ null");
        /*
         * 第 2 簇：上一行是段内排序后的第 1 簇（最深簇 2920，底 2921），
         * 本簇顶 2896、底 2897
         *        → min(2920,2896)=2896, max(2921,2897)=2921 → |2896 − 2921| = 25
         */
        assertEquals(25.0, ((Number) list.get(1)).doubleValue(), 1e-9,
                "第一段第 2 簇 = |上一行簇顶 2896 − 本簇底 2921| = 25");

        assertNull(s.get("clusterSpacing"),
                "段级字段沿用本段第 1 簇 → 仍为 null（第一段首簇「/」）");
    }

    @Test
    @DisplayName("簇（段）间距：第 2 段起逐簇 = |上一簇顶深 − 本簇底深|")
    void laterStageSpacingIsPrevTopMinusThisBottom() throws Exception {
        /*
         * 第三次修订后是**簇级逐行滚动**，不再是「一段一个值」。
         *
         * 🔴 2026-11-16 第三次修订：段内已改为「深 → 浅」排序（整表顶深严格递减）。
         *    间距的<b>物理含义没变</b> —— 相邻两簇之间的空白长度，即
         *        min(两簇顶) − max(两簇底)  （取绝对值）
         *    但「相邻」是按<b>新行序</b>算的，所以跨段那一个值会变。
         *    实现上不再用「前一个元素顶深 − 本簇底深」，而是显式取两个边界，
         *    保证与列表方向解耦（再调一次排序方向，整列数字不会跳动）。
         *
         * 段 1（深）：2920 / 2896，厚 1
         *   → 重排后（深→浅）C1 顶 2920 底 2921，C2 顶 2896 底 2897
         * 段 2（浅）：2850 / 2830，厚 1
         *   → 重排后（深→浅）C1 顶 2850 底 2851，C2 顶 2830 底 2831
         *
         * 逐簇滚动（每一行与「上一行」比）：
         *   段1C1(2920) → 无上一行                      → null
         *   段1C2(2896) → 上一行 2920/2921
         *                → min(2920,2896)=2896, max(2921,2897)=2921 → 25
         *   段2C1(2850) → 上一行 2896/2897（段 1 末行）
         *                → min(2896,2850)=2850, max(2897,2851)=2897 → 47
         *   段2C2(2830) → 上一行 2850/2851
         *                → min(2850,2830)=2830, max(2851,2831)=2851 → 21
         *
         * ⚠️ 上一版这里断的是 89（段 2C1 = |段1末簇 2920 − 2831|）。段内翻成
         *    深→浅后，段 1 的「末行」从最深簇 2920 变成最浅簇 2896，
         *    于是 89 → 47。这是口径变更的必然结果，不是回归。
         */
        List<OptimizedCluster> all = new ArrayList<>(Arrays.asList(
                OptimizedCluster.initial(1, 1, 2920.0, 1.0),
                OptimizedCluster.initial(1, 2, 2896.0, 1.0),
                OptimizedCluster.initial(2, 1, 2850.0, 1.0),
                OptimizedCluster.initial(2, 2, 2830.0, 1.0)));

        List<Map<String, Object>> segs = invoke(all);
        assertEquals(2, segs.size());

        @SuppressWarnings("unchecked")
        List<Object> l1 = (List<Object>) segs.get(0).get("clusterSpacingList");
        @SuppressWarnings("unchecked")
        List<Object> l2 = (List<Object>) segs.get(1).get("clusterSpacingList");

        assertNull(l1.get(0), "全表第 1 簇 → 「/」");
        assertEquals(25.0, ((Number) l1.get(1)).doubleValue(), 1e-9, "段1C2 = |2896 − 2921|");
        assertEquals(47.0, ((Number) l2.get(0)).doubleValue(), 1e-9,
                "段2C1 = |段1末行簇顶 2896 − 本簇底 2851| = 47（跨段滚动，行序已翻为深→浅）");
        assertEquals(21.0, ((Number) l2.get(1)).doubleValue(), 1e-9,
                "段2C2 = |同段上一簇顶 2830 − 本簇底 2851| = 21");

        // 段级字段 = 本段第 1 簇的值
        assertEquals(47.0, ((Number) segs.get(1).get("clusterSpacing")).doubleValue(), 1e-9,
                "段级 clusterSpacing 沿用本段首簇值");
    }

    @Test
    @DisplayName("段内簇号重编：按顶深降序 1..N（最深簇 = 簇号 1）")
    void clusterNoIsRenumberedByTopDepth() throws Exception {
        /*
         * 上游 ClusterStructureGenerator 按源表行序给簇号，而源表通常深→浅写。
         * 若不在排序后重编，「第一段第1簇填/」「大值给第1簇」整体会错位一行。
         *
         * ⚠️ 重编发生在 buildSegments 内部（原地改 clusterNo），
         *    buildCrushIdxTable 本身不排序、只按传入列表顺序输出。
         *    真实调用链（见 generateStream）正是 buildSegments 先跑、crushIdx 后建，
         *    所以这里必须按同样顺序调，否则测的是未经重编的原始列表。
         *
         * 🔴 2026-11-16 第三次修订：段内方向已由「浅 → 深」翻成「深 → 浅」。
         *   业务原话「顶深-底深为从大到小排列」经确认指<b>整表每一行</b>都递减，
         *   段内也不例外。于是簇号方向随之反转：
         *       最深簇 = 簇号 1（原本是最浅簇拿 1）
         *   本用例的期望值已按新口径改写 —— 这不是回归，是口径变更。
         *
         * 簇号仍是<b>全表连续</b>（业务要求「分簇从 1 开始向后排，连续的数字」）。
         * 本例只有 1 段 2 簇，段内 1..N 与全表连续两种口径结果相同，
         * 跨段连续由 SegPlanBusinessRulesTest 覆盖。
         */
        List<OptimizedCluster> all = new ArrayList<>(Arrays.asList(
                OptimizedCluster.initial(1, 1, 2920.0, 1.0),   // 源表第 1 行 = 最深
                OptimizedCluster.initial(1, 2, 2896.0, 1.0))); // 源表第 2 行 = 最浅

        invoke(all);   // 触发排序 + 簇号重编

        /*
         * ⚠️ buildSegments 是在**局部分组副本**里排的，传入的 all 顺序不变，
         *    但每个簇对象的 clusterNo 已被原地改写（最深簇 = 1）。
         *    所以这里不能断言 all.get(0) 的顺序，只能断言簇号归属。
         */
        for (OptimizedCluster c : all) {
            if (Math.abs(c.getOptimizedMD() - 2920.0) < 1e-9) {
                assertEquals(1, c.getClusterNo(), "最深簇 2920 必须拿到簇号 1（段内深→浅）");
            } else {
                assertEquals(2, c.getClusterNo(), "最浅簇 2896 必须拿到簇号 2");
            }
        }

        // 2026-11-16 新增第 4 个参数 PerforationAgentSpec（射孔方式按段号二元取值）
        Method m = PerforationAgentController.class
                .getDeclaredMethod("buildCrushIdxTable", List.class, String.class, Map.class,
                        com.scyy.report.engine.service.PerforationAgentSpec.class);
        m.setAccessible(true);
        PerforationAgentSpec spec = new PerforationAgentSpec();
        Method load = PerforationAgentSpec.class.getDeclaredMethod("load");
        load.setAccessible(true);
        load.invoke(spec);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows =
                (List<Map<String, Object>>) m.invoke(null, all, "全程固井", null, spec);

        assertEquals(2, rows.size(), "2 簇 → 2 行");
        // 第 1 行应是按顶深降序重排后的最深簇（顶 2920），簇号被改成 1
        assertEquals(2920.0, ((Number) rows.get(0).get("topMD")).doubleValue(), 1e-9,
                "第 1 行按顶深降序 = 最深簇 2920");
        assertEquals(1, ((Number) rows.get(0).get("clusterNo")).intValue(),
                "最深簇簇号必须重编为 1");
        assertEquals(2896.0, ((Number) rows.get(1).get("topMD")).doubleValue(), 1e-9);
        assertEquals(2, ((Number) rows.get(1).get("clusterNo")).intValue());
    }

    @Test
    @DisplayName("封隔器位置：第一段留空，后续段 = 本段最大顶深 + 20")
    void packerPositionIsStageMaxTopPlus20() {
        /*
         * 口径（2026-11-15 第三次修订，业务原话）：
         *   「封隔器位置（m）：第一段空着 后面每段的封隔器位置值等于每段的最大顶深+20」
         *
         * 关键：是**段级**，同段各簇同值；基准是「最大顶深」（= 最深簇的顶深）。
         * 封隔器由 PackerPositionCalculator 独立计算，这里直接验证计算器本身。
         *
         * 传空接箍列表：没有接箍就不会触发避让调整，位置应恰好 = 最大顶深 + 20，
         * 便于断言；有接箍时的避让行为由 PackerCollarPickTest 覆盖。
         */
        List<OptimizedCluster> all = new ArrayList<>(Arrays.asList(
                OptimizedCluster.initial(1, 1, 2896.0, 1.0),   // 段1 最大顶深 2920
                OptimizedCluster.initial(1, 2, 2920.0, 1.0),
                OptimizedCluster.initial(2, 1, 2830.0, 1.0),   // 段2 最大顶深 2850
                OptimizedCluster.initial(2, 2, 2850.0, 1.0)));

        PackerPositionCalculator calc = new PackerPositionCalculator();
        calc.calculateAll(all, null, 2.0);

        for (OptimizedCluster c : all) {
            if (c.getStageNo() == 1) {
                assertNull(c.getPackerPosition(), "第一段封隔器留空（null，不是 0）");
            } else {
                assertEquals(2870.0, c.getPackerPosition(), 1e-9,
                        "段 2 封隔器 = 本段最大顶深 2850 + 20 = 2870（同段各簇同值）");
            }
        }
    }
}
