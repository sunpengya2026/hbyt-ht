package com.scyy.report.engine.model.perforation;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 曲线单点：深度(MD)与测量值的配对。
 *
 * <p>用于 MSE 曲线、全烃值曲线、伽马曲线等一维测井数据的统一表示。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CurvePoint {

    /** 深度，单位：m（Measured Depth） */
    private double md;

    /** 测量值（MSE / 全烃 / 伽马等） */
    private double value;
}
