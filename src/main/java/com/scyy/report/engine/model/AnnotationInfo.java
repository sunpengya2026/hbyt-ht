package com.scyy.report.engine.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 批注信息实体
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AnnotationInfo {
    /**
     * 作者
     */
    private String author;

    /**
     * 批注内容
     */
    private String content;

    /**
     * 数据获取方式: manual/api/formula/history/pending
     */
    private String dataSource;

    /**
     * 说明/备注
     */
    private String description;

    /**
     * 创建时间
     */
    private Long createTime;

    /**
     * 批注 id（对应 word/comments.xml 里的 w:id）。
     *
     * <p>「首页图标（图标1）」这类批注只有靠 id / 锚定段落才能确认它标的是封面图片，
     * 光看文字（「原图提取并置于本页左上角」）容易和正文图注混淆。
     */
    private Integer commentId;

    /**
     * 批注锚定段落序号（正文里 commentRangeStart / commentReference 所在段落，0 起）。
     *
     * <p>null 表示无法定位（point comment 或解析失败）。
     */
    private Integer paragraphIndex;

    /**
     * 锚定段落的原文（截断 60 字），便于人工核对批注到底标在哪。
     */
    private String anchor;

    /**
     * 该批注所属的**一级章节标题**（如「三、压裂工程设计方案」），读批注时一并算出。
     *
     * <p>为什么需要这个字段：批注实际是锚在**正文段落**上的（「首段射孔管柱1：……」、
     * 「4、射孔:用油管将射孔枪送到射孔位置…」），而不是锚在章节标题上。旧逻辑
     * {@code pickAnnotationsFor} 只认 {@code anchor.equals(章节标题)}，永远匹配不上，
     * 于是每条批注都被判成「通用批注」塞进每一章的提示词 —— 章节内容互相串味。
     *
     * <p>这个字段在读取阶段就算好，比事后拿 anchor 文本去反推章节可靠得多
     * （anchor 是正文片段，反推要靠相似度，容易误判）。
     */
    private String sectionTitle;

    /**
     * 批注锚点所在的**容器类型**，读批注时按文档流遍历算出。
     *
     * <p>取值（常量见 {@code AnchorTypes}）：
     * <ul>
     *   <li>{@code paragraph} —— 锚在正文普通段落上（绝大多数批注）；</li>
     *   <li>{@code table} —— 锚在表格**单元格**里（{@code <w:tbl>} 内的 {@code <w:p>}）；</li>
     *   <li>{@code image} —— 锚在该段落里唯一的实质内容是一张图（{@code <w:drawing>}）；</li>
     *   <li>{@code caption} —— 锚在图/表的题注行（「图3-1 xxx」「表2 xxx」）；</li>
     *   <li>{@code heading} —— 锚在标题段落本身。</li>
     * </ul>
     *
     * <p><b>为什么必须记这个字段</b>：模板批注本质是「这块位置该放什么」的说明书，
     * 而「放什么」不只是内容，还包括<b>形态</b>。实测一份全程固井模板里有批注直接标在
     * 「分段射孔方案」表的单元格上，要求按表给数 —— 但下游生成侧只按段落写，结果
     * 表格位置上出现了一段散文，用户拿到 Word 还得手工改回表格。
     * 有了这个字段，生成侧才能把「锚在表格上 → 必须输出 Markdown 表格」这条约束
     * 写进提示词，并在模板里以真正的 {@code <w:tbl>} 落地。
     */
    private String anchorType;

    /**
     * 锚点容器的一句话上下文，供人工核对 / 落进提示词帮助模型理解。
     *
     * <p>表格取「表头首行」（如「段号 | 井段(m) | 簇数 | 排量(m³/min)」），
     * 图片取图注文本，段落取原文截断。null 表示没算出来。
     */
    private String anchorContext;

    /**
     * 锚在表格里时，该表的**列数**（= 表头单元格数）；其它类型为 null。
     *
     * <p>用途：生成侧据此判断「模型给的表格列数是否对得上」，并在缺列时补空列，
     * 避免出现「模板 5 列 / 生成 3 列」导致 Word 表格塌陷成一列。
     */
    private Integer anchorTableCols;
}
