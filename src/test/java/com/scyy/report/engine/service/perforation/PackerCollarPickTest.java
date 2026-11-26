package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.model.perforation.OptimizedCluster;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「套管接箍位置」列的取值口径契约测试。
 *
 * <p><b>业务口径（2026-11-15 用户原话）：</b>
 * 「套管接箍位置：生产套管数据表找封隔器位置最接近的值的两个相邻的数
 * （大的数是第 1 簇，小的数是第 2 簇），第一段的第一簇没有分割器位置的使用顶深，
 * 封隔器初始位置再和套管接箍位置比较，避开 2m 以上，自动调整封隔器位置」
 *
 * <p>拆成四条可断言规则：
 * <ol>
 *   <li>多簇段：夹持对里<b>数值大的（更深）给第 1 簇，数值小的（更浅）给第 2 簇</b>；</li>
 *   <li>单簇段：没有第 1/第 2 簇之分，取离封隔器较近的那一支；</li>
 *   <li>一支接箍都没有：<b>回落为该簇顶深</b>（原来返 null，前端只能显示「/」）；</li>
 *   <li>封隔器初始位置 = 顶深 + 20 取整；与接箍冲突时避让 2m。</li>
 * </ol>
 *
 * <p>为什么值得写测试：这四条里有三条是「静默错」——
 * 取值错了页面照常显示一个数字，导出照常有值，只有断言能拦住回归。
 */
class PackerCollarPickTest {

    private static final double AVOID = 2.0;

    /**
     * 多簇段：第 1 簇取大值（更深）、第 2 簇取小值（更浅）。
     *
     * <p>构造夹持对：封隔器在 2920+20 = 2940，取接箍 {2905.5, 2943.0}。
     */
    @Test
    @DisplayName("多簇段：第1簇取数值大的接箍，第2簇取数值小的")
    void multiClusterBigGoesToFirst() {
        PackerPositionCalculator calc = new PackerPositionCalculator();
        List<Double> collars = new ArrayList<>(Arrays.asList(2905.5, 2943.0));

        // 本段共 2 簇，簇号 1
        PackerPositionCalculator.PackerResult c1 =
                calc.calculatePackerPosition(2920.0, collars, AVOID, 1, 2);
        // 本段共 2 簇，簇号 2
        PackerPositionCalculator.PackerResult c2 =
                calc.calculatePackerPosition(2896.0, collars, AVOID, 2, 2);

        assertNotNull(c1.getCasingCollar(), "第1簇接箍不应为 null");
        assertNotNull(c2.getCasingCollar(), "第2簇接箍不应为 null");
        assertEquals(2943.0, c1.getCasingCollar(), 1e-9,
                "第1簇应取数值大的接箍（更深的 2943）");
        assertEquals(2905.5, c2.getCasingCollar(), 1e-9,
                "第2簇应取数值小的接箍（更浅的 2905.5）");
        assertTrue(c1.getCasingCollar() > c2.getCasingCollar(),
                "第1簇值必须大于第2簇值 —— 业务原话「大的数是第1簇」");
    }

    /**
     * 单簇段：没有「第 1 / 第 2」之分，取离封隔器较近的一支。
     *
     * <p>封隔器 3031（3011+20），接箍 {2865.6, 3200}：
     * 与 2865.6 差 165.4、与 3200 差 169，取更近的 2865.6。
     */
    @Test
    @DisplayName("单簇段：取离封隔器较近的接箍，不按大小分簇")
    void singleClusterPicksNearest() {
        PackerPositionCalculator calc = new PackerPositionCalculator();
        List<Double> collars = new ArrayList<>(Arrays.asList(2865.6, 3200.0));

        PackerPositionCalculator.PackerResult r =
                calc.calculatePackerPosition(3011.0, collars, AVOID, 1, 1);

        assertEquals(3031.0, r.getPosition(), 1e-9, "封隔器 = 3011 + 20 = 3031");
        assertEquals(2865.6, r.getCasingCollar(), 1e-9,
                "单簇段取离封隔器较近的 2865.6（差 165.4 < 169）");
    }

