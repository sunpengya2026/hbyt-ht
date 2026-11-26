package com.scyy.report.engine.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.scyy.report.engine.service.agent.TableLocateJudge;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 智能体字段抽取引擎。
 *
 * <p>输入：{@link SourceDocumentOutlineService.Outline}（地质设计骨架）+ 井名。
 * 输出：{@code fieldKey → 值} 的映射，值类型随字段类型而定
 * （文本 / 数值 / 表格 {@link ExtractResult.TableValue} / 图片 {@link ExtractResult.ImageValue}）。
 *
 * <p>所有定位规则来自内置规格 {@code agent/fracturing-agent-spec.json} 的
 * {@code fields[].locate}，本类只负责「怎么在一份文档里找到它」，不判断业务语义。
 *
 * <p><b>归一化</b>：井号比对统一去掉空白、全角转半角、大小写不敏感 —— 地质设计里
 * 「井 名」「ＨＷ-１０１」这类写法很常见，直接 equals 会漏。
 */
@Slf4j
@Service
public class AgentFieldExtractor {

    @Autowired
    private FracturingAgentService agent;

    /**
     * 射孔方案结构化表（COMM_WB_POR_TABLE / COMM_WB_POR_ROW）读取服务。
     *
     * <p>用 {@code @Autowired(required = false)} 注入：本抽取器在多个入口被复用
     * （预览 / 导出 / 单测），万一某个上下文里没装配该服务，也只是退化成
     * 「从地质设计直接抽表」，不能因为一个可选依赖把整个生成链路拖垮。
     */
    @Autowired(required = false)
    private com.scyy.report.engine.service.perforation.PerforationTableService perforationTableService;

    /**
     * 表格定位判断层（大模型只输出坐标，不输出内容）。
     *
     * <p>同样 {@code required = false}：判断层是「增强」而非「依赖」。
     * 它不在时，{@link #pickTable} 退回纯字符串匹配，行为与改造前完全一致。
     */
    @Autowired(required = false)
    private TableLocateJudge tableLocateJudge;

    /**
     * 射孔方式制式库（{@code agent/perforation-agent-spec.json → templates}）。
     *
     * <p>只用于取「射孔方式 → 射孔类型 / 射孔方向」这张映射表：
     * 全程固井 → 全程固井射孔 / 180°定向（套管底部）；滑套压裂 → 无射孔（滑套打开）……
     * 三种文档类型的正文差异就落在这两列上。
     */
    @Autowired(required = false)
    private PerforationAgentSpec perforationAgentSpec;

    /**
     * 工作台文档服务，只用于读取「射孔方案页上传的煤岩破碎指数图」。
     *
     * <p>{@code CRUSH_CHART_DOC_ID} 存的是 {@code COMM_WB_WELL_DOC.DOC_ID}，
     * 所以必须走这里（而不是附件服务）。同样 {@code required = false}：
     * 没装配时只是这张图取不到，其余字段照常抽取。
     */
    @Autowired(required = false)
    private WellDocumentService wellDocumentService;

    /* ============================================================
     *  结果模型
     * ============================================================ */

    /** 单个字段的抽取结果 */
    public static class ExtractResult {
        public String key;
        public String label;
        public String type;         // text / number / table / image
        public Object value;        // String / Double / TableValue / ImageValue
        public boolean found;
        public String rule = "";    // 命中的规则说明（用于前端「数据来源」展示）
        public String locateDesc = ""; // 命中的位置描述
        public String confidence = "high"; // high / medium / low

        public String display() {
            if (!found || value == null) return "";
            if (value instanceof TableValue) return ((TableValue) value).toHtml();
            if (value instanceof ImageValue) return "[图片]";
            return String.valueOf(value);
        }
    }

    /**
     * 表格分段。
     *
     * <p>用途：一份文档里同名字段可能对应<b>多张列结构不同</b>的表（典型是泵注程序：
     * 模板空壳 7 列 + 各段实测 12 列）。硬拉成一套表头会让短表的列整体右移，
     * 所以改成「每张源表一个 Section，各带自己的表头」。
     *
     * <p>{@link #rowFrom}/{@link #rowTo} 指向 {@code TableValue.rows} 的下标区间
     * （左闭右开），渲染侧据此切分。
     */
    public static class TableSection {
        public String title = "";
        public List<String> headers = new ArrayList<>();
        public int rowFrom = 0;
        public int rowTo = 0;

        public List<List<String>> slice(List<List<String>> all) {
            int from = Math.max(0, Math.min(rowFrom, all.size()));
            int to = Math.max(from, Math.min(rowTo, all.size()));
            return all.subList(from, to);
        }
    }

    /** 表格值 */
    public static class TableValue {
        public List<String> headers = new ArrayList<>();
        public List<List<String>> rows = new ArrayList<>();
        public String title = "";

        /**
         * 「按井号筛选失败」的说明。非空表示<b>源表确实是按井分行的表，但里面没有目标井</b>。
         *
         * <p>为什么要单独标记而不是直接留空表：留空表会让渲染层以为「表格抽到了、只是没数据」，
         * 而实际情况是「源文档里根本没有这口井」。两者对用户的含义完全不同 ——
         * 前者要重跑抽取，后者要去核实源文档。详见 {@code AgentFieldExtractor#filterTable} 的说明。
         *
         * <p>为 null / 空表示正常（要么筛成功了，要么本来就是单井表无需筛）。
         */
        public String wellMissReason;

        /**
         * 副表头（第二行表头），例如单位行：「(m3) / (kg/m3) / (%) / …」。
         *
         * <p>{@code 《压裂工程设计》}模板里的分段射孔方案表、泵注程序表都是<b>两行表头</b>：
         * <pre>
         *   分段 | 分簇 | 射孔井段（m） | 厚度（m） | …
         *        |      | 顶深 | 底深   |          | …
         *   序号 | 阶段 | 净液量 | 砂浓度 | 砂比 | …
         *        |      | (m3)  | (kg/m3)| (%)  | …
         * </pre>
         * 为空表示单行表头（绝大多数表都是）。
         *
         * <p>⚠️ 渲染时<b>不用 rowspan</b>：「射孔井段（m）」横跨两列要 colspan，
         * 而「分段」纵跨两行要 rowspan。{@code WordExportService} 的表格渲染
         * 已经支持 {@code colspan}（走 {@code w:gridSpan}），但<b>不支持 rowspan</b>
         * （没有 vMerge 处理）。所以这里把第一行同一文字重复的相邻列合成一个
         * {@code colspan} 格，其余列第一行留空 —— 视觉上与 rowspan 等价，
         * 又能被导出侧正确还原成 Word 表格。
         */
        public List<String> subHeaders = new ArrayList<>();

        /** 是否带副表头（两行表头） */
        public boolean hasSubHeaders() {
            return subHeaders != null && !subHeaders.isEmpty() && headers != null && !headers.isEmpty();
        }

        /**
         * 分段信息。为空表示「整张表就一套表头」，走 {@link #toHtml()} 的老逻辑；
         * 非空表示「多张异构表拼在一次抽取里」，必须按 Section 逐段出表。
         */
        public List<TableSection> sections = new ArrayList<>();

        /** 是否含多段异构表 */
        public boolean hasSections() {
            return sections != null && sections.size() > 1;
        }

        /**
         * 按分段渲染：每段前面放表题（有的话）+ 自己的表头。
         * 未分段时退回单表渲染。
         */
        public String toHtmlSections() {
            if (!hasSections()) return toHtml();
            StringBuilder sb = new StringBuilder();
            for (TableSection sec : sections) {
                if (sec.title != null && !sec.title.isEmpty()) {
                    sb.append("<p><b>").append(esc(sec.title)).append("</b></p>");
                }
                sb.append("<table>");
                sb.append(theadHtml(sec.headers, null));
                sb.append("<tbody>");
                for (List<String> r : sec.slice(rows)) {
                    sb.append("<tr>");
                    for (String c : r) sb.append("<td>").append(esc(c)).append("</td>");
                    sb.append("</tr>");
                }
                sb.append("</tbody></table>");
            }
            return sb.toString();
        }

        public String toHtml() {
            StringBuilder sb = new StringBuilder("<table>");
            sb.append(theadHtml(headers, subHeaders));
            sb.append("<tbody>");
            for (List<String> r : rows) {
                sb.append("<tr>");
                for (String c : r) sb.append("<td>").append(esc(c)).append("</td>");
                sb.append("</tr>");
            }
            return sb.append("</tbody></table>").toString();
        }

        /**
         * 生成 {@code <thead>}，支持一或两行表头。
         *
         * <p>两行时的列对齐规则（与模板的两行表头逐格对应）：
         * <ol>
         *   <li>第一行：把<b>相邻且文字相同</b>的列合并成一个 {@code colspan} 格；
         *       文字不同的列照原样出，只有一列时就是普通格。</li>
         *   <li>第二行：按 {@code subHeaders} 逐列对应出格。被第一行 colspan 覆盖的位置
         *       各出一个格（「顶深」「底深」），<b>格数必须等于第一行各格 span 之和</b>，
         *       少一格整表就会整体错位。</li>
         * </ol>
         * 例：{@code headers=[分段,分簇,射孔井段（m）,射孔井段（m）,厚度（m）]} 配
         * {@code subHeaders=[, ,顶深,底深, ]} 得到
         * <pre>
         *   &lt;tr&gt;&lt;th&gt;分段&lt;/th&gt;&lt;th&gt;分簇&lt;/th&gt;&lt;th colspan=2&gt;射孔井段（m）&lt;/th&gt;&lt;th&gt;厚度（m）&lt;/th&gt;&lt;/tr&gt;
         *   &lt;tr&gt;&lt;th&gt;&lt;/th&gt;&lt;th&gt;&lt;/th&gt;&lt;th&gt;顶深&lt;/th&gt;&lt;th&gt;底深&lt;/th&gt;&lt;th&gt;&lt;/th&gt;&lt;/tr&gt;
         * </pre>
         * 「分段 / 分簇 / 厚度」在第一行横跨两行（视觉上等同 rowspan），
         * 但用的是「第一行出字、第二行空格」而不是 rowspan —— 见 {@link #subHeaders} 的说明。
         *
         * @param headers    第一行表头
         * @param subHeaders 第二行表头；为空则只出一行
         */
        public static String theadHtml(List<String> headers, List<String> subHeaders) {
            if (headers == null || headers.isEmpty()) return "<thead></thead>";
            int n = headers.size();
            boolean two = subHeaders != null && !subHeaders.isEmpty();
            StringBuilder sb = new StringBuilder("<thead>");

            // ── 第一行 ──
            sb.append("<tr>");
            int i = 0;
            while (i < n) {
                String h = headers.get(i) == null ? "" : headers.get(i);
                int j = i + 1;
                // 相邻同文才合并：空文字一律不合并（否则整行空表头会塌成一格）
                if (!h.isEmpty()) {
                    while (j < n && h.equals(headers.get(j) == null ? "" : headers.get(j))) j++;
                }
                int span = j - i;
                sb.append(span > 1
                        ? "<th colspan=\"" + span + "\">" + esc(h) + "</th>"
                        : "<th>" + esc(h) + "</th>");
                i = j;
            }
            sb.append("</tr>");

            // ── 第二行 ──
            if (two) {
                sb.append("<tr>");
                i = 0;
                while (i < n) {
                    String h = headers.get(i) == null ? "" : headers.get(i);
                    int j = i + 1;
                    if (!h.isEmpty()) {
                        while (j < n && h.equals(headers.get(j) == null ? "" : headers.get(j))) j++;
                    }
                    int span = j - i;
                    if (span > 1) {
                        /*
                         * 第一行吃了 colspan 的位置也要出格。
                         *
                         * ⚠️ 这两行表头是并列的两行，第二行的格数必须 = 第一行各格 span 之和
                         *    （不含 colspan 时就是列数）。第一行「射孔井段（m）」占 2 格，
                         *    第二行若在这里只出一个「顶深」，整表就少 1 格 → 导出成 Word 时
                         *    最后一列被挤掉一格、后面所有列错位。所以 span 处必须补齐 span 个格：
                         *    「顶深」「底深」各一个；只给了一个值（或没给）的，其余补空。
                         */
                        for (int k = 0; k < span; k++) {
                            String s = (i + k) < subHeaders.size() && subHeaders.get(i + k) != null
                                    ? subHeaders.get(i + k) : "";
                            sb.append("<th>").append(esc(s)).append("</th>");
                        }
                    } else {
                        String s = i < subHeaders.size() && subHeaders.get(i) != null
                                ? subHeaders.get(i) : "";
                        sb.append("<th>").append(esc(s)).append("</th>");
                    }
                    i = j;
                }
                sb.append("</tr>");
            }
            return sb.append("</thead>").toString();
        }

