package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.model.perforation.ClusterCurveData;
import com.scyy.report.engine.model.perforation.OptimizedCluster;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 射孔簇「顶深 / 底深」方向的契约测试。
 *
 * <p><b>业务口径（2026-11-14 用户明确纠正）：</b>深度数值越大越深，
 * 所以<b>簇底深 = 簇顶深 + 厚度</b>。原话是「底深是顶深 +1 或者 +2，不是 -1」。
 *
 * <p>为什么值得专门写测试：这个方向搞反时系统<b>不会报任何错</b> ——
 * 生成成功、保存成功、导出成功，只是页面上印出「顶深 2708、底深 2707」
 * 这种底比顶还浅的井段。属于最典型的静默错误，只有断言能拦住回归。
 *
 * <p>历史背景：{@code ClusterDepthOptimizer} 与
 * {@code ClusterStructureGenerator} 早期全文件用 {@code top - thickness}，
 * 导致库里 {@code COMM_WB_POR_ROW} 的 CRUSH_IDX 行有 1676/1964 条顶深大于底深。
 */
class ClusterDepthDirectionTest {

    /** 多簇段：每簇 1m */
    private static final double MULTI_CLUSTER_THICKNESS = 1.0;
    /** 单簇段：整段 2m */
    private static final double SINGLE_CLUSTER_THICKNESS = 2.0;

    @Test
    @DisplayName("OptimizedCluster.initial：簇底深 = 簇顶深 + 厚度（多簇段 1m）")
    void initialBottomIsTopPlusThickness() {
        OptimizedCluster c = OptimizedCluster.initial(1, 1, 2708.0, MULTI_CLUSTER_THICKNESS);
        assertEquals(2708.0, c.getOptimizedMD(), 1e-9, "簇顶深应保持设计值");
        assertEquals(2709.0, c.getClusterBottomMD(), 1e-9,
                "簇底深必须是 2708 + 1 = 2709，而不是 2707");
    }

    @Test
    @DisplayName("OptimizedCluster.initial：单簇段 2m → 底深 = 顶深 + 2")
    void initialSingleClusterThicknessTwo() {
        OptimizedCluster c = OptimizedCluster.initial(1, 1, 3011.0, SINGLE_CLUSTER_THICKNESS);
        assertEquals(3013.0, c.getClusterBottomMD(), 1e-9,
                "单簇段厚 2m → 底深 3013（业务原话「+2」）");
    }

    @Test
    @DisplayName("ClusterStructureGenerator：无逐簇明细时，兜底切分也必须是底 > 顶")
    void generatorFallbackClustersGoDeeper() {
        ClusterStructureGenerator gen = new ClusterStructureGenerator();

        // 一段 2 簇，源表只给了段顶深 2880，没给段底深 → 走「顶深 + 厚度」兜底
        List<Map<String, Object>> source = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("stageNo", 1);
        row.put("mdTop", 2880.0);
        row.put("clustering", true);
        source.add(row);

        List<OptimizedCluster> clusters = gen.generateStructure(source);
        assertFalse(clusters.isEmpty(), "应至少生成 1 个簇");

        for (OptimizedCluster c : clusters) {
            assertTrue(c.getClusterBottomMD() > c.getOptimizedMD(),
                    "簇底深必须大于簇顶深：顶=" + c.getOptimizedMD()
                            + " 底=" + c.getClusterBottomMD());
            assertEquals(c.getOptimizedMD() + c.getThickness(), c.getClusterBottomMD(), 1e-6,
                    "底深应严格等于顶深 + 厚度");
        }
    }

    @Test
    @DisplayName("ClusterDepthOptimizer：接箍避让后仍满足底深 = 顶深 + 厚度")
    void optimizerKeepsDirectionAfterCollarAvoidance() {
        ClusterDepthOptimizer optimizer = new ClusterDepthOptimizer();

        // 接箍正好压在 2708~2712 上，逼优化器挪位置
        ClusterCurveData data = new ClusterCurveData();
        for (double md : new double[]{2708, 2709, 2710, 2711, 2712}) {
            data.addCollar(md);
        }

        OptimizedCluster c = OptimizedCluster.initial(1, 1, 2708.0, MULTI_CLUSTER_THICKNESS);
        optimizer.optimize(c, data, 10.0, 5.0, 2.0);

        assertEquals(c.getOptimizedMD() + c.getThickness(), c.getClusterBottomMD(), 1e-6,
                "优化后底深仍必须是「顶深 + 厚度」，顶=" + c.getOptimizedMD()
                        + " 底=" + c.getClusterBottomMD());
    }

    @Test
    @DisplayName("depthRangeText：区间文本是「小-大」（顶在前、底在后）")
    void depthRangeTextOrder() {
        OptimizedCluster c = OptimizedCluster.initial(1, 1, 2071.0, MULTI_CLUSTER_THICKNESS);
        assertEquals("2071.0-2072.0m", c.depthRangeText(), "区间文本应为 顶-底，且底更大");
    }

    @Test
    @DisplayName("空接箍列表时优化器不动设计值，方向不变")
    void noCollarKeepsDesignPoint() {
        ClusterDepthOptimizer optimizer = new ClusterDepthOptimizer();
        OptimizedCluster c = OptimizedCluster.initial(2, 1, 2920.0, MULTI_CLUSTER_THICKNESS);
        ClusterCurveData data = new ClusterCurveData();   // 不添加任何接箍

        optimizer.optimize(c, data, 10.0, 5.0, 2.0);

        assertEquals(2920.0, c.getOptimizedMD(), 1e-9);
        assertEquals(2921.0, c.getClusterBottomMD(), 1e-9);
    }
}
