package com.scyy.report.engine.model.perforation;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 分段射孔方案智能优化结果
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PerforationOptimizeResult {

    /** 优化后的簇列表 */
    @Builder.Default
    private List<OptimizedCluster> clusters = new ArrayList<>();

    /** 调整汇总 */
    private AdjustSummary adjustSummary;

    /** 封隔器汇总 */
    private PackerSummary packerSummary;

    /** 警告信息 */
    @Builder.Default
    private List<String> warnings = new ArrayList<>();

    /** 曲线数据（供前端图渲染用） */
    private ClusterCurveData curves;
}
