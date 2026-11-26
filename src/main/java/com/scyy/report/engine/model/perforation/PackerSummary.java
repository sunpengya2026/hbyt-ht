package com.scyy.report.engine.model.perforation;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 封隔器位置汇总
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PackerSummary {

    /** 封隔器总数 */
    private int total;

    /** 经调整位置的封隔器数 */
    private int adjusted;
}
