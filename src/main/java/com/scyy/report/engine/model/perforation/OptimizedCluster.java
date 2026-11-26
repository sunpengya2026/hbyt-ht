package com.scyy.report.engine.model.perforation;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 优化后的单簇射孔方案数据。
 *
 * <p>描述一个压裂段内某一射孔簇的全部工程参数，包括原始设计深度、
 * 经 MSE/全烃优化后的簇顶深、簇底深、封隔器位置及调整标记等元信息。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OptimizedCluster {

    /** 段号（从 1 开始） */
    private int stageNo;

    /** 簇号（在同一阶段内从 1 开始） */
    private int clusterNo;

    /**
     * 本簇所属段的<b>首簇全表簇号</b>（1 基），由
     * {@code PerforationAgentController.buildSegments} 在重编簇号时写入。
     *
     * <p>为什么需要：2026-11-16 起簇号改为「全表连续 1..N」（业务口径
     * 「分簇值从 1 开始向后排，连续的数字」），不再是每段重置。
     * 而「簇（段）间距」仍按段内列表逐簇取值，需要把全表簇号换算成
     * 段内 0 基下标：{@code i = clusterNo - clusterNoBase}。
     *
     * <p>🔴 曾经直接用 {@code clusterNo - 1} 当下标 —— 簇号跨段连续后，
     * 段 2 首簇（全表第 3 簇）算出下标 2，该段只有 2 簇时正好越界，
     * 返回 null → 「簇（段）间距」整列静默变「/」，一路零报错。
     *
     * <p>默认 1：构造出来的簇若没经过 buildSegments（单测、旧调用方），
     * 退化为「从 1 开始」的旧语义，此时段 1 仍然正确。
     */
    private int clusterNoBase = 1;

    /** 原始地质设计 MD（m），作为优化基准 */
    private double originalMD;

    /** 优化后簇顶深（m）；初始值等于 originalMD */
    private double optimizedMD;

    /**
     * 垂深 TVD（m）；地质设计压裂点参数表没给 TVD 时为 null。
     *
     * <p>与 MD 不同，TVD 是垂直深度，MSE 优选只搬 MD，TVD 保持设计值不动。
     */
    private Double tvd;

    /**
     * 簇底深（m）：簇顶深 + 厚度。
     *
     * <p>⚠️ 深度方向：<b>数值越大越深</b>（2026-11-14 业务口径纠正）。
     * 簇底一定在簇顶<b>下面</b>，所以底深 = 顶深 <b>加</b>厚度
     * （如簇顶 2708、厚 1m → 簇底 2709；厚 2m → 2710）。
     * 业务口径里的「底深是顶深 +1 或者 +2」就是字面意思。
     */
    private double clusterBottomMD;

    /** 射孔厚度（m）：分簇时 1m，不分簇时 2m */
    private double thickness;

    /** 簇顶深对应 MSE 值（MPa·m^(1/2)）；无数据时为 null */
    private Double mseValue;

    /** 簇顶深对应全烃值（%）；无数据时为 null */
    private Double totalHydrocarbon;

    /** 簇顶深对应伽马值（API）；无数据时为 null */
    private Double gammaValue;

    /**
     * 封隔器设置深度（m）。
     *
     * <p>🔴 2026-11-15 第三次修订起是 {@code Double} 而非 {@code double}：
     * 业务要求「封隔器位置：第一段空着」，需要 null 表示留空。
     * 用基本类型时只能填 0，前端会显示成 0.0 而不是「/」，
     * 且「0 深度」在井下数据里是合法值，后续无法区分「没算」和「真的是 0」。
     */
    private Double packerPosition;

    /** 是否因 MSE 约束或全烃优选发生过簇顶深调整 */
    private boolean mseAdjusted;

    /** 是否因套管接箍冲突发生过封隔器位置调整 */
    private boolean packerAdjusted;

    /**
     * 是否因套管接箍约束调整过簇顶深 / 簇底深。
     *
     * <p>与 {@link #mseAdjusted} 分开记：MSE 优选是「主动找更好的点」，
     * 接箍避让是「被约束推着走」，两者可能同时发生，也可能只有后者。
     */
    private boolean collarAdjusted;

    /** 夹住封隔器初始位置的上部接箍下深（m，比封隔器浅）；无数据或缺失时为 null */
    private Double collarTopOfPacker;

    /** 夹住封隔器初始位置的下部接箍下深（m，比封隔器深）；无数据或缺失时为 null */
    private Double collarBottomOfPacker;

    /**
     * 下发给「分段射孔方案」表「套管接箍位置」列的值（m）。
     *
     * <p>口径：取夹住**封隔器位置**的那对接箍中、离封隔器较近的一个，
     * 两者等距时取上部接箍。封隔器没被夹住（只有单侧接箍）时取存在的那一个；
     * 完全没有接箍数据时为 null，前端显示「/」。
     *
     * <p>为什么不取「离簇顶最近的接箍」：表里这一列紧挨着「封隔器位置」，
     * 工程上要表达的是「封隔器卡在哪两根套管之间」，取簇顶附近的接箍会出现
     * 「封隔器在 2800，接箍写 2782」这种自相矛盾的行。
     */
    private Double casingCollar;

    /** 调整原因描述；无调整时可为空字符串 */
    private String adjustReason;

    /**
     * 快速工厂方法：由原始地质设计压裂点参数生成初始未优化簇。
     *
     * @param stageNo    段号
     * @param clusterNo  簇号
     * @param originalMD 原始设计 MD(m)
     * @param thickness  厚度(m)
     * @return 初始 OptimizedCluster，optimizedMD = originalMD，bottom = originalMD + thickness
     */
    public static OptimizedCluster initial(int stageNo, int clusterNo, double originalMD, double thickness) {
        return initial(stageNo, clusterNo, originalMD, thickness, null);
    }

    /**
     * 工厂方法（带垂深）：由原始地质设计压裂点参数生成初始未优化簇。
     *
     * @param stageNo    段号
     * @param clusterNo  簇号
     * @param originalMD 原始设计 MD(m)
     * @param thickness  厚度(m)
     * @param tvd        垂深 TVD(m)，可为 null
     * @return 初始 OptimizedCluster
     */
    public static OptimizedCluster initial(int stageNo, int clusterNo, double originalMD,
                                           double thickness, Double tvd) {
        return OptimizedCluster.builder()
                .stageNo(stageNo)
                .clusterNo(clusterNo)
                .originalMD(originalMD)
                .optimizedMD(originalMD)
                .clusterBottomMD(originalMD + thickness)
                .thickness(thickness)
                .tvd(tvd)
                .mseAdjusted(false)
                .packerAdjusted(false)
                .adjustReason("")
                .build();
    }

    /**
     * 返回该簇的射孔深度区间字符串，形如 {@code 2071.0-2072.0m}（顶小底大）。
     *
     * @return 区间描述
     */
    public String depthRangeText() {
        return String.format("%.1f-%.1fm", optimizedMD, clusterBottomMD);
    }
}
