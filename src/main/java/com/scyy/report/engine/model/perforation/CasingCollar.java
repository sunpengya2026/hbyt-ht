package com.scyy.report.engine.model.perforation;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 套管接箍（单根套管接头）。
 *
 * <p>来源是「套管接箍数据表」，表里每行一根套管，关键列是「下深」——
 * 即该根套管**接箍所在位置**的井深（MD）。分段射孔方案的两处计算都要拿它当约束：
 * <ul>
 *   <li>簇顶深 / 簇底深：与最近接箍的距离必须 ≥ 2m（接箍不能被射孔段打到）；</li>
 *   <li>封隔器位置：先取能「夹住」封隔器的上下两个接箍，再要求与接箍 ≥ 2m。</li>
 * </ul>
 *
 * <p>⚠️ 只保留 {@code md}（下深）是必须的，不要把「顶深」当成接箍位置用：
 * 顶深 = 下深 − 单根长度，两者差 9~12m，用它避让会让整表系统性偏移一根套管。
 * {@code topDepth} 与 {@code length} 只作为参考信息带出来（前端/报告展示用），
 * 不参与任何判定。
 *
 * <p>深度方向约定：**数值越大越深**。所以「夹住封隔器的上接箍」是 md 比封隔器小的那个，
 * 「下接箍」是 md 比封隔器大的那个。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CasingCollar {

    /** 接箍下深（m）—— 唯一的判定依据，对应套管数据表「下深」列 */
    private double md;

    /** 该根套管顶深（m），参考值，可为 null */
    private Double topDepth;

    /** 该根套管长度（m），参考值，可为 null */
    private Double length;

    /**
     * 只带下深的快捷构造。
     *
     * @param md 接箍下深(m)
     * @return 接箍对象
     */
    public static CasingCollar of(double md) {
        return new CasingCollar(md, null, null);
    }
}
