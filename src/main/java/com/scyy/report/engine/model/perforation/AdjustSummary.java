package com.scyy.report.engine.model.perforation;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 调整汇总统计
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AdjustSummary {

    /** 经 MSE 优化的簇数 */
    private int mseOptimized;

    /** 因避开套管接箍而调整的簇数 */
    private int collarAvoided;

    /** 未变动的簇数 */
    private int unchanged;
}
