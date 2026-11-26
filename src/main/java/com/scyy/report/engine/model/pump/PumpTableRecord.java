package com.scyy.report.engine.model.pump;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 泵注程序结构化表的保存请求 / 读取载体（一个类两用）。
 *
 * <p>一次保存 = 某个井某一版的「全部段」。语义要点：
 * <ul>
 *   <li>一段 = 一张泵注表，段号即表号（第 N 段 ↔ 报告里的「N、第 N 段泵注程序」）</li>
 *   <li>每段有自己的桥塞深度 {@link Stage#getPlugDepth()}，顶替液按自己的深度算
 *       —— 这就是文档里「按深度减少相应顶替量」的落地方式</li>
 *   <li>段可以「引用」另一段：{@link Stage#getRefStageNo()} 非空表示本段泵注程序
 *       与第 refStageNo 段相同，<b>明细行不落库</b>，只存引用关系与自己的桥塞深度</li>
 * </ul>
 *
 * <p>为什么引用段不存行：
 * 12 段井每段 20 行 ≈ 240 条明细，其中大量段是「同参数不同深度」。
 * 存行会导致「改一处要改 N 处」，且历史版本对比全是噪声。
 * 只存引用 + 桥塞深度，报告端按引用组展开/合并，既省存储又不失真。
 */
@Data
public class PumpTableRecord {

    /** 表主键 */
    private String tableId;
    /** 工作台井号 ID */
    private String wbWellId;
    /** 井号名称（冗余，列表展示用） */
    private String wellName;
    /** 版本号（同井每次保存 +1） */
    private Integer versionNo;
    /** 是否当前版本：'1' / '0' */
    private String isCurrent;
    /** 段数 */
    private Integer stageCount;
    /** 明细行数（不含被引用段，因为引用段本来就不存行） */
    private Integer rowCount;

    /* ---- 全局生成参数（各段默认同参数，段级可覆盖） ---- */
    /** 档位最高排量 m³/min */
    private Double maxRate;
    /** 目标最高砂比 % */
    private Double maxRatio;
    /** 前置液总液量 m³ */
    private Double padFluid;
    /** 携砂液总液量 m³ */
    private Double carryFluid;
    /** 支撑剂 */
    private String proppant;
    /** 数据来源：FORMULA（公式派生）/ UPLOAD（上传表还原） */
    private String sourceType;

    /**
     * 小压测试（压前测试）泵注程序档位：{@code 12方} / {@code 15方}，可空。
     *
     * <p>小压测试表<b>不是本表的明细</b> —— 它是一张 7 列的固定工艺表，
     * 用户只选档位，数据内置在 {@code fracturing-agent-spec.json → preTestProgram}，
     * 不落库（两档共 29 行，全油田通用，存进来只会变成 N 份副本）。
     *
     * <p>这里存的只是<b>这口井选了哪一档</b>：让档位跟着版本走，
     * 换电脑/换人打开同一口井能带回来，也能追溯「v3 用 12方、v5 改成 15方」。
     * 为空表示未指定，取数时回落到规格默认档。
     */
    private String pretestVariant;

    /** 备注 */
    private String remark;
    private String createUser;
    private String createDate;
    private String updateDate;

    /** 各段（按 stageNo 升序） */
    private List<Stage> stages = new ArrayList<>();

    /**
     * 一段 = 一张泵注表。
     */
    @Data
    public static class Stage {
        /** 段号，1 起 */
        private Integer stageNo;
        /**
         * 引用段号：非空表示「本段泵注程序同第 N 段」。
         *
         * <p>非空时 {@link #rows} 必须为空 —— 明细由第 N 段提供，
         * 后端保存时会强制清空，避免两份数据打架。
         */
        private Integer refStageNo;
        /**
         * 本段桥塞深度(m)。
         *
         * <p>即使本段引用别人，这个值也必须是自己的：
         * 顶替液 = 深度 × 12.15/1000 + 2，深度不同 → 顶替量必须不同，
         * 所以「引用」只复制前置液/携砂液部分，顶替液永远按本段深度重算。
         */
        private Double plugDepth;
        /** 段起始深度(m)，取自分段射孔方案，仅作展示/报告标注 */
        private Double startDepth;
        /** 段结束深度(m) */
        private Double endDepth;

        /** 明细行（引用段为空） */
        private List<Row> rows = new ArrayList<>();

        /** 段合计（前端算好带上来，后端也接受空值自行重算） */
        private Double totalFluid;
        private Double totalSand;
        private Double flush;
    }

    /**
     * 泵注表一行。
     *
     * <p>只存「原始输入列」与无法可靠重算的列：
     * 净液量 / 砂比 / 排量是三要素，其余（砂浓度、砂量、砂液量、阶段时间、
     * 累积砂量）都是它们的确定性函数，存了反而会和公式改版后产生矛盾。
     * 唯有余量：用户可能手工改过派生列，那种情况前端会把整行标成 OVERRIDDEN，
     * 这里仍按三要素存，派生列重算 —— 与页面「改一个格、其余立刻重算」的口径一致。
     */
    @Data
    public static class Row {
        /** 行号，1 起 */
        private Integer rowNo;
        /** 阶段名：泵送桥塞 / 送球液 / 前置液 / 携砂液 / 顶替液（组首行有值） */
        private String stageName;
        /** 所属阶段组：PLUG / BALL / PAD / CARRY / FLUSH，用于分组渲染 */
        private String stageGroup;
        /** 净液量 m³ */
        private Double fluid;
        /** 砂比 %（纯液行留空） */
        private Double ratio;
        /** 排量 m³/min */
        private Double rate;
        /**
         * 砂液量 m³ —— 原表值。
         * 可为空：为空时前端/报告按 fluid + sand*1.58/2.62 现算。
         * 现场 Excel 里这一列常是施工队填的实际值，与公式折算不一定相等，
         * 所以必须原样存取，不能只存三要素再拿公式反推。
         */
        private Double liquidVol;
        /** 阶段时间 min —— 原表值，规则同 liquidVol */
        private Double minutes;
        /** 备注（液体类型） */
        private String note;
        /** 支撑剂 */
        private String proppant;
    }
}