    /**
     * <b>一条接箍都没有时必须回落为该簇顶深</b>，不能返回 null。
     *
     * <p>这是 2026-11-15 新补的口径：业务原话「第一段的第一簇没有分割器位置
     * 的使用顶深」。早期实现返回 null → 前端显示「/」→ 用户只能手填，
     * 等于无套管数据时这一列彻底失效。
     */
    @Test
    @DisplayName("无任何接箍：接箍位置回落为该簇顶深")
    void noCollarFallsBackToTopMD() {
        PackerPositionCalculator calc = new PackerPositionCalculator();

        PackerPositionCalculator.PackerResult r =
                calc.calculatePackerPosition(3011.0, new ArrayList<>(), AVOID, 1, 2);

        assertNotNull(r.getCasingCollar(), "无接箍也不能返 null，必须回落顶深");
        assertEquals(3011.0, r.getCasingCollar(), 1e-9,
                "无接箍时应填该簇顶深 3011");
        assertEquals(3031.0, r.getPosition(), 1e-9, "封隔器仍按 顶深+20");
    }

    /** collars 为 null 时同样回落顶深，不能抛 NPE */
    @Test
    @DisplayName("接箍列表为 null：同样回落顶深，不抛异常")
    void nullCollarListFallsBack() {
        PackerPositionCalculator calc = new PackerPositionCalculator();
        PackerPositionCalculator.PackerResult r =
                calc.calculatePackerPosition(2806.0, null, AVOID, 1, 1);
        assertEquals(2806.0, r.getCasingCollar(), 1e-9);
    }

    /**
     * 封隔器压在接箍上时，避让 ≥ 2m 且仍留在夹持区间内。
     */
    @Test
    @DisplayName("封隔器与接箍冲突：自动避让 2m 以上")
    void packerAvoidsCollar() {
        PackerPositionCalculator calc = new PackerPositionCalculator();
        // 封隔器初值 2940，接箍正好在 2940 与 2960 → 必须挪开
        List<Double> collars = new ArrayList<>(Arrays.asList(2940.0, 2960.0));

        PackerPositionCalculator.PackerResult r =
                calc.calculatePackerPosition(2920.0, collars, AVOID, 1, 2);

        assertTrue(Math.abs(r.getPosition() - 2940.0) >= AVOID,
                "调整后位置必须与接箍至少差 " + AVOID + "m，实际=" + r.getPosition());
        assertTrue(Math.abs(r.getPosition() - 2960.0) >= AVOID,
                "调整后位置必须与另一支接箍也至少差 " + AVOID + "m，实际=" + r.getPosition());
        assertTrue(r.isAdjusted(), "发生过避让时应标记 adjusted");
    }

    /**
     * 批量入口：按段统计簇数后才能正确分「单簇取较近 / 多簇分大小值」。
     */
    @Test
    @DisplayName("calculateAll：同段 2 簇按簇号分大小值")
    void calculateAllSplitsByClusterNo() {
        PackerPositionCalculator calc = new PackerPositionCalculator();
        List<Double> collars = new ArrayList<>(Arrays.asList(2905.5, 2943.0));

        List<OptimizedCluster> clusters = new ArrayList<>();
        clusters.add(OptimizedCluster.initial(2, 1, 2920.0, 1.0));
        clusters.add(OptimizedCluster.initial(2, 2, 2896.0, 1.0));

        calc.calculateAll(clusters, collars, AVOID);

        Double collar1 = clusters.get(0).getCasingCollar();
        Double collar2 = clusters.get(1).getCasingCollar();
        assertNotNull(collar1);
        assertNotNull(collar2);
        assertEquals(2943.0, collar1, 1e-9, "同段第1簇取大值");
        assertEquals(2905.5, collar2, 1e-9, "同段第2簇取小值");
    }

