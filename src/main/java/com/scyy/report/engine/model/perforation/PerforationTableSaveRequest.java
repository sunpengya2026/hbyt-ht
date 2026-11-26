package com.scyy.report.engine.model.perforation;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 射孔方案表保存请求。
 *
 * <p>前端「保存」一次会把两张表一起提交：
 * <ul>
 *   <li>{@code segPlan}   —— 分段射孔方案计算表（按段，9 列）</li>
 *   <li>{@code crushIdx}  —— 煤岩破碎指数表（按簇，12 列）</li>
 * </ul>
 * 生成的上下文参数（射孔方式、阈值等）一并带上，便于后续复算。
 */
@Data
public class PerforationTableSaveRequest {

    /** 孔密默认值（孔/m），取自《压裂工程设计》模板「（3）计算煤岩破碎指数」表 */
    public static final double DEFAULT_HOLE_DENSITY = 16d;
    /** 射孔枪默认型号，取自模板 */
    public static final String DEFAULT_GUN_TYPE = "89枪";
    /** 射孔弹默认型号，取自模板 */
    public static final String DEFAULT_CHARGE_TYPE = "深穿透";

    /** 工作台井号 ID（COMM_WB_WELL.WB_WELL_ID） */
    private String wbWellId;

    /** 井号名称（冗余） */
    private String wellName;

    /** 射孔方式：全程固井 / 半程固井 / 滑套压裂 */
    private String perforationMethod;

    /** 避让距离参数(m) */
    private Double avoidDistance;

    /** MSE 阈值参数 */
    private Double mseThreshold;

    /** 最大移动距离参数(m) */
    private Double maxShift;

    /** 分段射孔方案计算表（按段） */
    private List<SegPlanRow> segPlan = new ArrayList<>();

    /** 煤岩破碎指数表（按簇） */
    private List<CrushIdxRow> crushIdx = new ArrayList<>();

    /**
     * 「（3）煤岩破碎指数图」上传的图片文档 ID。
     *
     * <p>业务口径（2026-11-14）：这张图改为<b>用户上传</b>。系统仍会自动绘制
     * 多道曲线图（代码保留），但只要用户上传了图片，页面就改为展示图片。
     *
     * <p>为什么存 docId 而不是 base64：图片几百 KB～几 MB，塞进 DATA_JSON
     * 会让表头行膨胀、每次回读都拖着大字段；走文档中心（工作台上传接口）
     * 只存引用，回读时前端按 {@code /v1/workbench/well/doc/{docId}/preview}
     * 取二进制，天然带预览/下载能力，也省掉一个文件服务。
     *
     * <p>该字段是<b>整次方案</b>的属性，两张表（SEG_PLAN / CRUSH_IDX）的头
     * 都会写同一份，任一表回读到都能拿到图。
     */
    private String crushChartDocId;

    /** 上传图片的原始文件名，仅用于页面提示「当前显示：xxx.png」 */
    private String crushChartFileName;

    /** 备注 */
    private String remark;

    /** 操作人 */
    private String userId;

    /**
     * 分段射孔方案计算 · 一行 = 一个压裂段。
     */
    @Data
    public static class SegPlanRow {
        /** 段号 */
        private Integer stageNo;
        /** 起始深度(m) */
        private Double startDepth;
        /** 结束深度(m) */
        private Double endDepth;
        /** 射孔长度(m) */
        private Double perforationLength;
        /** 簇数 */
        private Integer clusters;
        /** 簇间距(m) */
        private Double clusterSpacing;
        /** 段间距(m) */
        private Double stageSpacing;
        /** 是否因 MSE 调整过 */
        private Boolean mseAdjusted;
        /** 是否因避让接箍调整过 */
        private Boolean packerAdjusted;
        /**
         * 套管接箍位置(m)。
         *
         * <p>对齐《压裂工程设计》「（2）分段射孔方案」表：该列取段内最近接箍的
         * 深度值，无接箍可用时前端显示「/」。段级字段（一簇一行回填到每个簇）。
         */
        private Double casingCollar;
        /**
         * 封隔器位置(m) —— 段级。
         *
         * <p>历史上只有簇级（{@link CrushIdxRow#getPackerPosition()}）存这个值，
         * SEG_PLAN 行落库时写死 null。结果是：一旦簇明细缺失（例如只做了分段方案、
         * 没跑煤岩破碎指数），下游「泵注程序」就完全拿不到桥塞深度，
         * 顶替液退化成 2 m³，整张泵注表不可用。
         *
         * <p>现在改成段级也存一份：取该段首簇的封隔器位置，落库到
         * {@code COMM_WB_POR_ROW.PACKER_POS}（段级行），回读时还原到本字段。
         * 段级优先、簇级回落，与 PERF_TYPE / PERF_DIRECTION 的口径一致。
         *
         * <p>工程语义：封隔器位置就是下一段的桥塞位置（见 wellModules.js
         * 「桥塞位置 = 分段射孔方案中的封隔器位置」）。
         */
        private Double packerPosition;
        /**
         * 射孔方式，如「油管传输」「全程固井」。
         *
         * <p>前端表 1「射孔方式」列是可编辑的，用户改完保存即落库到
         * {@code COMM_WB_POR_ROW.PERF_TYPE}，回读时还原到本字段。
         * 缺了它这一列改了也存不进去、报告里也永远只能填默认值。
         */
        private String perforationType;
        /**
         * 射孔方向，如「水平」「45°」。
         *
         * <p>同 {@link #perforationType}：落库到 {@code COMM_WB_POR_ROW.PERF_DIRECTION}。
         */
        private String perforationDirection;
        /** 调整原因 */
        private String remark;
    }