        /** 把 {@code headers}/{@code subHeaders} 压平成「按显示行原样」的文字，便于自检 */
        public String headerText() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.join("|", headers));
            if (hasSubHeaders()) sb.append(" / ").append(String.join("|", subHeaders));
            return sb.toString();
        }

        public String toText() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.join("\t", headers)).append('\n');
            for (List<String> r : rows) {
                sb.append(String.join("\t", r)).append('\n');
            }
            return sb.toString();
        }

        public boolean isEmpty() {
            return rows.isEmpty();
        }

        private static String esc(String s) {
            if (s == null) return "";
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }
    }

    /** 图片值 */
    public static class ImageValue {
        public byte[] bytes;
        public String contentType = "";
        public String caption = "";
        public double widthCm;
        public double heightCm;
    }

    /** 一次完整抽取的结果集 */
    public static class ExtractBundle {
        public String wellName;
        public Map<String, ExtractResult> fields = new LinkedHashMap<>();
        public List<String> warnings = new ArrayList<>();
        public int sourceBlocks;
        public int sourceTables;
        public int sourceImages;
        /**
         * 本次生成选定的射孔方式（= 文档类型）：全程固井 / 半程固井 / 滑套压裂。
         *
         * <p>为什么放在 bundle 上而不是只走 ctx：分段射孔表的「射孔方式 / 射孔方向」
         * 两列是在<b>抽取阶段</b>就拼进 {@link TableValue} 的（见
         * {@link #segPlanToTableValue}），那个时机早于章节渲染，ctx 还没建好。
         * 放在这里，抽取阶段就能拿到。
         */
        public String perforationMethod = "";
        /**
         * 工作台井号 ID，供「用户上传类附图」（附图5/6）按 {@code COMM_WB_ATTACHMENT} 取图。
         *
         * <p>为什么放在 bundle 而不是只走 ctx：附图 5/6 是 {@code USER_UPLOAD} 类型，
         * 它的图不在源文档里，必须按井号去附件表查。渲染章节时拿到的 ctx 是
         * 「占位符 → 文本」的 Map，塞井号进去会污染封面占位符解析；
         * 而抽取阶段本来就已经有 wbWellId（射孔表联动在用），顺手带下去最省事。
         */
        public String wbWellId = "";
        /** 射孔方式制式：射孔类型，如「全程固井射孔」 */
        public String perforationType = "";
        /** 射孔方式制式：射孔方向，如「180°定向（套管底部）」 */
        public String perforationDirection = "";
        /**
         * 本次射孔方式是否由<b>调用方显式指定</b>（而非从射孔表存值推断）。
         *
         * <p>决定制式与「表里已有值」的优先级，是这一列能不能跟着用户选择变的关键：
         * <ul>
         *   <li><b>true（用户在智能体页选了文档类型）</b>：制式<b>覆盖</b>表里的射孔方式列。
         *       因为射孔方案页生成表格时，会按当时的射孔方式把制式写进每一行并落库；
         *       用户在智能体页改选「滑套压裂」后，若仍让库里的「全程固井」优先，
         *       出来的表就跟用户选的不一致 —— 这正是「选了类型却没生效」的根因。</li>
         *   <li><b>false（没传，走库值/默认）</b>：制式<b>只兜底</b>。
         *       此时库里的值可能是现场人工改过的，比模板制式更权威，不能覆盖。</li>
         * </ul>
         */
        public boolean perforationExplicit = false;

        public ExtractResult get(String key) {
            return fields.get(key);
        }

        public String text(String key) {
            ExtractResult r = fields.get(key);
            if (r == null || !r.found || r.value == null) return "";
            if (r.value instanceof TableValue) return ((TableValue) r.value).toText();
            if (r.value instanceof ImageValue) return "";
            return String.valueOf(r.value);
        }

        public TableValue table(String key) {
            ExtractResult r = fields.get(key);
            if (r == null || !r.found) return null;
            return r.value instanceof TableValue ? (TableValue) r.value : null;
        }

        public ImageValue image(String key) {
            ExtractResult r = fields.get(key);
            if (r == null || !r.found) return null;
            return r.value instanceof ImageValue ? (ImageValue) r.value : null;
        }
    }

    /* ============================================================
     *  主流程
     * ============================================================ */

    /**
     * 按内置规格抽取全部字段（无工作台井号 → 不与射孔结构化表联动）。
     *
     * <p>保留这个重载是为了兼容预览/单测等「只需要从文档里抽」的场景。
     *
     * @param outline  源文档骨架
     * @param wellName 目标井名（用于按井筛选）
     * @param withImage 是否带出图片字节（导出时要，预览可关）
     */
    public ExtractBundle extract(SourceDocumentOutlineService.Outline outline,
                                 String wellName, boolean withImage) {
        return extract(outline, wellName, withImage, null);
    }

    /**
     * 按内置规格抽取全部字段，并优先采信已保存的射孔结构化表。
     *
     * @param outline   源文档骨架
     * @param wellName  目标井名（用于按井筛选）
     * @param withImage 是否带出图片字节（导出时要，预览可关）
     * @param wbWellId  工作台井号 ID。非空时，「分段射孔方案 / 煤岩破碎指数」两张表
     *                  先查 {@code COMM_WB_POR_*}（用户在射孔方案页调整并保存过的版本），
     *                  查到就直接用；查不到才回落到从地质设计里抽。
     *                  这样「页面上调完点保存 → 报告里就是调完的值」才成立。
     */
    public ExtractBundle extract(SourceDocumentOutlineService.Outline outline,
                                 String wellName, boolean withImage, String wbWellId) {
        return extract(outline, wellName, withImage, wbWellId, null);
    }

    /**
     * 按内置规格抽取全部字段，并带上<b>射孔方式</b>（= 文档类型）。
     *
     * <p>三种射孔方式（全程固井 / 半程固井 / 滑套压裂）共用同一套章节骨架，
     * 真正的差异落在「分段射孔方案表」的<b>射孔方式 / 射孔方向</b>两列上 ——
     * 这两列在抽取阶段就要定下来，所以射孔方式必须传进来，不能等到渲染章节。
     *
     * @param perforationMethod 射孔方式，可空（空则用存库值，再空则用制式库默认）
     */
    public ExtractBundle extract(SourceDocumentOutlineService.Outline outline,
                                 String wellName, boolean withImage, String wbWellId,
                                 String perforationMethod) {
        ExtractBundle bundle = new ExtractBundle();
        bundle.wellName = wellName;
        bundle.wbWellId = wbWellId == null ? "" : wbWellId.trim();
        bundle.sourceBlocks = outline.blocks.size();
        bundle.sourceTables = outline.tables().size();
        bundle.sourceImages = outline.images().size();

        // 先把该井已保存的射孔表读出来（只查一次，两个智能计算字段共用）
        SavedPerforationTables saved = loadSavedPerforationTables(wbWellId);

        // 射孔方式制式：显式传参 > 存库值 > 制式库默认
        applyPerforationRules(bundle, perforationMethod, saved);

        for (JsonNode f : agent.fields()) {
            String key = f.path("key").asText();
            String source = f.path("source").asText();
            ExtractResult r = new ExtractResult();
            r.key = key;
            r.label = f.path("label").asText(key);
            r.type = f.path("type").asText("text");
            // rule 可能是对象（智能计算字段的结构化规则），此时取其 description 作为可读说明，
            // 否则 asText() 返回空串，抽取报告里该字段的「抽取逻辑」会是空白。
            JsonNode ruleNode = f.path("rule");
            r.rule = ruleNode.isObject()
                    ? ruleNode.path("description").asText("")
                    : ruleNode.asText("");

            try {
                switch (source) {
                    case "INPUT":
                        fillInput(r, wellName);
                        break;
                    case "PROGRAM":
                        fillProgram(r, key);
                        break;
                    case "FORMULA":
                        // 依赖字段稍后统一算（wellSectionStart 依赖 End/Length）
                        break;
                    case "SOURCE_TABLE":
                        fillTable(r, f, outline, wellName);
                        break;
                    case "SOURCE_TABLE_CELL":
                        fillTableCell(r, f, outline, wellName);
                        break;
                    case "SOURCE_SECTION": {
                        /*
                         * scope=THIS_WELL → 只保留本井句子（井组合订本的章节需要）。
                         * 默认 GROUP（整段提取），因为「本区块渗透率」「邻井压裂及排采情况」
                         * 这类章节本来就要写邻井。
                         */
                        JsonNode ruleNode2 = f.path("rule");
                        String scope = ruleNode2.isObject() ? ruleNode2.path("scope").asText("") : "";
                        if ("THIS_WELL".equalsIgnoreCase(scope)) {
                            fillSectionThisWell(r, f, outline, withImage, wellName);
                        } else {
                            fillSection(r, f, outline, withImage);
                        }
                        break;
                    }
                    case "MD_RANGES":
                        // 从「压裂点参数表」按段汇总 MD 区间（射孔位置用）。
                        // 不能把整段「改造层段」正文塞进段落占位符：那段里带表5/表6，
                        // 内联进 <p> 之后表格位置错乱、段落被切断（实测）。
                        fillMdRanges(r, f, outline, wellName);
                        break;
                    case "SOURCE_DOC_IMAGE":
                        // saved 只为「源文档没有这一节」的兜底准备（破碎指数图）
                        fillImage(r, f, outline, wellName, withImage, saved);
                        break;
                    case "SOURCE_SMART_CALCULATE":
                        // 智能计算字段（分段射孔方案表 / 煤岩破碎指数表）。
                        //
                        // 取数优先级：
                        //   1. 用户在该井「射孔方案」页调整并保存过的结构化表（COMM_WB_POR_*）
                        //      —— 这是唯一能让「页面调完点保存 → 报告里就是调完的值」成立的路径；
                        //   2. 没有保存过，才回落到直接提取地质设计「压裂点参数表」。
                        //
                        // 注意：MSE 曲线优化簇顶深 + 封隔器避让套管接箍的完整计算由
                        // PerforationDesignAgent 承担，本抽取器不自算，只取它的产物。
                        fillSmartCalculate(r, f, key, outline, wellName, saved, bundle);
                        break;
                    case "SOURCE_PUMP_PROGRAM":
                        // 第六章「施工泵注程序」：按批注 25 的公式生成，不从文档抽表。
                        //
                        // 数据链：章程序表 = f(最高排量, 总液量, 段数, 桥塞深度)
                        //   最高排量 / 总液量 ← 压裂点参数表（与 fractureStageTable 同源）
                        //   段数 ← 压裂点表按「分段」列去重后的唯一值个数
                        //   桥塞深度 ← 首段射孔顶深（顶替液按到位深度折算套容）
                        //
                        // ⚠️ 早先这个字段**根本不存在**（spec 里只有顶层 pumpProgram 的列定义，
                        //    没有 field），所以第六章泵注程序整章为空（用户报「第六章泵注程序也没有提取」）。
                        fillPumpProgram(r, f, outline, wellName);
                        break;
                    default:
                        bundle.warnings.add("未知数据来源类型：" + source + "（字段 " + key + "）");
                }
            } catch (Exception e) {
                log.warn("字段抽取失败 key={}, msg={}", key, e.getMessage());
                r.found = false;
                bundle.warnings.add("字段「" + r.label + "」抽取失败：" + e.getMessage());
            }

            // ── 把「按井筛选无命中」的原因提升为整份报告的 warning ──
            //
            // 为什么在这里收集、而不在 fillTable 里直接 add：
            //   fillTable(ExtractResult, JsonNode, Outline, String) 的签名里没有 bundle /
            //   warnings，要传进来得改签名并穿透到所有 fill* 方法。而 fillTable 已经把原因
            //   写进 r.locateDesc（统一以「⚠」打头作为约定标记），这里只做一次轻量的提取。
            //
            // 与 r.found=false 的关系：found=false 只让该字段在报告里显示「未取到」，
            // 用户容易当成抽取失败去重跑；而 warnings 会进「抽取告警」区，措辞明确指出
            // 「源文档里没有这口井，请核实文档」，指引完全不同，两边都要有。
            if (r.locateDesc != null && r.locateDesc.startsWith("⚠")) {
                bundle.warnings.add(r.label + "：" + r.locateDesc.substring(1).trim());
            }

            bundle.fields.put(key, r);
        }

        resolveFormulas(bundle);
        return bundle;
    }

    /* ------------------------------------------------------------
     *  各类来源
     * ------------------------------------------------------------ */

    private void fillInput(ExtractResult r, String wellName) {
        r.value = wellName == null ? "" : wellName;
        r.found = wellName != null && !wellName.trim().isEmpty();
        r.locateDesc = "用户输入";
        r.confidence = r.found ? "high" : "low";
    }

    private void fillProgram(ExtractResult r, String key) {
        switch (key) {
            case "designYear":
                r.value = String.valueOf(java.time.Year.now().getValue());
                break;
            case "designDate":
                r.value = chineseDate(java.time.LocalDate.now());
                break;
            default:
                r.value = "";
        }
        r.found = r.value != null && !String.valueOf(r.value).isEmpty();
        r.locateDesc = "程序生成";
        r.confidence = "high";
    }

    /** 2026-10-18 → 二〇二六年十月十八日 */
    public static String chineseDate(java.time.LocalDate d) {
        String[] digits = {"〇", "一", "二", "三", "四", "五", "六", "七", "八", "九"};
        StringBuilder sb = new StringBuilder();
        int y = d.getYear();
        for (char c : String.valueOf(y).toCharArray()) {
            sb.append(digits[c - '0']);
        }
        sb.append("年");
        sb.append(numToCn(d.getMonthValue())).append("月");
        sb.append(numToCn(d.getDayOfMonth())).append("日");
        return sb.toString();
    }

    private static String numToCn(int n) {
        String[] digits = {"〇", "一", "二", "三", "四", "五", "六", "七", "八", "九"};
        if (n <= 10) return n == 10 ? "十" : digits[n];
        if (n < 20) return "十" + digits[n % 10];
        if (n % 10 == 0) return digits[n / 10] + "十";
        return digits[n / 10] + "十" + digits[n % 10];
    }

    /* ------------------------------------------------------------
     *  射孔结构化表（COMM_WB_POR_*）联动
     * ------------------------------------------------------------ */

    /**
     * 已保存的射孔两张表。
     *
     * <p>做成一个小容器而不是直接传 List，是因为两个字段（表 1 / 表 2）要共用同一份
     * 查询结果 —— 分成两次查会让「同一次报告生成里两张表来自不同版本」成为可能。
     */
    private static class SavedPerforationTables {
        List<com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.SegPlanRow> segPlan;
        List<com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.CrushIdxRow> crushIdx;
        /** 该井射孔方案页保存时记下的射孔方式（可能空） */
        String perforationMethod;

        /**
         * 该井「射孔方案」页上传的煤岩破碎指数图（COMM_WB_POR_TABLE.CRUSH_CHART_DOC_ID）。
         *
         * <p>为什么必须放在这里：这张图<b>不在任何源文档里</b>——
         * 地质设计根本不写「计算煤岩破碎指数」这一节，工程设计的图也不是本井的。
         * 用户在射孔方案页上传的图是唯一可靠来源，前端存的是
         * {@code COMM_WB_WELL_DOC.DOC_ID}（不是 FILE_ID），取字节要走
         * {@code WellDocumentService.download(docId)}。
         */
        String crushChartDocId;
        /** 上传图片的原始文件名（渲染图注时可回显） */
        String crushChartFileName;

        boolean hasSegPlan() {
            return segPlan != null && !segPlan.isEmpty();
        }

        boolean hasCrushIdx() {
            return crushIdx != null && !crushIdx.isEmpty();
        }

        boolean hasCrushChart() {
            return crushChartDocId != null && !crushChartDocId.trim().isEmpty();
        }
    }

    /**
     * 定下本次抽取使用的射孔方式，并把制式（射孔类型 / 射孔方向）写进 bundle。
     *
     * <p>优先级：<b>显式传参 &gt; 该井射孔表存的值 &gt; 制式库默认</b>。
     * 这跟生成链路里 {@code FracturingDesignAgent.resolvePerforationMethod} 是同一套口径，
     * 两处必须一致 —— 否则会出现「报告标题说全程固井、表里射孔方向却按滑套压裂出」。
     */
    private void applyPerforationRules(ExtractBundle bundle, String explicit,
                                       SavedPerforationTables saved) {
        String method = explicit == null ? "" : explicit.trim();
        if (method.isEmpty() && saved != null && saved.perforationMethod != null) {
            method = saved.perforationMethod.trim();
        }
        Map<String, Object> rules = perforationAgentSpec == null
                ? new LinkedHashMap<>() : perforationAgentSpec.templateRules(method);

        // 传进来的名字若在制式库里查不到（如「全井段固井」），templateRules 会返回空，
        // 此时再遍历一遍制式库做包含匹配
        if (rules.isEmpty() && perforationAgentSpec != null && !method.isEmpty()) {
            for (String name : perforationAgentSpec.templateNames()) {
                if (method.contains(name) || name.contains(method)) {
                    method = name;
                    rules = perforationAgentSpec.templateRules(name);
                    break;
                }
            }
        }
        if (method.isEmpty()) {
            // 仍然定不下来：用制式库第一个键（全程固井）作为文档类型
            List<String> names = perforationAgentSpec == null
                    ? new ArrayList<>() : perforationAgentSpec.templateNames();
            method = names.isEmpty() ? "" : names.get(0);
            if (!method.isEmpty()) rules = perforationAgentSpec.templateRules(method);
        }

        bundle.perforationMethod = method;
        Object t = rules.get("perforationType");
        Object d = rules.get("perforationDirection");
        bundle.perforationType = t == null ? "" : String.valueOf(t);
        bundle.perforationDirection = d == null ? "" : String.valueOf(d);
        // 显式传参 = 「用户明确选了这一份文档类型」。只有它才能推翻表里已有的射孔方式列，
        // 见 ExtractBundle.perforationExplicit 的说明。
        bundle.perforationExplicit = explicit != null && !explicit.trim().isEmpty();
        log.info("射孔方式定档：method={}, type={}, direction={}（来源={}）",
                method, bundle.perforationType, bundle.perforationDirection,
                bundle.perforationExplicit ? "调用方传参"
                        : (saved != null && saved.perforationMethod != null ? "射孔表存值" : "制式库默认"));
    }

    /**
     * 读该井当前版本的射孔结构化表。
     *
     * <p>任何异常都吞掉并返回空容器 —— 表还没建（DDL 未执行）、服务未装配、
     * 老数据缺列，都不应该让报告生成失败，退化成「从地质设计抽表」即可。
     */
    private SavedPerforationTables loadSavedPerforationTables(String wbWellId) {
        SavedPerforationTables out = new SavedPerforationTables();
        if (wbWellId == null || wbWellId.trim().isEmpty()) return out;
        if (perforationTableService == null) return out;

        try {
            List<com.scyy.report.engine.model.perforation.PerforationTableRecord> list =
                    perforationTableService.loadCurrent(wbWellId.trim());
            for (com.scyy.report.engine.model.perforation.PerforationTableRecord rec : list) {
                if (rec == null) continue;
                if (out.perforationMethod == null && rec.getPerforationMethod() != null
                        && !rec.getPerforationMethod().trim().isEmpty()) {
                    out.perforationMethod = rec.getPerforationMethod().trim();
                }
                if (com.scyy.report.engine.service.perforation.PerforationTableService.TYPE_SEG_PLAN
                        .equals(rec.getTableType())) {
                    out.segPlan = rec.getSegPlan();
                } else if (com.scyy.report.engine.service.perforation.PerforationTableService.TYPE_CRUSH_IDX
                        .equals(rec.getTableType())) {
                    out.crushIdx = rec.getCrushIdx();
                    // 破碎指数图挂在 CRUSH_IDX 这张表的表头上（同一次「保存修改」写入）
                    if (out.crushChartDocId == null && rec.getCrushChartDocId() != null
                            && !rec.getCrushChartDocId().trim().isEmpty()) {
                        out.crushChartDocId = rec.getCrushChartDocId().trim();
                        out.crushChartFileName = rec.getCrushChartFileName();
                    }
                }
            }
            if (out.hasSegPlan() || out.hasCrushIdx() || out.hasCrushChart()) {
                log.info("射孔结构化表命中：wbWellId={}, 表1 {} 簇, 表2 {} 簇, 破碎指数图={}",
                        wbWellId,
                        out.segPlan == null ? 0 : out.segPlan.size(),
                        out.crushIdx == null ? 0 : out.crushIdx.size(),
                        out.hasCrushChart() ? out.crushChartDocId : "未上传");
            }
        } catch (Exception e) {
            log.warn("读取射孔结构化表失败（回落地质设计抽取）wbWellId={}, msg={}", wbWellId, e.getMessage());
        }
        return out;
    }

    /**
     * SOURCE_SMART_CALCULATE 字段填充。
     *
     * <p>按字段 key 分派到「分段射孔方案表」或「煤岩破碎指数表」，
     * 分别从已保存结构化表的 SEG_PLAN / CRUSH_IDX 转成 {@link TableValue}。
     * 没有保存过则回落 {@link #fillTable}。
     */
    private void fillSmartCalculate(ExtractResult r, JsonNode f, String key,
                                    SourceDocumentOutlineService.Outline outline,
                                    String wellName, SavedPerforationTables saved,
                                    ExtractBundle bundle) {
        if ("fractureStageTable".equals(key) && saved.hasSegPlan()) {
            // 表 1 是「一簇一行」，但簇级明细（顶深/底深）只存在 CRUSH_IDX 明细里，
            // SEG_PLAN 只有段级聚合（簇数/簇间距/接箍）。两份合起来才凑得齐 11 列（含垂深）。
            //
            // overwrite 取 bundle.perforationExplicit：用户在智能体页明确选了文档类型时，
            // 这两列必须跟着选择走（库里很可能只是上次生成的残留）；
            // 没传参时才让库里的现场人工值优先。详见 segPlanToTableValue 的注释。
            r.value = segPlanToTableValue(saved.segPlan, saved.crushIdx,
                    bundle == null ? null : bundle.perforationType,
                    bundle == null ? null : bundle.perforationDirection,
                    bundle != null && bundle.perforationExplicit,
                    bundle == null ? null : bundle.perforationMethod);
            r.found = !((TableValue) r.value).isEmpty();
            r.locateDesc = "射孔方案页已保存的结构化表（COMM_WB_POR_ROW，类型 SEG_PLAN）"
                    + (bundle != null && !bundle.perforationMethod.isEmpty()
                        ? "；射孔方式=" + bundle.perforationMethod : "");
            r.confidence = "high";
            if (r.found) return;
        }

        if ("crushIndexTable".equals(key) && saved.hasCrushIdx()) {
            r.value = crushIdxToTableValue(saved.crushIdx);
            r.found = !((TableValue) r.value).isEmpty();
            r.locateDesc = "射孔方案页已保存的结构化表（COMM_WB_POR_ROW，类型 CRUSH_IDX）";
            r.confidence = "high";
            if (r.found) return;
        }

        // 没有保存版本（或该字段不在结构化表里）→ 回落地质设计抽取
        fillTable(r, f, outline, wellName);
        if (r.found) {
            r.locateDesc = (r.locateDesc == null ? "" : r.locateDesc)
                    + "（该井射孔方案页尚未保存结构化表，已回落源文档抽取）";
            r.confidence = "medium";
        }
    }

    /**
     * 表 1：分段射孔方案（11 列，与《压裂工程设计》模板一致）。
     *
     * <p>「一簇一行」的行集来自 CRUSH_IDX（每簇一行，带 topMD/bottomMD/簇号/垂深）；
     * 段级属性（簇间距 / 段间距 / 封隔器 / 接箍 / 方向 / 方式）来自 SEG_PLAN，
     * 按 stageNo 回填到该段的每一簇上 —— 与前端 PerforationAgentPage.vue 的
     * segPlanRows 计算口径完全一致，保证「页面看到的」和「报告里的」是同一张表。
     *
     * <p>段号用中文数字（第一段…），与模板表 1 的写法对齐。
     *
     * <p>⚠️ 列顺序必须与 {@code PerforationTableExportService.SEG_PLAN_HEADERS}、
     * 前端 {@code PerforationAgentPage.vue} 表 1 的 {@code colgroup} 三处保持一致
     * （报告 / 导出 / 页面是同一张表的三个出口，加列要一起加）。
     */
    private TableValue segPlanToTableValue(
            List<com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.SegPlanRow> segRows,
            List<com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.CrushIdxRow> clusterRows) {
        return segPlanToTableValue(segRows, clusterRows, null, null, false, null);
    }

    /**
     * 表 1：分段射孔方案，并<b>按射孔方式制式覆写</b>「射孔方向 / 射孔方式」两列。
     *
     * <p>为什么要覆写而不是只信库里的值：
     * 用户在生成页选了「滑套压裂」，但射孔方案表可能是按「全程固井」算完保存的，
     * 库里两列就是「全程固井 / 水平」。若不覆写，报告正文说「本文档按滑套压裂编制」、
     * 表里却印着全程固井 —— 前后矛盾。
     *
     * <p><b>但覆写只在 {@code overwrite=true} 时做</b>（= 调用方显式选了射孔方式）：
     * 射孔方案页生成表格时会把制式写进每一行落库，所以库里的射孔方式列
     * <b>不一定是现场人工改的</b>，很可能是上一次生成的残留。用户这次明确选了
     * 另一种类型，就该以本次选择为准。反之没传参（{@code overwrite=false}）时，
     * 库里的值仍可能是现场意见，此时制式只兜底、不覆盖。
     *
     * @param fixedType      射孔方式制式（如「滑套压裂」），空则不参与
     * @param fixedDirection 射孔方向制式（如「无射孔（滑套打开）」），空则不参与
     * @param overwrite      true = 制式优先（显式选型）；false = 库值优先、制式兜底
     * @param perforationMethod 本次文档类型（全程固井/半程固井/滑套压裂）；
     *        非空时「射孔方式」按<b>段号</b>逐行取（首段与其余段取值不同），
     *        见 {@link PerforationAgentSpec#perforationTypeOf}
     */
    private TableValue segPlanToTableValue(
            List<com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.SegPlanRow> segRows,
            List<com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.CrushIdxRow> clusterRows,
            String fixedType, String fixedDirection, boolean overwrite,
            String perforationMethod) {
        TableValue tv = new TableValue();
        tv.title = "（2）分段射孔方案";
        /*
         * 表头严格照《压裂工程设计》模板的**两行表头**，11 列物理格 / 10 列文字：
         *
         *   分段 | 分簇 | 射孔井段（m）      | 厚度（m） | 簇（段）间距（m） | 垂深（m） | 封隔器位置（m） | 套管接箍位置 | 射孔方向 | 射孔方式
         *        |      | 顶深   | 底深      |          |                 |          |                |              |          |
         *
         * 「射孔井段（m）」横跨顶深/底深两列 —— headers 里写两遍同名列，
         * theadHtml 会把相邻同文合并成 colspan=2；subHeaders 补上顶深/底深。
         */
        tv.headers.add("分段");
        tv.headers.add("分簇");
        tv.headers.add("射孔井段（m）");
        tv.headers.add("射孔井段（m）");
        tv.headers.add("厚度（m）");
        tv.headers.add("簇（段）间距（m）");
        tv.headers.add("垂深（m）");
        tv.headers.add("封隔器位置（m）");
        tv.headers.add("套管接箍位置");
        tv.headers.add("射孔方向");
        tv.headers.add("射孔方式");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("顶深");
        tv.subHeaders.add("底深");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("");

        /*
         * 段级属性索引。
         *
         * SEG_PLAN 落库时「一个簇一行」，同一段会有多行（簇 1、簇 2…），段级属性
         * （簇间距 / 段间距 / 接箍）在这些行上是重复冗余的。前端保存时会把段级值复制到
         * 该段的每一行，所以正常情况下取任意一行都一样。
         *
         * 这里固定取「第一次出现的那一行」（putIfAbsent 语义）而不是最后一行，理由：
         *  - 与前端 segPlanRows 的渲染顺序一致 —— 页面列段时按 ROW_NO 升序取首个簇行做段级值，
         *    报告跟着页面走，用户改完看到什么、报告里就是什么；
         *  - 一旦数据出现不一致（手工造数 / 历史脏数据只改了某一段的最后一簇），
         *    取首行至少是稳定可预期的，不会因簇数变化而飘。
         */
        Map<Integer, com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.SegPlanRow> byStage
                = new LinkedHashMap<>();
        if (segRows != null) {
            for (com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.SegPlanRow s : segRows) {
                if (s != null && s.getStageNo() != null && !byStage.containsKey(s.getStageNo())) {
                    byStage.put(s.getStageNo(), s);
                }
            }
        }

        if (clusterRows != null && !clusterRows.isEmpty()) {
            for (com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.CrushIdxRow c : clusterRows) {
                if (c == null) continue;
                com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.SegPlanRow s =
                        c.getStageNo() == null ? null : byStage.get(c.getStageNo());

                List<String> line = new ArrayList<>();
                line.add(stageText(c.getStageNo(), false));
                line.add(c.getClusterNo() == null ? "1" : String.valueOf(c.getClusterNo()));
                line.add(minOrDash(c.getTopMD(), c.getBottomMD()));
                line.add(maxOrDash(c.getTopMD(), c.getBottomMD()));
                line.add(fmtOrDash(c.getThickness()));
                line.add(s == null ? "-" : fmtOrDash(s.getClusterSpacing()));
                // 垂深：簇级属性（CrushIdxRow.tvd），与顶/底深同源于地质设计压裂点参数表
                line.add(fmtOrDash(c.getTvd()));
                /*
                 * 封隔器位置：SEG_PLAN 表里没有独立列，落库时是按簇存在
                 * COMM_WB_POR_ROW.PACKER_POS 上的（CrushIdxRow.packerPosition）。
                 * 所以这里只能取簇级值，取不到就是「-」，不硬凑段级默认值。
                 */
                line.add(fmtOrDash(c.getPackerPosition()));
                line.add(s == null ? "-" : fmtOrDash(s.getCasingCollar()));
                /*
                 * 射孔方向 / 射孔方式：两档优先级，取决于本次是否显式指定了射孔方式。
                 *
                 *   overwrite=true（用户在智能体页选了文档类型）：
                 *       制式 > 段级 > 簇级 —— 用户的选择必须生效。
                 *   overwrite=false（没传参，走库值/默认）：
                 *       段级 > 簇级 > 制式 —— 库里的现场人工值更权威。
                 *
                 * 两处都有段级/簇级是因为历史数据不对称：早期只把这两个值写在簇级，
                 * 后来表 1 这两列改成可编辑后才在段级也落一份。回落保证老版本保存的数据
                 * 也能正确出现在报告里，不会因为缺段级值就退成硬编码默认值。
                 */
                String dbDirection = firstNonBlank(s == null ? null : s.getPerforationDirection(),
                        c.getPerforationDirection());
                String dbType = firstNonBlank(s == null ? null : s.getPerforationType(),
                        c.getPerforationType());
                /*
                 * 射孔方式的制式值必须<b>按段号逐行取</b>（2026-11-16）。
                 *
                 * 业务口径：
                 *   全程固井：第 1 段「油管传输」，其余段「电缆输送」
                 *   滑套压裂：第 1 段「滑套开启后压裂」，其余段「电缆输送」
                 *   半程固井：全部段「电缆输送」
                 *
                 * 🔴 原先这里用 bundle.perforationType —— 那是 applyPerforationRules
                 *   从 templates.perforationType 取的单个值，整表所有行同值。
                 *   新口径按段号二元后，若还把单值铺满整表，报告正文会出现
                 *   「第 2 段也写油管传输」这种错误（页面/导出都是电缆输送）。
                 */
                String stageType = fixedType;
                if (perforationAgentSpec != null
                        && perforationMethod != null && !perforationMethod.isEmpty()) {
                    int stageNo = c.getStageNo() == null ? 1 : c.getStageNo();
                    String t = perforationAgentSpec.perforationTypeOf(perforationMethod, stageNo);
                    if (t != null && !t.trim().isEmpty()) stageType = t;
                }
                line.add(blankTo(overwrite
                        ? firstNonBlank(fixedDirection, dbDirection)
                        : firstNonBlank(dbDirection, fixedDirection), "水平"));
                line.add(blankTo(overwrite
                        ? firstNonBlank(stageType, dbType)
                        : firstNonBlank(dbType, stageType), "-"));
                tv.rows.add(line);
            }
            return tv;
        }

        // 没有簇级明细时退化为「一段一行」，保证表不空
        for (com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.SegPlanRow s : byStage.values()) {
            List<String> line = new ArrayList<>();
            line.add(stageText(s.getStageNo(), false));
            line.add(s.getClusters() == null ? "1" : String.valueOf(s.getClusters()));
            line.add(fmtOrDash(s.getStartDepth()));
            line.add(fmtOrDash(s.getEndDepth()));
            line.add(fmtOrDash(s.getPerforationLength()));
            line.add(fmtOrDash(s.getClusterSpacing()));
            // 段级兜底时没有簇垂深，留空（与导出侧口径一致，不臆造数值）
            line.add("-");
            line.add("-");
            line.add(fmtOrDash(s.getCasingCollar()));
            // 同簇级分支：显式指定射孔方式时制式优先，否则库值优先、制式兜底
            String stageType2 = fixedType;
            if (perforationAgentSpec != null
                    && perforationMethod != null && !perforationMethod.isEmpty()) {
                int stageNo = s.getStageNo() == null ? 1 : s.getStageNo();
                String t = perforationAgentSpec.perforationTypeOf(perforationMethod, stageNo);
                if (t != null && !t.trim().isEmpty()) stageType2 = t;
            }
            line.add(blankTo(overwrite
                    ? firstNonBlank(fixedDirection, s.getPerforationDirection())
                    : firstNonBlank(s.getPerforationDirection(), fixedDirection), "水平"));
            line.add(blankTo(overwrite
                    ? firstNonBlank(stageType2, s.getPerforationType())
                    : firstNonBlank(s.getPerforationType(), stageType2), "-"));
            tv.rows.add(line);
        }
        return tv;
    }

    /**
     * 表 2：计算煤岩破碎指数（8 列）。
     *
     * <p>段号用阿拉伯数字（第1段…）—— 模板里这两张表写法本身就不统一，照抄。
     */
    private TableValue crushIdxToTableValue(
            List<com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.CrushIdxRow> rows) {
        TableValue tv = new TableValue();
        tv.title = "（3）计算煤岩破碎指数";
        /*
         * 同样照模板两行表头（9 列物理格）：
         *   分段 | 分簇 | 射孔井段（m） | 厚度（m） | 煤岩破碎指数 | 孔密（孔/m） | 射孔枪 | 射孔弹
         *        |      | 顶深 | 底深   |              |              |        |
         */
        tv.headers.add("分段");
        tv.headers.add("分簇");
        tv.headers.add("射孔井段（m）");
        tv.headers.add("射孔井段（m）");
        tv.headers.add("厚度（m）");
        tv.headers.add("煤岩破碎指数");
        tv.headers.add("孔密（孔/m）");
        tv.headers.add("射孔枪");
        tv.headers.add("射孔弹");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("顶深");
        tv.subHeaders.add("底深");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("");
        tv.subHeaders.add("");

        for (com.scyy.report.engine.model.perforation.PerforationTableSaveRequest.CrushIdxRow c : rows) {
            if (c == null) continue;
            List<String> line = new ArrayList<>();
            line.add(stageText(c.getStageNo(), true));
            line.add(c.getClusterNo() == null ? "" : String.valueOf(c.getClusterNo()));
            line.add(minOrDash(c.getTopMD(), c.getBottomMD()));
            line.add(maxOrDash(c.getTopMD(), c.getBottomMD()));
            line.add(fmt2OrDash(c.getCrushIndex()));
            line.add(fmtOrDash(c.getHoleDensity()));
            line.add(blankTo(c.getGunType(), "89枪"));
            line.add(blankTo(c.getChargeType(), "深穿透"));
            tv.rows.add(line);
        }
        return tv;
    }

    /** 段号：中文（第一段）或阿拉伯（第1段），与模板两张表的写法分别一致 */
    private static String stageText(Integer no, boolean arabic) {
        if (no == null || no <= 0) return "-";
        return arabic ? "第" + no + "段" : "第" + numToCn(no) + "段";
    }

    private static String fmtOrDash(Double v) {
        return v == null ? "-" : fmt(v);
    }

    /** 破碎指数保留 2 位（结论量，模板里是 2 位小数） */
    private static String fmt2OrDash(Double v) {
        if (v == null) return "-";
        return String.valueOf(Math.round(v * 100) / 100.0);
    }

    /**
     * 「射孔井段顶深」= 两个深度里<b>较小</b>的那个。
     *
     * <p>⚠️ 不能直接把 {@code topMD} 当顶深输出。数据里 topMD 可能大于也可能小于
     * bottomMD（历史版本按「底 = 顶 − 厚度」写入，故实测安13-5-3平1 出现过
     * topMD=2783 / bottomMD=2782 这种底比顶浅的脏数据），这是采集口径混乱遗留。
     * 前端画图时也只当一对上下界用
     * （{@code PerforationAgentPage} 里明确注释「topMD 可能大于 bottomMD，
     * 统一转成 lo/hi」）。但《压裂工程设计》模板的列语义是固定的
     * 「顶深 < 底深」（模板原文：第一段 1 簇 = 2880 | 2881），
     * 因此这里一律用 min/max 兜底，无论写入侧方向是否正确都能印出正确井段。
     *
     * <p>只取到一个值时原样返回该值（不臆造另一侧）。
     */
    private static String minOrDash(Double a, Double b) {
        if (a == null && b == null) return "-";
        if (a == null) return fmt(b);
        if (b == null) return fmt(a);
        return fmt(Math.min(a, b));
    }

    /** 「射孔井段底深」= 两个深度里<b>较大</b>的那个。与 {@link #minOrDash} 配对使用。 */
    private static String maxOrDash(Double a, Double b) {
        if (a == null && b == null) return "-";
        if (a == null) return fmt(b);
        if (b == null) return fmt(a);
        return fmt(Math.max(a, b));
    }

    private static String blankTo(String s, String dft) {
        return (s == null || s.trim().isEmpty()) ? dft : s.trim();
    }

    /** 取第一个非空字符串（段级优先、簇级回落），都为空时返回 null */
    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.trim().isEmpty()) return a;
        if (b != null && !b.trim().isEmpty()) return b;
        return null;
    }

    /** SOURCE_TABLE：按表名提示定位表格，再按井号筛选行/列 */
    private void fillTable(ExtractResult r, JsonNode f,
                           SourceDocumentOutlineService.Outline outline, String wellName) {
        JsonNode loc = f.get("locate");
        List<String> hints = strList(loc, "tableHints");
        String layout = loc == null ? "AUTO" : loc.path("layout").asText("AUTO");
        String matchColumn = loc == null ? "" : loc.path("matchColumn").asText("");

        SourceDocumentOutlineService.Block picked = pickTable(outline, loc, wellName, f.path("key").asText(""));
        if (picked == null) {
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "未找到匹配表格（提示：" + String.join("/", hints) + "）";
            return;
        }
        TableValue tv = new TableValue();
        tv.title = picked.text;

        TableValue filtered = filterTable(picked, matchColumn, wellName, "ROW".equals(layout));

        if (filtered != null && filtered.wellMissReason != null) {
            // ── B 版策略：严格阻断 ──
            //
            // 源表**确实是按井分行的表**，但里面没有目标井。此时绝不能整表带出：
            // 实测过「安13-5井组」的地质设计里，表1/表2 写的是 安13-5-*，
            // 表3/表4 却是 安13-16-*（文档作者复制粘贴串井）。
            // 若整表带出，邻井的累产气 279 万方 / 累产水 5997 方 会被当成
            // 安13-5-3平1 的生产动态写进设计书 —— 拿错数据比留空危险得多。
            //
            // 所以这里：表体留空 + 把原因写进 locateDesc 和 warnings，
            // 让用户在抽取报告里一眼看到「不是没抽到，是源文档没有这口井」。
            tv = filtered;
            tv.title = picked.text;
            r.confidence = "low";
            r.locateDesc = "⚠ " + filtered.wellMissReason + "，本表留空（未用邻井数据顶替）";
            r.value = tv;
            r.found = false;
            return;
        }

        if (filtered == null) {
            // 找不到井号列 → 本来是单井表（如分段射孔表），整表带出（用 allRows 保证首行不丢）
            //
            // ⚠️ 但「没有井号列」不等于「就是本井的表」：地质设计「改造层段」下常并排放
            //    表4/表5/表6 三张结构完全相同的分段射孔表，分别对应井组里的平1/平2/平3。
            //    表题里写着别的井号、表体又没有井号列可筛 → 一旦选错，报告里会印上
            //    邻井的 25 行射孔段（MD/TVD/井斜角全错），而且表头一模一样看不出来。
            //    所以这里用表题做最后一道闸：表题里出现「不是本井」的井号就判为不可用。
            String caption = captionOf(outline, picked);
            if (captionNamesOtherWell(caption, wellName)) {
                r.value = null;
                r.found = false;
                r.confidence = "low";
                r.locateDesc = "⚠ 表题「" + shorten(caption, 40) + "」指向的不是本井"
                        + (wellName == null || wellName.trim().isEmpty() ? "" : "「" + wellName + "」")
                        + "，且该表无井号列可筛，已弃用（请确认源文档是否缺本井对应表格）";
                return;
            }
            List<List<String>> whole = (picked.allRows != null && !picked.allRows.isEmpty())
                    ? picked.allRows : picked.rows;
            tv.headers = new ArrayList<>(picked.headers);
            tv.rows = new ArrayList<>();
            // ⚠️ allRows 是「含表头行」的整表，而 headers 又是从表头行提取的。
            //    若原样放进 rows，导出时会渲染成「表头行出现两次」（实测分段射孔方案表
            //    「分段/序号/MD(m)…」连着两行），必须剥掉与 headers 相同的前置行。
            for (List<String> row : whole) {
                if (!tv.rows.isEmpty() || !sameAsHeaders(row, tv.headers)) {
                    tv.rows.add(new ArrayList<>(row));
                }
            }
            // 表题里已经带本井井号（如「表6 郑58-5B-3平2井压裂点参数表」）→ 整表就是本井数据，置信度不打折
            // 注意：picked.text 是**表头文字**，不是表题；表题在表格前面那段。
            boolean titledByWell = wellName != null && !wellName.trim().isEmpty()
                    && caption != null && norm(caption).contains(norm(wellName));
            r.confidence = titledByWell ? "high" : "low";
            r.locateDesc = titledByWell
                    ? "表格「" + shorten(caption, 40) + "」表题即本井，整表带出"
                    : "单井表（无井号列），整表带出（表头：" + picked.text + "）";
        } else {
            tv = filtered;
            tv.title = picked.text;
            r.confidence = "high";
            r.locateDesc = "表格「" + shorten(picked.text, 40) + "」按井号筛选";
        }
        r.value = tv;
        r.found = !tv.isEmpty();
    }

    /** SOURCE_TABLE_CELL：从表格中取指定行标签（或表头）对应的单元格值 */
    private void fillTableCell(ExtractResult r, JsonNode f,
                               SourceDocumentOutlineService.Outline outline, String wellName) {
        JsonNode loc = f.get("locate");
        List<String> hints = strList(loc, "tableHints");
        String valueLabel = loc == null ? "" : loc.path("valueLabel").asText("");
        String matchColumn = loc == null ? "" : loc.path("matchColumn").asText("");

        List<SourceDocumentOutlineService.Block> cands =
                tableCandidates(outline, loc, wellName, f.path("key").asText(""));
        if (cands.isEmpty()) {
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "未找到表格（提示：" + String.join("/", hints) + "）";
            return;
        }

        // 逐个候选表试取，取到第一个非空值就用它
        String raw = null;
        String layoutUsed = "";
        SourceDocumentOutlineService.Block picked = null;
        for (SourceDocumentOutlineService.Block cand : cands) {
            String[] got = readCellFromTable(cand, valueLabel, matchColumn, wellName);
            if (got != null && got[0] != null && !got[0].trim().isEmpty()) {
                raw = got[0];
                layoutUsed = got[1];
                picked = cand;
                break;
            }
            if (picked == null) picked = cand;
        }

        if (raw == null || raw.trim().isEmpty()) {
            /*
             * 走到这里说明「表找到了、但这张表里没有这个指标」。
             *
             * ⚠️ 这不是抽取 bug，而是 pickTable 的 hint 语义太宽导致的选错表，
             *    真实案例（安13-5井组地质设计）：
             *      spec 里 wellSectionEnd 的 tableHints = ["基础数据表", "表1"]，
             *      而文档里真正的基础数据表（TABLE#1，转置布局，行标签含「完钻井深」）
             *      前面只有小标题「基本数据」，压根没有「表1」两个字；
             *      反而是后面的邻井排采表标题写着「表1  安13-16井组排采情况」，
             *      于是 hint「表1」把邻井排采表抢走了 → 取「完钻井深」永远落空
             *      → wellSectionEnd/Length 双双 missing
             *      → wellSectionStart 的公式也算不出来 → 封面「水平井段」空着。
             *
             *    多候选重试（上面那个循环）已经能救回来；这里保留准确的失败原因，
             *    便于下次再出现时一眼看出是「选错表」还是「文档确实没有」。
             */
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "命中表格「" + shorten(picked == null ? "" : picked.text, 30)
                    + "」，但未定位到「" + valueLabel + "」"
                    + (cands.size() > 1 ? "（已试 " + cands.size() + " 张候选表）" : "");
            return;
        }
        Double num = parseNumber(raw);
        r.value = num != null ? num : raw.trim();
        r.found = true;
        r.confidence = num != null ? "high" : "medium";
        r.locateDesc = "表「" + shorten(picked.text, 30) + "」→「" + valueLabel + "」"
                + (layoutUsed.isEmpty() ? "" : "（" + layoutUsed + "）")
                + "，目标井「" + wellName + "」=" + raw.trim();
    }

    /**
     * 在一张表里取「valueLabel × 目标井」的单元格。
     *
     * @return {值, 布局说明}；取不到返回 null
     */
    private String[] readCellFromTable(SourceDocumentOutlineService.Block t,
                                       String valueLabel, String matchColumn, String wellName) {
        String raw = null;
        String layoutUsed = "";

        // 判定表格布局：转置（首列是行标签、井号在某一行的各列）
        //   表1「基础数据表」就是转置：地理位置/构造位置/…/井名/完钻井深 各占一行，
        //   各井的取值在同一行的不同列里。
        if (isTransposedTable(t)) {
            int labelRow = indexOfLabel(t.rows, valueLabel);
            if (labelRow >= 0) {
                int col = findWellColumn(t, wellName);
                if (col >= 0) {
                    List<String> row = t.rows.get(labelRow);
                    if (col < row.size()) raw = row.get(col);
                    layoutUsed = "转置表·按井号取列";
                }
            }
        }
        if (raw == null || raw.trim().isEmpty()) {
            // 行布局：表头含 valueLabel，井号列命中行
            int col = findValueColumn(t.headers, valueLabel);
            int rowIdx = findWellRow(t, matchColumn, wellName);
            if (col >= 0 && rowIdx >= 0) {
                List<String> row = t.rows.get(rowIdx);
                if (col < row.size()) {
                    raw = row.get(col);
                    layoutUsed = "行表·按井号取行";
                }
            }
        }
        if (raw == null || raw.trim().isEmpty()) {
            // 兜底：全表搜索「标签 → 相邻非空单元格」
            raw = scanLabelNeighbor(t, valueLabel);
            layoutUsed = layoutUsed.isEmpty() ? "标签邻近格" : layoutUsed + "→邻近格";
        }
        return raw == null ? null : new String[]{raw, layoutUsed};
    }

    /**
     * 收集「可能的候选表」，按可信度降序返回，供 {@link #fillTableCell} 逐个试取。
     *
     * <p>为什么不直接复用 {@code pickTable()}：它只返回**一张**表，且 hint 命中即返回，
     * 不做「这张表里到底有没有目标指标」的校验。而 SOURCE_TABLE_CELL 的语义是
     * 「从某张表取某个指标」，指标名（valueLabel）本身就是最强的表身份证据 ——
     * 一张连 valueLabel 都没有的表，绝不可能是目标表。
     *
     * <p>排序依据（与 pickTable 同一套优先级，只是全部保留）：
     * <ol>
     *   <li>表题含 hint 且表题含井名（最可信）</li>
     *   <li>表题含 hint</li>
     *   <li>表内文字含 hint</li>
     *   <li>其余表（兜底：有些源文档的表根本没有表题）</li>
     * </ol>
     */
    private List<SourceDocumentOutlineService.Block> tableCandidates(
            SourceDocumentOutlineService.Outline outline, JsonNode loc,
            String wellName, String fieldKey) {
        List<String> hints = strList(loc, "tableHints");
        String well = wellName == null ? "" : norm(wellName);
        List<SourceDocumentOutlineService.Block> tables = outline.tables();
        if (tables.isEmpty()) return tables;

        LinkedHashSet<SourceDocumentOutlineService.Block> out = new LinkedHashSet<>();
        LinkedHashSet<SourceDocumentOutlineService.Block> noWell = new LinkedHashSet<>();
        LinkedHashSet<SourceDocumentOutlineService.Block> byHead = new LinkedHashSet<>();

        // ① 表题匹配
        for (String hint : hints) {
            if (hint == null || hint.isEmpty()) continue;
            for (int i = 0; i < outline.blocks.size(); i++) {
                SourceDocumentOutlineService.Block b = outline.blocks.get(i);
                if (b.type != SourceDocumentOutlineService.BlockType.TABLE) continue;
                String prev = prevParagraphText(outline, i);
                if (prev != null && prev.contains(hint)) {
                    if (!well.isEmpty() && norm(prev).contains(well)) out.add(b);
                    else noWell.add(b);
                }
            }
        }
        // ② 表内文字匹配
        for (String hint : hints) {
            if (hint == null || hint.isEmpty()) continue;
            for (SourceDocumentOutlineService.Block t : tables) {
                if (t.text != null && t.text.contains(hint)) byHead.add(t);
            }
        }
        // ③ 兜底：其余表全部纳入
        for (SourceDocumentOutlineService.Block t : tables) byHead.add(t);

        List<SourceDocumentOutlineService.Block> result = new ArrayList<>();
        result.addAll(out);
        result.addAll(noWell);
        result.addAll(byHead);
        log.debug("SOURCE_TABLE_CELL 候选表 {} 张（字段 {}，hint={}）", result.size(), fieldKey, hints);
        return result;
    }

    /**
     * 判断是否「转置布局」：行标签在首列、各井横向排列。
     *
     * <p>判据（满足任一即可）：
     * <ol>
     *   <li>首列里出现「井名 / 井号」这一行；</li>
     *   <li>首列单元格里「非数字型标签」占比 &gt; 60%，且表格列数 ≥ 2。</li>
     * </ol>
     * 表头（第一行）在这种表里只是「第一组标签 + 取值」，不能当列名用。
     */
    private boolean isTransposedTable(SourceDocumentOutlineService.Block table) {
        if (table.rows.isEmpty()) return false;
        int maxCols = 0;
        for (List<String> r : table.rows) maxCols = Math.max(maxCols, r.size());
        if (maxCols < 2) return false;
        if (indexOfLabel(table.rows, "井名|井号|井 名|井 号") >= 0) return true;

        int labelLike = 0, total = 0;
        for (List<String> r : table.rows) {
            if (r.isEmpty()) continue;
            String first = r.get(0) == null ? "" : r.get(0).trim();
            if (first.isEmpty()) continue;
            total++;
            // 行标签：不以数字开头、长度 ≤ 20、含中文或为纯中文词组
            if (!first.matches("^[0-9].*") && first.length() <= 20) labelLike++;
        }
        return total >= 3 && labelLike * 100 / total > 60;
    }

    /** SOURCE_SECTION：按章节标题（可选子标题）取整段内容 */
    private void fillSection(ExtractResult r, JsonNode f,
                             SourceDocumentOutlineService.Outline outline, boolean withImage) {
        JsonNode loc = f.get("locate");
        String headingPattern = loc == null ? "" : loc.path("headingPattern").asText("");
        String subPattern = loc == null ? "" : loc.path("subHeadingPattern").asText("");
        List<String> tableHints = strList(loc, "tableHints");

        /*
         * 章节级取正文时「是否带图」必须按字段区分，不能用一个全局开关。
         *
         * <h3>🔴 历史坑：图被抄了两遍</h3>
         * 原来这里直接吃调用方传下来的 {@code withImage}（导出时恒为 true），
         * 于是「6、井控提示」这种纯文字的节，只要 {@code findChapter} 把边界算到文末，
         * 就会把整本附图册（附图1~6）全部内联进正文；
         * 第九章「附图及附表」再按 spec 正常出一次 —— 同一张图印两遍，
         * 用户看到的就是「第九章的附图很多重复」。
         *
         * 现在的口径：
         * <ul>
         *   <li>默认<b>不带图</b>（正文引用图由 {@code FIELD_IMAGE} / 附图章节各自负责）</li>
         *   <li>确实需要正文插图的字段，在 spec 里写 {@code "rule": {"withImage": true}}</li>
         * </ul>
         */
        boolean fieldWithImage = withImage && sectionWantsImage(f);

        SourceDocumentOutlineService.Chapter ch = findChapter(outline, headingPattern);
        if (ch == null) {
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "未找到章节「" + headingPattern + "」";
            return;
        }

        int from = ch.startBlock + 1;
        int to = ch.endBlock;

        if (!subPattern.isEmpty()) {
            SourceDocumentOutlineService.Chapter sub = findChildChapter(outline, ch, subPattern);
            if (sub == null) {
                r.found = false;
                r.confidence = "low";
                r.locateDesc = "命中章节「" + ch.title + "」，但未找到子节「" + subPattern + "」";
                return;
            }
            from = sub.startBlock + 1;
            to = sub.endBlock;
        }

        List<SourceDocumentOutlineService.Block> blocks = outline.blocksBetween(from, to);
        String html = blocksToHtml(blocks, tableHints, fieldWithImage);
        r.value = html;
        r.found = html != null && !html.trim().isEmpty();
        r.confidence = r.found ? "high" : "low";
        int imgCount = countImages(blocks);
        r.locateDesc = "章节「" + ch.title + (subPattern.isEmpty() ? "" : " → " + subPattern) + "」"
                + "（" + blocks.size() + " 块"
                + (imgCount > 0 ? "，该节含图 " + imgCount + " 张"
                   + (fieldWithImage ? "（已内联）" : "（按规则不内联，避免与第九章附图重复）") : "")
                + "）";
    }

    /**
     * 该字段的章节抽取要不要内联图片。
     *
     * <p>看 spec 的 {@code rule}：既支持字符串（老写法，只当说明），
     * 也支持对象（新写法，可带 {@code withImage} / {@code scope}）。
     * 只有显式 {@code withImage=true} 才带图，其余一律不带。
     */
    private static boolean sectionWantsImage(JsonNode f) {
        JsonNode rule = f.path("rule");
        if (rule.isObject()) return rule.path("withImage").asBoolean(false);
        return false;
    }

    /**
     * SOURCE_SECTION 的「只保留本井句子」版本。
     *
     * <h3>为什么需要它</h3>
     * 源文档是<b>井组合订本</b>（如「郑58-5B井组压裂地质设计」，一份里写 2~4 口井），
     * 而生成的报告是<b>单井</b>报告。于是「效果预测」这种章节抽出来会是这样：
     *
     * <pre>
     *   郑58-5B-3平1井、郑58-5B-3平2井预测单井初始日产水量在30-50m3，
     *   预测稳产气量在15000m3左右。
     * </pre>
     *
     * <p>本井是平1井，报告里却带着平2井的数据 —— 用户看到的就是
     * 「预测效果里混进了别的井」。这类章节的特点是<b>一句话里并列多口井</b>，
     * 整段删掉会丢本井信息，所以只能在<b>句子</b>这一级切。
     *
     * <h3>处理规则</h3>
     * <ol>
     *   <li>按「。；！？」切成句，逐句判断</li>
     *   <li>句子里出现<b>别的井号</b>且不含本井号 → 整句丢弃</li>
     *   <li>句子里同时含本井与其它井（如上面那句）→ 保留，但把「其它井号、」这类
     *       并列成分摘掉，只留本井主语</li>
     *   <li>句子里没有任何井号 → 保留（属于区块/层位共识描述，对本井同样成立）</li>
     * </ol>
     *
     * <p>⚠️ 只对 spec 里显式配了 {@code "rule": {"scope": "THIS_WELL"}} 的字段生效。
     * 默认（{@code GROUP}）保持整段提取 —— 「本区块渗透率」「邻井压裂及排采情况」
     * 这些章节<b>本来就要</b>写邻井，不能一刀切。
     */
    private void fillSectionThisWell(ExtractResult r, JsonNode f,
                                     SourceDocumentOutlineService.Outline outline,
                                     boolean withImage, String wellName) {
        JsonNode loc = f.get("locate");
        String headingPattern = loc == null ? "" : loc.path("headingPattern").asText("");
        String subPattern = loc == null ? "" : loc.path("subHeadingPattern").asText("");
        List<String> tableHints = strList(loc, "tableHints");

        SourceDocumentOutlineService.Chapter ch = findChapter(outline, headingPattern);
        if (ch == null) {
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "未找到章节「" + headingPattern + "」";
            return;
        }
        int from = ch.startBlock + 1;
        int to = ch.endBlock;
        if (!subPattern.isEmpty()) {
            SourceDocumentOutlineService.Chapter sub = findChildChapter(outline, ch, subPattern);
            if (sub == null) {
                r.found = false;
                r.confidence = "low";
                r.locateDesc = "命中章节「" + ch.title + "」，但未找到子节「" + subPattern + "」";
                return;
            }
            from = sub.startBlock + 1;
            to = sub.endBlock;
        }

        List<SourceDocumentOutlineService.Block> blocks = outline.blocksBetween(from, to);

        /*
         * 先把整段的「其它井号」收集起来，再逐句过滤。
         *
         * 为什么要先收集：井号形态不统一（「郑58-5B-3平2」也可能写成「平2井」
         * 或「3平2」），单看一个句子无法判断某个片段是不是井号。
         * 先用整段文本把所有「××井」形态捞出来，再在句子里精确匹配，
         * 比在句子里猜要稳。
         */
        StringBuilder all = new StringBuilder();
        for (SourceDocumentOutlineService.Block b : blocks) {
            if (b.type == SourceDocumentOutlineService.BlockType.PARAGRAPH && b.text != null) {
                all.append(b.text).append('\n');
            }
        }
        java.util.Set<String> otherWells = otherWellTokens(all.toString(), wellName);

        StringBuilder sb = new StringBuilder();
        int kept = 0, dropped = 0;
        for (SourceDocumentOutlineService.Block b : blocks) {
            if (b.type != SourceDocumentOutlineService.BlockType.PARAGRAPH
                    || b.text == null || b.text.trim().isEmpty()) {
                // 非段落块（表格/图片）不在本字段的处理范围内，跳过，
                // 与 fillSection 对该字段的历史行为保持一致
                continue;
            }
            for (String sent : splitSentences(b.text)) {
                String s = sent.trim();
                if (s.isEmpty()) continue;
                /*
                 * 带邻井号、但属于「引用邻井资料」的句子原样保留。
                 *
                 * 例：`根据郑试55井解释成果显示，煤层顶板岩性为泥岩，对煤层封盖性好`
                 * 这类句子的井号是「依据来源」，不是「把邻井的产量数据搬过来」，
                 * 删掉井号句子就没主语了，整句丢弃更是直接丢内容。
                 * 效果预测这一节真正要挡的是「邻井产量/产能数据」，见下面 stripOtherWellTokens。
                 */
                String hitOther = null;
                for (String ow : otherWells) {
                    if (s.contains(ow)) { hitOther = ow; break; }
                }
                if (hitOther == null || isCitationSentence(s)) {
                    sb.append("<p>").append(esc(s)).append("</p>");
                    kept++;
                    continue;
                }
                // 句子里还有本井吗？有 → 摘掉其它井的并列成分后保留
                if (!bareWell(wellName).isEmpty() && bareWell(s).contains(bareWell(wellName))) {
                    String cleaned = stripOtherWellTokens(s, otherWells, wellName);
                    if (cleaned != null && !cleaned.trim().isEmpty()) {
                        sb.append("<p>").append(esc(cleaned.trim())).append("</p>");
                        kept++;
                        continue;
                    }
                }
                dropped++;
            }
        }

        String built = sb.toString();
        r.value = built;
        r.found = !built.trim().isEmpty();
        r.confidence = r.found ? "high" : "low";
        r.locateDesc = "章节「" + ch.title + (subPattern.isEmpty() ? "" : " → " + subPattern) + "」"
                + "（" + blocks.size() + " 块；按本井过滤：保留 " + kept + " 句、剔除 " + dropped + " 句"
                + (otherWells.isEmpty() ? "" : "，其它井 " + String.join("、", otherWells)) + "）";
    }

    /** 把段落按中文句子边界切开，保留标点 */
    private static List<String> splitSentences(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (char c : text.toCharArray()) {
            cur.append(c);
            if (c == '。' || c == '；' || c == '！' || c == '？') {
                out.add(cur.toString());
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /**
     * 从整段文本里找出「除本井以外的井号」。
     *
     * <p>井号形态：中文/字母开头 + 数字 + 可选的「-数字」/「平数字」结尾 + <b>必须带「井」</b>。
     * 例：{@code 郑58-5B-3平2井}、{@code 郑试55井}、{@code 安13-7-3平3井}。
     *
     * <p><b>坑 1：为什么必须带「井」字</b>：最初把「井」写成可选的 {@code 井?}，
     * 结果原文 {@code 预测单井初始日产水量在30-50m3} 里的 {@code 水量在30-50m3}
     * 被当成邻井号，随后被 {@link #stripOtherWellTokens} 删掉，
     * 正文变成 {@code 预测单井初始日0-50m3}（数值首位被吃）。同段的
     * {@code 预测稳产气量在15000m3} 也被删成 {@code 预测稳5000m3}。
     * 井号的核心特征是「井」字，去掉它就必然会撞上正文里的数字串，所以强制以「井」结尾。
     *
     * <p><b>坑 2：本井要能认出来</b>：{@code wellName} 传进来通常<b>不带「井」字</b>
     * （如 {@code 郑58-5B-3平1}），而正则捞出来的 token 一定带「井」
     * （{@code 郑58-5B-3平1井}）。直接 {@code equals} 永远不相等 → 本井被当成邻井删掉。
     * 所以比较前两边都先 {@link #bareWell}（去掉尾部「井」）。
     *
     * <p><b>坑 3：引用性描述不是并列</b>：{@code 根据郑试55井解释成果显示，煤层顶板岩性为泥岩}
     * 里的井号是「依据来源」，删了句子就废了。这类一律不算邻井——
     * 判断办法见 {@link #isWellStandalone}：只有「整句几乎只有井号 + 预测/产量」这种
     * 纯井数据句才需要按井过滤，引用句原样保留。
     */
    private static java.util.Set<String> otherWellTokens(String text, String wellName) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (text == null || text.isEmpty()) return out;
        /*
         * 惰性量词 + 强制「井」结尾：
         *   文字头(1~6) + 数字 + 允许 -/字母/平N + 井
         * 「1~6」比原来的「1~4」宽一点，是为了容纳「郑试59平5-3L井」这类长名；
         * 因为结尾强制「井」，放宽前缀不会引入误判。
         *
         * 但前缀必须排除「虚词」：`根据郑试55井` 里惰性量词会从「根」开始吃，
         * 捞出来是 `根据郑试55井`，后面按井号删除就会把「根据」一起删掉。
         * 用后顾断言挡住：井号前面不能紧挨着这些虚词/连接词。
         */
        Matcher m = Pattern.compile(
                "(?<![\\u6839\\u636e\\u4f9d\\u53c2\\u8003\\u501f\\u9274\\u5bf9\\u6bd4\\u4e0e\\u548c\\u53ca\\u5411\\u62df\\u6bd4\\u7167])"
                        + "[\\u4e00-\\u9fa5A-Za-z]{1,6}[0-9][0-9A-Za-z\\-]*?(?:平[0-9]+)?(?:-[0-9]+)?井")
                .matcher(text);
        String self = bareWell(wellName);
        while (m.find()) {
            String tok = m.group().trim();
            if (tok.length() < 4) continue;
            if (self.isEmpty() || !bareWell(tok).equals(self)) {
                out.add(tok);
            }
        }
        return out;
    }

    /** 去掉尾部「井」再归一化，专用于「井号是否同一口井」的比较 */
    private static String bareWell(String s) {
        String n = norm(s);
        if (n.endsWith("井")) n = n.substring(0, n.length() - 1);
        return n;
    }

    /**
     * 这个井号是不是「本井的并列成分」，也就是<b>该摘掉</b>的那种。
     *
     * <p>判据：井号前面紧邻的连接符是顿号/逗号/和/与/及，说明它和前面的井并列。
     *
     * <p>反例（不该摘）：
     * <ul>
     *   <li>{@code 根据郑试55井解释成果} —— 前面是「根据」，引用来源</li>
     *   <li>{@code 郑试55井显示…} —— 前面是句首，单井引用</li>
     * </ul>
     */
    private static boolean isWellStandalone(String sentence, int start, int end) {
        if (start <= 0) return true;
        // 看井号前面一个非空白字符
        int i = start - 1;
        while (i >= 0 && Character.isWhitespace(sentence.charAt(i))) i--;
        if (i < 0) return true;
        char prev = sentence.charAt(i);
        return prev == '\u3001' || prev == ',' || prev == '\uff0c'
                || prev == '\u548c' || prev == '\u4e0e' || prev == '\u53ca';
    }

    /** 判断一段话是不是「以引用邻井资料为目的」的句子（含有 根据/依据/参考/借用/类比 等） */
    private static boolean isCitationSentence(String sentence) {
        return Pattern.compile("(\u6839\u636e|\u4f9d\u636e|\u53c2\u8003|\u501f\u9274|\u7c7b\u6bd4|\u5bf9\u6bd4|\u663e\u793a|\u89e3\u91ca\u6210\u679c|\u6d4b\u4e95|\u53d6\u5fc3|\u76d1\u6d4b\u7ed3\u679c|"
                + "\u8bd5\u4e95\u6570\u636e|\u90bb\u4e95)")
                .matcher(sentence).find();
    }

    /**
     * 把句子里「别的井号」摘掉，只留本井。
     *
     * <p>典型场景：{@code 郑58-5B-3平1井、郑58-5B-3平2井预测单井初始日产水量在30-50m3}
     * → {@code 郑58-5B-3平1井预测单井初始日产水量在30-50m3}。
     *
     * <p>做法：只摘「和本井并列」的邻井（{@link #isWellStandalone} 为真），
     * 且整句不是引用句；若删完主干不剩什么，返回 null 让调用方丢弃。
     */
    private static String stripOtherWellTokens(String sentence, java.util.Set<String> others, String wellName) {
        // 引用句不动：`根据郑试55井解释成果显示…` 删掉井号句子就没意义了
        if (isCitationSentence(sentence)) return sentence;

        String s = sentence;
        for (String ow : others) {
            if (ow.isEmpty()) continue;
            /*
             * 逐个位置处理：只删「处在并列位置」的那一次出现。
             *
             * `郑58-5B-3平1井、郑58-5B-3平2井预测…`
             *   邻井 `郑58-5B-3平2井` 前面是「、」→ 并列 → 删「、+井号」
             * `根据郑试55井解释成果…`
             *   前面是「据」→ 非并列 → 保留
             */
            int from = 0;
            while (true) {
                int idx = s.indexOf(ow, from);
                if (idx < 0) break;
                int end = idx + ow.length();
                if (!isWellStandalone(s, idx, end)) {
                    from = end;
                    continue;
                }
                // 删除区间：井号 + 紧邻左侧的连接符（或右侧的）
                int L = idx, R = end;
                int li = L - 1;
                while (li >= 0 && Character.isWhitespace(s.charAt(li))) li--;
                if (li >= 0 && "\u3001,\uff0c\u548c\u4e0e\u53ca".indexOf(s.charAt(li)) >= 0) {
                    L = li;
                } else {
                    int ri = R;
                    while (ri < s.length() && Character.isWhitespace(s.charAt(ri))) ri++;
                    if (ri < s.length() && "\u3001,\uff0c\u548c\u4e0e\u53ca".indexOf(s.charAt(ri)) >= 0) {
                        R = ri + 1;
                    }
                }
                s = s.substring(0, L) + s.substring(R);
                from = L;
            }
        }
        // 收拾残留：连续顿号、句首/句尾顿号
        s = s.replaceAll("[\u3001,]{2,}", "\u3001")
             .replaceAll("^[\u3001,\uff0c]+", "")
             .replaceAll("[\u3001,]+$", "")
             .replaceAll("[\u3001,]([\u3002\uff1b\uff01\uff1f])", "$1")
             .trim();
        // 删完如果只剩标点或极短碎片（说明这原本是并列结构里的另一井），丢弃
        String body = s.replaceAll("[\\s\uff0c\u3002\uff1b\uff1a\u3001,.;:!\uff1f?]", "");
        if (body.length() < 8) return null;
        return s;
    }

    /** 统计一批块里有多少张图片（只用于抽取报告的可读描述） */
    private static int countImages(List<SourceDocumentOutlineService.Block> blocks) {
        int n = 0;
        for (SourceDocumentOutlineService.Block b : blocks) {
            if (b.type == SourceDocumentOutlineService.BlockType.IMAGE
                    && b.imageBytes != null && b.imageBytes.length > 0) {
                n++;
            }
        }
        return n;
    }

    /**
     * MD_RANGES：从「压裂点参数表」（表5/表6 这类分段分簇表）按段汇总 MD 区间。
     *
     * <p>输出形如 {@code 2071-2072m，2039-2040m}（与正确样例的写法一致），
     * 直接内联到「5、射孔：……送到射孔位置{占位}」这句话里。
     */
    private void fillMdRanges(ExtractResult r, JsonNode f,
                              SourceDocumentOutlineService.Outline outline, String wellName) {
        JsonNode loc = f.get("locate");
        List<String> hints = strList(loc, "tableHints");
        SourceDocumentOutlineService.Block picked = pickTable(outline, loc, wellName, f.path("key").asText(""));
        if (picked == null) {
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "未找到压裂点参数表（提示：" + String.join("/", hints) + "）";
            return;
        }
        // 定位「分段」列与「MD」列
        int segCol = findColumn(picked.headers, "分段");
        int mdCol = findColumn(picked.headers, "MD");
        if (mdCol < 0) mdCol = findColumn(picked.headers, "井深");
        if (mdCol < 0) {
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "压裂点参数表里没找到 MD 列（表头：" + picked.headers + "）";
            return;
        }
        Map<String, double[]> perSeg = new LinkedHashMap<>();   // 段名 → {min,max}
        String curSeg = "";
        for (List<String> row : picked.rows) {
            if (segCol >= 0 && segCol < row.size()) {
                String s = row.get(segCol) == null ? "" : row.get(segCol).trim();
                if (!s.isEmpty()) curSeg = s;
            }
            String md = mdCol < row.size() && row.get(mdCol) != null ? row.get(mdCol).trim() : "";
            double v = numOr(md, Double.NaN);
            if (Double.isNaN(v)) continue;
            double[] mm = perSeg.computeIfAbsent(curSeg, k -> new double[]{v, v});
            mm[0] = Math.min(mm[0], v);
            mm[1] = Math.max(mm[1], v);
        }
        if (perSeg.isEmpty()) {
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "压裂点参数表「" + shorten(picked.text, 30) + "」里没有有效的 MD 数值";
            return;
        }
        List<String> parts = new ArrayList<>();
        for (double[] mm : perSeg.values()) {
            parts.add(fmtNum(mm[0]) + "-" + fmtNum(mm[1]) + "m");
        }
        r.value = String.join("，", parts);
        r.found = true;
        r.confidence = "high";
        r.locateDesc = "表格「" + shorten(picked.text, 40) + "」按段汇总 MD 区间（"
                + perSeg.size() + " 段）";
    }

    private static double numOr(String s, double def) {
        if (s == null) return def;
        try {
            return Double.parseDouble(s.replaceAll("[^0-9.\\-]", ""));
        } catch (Exception e) {
            return def;
        }
    }

    /** 2130.0 → 2130 */
    private static String fmtNum(double v) {
        if (v == Math.rint(v)) return String.valueOf((long) v);
        return String.valueOf(Math.round(v * 10) / 10.0);
    }

    /** SOURCE_DOC_IMAGE：按图题或「无上下文小图」定位图片 */
    private void fillImage(ExtractResult r, JsonNode f,
                           SourceDocumentOutlineService.Outline outline,
                           String wellName, boolean withImage) {
        fillImage(r, f, outline, wellName, withImage, null);
    }

    /**
     * SOURCE_DOC_IMAGE 主实现。
     *
     * <p>{@code saved} 只用于「源文档里压根没有这一节」的兜底：典型就是
     * {@code crushIndexFigure}（煤岩破碎指数图）。地质设计文档根本不写
     * 「计算煤岩破碎指数」这一节，工程设计的图也不是本井的，所以唯一可靠来源是
     * 用户在「射孔方案」页上传、随保存一起入库的 {@code CRUSH_CHART_DOC_ID}。
     */
    private void fillImage(ExtractResult r, JsonNode f,
                           SourceDocumentOutlineService.Outline outline,
                           String wellName, boolean withImage,
                           SavedPerforationTables saved) {
        JsonNode loc = f.get("locate");
        String strategy = loc == null ? "" : loc.path("strategy").asText("");
        String titlePattern = loc == null ? "" : loc.path("titlePattern").asText("");
        double maxWidth = loc == null ? 4 : loc.path("maxWidthCm").asDouble(4);

        SourceDocumentOutlineService.Block hit = null;

        if ("NO_CONTEXT_SMALL_IMAGE".equals(strategy)) {
            // 封面图标：无前置文字上下文、宽度较小
            for (SourceDocumentOutlineService.Block b : outline.images()) {
                if (b.imageContext == null || b.imageContext.trim().isEmpty()) {
                    if (b.widthCm <= 0 || b.widthCm <= maxWidth) {
                        hit = b;
                        break;
                    }
                }
            }
        } else if ("BY_FIGURE_TITLE".equals(strategy)) {
            // titlePattern 形如「{#wellName}井导向图|{#wellName}井.*图」：按 | 拆成候选，依次尝试。
            // 不能直接 Pattern.compile 整串，否则匹配到第一张综合录井图就停了。
            for (String raw : titlePattern.split("\\|")) {
                if (raw == null || raw.trim().isEmpty()) continue;
                String pat = raw.trim().replace("{#wellName}", wellName == null ? "" : wellName);
                hit = findImageByCaption(outline, pat, wellName);
                if (hit != null) break;
            }
        } else if ("AFTER_HEADING_IMAGE".equals(strategy)) {
            // 小标题之后的「插入图」：如第三章「计算煤岩破碎指数」标题与破碎指数表之间的那张图。
            //
            // ⚠️ 这张图**没有图题**（模板里 947 段就一个 <w:drawing>，前后是标题和表头），
            //    所以 BY_FIGURE_TITLE 永远匹配不到，必须按 block 顺序定位：
            //    找到标题段 → 往后找第一个图片块，遇到「止表」（stopAtTableHint 命中的表格）就停。
            //    不能一路找到文末，否则会抓到第五章后面的管柱示意图。
            String heading = loc == null ? "" : loc.path("headingPattern").asText("");
            String stopHint = loc == null ? "" : loc.path("stopAtTableHint").asText("");
            int startIdx = -1;
            for (int i = 0; i < outline.blocks.size(); i++) {
                SourceDocumentOutlineService.Block b = outline.blocks.get(i);
                if (b.type == SourceDocumentOutlineService.BlockType.PARAGRAPH
                        && !heading.isEmpty() && norm(b.text).contains(norm(heading))) {
                    startIdx = i;
                    break;
                }
            }
            if (startIdx >= 0) {
                for (int i = startIdx + 1; i < outline.blocks.size(); i++) {
                    SourceDocumentOutlineService.Block b = outline.blocks.get(i);
                    if (b.type == SourceDocumentOutlineService.BlockType.TABLE) {
                        // 碰到破碎指数表就停：说明这段区间里没有图
                        if (!stopHint.isEmpty() && norm(b.text).contains(norm(stopHint))) break;
                        continue;
                    }
                    if (b.type == SourceDocumentOutlineService.BlockType.IMAGE) {
                        hit = b;
                        break;
                    }
                }
            }
        }
        if (hit == null && loc != null) {
            String fb = loc.path("fallbackPattern").asText("");
            if (!fb.isEmpty()) hit = findImageByCaption(outline, fb, wellName);
        }
        if (hit == null) {
            hit = findImageByCaption(outline, "", wellName);
        }
        if (hit == null) {
            // ── 最后一道兜底：用户在「射孔方案」页上传的图 ──
            //
            // 为什么需要这条：crushIndexFigure 的 locate 是 AFTER_HEADING_IMAGE，
            // 但「压裂地质设计」源文档 12 份实测全都没有「计算煤岩破碎指数」这一节
            // （只有「压裂工程设计」有，而那是邻井的文档）。于是上面全部回落都 MISS，
            // 该字段 found=false → 章节 FIELD_IMAGE_TABLE 只剩表，用户看到的
            // 就是「破碎指数图不见了」。图的本源其实一直在库里：
            // COMM_WB_POR_TABLE.CRUSH_CHART_DOC_ID（射孔方案页「上传图片」→「保存修改」写入）。
            //
            // 这里只对「有上传图记录」的字段生效，其它图片字段（封面图标、附图5/6 等）
            // 不会误命中——它们不读 saved。
            ImageValue uploaded = uploadCrushChartImage(saved, maxWidth);
            if (uploaded != null) {
                r.value = uploaded;
                r.found = withImage ? uploaded.bytes != null : true;
                r.confidence = "high";
                r.locateDesc = "射孔方案页上传的煤岩破碎指数图"
                        + (saved.crushChartFileName == null || saved.crushChartFileName.trim().isEmpty()
                        ? "" : "（" + saved.crushChartFileName.trim() + "）");
                log.info("破碎指数图取自射孔方案页上传：docId={}, 大小={}", saved.crushChartDocId,
                        uploaded.bytes == null ? -1 : uploaded.bytes.length);
                return;
            }
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "未找到匹配图片";
            return;
        }
        ImageValue iv = new ImageValue();
        iv.bytes = withImage ? hit.imageBytes : null;
        iv.contentType = hit.contentType;
        iv.caption = hit.imageCaption == null || hit.imageCaption.trim().isEmpty()
                ? hit.imageContext : hit.imageCaption;
        iv.widthCm = hit.widthCm;
        iv.heightCm = hit.heightCm;
        r.value = iv;
        r.found = withImage ? hit.imageBytes != null : true;
        log.debug("图片字段定位：key={} 图片#{} 大小={} 宽度={}cm", r.key, hit.imageIndex,
                hit.imageBytes == null ? -1 : hit.imageBytes.length, hit.widthCm);
        r.confidence = "medium";
        r.locateDesc = "图片 #" + hit.imageIndex + (hit.imageContext.isEmpty() ? "" : "（" + shorten(hit.imageContext, 24) + "）");
    }

    /**
     * 从「射孔方案页上传的煤岩破碎指数图」构造 {@link ImageValue}。
     *
     * <p>取字节走 {@link com.scyy.report.engine.service.WellDocumentService#download(String)}——
     * 因为 {@code CRUSH_CHART_DOC_ID} 存的是 {@code COMM_WB_WELL_DOC.DOC_ID}，
     * <b>不是</b> {@code COMM_FILE_INDEX.FILE_ID}，用附件服务（COMM_WB_ATTACHMENT）取不到。
     * 前端上传时也是走 {@code uploadWellDoc} → 拿 {@code doc.docId}。
     *
     * @return 取不到时返回 {@code null}（让调用方落回「未找到匹配图片」），不抛异常
     */
    private ImageValue uploadCrushChartImage(SavedPerforationTables saved, double maxWidthCm) {
        if (saved == null || !saved.hasCrushChart()) return null;
        if (wellDocumentService == null) {
            log.warn("破碎指数图上传兜底跳过：WellDocumentService 未装配，docId={}", saved.crushChartDocId);
            return null;
        }
        byte[] bytes;
        try {
            com.scyy.report.engine.service.DocCenterService.DownloadedFile f =
                    wellDocumentService.download(saved.crushChartDocId.trim());
            bytes = f == null ? null : f.getContent();
        } catch (Exception e) {
            // 文档中心不可达 / 记录被删：都只降级，不让报告生成失败
            log.warn("读取破碎指数图失败，docId={}，msg={}", saved.crushChartDocId, e.getMessage());
            return null;
        }
        if (bytes == null || bytes.length == 0) {
            log.warn("破碎指数图内容为空，docId={}", saved.crushChartDocId);
            return null;
        }

        ImageValue iv = new ImageValue();
        iv.bytes = bytes;
        iv.contentType = guessImageContentType(bytes, saved.crushChartFileName);
        iv.caption = saved.crushChartFileName == null ? "" : saved.crushChartFileName.trim();
        // 上传的图通常是一整张 MSE/伽马多道曲线图，宽度按字段规则的上限铺满正文
        // （上限仍由 imageValueToHtml 的 Math.min(…, 15.5cm) 兜住，不会撑破版心）
        iv.widthCm = maxWidthCm > 0 ? maxWidthCm : 15.5;
        iv.heightCm = 0;
        return iv;
    }

    /** 按文件头魔数判图片类型，判不出再按扩展名猜，最后默认 png */
    private static String guessImageContentType(byte[] b, String fileName) {
        if (b != null && b.length >= 4) {
            if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
            if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return "image/jpeg";
            if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return "image/gif";
            if (b[0] == 'B' && b[1] == 'M') return "image/bmp";
            if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F') return "image/webp";
        }
        String n = fileName == null ? "" : fileName.toLowerCase();
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".bmp")) return "image/bmp";
        if (n.endsWith(".webp")) return "image/webp";
        return "image/png";
    }

    /* ------------------------------------------------------------
     *  泵注程序（第六章）
     * ------------------------------------------------------------ */

    /**
     * SOURCE_PUMP_PROGRAM：按模板批注 25 的公式合成泵注程序表。
     *
     * <p>模板原话（批注 25，「模板提示词」）：
     * <blockquote>
     * 字段：泵注程序表（第一段/各段） | 类型：表格 | 来源：程序生成 |
     * 公式：①先按台阶数确定各台阶排量 = round((最高排量/台阶数/0.5)*台阶序号, 0)*0.5；
     * ②各台阶时间默认2min（最高排量阶段默认5min，且不少于2min）；
     * ③校验 排量加和*2 与总液量上限，若超出则依次按 *1.5、*1 调整；
     * ④用剩余总液量扣除最大排量段后分配其余台阶 |
     * 处理：按公式自动生成表格，可编辑
     * 【本工艺】半程固井：首段为电缆传输带封隔器，泵注程序按首段独立一档生成。
     * </blockquote>
     *
     * <p><b>为什么不在抽取器里算完就完事</b>：真正的逐行计算在
     * {@code FracturingDesignAgent.buildPumpProgramTablesByFormula} 里（那边要渲染 HTML）。
     * 这里只负责把**输入参数**抽出来放进 {@link TableValue} 的元数据，
     * 让报告侧有据可依；同时给前端一个「参数从哪来」的交代。
     *
     * <p>输出约定：{@code headers} = 模板 6 列表头，{@code rows} 为空（逐段明细由报告侧生成），
     * 参数放在 {@code title} 里以便 locateDesc 展示。
     */
    /**
     * 判断某一行是否是「单位行 / 占位行」（两行表头的第二行）。
     *
     * <p>实测样例（真实文档表11/表12 的第 2 行）：
     * <pre>
     *   ["", "", "(m3)", "(m3/min)", "(min)", ""]                              ← 3 个括号
     *   ["", "", "(m3)", "(kg/m3)", "(%)", "(m3)", "(m3)", "(m3)", "(m3/min)", ""]  ← 8 个括号
     * </pre>
     * 特征：非空单元格里**括号开头的占多数**，且**没有任何纯数字**。
     * 真实数据行（如 {@code 1 | 送球液 | 40.0 | | | | | 40.0 | 2.5 | 16.0}）一定含纯数字，两者可区分。
     *
     * <p>不能用「非空 ≤2」作判据：表 12 的单位行有 8 个非空单元格，会被漏判，
     * 于是单位行留在数据里，渲染时整表右移错位（阶段列显示「阶段1」、排量列显示 2）。
     */
    private static boolean isUnitOrPlaceholderRow(List<String> row) {
        if (row == null || row.isEmpty()) return false;
        int nonEmpty = 0;
        int unitLike = 0;
        boolean hasPlainNumber = false;
        for (String c : row) {
            String s = c == null ? "" : c.trim();
            if (s.isEmpty()) continue;
            nonEmpty++;
            if (s.startsWith("(") || s.startsWith("（")) {
                unitLike++;
            } else if (s.matches("[0-9]+(?:\\.[0-9]+)?")) {
                hasPlainNumber = true;
            }
        }
        if (nonEmpty == 0) return true;          // 整行空 = 占位行
        if (hasPlainNumber) return false;        // 有真实数字 → 是数据行
        return unitLike > 0 && unitLike * 2 >= nonEmpty;
    }

    /**
     * 定位「施工泵注程序」相关的<b>全部</b>表格。
     *
     * <p>为什么不能只取一张：
     * 真实工程设计文档第六章按段位分表，同一段位的多段共用一张表，例如
     * <pre>
     *   表11  六、施工泵注程序         序号|阶段|净液量|套管排量|阶段时间|压裂液     （空模板）
     *   表12  第一段（桥塞位置2890m）   12 列实测样例
     *   表13  第五段（桥塞位置2419m）   12 列
     *   表14  第十六段（桥塞位置1330m） 12 列
     *   表15  第十七段（桥塞位置1203m） 12 列
     * </pre>
     * 只取一张会漏掉其余段位；而「六、施工泵注程序」那张是空壳，取它等于取到空表。
     *
     * <p>识别口径（任一满足即收）：
     * <ol>
     *   <li>表头含「序号 + 阶段」，且（净液量 / 砂比 / 排量）中至少一个 —— 泵注表的结构特征</li>
     *   <li>表前正文含「泵注程序」</li>
     * </ol>
     * 并排除「压裂参数表」（表头有「水平段长度 / 压裂段数 / 总砂量」这类汇总列）——
     * 它也是「序号+阶段」结构，但那是<em>输入参数</em>不是<em>泵注明细</em>。
     *
     * @return 按文档顺序排列的泵注表集合（可能为空）
     */
    private List<SourceDocumentOutlineService.Block> pickPumpProgramTables(
            SourceDocumentOutlineService.Outline outline, JsonNode loc, String wellName) {
        List<SourceDocumentOutlineService.Block> hits = new ArrayList<>();
        List<SourceDocumentOutlineService.Block> all = outline.tables();
        for (int i = 0; i < all.size(); i++) {
            SourceDocumentOutlineService.Block t = all.get(i);
            String head = norm(t.text);

            // 排除汇总型「压裂参数表」：有这些列说明是参数表，不是泵注明细
            if (head.contains(norm("水平段长度")) || head.contains(norm("压裂段数"))
                    || head.contains(norm("总砂量"))) {
                continue;
            }

            boolean structural = head.contains(norm("序号")) && head.contains(norm("阶段"))
                    && (head.contains(norm("净液量")) || head.contains(norm("砂比"))
                        || head.contains(norm("排量")) || head.contains(norm("阶段时间")));

            boolean byCaption = false;
            if (!structural) {
                // 表前若干段正文里出现「泵注程序」也算（表头可能被合并单元格吃掉）
                int from = Math.max(0, i - 4);
                for (int k = i - 1; k >= from && k >= 0; k--) {
                    SourceDocumentOutlineService.Block b = all.get(k);
                    if (b.type == SourceDocumentOutlineService.BlockType.PARAGRAPH
                            && norm(b.text).contains(norm("泵注程序"))) {
                        byCaption = true;
                        break;
                    }
                }
            }
            if (structural || byCaption) hits.add(t);
        }
        return hits;
    }

    private void fillPumpProgram(ExtractResult r, JsonNode f,
                                 SourceDocumentOutlineService.Outline outline, String wellName) {
        JsonNode loc = f.get("locate");

        /*
         * 先试「直接从源文档抽泵注表」。
         *
         * ⚠️ 2026-11-08 实测发现：真实工程设计文档的第六章**不是一张表，而是 5 张**：
         *   表11「六、施工泵注程序」下 6 列空模板（序号/阶段/净液量/套管排量/阶段时间/压裂液）
         *   表12「第一段（桥塞位置2890m）泵注程序」12 列实测样例
         *   表13「第五段…」/ 表14「第十六段…」/ 表15「第十七段…」 同 12 列
         * 原实现只认 spec 里写的「压裂点参数表」，一张都没匹配上，
         * 于是整章退化成「按公式凭空生成」，用户看到的就是「没有提取」。
         */
        java.util.List<SourceDocumentOutlineService.Block> pumpTables =
                pickPumpProgramTables(outline, loc, wellName);
        if (!pumpTables.isEmpty()) {
            /*
             * ⚠️ 2026-11-08 实测：这几张表**列结构天生不统一**，不能强行拉成同一套表头。
             *
             *   表11（六、施工泵注程序） 7 列：序号 | 阶段(纵向合并占2列) | 净液量 | 套管排量 | 阶段时间 | 压裂液
             *   表12~15（各段实测）    12 列：序号 | 阶段 | 净液量 | 砂浓度 | 砂比 | 砂量 | 累积砂量 | 砂液量 | 排量 | 阶段时间 | 备注 | 支撑剂
             *
             * 若统一按 12 列表头输出，表11 的 16 行会从第 3 列起整体右移 5 格，
             * 渲染出来「砂浓度」列显示 2、「砂比」列显示 1。
             *
             * 解决：**不合并成一张表**，而是每张源表各自成段，段前带自己的表头。
             * 用 {@code sections} 承载（渲染侧据此逐段出表 + 出小标题）。
             */
            TableValue tv = new TableValue();
            tv.title = "施工泵注程序";

            int totalRows = 0;
            StringBuilder which = new StringBuilder();
            for (SourceDocumentOutlineService.Block t : pumpTables) {
                List<List<String>> grid = t.gridRows.isEmpty() ? t.allRows : t.gridRows;
                if (grid.isEmpty()) continue;

                List<String> head = grid.get(0);
                List<List<String>> src = new ArrayList<>(grid.subList(1, grid.size()));
                // 丢弃单位行（两行表头的第二行）
                if (!src.isEmpty() && isUnitOrPlaceholderRow(src.get(0))) {
                    src.remove(0);
                }
                // 统一对齐到自己表头的列数（不跨表拉齐）
                int w = head.size();
                for (List<String> row : src) {
                    List<String> fixed = new ArrayList<>(row);
                    while (fixed.size() < w) fixed.add("");
                    if (fixed.size() > w) fixed = new ArrayList<>(fixed.subList(0, w));
                    tv.rows.add(fixed);
                    totalRows++;
                }
                TableSection sec = new TableSection();
                sec.title = shorten(t.text, 40);
                sec.headers.addAll(head);
                sec.rowFrom = tv.rows.size() - src.size();
                sec.rowTo = tv.rows.size();
                tv.sections.add(sec);

                if (which.length() > 0) which.append("、");
                which.append("「").append(shorten(t.text, 18)).append("」");
            }
            // 兼容只读 headers 的调用方：给第一张表的表头
            if (!tv.sections.isEmpty()) tv.headers.addAll(tv.sections.get(0).headers);

            r.value = tv;
            r.found = totalRows > 0;
            r.confidence = pumpTables.size() >= 2 ? "high" : "medium";
            r.locateDesc = "直接抽取源文档泵注表 " + pumpTables.size() + " 张（"
                    + which + "），合计 " + totalRows + " 行，表头 "
                    + tv.headers.size() + " 列";
            if (r.found) return;
            // 表存在但一行数据都没有（模板未填），继续走下面的公式合成兜底
        }

        // ---- 兜底：从压裂参数表取输入，按批注 25 公式合成 ----
        SourceDocumentOutlineService.Block pt = pickTable(outline, loc, wellName, f.path("key").asText(""));
        if (pt == null) {
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "未找到泵注表，也未找到压裂参数表，无法确定最高排量与总液量，泵注程序无法生成";
            return;
        }

        int stageCol = findColumn(pt.headers, "分段");
        int rateCol = findColumn(pt.headers, "最高排量");
        if (rateCol < 0) rateCol = findColumn(pt.headers, "排量");
        int fluidCol = findColumn(pt.headers, "总液量");
        if (fluidCol < 0) fluidCol = findColumn(pt.headers, "液量");
        int topCol = findColumn(pt.headers, "顶深");
        if (topCol < 0) topCol = findColumn(pt.headers, "射孔井段");
        if (topCol < 0) topCol = findColumn(pt.headers, "MD");

        if (rateCol < 0) {
            r.found = false;
            r.confidence = "low";
            r.locateDesc = "压裂点表里没找到「最高排量」列（表头：" + pt.headers + "）";
            return;
        }

        double maxRate = 0;
        double totalFluid = 0;
        double firstTop = Double.NaN;
        java.util.Set<String> stages = new java.util.LinkedHashSet<>();
        for (List<String> row : pt.rows) {
            if (rateCol < row.size()) {
                double v = numOr(row.get(rateCol), 0);
                if (v > maxRate) maxRate = v;
            }
            if (fluidCol >= 0 && fluidCol < row.size()) {
                totalFluid += numOr(row.get(fluidCol), 0);
            }
            if (stageCol >= 0 && stageCol < row.size()) {
                String s = row.get(stageCol) == null ? "" : row.get(stageCol).trim();
                if (!s.isEmpty()) stages.add(norm(s));
            }
            if (topCol >= 0 && topCol < row.size() && Double.isNaN(firstTop)) {
                double v = numOr(row.get(topCol), Double.NaN);
                if (!Double.isNaN(v)) firstTop = v;
            }
        }

        // ---- 2. 装成 TableValue（表头照模板，明细留给报告侧生成）----
        TableValue tv = new TableValue();
        tv.title = "施工泵注程序";
        tv.headers.add("序号");
        tv.headers.add("阶段");
        tv.headers.add("净液量(m³)");
        tv.headers.add("套管排量(m³/min)");
        tv.headers.add("阶段时间(min)");
        tv.headers.add("压裂液");

        r.value = tv;
        r.found = true;
        r.confidence = maxRate > 0 ? "high" : "medium";
        r.locateDesc = "按批注 25 公式生成：最高排量 " + fmtNum(maxRate)
                + " m³/min，总液量 " + fmtNum(totalFluid)
                + " m³，" + stages.size() + " 段"
                + (Double.isNaN(firstTop) ? "" : "，首段顶深 " + fmtNum(firstTop) + "m")
                + "（参数取自「" + shorten(pt.text, 24) + "」）";
        if (maxRate <= 0) {
            r.confidence = "low";
            r.locateDesc += "；⚠️ 最高排量为 0，泵注台阶无法生成，请人工补充";
        }
    }

    /* ------------------------------------------------------------
     *  公式字段
     * ------------------------------------------------------------ */

    private void resolveFormulas(ExtractBundle bundle) {
        ExtractResult start = bundle.fields.get("wellSectionStart");
        if (start == null) return;
        Double end = toDouble(bundle.get("wellSectionEnd"));
        Double len = toDouble(bundle.get("wellSectionLength"));
        if (end != null && len != null) {
            double v = end - len;
            start.value = Math.round(v * 10) / 10.0;
            start.found = true;
            start.confidence = "high";
            start.locateDesc = "公式：结束值 " + fmt(end) + " − 长度 " + fmt(len);
        } else {
            start.found = false;
            start.confidence = "low";
            start.locateDesc = "缺少结束值或长度，无法计算";
            bundle.warnings.add("水平井段开始值无法计算（完钻井深/纯煤进尺缺失）");
        }
    }

    /* ------------------------------------------------------------
     *  表格定位与筛选
     * ------------------------------------------------------------ */

    private SourceDocumentOutlineService.Block pickTable(
            SourceDocumentOutlineService.Outline outline, List<String> hints) {
        return pickTable(outline, hints, null);
    }

    /**
     * 表格定位（带表头兜底）。
     *
     * <p>⚠️ 2026-11-08 补：原实现只做「表题含 hint」和「表头文字含 hint」两轮，
     * 而《压裂工程设计》模板第三章的两张表用的是**小标题**而非表题：
     * <pre>
     *   （2）分段射孔方案        ← 表前文字
     *   [分段 | 分簇 | 射孔井段（m） | 厚度 | …]  ← 表头
     * </pre>
     * 表前文字与表头里**都没有「压裂点」三个字**，原 hint「压裂点参数表／压裂点」
     * 全部落空 → 第三章两张表整章为空（用户报「第三章分段射孔的图和表都没用提取」）。
     *
     * <p>兜底按 {@code headerHints} 做**表头特征匹配**：表头同时命中至少 2 个特征词
     * 才算候选，避免「分段」这种通用词误命中别的表。
     */
    /**
     * 表格定位（带表头兜底），**不打大模型**。
     *
     * <p>对 {@code service.pump} 包开放（public）：泵注程序页要按 wbWellId 现算「地质设计压裂点参数表有几段」，
     * 用的是与报告抽取完全同一套定位规则（表题 hint → 表头特征打分 → 防串井），
     * 复制一份必然随时间漂移，所以直接复用。
     *
     * <p>⚠️ 刻意暴露的是 3 参版本、不是带 {@code fieldKey} 的 4 参版本：
     * 后者会走 {@link #pickTableByLlm}，大模型一次调用实测 ~99~105 秒，
     * 而段数只是页面初始化时的一个数字，绝不能把首屏拖成两分钟。
     */
    public SourceDocumentOutlineService.Block pickTable(
            SourceDocumentOutlineService.Outline outline, JsonNode loc, String wellName) {
        return pickTable(outline, loc, wellName, "");
    }

    /**
     * 表格定位（带表头兜底 + 大模型兜底），并记录是哪个字段在定位。
     *
     * @param fieldKey 字段 key，仅用于日志与判断层熔断键；可传空
     */
    private SourceDocumentOutlineService.Block pickTable(
            SourceDocumentOutlineService.Outline outline, JsonNode loc, String wellName,
            String fieldKey) {
        List<String> hints = strList(loc, "tableHints");
        SourceDocumentOutlineService.Block hit = pickTable(outline, hints, wellName);
        if (hit != null) return hit;

        List<String> headerHints = strList(loc, "headerHints");
        if (headerHints.isEmpty()) return null;

        // 表头特征打分
        //
        // ⚠️ 2026-11-08 修：原规则「必须命中 ≥2 个特征词」在真实源文档上会全灭。
        // 原因是 spec 的特征词按《压裂工程设计》模板表头写的
        // （分段|分簇|射孔井段），而实际喂进来的源文档常常是《压裂地质设计》，
        // 同类表的表头是（分段|序号|MD(m)|TVD(m)|井斜角…）——只有「分段」能对上。
        // 于是每篇必失败 → 退化到大模型判断 → 网关 90s 超时 → 白等两个 90s。
        //
        // 现在改成两级门槛：
        //   (a) 命中 ≥2 个（强证据，原逻辑，最可靠）；
        //   (b) 命中 1 个，但该词是「首特征词」且表头整体短（列数少），
        //       用于「表头只写了一列标题」的合并单元格表。
        // 任一成立且得分最高者胜。宁可在这里多认一张，也不要无谓地打大模型 ——
        // 后者是 90s 网络等待，前者是微秒级字符串比较，成本差 6 个数量级。
        SourceDocumentOutlineService.Block best = null;
        int bestScore = 0;
        for (SourceDocumentOutlineService.Block t : outline.tables()) {
            String head = norm(t.text);
            int score = 0;
            String firstHit = null;
            for (int i = 0; i < headerHints.size(); i++) {
                String h = headerHints.get(i);
                if (h != null && !h.isEmpty() && head.contains(norm(h))) {
                    score++;
                    if (firstHit == null) firstHit = h;
                }
            }
            boolean strong = score >= 2;
            // 弱证据：命中首特征词，且该特征词在词表里排第一位（等于「这张表的主标题」）
            boolean weak = score == 1 && firstHit != null
                    && !headerHints.isEmpty()
                    && firstHit.equals(headerHints.get(0));
            if ((strong || weak) && score > bestScore) {
                best = t;
                bestScore = score;
            }
        }
        if (best != null) {
            log.debug("表格按表头特征命中：hints={} score={} 表头={}", headerHints, bestScore, best.text);
            return best;
        }

        // 表头特征也没命中 → 交给大模型判断「哪张表是目标表」
        //
        // 走到这里说明：表题不含线索、表头不含线索、表头特征词也没凑够。
        // 正是字符串匹配彻底失效的场景，也是 LLM 语义理解最有价值的地方。
        // 模型只返回 tableIndex，取值仍由 filterTable 按列名精确定位，
        // 所以不会引入「模型编造数值」的风险。

        // ---- 值不值得问：没有任何候选表沾到「主特征词」，就别浪费这 8 秒 ----
        //
        // 实测场景：源文档里根本没有「煤岩破碎指数表」（它是要在系统里算出来的），
        // 但 crushIndexTable 的 headerHints=[煤岩破碎指数,孔密,射孔枪]，
        // 字符串匹配全灭 → 走判断层 → 等 8 秒超时 → 什么也没得到。
        // 这类「源文档本来就没有」的字段，问模型也是白问：
        // 表里没有一张是它认的，模型只能硬凑一张，凑出来反而更危险。
        //
        // 判据用**首特征词**而不是任意一个词，和上面 weak 分支同一口径：
        //   首特征词 = 这张表的主标识（如「煤岩破碎指数」「分段」）。
        // 像「孔密」「射孔枪」属于辅助列，别的表也有，沾到它们不算「这类表存在」。
        //
        // 反例（必须放行）：压裂地质设计的表叫【分段|序号|MD…】，
        // 主特征词「分段」沾到了 → 说明这类表存在 → 值得问模型。
        if (headerHints.isEmpty()) return null;
        String mainHint = headerHints.get(0);
        if (mainHint == null || mainHint.isEmpty()) return null;
        boolean anyTouched = false;
        for (SourceDocumentOutlineService.Block t : outline.tables()) {
            if (norm(t.text).contains(norm(mainHint))) {
                anyTouched = true;
                break;
            }
        }
        if (!anyTouched) {
            log.debug("无任何候选表含主特征词「{}」，跳过判断层: field={} 候选表数={}",
                    mainHint, fieldKey, outline.tables().size());
            return null;
        }

        log.debug("表格定位走到大模型兜底: field={} well={} hints={} headerHints={}",
                fieldKey, wellName, hints, headerHints);
        return pickTableByLlm(outline, hints, headerHints, loc, wellName, fieldKey);
    }

    /**
     * 表格定位。
     *
     * <p>同一章可能连续排列多张同类表（如「表5 郑58-5B-3平1井压裂点参数表」与
     * 「表6 郑58-5B-3平2井压裂点参数表」），因此不能命中第一张就返回，
     * 而要收集全部候选后按井名优选：表题命中 {@code wellName} 的那张优先。
     */
    private SourceDocumentOutlineService.Block pickTable(
            SourceDocumentOutlineService.Outline outline, List<String> hints, String wellName) {
        List<SourceDocumentOutlineService.Block> tables = outline.tables();
        if (tables.isEmpty()) return null;
        String well = wellName == null ? "" : norm(wellName);

        // 1) 表题（表前一段文字）匹配：收集候选，命中井名者优先
        Map<SourceDocumentOutlineService.Block, String> byCaption = new LinkedHashMap<>();
        for (String hint : hints) {
            if (hint == null || hint.isEmpty()) continue;
            for (int i = 0; i < outline.blocks.size(); i++) {
                SourceDocumentOutlineService.Block b = outline.blocks.get(i);
                if (b.type != SourceDocumentOutlineService.BlockType.TABLE) continue;
                String prev = prevParagraphText(outline, i);
                if (prev != null && prev.contains(hint) && !byCaption.containsKey(b)) {
                    byCaption.put(b, prev);
                }
            }
        }
        if (!byCaption.isEmpty()) {
            if (!well.isEmpty()) {
                for (Map.Entry<SourceDocumentOutlineService.Block, String> e : byCaption.entrySet()) {
                    if (norm(e.getValue()).contains(well)) return e.getKey();
                }
                log.debug("表题候选无法匹配井名: hints={} well={} 候选={}", hints, well,
                        byCaption.values());
            }
            SourceDocumentOutlineService.Block first = byCaption.keySet().iterator().next();
            log.debug("回退第一张表题: hints={} well={} 表题={}", hints, well,
                    byCaption.get(first));
            return first;
        }
        // 2) 再按表头文字匹配
        for (String hint : hints) {
            if (hint == null || hint.isEmpty()) continue;
            for (SourceDocumentOutlineService.Block t : tables) {
                if (t.text.contains(hint)) return t;
            }
        }
        // 3) 都没命中 → 返回 null（调用方记为低置信）
        return null;
    }

    /**
     * 让大模型判断表格归属，成功时返回命中的表，否则 null。
     *
     * <p>与 {@link #pickTable} 的分工：本方法只管「挑哪张表」，
     * 不碰单元格取值 —— 取值仍由 {@code filterTable} 按列名精确定位。
     *
     * @param hints       规格里声明的表题线索（参考，非硬约束）
     * @param headerHints 规格里声明的表头特征词（帮模型理解「这张表长什么样」）
     * @param loc         原始 locate 节点，取 valueLabel 等补充语义
     */
    private SourceDocumentOutlineService.Block pickTableByLlm(
            SourceDocumentOutlineService.Outline outline, List<String> hints,
            List<String> headerHints, JsonNode loc, String wellName, String fieldKey) {
        if (tableLocateJudge == null) return null;
        try {
            StringBuilder label = new StringBuilder();
            if (headerHints != null && !headerHints.isEmpty()) {
                label.append("表头应包含：").append(String.join("、", headerHints));
            }
            if (loc != null) {
                String valueLabel = loc.path("valueLabel").asText("");
                if (!valueLabel.isEmpty()) {
                    label.append(label.length() > 0 ? "；" : "").append("需要取的值：").append(valueLabel);
                }
                String headingPattern = loc.path("headingPattern").asText("");
                if (!headingPattern.isEmpty()) {
                    label.append(label.length() > 0 ? "；" : "").append("所在小标题：").append(headingPattern);
                }
            }
            TableLocateJudge.LocateResult r =
                    tableLocateJudge.judge(outline, fieldKey == null ? "" : fieldKey,
                            label.toString(), hints, wellName);
            if (!r.hit()) return null;
            SourceDocumentOutlineService.Block t = outline.tables().get(r.tableIndex);
            log.info("表格经大模型定位: field={} hints={} well={} → 表题={} 置信={} 理由={}",
                    fieldKey, hints, wellName, r.caption, r.confidence, r.reason);
            return t;
        } catch (Exception e) {
            log.debug("表格大模型定位异常，回落 null: {}", e.getMessage());
            return null;
        }
    }

    /** 取表格前面的表题段（「表5 郑58-5B-3平1井压裂点参数表」），找不到返回 null。 */
    private static String captionOf(SourceDocumentOutlineService.Outline outline,
                                    SourceDocumentOutlineService.Block table) {
        int idx = outline.blocks.indexOf(table);
        return idx < 0 ? null : prevParagraphText(outline, idx);
    }

    private static String prevParagraphText(SourceDocumentOutlineService.Outline outline, int idx) {
        for (int i = idx - 1; i >= 0 && i >= idx - 3; i--) {
            SourceDocumentOutlineService.Block b = outline.blocks.get(i);
            if (b.type == SourceDocumentOutlineService.BlockType.PARAGRAPH && !b.text.isEmpty()) {
                return b.text;
            }
        }
        return null;
    }

    /**
     * 判断一行数据是否与表头行内容相同（用于剥掉 allRows 里重复的表头行）。
     *
     * <p>只比较前 {@code headers.size()} 个单元格，忽略空单元格与空白差异 ——
     * 源文档的表头行常带合并单元格，尾部的空 <td> 不应影响判定。
     */
    private static boolean sameAsHeaders(List<String> row, List<String> headers) {
        if (row == null || headers == null || headers.isEmpty()) return false;
        int n = Math.min(row.size(), headers.size());
        if (n == 0) return false;
        for (int i = 0; i < n; i++) {
            if (!labelEq(row.get(i), headers.get(i))) return false;
        }
        return true;
    }

    private static boolean labelEq(String a, String b) {
        return norm(a).equals(norm(b));
    }

    /** 对 {@code service.pump} 包开放：泵注程序页复用它做「按井号筛选」，与报告抽取同一套防串井规则。 */
    public TableValue filterTable(SourceDocumentOutlineService.Block table, String matchColumn,
                                  String wellName, boolean rowLayoutForce) {
        if (wellName == null || wellName.trim().isEmpty()) return null;

        // 形态 A：表头含井名列
        int wellCol = findColumn(table.headers, matchColumn);
        if (wellCol >= 0) {
            TableValue tv = new TableValue();
            tv.headers = new ArrayList<>(table.headers);
            String lastWell = "";
            boolean hitAny = false;
            // 记录表里实际出现过的井号（用于「没命中」时给出可核实的线索）
            List<String> presentWells = new ArrayList<>();
            for (List<String> row : table.rows) {
                String cell = wellCol < row.size() ? row.get(wellCol) : "";
                boolean match = sameWell(cell, wellName);
                if (match) {
                    hitAny = true;
                    lastWell = norm(cell);
                    tv.rows.add(new ArrayList<>(row));
                } else if (hitAny && (cell == null || cell.trim().isEmpty()) && !lastWell.isEmpty()) {
                    // 同井续行（井号留空）
                    tv.rows.add(new ArrayList<>(row));
                } else if (hitAny && !match) {
                    // 已经命中过、又遇到别的井 → 本井的数据段结束
                    break;
                } else if (!hitAny && cell != null && !cell.trim().isEmpty()
                        && !presentWells.contains(cell.trim())) {
                    presentWells.add(cell.trim());
                }
            }
            if (hitAny) return tv;

            // ── 走到这里：表头明确有「井号/井名」列，但一行都没命中目标井 ──
            // 这**不等于**「这张表不用筛」。真实地质设计里出现过「表1/表2 用安13-5-*，
            // 表3/表4 却是安13-16-*」的串井文档；若静默整表带出，邻井的生产动态
            // （累产气/累产水）就会被当成目标井数据写进设计书，后果比留空严重得多。
            // 因此这里返回空表 + 原因，由 fillTable 决定是留空还是提示（B 版：留空）。
            TableValue miss = new TableValue();
            miss.headers = new ArrayList<>(table.headers);
            miss.title = table.text;
            miss.wellMissReason = "源表「" + shorten(table.text, 30) + "」按「井名」分行，"
                    + "但其中没有「" + wellName + "」的记录"
                    + (presentWells.isEmpty() ? ""
                       : "（表中现有：" + String.join("、", presentWells.subList(0, Math.min(6, presentWells.size())))
                         + (presentWells.size() > 6 ? " 等" : "") + "）");
            return miss;
        }

        // 形态 B：转置布局 —— 某一行是井号（含目标井），首列是标签
        for (int r = 0; r < table.rows.size(); r++) {
            List<String> row = table.rows.get(r);
            int col = -1;
            for (int c = 1; c < row.size(); c++) {
                if (sameWell(row.get(c), wellName)) {
                    col = c;
                    break;
                }
            }
            if (col < 0) continue;
            TableValue tv = new TableValue();
            tv.headers = new ArrayList<>();
            // 转置表的「第一行」不是表头而是第一条数据，所以首列统一叫「项目」
            tv.headers.add("项目");
            String wellHeader = row.get(col);
            tv.headers.add(wellHeader == null || wellHeader.trim().isEmpty() ? wellName : wellHeader.trim());

            // 井组公共项列：地理位置/构造位置/井别/目的层这类行各井取值相同，
            // 取第一个「像井号」的列作为公共值来源，避免只留目标井时把公共项整行丢掉。
            int commonCol = -1;
            for (int c = 1; c < row.size(); c++) {
                if (c == col) continue;
                if (looksLikeWellName(row.get(c))) { commonCol = c; break; }
            }
            boolean withCommon = commonCol >= 0 && commonCol != col;
            if (withCommon) {
                // 第三列只放「各井取值相同」的行（地理位置/井别/目的层…），
                // 用邻井井号当表头会让人误以为这一列是邻井专有数据，统一叫「井组公共」。
                tv.headers.add("井组公共");
            }

            // 组装数据行：转置表必须用 allRows（含第一行），否则「地理位置/构造位置/井别/目的层」会丢
            List<List<String>> allRows = (table.allRows != null && !table.allRows.isEmpty())
                    ? table.allRows : table.rows;

            for (List<String> rr : allRows) {
                if (rr.isEmpty()) continue;
                String label = rr.get(0);
                if (label == null || label.trim().isEmpty()) continue;
                // 合并单元格行（如「地理位置」「构造位置」「井别」「目的层」横跨两井列）：
                // POI 只给出 2 个单元格，但这一行对所有井取值相同，可以作为井组公共项原样带出。
                if (rr.size() <= col) {
                    String only = rr.size() > 1 ? rr.get(rr.size() - 1) : "";
                    if (only == null || only.trim().isEmpty()) continue;
                    List<String> out = new ArrayList<>();
                    out.add(label.trim());
                    out.add(only.trim());
                    if (withCommon) out.add(only.trim());
                    tv.rows.add(out);
                    continue;
                }
                String val = rr.get(col);
                if (val == null) val = "";
                String cv = withCommon && commonCol < rr.size() ? rr.get(commonCol) : "";
                // 目标井列与公共列相同的，才在第三列展示（代表井组公共项）
                boolean same = withCommon && cv != null && !cv.trim().isEmpty()
                        && norm(cv).equals(norm(val));
                if (val.trim().isEmpty() && !same) continue;
                List<String> out = new ArrayList<>();
                out.add(label.trim());
                out.add(val.trim());
                if (withCommon) out.add(same ? cv.trim() : "");
                tv.rows.add(out);
            }
            // 没有任何公共项时，去掉第三列
            if (withCommon) {
                boolean anyCommon = false;
                for (List<String> rr : tv.rows) {
                    if (rr.size() > 2 && !rr.get(2).isEmpty()) { anyCommon = true; break; }
                }
                if (!anyCommon) {
                    for (List<String> rr : tv.rows) {
                        while (rr.size() > 2) rr.remove(rr.size() - 1);
                    }
                    tv.headers = tv.headers.subList(0, 2);
                }
            }
            return tv.isEmpty() ? null : tv;
        }
        return null;
    }

    /** 对 {@code service.pump} 包开放：泵注程序页定位「分段」列要用同一套「|」多候选匹配规则。 */
    public int findColumn(List<String> headers, String pattern) {
        if (pattern == null || pattern.isEmpty()) return -1;
        String[] parts = pattern.split("\\|");
        for (int i = 0; i < headers.size(); i++) {
            String h = norm(headers.get(i)).replace(" ", "");
            for (String p : parts) {
                if (h.contains(norm(p).replace(" ", ""))) return i;
            }
        }
        return -1;
    }

    private int findValueColumn(List<String> headers, String label) {
        String key = norm(label);
        for (int i = 0; i < headers.size(); i++) {
            if (norm(headers.get(i)).contains(key)) return i;
        }
        return -1;
    }

    /**
     * 转置布局下定位「目标井」所在的列。
     *
     * <p>只在「井名/井号」那一行里找，避免把「开钻日期 2025.2.12」「套管下深 2124.19」这类
     * 数字单元格误判成井号；同时要求列号 &gt;= 1（第 0 列是行标签）。
     */
    private int findWellColumn(SourceDocumentOutlineService.Block table, String wellName) {
        int wellRow = indexOfLabel(table.rows, "井名|井名|井号|井 名|井 号");
        if (wellRow >= 0) {
            int best = -1;
            List<String> row = table.rows.get(wellRow);
            for (int c = 1; c < row.size(); c++) {
                if (sameWell(row.get(c), wellName)) {
                    // 精确相等优先；包含式匹配只作后备
                    if (norm(row.get(c)).equals(norm(wellName))) return c;
                    if (best < 0) best = c;
                }
            }
            if (best >= 0) return best;
        }
        // 退路：全表扫描，但只认「像井号」的单元格（同时含中文与数字）
        for (List<String> row : table.rows) {
            for (int c = 1; c < row.size(); c++) {
                String v = row.get(c);
                if (v == null || !looksLikeWellName(v)) continue;
                if (sameWell(v, wellName)) return c;
            }
        }
        return -1;
    }

    /** 单元格是否像井号：中文 + 数字，且长度 5~20 */
    private static boolean looksLikeWellName(String s) {
        if (s == null) return false;
        String t = norm(s);
        if (t.length() < 5 || t.length() > 20) return false;
        return t.matches(".*[\\u4e00-\\u9fa5].*") && t.matches(".*[0-9].*");
    }

    /**
     * 在表格首列找「行标签」所在行。
     *
     * @param pipePattern 用 {@code |} 分隔的多个候选标签，任一命中即可（如「井名|井号」）
     */
    private int indexOfLabel(List<List<String>> rows, String pipePattern) {
        String[] keys = pipePattern.split("\\|");
        for (int i = 0; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.isEmpty()) continue;
            String first = norm(row.get(0));
            for (String k : keys) {
                String key = norm(k);
                if (!key.isEmpty() && first.contains(key)) return i;
            }
        }
        return -1;
    }

    private int findWellRow(SourceDocumentOutlineService.Block table, String matchColumn, String wellName) {
        int col = findColumn(table.headers, matchColumn);
        if (col < 0) return -1;
        for (int i = 0; i < table.rows.size(); i++) {
            List<String> row = table.rows.get(i);
            if (col < row.size() && sameWell(row.get(col), wellName)) return i;
        }
        return -1;
    }

    /** 兜底：在每个单元格附近找「标签值」，取标签右侧/下一格 */
    private String scanLabelNeighbor(SourceDocumentOutlineService.Block table, String label) {
        String key = norm(label);
        for (int r = 0; r < table.rows.size(); r++) {
            List<String> row = table.rows.get(r);
            for (int c = 0; c < row.size(); c++) {
                String cell = norm(row.get(c));
                if (!cell.contains(key)) continue;
                // 同行右侧
                for (int k = c + 1; k < row.size(); k++) {
                    String v = row.get(k);
                    if (v != null && !v.trim().isEmpty()) return v;
                }
                // 同列下方
                for (int rr = r + 1; rr < table.rows.size(); rr++) {
                    List<String> nrow = table.rows.get(rr);
                    if (c < nrow.size() && nrow.get(c) != null && !nrow.get(c).trim().isEmpty()) {
                        return nrow.get(c);
                    }
                }
            }
        }
        return null;
    }

    /* ------------------------------------------------------------
     *  章节定位
     * ------------------------------------------------------------ */

    /**
     * 按标题定位章节（支持 {@code |} 分隔的多候选）。
     *
     * <p>匹配优先级（越靠前越精确）：
     * <ol>
     *   <li>标题（去标点）与 pattern 完全相等；</li>
     *   <li>标题以 pattern 开头；</li>
     *   <li>标题包含 pattern —— 此时取**标题最短、层级最深**的那个；</li>
     *   <li><b>反向包含</b>：pattern 包含标题 —— 应对「spec 写长标题、源文档写短标题」；</li>
     *   <li><b>关键词覆盖率</b>：两者最长公共子串占标题的比例 ≥ {@value #FUZZY_MIN_RATIO}。</li>
     * </ol>
     *
     * <p>为什么需要「最短」：源文档里「历史措施」既是一级标题
     * 「5、设计思路及历史措施、本次改造的目的、改造依据、效果预测、压裂工艺建议」的一部分，
     * 又是二级标题「1）历史措施：」的全部。若单纯用 {@code contains} 顺序匹配，
     * 会先命中一级大章，把整章内容都塞进「历史措施情况」这一小节。
     *
     * <p>为什么要多候选 + 反向包含 + 模糊：源文档标题是**人工改写的自然语言**，
     * 同一份模板在不同井组会把「依据」写成「改造依据」、把「历史措施及…」
     * 写成「设计思路及历史措施、…」。曾经把 27 字的整串标题当 pattern，
     * 结果源文档多了「设计思路」「改造」两个词，正向 {@code contains} 全部失配
     * →「1、压裂目的」「2、设计依据」整章判空，且**日志里只有一句「未找到章节」，看着像源文档缺内容**。
     * 因此这里把 pattern 当「候选提示」而不是「精确键」。
     */
    private SourceDocumentOutlineService.Chapter findChapter(
            SourceDocumentOutlineService.Outline outline, String pattern) {
        if (pattern == null || pattern.isEmpty()) return null;
        if (outline == null || outline.chapters == null || outline.chapters.isEmpty()) return null;
        // 支持 "设计思路|历史措施及本次改造的目的" 这种多候选，按书写顺序逐个尝试，先命中先用
        for (String raw : pattern.split("\\|")) {
            if (raw == null) continue;
            String one = raw.trim();
            if (one.isEmpty()) continue;
            SourceDocumentOutlineService.Chapter hit = findChapterOne(outline, one);
            if (hit != null) return hit;
        }
        return null;
    }

    /** 最长公共子串占标题长度的最低比例：低于此值宁可不命中，也不要乱塞一章内容 */
    private static final double FUZZY_MIN_RATIO = 0.75;

    private SourceDocumentOutlineService.Chapter findChapterOne(
            SourceDocumentOutlineService.Outline outline, String pattern) {
        String key = norm(pattern);
        String looseKey = loose(key);
        if (looseKey.isEmpty()) return null;

        SourceDocumentOutlineService.Chapter exact = null;
        SourceDocumentOutlineService.Chapter prefix = null;
        SourceDocumentOutlineService.Chapter contains = null;
        SourceDocumentOutlineService.Chapter reverse = null;
        SourceDocumentOutlineService.Chapter fuzzy = null;
        double fuzzyRatio = 0;

        for (SourceDocumentOutlineService.Chapter c : outline.chapters) {
            String t = norm(c.title);
            if (t.isEmpty()) continue;
            String lt = loose(t);
            if (lt.isEmpty()) continue;
            int len = lt.length();

            if (lt.equals(looseKey)) {
                if (exact == null || c.level > exact.level) exact = c;
            } else if (lt.startsWith(looseKey)) {
                if (prefix == null || len < loose(norm(prefix.title)).length()) prefix = c;
            } else if (lt.contains(looseKey)) {
                if (contains == null || len < loose(norm(contains.title)).length()) contains = c;
            } else if (looseKey.contains(lt) && len * 2 >= looseKey.length()) {
                // 反向包含：spec 的长标题里含源文档的短标题，取被包含得最长的那个标题。
                // ⚠️ 必须要求「标题不短于 pattern 的一半」，否则 4 字的「历史措施：」
                //    也会满足反向包含，把整章内容塞进一个小节 —— 比不命中更糟（静默错位）。
                if (reverse == null || len > loose(norm(reverse.title)).length()) reverse = c;
            } else {
                // 关键词覆盖率：源文档改了措辞（多/少「设计思路」「改造」等词）时兜底
                double ratio = titleSimilarity(lt, looseKey);
                if (ratio >= FUZZY_MIN_RATIO && ratio > fuzzyRatio) {
                    fuzzyRatio = ratio;
                    fuzzy = c;
                }
            }
        }
        if (exact != null) return exact;
        if (prefix != null) return prefix;
        if (contains != null) return contains;
        if (reverse != null) return reverse;
        return fuzzy;
    }

    /**
     * 标题与 pattern 的相似度：**最长公共子串 ÷ 两者较长者的长度**。
     *
     * <p>⚠️ 分母必须取 {@code max}，不能取标题自身长度。取自身长度时，
     * 4 字的「历史措施：」被 24 字的长标题完整包含，会算出 4/4 = 1.0 的满分，
     * 把「压裂目的」整章内容塞进一个小节 —— 这是比不命中更难查的静默错位。
     * 取 {@code max} 后同样的比较得 4/24 ≈ 0.17，会被正确拒绝。
     */
    private static double titleSimilarity(String titleLoose, String keyLoose) {
        int longest = Math.max(titleLoose.length(), keyLoose.length());
        if (longest == 0) return 0;
        return longestCommonSubstring(titleLoose, keyLoose) / (double) longest;
    }

    /** 两个字符串的最长公共子串长度（章节标题都很短，O(n*m) 足够） */
    private static int longestCommonSubstring(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        int[] prev = new int[b.length() + 1];
        int best = 0;
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            for (int j = 1; j <= b.length(); j++) {
                if (a.charAt(i - 1) == b.charAt(j - 1)) {
                    cur[j] = prev[j - 1] + 1;
                    if (cur[j] > best) best = cur[j];
                }
            }
            prev = cur;
        }
        return best;
    }

    /** 去掉标点后再比较（「历史措施及…」vs「历史措施」） */
    private static String loose(String s) {
        return s.replace("、", "").replace("，", "").replace(",", "")
                .replace("。", "").replace("；", "").replace(";", "")
                .replace("：", "").replace(":", "").replace(" ", "");
    }

    private SourceDocumentOutlineService.Chapter findChildChapter(
            SourceDocumentOutlineService.Outline outline,
            SourceDocumentOutlineService.Chapter parent, String pattern) {
        if (pattern == null || pattern.isEmpty()) return null;
        for (String raw : pattern.split("\\|")) {
            if (raw == null) continue;
            String one = raw.trim();
            if (one.isEmpty()) continue;
            SourceDocumentOutlineService.Chapter hit = findChildChapterOne(outline, parent, one);
            if (hit != null) return hit;
        }
        return null;
    }

    private SourceDocumentOutlineService.Chapter findChildChapterOne(
            SourceDocumentOutlineService.Outline outline,
            SourceDocumentOutlineService.Chapter parent, String pattern) {
        String key = loose(norm(pattern));
        if (key.isEmpty()) return null;
        // 1) 直接子章节，取标题最短（最贴合）
        SourceDocumentOutlineService.Chapter hit = null;
        for (SourceDocumentOutlineService.Chapter c : outline.chapters) {
            if (c.index <= parent.index) continue;
            if (c.parent != parent.index) continue;
            if (titleMatches(norm(c.title), key)) {
                if (hit == null || loose(norm(c.title)).length() < loose(norm(hit.title)).length()) hit = c;
            }
        }
        if (hit != null) return hit;
        // 2) 放宽：父章节块范围内任意层级
        for (SourceDocumentOutlineService.Chapter c : outline.chapters) {
            if (c.index <= parent.index) continue;
            if (c.startBlock >= parent.endBlock) break;
            if (titleMatches(norm(c.title), key)) {
                if (hit == null || loose(norm(c.title)).length() < loose(norm(hit.title)).length()) hit = c;
            }
        }
        return hit;
    }

    /**
     * 子标题匹配：正向包含 / 反向包含 / 关键词覆盖率三者之一。
     *
     * <p>「改造目的」vs「2）改造目的：」靠正向包含即可；但源文档若写成
     * 「改造目的及依据」就要靠反向包含。{@code key} 必须已是 {@code loose()} 处理过的形式。
     */
    private static boolean titleMatches(String title, String looseKey) {
        String lt = loose(title);
        if (lt.isEmpty()) return false;
        if (lt.equals(looseKey) || lt.startsWith(looseKey) || lt.contains(looseKey)) return true;
        // 反向包含同样要求「标题不短于 pattern 的一半」，理由见 findChapterOne
        if (looseKey.contains(lt) && lt.length() * 2 >= looseKey.length()) return true;
        return titleSimilarity(lt, looseKey) >= FUZZY_MIN_RATIO;
    }

    private SourceDocumentOutlineService.Block findImageByCaption(
            SourceDocumentOutlineService.Outline outline, String pattern, String wellName) {
        if (pattern == null || pattern.isEmpty()) return null;
        Pattern p;
        try {
            p = Pattern.compile(pattern);
        } catch (Exception e) {
            p = Pattern.compile(Pattern.quote(pattern));
        }
        // ⚠️ 图片块被插在「所在段落文本块」之前，所以「上一段文本」是前一段、并会整体错位一张。
        // 匹配顺序：图片所在段落自身文本（图题与图片同段）→ 上一段文本 → 下一段文本。
        for (int i = 0; i < outline.blocks.size(); i++) {
            SourceDocumentOutlineService.Block b = outline.blocks.get(i);
            if (b.type != SourceDocumentOutlineService.BlockType.IMAGE) continue;
            if (b.imageCaption != null && p.matcher(b.imageCaption).find()) return b;
        }
        for (int i = 0; i < outline.blocks.size(); i++) {
            SourceDocumentOutlineService.Block b = outline.blocks.get(i);
            if (b.type != SourceDocumentOutlineService.BlockType.IMAGE) continue;
            if (b.imageContext != null && p.matcher(b.imageContext).find()) return b;
        }
        for (int i = 0; i < outline.blocks.size(); i++) {
            SourceDocumentOutlineService.Block b = outline.blocks.get(i);
            if (b.type != SourceDocumentOutlineService.BlockType.IMAGE) continue;
            String after = nextParagraphText(outline, i);
            if (after != null && p.matcher(after).find()) return b;
        }
        return null;
    }

    private static String nextParagraphText(SourceDocumentOutlineService.Outline outline, int idx) {
        for (int i = idx + 1; i < outline.blocks.size() && i <= idx + 3; i++) {
            SourceDocumentOutlineService.Block b = outline.blocks.get(i);
            if (b.type == SourceDocumentOutlineService.BlockType.PARAGRAPH && !b.text.isEmpty()) {
                return b.text;
            }
        }
        return null;
    }

    /* ------------------------------------------------------------
     *  块 → HTML
     * ------------------------------------------------------------ */

    /**
     * 是否为「真正的章节标题」——用于在章节内容拼 HTML 时跳过下级标题。
     *
     * <p>判据：短（≤ 40 字）、不以句号结尾、且带编号（5、/ 1）/ （1）/ 第五章）。
     * 「无」「有」这类单字正文虽然也被标记成 heading，但这里会返回 false，
     * 从而作为正文保留下来。
     */
    private static boolean isRealChapterHeading(SourceDocumentOutlineService.Block b) {
        String t = b.text == null ? "" : b.text.trim();
        if (t.isEmpty() || t.length() > 40) return false;
        if (t.matches("^[无有/／—\\-－].{0,3}$")) return false;
        return t.matches("^(第[一二三四五六七八九十]+章|[（(][0-9一二三四五六七八九十]{1,3}[）)])"
                + "|^[0-9]{1,2}(\\.[0-9]{1,2}){0,2}\\s*[、.．)）\\s]"
                + "|^[一二三四五六七八九十]{1,3}\\s*[、.．].*");
    }

    private String blocksToHtml(List<SourceDocumentOutlineService.Block> blocks, List<String> tableHints,
                                boolean withImage) {
        StringBuilder sb = new StringBuilder();
        for (SourceDocumentOutlineService.Block b : blocks) {
            switch (b.type) {
                case PARAGRAPH:
                    // 跳过的只是「下级章节标题」，不是所有被判为 heading 的短句
                    // （源文档里「无」这种单字正文，因为短+加粗会被误判成 heading）
                    if (!b.heading || !isRealChapterHeading(b)) {
                        if (b.text != null && !b.text.trim().isEmpty()) {
                            sb.append("<p>").append(esc(b.text)).append("</p>");
                        }
                    }
                    break;
                case TABLE: {
                    TableValue tv = new TableValue();
                    tv.headers = b.headers;
                    tv.rows = b.rows;
                    sb.append(tv.toHtml());
                    break;
                }
                case IMAGE:
                    /*
                     * 正文里的配图。
                     *
                     * 🔴 旧实现只输出图题文字 `imageContext`，并注释「导出时由 reanchorImages
                     * 按上下文挂载」—— 但那只对 reanchorImages 能看到的 <img> 有意义，
                     * 而这里根本没产出 <img>。结果就是「设计依据」这类靠 SOURCE_SECTION
                     * 整段取内容的章节，**图全丢了，只剩一行图题**。
                     *
                     * 现在直接内联 base64，和附图 1~4、破碎指数图走同一条通道：
                     * 抽取后 HTML 里就有图 → 导出时 WordExportService 统一转 Word 图片，
                     * 不依赖「后面某一步会来补图」这种跨模块口头约定。
                     *
                     * withImage=false（预览/单测）时不带字节，避免几 MB 的 base64 撑爆响应，
                     * 此时保留图题文字，至少不丢信息。
                     */
                    if (withImage && b.imageBytes != null && b.imageBytes.length > 0) {
                        String mime = (b.contentType == null || b.contentType.trim().isEmpty())
                                ? "image/png" : b.contentType.trim();
                        String b64 = java.util.Base64.getEncoder().encodeToString(b.imageBytes);
                        // 宽度按正文可用宽度（约 15.5cm）截断，超宽等比缩放才不会在 Word 里被裁掉右半边
                        String w = b.widthCm > 0 ? fmtNum(Math.min(b.widthCm, 15.5)) : "15.5";
                        sb.append("<p style=\"text-align:center\"><img src=\"data:")
                                .append(mime).append(";base64,").append(b64)
                                .append("\" style=\"width:").append(w).append("cm\" /></p>");
                        // 图题单独成段（图在题上，符合国内设计文件排法）
                        if (b.imageCaption != null && !b.imageCaption.trim().isEmpty()) {
                            sb.append("<p style=\"text-align:center\">").append(esc(b.imageCaption.trim())).append("</p>");
                        }
                    } else if (b.imageContext != null && !b.imageContext.isEmpty()) {
                        sb.append("<p>").append(esc(b.imageContext)).append("</p>");
                    }
                    break;
                default:
            }
        }
        return sb.toString();
    }

    /* ------------------------------------------------------------
     *  工具
     * ------------------------------------------------------------ */

    /** 井号归一：去空白、全角转半角、去大小写、去 _ - 差异 */
    public static String norm(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '\u3000' || c == ' ' || c == '\t' || c == '\n' || c == '\r') continue;
            if (c >= 0xFF01 && c <= 0xFF5E) {
                c = (char) (c - 0xFEE0);
            }
            sb.append(c);
        }
        return sb.toString().toLowerCase();
    }

    /** 井号比较：容忍「郑58-5B」与「郑58-5B-3平2」的层级关系 */
    public static boolean sameWell(String cell, String wellName) {
        String a = norm(cell);
        String b = norm(wellName);
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        // ⚠️ 不能用「长度差 ≤ 6 的包含关系」：`郑58-5B-3平2` 与 `郑58-5B-3平1` 只差 1 个字符，
        // 会被误判成同一口井，导致取到隔壁井的数据。
        // 这里只允许「完整井号 + 井/井名/井口 等后缀」这种确定情况。
        String[] suffixes = {"井", "井名", "井口", "井位"};
        for (String s : suffixes) {
            if (a.equals(b + s) || b.equals(a + s)) return true;
        }
        return false;
    }

    /**
     * 表题里是否点了「别的井」的名字。
     *
     * <p>场景：地质设计「改造层段」下并排放着 表4/表5/表6 三张结构完全相同的分段射孔表，
     * 分别对应井组里的 平1/平2/平3。表里没有井号列可筛（每张表都是单井表），
     * 选错表 → 报告里印上邻井 25 行射孔段，而且表头一模一样，肉眼看不出来。
     *
     * <p>判据：表题形如「表5 安13-5 -3平2井压裂点参数表」。先抽出题里的
     * {@code 安13-5 -3平2} 这类井号 token（去空格后比对，源文档里
     * {@code 安13-5 -3平2} 与 {@code 安13-5-3平2} 混写），只要有一个 token
     * 既像井号又不等于本井 → 判定这张表不是本井的。
     *
     * <p>返回 false 表示「没提到别的井」（含：表题里根本没写井号）。
     * 表题里同时出现本井与邻井时，只要本井命中就认为可用（本井优先）。
     */
    private static boolean captionNamesOtherWell(String caption, String wellName) {
        String cap = norm(caption);
        String well = norm(wellName);
        if (cap.isEmpty()) return false;
        // 兜底：构造写法里井号后面常跟「井」「压裂点」「参数表」
        if (!well.isEmpty() && cap.contains(well)) return false;

        // 井号 token：字母/数字/汉字混合，含「-」或「平」特征，长度 4~18
        Matcher m = Pattern.compile("[\\u4e00-\\u9fa5A-Za-z0-9]{2,}-[A-Za-z0-9\\-]{1,12}").matcher(cap);
        while (m.find()) {
            String token = m.group();
            // 排除「表5」「图2」这类误命中：要求至少含一个汉字或字母
            if (!token.matches(".*[\\u4e00-\\u9fa5A-Za-z].*")) continue;
            // 排除明显不是井号的（如「60MPa」「Q/SY」）
            if (token.matches("^[0-9/]+-.*")) continue;
            return true;
        }
        return false;
    }

    private static Double parseNumber(String s) {
        if (s == null) return null;
        String t = s.replace(",", "").replace("，", "").trim();
        Matcher m = Pattern.compile("-?[0-9]+(\\.[0-9]+)?").matcher(t);
        if (m.find()) {
            try {
                return Double.valueOf(m.group());
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static Double toDouble(ExtractResult r) {
        if (r == null || !r.found || r.value == null) return null;
        if (r.value instanceof Double) return (Double) r.value;
        return parseNumber(String.valueOf(r.value));
    }

    public static String fmt(double d) {
        if (Math.abs(d - Math.rint(d)) < 1e-9) {
            return String.valueOf((long) Math.rint(d));
        }
        return String.valueOf(Math.round(d * 10) / 10.0);
    }

    private static List<String> strList(JsonNode loc, String field) {
        List<String> out = new ArrayList<>();
        JsonNode n = loc == null ? null : loc.get(field);
        if (n != null && n.isArray()) {
            for (JsonNode x : n) out.add(x.asText());
        }
        return out;
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