    /**
     * <b>真实链路场景：clusterNo 尚未赋值（全为 0），段内序号必须按顶深降序推。</b>
     *
     * <p>为什么这个用例非写不可：
     * 上一个用例手工把 clusterNo 设成 1 / 2，掩盖了「按 clusterNo 排序」的实现。
     * 而 {@code calculateAll} 由 {@code PerforationDesignAgent} 在<b>生成阶段</b>调用，
     * 那时 {@code clusterNo} 还是默认 0 —— 按它排序等于「保持传入顺序」，
     * 接箍归属会随数据源行序漂移（源表是深→浅，换一份浅→深的就直接错）。
     *
     * <p>构造一段 4 簇（顶深 2930 / 2910 / 2890 / 2870），传入顺序刻意打乱，
     * 且簇号全为 0。期望：最深 2930 = 段内第 1 簇 → 拿更深接箍（lower）；
     * 次深 2910 = 第 2 簇 → 拿更浅接箍（upper）；2930 与 2910 各自夹持对独立计算。
     *
     * <p>⚠️ 本用例暴露过一个真实缺陷（2026-11-16 已修）：{@code calculateAll}
     * 传进去的已经是「段内 1 基序号」，而 {@code pickCollarForCluster} 又做了一次
     * 反推减基 → 段内第 3 簇被算成 idx=2（偶数）拿了 lower。真实链路因
     * {@code clusterNo} 尚未赋值（全 0）导致 {@code (0-1)%n = -1}、负数取模不为 0，
     * 方向碰巧对不对齐都被掩盖，只有段内 ≥3 簇才显形 —— 这个用例就是为此而写。
     */
    @Test
    @DisplayName("clusterNo 全为 0（真实生成阶段）：段内序号按顶深降序推，不依赖簇号")
    void calculateAllIgnoresUnassignedClusterNo() {
        PackerPositionCalculator calc = new PackerPositionCalculator();
        // 接箍间隔 30m，保证每个簇顶深+20 都落在同一对夹持接箍里
        List<Double> collars = new ArrayList<>(Arrays.asList(2850.0, 2880.0, 2900.0, 2920.0, 2940.0, 2960.0));

        List<OptimizedCluster> clusters = new ArrayList<>();
        // 故意乱序传入，且 4 个簇的 clusterNo 全为 0（未赋值）
        clusters.add(OptimizedCluster.initial(3, 0, 2890.0, 1.0));
        clusters.add(OptimizedCluster.initial(3, 0, 2930.0, 1.0));
        clusters.add(OptimizedCluster.initial(3, 0, 2870.0, 1.0));
        clusters.add(OptimizedCluster.initial(3, 0, 2910.0, 1.0));

        calc.calculateAll(clusters, collars, AVOID);

        // 找出各簇算完后的结果（列表顺序未变，按下标回取）
        Double c2930 = clusters.get(1).getCasingCollar();
        Double c2910 = clusters.get(3).getCasingCollar();
        Double c2890 = clusters.get(0).getCasingCollar();
        Double c2870 = clusters.get(2).getCasingCollar();

        assertNotNull(c2930, "最深簇接箍不应为 null");
        assertNotNull(c2910, "次深簇接箍不应为 null");

        // 2930 顶深 → 封隔器初值 2950，夹持对 {2940, 2960}；段内第1簇 → 取更深 2960
        assertEquals(2960.0, c2930, 1e-9,
                "段内第1簇（最深 2930）应取更深接箍 2960，不能因 clusterNo=0 而错位");
        // 2910 顶深 → 封隔器初值 2930，夹持对 {2920, 2940}；段内第2簇 → 取更浅 2920
        assertEquals(2920.0, c2910, 1e-9,
                "段内第2簇（次深 2910）应取更浅接箍 2920");
        assertTrue(c2930 > c2910, "第1簇接箍必须大于第2簇 —— 「大的数是第1簇」");

        // 第 3、4 簇按奇偶交替：段内第 3 簇（奇数）→ lower；第 4 簇（偶数）→ upper
        // 只为验证「方向稳定、不返回 null」—— 业务上每段极少超过 2 簇，这不算强业务约束
        assertNotNull(c2890, "第3簇也不能为 null");
        assertNotNull(c2870, "第4簇也不能为 null");
        // 2890 顶深 → 封隔器初值 2910，夹持对 {2900, 2920}；第3簇（奇数）→ lower 2920
        assertEquals(2920.0, c2890, 1e-9,
                "段内第3簇（2890）应取更深接箍 2920（奇数→lower）");
        // 2870 顶深 → 封隔器初值 2890，夹持对 {2880, 2900}；第4簇（偶数）→ upper 2880
        assertEquals(2880.0, c2870, 1e-9,
                "段内第4簇（2870）应取更浅接箍 2880（偶数→upper）");
    }
}