    /**
     * 煤岩破碎指数 · 一行 = 一个射孔簇。
     */
    @Data
    public static class CrushIdxRow {
        /** 段号 */
        private Integer stageNo;
        /** 簇号 */
        private Integer clusterNo;
        /** 簇顶深(m) */
        private Double topMD;
        /** 簇底深(m) */
        private Double bottomMD;
        /**
         * 垂深 TVD(m)。
         *
         * <p>对齐《压裂工程设计》「（2）分段射孔方案」表新增的「垂深」列。
         * 地质设计压裂点参数表里每个压裂点（簇）都带 TVD，自动生成时按簇带过来；
         * 页面可编辑，落库到 {@code COMM_WB_POR_ROW.TVD}，回读时还原到本字段。
         * 簇级属性（一个簇一个垂深），表 1 渲染时按簇取值。
         */
        private Double tvd;
        /** 厚度(m) */
        private Double thickness;
        /**
         * 簇（段）间距(m) —— <b>簇级</b>。
         *
         * <p>口径（2026-11-15 第三次修订，业务原话）：
         * <i>「第一段第1簇 填写 / ，后面的等于上一簇的顶深 − 本簇的底深」</i>。
         * 逐簇逐行滚动，因此同段各簇的值<b>不相同</b>（段 2 可能是 114 / 25）。
         *
         * <p>为什么要单独一个字段：段级的 {@link SegPlanRow#getClusterSpacing()}
         * 一段只有一个值，表达不了逐行差异。落库到
         * {@code COMM_WB_POR_ROW.CLUSTER_SPACING_M}（2026-11-15 新增列），
         * 回读时还原到本字段，保证「生成 → 保存 → 重进页面」后逐簇值不丢。
         *
         * <p>全表第 1 簇（第一段第 1 簇）为 {@code null}，前端/导出渲染成「/」。
         */
        private Double clusterSpacing;
        /** MSE 值(MPa·m^(1/2)) */
        private Double mseValue;
        /** 煤岩破碎指数（口径：等于 MSE 值） */
        private Double crushIndex;
        /** 封隔器位置(m) */
        private Double packerPosition;
        /** 射孔方式 */
        private String perforationType;
        /** 射孔方向 */
        private String perforationDirection;
        /** 全烃值(%) */
        private Double totalHydrocarbon;
        /** 伽马(API) */
        private Double gammaValue;
        /**
         * 孔密（孔/m）。
         *
         * <p>对齐《压裂工程设计》「（3）计算煤岩破碎指数」表，模板取值 16 孔/m。
         * 未指定时按 {@link #DEFAULT_HOLE_DENSITY} 兜底。
         */
        private Double holeDensity;
        /** 射孔枪型号，如「89枪」 */
        private String gunType;
        /** 射孔弹型号，如「深穿透」 */
        private String chargeType;
        /**
         * 套管接箍位置(m) —— 簇级。
         *
         * <p>为什么簇级也要存：表 1 的「套管接箍位置」列取的是该簇避让后落点的
         * 邻近接箍（簇顶上方最近的那一个），一个段内各簇的接箍位置并不相同。
         * 之前只落到段级行（SEG_PLAN）上、簇级行（CRUSH_IDX）写死 null，
         * 导致回读时表 1 只能靠段级值均摊，换个排序或增删簇就错位。
         *
         * <p>落库到 {@code COMM_WB_POR_ROW.CASING_COLLAR}，回读时还原到本字段。
         */
        private Double casingCollar;
        /**
         * 夹持封隔器初始位置的上接箍（深度较小的一侧）。
         *
         * <p>规则第 4 步：取能「夹住」封隔器初始位置的上下两个接箍点。上接箍
         * 指深度数值较小（更靠井口）的那一个。缺失侧留空。
         */
        private Double collarTopOfPacker;
        /** 夹持封隔器初始位置的下接箍（深度数值较大的一侧），缺失侧留空 */
        private Double collarBottomOfPacker;
        /** 备注 */
        private String remark;
    }
}
