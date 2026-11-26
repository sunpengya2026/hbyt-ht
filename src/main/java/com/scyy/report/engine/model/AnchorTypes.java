package com.scyy.report.engine.model;

/**
 * 批注锚点容器类型常量 + 小工具。
 *
 * <p>为什么要单独一个类而不是散落字符串字面量：这套取值要跨三处用 ——
 * ① Java 读批注时判定并写入 {@link AnnotationInfo#getAnchorType()}；
 * ② 提示词里翻译成「本章该输出表格还是段落」的约束句；
 * ③ Python 归一化技能里做同样判断（{@code annotation_skill.py} 的 {@code anchorKind}）。
 * 三处写死同一批字符串迟早会有人打错一个字母，然后表现为「明明判对了却没生效」。
 *
 * <p><b>口径与 Python 侧保持一致</b>：{@code paragraph / table / image / caption / heading}。
 */
public final class AnchorTypes {

    /** 锚在正文普通段落上 */
    public static final String PARAGRAPH = "paragraph";

    /** 锚在表格单元格里（{@code <w:tbl>} 内的 {@code <w:p>}） */
    public static final String TABLE = "table";

    /** 锚在含图片的段落上（段落里实质内容只有 {@code <w:drawing>}） */
    public static final String IMAGE = "image";

    /** 锚在图/表题注行（「图3-1 …」「表2 …」） */
    public static final String CAPTION = "caption";

    /** 锚在标题段落本身 */
    public static final String HEADING = "heading";

    private AnchorTypes() {
    }

    /**
     * 该容器类型是否要求生成侧**必须**产出结构化表格。
     *
     * <p>只认 {@link #TABLE}：题注行（{@link #CAPTION}）本身是段落，
     * 它要求的是「下面跟一张表/图」，由题注文本里的「表/图」字样另行决定，
     * 不能在这里一并算成表格。
     */
    public static boolean requiresTable(String anchorType) {
        return TABLE.equals(anchorType);
    }

    /** 中文说明，写进日志与提示词用。 */
    public static String label(String anchorType) {
        if (anchorType == null) return "未知";
        switch (anchorType) {
            case TABLE:
                return "表格单元格";
            case IMAGE:
                return "图片段落";
            case CAPTION:
                return "图表题注";
            case HEADING:
                return "标题段落";
            case PARAGRAPH:
            default:
                return "正文段落";
        }
    }
}
