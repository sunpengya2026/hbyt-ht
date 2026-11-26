package com.scyy.report.engine.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scyy.report.engine.model.DocTemplate;
import com.scyy.report.engine.model.ExportWordRequest;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.openxml4j.opc.PackagePartName;
import org.apache.poi.openxml4j.opc.PackageRelationship;
import org.apache.poi.openxml4j.opc.PackagingURIHelper;
import org.apache.poi.openxml4j.opc.TargetMode;
import org.apache.poi.util.Units;
import org.apache.poi.xwpf.model.XWPFHeaderFooterPolicy;
import org.apache.poi.xwpf.usermodel.BreakType;
import org.apache.poi.xwpf.usermodel.Document;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.LineSpacingRule;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFFooter;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTBody;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTBorder;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTDecimalNumber;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTDocGrid;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTFonts;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTHpsMeasure;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTInd;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageMar;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageSz;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTShd;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTText;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblBorders;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblGrid;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblGridCol;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblWidth;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTVMerge;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STBorder;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STFldCharType;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STOnOff;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STShd;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 把编辑器当前 HTML 内容按「文档格式模板」还原为 docx。
 *
 * <h2>为什么需要模板</h2>
 * 编辑器里只有用户看得见的那部分内容（通常是「一、基础数据」下的几张表）。真实交付的
 * 压裂工程设计书是 11 章、2479 段的完整报告。仅靠解析 HTML 永远补不出缺失的章节，
 * 因此引入 {@link DocTemplateService}：模板负责<b>骨架、字体、封面、页面、页眉页脚</b>，
 * HTML 负责<b>章节内的正文</b>，二者按章节 key 合并。
 *
 * <h2>生成顺序</h2>
 * <ol>
 *   <li>页面设置（A4 11907×16840 twips、页边距 1247/1134、文档网格 linePitch 285）</li>
 *   <li>封面（标题 + 单位 + 签批表）</li>
 *   <li>目录（TOC 域；页码需在 Word 里按 F9 更新）</li>
 *   <li>章节骨架 + 编辑器内容按 key 合并</li>
 *   <li>页眉（{#wellName}井压裂工程设计）+ 页脚（第 X 页 共 Y 页，PAGE/NUMPAGES 域）</li>
 * </ol>
 *
 * <h2>依赖说明</h2>
 * POI 3.16 默认配套的 {@code poi-ooxml-schemas-3.16.jar} 只有 327 个类，<b>缺少</b>
 * {@code CTPageSz / CTPageMar / CTDocGrid} 等顶层类，无法做页面设置。因此 pom 中已排除该
 * 裁剪包并改用完整的 {@code ooxml-schemas-1.4}（794 个类）。这是本类能操作页面/页眉页脚的
 * 前提，改动 pom 前请先读本注释。
 */
@Slf4j
@Service
public class WordExportService {

    /* ============================================================
     *  默认值（模板缺字段时的兜底）
     * ============================================================ */

    /** A4 纵向：11907 × 16840 twips */
    private static final int DEFAULT_PAGE_W = 11907;
    private static final int DEFAULT_PAGE_H = 16840;
    private static final int DEFAULT_MAR_TOP = 1247;
    private static final int DEFAULT_MAR_RIGHT = 1134;
    private static final int DEFAULT_MAR_BOTTOM = 1247;
    private static final int DEFAULT_MAR_LEFT = 1134;
    private static final int DEFAULT_MAR_HEADER = 851;
    private static final int DEFAULT_MAR_FOOTER = 851;
    private static final int DEFAULT_LINE_PITCH = 285;

    /** 正文首行缩进 2 字符 ≈ 480 twips */
    private static final int DEFAULT_FIRST_LINE_INDENT = 480;

    /** 底纹默认值 */
    private static final String DEFAULT_HEADER_SHADING = "F5F7FA";
    private static final String DEFAULT_WELL_ROW_SHADING = "E8F4FF";
    private static final String DEFAULT_TAG_COLOR = "909399";
    private static final String DEFAULT_BORDER_COLOR = "D0D0D0";

    /**
     * 图片最大宽度（pt）——仅在「没有显式尺寸」时作为兜底钳制值。
     *
     * <p>A4 正文宽 ≈ 11907-1134*2 = 9639 twips ≈ 482pt。但压裂工程设计文档里有大量
     * 「附图/签字表」类整页大图，原稿本来就故意超出版心（实测最大 24.92cm ≈ 706pt）。
     * 旧值 450pt 会把这类图统统压到 15.88cm，与预期文档不一致。
     * 现在显式尺寸不再受此值钳制（见 {@link #addPictureToParagraph}），
     * 这里只作为「既无 data-w-cm 也无法读像素」时的默认宽度，取版心宽 482pt。
     */
    private static final double IMAGE_MAX_WIDTH_PT = 482.0;

    /**
     * 显式尺寸的硬上限（pt）。
     * 前端带下来的 data-w-cm 是原稿真实尺寸，应严格照用；只挡明显异常值（>30cm）防跑版。
     */
    private static final double IMAGE_HARD_MAX_WIDTH_PT = 850.0;

    /**
     * 表格可用总宽度（pt）= 版心宽度（A4 宽 11907twips − 左右边距 1134×2 = 9639twips ≈ 482pt）。
     * 用于按内容自适应分配列宽，避免 POI 默认等分导致短列折行。
     */
    private static final double TABLE_MAX_WIDTH_PT = 482.0;

    /** 目录/封面之间是否分页 */
    private static final boolean PAGE_BREAK_AFTER_COVER = true;

    /** 模板占位符正则：{#wellName} */
    private static final java.util.regex.Pattern PLACEHOLDER =
            java.util.regex.Pattern.compile("\\{#([A-Za-z0-9_]+)\\}");

    @Autowired
    private DocTemplateService docTemplateService;

    /**
     * 当前渲染使用的字体表。
     *
     * <p>把字体表做成实例字段而不是层层传参，是为了避免「每个渲染方法都要多带一个
     * 参数」的噪音；代价是本类<b>不是线程安全的</b>，故下方同步块串行化导出。
     */
    private Map<String, FontSpec> activeFonts = new LinkedHashMap<>();

    /**
     * 「源标题 @ 目标模板章节」登记表：语义收集时源小节标题被摘除（内容已投递到模板章节），
     * 若该标题恰好与模板小节同名（如源 h1「基本数据」vs 模板 C1-1「基本数据」），
     * 追加阶段必须把它当作空壳丢弃，否则会多出一行空标题。
     */
    private final java.util.Set<String> SHELL_HEADINGS = new java.util.HashSet<>();

    /**
     * 上一个已输出的「图题/表题」文本（去空白）。用于 {@link #renderStandaloneImage}
     * 与源文档里已有的图题段落去重（图片 alt 常与上方图题同文）。
     */
    private String lastCaptionLabel = null;

    /**
     * 封面左上角图标（base64）。由 {@link #exportHtmlToDocx} 在 synchronized 块内设置，
     * 仅本次导出有效；为 null 时封面不渲染图标。
     */
    private String pendingCoverIcon = null;
    private String pendingCoverIconType = null;
    private double pendingCoverIconW = 2.0;
    private double pendingCoverIconH = 2.4;

    /** 目录预置条目：一级标题不作前缀，二级标题带 {@code §1§} 前缀（仅用于区分层级）。 */
    private List<String> pendingTocEntries = null;

    /**
     * 目录段落缓存：目录要插在<b>封面之后、正文之前</b>，但正文渲染完才知道有哪些章节。
     *
     * <p>这里用「先建段落对象 → 稍后统一插回 body」的做法：POI 的 {@code createParagraph()}
     * 只能追加到末尾（空文档时调用还会抛「document must have a body」），
     * 因此段落先在 {@link #tocBuffer} 里建好，最后用
     * {@code doc.getBodyElements().addAll(idx, list)} 一次性插到封面之后。
     */
    private List<IBodyElement> tocBuffer = null;

    /** 封面渲染结束时 body 的元素个数 —— 目录就插在这个下标之前。 */
    private int coverEndIndex = -1;

    /* ============================================================
     *  对外 API
     * ============================================================ */

    /**
     * 按模板把编辑器 HTML 导出为 docx。
     *
     * @param html         编辑器 contenteditable 的 innerHTML
     * @param fileName     仅用于日志
     * @param templateCode 模板编码；为 null 时取默认模板
     * @param wellName     井名，用于填充 {#wellName} 等占位符
     * @param docTitle     文档标题；为 null 时由模板 cover.title 决定
     */
    public byte[] exportHtmlToDocx(String html, String fileName,
                                   String templateCode, String wellName, String docTitle) throws Exception {
        return exportHtmlToDocx(html, fileName, templateCode, wellName, docTitle, null, null);
    }

    /**
     * 按模板把编辑器 HTML 导出为 docx，并可写入真正的 Word 批注。
     *
     * @param annotations 批注列表；每条按 anchor/section 定位到段落，写成 comments.xml 批注
     */
    public byte[] exportHtmlToDocx(String html, String fileName,
                                   String templateCode, String wellName, String docTitle,
                                   List<ExportWordRequest.AnnotationItem> annotations,
                                   String annotationAuthor) throws Exception {
        return exportHtmlToDocx(html, fileName, templateCode, wellName, docTitle,
                annotations, annotationAuthor, null, null, null, null);
    }

    /**
     * 按模板把编辑器 HTML 导出为 docx，并可写入真正的 Word 批注 + 封面图标。
     *
     * @param annotations 批注列表；每条按 anchor/section 定位到段落，写成 comments.xml 批注
     * @param coverIcon   封面左上角图标（base64，可带 data: 前缀）；null 则封面不渲染图标
     */
    public byte[] exportHtmlToDocx(String html, String fileName,
                                   String templateCode, String wellName, String docTitle,
                                   List<ExportWordRequest.AnnotationItem> annotations,
                                   String annotationAuthor,
                                   String coverIcon, String coverIconContentType,
                                   Double coverIconWidthCm, Double coverIconHeightCm) throws Exception {
        return exportHtmlToDocx(html, fileName, templateCode, wellName, docTitle,
                annotations, annotationAuthor, coverIcon, coverIconContentType,
                coverIconWidthCm, coverIconHeightCm, false);
    }

    /**
     * 同上，额外支持 {@code genericMode}。
     *
     * <p>{@code genericMode = true} 时不套压裂模板封面、不按压裂骨架重排，
     * 正文按 HTML 原样输出（标题/段落/表格/图片），用于导出分析报告等非压裂设计文档。
     */
    public byte[] exportHtmlToDocx(String html, String fileName,
                                   String templateCode, String wellName, String docTitle,
                                   List<ExportWordRequest.AnnotationItem> annotations,
                                   String annotationAuthor,
                                   String coverIcon, String coverIconContentType,
                                   Double coverIconWidthCm, Double coverIconHeightCm,
                                   boolean genericMode) throws Exception {
        // activeFonts / pendingCoverIcon 是实例字段，导出过程必须串行
        synchronized (this) {
            this.pendingCoverIcon = coverIcon;
            this.pendingCoverIconType = coverIconContentType;
            this.pendingCoverIconW = (coverIconWidthCm == null || coverIconWidthCm <= 0) ? 2.0 : coverIconWidthCm;
            this.pendingCoverIconH = (coverIconHeightCm == null || coverIconHeightCm <= 0) ? 2.4 : coverIconHeightCm;
            try {
                if (genericMode) {
                    return doExportGeneric(html, fileName, docTitle);
                }
                return doExport(html, fileName, templateCode, wellName, docTitle, annotations, annotationAuthor);
            } finally {
                this.pendingCoverIcon = null;
                this.pendingCoverIconType = null;
            }
        }
    }

    /**
     * 通用文档导出：不套压裂模板，按 HTML 原样渲染。
     *
     * <p>字体与页面沿用模板的排版标准（正文小四、标题分级），但：
     * <ul>
     *   <li>不渲染模板封面（封面由调用方自己写进 HTML）</li>
     *   <li>不按压裂 31 条骨架重排，HTML 中的 h1/h2/h3/p/table/img 顺序直出</li>
     *   <li>不出目录、不加压裂页眉</li>
     * </ul>
     */
    private byte[] doExportGeneric(String html, String fileName, String docTitle) throws Exception {
        String safeHtml = stripNoise(html == null ? "" : html);
        DocTemplate template;
        try {
            template = docTemplateService.builtinTemplate();
        } catch (Exception e) {
            template = null;
        }
        PageSpec page = template == null ? null : parsePage(template);
        this.activeFonts = template == null ? this.activeFonts : parseFonts(template);

        try (XWPFDocument doc = new XWPFDocument()) {
            if (page != null) {
                applyPageSetup(doc, page);
            }
            HtmlCursor cursor = new HtmlCursor(safeHtml);
            List<HtmlNode> roots = parseNodes(cursor, null);
            renderNodes(doc, roots);
            reanchorImages(doc);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            doc.write(bos);
            log.info("通用文档导出完成: {}, {} 字节", fileName, bos.size());
            return bos.toByteArray();
        }
    }

    private byte[] doExport(String html, String fileName,
                            String templateCode, String wellName, String docTitle) throws Exception {
        return doExport(html, fileName, templateCode, wellName, docTitle, null, null);
    }

    private byte[] doExport(String html, String fileName,
                            String templateCode, String wellName, String docTitle,
                            List<ExportWordRequest.AnnotationItem> annotations,
                            String annotationAuthor) throws Exception {
        String safeHtml = stripNoise(html == null ? "" : html);

        DocTemplate template;
        try {
            template = docTemplateService.getTemplate(templateCode);
        } catch (Exception e) {
            log.warn("读取文档模板失败，使用内置模板: {}", e.getMessage());
            template = docTemplateService.builtinTemplate();
        }

        // ---- 解析模板各段 JSON ----
        PageSpec page = parsePage(template);
        this.activeFonts = parseFonts(template);
        ObjectNode cover = docTemplateService.parseObject(template.getCoverJson());
        List<JsonNode> sections = docTemplateService.parseSections(template.getSectionsJson());

        // ---- 占位符上下文 ----
        Map<String, String> ctx = buildPlaceholderContext(wellName, docTitle, cover);
        // 用正文「表1 基础数据表」反算封面副标题要的水平井段
        fillCoverContextFromBody(ctx, safeHtml);

        // ---- 先解析编辑器 HTML，拿到「章节模型」----
        // 2026-10-16 变更：不再把源文档封面（前言块）当作成品封面。
        //
        // 业务链路已经从「按模版重新生成」变成「按模版（含批注）重建」：
        // 上传的模版 `压裂工程设计方案智能生成-模板梳理-1011-批注优化版-v2.docx` 自带
        // 成品封面（XXXX年压裂工程设计 № CMY-25- → 图标1 → XXXXXXXX工程设计书 →
        // 水平井段 → 单位 → 日期 → 设计人签批表），且封面字段由模板 coverJson + ctx 占位符填充。
        //
        // 旧实现把「源文档第一个标题之前的散装内容」当成封面（renderSourceCover），
        // 在源是**地质设计**（封面写着「郑58-5B井组压裂地质设计 / 中国石油天然气股份有限公司 /
        // 华北油田分公司勘探开发研究院 / 二〇二五年三月十四日」）时会把这段**完全错误的封面**
        // 搬到成品第一页（实测）。且地质设计的章节标题没有 pStyle，全部被当成「前言块」，
        // 于是正文被整段塞到第一章下、其余章节全是「（本节内容待补充）」。
        //
        // 因此：封面一律用模板封面；源文档的第一个标题之前的散装块**丢弃**
        // （那是源文档自己的封面 / 抬头，不属于成品正文）。
        HtmlCursor cursor0 = new HtmlCursor(safeHtml);
        List<HtmlNode> roots0 = parseNodes(cursor0, null);
        ContentModel model0 = splitBySections(roots0);
        List<HtmlNode> preamble = model0.bodies.get(null);
        if (preamble != null && !preamble.isEmpty()) {
            log.info("源文档前言块 {} 块（源封面/抬头）→ 不作为成品封面，改用模板封面", preamble.size());
            model0.bodies.remove(null);
        }
        if (log.isDebugEnabled()) {
            StringBuilder sb = new StringBuilder();
            for (HtmlNode h : model0.headings) {
                String tx = h.text() == null ? "" : h.text().trim();
                sb.append("\n  [H:").append(h.name).append("] ").append(tx.length() > 26 ? tx.substring(0, 26) : tx)
                        .append("  (body=").append(model0.bodyOf(h).size()).append(")");
            }
            log.debug("[SEC] headings={}{}", model0.headings.size(), sb);
        }

        // 每次导出重置「最近图题」状态：该字段是实例级缓存，同一进程多次导出时残留上一份
        // 文档的图题，会让第二份文档里「与上一份末图题同名」的图片丢掉图注（实测）。
        this.lastCaptionLabel = null;

        try (XWPFDocument doc = new XWPFDocument()) {
            // 1) 页面设置
            applyPageSetup(doc, page);
            // 2) 页眉页脚
            applyHeaderFooter(doc, template, ctx);
            // 3) 封面：一律用模板封面（封面字段由 coverJson + ctx 占位符填充）
            renderCover(doc, cover, ctx);
            // 4) 正文：模板骨架 × 编辑器内容合并
            renderBodyBySkeleton(doc, sections, roots0, model0);

            // 4.4) 图片归位：编辑器把图片当独立块塞进来时，位置往往离图题很远
            //      （实测 9 张图全落在「十一、压裂液检测指标」）。这里按「最近图题」
            //      把图片段搬到对应图题之后。
            reanchorImages(doc);

            // 4.5) 目录：必须在正文渲染完之后生成目录 —— 章节编号（一、二、三…）
            //      是渲染时加到段落上的，从模板骨架里读不到。生成好后插到封面之后。
            if (isOn(template.getTocEnabled())) {
                int insertAt = this.coverEndIndex;
                this.pendingTocEntries = buildTocEntriesFromDoc(doc);
                renderTableOfContents(doc, template.getTocDepth());
                List<IBodyElement> tocElements = drainTocBuffer();
                if (tocElements != null && !tocElements.isEmpty()) {
                    int at = insertElementsAtBodyIndex(doc, insertAt, tocElements);
                    log.info("目录已插入到 body 第 {} 个元素位置，条目 {} 条，段落 {} 个",
                            at,
                            this.pendingTocEntries == null ? 0 : this.pendingTocEntries.size(),
                            tocElements.size());
                }
            }

            // 5.5) 批注：写成真正的 Word 批注（comments.xml）
            int annCount = 0;
            if (annotations != null && !annotations.isEmpty()) {
                try {
                    annCount = writeAnnotations(doc, annotations, annotationAuthor);
                } catch (Exception e) {
                    log.warn("写入 Word 批注失败（不影响正文导出）: {}", String.valueOf(e.getMessage()), e);
                }
            }

            // 6) 空文档兜底
            if (doc.getBodyElements().isEmpty()) {
                XWPFParagraph p = doc.createParagraph();
                XWPFRun r = p.createRun();
                r.setText("");
                applyFont(r, font("body"));
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.write(out);
            byte[] bytes = out.toByteArray();
            log.info("HTML->docx 导出完成: file={}, 模板={}, 井名={}, 章节节点={}, 批注写入={}/{}, html={}字符, docx={}字节",
                    fileName, template.getTemplateCode(), wellName,
                    sections.size(), annCount, annotations == null ? 0 : annotations.size(),
                    safeHtml.length(), bytes.length);
            return bytes;
        } finally {
            this.activeFonts = new LinkedHashMap<>();
        }
    }

    /* ============================================================
     *  Word 批注（comments.xml）
     * ============================================================ */

    /**
     * 把批注写成真正的 Word 批注。
     *
     * <h3>为什么手写 XML</h3>
     * POI 3.16 只能<b>读</b>批注（{@code XWPFDocument.getComments()}），
     * <b>没有</b>创建批注的 API（{@code createComment} 直到 POI 4.x 才出现）。
     * 所以这里直接往 OPC 包里塞一个 {@code /word/comments.xml} part，
     * 再在正文段落上写入 {@code commentRangeStart / commentRangeEnd / commentReference} 三个标记。
     *
     * <h3>锚定策略</h3>
     * <ol>
     *   <li>批注给了 {@code anchor} → 找到「文本包含该锚点」的正文段落（优先 {@code section} 章节内）；</li>
     *   <li>没有 anchor → 退化为按顺序挂到编号段落上（保证批注不丢，只是位置次优）。</li>
     * </ol>
     *
     * @return 实际写入的批注条数
     */
    private int writeAnnotations(XWPFDocument doc, List<ExportWordRequest.AnnotationItem> annotations,
                                 String author) throws Exception {
        String who = (author == null || author.trim().isEmpty()) ? "系统生成" : author.trim();

        // 1) 建立「批次注 id」与目标段落
        List<Object[]> pairs = new ArrayList<>();     // {commentId, XWPFParagraph, text}
        int nextId = 0;
        int seqFallback = 0;
        List<XWPFParagraph> allParas = doc.getParagraphs();

        for (ExportWordRequest.AnnotationItem item : annotations) {
            if (item == null) continue;
            String content = item.getContent();
            if (content == null || content.trim().isEmpty()) continue;

            XWPFParagraph target = null;
            String anchor = item.getAnchor();
            if (anchor != null && !anchor.trim().isEmpty()) {
                target = findParagraphByAnchor(allParas, anchor.trim(), item.getSection());
            }
            if (target == null) {
                // 兜底：顺序挂（跳过空段落），保证批注不丢
                while (seqFallback < allParas.size() && allParas.get(seqFallback).getText().trim().isEmpty()) {
                    seqFallback++;
                }
                if (seqFallback < allParas.size()) {
                    target = allParas.get(seqFallback++);
                }
            }
            if (target == null) continue;

            pairs.add(new Object[]{nextId++, target, content.trim()});
        }
        if (pairs.isEmpty()) return 0;

        // 2) 组装 comments.xml
        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        xml.append("<w:comments xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">");
        for (Object[] p : pairs) {
            int id = (Integer) p[0];
            String text = (String) p[2];
            xml.append("<w:comment w:id=\"").append(id).append("\" w:author=\"")
                    .append(escapeXml(who)).append("\" w:date=\"")
                    .append(LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                    .append("T00:00:00Z\" w:initials=\"")
                    .append(escapeXml(initialsOf(who))).append("\">");
            for (String line : text.split("\\r?\\n")) {
                xml.append("<w:p><w:pPr><w:pStyle w:val=\"CommentText\"/></w:pPr>")
                        .append("<w:r><w:t xml:space=\"preserve\">")
                        .append(escapeXml(line)).append("</w:t></w:r></w:p>");
            }
            xml.append("</w:comment>");
        }
        xml.append("</w:comments>");
        byte[] xmlBytes = xml.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);

        // 3) 写入 /word/comments.xml part，并建立 document.xml 的关系
        OPCPackage pkg = doc.getPackage();
        PackagePartName partName = PackagingURIHelper.createPartName("/word/comments.xml");
        PackagePart commentsPart = pkg.getPart(partName);
        if (commentsPart == null) {
            commentsPart = pkg.createPart(partName, CONTENT_TYPE_COMMENTS);
        }
        try (java.io.OutputStream os = commentsPart.getOutputStream()) {
            os.write(xmlBytes);
        }
        PackageRelationship rel = doc.getPackagePart().addRelationship(
                partName, TargetMode.INTERNAL, REL_COMMENTS);
        String relId = rel.getId();

        // 4) 在段落上写 commentRangeStart / commentRangeEnd / commentReference
        //    注意：commentRangeStart/End 挂在 CTP 上（类型 CTMarkupRange），
        //    commentReference 挂在 CTR 上（类型 CTMarkup）。
        for (Object[] p : pairs) {
            int id = (Integer) p[0];
            XWPFParagraph para = (XWPFParagraph) p[1];
            CTP ctp = para.getCTP();
            BigInteger bid = BigInteger.valueOf(id);

            // 起始标记插到段落最前面（锚定整段文本）
            try {
                ctp.insertNewCommentRangeStart(0).setId(bid);
            } catch (Exception e) {
                log.debug("写 commentRangeStart 失败: {}", e.getMessage());
            }
            // 结束标记 + 引用标记追加在段落末尾
            try {
                ctp.addNewCommentRangeEnd().setId(bid);
            } catch (Exception e) {
                log.debug("写 commentRangeEnd 失败: {}", e.getMessage());
            }
            try {
                XWPFRun refRun = para.createRun();
                refRun.getCTR().addNewCommentReference().setId(bid);
            } catch (Exception e) {
                log.debug("写 commentReference 失败: {}", e.getMessage());
            }
        }
        log.info("写入 Word 批注 {} 条（作者={}，comments.xml {} 字节，relId={}）",
                pairs.size(), who, xmlBytes.length, relId);
        return pairs.size();
    }

    private static final String CONTENT_TYPE_COMMENTS =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.comments+xml";
    private static final String REL_COMMENTS =
            "http://schemas.openxmlformats.org/officeDocument/2006/relationships/comments";

    private XWPFParagraph findParagraphByAnchor(List<XWPFParagraph> paras, String anchor, String section) {
        // 第一轮：在指定章节内找（section 到下一个同/更高级标题之间）
        if (section != null && !section.trim().isEmpty()) {
            String sec = norm(section);
            boolean inSection = false;
            for (XWPFParagraph p : paras) {
                String t = p.getText();
                if (t == null) continue;
                if (!inSection) {
                    if (norm(t).contains(sec)) inSection = true;
                    continue;
                }
                if (t.contains(anchor)) return p;
            }
        }
        // 第二轮：全文档找首个包含锚点的段落
        String a = anchor;
        for (XWPFParagraph p : paras) {
            String t = p.getText();
            if (t != null && t.contains(a)) return p;
        }
        // 第三轮：归一化后再找（去空白/全半角）
        String na = norm(anchor);
        if (na.isEmpty()) return null;
        for (XWPFParagraph p : paras) {
            String t = p.getText();
            if (t != null && norm(t).contains(na)) return p;
        }
        return null;
    }

    private static String initialsOf(String who) {
        if (who == null || who.isEmpty()) return "A";
        String[] parts = who.trim().split("\\s+");
        if (parts.length >= 2 && parts[0].length() > 0 && parts[1].length() > 0) {
            return ("" + parts[0].charAt(0) + parts[1].charAt(0)).toUpperCase(Locale.ROOT);
        }
        return who.substring(0, Math.min(2, who.length()));
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    /** 兼容旧签名（不带模板参数）。 */
    public byte[] exportHtmlToDocx(String html, String fileName) throws Exception {
        return exportHtmlToDocx(html, fileName, null, null, null);
    }

    /* ============================================================
     *  模板解析
     * ============================================================ */

    /** 页面参数 */
    static class PageSpec {
        int width = DEFAULT_PAGE_W;
        int height = DEFAULT_PAGE_H;
        int marginTop = DEFAULT_MAR_TOP;
        int marginRight = DEFAULT_MAR_RIGHT;
        int marginBottom = DEFAULT_MAR_BOTTOM;
        int marginLeft = DEFAULT_MAR_LEFT;
        int headerDistance = DEFAULT_MAR_HEADER;
        int footerDistance = DEFAULT_MAR_FOOTER;
        int linePitch = DEFAULT_LINE_PITCH;
        boolean landscape = false;
    }

    /** 字体规格（一位于 run 的完整样式描述） */
    static class FontSpec {
        String eastAsia = "宋体";
        String ascii = "Times New Roman";
        String hAnsi = "Times New Roman";
        int size = 21;          // half-points
        boolean bold = false;
        String color;           // 6 位 hex，null 表示不设
        String shading;         // 单元格底纹
        Integer outlineLevel;   // 大纲级别，用于 TOC
        String alignment;       // left / center / right / both
        Integer firstLineIndent;

        boolean isSet() {
            return size > 0 || eastAsia != null;
        }
    }

    private PageSpec parsePage(DocTemplate t) {
        PageSpec p = new PageSpec();
        ObjectNode n = docTemplateService.parseObject(t.getPageJson());
        p.width = intOf(n, "width", DEFAULT_PAGE_W);
        p.height = intOf(n, "height", DEFAULT_PAGE_H);
        p.marginTop = intOf(n, "marginTop", DEFAULT_MAR_TOP);
        p.marginRight = intOf(n, "marginRight", DEFAULT_MAR_RIGHT);
        p.marginBottom = intOf(n, "marginBottom", DEFAULT_MAR_BOTTOM);
        p.marginLeft = intOf(n, "marginLeft", DEFAULT_MAR_LEFT);
        p.headerDistance = intOf(n, "headerDistance", DEFAULT_MAR_HEADER);
        p.footerDistance = intOf(n, "footerDistance", DEFAULT_MAR_FOOTER);
        p.linePitch = intOf(n, "linePitch", DEFAULT_LINE_PITCH);
        String orient = textOf(n, "orientation", "portrait");
        p.landscape = "landscape".equalsIgnoreCase(orient);
        if (p.landscape && p.width < p.height) {
            int tmp = p.width;
            p.width = p.height;
            p.height = tmp;
        }
        return p;
    }

    private Map<String, FontSpec> parseFonts(DocTemplate t) {
        Map<String, FontSpec> out = new LinkedHashMap<>();
        // 兜底：即使模板 fontsJson 解析失败也有可用的默认样式
        out.put("body", defaultBodyFont());
        out.put("heading1", defaultHeadingFont(22, 0));
        out.put("heading2", defaultHeadingFont(14, 1));
        out.put("heading3", defaultHeadingFont(12, 2));

        ObjectNode fonts = docTemplateService.parseObject(t.getFontsJson());
        Iterator<String> names = fonts.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            JsonNode v = fonts.get(name);
            if (v == null || !v.isObject()) continue;
            FontSpec spec = fontSpecFrom((ObjectNode) v);
            if (spec.isSet()) {
                out.put(name, spec);
            }
        }
        // 关键：把正文字体锚定到「上传模板 docx」的实测规范。
        // 库里的 COMM_DOC_TEMPLATE.FONTS_JSON 常见旧值（body=21 / heading2=14），
        // 一旦生效就会出现「表题 10pt、二级标题 7pt」这类与模板不符的排版，
        // 用户要求「生成文档格式按上传的模板来」——因此这里以模板为准强制覆盖。
        applyTemplateFontStandard(out);
        log.info("生效字体: body={}h1={}h2={}h3={}caption={}", describeFont(out.get("body")),
                describeFont(out.get("heading1")), describeFont(out.get("heading2")),
                describeFont(out.get("heading3")), describeFont(out.get("caption")));
        return out;
    }

    /**
     * 把关键字体规格锚定到上传模板 docx 的实测值（half-points）。
     *
     * <p>实测「压裂工程设计方案智能生成-模板梳理-…-批注优化版-v2.docx」：
     * Body Text 24 + 首行缩进 480；heading 1/2/3 = 44/32/32（加粗、outline 0/1/2）；
     * caption = 20；正文默认样式 Normal = 21。中文字体沿用库里的设置（宋体/黑体），
     * 只纠正**字号 / 加粗 / 对齐**这些排版硬指标，避免误伤用户自定义字体名。
     */
    private void applyTemplateFontStandard(Map<String, FontSpec> fonts) {
        anchor(fonts, "body", 24, null, null, 480);
        anchor(fonts, "heading1", 44, Boolean.TRUE, 0, null);
        anchor(fonts, "heading2", 32, Boolean.TRUE, 1, null);
        anchor(fonts, "heading3", 32, Boolean.TRUE, 2, null);
        anchor(fonts, "caption", 20, null, null, 0);
        FontSpec cap = fonts.get("caption");
        if (cap != null) cap.alignment = "center";     // 图题/表题一律居中
        // 封面：主标题 44、副标题 28、单位/日期 30（模板实测）
        anchor(fonts, "title", 44, Boolean.TRUE, null, null);
        anchor(fonts, "coverSub", 28, null, null, null);
        anchor(fonts, "coverUnit", 30, null, null, null);
        // 表格：模板单元格/表头主字号 22（库里的 21 会整体偏小半号）
        anchor(fonts, "tableHeader", 22, Boolean.TRUE, null, null);
        anchor(fonts, "tableCell", 22, null, null, null);
    }

    /**
     * 就地校正某类字体的字排指标。
     *
     * @param size   字号（half-points），null 表示不改
     * @param bold   是否加粗，null 表示不改
     * @param outline 大纲级别，null 表示不改
     * @param indent 首行缩进 twips，null 表示不改（0 = 显式取消缩进）
     */
    private static void anchor(Map<String, FontSpec> fonts, String key, Integer size,
                               Boolean bold, Integer outline, Integer indent) {
        FontSpec f = fonts.get(key);
        if (f == null) {
            f = new FontSpec();
            fonts.put(key, f);
        }
        if (size != null) f.size = size;
        if (bold != null) f.bold = bold;
        if (outline != null) f.outlineLevel = outline;
        if (indent != null) f.firstLineIndent = indent == 0 ? null : indent;
    }

    private static String describeFont(FontSpec f) {
        return f == null ? "null" : (f.size + "hp"
                + (f.bold ? "/bold" : "")
                + (f.firstLineIndent != null ? "/fl" + f.firstLineIndent : "")
                + (f.alignment != null ? "/" + f.alignment : ""));
    }

    private FontSpec defaultBodyFont() {
        FontSpec f = new FontSpec();
        f.eastAsia = "宋体";
        f.ascii = "Times New Roman";
        f.hAnsi = "Times New Roman";
        f.size = 21;
        f.firstLineIndent = DEFAULT_FIRST_LINE_INDENT;
        return f;
    }

    private FontSpec defaultHeadingFont(int size, int outline) {
        FontSpec f = new FontSpec();
        f.eastAsia = "黑体";
        f.ascii = "黑体";
        f.hAnsi = "Arial";
        f.size = size;
        f.bold = true;
        f.outlineLevel = outline;
        f.alignment = "left";
        return f;
    }

    private FontSpec fontSpecFrom(ObjectNode n) {
        FontSpec f = new FontSpec();
        f.eastAsia = textOf(n, "eastAsia", null);
        f.ascii = textOf(n, "ascii", null);
        f.hAnsi = textOf(n, "hAnsi", null);
        f.size = intOf(n, "size", 0);
        f.bold = boolOf(n, "bold", false);
        f.color = textOf(n, "color", null);
        f.shading = textOf(n, "shading", null);
        if (n.hasNonNull("outlineLevel")) f.outlineLevel = n.get("outlineLevel").asInt();
        f.alignment = textOf(n, "alignment", null);
        if (n.hasNonNull("firstLineIndent")) f.firstLineIndent = n.get("firstLineIndent").asInt();
        // eastAsia 没写就用 ascii 兜底
        if (f.eastAsia == null) f.eastAsia = f.ascii;
        return f;
    }

    private static int intOf(ObjectNode n, String key, int def) {
        JsonNode v = n.get(key);
        return (v == null || !v.isNumber()) ? def : v.asInt();
    }

    private static String textOf(ObjectNode n, String key, String def) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return def;
        String s = v.asText();
        return (s == null || s.isEmpty()) ? def : s;
    }

    private static boolean boolOf(ObjectNode n, String key, boolean def) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return def;
        if (v.isBoolean()) return v.asBoolean();
        String s = v.asText();
        return "1".equals(s) || "true".equalsIgnoreCase(s) || "Y".equalsIgnoreCase(s);
    }

    private static boolean isOn(String flag) {
        return flag != null && ("1".equals(flag.trim()) || "true".equalsIgnoreCase(flag.trim())
                || "Y".equalsIgnoreCase(flag.trim()));
    }

    /** 取某类字体；缺失时退到 body。 */
    private FontSpec font(String key) {
        FontSpec f = activeFonts.get(key);
        if (f != null) return f;
        FontSpec body = activeFonts.get("body");
        return body != null ? body : defaultBodyFont();
    }

    /* ============================================================
     *  1) 页面设置
     * ============================================================ */

    /**
     * 设置 A4 页面尺寸、页边距、文档网格。
     *
     * <p>需要完整 schema 包（{@code ooxml-schemas}），裁剪包没有这几个类。
     */
    private void applyPageSetup(XWPFDocument doc, PageSpec page) {
        try {
            CTBody body = doc.getDocument().getBody();
            CTSectPr sectPr = body.isSetSectPr() ? body.getSectPr() : body.addNewSectPr();

            // -- 纸张 --
            CTPageSz pgSz = sectPr.isSetPgSz() ? sectPr.getPgSz() : sectPr.addNewPgSz();
            pgSz.setW(BigInteger.valueOf(page.width));
            pgSz.setH(BigInteger.valueOf(page.height));
            pgSz.setOrient(page.landscape ? STPageOrientation.LANDSCAPE : STPageOrientation.PORTRAIT);

            // -- 页边距 --
            CTPageMar mar = sectPr.isSetPgMar() ? sectPr.getPgMar() : sectPr.addNewPgMar();
            mar.setTop(BigInteger.valueOf(page.marginTop));
            mar.setRight(BigInteger.valueOf(page.marginRight));
            mar.setBottom(BigInteger.valueOf(page.marginBottom));
            mar.setLeft(BigInteger.valueOf(page.marginLeft));
            mar.setHeader(BigInteger.valueOf(page.headerDistance));
            mar.setFooter(BigInteger.valueOf(page.footerDistance));
            mar.setGutter(BigInteger.ZERO);

            // -- 文档网格（行距基准）--
            if (page.linePitch > 0) {
                CTDocGrid grid = sectPr.isSetDocGrid() ? sectPr.getDocGrid() : sectPr.addNewDocGrid();
                grid.setLinePitch(BigInteger.valueOf(page.linePitch));
            }
            log.info("页面设置完成: {}x{} twips, 边距 T{}/R{}/B{}/L{}, 网格 {}",
                    page.width, page.height, page.marginTop, page.marginRight,
                    page.marginBottom, page.marginLeft, page.linePitch);
        } catch (Throwable e) {
            log.error("设置页面参数失败（继续导出，Word 将使用默认版式）: {}", e.getMessage());
        }
    }

    /* ============================================================
     *  2) 页眉 / 页脚
     * ============================================================ */

    /**
     * 创建页眉与页脚。
     *
     * <p>页眉文本来自模板 {@code HEADER_TEXT}，页脚来自 {@code FOOTER_TEXT}。
     * 占位符 {@code {#wellName}} 等在此替换；{@code {#page}} / {@code {#pages}}
     * 会被替换成真正的 {@code PAGE} / {@code NUMPAGES} 域，页码才能自动更新。
     */
    private void applyHeaderFooter(XWPFDocument doc, DocTemplate template, Map<String, String> ctx) {
        String headerText = template.getHeaderText();
        String footerText = template.getFooterText();
        boolean hasHeader = headerText != null && !headerText.trim().isEmpty();
        boolean hasFooter = footerText != null && !footerText.trim().isEmpty();
        if (!hasHeader && !hasFooter) return;

        try {
            XWPFHeaderFooterPolicy policy = doc.createHeaderFooterPolicy();
            FontSpec fs = font("body");

            // 首页（封面）单独一版页眉页脚：模板封面页没有页眉，页脚也没有页码，
            // 所以要开 titlePg，并给 FIRST 建一份「空」页眉，否则封面会被
            // 「郑58-5B-3平2井压裂工程设计」压住抬头行（模板 header2 = 正文页眉）。
            try {
                doc.getDocument().getBody().getSectPr().addNewTitlePg();
                policy.createHeader(XWPFHeaderFooterPolicy.FIRST);
                if (hasFooter) {
                    policy.createFooter(XWPFHeaderFooterPolicy.FIRST);
                }
                log.info("封面首页已关闭页眉页脚（titlePg）");
            } catch (Throwable e) {
                log.warn("关闭封面页眉失败（忽略）: {}", e.toString());
            }

            if (hasHeader) {
                XWPFHeader header = policy.createHeader(XWPFHeaderFooterPolicy.DEFAULT);
                XWPFParagraph p = header.getParagraphArray(0);
                if (p == null) p = header.createParagraph();
                p.setAlignment(ParagraphAlignment.CENTER);
                writeTextWithFields(p, resolve(headerText, ctx), fs, /*pageField*/ false, /*pagesField*/ false);
            }

            if (hasFooter) {
                XWPFFooter footer = policy.createFooter(XWPFHeaderFooterPolicy.DEFAULT);
                XWPFParagraph p = footer.getParagraphArray(0);
                if (p == null) p = footer.createParagraph();
                p.setAlignment(ParagraphAlignment.CENTER);
                writeTextWithFields(p, resolve(footerText, ctx), fs, /*pageField*/ true, /*pagesField*/ true);
            }
            log.info("页眉页脚完成: header={}, footer={}", hasHeader, hasFooter);
        } catch (Throwable e) {
            log.error("创建页眉页脚失败（继续导出）: {}", e.getMessage());
        }
    }

    /**
     * 把文本写入段落，并把 {@code {#page}} / {@code {#pages}} 展开为 PAGE / NUMPAGES 域。
     *
     * <p>之所以在<b>页眉页脚</b>里把 {@code {#page}} 当域处理，是因为模板里的
     * 「第 {#page} 页 共 {#pages} 页」本意就是页码；若只做纯文本替换，导出结果会
     * 永远是「第 1 页 共 1 页」。
     */
    private void writeTextWithFields(XWPFParagraph p, String text, FontSpec fs,
                                     boolean pageField, boolean pagesField) {
        if (text == null) return;
        java.util.regex.Matcher m = PLACEHOLDER.matcher(text);
        int last = 0;
        while (m.find()) {
            String before = text.substring(last, m.start());
            if (!before.isEmpty()) {
                addRun(p, before, fs);
            }
            String name = m.group(1);
            if (pageField && "page".equalsIgnoreCase(name)) {
                addFieldRun(p, "PAGE", "1", fs);
            } else if (pagesField && "pages".equalsIgnoreCase(name)) {
                addFieldRun(p, "NUMPAGES", "1", fs);
            } else {
                addRun(p, m.group(0), fs);   // 未识别的占位符原样保留，便于排查
            }
            last = m.end();
        }
        String tail = text.substring(last);
        if (!tail.isEmpty()) {
            addRun(p, tail, fs);
        }
    }

    /**
     * 插入一个域（如 PAGE / NUMPAGES）。
     *
     * <p>用标准的「fldChar(BEGIN) + instrText + fldChar(SEPARATE) + 占位文本 + fldChar(END)」
     * 五段式构造，而不是 {@code CTSimpleField} —— 后者的 {@code addNewFldSimple()} 在当前
     * schema 构建里不可用（仅 {@code setFldSimpleArray} 形式），五段式则到处都能用。
     */
    private void addFieldRun(XWPFParagraph p, String instr, String placeholder, FontSpec fs) {
        addFieldChar(p, STFldCharType.BEGIN, fs);

        XWPFRun instrRun = p.createRun();
        applyFont(instrRun, fs);
        instrRun.getCTR().addNewInstrText().setStringValue(" " + instr + " ");

        addFieldChar(p, STFldCharType.SEPARATE, fs);

        XWPFRun textRun = p.createRun();
        applyFont(textRun, fs);
        textRun.setText(placeholder);

        addFieldChar(p, STFldCharType.END, fs);
    }

    /* ============================================================
     *  3) 封面
     * ============================================================ */

    private void renderCover(XWPFDocument doc, ObjectNode cover, Map<String, String> ctx) {
        this.coverEndIndex = -1;
        if (cover == null || cover.size() == 0) return;
        try {
            // 0) 封面抬头（模板实测：首行右对齐「XXXX年压裂工程设计 № CMY-25-」，批注 0「年度」）
            //    这段同时是**封面图标的宿主段落**：图标用 wp:anchor 浮动定位到正文区左上角，
            //    不需要单独占段（单独占段会把图标顶到下一页，见 attachCoverIconToParagraph 注释）。
            //    所以抬头段改成左对齐 —— 否则右对齐会把浮动的图标一起拽到右边。
            String header = textOf(cover, "header", null);
            if (isBlank(header)) header = "{#year}年压裂工程设计";
            header = resolve(header, ctx);
            XWPFParagraph hp = doc.createParagraph();
            if (!isBlank(header)) {
                hp.setAlignment(ParagraphAlignment.LEFT);
                hp.setSpacingBefore(0);
                hp.setSpacingAfter(60);
                // 图标锚定在正文区左上角（margin + 0 偏移），抬头文字若也从 0 起排就会
                // 被图标压住（实测「2026年压裂工程设计」与宝石花图标重叠）。
                // 这里按图标宽度 + 右侧留白给抬头段加左缩进，文字从图标右侧开始。
                if (!isBlank(this.pendingCoverIcon)) {
                    int indentTwips = (int) Math.round(
                            (this.pendingCoverIconW + 0.35) * 567);   // cm → twips（1cm≈567twips）
                    org.openxmlformats.schemas.wordprocessingml.x2006.main.CTInd ind = hp.getCTP().isSetPPr()
                            ? (hp.getCTP().getPPr().isSetInd() ? hp.getCTP().getPPr().getInd()
                               : hp.getCTP().getPPr().addNewInd())
                            : hp.getCTP().addNewPPr().addNewInd();
                    ind.setLeft(java.math.BigInteger.valueOf(indentTwips));
                }
                addRun(hp, header, font("body"));
            } else {
                hp.setSpacingAfter(0);
            }

            // 1) 封面左上角图标（对应模板批注「字段：首页图标（图标1）」）
            //    宿主 = 抬头段；万一连抬头段都没建出来，退化为单独一段。
            if (!attachCoverIconToParagraph(hp)) {
                renderCoverIcon(doc);
            }

            // 标题
            String title = resolve(textOf(cover, "title", null), ctx);
            if (title != null && !title.trim().isEmpty()) {
                XWPFParagraph p = doc.createParagraph();
                p.setAlignment(ParagraphAlignment.CENTER);
                p.setSpacingBefore(1800);
                p.setSpacingAfter(240);
                addRun(p, title, font("title"));
            }
            // 副标题（「（水平井段XXXX-XXXXm，长度XXXm）」）：
            // wellSection 抽不到时整段不渲染，避免出现「（水平井段）」这种空壳。
            String rawSub = resolve(textOf(cover, "subtitle", null), ctx);
            String subtitle = stripEmptySubtitle(rawSub, ctx);
            if (subtitle != null && !subtitle.trim().isEmpty()) {
                XWPFParagraph p = doc.createParagraph();
                p.setAlignment(ParagraphAlignment.CENTER);
                p.setSpacingAfter(2400);
                addRun(p, subtitle, font("coverSub"));
            } else {
                // 没有副标题时，用空段把「单位/日期」压到页面下方，保持封面下重上轻
                XWPFParagraph gap = doc.createParagraph();
                gap.setSpacingAfter(2400);
            }

            // 单位 / 日期（模板封面：单位在上、日期在下，均居中）
            // 注意：单位以模板为准（压裂工程设计 = 油气工艺研究院）。
            // 不能拿正文里的单位覆盖 —— 源文档常是**地质设计**，其单位是「勘探开发研究院」，
            // 直接取会得到错误的封面署名。
            String unit = resolve(textOf(cover, "unit", null), ctx);
            if (unit != null && !unit.trim().isEmpty()) {
                XWPFParagraph p = doc.createParagraph();
                p.setAlignment(ParagraphAlignment.CENTER);
                p.setSpacingAfter(120);
                addRun(p, unit, font("coverUnit"));
            }
            String date = resolve(textOf(cover, "date", null), ctx);
            if (date != null && !date.trim().isEmpty()) {
                XWPFParagraph p = doc.createParagraph();
                p.setAlignment(ParagraphAlignment.CENTER);
                p.setSpacingAfter(900);
                addRun(p, date, font("coverUnit"));
            }

            // 签批表：审核行 + 审批行合并成一张表
            JsonNode review = cover.get("reviewRows");
            JsonNode approval = cover.get("approvalRows");
            renderSignTable(doc, review, approval, ctx);

            if (PAGE_BREAK_AFTER_COVER) {
                XWPFParagraph br = doc.createParagraph();
                br.createRun().addBreak(BreakType.PAGE);
            }
        } catch (Throwable e) {
            log.error("渲染封面失败（跳过封面）: {}", e.getMessage());
        } finally {
            // 无论封面是否渲染成功，都把「封面结束位置」钉在当前位置：
            // 目录稍后统一插到这个下标之前（渲染失败时即插到文档最前面）。
            //
            // 注意：这里记的是 body 的**顶层 XML 元素**个数（w:p / w:tbl / w:sectPr），
            // 而不是 getBodyElements().size()。封面最后的签批表是 w:tbl，表格内部单元格里
            // 的段落也会被 getBodyElements() 之外的路径影响，两者下标并不可靠地一致；
            // 插目录用的是 CTBody.setPArray，索引口径必须与 XML 完全对齐。
            this.coverEndIndex = countBodyTopElements(doc);
            log.info("封面渲染结束，body 顶层元素 {} 个（目录将插在此处之前）", this.coverEndIndex);
        }
    }

    /** body 下一个层元素（{@code w:p} / {@code w:tbl} 等，不含 {@code w:sectPr}）的个数。 */
    private static int countBodyTopElements(XWPFDocument doc) {
        int n = 0;
        for (org.apache.xmlbeans.XmlObject o : doc.getDocument().getBody().selectPath("./*")) {
            if (o instanceof org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr) continue;
            n++;
        }
        return n;
    }

    // ============================================================
    //  图片 docPr 取号
    // ============================================================

    /** 整个 JVM 共享的 docPr id 计数器：封面图标等「手工构造」的图形从这里取号，不与 POI 自增撞车。 */
    private static final java.util.concurrent.atomic.AtomicLong DOCPR_SEQ =
            new java.util.concurrent.atomic.AtomicLong(9000L);

    private static long nextDocPrId() {
        return DOCPR_SEQ.incrementAndGet();
    }

    /**
     * 副标题里的关键占位符（{#wellSection}）抽不到值时，返回 null 让上层整段跳过，
     * 免得封面出现「（水平井段）」这种半成品。
     */
    private static String stripEmptySubtitle(String subtitle, Map<String, String> ctx) {
        if (subtitle == null) return null;
        String s = subtitle.trim();
        if (s.isEmpty()) return null;
        String sec = ctx == null ? null : ctx.get("wellSection");
        if ((sec == null || sec.trim().isEmpty()) && s.contains("水平井段")) {
            return null;
        }
        return subtitle;
    }

    /**
     * 渲染封面左上角图标。
     *
     * <p>对应模板封面批注「字段：首页图标（图标1）｜来源文档：源文件｜来源位置：源文件首页左上角图标｜
     * 处理：原图提取并置于本页左上角」。图标由前端从源文档图片列表里「无上下文 + 小尺寸」的那张取回
     * （实测 1.64×1.57cm），以 base64 随导出请求回传。
     *
     * <h3>为什么必须「浮于页首」而不是普通段落</h3>
     * 图标必须出现在<b>封面第一页左上角</b>。但导出时目录、签批表都是按段流式排的，
     * 一旦前面的空段 / 表格撑高，1.5cm 的图标就会被挤到第二页甚至更后（实测曾跑到
     * 「效果预测」所在页）。因此这里和模板 docx 保持一致的落位方式：
     * <ul>
     *   <li><b>浮动</b>（{@code wp:anchor} + {@code wrapNone}）——不占版面高度，不会把标题顶下去；</li>
     *   <li><b>相对正文区定位</b>——水平 offset 取模板的 342900 EMU（0.95cm / 27pt），
     *       垂直 offset 取 -9525 EMU（≈0，贴正文区顶边），
     *       即无论页面上下边距多大，都固定在正文区左上角。</li>
     * </ul>
     * 段落本身仍是封面首段（body 第 0 段），保证文本流顺序里「图标在标题之前」。
     */
    private boolean renderCoverIcon(XWPFDocument doc) {
        String b64 = this.pendingCoverIcon;
        if (b64 == null || b64.trim().isEmpty()) return false;
        try {
            String raw = b64.trim();
            String mime = this.pendingCoverIconType;
            if (raw.startsWith("data:")) {
                int comma = raw.indexOf(',');
                if (comma > 0) {
                    String meta = raw.substring(5, comma);           // image/png;base64
                    int semi = meta.indexOf(';');
                    if (semi > 0) mime = meta.substring(0, semi);
                    raw = raw.substring(comma + 1);
                }
            }
            byte[] bytes = java.util.Base64.getMimeDecoder().decode(raw.replaceAll("\\s+", ""));
            if (bytes.length == 0) return false;
            if (mime == null || mime.trim().isEmpty()) mime = "image/png";

            String ext = "png";
            String m = mime.toLowerCase();
            if (m.contains("jpeg") || m.contains("jpg")) ext = "jpeg";
            else if (m.contains("gif")) ext = "gif";
            else if (m.contains("bmp")) ext = "bmp";
            int fmt = "jpeg".equals(ext) ? XWPFDocument.PICTURE_TYPE_JPEG
                    : "gif".equals(ext) ? XWPFDocument.PICTURE_TYPE_GIF
                    : "bmp".equals(ext) ? XWPFDocument.PICTURE_TYPE_BMP
                    : XWPFDocument.PICTURE_TYPE_PNG;

            XWPFParagraph p = doc.createParagraph();
            p.setAlignment(ParagraphAlignment.LEFT);
            p.setSpacingBefore(0);
            // 图标是浮动的、不占高度，这里只留一点点间距，避免首段行高被撑太大
            p.setSpacingAfter(40);
            XWPFRun r = p.createRun();
            r.addPicture(new java.io.ByteArrayInputStream(bytes), fmt, "coverIcon." + ext,
                    (int) (this.pendingCoverIconW * 360000), (int) (this.pendingCoverIconH * 360000));

            // 把刚插入的 <wp:inline> 改成「浮于页首左上角」的 <wp:anchor>。
            // 这一步失败也不影响出图（退化为行内图），所以放在独立 try 里。
            boolean floated = false;
            try {
                floated = makePictureFloatAtTopLeft(p);
            } catch (Throwable e) {
                log.warn("封面图标浮动定位失败（退化为行内图）: {}", e.toString());
            }
            log.info("封面图标已渲染 {}x{} cm，浮动={}", this.pendingCoverIconW, this.pendingCoverIconH, floated);
            return true;
        } catch (Throwable e) {
            log.warn("渲染封面图标失败（忽略）: {}", e.toString());
            return false;
        }
    }

    /**
     * 把<b>图标图片</b>塞进封面已有的段落（抬头段）里，而不单独占一段。
     *
     * <h3>为什么不再单独建段</h3>
     * 图标是 {@code wp:anchor} 浮动图、{@code wrapNone}，理论上有「所在段落」就够。
     * 一旦它独占一个段落，该段的行高（1.6cm，且 {@code spacingAfter=40}）会在
     * <b>该段所在页</b>占掉实高；配合封面尾部的大间距，标题/单位会被挤到一页之外，
     * 于是 Word 把「只有一个浮动图 + 空文本」的图标段自己也推到下一页 ——
     * 实测图标就会跑到正文「效果预测 / 二、设计依据」那一页（用户反馈的原症状）。
     *
     * <p>所以图标只借现有段落做宿主：优先抬头段（右对齐 → 改左对齐，图标靠 anchor
     * 定在 margin 左上角），没有抬头段时退化为落在一个空段上。
     *
     * @return 是否成功塞入并转为浮动
     */
    private boolean attachCoverIconToParagraph(XWPFParagraph p) {
        String b64 = this.pendingCoverIcon;
        if (b64 == null || b64.trim().isEmpty() || p == null) return false;
        try {
            String raw = b64.trim();
            String mime = this.pendingCoverIconType;
            if (raw.startsWith("data:")) {
                int comma = raw.indexOf(',');
                if (comma > 0) {
                    String meta = raw.substring(5, comma);
                    int semi = meta.indexOf(';');
                    if (semi > 0) mime = meta.substring(0, semi);
                    raw = raw.substring(comma + 1);
                }
            }
            byte[] bytes = java.util.Base64.getMimeDecoder().decode(raw.replaceAll("\\s+", ""));
            if (bytes.length == 0) return false;
            if (mime == null || mime.trim().isEmpty()) mime = "image/png";

            String ext = "png";
            String m = mime.toLowerCase();
            if (m.contains("jpeg") || m.contains("jpg")) ext = "jpeg";
            else if (m.contains("gif")) ext = "gif";
            else if (m.contains("bmp")) ext = "bmp";
            int fmt = "jpeg".equals(ext) ? XWPFDocument.PICTURE_TYPE_JPEG
                    : "gif".equals(ext) ? XWPFDocument.PICTURE_TYPE_GIF
                    : "bmp".equals(ext) ? XWPFDocument.PICTURE_TYPE_BMP
                    : XWPFDocument.PICTURE_TYPE_PNG;

            XWPFRun r = p.createRun();
            r.addPicture(new java.io.ByteArrayInputStream(bytes), fmt, "coverIcon." + ext,
                    (int) (this.pendingCoverIconW * 360000), (int) (this.pendingCoverIconH * 360000));

            boolean floated = false;
            try {
                floated = makePictureFloatAtTopLeft(p);
            } catch (Throwable e) {
                log.warn("封面图标浮动定位失败（退化为行内图）: {}", e.toString());
            }
            log.info("封面图标已渲染 {}x{} cm，浮动={}", this.pendingCoverIconW, this.pendingCoverIconH, floated);
            return true;
        } catch (Throwable e) {
            log.warn("渲染封面图标失败（忽略）: {}", e.toString());
            return false;
        }
    }

    /**
     * 把图标段落里的 {@code <wp:inline>} 图片改成 {@code <wp:anchor>} 浮动图，
     * 位置与上传模板 docx 一致：<b>相对正文区（column）</b>左上角。
     *
     * <p>模板实测参数（{@code word/document.xml} 封面首段 {@code wp:docPr name="图片 2"}）：
     * <pre>
     * &lt;wp:positionH relativeFrom="column"&gt;&lt;wp:posOffset&gt;342900&lt;/wp:posOffset&gt;  // 0.95cm
     * &lt;wp:positionV relativeFrom="paragraph"&gt;&lt;wp:posOffset&gt;-9525&lt;/wp:posOffset&gt;   // ≈0
     * &lt;wp:wrapNone/&gt;                                                              // 文字不绕排
     * </pre>
     *
     * @return 是否成功改成浮动图
     */
    private static boolean makePictureFloatAtTopLeft(XWPFParagraph p) {
        XWPFRun run = null;
        for (XWPFRun r : p.getRuns()) {
            if (r.getCTR().sizeOfDrawingArray() > 0) { run = r; break; }
        }
        if (run == null) return false;
        org.openxmlformats.schemas.drawingml.x2006.wordprocessingDrawing.CTInline inline =
                run.getCTR().getDrawingArray(0).getInlineArray(0);
        if (inline == null) return false;

        // CTInline → CTAnchor：逐项搬运，POI 3.16 没有 inline→anchor 的现成 API
        org.openxmlformats.schemas.drawingml.x2006.wordprocessingDrawing.CTAnchor anchor =
                org.openxmlformats.schemas.drawingml.x2006.wordprocessingDrawing.CTAnchor.Factory.newInstance();

        // 1) 图形本体（a:graphic）
        anchor.addNewGraphic().set(inline.getGraphic().copy());

        // 2) 尺寸与 docPr（缺 docPr 时 Word 会报「文档已损坏」）
        anchor.addNewExtent().setCx(inline.getExtent().getCx());
        anchor.getExtent().setCy(inline.getExtent().getCy());
        org.openxmlformats.schemas.drawingml.x2006.main.CTNonVisualDrawingProps docPr =
                anchor.addNewDocPr();
        // docPr/@id 必须非 0 且在文档内唯一。原先固定 9001「避开正文图片」的假设不成立：
        // 正文图片的 docPr id 由 POI 内部计数器从 0/1 递增，若某次导出把 9001 用掉了
        // （图片数量恰好覆盖到 9001，或后续插入新元素），就会与封面图标撞号，
        // Word 只保留其中一个 → 表现为「导出的图少了一张」。改为原子递增取号，彻底规避。
        docPr.setId(nextDocPrId());
        docPr.setName("封面图标");
        docPr.setDescr("coverIcon");

        // 3) 不绕排：wrapNone → 图片不参与文字流，永不把内容顶到下一页
        anchor.addNewWrapNone();

        // 3.5) simplePos：OOXML schema 里 <wp:simplePos> 是**必选**子元素，
        //      只有 simplePos 属性（false）是不够的 —— 缺了它 Word 会直接拒绝打开文档
        //      （实测：报「Word 在试图打开文件时遇到错误」，但「打开并修复」能恢复）。
        if (anchor.getSimplePos() == null) {
            org.openxmlformats.schemas.drawingml.x2006.main.CTPoint2D sp = anchor.addNewSimplePos();
            sp.setX(0);
            sp.setY(0);
        }

        // 4) 定位：相对**页面正文区**（margin）而不是段落 ——
        //    若用 relativeFrom="paragraph"，图标会跟着自己所在段落（首段之后的图标段）走，
        //    一旦上方有抬头行，图标就会被往下挤（实测抬头行与图标错位）。
        //    margin + 0 偏移 = 正文区左上角，无论前面有多少段都钉在同一位置。
        org.openxmlformats.schemas.drawingml.x2006.wordprocessingDrawing.CTPosH posH = anchor.addNewPositionH();
        posH.setRelativeFrom(
                org.openxmlformats.schemas.drawingml.x2006.wordprocessingDrawing.STRelFromH.MARGIN);
        posH.setPosOffset(0);
        org.openxmlformats.schemas.drawingml.x2006.wordprocessingDrawing.CTPosV posV = anchor.addNewPositionV();
        posV.setRelativeFrom(
                org.openxmlformats.schemas.drawingml.x2006.wordprocessingDrawing.STRelFromV.MARGIN);
        posV.setPosOffset(0);

        // 5) 其余外观属性（与模板一致：不随文字移动、允许与文字重叠、锁定布局）
        anchor.setDistT(0);
        anchor.setDistB(0);
        anchor.setDistL(114300);
        anchor.setDistR(114300);
        anchor.setSimplePos2(false);
        anchor.setRelativeHeight(251659264);
        anchor.setBehindDoc(false);
        anchor.setLocked(false);
        anchor.setLayoutInCell(true);
        anchor.setAllowOverlap(true);

        run.getCTR().getDrawingArray(0).setAnchorArray(
                new org.openxmlformats.schemas.drawingml.x2006.wordprocessingDrawing.CTAnchor[]{anchor});
        run.getCTR().getDrawingArray(0).removeInline(0);
        return true;
    }

    /* ============================================================
     *  3.1) 源文档封面（保留原文排版：抬头 + 宝石花图标 + 设计书全名 + 单位 + 日期 + 签批表）
     * ============================================================ */

    /**
     * 用「源文档封面」作为第一页封面。
     *
     * <p>源文档（如「郑58-5B-3平2井压裂工程设计-最新标注.docx」）自带一页封面：
     * 右上角抬头「2025年压裂工程设计 № CMY-25-」、<b>左上角的宝石花图标</b>、
     * 区块名、设计书全名、水平井段说明、编制单位、日期，以及设计人签批表。
     *
     * <p>这些内容在原文档里位于第一个章节标题之前，转换 HTML 时被归到「前言块」
     * （{@link ContentModel#bodies} 的 {@code null} 键）。旧实现把前言块当正文输出，
     * 于是「封面」掉到了目录之后（第 3 页）。这里把它提到封面位置渲染。
     *
     * <p>排版规则（贴近原稿，但不强求页眉/浮动位置 100% 复刻）：
     * <ul>
     *   <li>纯文本段落：居中；抬头行与中部大标题分别加间距</li>
     *   <li>图片段落（宝石花图标、签批表整页图）：按原始尺寸居中渲染，不参与文字逻辑</li>
     *   <li>表格（HTML 版签批表）：交给 {@link #renderNodes} 常规渲染</li>
     * </ul>
     */
    /**
     * 渲染「源文档封面」，严格复刻原稿（-最新标注.docx）封面的**块序列与规格**。
     *
     * <p>原稿封面逐块（已在 {@code tmp/cover_cmp.py} 中逐 run 核对）：
     * <pre>
     *  idx  内容                                        对齐     字号(half-pt)  备注
     *   0   2025年压裂工程设计 № CMY-25-                right    21           bold
     *   1   [宝石花图标 2.02x2.38cm]                     center   -            sz=52 spacer run
     *   2   23个空格（纵向留白）                          center   36           bold spacer
     *   3   （空段 after=120 afterLines=50 line=600exact） center  -           spacer
     *   4   沁水盆地郑庄区块郑试59井区                     center   48           bold
     *   5   郑58-5B-3平2井水力压裂分段改造工程设计书        center   44           bold + underline
     *   6   （空段）                                     center   10           spacer
     *   7   （水平井段1379-2130m，长度751m）              center   28           bold
     *  8-16 （9 个空段，纵向留白）                        left     -            spacer
     *  17   华北油田公司油气工艺研究院                     center   30           bold
     *  18   （空段）                                     center   -            spacer
     *  19   二〇二五年三月十九日                          center   30           bold
     * 20-25 （6 个空段）                                 -        -            spacer
     *  26   [签批表整页图 19.39x29.25cm + 标题同段]        center   -/36         合并段
     * </pre>
     *
     * <p>关键点：① 用**空段落**做纵向留白（不用 spacingBefore），保证单位/日期落到封面下部；
     * ② 签批表整页图与「郑XX井压裂工程设计」标题写在**同一段**；③ 封面之后**不再插目录**。
     */
    private void renderSourceCover(XWPFDocument doc, List<HtmlNode> roots, List<HtmlNode> preamble) {
        if (preamble == null || preamble.isEmpty()) return;
        try {
            List<HtmlNode> coverBlocks = new ArrayList<>();
            flattenCoverBlocks(preamble, coverBlocks);

            int textIdx = 0;
            boolean authTableTitleDone = false;
            String pendingAuthTableTitle = null;   // 「签批表标题」暂存，等遇到签批表整页图时合并进同一段
            for (HtmlNode n : coverBlocks) {
                if (n == null) continue;

                // ---- 图片块 ----
                if (containsImage(n)) {
                    HtmlNode img = firstImage(n);
                    if (img == null) continue;
                    // 签批表整页图：原稿把它与「郑58-5B-3平2井压裂工程设计」标题放在**同一段**。
                    if (isSignTableImage(img)) {
                        XWPFParagraph p = doc.createParagraph();
                        p.setAlignment(ParagraphAlignment.CENTER);
                        p.setSpacingBefore(0);
                        p.setSpacingAfter(0);
                        addPictureToParagraph(p, img, font("body"));
                        String title = (pendingAuthTableTitle != null && !pendingAuthTableTitle.isEmpty())
                                ? pendingAuthTableTitle : "";
                        if (!title.isEmpty()) {
                            FontSpec tf = cloneFontSpec(font("body"));
                            tf.bold = true;
                            tf.size = 36;                 // 原稿标题 run 为 sz=36
                            addRun(p, title, tf);
                            pendingAuthTableTitle = null;
                        }
                        authTableTitleDone = true;
                        continue;
                    }
                    // 宝石花图标：独立段落，居中。原稿该段只有 sz=52 的空 run + 图片。
                    XWPFParagraph p = doc.createParagraph();
                    p.setAlignment(ParagraphAlignment.CENTER);
                    p.setSpacingBefore(0);
                    p.setSpacingAfter(0);
                    addSpan(p, 52, "");                   // spacer run（sz=52），保持段落标记字号
                    addPictureToParagraph(p, img, font("body"));
                    continue;
                }

                // ---- 表格（HTML 版签批表）----
                if ("table".equalsIgnoreCase(n.name)) {
                    renderNodes(doc, java.util.Collections.singletonList(n));
                    continue;
                }

                String t = n.text();
                t = t == null ? "" : n.text();
                String trimmed = t.trim();

                // ---- 空段落：原稿用它们做封面纵向留白，必须原样保留 ----
                if (trimmed.isEmpty()) {
                    addCoverBlank(doc, null);
                    continue;
                }

                // 签批表标题（原稿与整页图**同段**，先暂存）
                if (isSignTableTitle(trimmed)) {
                    pendingAuthTableTitle = trimmed;
                    continue;
                }

                int idx = textIdx++;
                XWPFParagraph p = doc.createParagraph();
                p.setAlignment(coverAlignment(trimmed, idx));
                p.setSpacingBefore(0);
                p.setSpacingAfter(0);
                if (idx == 0) {
                    // 编号抬头所在段用 exact line=600 + afterLines=50（与原稿一致）
                    p.setSpacingAfter(120);
                }
                FontSpec fs = cloneFontSpec(font("body"));
                fs.bold = true;
                fs.size = coverFontSize(trimmed, idx);
                addRun(p, trimmed, fs);
                // 抬头段：段首留白（原稿在段首有一个空格 run，保持右侧缩进）
                if (idx == 0) {
                    addSpan(p, fs.size, " ");
                }

                // ---- 纵向留白节奏：源 HTML 已被 /v1/annotation/content 压平（无空段、无图），
                //      所以这里按原稿的块序列**程序化补齐** spacer，保证单位/日期落到封面下部。----
                switch (idx) {
                    case 0:
                        // 编号抬头后：图标段（独立输出在下方图片块之前的位置由图片块自己处理）
                        break;
                    case 1:
                        // 区块名后：原稿第 2 块 = 23 个空格 sz=36 的 spacer + 第 3 块空段
                        addCoverBlank(doc, 36, 23);
                        addCoverBlank(doc, null, 0);
                        break;
                    case 3:
                        // 水平井段说明后：原稿 8-16 共 9 个空段（把编制单位压到页面下部）
                        for (int i = 0; i < 9; i++) addCoverBlank(doc, null, 0);
                        break;
                    case 4:
                        // 编制单位后：原稿第 18 块 1 个空段
                        addCoverBlank(doc, null, 0);
                        break;
                    case 5:
                        // 日期后：原稿 20-25 共 6 个空段（签批表整页图另起一页前留白）
                        for (int i = 0; i < 6; i++) addCoverBlank(doc, null, 0);
                        break;
                    default:
                        break;
                }
            }

            // 兜底：签批表标题没找到对应图片时，单独输出，避免丢内容
            if (pendingAuthTableTitle != null && !pendingAuthTableTitle.isEmpty() && !authTableTitleDone) {
                XWPFParagraph p = doc.createParagraph();
                p.setAlignment(ParagraphAlignment.CENTER);
                FontSpec tf = cloneFontSpec(font("body"));
                tf.bold = true;
                tf.size = 36;
                addRun(p, pendingAuthTableTitle, tf);
            }

            if (PAGE_BREAK_AFTER_COVER) {
                XWPFParagraph br = doc.createParagraph();
                br.createRun().addBreak(BreakType.PAGE);
            }
        } catch (Throwable e) {
            log.error("渲染源文档封面失败，回退到模板封面: {}", e.getMessage());
            renderCoverFallback(doc);
        }
    }

    /** 空段落（封面纵向留白）。{@code size} 为 null 时用正文字号。 */
    private void addCoverBlank(XWPFDocument doc, Integer size) {
        addCoverBlank(doc, size, 0);
    }

    /** 空段落，可带若干个空格（原稿用空格撑段落标记字号来制造留白）。 */
    private void addCoverBlank(XWPFDocument doc, Integer size, int spaces) {
        XWPFParagraph p = doc.createParagraph();
        p.setAlignment(ParagraphAlignment.LEFT);
        p.setSpacingBefore(0);
        p.setSpacingAfter(0);
        FontSpec fs = cloneFontSpec(font("body"));
        if (size != null && size > 0) fs.size = size;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.max(0, spaces); i++) sb.append(' ');
        addRun(p, sb.toString(), fs);
    }

    /** 只加一个 run（用于 spacer / 尾随空格），字号给定。 */
    private void addSpan(XWPFParagraph p, int size, String text) {
        FontSpec fs = cloneFontSpec(font("body"));
        fs.size = size;
        addRun(p, text == null ? "" : text, fs);
    }

    /** 把 preamble 树压平成有序块列表（p / table / 含图片的容器）。 */
    private void flattenCoverBlocks(List<HtmlNode> nodes, List<HtmlNode> out) {
        if (nodes == null) return;
        for (HtmlNode n : nodes) {
            if (n == null) continue;
            String name = n.name == null ? "" : n.name.toLowerCase();
            if ("p".equals(name) || "table".equals(name) || name.startsWith("h")) {
                out.add(n);
            } else if (containsImage(n)) {
                out.add(n);
            } else if (!n.children.isEmpty() || !n.mixed.isEmpty()) {
                flattenCoverBlocks(n.children, out);
            } else {
                out.add(n);
            }
        }
    }

    /** 取子树里第一张 data:image 图片。 */
    private HtmlNode firstImage(HtmlNode n) {
        if (n == null) return null;
        if ("img".equalsIgnoreCase(n.name) && isDataImage(n)) return n;
        for (HtmlNode c : n.children) {
            HtmlNode r = firstImage(c);
            if (r != null) return r;
        }
        for (Object o : n.mixed) {
            if (o instanceof HtmlNode) {
                HtmlNode r = firstImage((HtmlNode) o);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 是否是「签批表整页图」（宽度 >= 15cm 的大图）。 */
    private boolean isSignTableImage(HtmlNode img) {
        double[] cm = explicitSizeCm(img);
        return cm != null && cm[0] >= 15.0;
    }

    /** 「郑58-5B-3平2井压裂工程设计」这类签批表标题（以「井压裂工程设计」结尾）。 */
    private static boolean isSignTableTitle(String t) {
        if (t == null) return false;
        String s = t.trim();
        return s.length() >= 8
                && (s.endsWith("井压裂工程设计") || s.endsWith("井压裂工程设计书"))
                && !s.contains("水力压裂");
    }

    /** 封面各行字号（按文本内容判定，避免依赖脆弱的 textIdx）。 */
    private int coverFontSize(String text, int idx) {
        String t = text == null ? "" : text.trim();
        if (t.contains("压裂工程设计") && t.contains("№")) return 21;                // 编号抬头
        if (t.contains("区块") && t.length() <= 20) return 48;                      // 区块名
        if (t.contains("设计书") && t.length() <= 40) return 44;                     // 设计书全名
        if (t.startsWith("（") && t.contains("水平井段")) return 28;                 // 水平井段说明
        if (t.contains("油田公司") || t.contains("研究院") || t.contains("分公司")) return 30; // 编制单位
        if (t.contains("〇") || (t.contains("年") && t.contains("月") && t.contains("日"))) return 30; // 日期
        return 28;
    }


    /** 源封面是纯文本段落（非容器、非图片、非表格）时返回 true。 */
    private boolean isPlainTextParagraph(HtmlNode n) {
        if (n == null) return false;
        String name = n.name == null ? "" : n.name.toLowerCase();
        if (!"p".equals(name) && !name.startsWith("h")) return false;
        if (containsImage(n)) return false;
        String t = n.text();
        return t != null && !t.trim().isEmpty();
    }

    /**
     * 封面文字对齐方式：原稿第 0 段（设计编号抬头）右对齐，其余居中。
     *
     * <p>见原文档 {@code <w:jc w:val="right"/>}：抬头在页面右上角。
     */
    private ParagraphAlignment coverAlignment(String text, int idx) {
        if (idx == 0 && text.contains("压裂工程设计")) {
            return ParagraphAlignment.RIGHT;
        }
        return ParagraphAlignment.CENTER;
    }

    /** 封面段前间距：让抬头与正文区块之间留白，贴近原稿的疏朗排版。 */
    private int coverSpacingBefore(int idx) {
        if (idx == 0) return 240;    // 设计编号抬头（顶部留白）
        if (idx == 1) return 480;    // 区块名（与抬头拉开）
        if (idx == 4) return 720;    // 编制单位（与井段说明拉开）
        return 120;
    }

    /**
     * 封面各行字号 —— 严格照抄原文档（半磅 half-points）：
     * <pre>
     *   #0 2025年压裂工程设计 № CMY-25-      默认   右对齐  加粗
     *   #1 沁水盆地郑庄区块郑试59井区         48     居中    加粗
     *   #2 郑58-5B-3平2井水力压裂…设计书     44     居中    加粗
     *   #3 （水平井段1379-2130m，长度751m）   28     居中    加粗
     *   #4 华北油田公司油气工艺研究院         30     居中    加粗
     *   #5 二〇二五年三月十九日               30     居中    加粗
     *   #6 郑58-5B-3平2井压裂工程设计        28     居中    加粗（签批表标题）
     * </pre>
     */
    private FontSpec coverTextFont(String text, int idx) {
        FontSpec fs = cloneFontSpec(font("body"));
        fs.bold = true;
        switch (idx) {
            case 0:
                // 编号抬头：原稿未显式设字号，沿用正文字号
                break;
            case 1:
                fs.size = 48;      // 区块名：封面最大字
                break;
            case 2:
                fs.size = 44;      // 设计书全名
                break;
            case 3:
                fs.size = 28;      // 水平井段说明
                break;
            case 4:
            case 5:
                fs.size = 30;      // 编制单位 / 日期
                break;
            default:
                fs.size = 28;      // 签批表标题等
                break;
        }
        return fs;
    }

    /** 复制一份字体规格，避免改动共享的 activeFonts 实例。 */
    private static FontSpec cloneFontSpec(FontSpec src) {
        FontSpec f = new FontSpec();
        f.eastAsia = src.eastAsia;
        f.ascii = src.ascii;
        f.hAnsi = src.hAnsi;
        f.size = src.size;
        f.bold = src.bold;
        f.color = src.color;
        f.shading = src.shading;
        f.outlineLevel = src.outlineLevel;
        f.alignment = src.alignment;
        f.firstLineIndent = src.firstLineIndent;
        return f;
    }

    /** 封面兜底：渲染失败时至少留一个分页，避免目录贴到页首。 */
    private void renderCoverFallback(XWPFDocument doc) {
        XWPFParagraph p = doc.createParagraph();
        p.createRun().addBreak(BreakType.PAGE);
    }

    /** 判断节点子树里是否含图片（含 {@code <div class="img-block"><img/></div>} 形态）。 */
    private static boolean containsImage(HtmlNode n) {
        if (n == null) return false;
        if ("img".equalsIgnoreCase(n.name)) return true;
        for (HtmlNode c : n.children) {
            if (containsImage(c)) return true;
        }
        return false;
    }

    /**
     * 封面签批表。
     *
     * <p>行结构两种形态：
     * <ul>
     *   <li>四列：{@code label | value | label2 | value2}（如「设计人 | ___ | 设计时间 | ___」）</li>
     *   <li>两列：{@code label | value}（如「设计单位 | 油气工艺研究院」），value 跨 3 列</li>
     * </ul>
     */
    private void renderSignTable(XWPFDocument doc, JsonNode reviewRows, JsonNode approvalRows,
                                 Map<String, String> ctx) {
        List<JsonNode> rows = new ArrayList<>();
        if (reviewRows != null && reviewRows.isArray()) {
            for (JsonNode r : reviewRows) rows.add(r);
        }
        if (approvalRows != null && approvalRows.isArray()) {
            for (JsonNode r : approvalRows) rows.add(r);
        }
        if (rows.isEmpty()) return;

        int cols = 4;
        XWPFTable table = doc.createTable(rows.size(), cols);
        applyTableBorders(table);
        ensureTblGrid(table, cols);
        FontSpec hdr = font("tableHeader");
        FontSpec cell = font("tableCell");

        for (int ri = 0; ri < rows.size(); ri++) {
            JsonNode r = rows.get(ri);
            XWPFTableRow row = table.getRow(ri);
            String l1 = resolve(strField(r, "label"), ctx);
            String v1 = resolve(strField(r, "value"), ctx);
            String l2 = resolve(strField(r, "label2"), ctx);
            String v2 = resolve(strField(r, "value2"), ctx);

            setCell(row, 0, l1, hdr, true);
            if (l2 == null) {
                // 两列形态：value 跨 col1~col3
                setCell(row, 1, v1, cell, false);
                setCell(row, 2, "", cell, false);
                setCell(row, 3, "", cell, false);
                mergeRow(row, 1, 3);
            } else {
                setCell(row, 1, v1, cell, false);
                setCell(row, 2, l2, hdr, true);
                setCell(row, 3, v2, cell, false);
            }
        }
        doc.createParagraph();
    }

    private String strField(JsonNode r, String key) {
        if (r == null) return null;
        JsonNode v = r.get(key);
        if (v == null || v.isNull()) return null;
        String s = v.asText();
        return (s == null || s.isEmpty()) ? null : s;
    }

    /** 横向合并一行内的 [from, to] 列。 */
    private void mergeRow(XWPFTableRow row, int from, int to) {
        setGridSpan(row, from, to);
    }

    /**
     * 用 {@code gridSpan} 做横向合并（POI 3.16 无 {@code XWPFTableCell.setGridSpan}）。
     * 只有起始格带 gridSpan，其余被合并的格子清空内容。
     */
    private void setGridSpan(XWPFTableRow row, int from, int to) {
        try {
            XWPFTableCell first = row.getCell(from);
            if (first == null) return;
            CTTcPr tcPr = first.getCTTc().isSetTcPr() ? first.getCTTc().getTcPr() : first.getCTTc().addNewTcPr();
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTHMerge hm =
                    tcPr.isSetHMerge() ? tcPr.getHMerge() : tcPr.addNewHMerge();
            hm.setVal(STMerge.RESTART);
            for (int ci = from + 1; ci <= to; ci++) {
                XWPFTableCell c = row.getCell(ci);
                if (c == null) continue;
                CTTcPr p2 = c.getCTTc().isSetTcPr() ? c.getCTTc().getTcPr() : c.getCTTc().addNewTcPr();
                org.openxmlformats.schemas.wordprocessingml.x2006.main.CTHMerge hm2 =
                        p2.isSetHMerge() ? p2.getHMerge() : p2.addNewHMerge();
                hm2.setVal(STMerge.CONTINUE);
                // 清空被合并格
                for (XWPFParagraph cp : c.getParagraphs()) {
                    for (int i = cp.getRuns().size() - 1; i >= 0; i--) {
                        cp.removeRun(i);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("设置横向合并失败: {}", e.getMessage());
        }
    }

    private void setCell(XWPFTableRow row, int idx, String text, FontSpec fs, boolean shade) {
        XWPFTableCell cell = row.getCell(idx);
        if (cell == null) {
            cell = row.createCell();
        }
        if (cell.getParagraphs().isEmpty()) {
            cell.addParagraph();
        }
        XWPFParagraph p = cell.getParagraphs().get(0);
        p.setSpacingAfter(0);
        p.setSpacingBefore(0);
        // 清掉默认空 run
        for (int i = p.getRuns().size() - 1; i >= 0; i--) {
            p.removeRun(i);
        }
        if (text != null && !text.isEmpty()) {
            addRun(p, text, fs);
        }
        if (shade) {
            shadeCell(cell, fs != null && fs.shading != null ? fs.shading : DEFAULT_HEADER_SHADING);
        }
    }

    /* ============================================================
     *  4) 目录（TOC 域）
     * ============================================================ */

    /**
     * 插入 TOC 域。
     *
     * <p><b>重要</b>：Word 的目录是「域」，页码在导出时无法计算。用户打开文档后需要
     * 在目录上右键 →「更新域」→「更新整个目录」（或按 F9），才能看到页码。
     * 生成的 XML 里已带 TOC 开关（大纲 1-3 级 + 超链接 + 隐藏非打印字符 + 使用大纲级别），
     * 所以只要标题带大纲级别就能收录。
     *
     * <p>域结果里<b>预置目录条目</b>（各章标题 + 制表位 + 占位页码），
     * 避免出现「此处将生成目录（按 F9 更新）」这种占位文本 —— 那种文本会真的
     * 打印到正式文档上，看起来像未完成品。预置条目按 F9 后会被 Word 重算的整体替换。
     */
    private void renderTableOfContents(XWPFDocument doc, Integer depth) {
        try {
            FontSpec titleFont = font("heading2");

            // 目录段落不直接 createParagraph() 挂到文档 —— 正文已经渲染完，
            // 直接追加会跑到全文最后。这里先建到缓冲区，再由 doExport 插到封面之后。
            this.tocBuffer = new ArrayList<>();

            // 目录标题
            XWPFParagraph title = newParagraph(doc);
            title.setAlignment(ParagraphAlignment.CENTER);
            title.setSpacingBefore(120);
            title.setSpacingAfter(180);
            title.setSpacingBetween(1.0, LineSpacingRule.AUTO);
            addRun(title, "目  录", titleFont);

            // TOC 域开关：TOC o "1-3" h z u（用 char 拼装，避免 Java 转义符问题）
            int d = (depth == null || depth <= 0) ? 3 : depth;
            String instr = "TOC " + (char) 92 + "o " + (char) 34 + "1-" + d + (char) 34 + " "
                    + (char) 92 + "h " + (char) 92 + "z " + (char) 92 + "u";
            FontSpec tocFont = font("tableOfContents");

            XWPFParagraph p = newParagraph(doc);
            p.setSpacingAfter(0);
            p.setSpacingBetween(1.0, LineSpacingRule.AUTO);
            addFieldChar(p, STFldCharType.BEGIN, tocFont);
            addInstrText(p, instr, tocFont);
            addFieldChar(p, STFldCharType.SEPARATE, tocFont);

            // 域结果：真实章节标题（页码待 F9 更新）
            List<String> entries = this.pendingTocEntries;
            if (entries == null || entries.isEmpty()) {
                // 没拿到章节结构时给一句中性提示，不写操作指引
                addRun(p, "（目录将在打开文档后自动生成）", tocFont);
            } else {
                boolean first = true;
                for (String entry : entries) {
                    if (!first) {
                        p = newParagraph(doc);
                    }
                    first = false;
                    p.setSpacingAfter(0);
                    // 目录条目必须紧凑：默认行距（模板 Normal 样式带 360 twips）会把
                    // 30+ 条目录撑得极高，且第 3 页末尾紧跟正文分页符 → 大半页空白。
                    //
                    // 行距固定 14pt（≈4.9mm）：实测 36 条目录在 A4 上排到第 2 页约 300pt 处，
                    // 两页装完、第 2 页下半留白 —— 这是正常目录的样子。
                    // 曾试过压到 13pt 想挤进一页：实测第一页仍排到 755pt（已贴页脚），
                    // 36 条无论如何装不下，再压只会伤可读性，故不再尝试单页。
                    p.setSpacingBefore(0);
                    p.setSpacingBetween(1.0, LineSpacingRule.AUTO);
                    p.setSpacingBetween(14.0, LineSpacingRule.EXACT);
                    // 层级缩进：一级顶格加粗，二级缩进一档，三级再缩一档
                    // （前缀 §1§ = 二级、§2§ = 三级，不对外可见）
                    int level = 0;
                    String text = entry;
                    if (text.startsWith("§1§")) {
                        level = 1;
                        text = text.substring(3);
                    } else if (text.startsWith("§2§")) {
                        level = 2;
                        text = text.substring(3);
                    }
                    boolean level2 = level > 0;
                    // 缩进必须显式写全首行/左缩进：模板 TOC 样式自带左缩进，
                    // 只设 setIndentationLeft 会继承首行缩进 → 条目被推成两行，
                    // 目录溢出到第 3 页（实测）。
                    p.setIndentationFirstLine(level > 0 ? 240 * level : 0);
                    p.setIndentationLeft(level > 0 ? 480 * level : 0);
                    p.setIndentationRight(0);
                    XWPFRun er = p.createRun();
                    // 一级条目：目录字号 + 加粗；二级 / 三级：目录字号 + 缩进
                    applyFont(er, tocFont);
                    if (!level2) er.setBold(true);
                    er.setText(text);
                }
            }
            addFieldChar(p, STFldCharType.END, tocFont);

            // 目录后分页
            XWPFParagraph br = newParagraph(doc);
            br.createRun().addBreak(BreakType.PAGE);
            log.info("目录域已构建: {}，预置条目 {} 条，段落 {} 个", instr,
                    entries == null ? 0 : entries.size(), this.tocBuffer.size());
        } catch (Throwable e) {
            this.tocBuffer = null;
            log.error("构建目录失败（跳过目录）: {}", e.getMessage());
        }
    }

    /**
     * 建一个「尚未挂到文档上」的段落，并记进 {@link #tocBuffer}。
     *
     * <p>POI 3.16 的 {@code XWPFDocument.createParagraph()} 只做追加，且在空 body 上会抛
     * {@code document must have a body}；而目录必须出现在<b>封面之后</b>。所以先造出游离段落
     * （对应一个独立的 {@code <w:p>} XML 元素，还未进 document.xml），填完内容后再统一插回 body。
     */
    private XWPFParagraph newParagraph(XWPFDocument doc) {
        XWPFParagraph p = new XWPFParagraph(CTP.Factory.newInstance(), doc);
        this.tocBuffer.add(p);
        return p;
    }

    /**
     * 把缓冲区里的游离段落取出来，用于插回 body。
     *
     * <p>游离段落的 {@code getCTP()} <b>就是</b>那一个 {@code <w:p>} 本身（不是它的子节点），
     * 所以直接把段落对象当作 body 元素插入即可，无需再做换壳。
     */
    private List<IBodyElement> drainTocBuffer() {
        if (this.tocBuffer == null || this.tocBuffer.isEmpty()) return null;
        List<IBodyElement> out = new ArrayList<>(this.tocBuffer);
        this.tocBuffer = null;
        return out;
    }

    /**
     * 把若干段落插到 body 的顶层第 {@code index} 个元素位置
     * （{@code index} 小于 0 或越界则追加到末尾）。
     *
     * <h3>为什么不用 {@code getBodyElements().addAll(...)}</h3>
     * POI 3.16 的 {@code getBodyElements()} 返回的是
     * {@code Collections.unmodifiableList(...)} —— 直接 addAll 会抛
     * {@code UnsupportedOperationException}（实测踩过）。
     *
     * <h3>为什么也不逐个 {@code insertNewParagraph()}</h3>
     * 那样要维护光标、逐个写 run，等于把已建好的段落再抄一遍。这里改在 OOXML 层重排：
     * 把所有顶层元素（{@code w:p} / {@code w:tbl}）按「前部 + 目录段 + 后部」重新
     * {@code setPArray} / {@code setTblArray}。
     *
     * <p><b>关键</b>：{@code index} 的口径必须与 {@link #countBodyTopElements} 一致
     * —— 顶层元素顺序，不跳过表格。早先用 {@code getBodyElements().size()} 当口径，
     * 封面结尾的签批表（{@code w:tbl}）不计入，导致目录被插到「一、基础数据」之后，
     * 下一页顶部就多出一个游离的大标题（实测）。
     *
     * @return 实际插入位置
     */
    private int insertElementsAtBodyIndex(XWPFDocument doc, int index, List<IBodyElement> elements) {
        CTBody body = doc.getDocument().getBody();
        // ⚠️ 绝不能 setPArray/setTblArray 重建「分离的两个数组」——
        //    CTBody 里的 w:p 与 w:tbl 原本是**交错**的，分开存成两个数组后 XML
        //    会变成「所有段落在前、所有表格在后」：实测目录之后的 19 张表全部被
        //    搬到正文末尾（附图之后），表格与标题彻底错位。
        //    正确做法：按 XML 顺序取顶层子元素快照 → 从 body 清空 → 按快照顺序
        //    addNewP/addNewTbl 重建，目录元素插到下标的原位置。
        List<org.apache.xmlbeans.XmlObject> snapshot = new ArrayList<>();
        for (org.apache.xmlbeans.XmlObject o : body.selectPath("./*")) {
            if (o instanceof org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr) continue;
            snapshot.add(o);
        }
        int at = index < 0 ? snapshot.size() : Math.min(index, snapshot.size());

        List<CTP> tocPs = new ArrayList<>();
        for (IBodyElement el : elements) {
            if (el instanceof XWPFParagraph) tocPs.add((CTP) ((XWPFParagraph) el).getCTP().copy());
        }

        // ⚠️ 顺序关键：必须**先拷贝、后清空**。若先 removeP/removeTbl 再 copy，
        //    被摘除的节点已 detach，copy() 直接抛 XmlValueDisconnectedException（实测）。
        List<org.apache.xmlbeans.XmlObject> ordered = new ArrayList<>(snapshot.size() + tocPs.size());
        for (org.apache.xmlbeans.XmlObject o : snapshot.subList(0, at)) ordered.add(o.copy());
        ordered.addAll(tocPs);
        for (org.apache.xmlbeans.XmlObject o : snapshot.subList(at, snapshot.size())) ordered.add(o.copy());

        // 清空顶层子元素（保留末尾 sectPr：它不参与顺序，清空后仍挂在 body 上）
        for (int k = body.sizeOfPArray() - 1; k >= 0; k--) body.removeP(k);
        for (int k = body.sizeOfTblArray() - 1; k >= 0; k--) body.removeTbl(k);

        for (org.apache.xmlbeans.XmlObject copy : ordered) {
            if (copy instanceof CTP) {
                body.addNewP().set(copy);             // 已离线，直接填充，不再二次 copy
            } else if (copy instanceof org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl) {
                body.addNewTbl().set(copy);
            }
        }
        int pBefore = at;

        // 内存里的 bodyElements 缓存已被我们改乱 → 换成按 XML 顺序重建的新列表。
        // getBodyElements() 返回的是不可变视图，只能靠反射替换字段。
        try {
            java.lang.reflect.Field f = XWPFDocument.class.getDeclaredField("bodyElements");
            f.setAccessible(true);
            f.set(doc, buildElementsFromBody(doc));
        } catch (Throwable e) {
            log.warn("刷新 bodyElements 缓存失败（目录已写入 XML，不影响导出）: {}", e.toString());
        }
        return pBefore;
    }

    /** 按 body 的 XML 顺序重建 {@code IBodyElement} 列表（段落 / 表格交错也能保序）。 */
    private List<IBodyElement> buildElementsFromBody(XWPFDocument doc) {
        List<IBodyElement> out = new ArrayList<>();
        for (org.apache.xmlbeans.XmlObject o : doc.getDocument().getBody().selectPath("./*")) {
            if (o instanceof CTP) out.add(new XWPFParagraph((CTP) o, doc));
            else if (o instanceof org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl) {
                out.add(new XWPFTable(
                        (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl) o, doc));
            }
        }
        return out;
    }

    /**
     * 生成目录预置条目（按模板骨架的编号形态判定层级）。
     *
     * <p>模板骨架 {@code sections} 是**扁平**的（没有 children），一级 / 二级只能靠
     * 标题自身的编号识别：
     * <pre>
     * 一、基础数据          → 一级（中文数字 + 、）
     * 1、基本数据           → 二级（阿拉伯数字 + 、）
     * （1）xxx             → 三级
     * </pre>
     * 二级 / 三级条目带 {@code §1§} 前缀用于缩进，不对外可见。
     */
    private List<String> buildTocEntries(List<JsonNode> sections, List<HtmlNode> roots) {
        List<String> out = new ArrayList<>();
        try {
            for (JsonNode s : sections) {
                JsonNode tn = s.get("title");
                String t = tn == null || tn.isNull() ? null : tn.asText();
                if (t == null || t.trim().isEmpty()) continue;
                String title = t.trim();
                if (title.matches("^[一二三四五六七八九十]+、.*")) {
                    out.add(title);                       // 一级
                } else {
                    out.add("§1§" + title);               // 二级
                }
            }
        } catch (Throwable e) {
            log.warn("生成目录条目失败（忽略）: {}", e.toString());
        }
        return out;
    }

    /**
     * 从已渲染的正文里抽取目录条目，产出「与左侧章节导航完全同构」的三级条目。
     *
     * <p><b>判据从「字号 + 编号形态」改成「大纲级别（outlineLvl）」</b>。
     *
     * <p>旧实现只比对 run 字号：凡是「整段统一字号 + 形如 1、/（1）」的段落都收进目录。
     * 但正文里的编号列表（「2、化工原材料准备」「（1）支撑剂准备」「（4）压裂施工现场必须有…」）
     * 恰恰也是二级字号 32，于是被大批误收进目录 —— 这就是「目录条目和左侧标题对不上、
     * 还多出一大串正文句子」的根因（实测 2715 段正文里 20+ 条被误收）。
     *
     * <p>现在改为读段落自己的 {@code w:outlineLvl}：这个属性只在
     * {@link #renderSkeletonHeading}（模板骨架）与 {@link #renderHeading}（认领到模板的
     * 正文标题）里被显式写入，普通正文段落根本没有，天然不会进目录。
     * 同时它也就是 Word「更新域」时的收录依据，两者口径一致。
     *
     * @return 一级条目原样，二级带 {@code §1§} 前缀，三级带 {@code §2§} 前缀
     */
    private List<String> buildTocEntriesFromDoc(XWPFDocument doc) {
        List<String> out = new ArrayList<>();
        try {
            for (XWPFParagraph p : doc.getParagraphs()) {
                try {
                    int lvl = outlineLevelOf(p);
                    if (lvl < 0 || lvl > 2) continue;            // 未设大纲级别 / 超过三级 → 非章节标题
                    String text = p.getText() == null ? "" : p.getText().trim()
                            .replaceAll("[\\s\\u3000]+", " ");
                    if (text.isEmpty()) continue;
                    // 目录标题自身（「目  录」）不要进条目
                    if (text.replaceAll("\\s+", "").equals("目录")) continue;
                    // 图题 / 表题不是章节，混进目录会让结构看起来多一层
                    if (isFigureCaptionText(text)) continue;
                    // 只有正文里一颗游标都没有的「空壳标题」才丢；短标题（如「1、安全」）必须保留，
                    // 旧实现的 length>40 门槛会把「十、附图及附表」这类正常标题误杀。
                    if (text.length() > 80) continue;
                    out.add(lvl == 0 ? text : ("§" + lvl + "§" + text));
                } catch (org.apache.xmlbeans.impl.values.XmlValueDisconnectedException dex) {
                    // 节点已被「图片归位」等步骤搬离原位，XML 句柄失效 → 跳过这一段
                }
            }
        } catch (Throwable e) {
            log.warn("从正文抽取目录条目失败（忽略）: {}", e.toString());
        }
        return out;
    }

    /** 读段落的 {@code w:outlineLvl}（0 起）；没设置返回 -1。 */
    private static int outlineLevelOf(XWPFParagraph p) {
        try {
            CTPPr pPr = p.getCTP() == null ? null : p.getCTP().getPPr();
            if (pPr == null || !pPr.isSetOutlineLvl()) return -1;
            return pPr.getOutlineLvl().getVal().intValue();
        } catch (Throwable e) {
            return -1;
        }
    }

    private void addFieldChar(XWPFParagraph p, STFldCharType.Enum type, FontSpec fs) {
        XWPFRun r = p.createRun();
        applyFont(r, fs);
        r.getCTR().addNewFldChar().setFldCharType(type);
    }

    private void addInstrText(XWPFParagraph p, String instr, FontSpec fs) {
        XWPFRun r = p.createRun();
        applyFont(r, fs);
        r.getCTR().addNewInstrText().setStringValue(instr);
    }

    /* ============================================================
     *  5) 正文：模板骨架 × 编辑器内容合并
     * ============================================================ */

    /**
     * 按模板章节骨架输出正文。
     *
     * <p>合并规则：
     * <ol>
     *   <li>用编辑器 HTML 里的 h1~h6 文本，按「编号+标题」模糊匹配到模板章节 key；</li>
     *   <li>命中章节 → 先输出模板标题（带大纲级别，保证进目录），再输出该章节下的正文块；</li>
     *   <li>未命中章节 → 只输出模板标题 + 一个「（本节内容待补充）」占位段；</li>
     *   <li>编辑器里有、模板里没有的章节 → 追加在末尾（不丢用户内容）。</li>
     * </ol>
     */
    /** 最长公共子串长度（用于「小节名 ↔ 模板标题」的宽松匹配）。 */
    private static int commonRun(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return 0;
        int best = 0;
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                if (a.charAt(i - 1) == b.charAt(j - 1)) {
                    cur[j] = prev[j - 1] + 1;
                    if (cur[j] > best) best = cur[j];
                } else {
                    cur[j] = 0;
                }
            }
            int[] tmp = prev; prev = cur; cur = tmp;
        }
        return best;
    }

    /**
     * 把某个模板章节正文里「其实属于后面某章」的小节内容切片转交出去。
     *
     * <p>背景：源 Word 常把本该独立成章的整块内容（尤其「泵注程序」及其表格）
     * 塞进上一章的正文，只用一个无编号小标题（如「施工泵注程序」）分隔。
     * 而模板里这块内容有自己的章节（如「六、各级施工主压裂泵注程序设计」）。
     *
     * <p>做法：在 {@code body} 里找到第一个「短文本块」，其文本（去掉引号后）
     * 能匹配到某个**尚未渲染**的后续章节标题；从该块起截断，交给
     * {@code pendingBodies}，返回剩余的前半段。
     *
     * @return 本层应当渲染的正文（转交出去的尾巴已从返回值里去掉）
     */
    private List<HtmlNode> routeToSection(String curTitle, List<HtmlNode> body,
                                          java.util.Map<String, List<HtmlNode>> pendingBodies,
                                          ContentModel model,
                                          java.util.Set<String> remainingTitles) {
        if (body == null || body.isEmpty()) return body;
        if (remainingTitles == null || remainingTitles.isEmpty()) return body;
        for (int i = 0; i < body.size(); i++) {
            HtmlNode n = body.get(i);
            String t = n.text();
            if (t == null) continue;
            t = t.trim();
            // 只认「短小、像小节标题」的块
            if (t.length() < 3 || t.length() > 30) continue;
            if (t.endsWith("。") || t.endsWith("：") || t.endsWith("；") || t.contains("，")) continue;
            String key = norm(t);
            // 只对「无编号」小节做上提。
            // 带编号的块（1、/（1）/一、）本身就是当前章节内部的小节体系，
            // 若参与匹配会误伤（实测「1、压裂施工设备及工具」被公共子串
            // 「压裂施工」拉到「五、压裂施工步骤」，32 块正文被错搬）。
            // 注意：norm() 会剥掉开头的编号，所以这里必须用**原始文本** t 判前缀。
            if (t.matches("^[0-9０-９一二三四五六七八九十]+\\s*[、.．].*")
                    || t.matches("^[（(]\\s*[0-9０-９一二三四五六七八九十]+\\s*[)）].*")
                    || t.matches("^第\\s*[0-9０-９一二三四五六七八九十]+\\s*[段步次层级].*")) {
                continue;
            }
            // 找到匹配「后续模板章节标题」的目标。
            // 匹配放宽到「共享 4 字以上公共后缀/子串」，因为源文档的小节名与模板标题
            // 常常不同文（如小节「施工泵注程序」 vs 模板「各级施工主压裂泵注程序设计」，
            // 二者共同点是「泵注程序」）。保守起见要求公共子串 >= 4 字且占小节名一半以上。
            String target = null;
            for (String cand : model.templateTitleKeys) {
                if (cand.isEmpty()) continue;
                if (!remainingTitles.contains(cand)) continue;   // 只允许向前转交
                if (cand.equals(key)) { target = cand; break; }
                if (commonRun(key, cand) >= Math.max(4, key.length() / 2)) { target = cand; break; }
            }
            if (target == null) continue;
            if (norm(curTitle).equals(target)) continue;   // 不能转交给自己
            // 切片范围：
            //  · 普通小节标题（「施工泵注程序」）→ 本块 + 之后所有块（原行为，标题下面
            //    跟着的整段内容都属于它）；
            //  · 「编号条目」式小标题（「2、化工原材料准备」）→ 只转交**同编号序列的连续条目**。
            //    实测模板固定文案里 (一)作业队负责 的正文是「1、通井… 2、洗煤… 3、… 4、…
            //    5、射孔…」，紧接其后是 (二)压裂队负责 的「1、压裂施工设备…2、化工原材料准备」。
            //    若按「切到末尾」，会把 (二)/(三) 的正文全部搬给「压裂队负责」，而且后面
            //    再遇到 (二) 标题时因同名去重被丢弃，导致三个责任方小节全部只剩标题。
            List<HtmlNode> tail = new ArrayList<>();
            List<HtmlNode> rest;
            if (t.matches("^[0-9０-９]+\\s*[、.．].*")) {
                for (int j = i; j < body.size(); j++) {
                    String tj = body.get(j).text() == null ? "" : body.get(j).text().trim();
                    // 遇到下一个责任方/上级小节标题就停（(一)(二)(三)、（1）、一、）
                    if (j > i && (tj.matches("^[（(]\\s*[0-9０-９一二三四五六七八九十]+\\s*[)）].*")
                            || tj.matches("^[一二三四五六七八九十百]+\\s*、.*")
                            || semanticTarget(tj) != null)) {
                        break;
                    }
                    tail.add(body.get(j));
                }
                rest = new ArrayList<>(body);
                rest.subList(i, i + tail.size()).clear();
            } else {
                tail = new ArrayList<>(body.subList(i, body.size()));
                rest = new ArrayList<>(body.subList(0, i));
            }
            pendingBodies.put(target, tail);
            log.debug("小节上提: '{}' 起 {} 块 → 章节 '{}'", t, tail.size(), target);
            return rest;
        }
        return body;
    }

    /**
     * 图片归位：把「孤立的图片段」搬到它最近的图题之后。
     *
     * <p>背景：编辑器 HTML 里图片常常不带图注（图题是一段独立文本），
     * 或者图注与图片之间隔着若干段正文，导致渲染后图片脱离图题、堆在文末。
     *
     * <p>做法：单趟扫描 body，记录最近一次出现的「图题段」（以
     * {@code 图N/附图N/表N/表N xxx} 开头的短段）。遇到「纯图片段」（含图且无文字、
     * 或仅含占位图注）时：
     * <ul>
     *   <li>若该图题下方已有图片 → 删除重复的图片段；</li>
     *   <li>否则把图片段整体搬到该图题段之后。</li>
     * </ul>
     * 只在「图片段落在图题之后很远」时才搬，避免扰动正常顺序。
     */
    private void reanchorImages(XWPFDocument doc) {
        try {
            // ── 为什么用底层 CTP 数组搬移 ──
            // POI 3.16 的 XWPFDocument.setParagraph(p, pos) 不是「插入」而是「覆盖」：
            //     paragraphs.set(pos, p); ctBody.setPArray(pos, p.getCTP());
            // 两条后果都很致命：
            //   1) setPArray 会把原 pos 处的 CTP 对象销毁 → 之后任何持有的旧句柄抛
            //      XmlValueDisconnectedException（实测图片归位中途中断）；
            //   2) XWPFDocument 的 paragraphs / bodyElements 缓存不同步，removeBodyElement
            //      之后残留在 XML 里的 CTP 会让后续 write() 抛 NPE（实测批注整批丢失）。
            // 因此这里改为「按下标取 CTP → removeP → insertNewP → 复制元素」的纯 XML 操作，
            // 全程不经过 POI 的缓存列表，也不会破坏任何已存在的 CTP 对象。
            CTBody body = doc.getDocument().getBody();
            int n = body.sizeOfPArray();
            if (n < 2) return;

            java.util.List<Integer> imgIdx = new ArrayList<>();     // 含图段落下标
            java.util.List<Integer> capIdx = new ArrayList<>();     // 图题/表题段落下标
            // 说明：capIdx 会同时收录「图N …」和「表N …」（isFigureCaptionText 两者都认）。
            // 这是有意为之——编辑器里图片块可能排在表题后面，我们要能把它搬回去。

            for (int i = 0; i < n; i++) {
                CTP ctp = body.getPArray(i);
                if (hasPicture(ctp)) {
                    imgIdx.add(i);
                } else {
                    String t = ctpText(ctp).trim();
                    if (isFigureCaptionText(t)) {
                        capIdx.add(i);
                    }
                }
            }
            if (imgIdx.isEmpty() || capIdx.isEmpty()) return;

            // ── 配对策略：每张图跟着「与它锚点文本相同的那个图题」 ──
            // 之前用「第 k 张图 ↔ 第 k 个图题」顺序硬配对是错的：图题集合里混着 12 个表题
            // （isFigureCaptionText 也认「表…」），导致图片被搬到表格后面。
            // 图片段落的上下文文本（编辑器写入时放在 alt/邻近段落）才是可靠依据。
            int moved = 0;
            for (int k = 0; k < imgIdx.size(); k++) {
                int imgPos = findPicParagraph(body, k);
                if (imgPos < 0) continue;
                String hint = imageHint(body, imgPos);
                if (hint.isEmpty()) continue;
                int capPos = findCaptionParagraph(body, norm(hint));
                if (capPos < 0) continue;
                if (imgPos == capPos + 1) continue;              // 已就位
                // 🔴 守卫：绝不把图片往后搬。
                // 归位的本意是「图片被编辑器甩到章节末尾时搬回图题下方」，即
                // imgPos > capPos+1 的情形。若 imgPos < capPos，说明图片本来就在
                // 锚点之前（很可能中间隔着表格），这时候往后搬会把
                // 「图在表上」的结构改成「图在表下」——正是用户报的问题。
                if (imgPos < capPos) {
                    log.debug("图片归位跳过（图片已在锚点之前）：第 {} 张 imgPos={} capPos={}",
                            k + 1, imgPos, capPos);
                    continue;
                }
                if (!moveCtp(body, imgPos, capPos + 1)) continue;
                moved++;
                log.debug("图片归位：第 {} 张 ← 锚点『{}』", k + 1, hint);
            }
            if (moved > 0) {
                log.info("图片归位完成，共搬移 {} 张（共 {} 图 / {} 图题）",
                        moved, imgIdx.size(), capIdx.size());
            }
        } catch (Throwable e) {
            log.warn("图片归位失败（忽略）: {}", e.toString());
            for (StackTraceElement se : e.getStackTrace()) {
                if (se.getClassName().contains("WordExportService")) {
                    log.warn("  抛出点: {}.{}:{}", se.getClassName(), se.getMethodName(), se.getLineNumber());
                    break;
                }
            }
        }
    }

    /** 取「第 idx 个含图段落」在 body 里的当前下标（0 起）。 */
    private static int findPicParagraph(CTBody body, int idx) {
        int seen = -1;
        for (int i = 0; i < body.sizeOfPArray(); i++) {
            if (hasPicture(body.getPArray(i))) {
                seen++;
                if (seen == idx) return i;
            }
        }
        return -1;
    }

    /** 取「归一化文本等于 capKey 的图题段落」在 body 里的当前下标。 */
    private static int findCaptionParagraph(CTBody body, String capKey) {
        if (capKey == null || capKey.isEmpty()) return -1;
        for (int i = 0; i < body.sizeOfPArray(); i++) {
            CTP ctp = body.getPArray(i);
            if (hasPicture(ctp)) continue;
            String t = ctpText(ctp).trim();
            // 只匹配图题，不匹配表题（理由见 isTableCaptionText）
            if (isFigureCaptionText(t) && !isTableCaptionText(t) && norm(t).equals(capKey)) return i;
        }
        return -1;
    }

    /**
     * 取图片段落的「锚点文本」——即这张图归属的图题/表题文本。
     *
     * <p>编辑器写入图片块时的结构是「&lt;div class="img-block"&gt;&lt;img alt="X"&gt;&lt;/div&gt;」，
     * 其中 {@code alt} 就是 OCR/锚点匹配得到的上下文。导出时该值会落到图片段落的
     * 描述文字或紧邻的段落里，因此先在本段找，再往上/往下各看 2 段。
     *
     * @return 锚点文本（可能为空，表示无法判定归属）
     */
    private static String imageHint(CTBody body, int imgPos) {
        // 1) 本段自身的非图文本
        String own = ctpText(body.getPArray(imgPos)).trim();
        if (isFigureCaptionText(own) && !isTableCaptionText(own)) return own;
        // 2) 向上找最近的图题/表题（图片一般紧跟图题之后）
        for (int i = imgPos - 1; i >= Math.max(0, imgPos - 3); i--) {
            CTP c = body.getPArray(i);
            if (hasPicture(c)) continue;
            String t = ctpText(c).trim();
            // 🔴 表题不能当锚点：见 reanchorImages 里 «图必须在表上» 的说明
            if (isFigureCaptionText(t) && !isTableCaptionText(t)) return t;
        }
        // 3) 向下找（图题在图片之后的情形）
        for (int i = imgPos + 1; i < Math.min(body.sizeOfPArray(), imgPos + 4); i++) {
            CTP c = body.getPArray(i);
            if (hasPicture(c)) continue;
            String t = ctpText(c).trim();
            if (isFigureCaptionText(t) && !isTableCaptionText(t)) return t;
        }
        return "";
    }

    /**
     * 把 body 里第 {@code from} 个段落搬到第 {@code to} 个位置（纯 XML 操作）。
     *
     * <p>下标语义统一为「getPArray 下标」：相当于先取出第 from 个 CTP 并从数组摘除，
     * 再插到「原数组的第 to 位」之前。因此「插到第 cap 位之后」应传 {@code cap + 1}。
     * 摘除时只删 wrapper 里的那个元素对象，不销毁 CTP 节点本身，故不会 detach。
     *
     * @return 是否真的搬移了（下标越界 / 原地不动时返回 false）
     */
    private static boolean moveCtp(CTBody body, int from, int to) {
        int n = body.sizeOfPArray();
        if (from < 0 || from >= n) return false;
        if (to < 0 || to > n) return false;
        if (to == from || to == from + 1) return false;      // 原地不动
        // ⚠️ 顺序关键：必须先把节点内容「深拷贝」到离线的临时节点，
        //    再 removeP。若反过来（先 removeP 后 set），被摘除的节点已经 detach，
        //    fresh.set(node) 会抛 XmlValueDisconnectedException（实测 1592 行）。
        CTP node = (CTP) body.getPArray(from).copy();
        body.removeP(from);
        int insert = (to > from) ? to - 1 : to;              // 摘除后下标前移一位
        if (insert < 0 || insert > body.sizeOfPArray()) return false;
        CTP fresh = body.insertNewP(insert);
        fresh.set(node);                                     // 用离线副本填充新节点
        return true;
    }

    /** 段落里是否含图片（CTP 版，纯 XML，不依赖 POI 段落句柄）。 */
    private static boolean hasPicture(CTP ctp) {
        if (ctp == null) return false;
        if (ctp.sizeOfRArray() > 0) {
            for (CTR r : ctp.getRArray()) {
                if (r.sizeOfDrawingArray() > 0 || r.sizeOfPictArray() > 0) return true;
            }
        }
        return false;
    }

    /** 取段落纯文本（CTP 版，按 XML 出现顺序拼接，不依赖 POI 段落句柄）。 */
    private static String ctpText(CTP ctp) {
        if (ctp == null) return "";
        StringBuilder sb = new StringBuilder();
        for (CTR r : ctp.getRArray()) {
            for (CTText t : r.getTArray()) {
                if (t.getStringValue() != null) sb.append(t.getStringValue());
            }
        }
        return sb.toString();
    }

    /** 段落里是否含图片。 */
    private static boolean hasPicture(XWPFParagraph p) {
        if (p == null || p.getRuns() == null) return false;
        for (XWPFRun r : p.getRuns()) {
            if (r.getEmbeddedPictures() != null && !r.getEmbeddedPictures().isEmpty()) return true;
            if (r.getCTR() != null && r.getCTR().sizeOfDrawingArray() > 0) return true;
            if (r.getCTR() != null && r.getCTR().sizeOfPictArray() > 0) return true;
        }
        return false;
    }

    /** 段文本是否是图题/表题（如「图1 郑试55井测井组合成果图」「附图3 …」）。 */
    private static boolean isFigureCaptionText(String t) {
        if (t == null) return false;
        String s = t.trim();
        if (s.isEmpty() || s.length() > 50) return false;
        // 「图标 1」「图标1」是模板封面的图注（{ SEQ 图标 \* ARABIC } 域），
        // 不是正文图题：正文里以「图/附图」开头，模板封面用「图标」。
        // 若不排除，「图标 1」会被当成图题参与 reanchorImages 的配对，
        // 把正文图片往封面方向上搬。
        if (s.matches("^图\\s*标\\s*[0-9０-９一二三四五六七八九十]+.*")) return false;
        return s.matches("^(附\\s*图|附\\s*表|图|表)\\s*[0-9０-９一二三四五六七八九十]+\\s*.*");
    }

    /**
     * 段文本是否是<b>表</b>题（如「表1 压裂点参数表」「附表2 …」）。
     *
     * <p>为什么必须区分：{@link #isFigureCaptionText} 把「表N …」也算作图题，
     * 目的是让「图片块被编辑器挪到表题后面」时能被搬回来。但反过来也有害——
     * 有些章节的业务要求是「图必须在表<b>之上</b>」（典型：第三章「计算煤岩破碎指数」，
     * 小节标题 → 破碎指数图 → 破碎指数表）。若 {@link #imageHint} 把「表N …」当锚点，
     * 这张图就会被 {@code moveCtp} 搬到表格<b>之后</b>，正好搬反。
     *
     * <p>所以：图题/表题都认（用于「是否图题段」的判断），但<b>锚点只认图题</b>。
     */
    private static boolean isTableCaptionText(String t) {
        if (t == null) return false;
        String s = t.trim();
        if (s.isEmpty()) return false;
        return s.matches("^(附\\s*表|表)\\s*[0-9０-９一二三四五六七八九十]+\\s*.*");
    }

    /** 从列表里剔除「已被语义收集搬走」的块。 */
    private static List<HtmlNode> filterMoved(List<HtmlNode> body,
                                              java.util.Set<HtmlNode> movedOut) {
        if (body == null || body.isEmpty() || movedOut == null || movedOut.isEmpty()) return body;
        List<HtmlNode> out = new ArrayList<>(body.size());
        for (HtmlNode n : body) {
            if (!movedOut.contains(n)) out.add(n);
        }
        return out;
    }

    /**
     * 语义收集：把源文档里「挂在大容器章节下、但实际属于模板别的章节」的小节挑出来。
     *
     * <p>规则表按「源小节标题/编号 → 目标模板章节 key」硬编码（这是地质设计→工程设计
     * 的既定业务映射，比模糊匹配可靠）。命中后：
     * <ul>
     *   <li>把该小节的归属块（标题 + 其下正文，直到下一个同级/更高级标题）投进
     *       {@code collected}；</li>
     *   <li>把这些块登记进 {@code movedOut}，原章节渲染时会被过滤掉。</li>
     * </ul>
     * 未命中任何规则的内容保持原位，不会丢。
     */
    private void collectBySemantic(ContentModel model, List<JsonNode> sections,
                                   java.util.Map<String, List<HtmlNode>> collected,
                                   java.util.Set<HtmlNode> movedOut) {
        // 找出源文档里所有「编号小节」标题（1）/2）/… 及无编号短标题），
        // 按顺序在 bodies 中检索其归属块，投递到目标章节。
        // 目标章节键统一用「归一化标题」，与模板 sections 的 title 一致。
        // 已投递过的长段签名 —— 用于跨源小节去重（同一段话在源里被写两遍）。
        java.util.Set<String> emittedParagraphs = new java.util.HashSet<>();
        for (HtmlNode h : model.headings) {
            String raw = h.text() == null ? "" : h.text().trim();
            String target = semanticTarget(raw);
            if (target == null) continue;
            // 归属块 = 该标题自身之后的兄弟块（子小节在源 HTML 里是兄弟）
            List<HtmlNode> body = model.bodyOf(h);
            if (log.isDebugEnabled()) {
                StringBuilder sb = new StringBuilder();
                for (HtmlNode b : body) {
                    String bt = b.text() == null ? "" : b.text().trim();
                    sb.append(" | [").append(b.name).append("]").append(bt.length() > 18 ? bt.substring(0, 18) : bt);
                }
                log.debug("[SEC] '{}' → '{}' body={}{}", raw, target, body.size(), sb);
            }
            if (body.isEmpty()) continue;
            // 到「下一个标题」为止（bodyOf 已按 splitBySections 切好，天然止于下一标题）
            List<HtmlNode> bucket = collected.computeIfAbsent(norm(target), k -> new ArrayList<>());
            // 同一目标下可能有多个源小节（如「6、井控提示：」里连续出现「（1）井控提示」
            // 「（2）现场井控风险提示」「（3）压裂井口与管线应急处置」）。
            //
            // 2026-10-18 变更：不再做「文字块 + 其后图片块」的有序归并 —— 实测源 body 里
            // 图题块本来就是「图题 → 图片 → 图题 → 图片」的天然文档顺序，额外归并反而把
            // 图片块重复投递一份，导出后每个图题出现两遍。这里一律按原文档顺序投递。
            //
            // 另一个陷阱：「附图N …」图题经常夹在「井控提示」正文里（源文档把附图清单写在
            // 井控章节末尾），按位置投递会跟着「井控要求」走。这类图题一律改投「附图及附表」。
            List<HtmlNode> ordered = new ArrayList<>(body.size());
            for (HtmlNode b : body) {
                if (b == null) continue;
                String bt = b.text() == null ? "" : b.text().trim();
                // 「附图N …」图题：源文档里的附图清单属于「源地质设计自己的附图」，
                // 模板「九、附图及附表」下已有 6 个规范附图标题（附图1 录井综合图、
                // 附图2 导向图…）并各自嵌入了图片。若把源图题也搬过来，导出后会出现
                // 「源图题 6 条 + 模板图题 6 条」两套清单（实测）。这里直接丢弃。
                if (isAppendixFigureCaption(bt)) {
                    movedOut.add(b);
                    log.debug("丢弃源附图图题（模板已有规范附图标题）: '{}'", bt);
                    continue;
                }
                // 段落级去重：同一目标章节下内容完全相同的长段落只保留一次。
                // 实测源文档「地应力评价：…」整段重复出现两遍（源本身写重了），
                // 导出后成品里也是两遍，必须在这里拦掉。
                if (!containsImage(b) && bt.length() > 40) {
                    String sig = labelOf(bt);
                    if (!emittedParagraphs.add(sig)) {
                        movedOut.add(b);
                        log.debug("去重重复段落（{} 字）", bt.length());
                        continue;
                    }
                }
                ordered.add(b);
            }
            // 投递内容时**只投正文块**，不投源小节标题。
            // 理由：目标章节在模板里已有规范标题（如「1、压裂目的」「2、设计依据」），
            // 若再把源小标题（「2）改造目的：」「3）改造依据：」「5）改造层段：」）一起输出，
            // 成品里就会出现「模板标题 + 源小标题」两层，属于多余内容。
            bucket.addAll(ordered);
            for (HtmlNode b : body) movedOut.add(b);
            movedOut.add(h);
            // 登记「源标题 → 目标章节」的空壳标记：追加阶段会丢弃这类标题，
            // 避免「源 h1『基本数据』与模板 C1-1 同名」时又追加一次空标题。
            SHELL_HEADINGS.add(norm(raw) + "@" + norm(target));
            log.debug("语义收集: '{}' → 模板章节 '{}'（正文 {} 块，标题不随行）", raw, target, body.size());
        }

        // 容器标题（「5、历史措施及本次改造…」「6、井控提示：」）自身只是「分类名」，
        // 其下的**散装正文块**（不是标题的那些，例如「根据郑庄北郑试59井区…压力系数…」、
        // 「附图1 …」～「附图6 …」）需要单独按语义投递，否则会跟着容器一起被丢掉。
        for (HtmlNode h : model.headings) {
            String raw = h.text() == null ? "" : h.text().trim();
            if (!isContainerHeading(raw)) continue;
            movedOut.add(h);
            log.debug("摘除容器标题 '{}'", raw);
            // 图片块的归属：容器里典型的顺序是「图题 → 图片 → 图题 → 图片 → …」。
            // 若图片块出现时尚未见过任何图题（如「6、井控提示：」下的首张图），
            // 必须**向后看**取紧随其后的图题，绝不能直接用默认目标，
            // 否则首张图会被推进「井控要求」，与后面的图题彻底错位。
            List<HtmlNode> kids = model.bodyOf(h);
            String lastImageTarget = null;
            // 容器内当前的归属：命中映射的子标题会把它的正文一起带过去（「5）改造层段：」
            // 下面的说明段、表5/表6 都应属于「压裂层段」，而不是被一律丢进「井控要求」）。
            String curTarget = null;
            // 已投递过的图题文本（防「图题块」与「图片块上下文」两份重复）
            java.util.Set<String> emittedCaptions = new java.util.HashSet<>();
            for (int bi = 0; bi < kids.size(); bi++) {
                HtmlNode b = kids.get(bi);
                if (movedOut.contains(b)) continue;            // 已被上面的小节认领
                String bt = b.text() == null ? "" : b.text().trim();
                // 附录图题（「附图N …」）→ 源文档自己的附图清单，模板「九、附图及附表」
                // 已有 6 个规范附图标题并各自嵌图，这里直接丢弃，避免两套清单并存。
                if (isAppendixFigureCaption(bt)) {
                    movedOut.add(b);
                    log.debug("丢弃源附图图题: '{}'", bt);
                    continue;
                }
                String t2 = semanticTarget(bt);
                if (t2 != null) {
                    // 命中映射：这是容器里的一个子标题（如「5）改造层段：」）。
                    // 子标题本身不输出（模板骨架已有对应标题），只把归属切到它名下。
                    curTarget = t2;
                    movedOut.add(b);
                    lastImageTarget = t2;
                    emittedCaptions.add(labelOf(bt));
                    log.debug("容器内子标题 → '{}': '{}'", t2, bt.length() > 24 ? bt.substring(0, 24) : bt);
                    continue;
                }
                // 归属目标：优先「最近一个命中的子标题」，其次井控提示。
                String owner = curTarget != null ? curTarget : "井控提示";
                if (containsImage(b)) {
                    String target = (curTarget != null) ? curTarget : lastImageTarget;
                    if (target == null) target = lookAheadCaption(kids, bi);   // 向后找第一个图题
                    if (target == null) target = "井控要求";                    // 实在没有就归井控
                    collected.computeIfAbsent(norm(target), k -> new ArrayList<>()).add(b);
                    movedOut.add(b);
                    lastImageTarget = target;
                    log.debug("容器内图片块 → '{}'", target);
                } else {
                    collected.computeIfAbsent(norm(owner), k -> new ArrayList<>()).add(b);
                    movedOut.add(b);
                    log.debug("容器内散块 → '{}': '{}'", owner, bt.length() > 24 ? bt.substring(0, 24) : bt);
                }
            }
        }
    }

    /** 「附图N …」形式的附录图题（属于「九、附图及附表」，不属于正文任何章节）。 */
    private static boolean isAppendixFigureCaption(String t) {
        if (t == null) return false;
        String s = t.trim();
        if (s.isEmpty() || s.length() > 50) return false;
        if (s.contains("\n")) return false;                 // 长段落不算图题
        return s.matches("^附\\s*图\\s*[0-9０-９一二三四五六七八九十]+.*");
    }

    /** 节点自身的图题文本（只在本节点含图题文本时返回）。 */
    private static String imageSelfCaption(HtmlNode n) {
        if (n == null) return "";
        if ("img".equals(n.name)) return "";
        String t = n.text() == null ? "" : n.text().trim();
        if (isFigureCaptionText(t) && !containsImage(n)) return t;
        // img-block 容器带文字时，取第一个非空文本行
        for (String line : t.split("\\r?\\n")) {
            String s = line.trim();
            if (isFigureCaptionText(s)) return s;
        }
        return "";
    }

    /** 标题/图题的比对标签（去空白）。 */
    private static String labelOf(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "");
    }

    /** 从 {@code kids} 的第 {@code from} 位往后找最近的图题/表题，返回其语义目标。 */
    private static String lookAheadCaption(List<HtmlNode> kids, int from) {
        for (int i = from + 1; i < kids.size() && i <= from + 4; i++) {
            HtmlNode n = kids.get(i);
            if (containsImage(n)) continue;
            String t = n.text() == null ? "" : n.text().trim();
            if (!t.isEmpty() && isFigureCaptionText(t)) {
                String target = semanticTarget(t);
                if (target != null) return target;
                return "附图及附表";
            }
        }
        return null;
    }

    /** 源文档里的「分类容器」标题：内容全部由子小节认领，本身不应输出。 */
    private static boolean isContainerHeading(String raw) {
        if (raw == null) return false;
        String t = raw.trim();
        return t.matches("^5\\s*[、.．]\\s*历史措施及本次改造.*")
                || t.matches("^6\\s*[、.．]\\s*井控提示.*");
    }

    /**
     * 源小节标题 → 目标模板章节标题 的语义映射表（地质设计 → 工程设计）。
     *
     * @return 目标模板章节的 title；无映射返回 null
     */
    private static String semanticTarget(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        // 统一剥离「#」：源文档写「3#煤层评价」，模板写「3煤层」（见 norm 的说明）
        String tn = t.replace("#", "");
        // ---- 二、设计依据 ----
        if (tn.matches("^2\\s*[)）.．]\\s*改造目的.*")) return "压裂目的";
        if (tn.matches("^3\\s*[)）.．]\\s*改造依据.*")) return "设计依据";
        if (tn.startsWith("构造评价") || tn.startsWith("3煤层评价")
                || tn.startsWith("3煤体结构") || tn.startsWith("3煤层顶底板岩性评价")
                || tn.startsWith("地应力评价") || tn.startsWith("图1")) return "设计依据";
        // ---- 三、压裂工程设计方案 ----
        if (tn.matches("^5\\s*[)）.．]\\s*改造层段.*")) return "压裂层段";
        if (tn.matches("^表\\s*[56].*压裂点参数表.*")) return "分段射孔方案";
        if (tn.matches("^6\\s*[)）.．]\\s*施工要求.*")) return "压裂层段";
        if (tn.matches("^7\\s*[)）.．]\\s*资料录取要求.*")) return "压裂层段";
        if (tn.matches("^[①②③④⑤⑥].*")) return "压裂层段";
        // ---- 一、基础数据：源文档把「本区块渗透率」误编为 3、，仍按名称归位 ----
        if (tn.matches("^[0-9]\\s*[、.．)]\\s*本区块渗透率.*")) return "本区块渗透率";
        // ---- 一、基本数据 / 效果预测 ----
        // 批注模板里「效果预测」是独立的二级小节 C1-6（Heading2「效果预测」），
        // 旧骨架没有该节点，历史上被并进「5、历史措施情况」。骨架补齐后必须归位到
        // 「效果预测」，否则内容会被塞到「历史措施情况」里、C1-6 反而空着（实测）。
        if (tn.matches("^效果预测.*") || tn.matches("^[0-9一二三四五六七八九十]+\\s*[、.．]\\s*效果预测.*")) {
            return "效果预测";
        }
        if (tn.matches("^1\\s*[)）.．]\\s*历史措施.*")) return "历史措施情况";
        // ---- 八、施工注意事项 / 井控要求 ----
        // 批注模板把「井控要求」拆成三个三级小节（C8-4-1 井控提示 / C8-4-2 现场井控风险
        // 提示 / C8-4-3 压裂井口与管线应急处置）。旧骨架没有这三个节点，历史上统一
        // 投到「井控要求」；骨架补齐后必须各归各位，否则三个标题都挤在「4、井控要求」
        // 之后、内容全堆在第一个标题下（实测）。
        if (tn.matches("^[（(]?\\s*(1|一)\\s*[)）]?\\s*井控提示.*") || tn.matches("^井控提示.*")) return "井控提示";
        if (tn.startsWith("根据郑庄北郑试59井区") && tn.contains("压力系数")) return "井控要求";
        // ---- 九、附图及附表 ----
        if (tn.matches("^(附\\s*图|附\\s*表)\\s*[0-9０-９一二三四五六七八九十].*")) return "附图及附表";
        // ---- 兜底：容器下挂的「2、套管数据」「4、邻井压裂及排采情况」等
        //      与模板同名的小节，直接按名称原样归位，避免退化成「容器散块 → 井控要求」----
        String label = headingLabel(tn);
        for (String known : TEMPLATE_SECTION_LABELS) {
            if (label.equals(known)) return known;
        }
        // 剥掉尾部括号说明再比一次：「2、施工管柱（由下至上）」→「施工管柱」。
        // 源文档常把模板标题后面的编辑批注（「（由下至上）」「（开发）」）留在正文里，
        // 不剥会导致整节落到上一级容器里、位置错乱且与模板节点重复（实测）。
        String bare = label.replaceAll("[（(][^（）()]{1,12}[）)]$", "");
        if (!bare.equals(label)) {
            for (String known : TEMPLATE_SECTION_LABELS) {
                if (bare.equals(known)) return known;
            }
        }
        // 责任方标题：「（三）山西煤层气公司负责」↔ 模板「(三)建设单位负责」。
        // 源地质设计里写的是具体单位名，模板写的是角色名，名字对不上会导致
        // 该小节落成 ExtraNode（紧跟模板空节点之后重复出现、模板节点反而空着）。
        if (label.matches("^[（(][一二三四五1-5][)）].*负责.*")) {
            for (String known : TEMPLATE_SECTION_LABELS) {
                if (!known.matches("^[（(][一二三四五1-5][)）].*负责$")) continue;
                // 「（三）」与「(三)」：括号全/半角无关，只比序号字符
                if (known.charAt(1) == label.charAt(1)) {
                    log.debug("责任方归位: '{}' → '{}'", label, known);
                    return known;
                }
            }
            log.debug("责任方标题未归位: '{}'", label);
        }
        return null;
    }

    /**
     * 模板里存在的一级/二级小节「纯名称」清单（用于兜底原名归位）。
     * 只收录「源文档可能出现、且模板确有同名小节」的名称。
     */
    private static final String[] TEMPLATE_SECTION_LABELS = {
            "基本数据", "套管数据", "本区块渗透率", "邻井压裂及排采情况", "历史措施情况",
            // 批注模板（1011-v2）新增的两节：不收录会导致「（2）现场井控
            // 风险提示」「（3）压裂井口与管线应急处置」判为「模板外标题」，
            // 落成错位的 ExtraNode（实测被塞进「一、基本数据」末尾）。
            // 「效果预测」「井控提示」走上面的专用规则（前者归「历史措施情况」），不在此列。
            "现场井控风险提示", "压裂井口与管线应急处置",
            "压裂目的", "设计依据", "压裂层段", "分段射孔方案", "计算煤岩破碎指数",
            "施工管柱", "注入方式", "压裂井口",
            // 「四、压裂前各项准备」的三个责任方小节（模板骨架用半角括号）
            // ⚠️ 名称必须与 doc-template-default.json 的 C4-1/C4-2/C4-3 标题逐字一致：
            //    这里返回的是「目标章节 title」，collectForSection 会用 norm(title) 去
            //    collected 里取内容。若写成别的名字（曾把 C4-3 写成「建设单位负责」），
            //    key 对不上 → bucket=0 → 该小节只剩标题、正文全丢（实测）。
            "(一)作业队负责", "(二)压裂队负责", "山西煤层气公司负责",
    };

    private void renderBodyBySkeleton(XWPFDocument doc, List<JsonNode> sections, String html) {
        // -- 解析编辑器 HTML --
        HtmlCursor cursor = new HtmlCursor(html);
        List<HtmlNode> roots = parseNodes(cursor, null);

        // -- 抽出编辑器里的章节块 --
        ContentModel model = splitBySections(roots);
        renderBodyBySkeleton(doc, sections, roots, model);
    }

    /**
     * 用已解析好的章节模型渲染正文。
     *
     * <p>调用方（{@link #doExport}）已提前解析一次 HTML，用于把前言块提到封面位置渲染；
     * 这里复用同一份模型，避免重复解析，也保证「前言块不再重复输出」。
     *
     * @param roots 编辑器 HTML 的顶层块（无模板骨架时平铺渲染用）
     */
    private void renderBodyBySkeleton(XWPFDocument doc, List<JsonNode> sections,
                                      List<HtmlNode> roots, ContentModel model) {

        // -- 登记模板章节标题键（供「小节上提」判定用）--
        if (sections != null) {
            for (JsonNode sec : sections) {
                int lv = sec.hasNonNull("level") ? sec.get("level").asInt() : 1;
                if (lv > 1) continue;          // 只登记一级章节
                String t = textOf((ObjectNode) sec, "title", "");
                String k = norm(t);
                if (!k.isEmpty()) model.templateTitleKeys.add(k);
            }
        }

        // -- 没有模板骨架时：直接平铺渲染，保持旧行为 --
        if (sections == null || sections.isEmpty()) {
            log.warn("模板无章节骨架，退化为直接渲染编辑器内容");
            renderNodes(doc, roots);
            return;
        }

        // -- 编辑器内容里没有任何标题：整篇内容都归在「前言块」里。
        // 仍然要输出模板骨架标题（保证目录与 11 章完整），再把编辑器内容整体挂到第一章下。
        // 关键：内容只能输出一次 —— 旧实现既渲染前言块又 renderNodes(roots)，导致正文重复一遍。
        if (!model.hasAnyHeading) {
            log.info("编辑器内容无标题，整篇按前言块挂到模板骨架下渲染");
            List<HtmlNode> preambleAll = model.bodies.get(null);
            boolean placedInContent = false;
            for (JsonNode sec : sections) {
                String no0 = textOf((ObjectNode) sec, "no", "");
                String title0 = textOf((ObjectNode) sec, "title", "");
                int level0 = sec.hasNonNull("level") ? sec.get("level").asInt() : 1;
                renderSkeletonHeading(doc, no0, title0, level0);
                if (!placedInContent && preambleAll != null && !preambleAll.isEmpty()) {
                    renderNodes(doc, preambleAll);
                    placedInContent = true;
                } else if (level0 <= 1) {
                    renderPlaceholder(doc);
                }
            }
            if (!placedInContent && preambleAll != null && !preambleAll.isEmpty()) {
                renderNodes(doc, preambleAll);
            }
            return;
        }

        // -- 语义收集（预扫描）--
        // 地质设计 → 工程设计需要大幅跨章重排：源文档只有一个大章节
        // 「5、历史措施及本次改造的目的、依据、效果预测、压裂工艺建议」，
        // 它同时承载模板的 C1-5(历史措施情况)/C2-1(压裂目的)/C2-2(设计依据)/C3-1(压裂层段)；
        // 「6、井控提示：」承载 C8-4；「附图1~6」承载 C9。
        // 这里先按「源小节标题 + 编号」语义把内容投递到目标模板章节，命中即从原位置摘除，
        // 未命中的块留在原章节按顺序输出（保证不丢内容）。
        java.util.Map<String, List<HtmlNode>> collectedByKeyword = new java.util.HashMap<>();
        java.util.Set<HtmlNode> movedOut = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        // 每次导出前清空空壳标题登记（本实例是单例，字段需手动重置）
        SHELL_HEADINGS.clear();
        collectBySemantic(model, sections, collectedByKeyword, movedOut);

        // ══════════════════════════════════════════════════════════════════
        // 新实现：两步走。
        //   第一步  算出「每个块归哪个标题」（只看内容，不写 Word）；
        //   第二步  按模板骨架（深度优先）顺序，交替输出「标题 → 内容」。
        //
        // 为什么必须这样：旧实现是「循环里边算边写」——先无条件 renderSkeletonHeading，
        // 再去找内容；一旦某标题当次没内容（被语义收集延后 / 需要级别归一化 /
        // 内容在别处追加），标题就先落地了，正文后补 → 实测全篇 11 个一级标题
        // 挤成一串、正文段落全部堆到文末。改成两段式后，标题与内容天然对齐。
        // ══════════════════════════════════════════════════════════════════
        List<SectionNode> roots2 = buildSectionTree(sections);
        List<SectionNode> flat2 = flatten(roots2);
        java.util.Map<String, SectionNode> firstByKey2 = new java.util.LinkedHashMap<>();
        for (SectionNode sn : flat2) {
            if (sn.key != null && !sn.key.isEmpty() && !firstByKey2.containsKey(sn.key)) {
                firstByKey2.put(sn.key, sn);
            }
            if (sn.altKey != null && !sn.altKey.isEmpty() && !firstByKey2.containsKey(sn.altKey)) {
                firstByKey2.put(sn.altKey, sn);
            }
        }

        java.util.Set<HtmlNode> used2 = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.Set<HtmlNode> attached2 = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        // 每个骨架章节名下的正文（已按文档顺序切好，块内部还可以再挂子节点）
        java.util.Map<SectionNode, List<HtmlNode>> secBodies2 = new java.util.HashMap<>();
        // 正文里出现、模板里没有的标题 → 额外子节点（挂在消费它的章节下）
        java.util.Map<SectionNode, List<ExtraNode>> extras2 = new java.util.HashMap<>();

        int curLevel2 = Integer.MAX_VALUE;
        SectionNode curNode2 = null;
        List<HtmlNode> curSink2 = null;
        // 已经渲染过的「正文标题键」：同一章节内容被两个模板节点共用时（源「1、基本数据」
        // 既喂「一、基础数据」又喂「1、基本数据」），标题只能在第一个位置出现一次。
        java.util.Set<String> emittedHeadings2 = new java.util.HashSet<>();

        for (int bi = 0; bi < model.headings.size(); bi++) {
            HtmlNode h = model.headings.get(bi);
            if (h == null || movedOut.contains(h) || used2.contains(h)) continue;
            String key2 = model.keyOf(h);
            SectionNode sn2 = key2.isEmpty() ? null : firstByKey2.get(key2);
            if (sn2 != null) {
                // 命中模板章节：后续块全部挂到它名下（标题本身在骨架里输出，这里不重复）
                used2.add(h);
                emittedHeadings2.add(key2);
                if (!sn2.consumed2) {
                    sn2.consumed2 = true;
                }
                curNode2 = sn2;
                curLevel2 = sn2.level;
                curSink2 = secBodies2.computeIfAbsent(sn2, k -> new ArrayList<>());
                // ⚠️ 关键：标题自己名下在 splitBySections 里切好的正文块也要一并取来。
                // 否则「七、压裂、射孔后施工步骤」这类「标题下面直接跟正文、没有子标题」
                // 的章节，正文永远进不了 secBodies2 → 渲染时只剩占位符（实测）。
                List<HtmlNode> own2 = model.bodyOf(h);
                if (own2 != null && !own2.isEmpty()) {
                    for (HtmlNode b2 : own2) {
                        if (b2 == null || curSink2.contains(b2)) continue;
                        // ⚠️ 必须跳过语义收集阶段已「摘除 / 丢弃」的块：
                        // own2 是 splitBySections 早先切好的标题下正文，里面仍含
                        // 「附图1～6」源图题。collectBySemantic 已把它们登记进 movedOut
                        // （丢弃，模板九章已有规范附图），这里若不看 movedOut 就会原样加回，
                        // 结果是「8、施工注意事项 → 井控提示」下面多出 12 条重复图题（实测）。
                        if (movedOut.contains(b2)) continue;
                        curSink2.add(b2);
                    }
                }
                continue;
            }
            // ---- 未命中：按源文档层级判断归属 ----
            int srcLv2 = headingLevel(h.name);
            if (srcLv2 <= 0) srcLv2 = 9;
            if (srcLv2 > curLevel2 && curNode2 != null) {
                // 比当前章节更细（或同级但模板里没有）→ 仍属于当前章节，只是多一个子标题
                ExtraNode en2 = new ExtraNode();
                en2.heading = h;
                en2.body = new ArrayList<>();
                used2.add(h);
                // 标题自身在 splitBySections 里切好的正文块同样要带上（跳过已摘除/丢弃的）
                List<HtmlNode> ownE = model.bodyOf(h);
                if (ownE != null) {
                    for (HtmlNode x : ownE) if (!movedOut.contains(x)) en2.body.add(x);
                }
                extras2.computeIfAbsent(curNode2, k -> new ArrayList<>()).add(en2);
                curSink2 = en2.body;
                // 注意：curLevel2 不变 —— 同一容器里的兄弟「模板外标题」应并列，
                // 否则会越挂越深；只有再出现更细的标题才继续下钻。
            } else if (curSink2 != null) {
                // 比当前章节更粗、模板里也找不到对应位置 → 就地作为正文标题保留，
                // 级别交给 normalizeHeadingLevels 归一（内容不能丢）。
                used2.add(h);
                ExtraNode en2 = new ExtraNode();
                en2.heading = h;
                en2.body = new ArrayList<>();
                List<HtmlNode> ownE2 = model.bodyOf(h);
                if (ownE2 != null) {
                    for (HtmlNode x : ownE2) if (!movedOut.contains(x)) en2.body.add(x);
                }
                extras2.computeIfAbsent(curNode2, k -> new ArrayList<>()).add(en2);
                curSink2 = en2.body;
            }
            // curNode2 == null（第一个模板章节之前）→ 无处可挂，后面按「模板外章节」追加
        }

        // 把不在 headings 列表里的顶层块（表格 / 图片 / 纯段落）按「最近标题」归位。
        // splitBySections 已把非标题块挂到 bodies，这里只兜「没有归属」的漏网块，
        // 统一挂到最后一个被认领的章节（通常是容器章节的散块）。
        List<HtmlNode> orphans2 = collectOrphanBlocks(model, roots, attached2);
        if (!orphans2.isEmpty() && curNode2 != null) {
            List<HtmlNode> sink0 = secBodies2.computeIfAbsent(curNode2, k -> new ArrayList<>());
            for (HtmlNode o : orphans2) {
                if (isSourceCoverText(o.text())) continue;
                sink0.add(o);
                attached2.add(o);
            }
            log.debug("{} 个无归属顶层块挂到章节「{}」", orphans2.size(), curNode2.title);
        }

        // 语义收集到的内容先按「章节键」预登记（渲染时按 key 取用）
        java.util.Map<String, List<HtmlNode>> collect2 = collectedByKeyword;

        // 模板全部章节标题键（含「编号+标题」写法）：用于剔除正文里与模板同名的重复标题
        java.util.Set<String> skeletonKeys2 = new java.util.HashSet<>();
        for (JsonNode sec : sections) {
            String no = textOf((ObjectNode) sec, "no", "");
            String title = textOf((ObjectNode) sec, "title", "");
            skeletonKeys2.add(norm(ContentModel.joinNo(no, title)));
            skeletonKeys2.add(norm(title));
        }

        // ---- 第二步：按模板顺序输出 ----
        java.util.Set<HtmlNode> rendered2 = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (SectionNode sn : roots2) {
            renderSectionTree(doc, sn, sections, secBodies2, extras2, collect2,
                    rendered2, movedOut, skeletonKeys2);
        }

        // ---- 模板里没有、编辑器里有的章节：追加，避免丢内容 ----
        // 只追加「正文里出现、但既不在模板也不在任何已渲染内容里」的标题块。
        for (HtmlNode h : model.headings) {
            if (used2.contains(h)) skeletonKeys2.add(model.keyOf(h));
        }
        for (HtmlNode h : model.headings) {
            if (used2.contains(h) || movedOut.contains(h) || rendered2.contains(h)) continue;
            List<HtmlNode> ownBody = filterMoved(model.bodyOf(h), movedOut);
            boolean shell = SHELL_HEADINGS.contains(model.keyOf(h) + "@" + norm(h.text()));
            // ⚠️ 同名字节（如正文里那个「1、基本数据」）在两个模板章节里都出现过
            // （一级「一、基础数据」与二级「1、基本数据」），firstByKey 只能登记给
            // 排在前面的那个，后一个于是落到这里被当成「模板外章节」整段追加到文末
            // —— 实测文末多出「一、基础数据 / 1、基本数据 / 2、套管数据 / 二、设计依据 …」
            // 共 30 个重复标题。只要标题键在模板里存在，就说明它不是「模板外」，
            // 内容已随前一次消费渲染过，这里直接丢弃。
            if (skeletonKeys2.contains(model.keyOf(h))) {
                log.debug("跳过与模板同名的标题（已被前序章节消费） {}", model.keyOf(h));
                continue;
            }
            if (shell || ownBody.isEmpty() && skeletonKeys2.contains(model.keyOf(h))) {
                log.info("丢弃空壳重复标题 {}", model.keyOf(h));
                continue;
            }
            if (isSourceCoverText(h.text())) {
                log.info("丢弃源封面/抬头块 {}", model.keyOf(h));
                continue;
            }
            log.info("追加模板外章节 {}", model.keyOf(h));
            List<HtmlNode> blk = new ArrayList<>();
            blk.add(h);
            for (HtmlNode b : ownBody) {
                if (rendered2.contains(b) || movedOut.contains(b)) continue;
                blk.add(b);
            }
            renderNodes(doc, blk);
        }
    }

    /* ------------------------------------------------------------
     *  骨架树（两段式渲染用）
     * ------------------------------------------------------------ */

    /** 模板骨架的一个节点（章节标题）。 */
    static class SectionNode {
        final JsonNode json;
        final String no;
        final String title;
        final int level;
        /** 归一化标题键（模板标题，不含编号） */
        final String key;
        /** 归一化「编号+标题」键（正文可能带编号写全） */
        final String altKey;
        final List<SectionNode> children = new ArrayList<>();
        /** 是否已被正文里某个标题「认领」（认领后其内容块挂在自己名下） */
        boolean consumed2 = false;

        SectionNode(JsonNode json, String no, String title, int level) {
            this.json = json;
            this.no = no;
            this.title = title;
            this.level = level;
            this.key = norm(title);
            this.altKey = norm(ContentModel.joinNo(no, title));
        }
    }

    /** 正文里出现、但模板骨架里没有的标题节点。 */
    static class ExtraNode {
        HtmlNode heading;
        List<HtmlNode> body = new ArrayList<>();
    }

    /** 用 level 序列（前序）把扁平骨架还原成树。 */
    private static List<SectionNode> buildSectionTree(List<JsonNode> sections) {
        List<SectionNode> roots = new ArrayList<>();
        if (sections == null) return roots;
        java.util.Deque<SectionNode> stack = new java.util.ArrayDeque<>();
        for (JsonNode s : sections) {
            String no = textOf((ObjectNode) s, "no", "");
            String title = textOf((ObjectNode) s, "title", "");
            int level = s.hasNonNull("level") ? s.get("level").asInt() : 1;
            SectionNode node = new SectionNode(s, no, title, level);
            while (!stack.isEmpty() && stack.peek().level >= level) stack.pop();
            if (stack.isEmpty()) roots.add(node);
            else stack.peek().children.add(node);
            stack.push(node);
        }
        return roots;
    }

    /** 深度优先展平（顺序与模板 sections 一致）。 */
    private static List<SectionNode> flatten(List<SectionNode> roots) {
        List<SectionNode> out = new ArrayList<>();
        if (roots == null) return out;
        for (SectionNode n : roots) {
            out.add(n);
            out.addAll(flatten(n.children));
        }
        return out;
    }

    /**
     * 收集「顶层块里既不是标题、也没被任何标题认领」的漏网块。
     *
     * <p>正常情况 {@link #splitBySections} 已把非标题块挂到标题名下，这里只兜异常：
     * 例如正文第一个标题之前的散块、或 HTML 结构断裂后的孤立块。
     */
    private static List<HtmlNode> collectOrphanBlocks(ContentModel model, List<HtmlNode> roots,
                                                      java.util.Set<HtmlNode> attached) {
        List<HtmlNode> out = new ArrayList<>();
        if (roots == null || roots.isEmpty()) return out;
        java.util.Set<HtmlNode> known = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (HtmlNode h : model.headings) {
            known.add(h);
            for (HtmlNode b : model.bodyOf(h)) known.add(b);
        }
        for (HtmlNode n : roots) {
            if (n == null) continue;
            if (known.contains(n)) continue;
            if (attached != null && attached.contains(n)) continue;
            if (isHeadingTag(n.name)) continue;
            out.add(n);
        }
        return out;
    }

    /**
     * 渲染一棵骨架子树：先标题，再内容，再子节点。
     *
     * @param rendered 已渲染块（防重复）
     * @param templateKeys 模板全部章节标题键（含「编号+标题」写法）
     */
    private void renderSectionTree(XWPFDocument doc, SectionNode sn, List<JsonNode> sections,
                                   java.util.Map<SectionNode, List<HtmlNode>> secBodies,
                                   java.util.Map<SectionNode, List<ExtraNode>> extras,
                                   java.util.Map<String, List<HtmlNode>> collected,
                                   java.util.Set<HtmlNode> rendered,
                                   java.util.Set<HtmlNode> movedOut,
                                   java.util.Set<String> templateKeys) {
        // 1) 标题
        renderSkeletonHeading(doc, sn.no, sn.title, sn.level);

        // 2) 内容（可能内嵌「模板外标题」子节点）
        java.util.Map<String, Integer> selfKeys = selfAndDescendantKeys(sections, sn.json);
        List<HtmlNode> bucketRaw = collectForSection(sn, secBodies, collected);
        List<HtmlNode> bucket = dropRepeatedHeadings(bucketRaw, templateKeys);
        if (log.isDebugEnabled()) {
            log.debug("[SEC] 渲染 '{}' key={} raw={} bucket={}", sn.title, sn.key, bucketRaw.size(), bucket.size());
        }
        List<ExtraNode> ex = extras.get(sn);
        // 去掉「与前一个模板章节同名」的重复标题：源文档里「1、基本数据」这一节
        // 常常同时喂给一级章节「一、基础数据」与二级小节「1、基本数据」，
        // 内容会被渲染两遍、标题也会出现两遍（实测）。
        bucket = dropRepeatedHeadings(bucket, templateKeys);

        if (bucket.isEmpty() && (ex == null || ex.isEmpty())) {
            if (sn.children.isEmpty() && sn.level <= 1) renderPlaceholder(doc);
        } else {
            List<HtmlNode> normed = normalizeHeadingLevels(bucket, selfKeys, sn.level, sections);
            renderWithExtras(doc, normed, ex, selfKeys, sn.level, sections, rendered);
        }

        // 3) 子章节
        for (SectionNode child : sn.children) {
            renderSectionTree(doc, child, sections, secBodies, extras, collected,
                    rendered, movedOut, templateKeys);
        }
    }

    /** 去掉内容里「与任一模板章节同名」的标题（内容保留）。 */
    private static List<HtmlNode> dropRepeatedHeadings(List<HtmlNode> body,
                                                       java.util.Set<String> templateKeys) {
        if (body == null || body.isEmpty()) return body;
        List<HtmlNode> out = new ArrayList<>(body.size());
        // 图题去重：同一章节内「附图1 xxx」只保留第一次出现。
        // 源文档里附图清单常被写两遍（图题段 + 图片段自带的 caption），
        // 导出后每个图题会出现两次（实测 6 个图题 ×2）。
        java.util.Set<String> seenCaptions = new java.util.HashSet<>();
        for (HtmlNode n : body) {
            if (n == null) continue;
            if (isHeadingTag(n.name)) {
                if (templateKeys != null && !templateKeys.isEmpty()) {
                    String k = norm(n.text());
                    if (!k.isEmpty() && templateKeys.contains(k)) continue;
                }
            } else if (!containsImage(n)) {
                String t = n.text() == null ? "" : n.text().trim();
                if (isFigureCaptionText(t)) {
                    String label = labelOf(t);
                    if (!seenCaptions.add(label)) continue;      // 重复图题 → 丢弃
                }
            }
            out.add(n);
        }
        return out;
    }

    /** 取某骨架章节自己的内容块（正文归属 + 语义收集区，两者合并）。 */
    private List<HtmlNode> collectForSection(SectionNode sn,
                                             java.util.Map<SectionNode, List<HtmlNode>> secBodies,
                                             java.util.Map<String, List<HtmlNode>> collected) {
        List<HtmlNode> out = new ArrayList<>();
        java.util.Set<HtmlNode> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        // ① 语义收集区优先：那是按「源小节 → 模板章节」语义精确投递过来的内容，
        //    例如「1、基本数据」的表格、「（1）井控提示」的正文。
        //    旧实现「二选一」（有 secBodies 就忽略 collected）会把这些内容整块丢掉 ——
        //    实测「一、基础数据」下的 4 张表、「六、泵注程序」的 9 张表全部消失。
        List<HtmlNode> c = null;
        if (collected != null) {
            c = collected.remove(sn.key);
            if (c == null && sn.altKey != null) c = collected.remove(sn.altKey);
        }
        if (c != null) {
            for (HtmlNode n : c) {
                if (n != null && seen.add(n)) out.add(n);
            }
        }
        // ② 正文归属区（标题后面直接跟的正文，例如「七、压裂、射孔后施工步骤」的 5 条）
        List<HtmlNode> body = secBodies.get(sn);
        if (body != null) {
            for (HtmlNode n : body) {
                if (n != null && seen.add(n)) out.add(n);
            }
        }
        return out;
    }

    /** 渲染「正文块 + 其中夹着的模板外标题」。 */
    private void renderWithExtras(XWPFDocument doc, List<HtmlNode> body, List<ExtraNode> extras,
                                  java.util.Map<String, Integer> selfKeys, int baseLevel,
                                  List<JsonNode> sections, java.util.Set<HtmlNode> rendered) {
        java.util.Map<HtmlNode, List<HtmlNode>> extraBody = new java.util.IdentityHashMap<>();
        if (extras != null) {
            for (ExtraNode e : extras) extraBody.put(e.heading, e.body);
        }
        // 记录 body 里实际出现过的 extra 标题，渲染完再补未出现的。
        java.util.Set<HtmlNode> seenExtra = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        List<HtmlNode> buf = new ArrayList<>();
        for (HtmlNode n : body) {
            if (n == null) continue;
            if (extraBody.containsKey(n)) {
                seenExtra.add(n);
                flushRendered(doc, buf, rendered);
                // 子标题：级别按「当前章节 + 1」，正文接在后面
                List<HtmlNode> one = new ArrayList<>();
                one.add(n);
                one.addAll(extraBody.get(n));
                List<HtmlNode> normed = normalizeHeadingLevels(one, selfKeys, baseLevel, sections);
                renderNodes(doc, normed);
                if (rendered != null) rendered.addAll(normed);
                continue;
            }
            buf.add(n);
        }
        flushRendered(doc, buf, rendered);

        // ⚠️ 兜底：extras 里没出现在 body 中的标题（如「1、第N段泵注程序」这类
        // 由标题 + 表格组成的子小节，其标题在 splitBySections 里被切到了各自名字下，
        // 没有出现在当前章节的 body 列表里）必须补渲染，否则这些表格整块丢失。
        if (extras != null) {
            for (ExtraNode e : extras) {
                if (e == null || e.heading == null || seenExtra.contains(e.heading)) continue;
                if (rendered != null && rendered.contains(e.heading)) continue;
                List<HtmlNode> one = new ArrayList<>();
                one.add(e.heading);
                one.addAll(e.body);
                List<HtmlNode> normed = normalizeHeadingLevels(one, selfKeys, baseLevel, sections);
                renderNodes(doc, normed);
                if (rendered != null) rendered.addAll(normed);
            }
        }
    }

    /** 渲染并登记已渲染块。 */
    private void flushRendered(XWPFDocument doc, List<HtmlNode> buf, java.util.Set<HtmlNode> rendered) {
        if (buf == null || buf.isEmpty()) return;
        renderNodes(doc, buf);
        if (rendered != null) rendered.addAll(buf);
        buf.clear();
    }

    /** 输出一个骨架标题；编号与标题之间用全角空格分隔，如「一、基础数据」。 */
    private void renderSkeletonHeading(XWPFDocument doc, String no, String title, int level) {
        String text;
        if (no == null || no.isEmpty()) {
            text = title;
        } else if (level == 1) {
            text = no + "、" + title;          // 一、基础数据
        } else if ("1".equals(no) || no.matches("\\d+")) {
            text = no + "、" + title;          // 1、基本数据
        } else {
            text = no + title;                 // （1）分段射孔方案 / （一）作业队负责
        }

        String key = level <= 1 ? "heading1" : (level == 2 ? "heading2" : "heading3");
        FontSpec fs = font(key);

        XWPFParagraph p = doc.createParagraph();
        p.setSpacingBefore(level == 1 ? 240 : 160);
        p.setSpacingAfter(level == 1 ? 140 : 100);
        if ("center".equalsIgnoreCase(fs.alignment)) {
            p.setAlignment(ParagraphAlignment.CENTER);
        }
        addRun(p, text, fs);

        // 大纲级别：让 TOC 能收录（模板骨架是「先标题后正文」，必须有）
        int outline = fs.outlineLevel != null ? fs.outlineLevel : Math.max(0, level - 1);
        setOutlineLevel(p, outline);
    }

    /** 未命中章节的占位段。 */
    private void renderPlaceholder(XWPFDocument doc) {
        XWPFParagraph p = doc.createParagraph();
        p.setSpacingAfter(80);
        FontSpec fs = font("body");
        XWPFRun r = p.createRun();
        applyFont(r, fs);
        r.setText("（本节为工程设计专属内容，源地质设计未提供，请按模板填写）");
        r.setColor("999999");
        r.setItalic(true);
        if (fs != null && fs.firstLineIndent != null) {
            setFirstLineIndent(p, fs.firstLineIndent);
        }
    }

    /** 把段落的 outlineLvl 设成指定级别（0 起）。 */
    private void setOutlineLevel(XWPFParagraph p, int level) {
        try {
            CTPPr pPr = p.getCTP().isSetPPr() ? p.getCTP().getPPr() : p.getCTP().addNewPPr();
            CTDecimalNumber ol = pPr.isSetOutlineLvl() ? pPr.getOutlineLvl() : pPr.addNewOutlineLvl();
            ol.setVal(BigInteger.valueOf(Math.max(0, level)));
        } catch (Exception e) {
            log.debug("设置大纲级别失败: {}", e.getMessage());
        }
    }

    /* ------------------------------------------------------------
     *  章节切分模型
     * ------------------------------------------------------------ */

    /**
     * 编辑器 HTML 按标题切成章节块。
     *
     * <p>关键：{@code headings} 里的每个标题节点，其「名下的正文」并不是
     * {@code children} —— {@code children} 只包含标题自身的行内内容（如
     * {@code <h1>一、基础数据</h1>} 的 children 只有文字节点）。真正的正文是
     * 标题在 {@code roots} 中的**后续兄弟块**，一直延伸到下一个标题之前。
     * 所以这里额外维护 {@code #body} 映射，由 {@link #bodyOf} 取用。
     */
    static class ContentModel {
        /** 编辑器里出现过的 h1~h6 标题节点，保持出现顺序 */
        List<HtmlNode> headings = new ArrayList<>();
        /** 文档里是否出现过任何标题 */
        boolean hasAnyHeading = false;
        /**
         * 标题节点 → 其标准归一化文本（IdentityHashMap）。
         * 单独缓存是为了在 {@link #renderBodyBySkeleton} 的「追加未命中章节」阶段
         * 能稳定地判重 —— 那一阶段手里只有 {@code headings} 列表，
         * 再调 {@code h.text()} 会因 DOM 结构差异产生不稳定结果。
         */
        final java.util.Map<HtmlNode, String> headingKeys =
                new java.util.IdentityHashMap<>();

        /**
         * 模板里所有章节标题的归一化键（一级章节优先，用于「小节上提」判定）。
         * 由 {@link #collectTemplateTitles} 填充。
         */
        final java.util.List<String> templateTitleKeys = new ArrayList<>();

        /** 取标题节点的归一化文本（缓存，避免重复计算）。 */
        String keyOf(HtmlNode heading) {
            String k = headingKeys.get(heading);
            if (k == null) {
                k = norm(heading == null ? "" : heading.text());
                headingKeys.put(heading, k);
            }
            return k;
        }
        /**
         * 标题节点 → 其名下正文块（IdentityHashMap，按对象身份而非 equals）。
         * 注意标题节点本身不放进正文列表，避免重复输出标题文字。
         */
        final java.util.Map<HtmlNode, List<HtmlNode>> bodies =
                new java.util.IdentityHashMap<>();

        /** 取某标题名下的正文块（不含标题自身）。 */
        List<HtmlNode> bodyOf(HtmlNode heading) {
            List<HtmlNode> b = bodies.get(heading);
            return b == null ? java.util.Collections.<HtmlNode>emptyList() : b;
        }

        /** 取「标题 + 其名下正文」，用于模板里没有、需要整体追加的章节。 */
        List<HtmlNode> blockOf(HtmlNode heading) {
            List<HtmlNode> out = new ArrayList<>();
            out.add(heading);
            out.addAll(bodyOf(heading));
            return out;
        }

        /** 用「编号 + 标题」匹配，命中返回该标题节点。 */
        HtmlNode match(String no, String title) {
            if (title == null || title.isEmpty()) return null;
            String titleOnly = norm(title);
            String expected = norm(joinNo(no, title));
            // 0) 编号必须一致（同号优先）——否则「5、历史措施…」正文里再出现一个
            //    带编号的「5、xxx」小节时，会被当成模板「五、压裂施工步骤」而整段错搬。
            for (HtmlNode h : headings) {
                String t = norm(h.text());
                if (t.isEmpty()) continue;
                if (t.equals(expected) && numberingOf(h.text()).equals(numberingOf(no + title))) return h;
            }
            for (HtmlNode h : headings) {
                String t = norm(h.text());
                if (t.isEmpty()) continue;
                // 1) 精确匹配（含/不含编号两种写法），但要求「编号不冲突」
                if (t.equals(expected) || t.equals(titleOnly)) {
                    if (!numberConflict(no, h.text())) return h;
                }
            }
            // 2) 宽松匹配放到第二轮，避免「设计依据」误命中第一个含该词的标题。
            //    关键约束：「包含」关系只有在「被包含者是较长的一方」时才接受，
            //    否则「基础数据」会被「基本数据」这种一字之差的短词命中（曾导致正文重复渲染）。
            String best = null;
            int bestLen = 0;
            for (HtmlNode h : headings) {
                String t = norm(h.text());
                if (t.isEmpty()) continue;
                if (numberConflict(no, h.text())) continue;
                boolean hit;
                if (titleOnly.contains(t)) {
                    // 编辑器标题是模板标题的子串：短的一方至少要有 4 个字，避免短词乱命中
                    hit = t.length() >= 4 && t.length() >= titleOnly.length() * 0.8;
                } else if (t.contains(titleOnly)) {
                    // 模板标题是编辑器标题的子串：模板标题至少 4 个字
                    hit = titleOnly.length() >= 4 && titleOnly.length() >= t.length() * 0.8;
                } else {
                    hit = false;
                }
                if (hit && t.length() > bestLen) {
                    bestLen = t.length();
                    best = t;
                }
            }
            if (best == null) return null;
            for (HtmlNode h : headings) {
                if (norm(h.text()).equals(best)) return h;
            }
            return null;
        }

        /**
         * 编号是否冲突：模板给了编号、而编辑器标题也带编号、且两者不同 → 冲突。
         *
         * <p>用于拦住「模板『五、压裂施工步骤』匹配到源文档『5、历史措施…』」这类跨层误配。
         */
        private static boolean numberConflict(String templateNo, String editorRaw) {
            String a = numberingOf(templateNo);
            String b = numberingOf(editorRaw);
            if (a.isEmpty() || b.isEmpty()) return false;   // 任一方无编号 → 不拦
            return !a.equals(b);
        }

        /** 抽取文本开头的编号（一/二/…/1/（1）/1）/第N章），归一成可比较的字符串。 */
        private static String numberingOf(String raw) {
            if (raw == null) return "";
            String s = raw.trim();
            java.util.regex.Matcher m;
            if ((m = java.util.regex.Pattern.compile("^([一二三四五六七八九十百]+)\\s*、").matcher(s)).find()) {
                return "CN:" + m.group(1);
            }
            if ((m = java.util.regex.Pattern.compile("^([0-9]+)\\s*[、.．]").matcher(s)).find()) {
                return "N:" + Integer.parseInt(m.group(1));
            }
            if ((m = java.util.regex.Pattern.compile("^[（(]\\s*([0-9０-９一二三四五六七八九十]+)\\s*[)）]").matcher(s)).find()) {
                return "P:" + m.group(1);
            }
            if ((m = java.util.regex.Pattern.compile("^([0-9]+)\\s*[)）]").matcher(s)).find()) {
                return "R:" + Integer.parseInt(m.group(1));
            }
            if ((m = java.util.regex.Pattern.compile("^第\\s*([0-9一二三四五六七八九十]+)\\s*章").matcher(s)).find()) {
                return "CH:" + m.group(1);
            }
            // 模板里的「一」「二」「1」「(1)」这种纯编号
            if (s.matches("^[一二三四五六七八九十百]+$")) return "CN:" + s;
            if (s.matches("^[0-9]+$")) return "N:" + Integer.parseInt(s);
            if ((m = java.util.regex.Pattern.compile("^[（(]\\s*([0-9０-９一二三四五六七八九十]+)\\s*[)）]$").matcher(s)).find()) {
                return "P:" + m.group(1);
            }
            return "";
        }

        static String joinNo(String no, String title) {
            if (no == null || no.isEmpty()) return title;
            return no + title;
        }
    }

    /** 去掉编号前缀、空白、全角/半角差异，便于匹配。 */
    private static String norm(String s) {
        if (s == null) return "";
        String r = s.trim();
        // 去掉常见编号前缀：一、 / 1、 / 1. / （1） / (1) / （一）
        r = r.replaceAll("^[（(]?[0-9一二三四五六七八九十]+[）)、.．]\\s*", "");
        r = r.replaceAll("\\s+", "");
        r = r.replace('（', '(').replace('）', ')');
        r = r.replace('，', ',').replace('、', ',');
        // 源小节标题常写成「3#煤层评价」，模板写「3煤层评价」——
        // 统一去掉「#」，否则 bodyOf 的键与 semanticTarget 的返回值对不上。
        r = r.replace("#", "");
        return r;
    }

    /**
     * 标题的「纯名称」——剥掉编号前缀与 {@code #}，用于判定「同一标题的重复出现」。
     *
     * <p>与 {@link #norm} 的区别：这里**不**把 {@code 、} 转成逗号，也不动其他标点，
     * 以免把「六、各级施工主压裂泵注程序设计」这类真标题误伤。
     */
    private static String headingLabel(String s) {
        if (s == null) return "";
        String r = s.trim();
        // 只剥「1、」「（2）」这类**纯数字**编号；不剥「（三）」——
        // 「（三）山西煤层气公司负责」的「三」是责任方序号，剥掉后就没法跟
        // 模板「(三)建设单位负责」按序号对齐了（实测会重复输出一个空节点）。
        r = r.replaceAll("^[（(]?[0-9]+[）)、.．]\\s*", "");
        r = r.replace("#", "").replaceAll("\\s+", "");
        return r;
    }

    /**
     * 折叠「紧邻的同名图题/标题」，只保留第一次。
     *
     * <p>典型场景：
     * <ul>
     *   <li>模板骨架已输出「3、本区块渗透率」，编辑器 HTML 里又带了一个同名空标题段落；</li>
     *   <li>「附图1 …」既作为图题出现在容器散块里，又作为图片块的上下文带了一份。</li>
     * </ul>
     *
     * <p><b>只允许相邻两个都是标题时才折叠</b>：任何非标题块（段落/表格/图片）出现即打断，
     * 绝不跨块折叠——否则会误删「表题 + 表格」这类同名但不同角色的连续块。
     */
    private static List<HtmlNode> dedupeHeadings(List<HtmlNode> nodes) {
        if (nodes == null || nodes.size() < 2) return nodes;
        List<HtmlNode> out = new ArrayList<>(nodes.size());
        String prevHeading = null;          // 上一个「标题类」块的标签
        boolean prevWasHeading = false;
        for (HtmlNode n : nodes) {
            boolean heading = isHeadingTag(n.name);
            if (heading) {
                String raw = n.text() == null ? "" : n.text().trim();
                String label = raw.replaceAll("\\s+", "");
                if (!label.isEmpty() && prevWasHeading && label.equals(prevHeading)) {
                    continue;               // 紧邻的重复标题 → 丢弃
                }
                prevHeading = label.isEmpty() ? null : label;
                prevWasHeading = true;
            } else {
                prevWasHeading = false;
                prevHeading = null;
            }
            out.add(n);
        }
        return out;
    }

    /** 该标签名是否是标题标签。 */
    private static boolean isHeadingTag(String name) {
        if (name == null || name.length() != 2) return false;
        char c = name.charAt(0);
        return c == 'h' && name.charAt(1) >= '1' && name.charAt(1) <= '6';
    }

    /**
     * 收集「某模板章节自身 + 其所有后代」的标题键。
     *
     * <p>用于级别归一化：渲染「一、基础数据」时，它的后代「1、基本数据」「2、套管数据」…
     * 就该按二级显示，哪怕源 HTML 把它们写成了 h1。
     *
     * @return 归一化后的标题键 → 目标级别（level 从 0 起）
     */
    private static java.util.Map<String, Integer> selfAndDescendantKeys(List<JsonNode> sections, JsonNode self) {
        java.util.Map<String, Integer> m = new java.util.LinkedHashMap<>();
        if (sections == null) return m;
        int selfIdx = sections.indexOf(self);
        if (selfIdx < 0) return m;
        int selfLv = self.hasNonNull("level") ? self.get("level").asInt() : 1;
        for (int i = selfIdx; i < sections.size(); i++) {
            JsonNode s = sections.get(i);
            int lv = s.hasNonNull("level") ? s.get("level").asInt() : 1;
            if (i > selfIdx && lv <= selfLv) break;          // 出了本子树
            String no = textOf((ObjectNode) s, "no", "");
            String title = textOf((ObjectNode) s, "title", "");
            m.put(norm(title), lv);
            m.put(norm(ContentModel.joinNo(no, title)), lv);
        }
        return m;
    }

    /**
     * 按模板骨架级别归一化正文里的标题，并去掉同名重复标题。
     *
     * @param body      待渲染的正文块
     * @param selfKeys  所属骨架章节（含后代）的键 → 目标级别
     * @param baseLevel 所属骨架章节自身的级别
     */
    private static List<HtmlNode> normalizeHeadingLevels(List<HtmlNode> body,
                                                         java.util.Map<String, Integer> selfKeys,
                                                         int baseLevel,
                                                         List<JsonNode> sections) {
        if (body == null || body.isEmpty()) return body;
        List<HtmlNode> out = new ArrayList<>(body.size());
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (HtmlNode n : body) {
            if (!isHeadingTag(n.name)) {
                out.add(n);
                continue;
            }
            // 源 Word 常把整段正文误套标题样式（实测：<h2>郑58-5B-3平1井、郑58-5B-3平2井
            // 预测单井初始日产水量在30-50m3，预测稳产气量在15000m3左右。</h2>；
            // <h2>注意：现场施工前请落实邻井压裂情况与上表数据是否一致。</h2>）。
            // 这类「结构上不像章节」的标题必须降级成普通段落，否则正文会被排成大号标题。
            if (!isChapterHeading(n)) {
                n.name = "p";
                out.add(n);
                continue;
            }
            String raw = n.text() == null ? "" : n.text().trim();
            String label = raw.replaceAll("\\s+", "");
            if (label.isEmpty()) continue;                       // 空标题（如 <h1></h1>）直接丢
            // 同名重复标题（模板标题 + 源标题各来一次）只留一个
            if (!seen.add(label)) {
                continue;
            }
            String k = norm(raw);
            Integer targetLv = selfKeys != null ? selfKeys.get(k) : null;
            if (targetLv == null && sections != null) {
                targetLv = lookupLevelByTitle(sections, k);
            }
            if (targetLv == null) targetLv = baseLevel + 1;       // 不在骨架里 → 挂在当前章节下一级
            int lv = Math.max(1, Math.min(6, targetLv));
            n.name = "h" + lv;
            out.add(n);
        }
        return out;
    }

    /** 在全量骨架里按标题键查级别。 */
    private static Integer lookupLevelByTitle(List<JsonNode> sections, String key) {
        if (sections == null || key == null || key.isEmpty()) return null;
        for (JsonNode s : sections) {
            String no = textOf((ObjectNode) s, "no", "");
            String title = textOf((ObjectNode) s, "title", "");
            if (key.equals(norm(title)) || key.equals(norm(ContentModel.joinNo(no, title)))) {
                return s.hasNonNull("level") ? s.get("level").asInt() : 1;
            }
        }
        return null;
    }

    /** 该骨架章节后面是否紧跟更深的子小节。 */
    private static boolean hasChildSection(List<JsonNode> sections, JsonNode self) {
        if (sections == null) return false;
        int idx = sections.indexOf(self);
        if (idx < 0 || idx + 1 >= sections.size()) return false;
        int lv = self.hasNonNull("level") ? self.get("level").asInt() : 1;
        JsonNode next = sections.get(idx + 1);
        int nlv = next.hasNonNull("level") ? next.get("level").asInt() : 1;
        return nlv > lv;
    }

    /**
     * 切分：把「标题 + 其后的兄弟块」归成一个章节块。
     *
     * <p>遍历 {@code roots}，遇到标题就开启一个新的「当前章节」，随后的非标题块
     * 全部塞进该章节名下；直到遇到下一个标题为止。这样
     * {@code <h1>一、基础数据</h1><p>…</p><h2>1、基本数据</h2><p>…</p>} 会被拆成
     * 「一、基础数据 → [p]」和「1、基本数据 → [p]」两个块。
     *
     * <p>标题之前的散装内容（前言）没有归属章节，用一个 {@code null} 键的
     * 「前言块」收集，最后由 {@link #renderBodyBySkeleton} 的兜底逻辑处理。
     */
    private ContentModel splitBySections(List<HtmlNode> roots) {
        ContentModel m = new ContentModel();
        HtmlNode current = null;                 // 当前正在归集的标题节点
        List<HtmlNode> preamble = new ArrayList<>();   // 第一个标题之前的散装内容
        // 当前是否处于「命名式小节」（（一）作业队负责 / (二)压裂队负责 …）的正文里。
        // 这类小节的条目体系是「1、… 2、… （1）… （2）…」，全部属于它的正文；
        // 一旦把「2、化工原材料准备」当成新章节，父小节正文就被切断（实测）。
        boolean namedSectionOpen = false;

        for (HtmlNode n : roots) {
            // 只有「看起来像章节」的标题才切分章节。
            // 源文档的 h1~h6 常常被 Word 误用（例如把「第二段泵注程序…」标成 h1、
            // 把图题「附图3 …」标成 h2）。若照单全收，章节会被切碎、正文被当成标题，
            // 图片也会跟着错位（本次实测：三、压裂工程设计方案 被消费两次 + 图片落到十一）。
            if (isSectionStart(n, namedSectionOpen)) {
                // 源软件把「一、xxx」「1）xxx」这类标题写成了普通 <p>，
                // 这里就地提升成等效标题（h1/h2），否则整篇没有标题、
                // 骨架匹配全面失效、全部内容被追加到文末（实测地质设计源文档）。
                upgradeToHeading(n);
                // 命名式小节 → 开启正文态；其它章节（含「4、井控要求」这类编号章节）
                // → 关闭正文态，保持原有的编号章节切分行为不变。
                namedSectionOpen = isNamedSection(n);
                m.headings.add(n);
                m.hasAnyHeading = true;
                m.headingKeys.put(n, norm(n.text()));   // 固化归一化键，供追加阶段判重
                current = n;
                m.bodies.put(n, new ArrayList<HtmlNode>());
            } else if (current != null) {
                m.bodies.get(current).add(n);
            } else if (!isSourceCoverText(n.text())) {
                // 源文档封面/抬头文案（沁水盆地郑庄区块… / 郑58-5B井组压裂地质设计 /
                // 中国石油天然气股份有限公司 / … / 二〇二五年三月十四日）必须丢弃，
                // 否则会被「追加模板外章节」搬到正文末尾。成品封面一律用模板封面。
                preamble.add(n);
            }
        }

        // 前言块挂在 null 上，便于兜底渲染时识别
        if (!preamble.isEmpty()) {
            m.bodies.put(null, preamble);
        }
        return m;
    }

    /**
     * 源文档封面/抬头文案 —— 识别到就整块丢弃（不参与正文，也不再当成品封面）。
     *
     * <p>实测地质设计源文档头 6 个块就是封面文案，之前被追加到正文末尾。
     */
    private static boolean isSourceCoverText(String t) {
        if (t == null) return false;
        String s = t.trim();
        if (s.isEmpty()) return true;                       // 空段（封面留白）一律不要
        if (s.length() > 30) return false;                  // 封面文案都很短
        // 带章节编号（一、/1、/（1）/1）/第N章）的短句一定不是封面文案 ——
        // 否则「3、本区块渗透率」会因含「区块」被误判成封面而丢掉整段正文。
        if (s.matches("^[一二三四五六七八九十百]+\\s*、.*")) return false;
        if (s.matches("^[0-9]+\\s*[、.．]\\s*\\S.*")) return false;
        if (s.matches("^[（(]\\s*[0-9０-９一二三四五六七八九十]+\\s*[)）]\\s*\\S.*")) return false;
        if (s.matches("^[0-9]+\\s*[)）]\\s*\\S.*")) return false;
        if (s.matches("^第\\s*[0-9一二三四五六七八九十]+\\s*[章节].*")) return false;
        // 纯符号（书名号/空白/破折号等）不算正文
        if (s.matches("^[\\s\\-_—－·、,，.。:：;；()（）【】<>《》\"'`~]*$")) return true;
        if (s.matches("^[（(].*[)）]$")) return true;                              // （郑58-5B-3平1、郑58-5B-3平2井）
        // 封面抬头（如「沁水盆地郑庄区块郑试59井区」）——「区块」单独出现不算，
        // 必须与构造单元词同现，避免把「本区块渗透率」这类正文标题误吞。
        if (s.matches(".*(盆地|凹陷|构造带|井区).*")) return true;
        if (s.contains("区块") && s.matches(".*(沁水|鄂尔多斯|四川|松辽|塔里木|柴达木|准噶尔|渤海湾|盆地|凹陷).*")) return true;
        if (s.matches(".*(地质设计|工程设计|方案设计)$")) return true;              // 郑58-5B井组压裂地质设计
        if (s.contains("股份有限公司") || s.contains("油田分公司")
                || s.contains("勘探开发研究院") || s.contains("油田公司")) return true;
        if (s.matches("^[〇零一二三四五六七八九十百千0-9]*年.*")) return true;        // 二〇二五年三月十四日
        return false;
    }

    /**
     * 该块是否「开启一个新章节」。
     *
     * <p>三层判定：① 本身是 h1~h6 且结构上像章节；② 文本自带章节编号
     * （{@code 一、xxx} / {@code N、xxx} / {@code N）xxx} / {@code 第N章}）。
     * 第二层是为了救「源软件未加标题样式、只靠编号分层」的文档（本次实测地质设计）。
     */
    private static boolean isSectionStart(HtmlNode n) {
        return isSectionStart(n, false);
    }

    /**
     * 带「命名式小节正文态」标记的分章节判定。
     *
     * @param namedSectionOpen 当前所在小节是否为「（一）作业队负责」这类**命名式**小节。
     *                         为真时，其内部再出现「2、xxx」「（1）xxx」一律视作正文条目，
     *                         不再另起章节（否则父小节正文被截断、内容错序丢失）。
     */
    private static boolean isSectionStart(HtmlNode n, boolean namedSectionOpen) {
        // 源文档封面/抬头文案（沁水盆地…/XX井组压裂地质设计/…/二〇二五年三月十四日）
        // 绝不能当章节 —— 否则会被「追加模板外章节」搬到正文末尾。
        if (isSourceCoverText(n.text())) return false;
        // 编号条目归属判定：父级小节是「（一）作业队负责」「(二)压裂队负责」这类
        // **命名式**小节时，其下的「2、化工原材料准备」「（1）支撑剂准备」属于该小节的
        // 正文条目体系，不是独立章节（「（一）」本身仍能被识别为章节，见外层的命名式判定）。
        // 反例（实测）：把它们当章节会让「（二）压裂队负责」的 body 在第一条就断掉，
        // 后续正文被挂到「四、压裂前各项准备」直属位置（错序），或被追加到文末；
        // 「（三）」的正文也会因同名去重整块消失。
        //
        // 但「效果预测：」这类语义路由表里登记的短标题仍要独立成节 —— 它形如「xx：」，
        // 若不切出来会被并入上一小节正文（实测落到「二、设计依据」下，位置错误）。
        if (namedSectionOpen && semanticSoloHeading(n.text())) return true;
        // 下一个「命名式小节」本身（（二）压裂队负责 / (三)建设单位负责）永远是新章节。
        if (namedSectionOpen && isNamedSection(n)) return true;
        // 一级编号（「五、压裂施工步骤」「第5章 …」）永远是新章节 —— 命名式小节的
        // 正文态只覆盖本章内部的 1、/（1）条目体系，遇到下一个一级章节必须收尾，
        // 否则「（三）山西煤层气公司负责」会把第五～十一章全部吞进自己正文（实测 130 块）。
        if (namedSectionOpen && n.text() != null
                && n.text().trim().matches("^[一二三四五六七八九十百]+\\s*、.*|^第\\s*[0-9一二三四五六七八九十]+\\s*章.*")) {
            return true;
        }
        if (namedSectionOpen) return false;
        if (headingLevel(n.name) > 0 && isChapterHeading(n)) return true;
        return isNumberedHeadingText(n.text());
    }

    /**
     * 「命名式小节」：形如「（一）作业队负责」「(二)压裂队负责」「（三）山西煤层气公司负责」——
     * 括号序号 + 中文名称（首字非数字）。
     *
     * <p>与「（1）支撑剂准备」区别在于：后者括号里是数字、名字前无实义名词体系，
     * 属于上一条目下的子项。这里用「括号内为一~十的中文数字」+「名字不以数字开头」区分。
     */
    private static boolean isNamedSection(HtmlNode n) {
        String t = n == null || n.text() == null ? "" : n.text().trim();
        if (t.isEmpty() || t.length() > 30) return false;
        return t.matches("^[（(]\\s*[一二三四五六七八九十]\\s*[)）]\\s*[^0-9０-９\\s].*");
    }

    /**
     * 形如「效果预测：」的短标题：语义路由表里已登记、但既无编号又非白名单章节标题。
     *
     * <p>这类标题在源文档里被误标成 h2/h3，且以冒号结尾（{@code isChapterHeading}
     * 会因此判否）。但它们确实是独立的语义小节，必须切出来单独投递。
     */
    private static boolean semanticSoloHeading(String raw) {
        if (raw == null) return false;
        String t = raw.trim();
        if (t.isEmpty() || t.length() > 12) return false;
        // 必须以冒号结尾（「效果预测：」「效果预测:」）
        if (!(t.endsWith("：") || t.endsWith(":"))) return false;
        return semanticTarget(t) != null;
    }

    /** 文本本身是否带章节编号（编号层次由调用方决定）。 */
    private static boolean isNumberedHeadingText(String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty() || t.length() > 40) return false;
        if (t.matches("^(附\\s*图|附\\s*表|图|表)\\s*[0-9０-９一二三四五六七八九十].*")) return false;
        // 以标点收尾 = 完整句子，绝不是章节标题。
        // 实测源文档里有整段正文被误加编号的情况（「8、正式压裂结束后停泵测压降30min并提供…。」），
        // 若不拦，它会开一个新章节，把后续内容整体从上一章剥离。
        if (t.matches(".*\\S[。；;，,]\\s*$")) return false;
        // 带编号 + 含逗号顿号 + 字数较多 → 是编号列表里的正文条目（「1、顶替结束后逐级降低排量，
        // 要求每级排量降低幅度不超过1m3/min…」），不是章节。真实的「1、基本数据」只有 6 个字。
        if (t.length() > 24 && t.matches(".*[，,、；;：:].*")) return false;
        // 「编号 + 短标题 + 冒号 + 说明」= 正文条目，不是章节标题。
        // 实测模板固定文案「5、射孔：用油管将射孔枪送到射孔位置」被误判成章节后，
        // 它下面的「，按照射孔方案执行…」被截断成独立段落，源文档的表5/表6 又被插进断口，
        // 整段落到「四、压裂前各项准备」下（正确位置是「(一)作业队负责」的正文里）。
        if (t.matches("^[0-9]+\\s*[、.．]\\s*[^：:，,。；;]{1,12}[：:]\\s*\\S.*")) return false;
        if (t.matches("^[一二三四五六七八九十百]+\\s*、.*")) return true;                         // 一、基础数据
        // 「5、射孔：用油管将射孔枪送到射孔位置」「5、射孔：」这类标题 —
        // 句子很短（≤24 字）说明是标题 + 简短说明，不是编号列表正文。
        // 判为章节后，后续正文（含表5/表6）才不会丢掉标题、变成两段孤立文字（实测）。
        if (t.matches("^[0-9]+\\s*[、.．]\\s*\\S.*")) return true;                               // 1、基本数据
        if (t.matches("^[（(]\\s*[0-9０-９一二三四五六七八九十]+\\s*[)）]\\s*\\S.*")) return true;   // （1）xx
        if (t.matches("^[0-9]+\\s*[)）]\\s*\\S.*")) return true;                                 // 1）历史措施：
        if (t.matches("^第\\s*[0-9一二三四五六七八九十]+\\s*[章节].*")) return true;               // 第3章
        return false;
    }

    /**
     * 把「普通 &lt;p&gt; 但自带章节编号」的块就地升级成标题节点，
     * 使下文的 headingLevel / 匹配逻辑能统一处理。
     */
    private static void upgradeToHeading(HtmlNode n) {
        if (n == null) return;
        if (headingLevel(n.name) > 0) return;          // 已经是标题
        if (!"p".equals(n.name)) return;               // 只升级普通段落
        n.name = "h" + numberedHeadingLevel(n.text());
    }

    /** 依据编号形式推断层级：一、→1，N、/第N章→2，N）/（N）→3。 */
    private static int numberedHeadingLevel(String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.matches("^第\\s*[0-9一二三四五六七八九十]+\\s*章.*")) return 1;
        if (t.matches("^[一二三四五六七八九十百]+\\s*、.*")) return 1;
        if (t.matches("^[0-9]+\\s*[、.．]\\s*\\S.*")) return 2;
        if (t.matches("^[（(]\\s*[0-9０-９一二三四五六七八九十]+\\s*[)）]\\s*\\S.*")) return 3;
        if (t.matches("^[0-9]+\\s*[)）]\\s*\\S.*")) return 3;
        return 2;
    }

    /**
     * 判断一个标题节点是否「结构上像章节」。
     *
     * <p>白名单：{@code 一、xx} / {@code 1、xx} / {@code （1）xx} / {@code (一) xx} /
     * {@code 第N章/节}。黑名单（即使被标成 h1 也不算标题）：
     * {@code 附图N …}、{@code 表N …}、以冒号/逗号结尾的长句、纯文字段落等。
     */
    private static boolean isChapterHeading(HtmlNode n) {
        String t = n.text();
        if (t == null) return false;
        t = t.trim();
        if (t.isEmpty() || t.length() > 40) return false;   // 章节标题不会很长

        // 明显是图题 / 表题 —— 绝不能当章节
        if (t.matches("^(附\\s*图|附\\s*表|图|表)\\s*[0-9０-９一二三四五六七八九十].*")) return false;

        // 带编号 + 含逗号顿号 + 字数较多 → 是编号列表里的正文条目（「1、顶替结束后逐级降低排量，
        // 要求每级排量降低幅度不超过1m3/min…」），不是章节。真实的「1、基本数据」只有 6 个字。
        if (t.length() > 24 && t.matches(".*[，,、；;].*")) return false;
        // 「编号 + 短标题 + 冒号 + 说明」= 正文条目（同 isNumberedHeadingText，
        // 模板文案「5、射孔：用油管将射孔枪送到射孔位置」不能被切成章节）
        if (t.matches("^[0-9]+\\s*[、.．]\\s*[^：:，,。；;]{1,12}[：:]\\s*\\S.*")) return false;

        // 章节编号白名单
        if (t.matches("^[一二三四五六七八九十百]+\\s*、.*")) return true;               // 一、基础数据
        if (t.matches("^[0-9]+\\s*[、.．]\\s*\\S.*")) return true;                     // 1、基本数据 / 1.1
        if (t.matches("^[（(]\\s*[0-9０-９一二三四五六七八九十]+\\s*[)）]\\s*\\S.*")) return true;  // （1）xx / (一) xx
        if (t.matches("^第\\s*[0-9一二三四五六七八九十]+\\s*[章节].*")) return true;      // 第3章

        // 以句号/冒号结尾、含逗号的，视为正文
        if (t.endsWith("。") || t.endsWith("：") || t.endsWith(":") || t.endsWith("；") || t.endsWith(";")) return false;
        if (t.contains("，") || t.contains(",")) return false;

        // 黑名单后缀：这些词结尾的短句是「小节 / 图注 / 说明」，不是章节标题。
        // 源文档把它们误标成了 h1~h3（实测把「施工泵注程序」「第二段（桥塞位置2005m）泵注程序」
        // 当成独立章节，导致泵注程序表被追加到全文末尾、脱离「五、压裂施工步骤」）。
        if (t.matches(".*(程序|示意图|布置图|流程图|柱状图|曲线图|成果图|构造图|剖面图|清单|明细|附表|附图)$")) return false;
        // 「第N段…」「第N步…」是段次说明而非章标题（章标题是「第N章/节」）
        if (t.matches("^第\\s*[0-9０-９一二三四五六七八九十]+\\s*[段步次层级].*")) return false;

        // 兜底：仅接受「无编号的一级标题」。
        // 真实中文章节几乎都带编号（一、/1、/（1）/第N章）。放宽到 h1~h3 会把
        // 大量短句误判成章节，从而把正文切碎并把内容挤到文末。
        return headingLevel(n.name) == 1 && t.length() <= 24;
    }

    private static int headingLevel(String tag) {
        if (tag == null || tag.length() != 2 || tag.charAt(0) != 'h') return 0;
        char c = tag.charAt(1);
        return (c >= '1' && c <= '6') ? (c - '0') : 0;
    }

    private static boolean isBlockNode(HtmlNode n) {
        switch (n.name) {
            case "p":
            case "div":
            case "table":
            case "ul":
            case "ol":
            case "hr":
            case "img":
            case "br":
            case "figure":
            case "blockquote":
                return true;
            default:
                return false;
        }
    }

    /* ============================================================
     *  渲染
     * ============================================================ */

    private void renderNodes(XWPFDocument doc, List<HtmlNode> nodes) {
        if (nodes == null) return;
        // 折叠连续重复的标题（模板已输出「3、本区块渗透率」，源 HTML 又带一个同名空标题）
        for (HtmlNode node : dedupeHeadings(nodes)) {
            renderNode(doc, node);
        }
    }

    /** 若文本是图题/表题则返回去空白标签，否则返回 null（不打断去重链）。 */
    private static String maybeCaptionLabel(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.isEmpty() || t.length() > 50) return null;
        return isFigureCaptionText(t) ? labelOf(t) : null;
    }

    private void renderNode(XWPFDocument doc, HtmlNode node) {
        String tag = node.name;
        switch (tag) {
            case "h1":
            case "h2":
            case "h3":
            case "h4":
            case "h5":
            case "h6": {
                renderHeading(doc, node, tag.charAt(1) - '0');
                break;
            }
            case "p": {
                renderParagraph(doc, node);
                break;
            }
            case "div": {
                // 修复：div 只下钻 children 会丢掉 <img>（img 是 void 标签，
                // 解析时进了 mixed 的 HtmlNode 分支但不在 children 里）。
                // 这里改为按 mixed 顺序重放，确保 div 里的图片/文本不丢。
                renderMixedInOrder(doc, node);
                break;
            }
            case "figure": {
                renderMixedInOrder(doc, node);
                break;
            }
            case "table": {
                renderTable(doc, node);
                break;
            }
            case "ul":
            case "ol": {
                renderList(doc, node, "ol".equals(tag));
                break;
            }
            case "hr": {
                XWPFParagraph p = doc.createParagraph();
                XWPFRun r = p.createRun();
                r.setText("————————————————————————————————");
                r.setColor("BBBBBB");
                break;
            }
            case "img": {
                renderStandaloneImage(doc, node);
                break;
            }
            case "br": {
                doc.createParagraph();
                break;
            }
            default: {
                if (node.isTextCarrier()) {
                    // 裸文本：包成一段
                    XWPFParagraph p = doc.createParagraph();
                    p.setSpacingAfter(60);
                    addRun(p, node.text(), font("body"));
                } else {
                    renderMixedInOrder(doc, node);
                }
            }
        }
    }

    /**
     * 按 {@code mixed} 的出现顺序重放子内容。
     *
     * <p>为什么需要它：{@code <div>} 里可能是「文本 + &lt;img&gt; + 文本」，
     * 而 {@code children} 只含元素节点、{@code mixed} 才含文本。旧实现只遍历
     * {@code children}，导致 div 内的独立图片被整段丢弃。
     */
    private void renderMixedInOrder(XWPFDocument doc, HtmlNode container) {
        List<HtmlNode> pendingInline = new ArrayList<>();

        for (Object o : container.mixed) {
            if (o instanceof String) {
                String text = (String) o;
                if (text.trim().isEmpty()) continue;
                HtmlNode pseudo = new HtmlNode("#text");
                pseudo.mixed.add(text);
                pendingInline.add(pseudo);
            } else if (o instanceof HtmlNode) {
                HtmlNode child = (HtmlNode) o;
                if (isBlockNode(child) && !"img".equals(child.name)) {
                    flushInline(doc, pendingInline);
                    renderNode(doc, child);
                } else {
                    // 行内元素（含 img）继续攒着，一起成段
                    pendingInline.add(child);
                }
            }
        }
        flushInline(doc, pendingInline);
    }

    private void flushInline(XWPFDocument doc, List<HtmlNode> pending) {
        if (pending.isEmpty()) return;
        boolean onlyWhitespace = true;
        for (HtmlNode n : pending) {
            if (!n.text().trim().isEmpty() || "img".equals(n.name)) {
                onlyWhitespace = false;
                break;
            }
        }
        if (onlyWhitespace) {
            pending.clear();
            return;
        }
        XWPFParagraph p = doc.createParagraph();
        p.setSpacingAfter(60);
        for (HtmlNode n : pending) {
            if ("img".equals(n.name)) {
                addPictureToParagraph(p, n, font("body"));
            } else {
                addRun(p, n.text(), font("body"));
            }
        }
        pending.clear();
    }

    private void renderHeading(XWPFDocument doc, HtmlNode node, int level) {
        String key = level <= 1 ? "heading1" : (level == 2 ? "heading2" : "heading3");
        FontSpec fs = font(key);

        XWPFParagraph p = doc.createParagraph();
        p.setSpacingBefore(200);
        p.setSpacingAfter(120);
        if (isCentered(node)) {
            p.setAlignment(ParagraphAlignment.CENTER);
        }
        renderInlines(p, node, fs, false, null);

        if (p.getRuns().isEmpty()) {
            addRun(p, node.text(), fs);
        }
        setOutlineLevel(p, fs.outlineLevel != null ? fs.outlineLevel : Math.max(0, level - 1));
        lastCaptionLabel = maybeCaptionLabel(node.text());
    }

    private void renderParagraph(XWPFDocument doc, HtmlNode node) {
        // 兜底：<p> 里包了 <table>（源 HTML / 前端拼装时会出现「<p>…<table>…</table>…</p>」）。
        // 若按行内内容渲染，表格会被压成一行文字 —— 这正是「基本数据 / 套管数据 表格不显示」的成因。
        // 这里按 mixed 顺序拆开：文字段照常出段落，表格单独走 renderTable 出真表格。
        List<HtmlNode> innerTables = collectTablesDeep(node);
        if (!innerTables.isEmpty()) {
            renderParagraphWithTables(doc, node);
            return;
        }

        String text = node.text() == null ? "" : node.text().trim();
        // 图题 / 表题（「图1 …」「表2 …」「附图3 …」）按模板 caption 样式：
        // 小一号黑体 + 居中 + 不带首行缩进。
        boolean caption = isFigureCaptionText(text);
        FontSpec fs = font(caption ? "caption" : "body");

        XWPFParagraph p = doc.createParagraph();
        p.setSpacingAfter(caption ? 80 : 60);

        boolean centered = caption || isCentered(node)
                || "center".equalsIgnoreCase(fs.alignment);
        if (centered) {
            p.setAlignment(ParagraphAlignment.CENTER);
        }
        // 图题必须与紧随其后的图片同页：附图尺寸大（十几 cm），
        // 图题落在页底时 Word 会把图片整块推到下一页，出现「图题在本页末、图在下一页」
        // 的断头现象（实测附图3）。keepNext = 「与下段同页」。
        // ⚠️ POI 3.16 的 XWPFParagraph 既没有 setKeepNext，getCTPPr 也是 private，
        //    只能走 getCTP().getPPr() / addNewPPr()。
        if (caption) {
            CTPPr ppr = p.getCTP().getPPr();
            if (ppr == null) ppr = p.getCTP().addNewPPr();
            // keepNext 未设置时 getter 返回 null，必须 addNew 再赋值
            if (ppr.getKeepNext() == null) ppr.addNewKeepNext();
            ppr.getKeepNext().setVal(STOnOff.Enum.forInt(1));
        }

        renderInlines(p, node, fs, false, null);

        if (p.getRuns().isEmpty()) {
            // 空段落：保留，用于视觉空行
            XWPFRun r = p.createRun();
            applyFont(r, fs);
            r.setText("");
            return;
        }

        if (!centered && !isTagOnly(node) && fs.firstLineIndent != null) {
            setFirstLineIndent(p, fs.firstLineIndent);
        }
        // 记录图题/表题，供 renderStandaloneImage 去重（源图题段 + 图片 alt 图注段重复）
        lastCaptionLabel = maybeCaptionLabel(node.text());
    }

    /**
     * 深度收集一个节点内部（含 mixed 与 children）的所有 {@code <table>}。
     *
     * <p>{@code <p>} 里出现表格属于非法 HTML，但源文档解析与前端拼装都会产生这种结构
     * （典型：<code>&lt;p&gt;表1 基础数据表&lt;table&gt;…&lt;/table&gt;&lt;/p&gt;</code>）。
     * 解析器的隐式闭合规则只在「同类块」间生效，遇到 table 不会自动把 p 关掉，
     * 于是整张表被塞进段落 → 按行内渲染就只剩一行文字。
     */
    private List<HtmlNode> collectTablesDeep(HtmlNode node) {
        List<HtmlNode> out = new ArrayList<>();
        collectTablesDeep(node, out, 0);
        return out;
    }

    private void collectTablesDeep(HtmlNode node, List<HtmlNode> out, int depth) {
        if (node == null || depth > 6) return;
        for (Object o : node.mixed) {
            if (!(o instanceof HtmlNode)) continue;
            HtmlNode c = (HtmlNode) o;
            if ("table".equals(c.name)) {
                out.add(c);
            } else {
                collectTablesDeep(c, out, depth + 1);
            }
        }
        for (HtmlNode c : node.children) {
            if ("table".equals(c.name)) {
                if (!out.contains(c)) out.add(c);
            } else {
                collectTablesDeep(c, out, depth + 1);
            }
        }
    }

    /**
     * 把「段落里包着表格」的混合内容按出现顺序拆开渲染：
     * 表格前的文字 → 普通段落；表格 → 真 Word 表格；表格后的文字 → 新段落。
     *
     * <p>表格在 body 里必须是段落的兄弟节点，不能嵌在 {@code <w:p>} 内
     * （Word 会直接判文件损坏），所以不能沿用 renderInlines。
     */
    private void renderParagraphWithTables(XWPFDocument doc, HtmlNode node) {
        try {
            List<HtmlNode> segment = new ArrayList<>();   // 累积待成段的文字/行内节点
            for (Object o : node.mixed) {
                if (o instanceof HtmlNode && "table".equals(((HtmlNode) o).name)) {
                    flushInlineSegment(doc, segment);
                    renderTable(doc, (HtmlNode) o);
                    continue;
                }
                if (o instanceof String) {
                    HtmlNode t = HtmlNode.text((String) o);
                    segment.add(t);
                    continue;
                }
                if (o instanceof HtmlNode) {
                    HtmlNode c = (HtmlNode) o;
                    if (!collectTablesDeep(c).isEmpty()) {
                        // 行内壳里还套着表格：展开处理
                        flushInlineSegment(doc, segment);
                        renderParagraphWithTables(doc, c);
                        continue;
                    }
                    segment.add(c);
                }
            }
            flushInlineSegment(doc, segment);
            // 若节点 own 的 children 里还有未被 mixed 覆盖的表格（部分解析路径会重复登记）
            for (HtmlNode c : node.children) {
                if ("table".equals(c.name)) renderTable(doc, c);
            }
            log.debug("段落内嵌表格已按顺序拆开渲染，表格 {} 个", collectTablesDeep(node).size());
        } catch (Throwable e) {
            log.warn("渲染段落内嵌表格失败（回退为文本）: {}", e.toString());
            renderInlines(doc.createParagraph(), node, font("body"), false, null);
        }
    }

    /** 把累积的行内片段渲染成一个段落；片段为空则跳过。 */
    private void flushInlineSegment(XWPFDocument doc, List<HtmlNode> segment) {
        if (segment == null || segment.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (HtmlNode n : segment) {
            String t = n.text();
            if (t != null) sb.append(t);
        }
        if (sb.toString().trim().isEmpty()) {
            segment.clear();
            return;
        }
        XWPFParagraph p = doc.createParagraph();
        p.setSpacingAfter(60);
        HtmlNode virtual = new HtmlNode("p");
        virtual.mixed.addAll(segment);
        String text = sb.toString().trim();
        FontSpec fs = font(isFigureCaptionText(text) ? "caption" : "body");
        renderInlines(p, virtual, fs, false, null);
        if (p.getRuns().isEmpty()) {
            addRun(p, text, fs);
        }
        segment.clear();
    }

    /** 段落首行缩进（POI 3.16 无直接 API）。 */
    private void setFirstLineIndent(XWPFParagraph p, int twips) {
        try {
            CTPPr pPr = p.getCTP().isSetPPr() ? p.getCTP().getPPr() : p.getCTP().addNewPPr();
            CTInd ind = pPr.isSetInd() ? pPr.getInd() : pPr.addNewInd();
            ind.setFirstLine(BigInteger.valueOf(twips));
        } catch (Exception e) {
            log.debug("设置首行缩进失败: {}", e.getMessage());
        }
    }

    /**
     * 渲染段落的行内内容。
     *
     * @param fallback 该段落的基础字体；遇到 {@code <font color>} / {@code style="color"} 时克隆后改色
     */
    private void renderInlines(XWPFParagraph p, HtmlNode node, FontSpec fallback,
                               boolean bold, String forcedColor) {
        for (Object child : node.mixed) {
            if (child instanceof String) {
                String text = (String) child;
                if (text.isEmpty()) continue;
                FontSpec fs = cloneFont(fallback);
                fs.bold = fs.bold || bold;
                if (forcedColor != null) fs.color = forcedColor;
                addRun(p, text, fs);
            } else if (child instanceof HtmlNode) {
                HtmlNode n = (HtmlNode) child;
                String t = n.name;

                if ("#text".equals(t)) {
                    FontSpec fs = cloneFont(fallback);
                    fs.bold = fs.bold || bold;
                    if (forcedColor != null) fs.color = forcedColor;
                    addRun(p, n.text(), fs);
                    continue;
                }
                if ("br".equals(t)) {
                    XWPFRun run = p.createRun();
                    applyFont(run, fallback);
                    run.setBold(bold);
                    run.addBreak();
                    continue;
                }
                if ("img".equals(t)) {
                    addPictureToParagraph(p, n, fallback);
                    continue;
                }
                if ("span".equals(t) && n.hasClass("annotation-tag")) {
                    String label = n.text();
                    if (label == null || label.isEmpty()) label = "批注";
                    FontSpec tagFs = font("annotationTag");
                    tagFs = cloneFont(tagFs);
                    if (tagFs.color == null) tagFs.color = DEFAULT_TAG_COLOR;
                    addRun(p, "[" + label + "]", tagFs);
                    continue;
                }
                if ("span".equals(t) && (n.hasClass("well-name-hint") || n.hasClass("well-tag"))) {
                    FontSpec fs = cloneFont(fallback);
                    fs.bold = true;
                    fs.color = "303133";
                    addRun(p, n.text(), fs);
                    continue;
                }

                boolean childBold = bold || isBoldTag(t);
                String color = forcedColor;
                if ("font".equals(t) && n.attr("color") != null) {
                    color = normalizeColor(n.attr("color"));
                }
                if ("span".equals(t) && n.styleContains("color")) {
                    String c = extractStyleColor(n);
                    if (c != null) color = c;
                }
                renderInlines(p, n, fallback, childBold, color);
            }
        }
    }

    private boolean isBoldTag(String tag) {
        return "strong".equals(tag) || "b".equals(tag) || "th".equals(tag);
    }

    /* ============================================================
     *  表格
     * ============================================================ */

    private void renderTable(XWPFDocument doc, HtmlNode tableNode) {
        /*
         * 取行：直接子级 <tr> + <thead>/<tbody>/<tfoot> 里的 <tr>，**两者合并**（不是二选一）。
         *
         * ⚠️ 旧实现是「先 findChildren("tr")，只有结果为空才去 thead/tbody 里找」。
         *    这个兜底条件写错了：本系统生成的表格几乎都是
         *    `<table><thead>…</thead><colgroup>…</colgroup><tbody>…</tbody></table>`，
         *    直接子级里一个 <tr> 都没有 —— 本该走兜底。
         *    但一旦某张表两种写法混着来（或 thead 被解析器提到直接子级），
         *    findChildren 拿到 1~2 行非空，兜底就被跳过，<tbody> 里的数据行整片丢失。
         *    实测「施工泵注程序」主压裂表：HTML 侧 21 行，导出后只剩 2 行表头。
         *    合并收集后，两种嵌套方式都能拿全，且不会重复（每个 <tr> 只有一个父节点）。
         */
        List<HtmlNode> rows = new ArrayList<>(tableNode.findChildren("tr"));
        for (HtmlNode c : tableNode.children) {
            if ("thead".equals(c.name) || "tbody".equals(c.name) || "tfoot".equals(c.name)) {
                rows.addAll(c.findChildren("tr"));
            }
        }
        if (rows.isEmpty()) {
            log.warn("表格跳过渲染：未找到任何 <tr>（class={}）", tableNode.attr("class"));
            return;
        }

        /*
         * 列数必须按「逻辑列」算 —— 即每行 colspan 之和，而不是 td 个数。
         *
         * ⚠️ 这是个容易踩的坑：{@code cellsOf()} 返回的是物理 td 列表，不带 colspan 展开。
         *    两行表头里第一行有「射孔井段（m）」colspan=2，于是第一行 10 个 td、第二行 11 个 td，
         *    按 td 数取 max 得到 11（这次恰好对）。但同一张表里如果有 colspan=4 的「总计」行，
         *    它的 td 数只有 8，比 11 小，max 仍是 11 —— 看上去没错；
         *    可一旦某张表**所有行**都带 colspan（如「泵送桥勒」这种宽合并表），
         *    按 td 数算就会把表做窄，Word 里最后一列直接被截掉。
         *    用 span 之和算，任何形态都不会错。
         */
        int maxCols = 0;
        for (HtmlNode r : rows) {
            maxCols = Math.max(maxCols, logicalColsOf(r));
        }
        if (maxCols == 0) {
            log.warn("表格跳过渲染：{} 行里没有任何单元格", rows.size());
            return;
        }

        XWPFTable table = doc.createTable(rows.size(), maxCols);
        applyTableBorders(table);
        ensureTblGrid(table, maxCols);
        applyColumnWidths(table, rows, maxCols);

        FontSpec headerFs = font("tableHeader");
        FontSpec cellFs = font("tableCell");

        for (int ri = 0; ri < rows.size(); ri++) {
            HtmlNode rowNode = rows.get(ri);
            XWPFTableRow row = table.getRow(ri);
            List<HtmlNode> cells = cellsOf(rowNode);
            boolean headerRow = !cells.isEmpty() && "th".equals(cells.get(0).name);
            boolean wellRow = rowNode.hasClass("well-row") || rowNode.hasClass("merged-row-well");

            /*
             * 带 colspan 的行：源 td 数量少于「物理格数」，多出来的物理单元格必须**删掉**，
             * 否则 Word 会认为该行总列数 = 各 tc 的 gridSpan 之和，出现「合计」后面拖一串空格。
             *
             * ⚠️ 两个都不能用 maxCols 比：maxCols 现在是**逻辑列数**（span 之和）。
             *    两行表头里第一行「射孔井段（m）」colspan=2，逻辑 11 列但只 10 个 td，
             *    若拿 cells.size()(10) < maxCols(11) 去裁，会把 11 个物理格裁成 10 个，
             *    第二行（11 个 td）跟着受影响 —— 表头最后一列直接消失。
             *    正确做法：每行按自己的**逻辑列数**比，
             *    物理格数 = maxCols - (逻辑列数 - td 个数)。
             */
            int rowLogical = logicalColsOf(rowNode);
            int physKeep = Math.max(cells.size(), maxCols - Math.max(0, rowLogical - cells.size()));
            if (physKeep < maxCols) {
                shrinkRowTo(row, physKeep);
            }

            for (int ci = 0; ci < cells.size(); ci++) {
                XWPFTableCell cell = row.getCell(ci);
                if (cell == null) continue;
                if (cell.getParagraphs().isEmpty()) {
                    cell.addParagraph();
                }
                XWPFParagraph cp = cell.getParagraphs().get(0);
                cp.setSpacingAfter(0);
                cp.setSpacingBefore(0);

                HtmlNode cellNode = cells.get(ci);
                boolean bold = headerRow || "th".equals(cellNode.name);
                FontSpec base = bold ? cloneFont(headerFs) : cloneFont(cellFs);
                base.bold = base.bold || bold;

                renderInlines(cp, cellNode, base, bold, null);

                String text = cellNode.text();
                if (cp.getRuns().isEmpty() && text != null && !text.isEmpty()) {
                    addRun(cp, text, base);
                }

                boolean shadeThis = headerRow || wellRow || cellNode.hasClass("well-cell")
                        || cellNode.hasClass("hit-well") || cellNode.hasClass("well-name-col");
                if (shadeThis) {
                    String color = headerRow
                            ? (headerFs.shading != null ? headerFs.shading : DEFAULT_HEADER_SHADING)
                            : DEFAULT_WELL_ROW_SHADING;
                    shadeCell(cell, color);
                }

                int span = Math.max(1, Math.min(attrInt(cellNode, "colspan", 1), maxCols - ci));
                if (span > 1) {
                    // 标准横向合并：起始格 gridSpan（不设 hMerge，那个是 Word 97 的旧属性，
                    // 严格解析库读不出跨列）
                    //
                    // ⚠️ 传的是 cells 列表下标 ci，不是 XWPFTableCell 的物理下标。
                    //    一行里一旦有前序 colspan，两者就不相等（前序格占 1 个 tc 却吃 2 列），
                    //    直接拿 ci 去 getTcList() 会「张冠李戴」——把 gridSpan 加到前一格上。
                    //    由 applyGridSpan 按 cells 列表自行重算物理下标。
                    applyGridSpan(row, cells, ci, span);
                }
            }
        }
        doc.createParagraph();
    }

    /**
     * 把一行的物理单元格数量裁到 {@code keep} 个（从尾部删）。
     *
     * <p>用于 colspan 行：{@code createTable(rows, maxCols)} 会一次性给每行建满
     * maxCols 个 tc，而 colspan 行的源 td 更少，多出来的空格会让 Word 把整行撑宽。
     */
    private void shrinkRowTo(XWPFTableRow row, int keep) {
        if (row == null || keep <= 0) return;
        try {
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRow tr = row.getCtRow();
            if (tr == null) return;
            while (tr.sizeOfTcArray() > keep) {
                tr.removeTc(tr.sizeOfTcArray() - 1);
            }
        } catch (Throwable e) {
            log.debug("裁剪行单元格失败: {}", e.toString());
        }
    }

    /** 取元素属性并解析为整数，失败返回默认值。 */
    private static int attrInt(HtmlNode node, String name, int def) {
        if (node == null) return def;
        String v = node.attr(name);
        if (v == null || v.trim().isEmpty()) return def;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * 用 {@code gridSpan} 做横向合并（POI 3.16 没有 {@code XWPFTableCell.setGridSpan}）。
     *
     * <p>与旧的 {@link #setGridSpan} 的区别：那个用的是 {@code w:hMerge}（Word 97 遗留属性），
     * 现代 Word 会忽略它，python-docx 之类严格解析库也读不出跨列，
     * 于是「合计」这种 colspan 行会显示成 7 个独立空格。这里改用标准的 {@code w:gridSpan}。
     *
     * <p>直接在 {@code CTTr.tcList} 上操作，不走 {@code XWPFTableRow.getCell}——
     * 后者在 colspan 行里物理下标与逻辑列并不一致，容易取错格。
     *
     * @param cells   该行的 td/th 列表（调用方已取好）
     * @param cellIdx {@code cells} 里的下标（不是物理 tc 下标）
     * @param span    跨列数
     */
    private void applyGridSpan(XWPFTableRow row, List<HtmlNode> cells, int cellIdx, int span) {
        if (row == null || span <= 1) return;
        try {
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRow tr = row.getCtRow();
            if (tr == null) return;
            java.util.List<org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTc> tcs = tr.getTcList();
            // 物理下标 = 前面每一格各占 1 个 tc
            int physFrom = cellIdx;
            if (physFrom < 0 || physFrom >= tcs.size()) return;

            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTc first = tcs.get(physFrom);
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr tcPr =
                    first.isSetTcPr() ? first.getTcPr() : first.addNewTcPr();
            CTDecimalNumber gs = tcPr.isSetGridSpan() ? tcPr.getGridSpan() : tcPr.addNewGridSpan();
            gs.setVal(java.math.BigInteger.valueOf(span));

            // 被吃掉的那几格清空正文文本。
            // ⚠️ 不能用 removeP()/removeRun() 删除段落或 run —— 那会让 XWPFTableCell 里缓存的
            // CTP 变成「已脱管对象」，后续 setSpacingAfter 之类操作直接抛
            // XmlValueDisconnectedException（实测导致整篇导出 500）。
            // 只把 w:t 的文字置空即可：gridSpan 已经让 Word 忽略这些格的内容。
            for (int i = physFrom + 1; i < Math.min(physFrom + span, tcs.size()); i++) {
                org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTc c = tcs.get(i);
                for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP p : c.getPList()) {
                    for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR r : p.getRList()) {
                        for (org.openxmlformats.schemas.wordprocessingml.x2006.main.CTText t : r.getTList()) {
                            t.setStringValue("");
                        }
                    }
                }
            }
        } catch (Throwable e) {
            log.debug("设置 gridSpan 失败: {}", e.toString());
        }
    }

    /**
     * 取一行里的单元格：**只认直接子级** 的 td/th。
     *
     * <p>不能用 {@code findChildrenMatching} 再加递归 —— 单元格里若嵌了子表格，
     * 递归会把子表格的格子也算进本行，导致列数虚高、整表错位。
     */
    /** 一行的逻辑列数 = 各 td/th 的 colspan 之和 */
    private int logicalColsOf(HtmlNode rowNode) {
        int n = 0;
        for (HtmlNode c : cellsOf(rowNode)) {
            n += Math.max(1, attrInt(c, "colspan", 1));
        }
        return n;
    }

    private List<HtmlNode> cellsOf(HtmlNode rowNode) {
        List<HtmlNode> out = new ArrayList<>();
        for (Object o : rowNode.mixed) {
            if (o instanceof HtmlNode) {
                HtmlNode c = (HtmlNode) o;
                if ("td".equals(c.name) || "th".equals(c.name)) out.add(c);
            }
        }
        if (out.isEmpty()) {
            for (HtmlNode c : rowNode.children) {
                if ("td".equals(c.name) || "th".equals(c.name)) out.add(c);
            }
        }
        return out;
    }

    private void applyTableBorders(XWPFTable table) {
        try {
            CTTbl ctTbl = table.getCTTbl();
            CTTblPr pr = ctTbl.getTblPr();
            if (pr == null) pr = ctTbl.addNewTblPr();
            CTTblBorders borders = pr.getTblBorders();
            if (borders == null) borders = pr.addNewTblBorders();
            setBorder(borders.isSetTop() ? borders.getTop() : borders.addNewTop());
            setBorder(borders.isSetBottom() ? borders.getBottom() : borders.addNewBottom());
            setBorder(borders.isSetLeft() ? borders.getLeft() : borders.addNewLeft());
            setBorder(borders.isSetRight() ? borders.getRight() : borders.addNewRight());
            setBorder(borders.isSetInsideH() ? borders.getInsideH() : borders.addNewInsideH());
            setBorder(borders.isSetInsideV() ? borders.getInsideV() : borders.addNewInsideV());

            CTTblWidth width = pr.isSetTblW() ? pr.getTblW() : pr.addNewTblW();
            width.setType(STTblWidth.PCT);
            width.setW(BigInteger.valueOf(5000)); // 5000 = 100%
        } catch (Throwable e) {
            log.warn("设置表格边框失败（忽略）: {}", e.getMessage());
        }
    }

    /**
     * 补齐表格网格定义 {@code <w:tblGrid>}。
     *
     * <p><b>为什么必须补</b>：POI 3.16 的 {@code XWPFDocument.createTable(rows, cols)}
     * 走的是 {@code appendTable} 路径，建出来的 {@code <w:tbl>} 里<b>没有 {@code <w:tblGrid>}</b>。
     * 这违反了 ECMA-376 对 {@code CT_Tbl} 的定义（{@code tblGrid} 是必选子元素），
     * Word 打开时不会报错（会自动补一个隐含网格），但 python-docx 等严格解析库会直接抛
     * {@code InvalidXmlError: required <w:tblGrid> child element not present}，
     * 导致下游工具无法读取表格，也让 {@link #applyColumnWidths} 里的 gridCol 覆写变成空操作。
     *
     * <p>这里按 {@code maxCols} 建等宽网格（版心宽度均分）；随后 {@code applyColumnWidths}
     * 会把它覆盖成按内容加权的宽度。
     */
    private void ensureTblGrid(XWPFTable table, int maxCols) {
        if (table == null || maxCols <= 0) return;
        try {
            CTTbl ctTbl = table.getCTTbl();
            CTTblGrid grid = ctTbl.getTblGrid();
            if (grid == null) {
                grid = ctTbl.addNewTblGrid();
            }
            // 清掉可能存在的旧 gridCol，避免与行数/列数不匹配
            while (grid.sizeOfGridColArray() > 0) {
                grid.removeGridCol(0);
            }
            long colTwips = Math.round(TABLE_MAX_WIDTH_PT * 20.0 / maxCols);
            for (int i = 0; i < maxCols; i++) {
                grid.addNewGridCol().setW(BigInteger.valueOf(colTwips));
            }
        } catch (Throwable e) {
            log.warn("补齐 tblGrid 失败（忽略）: {}", e.toString());
        }
    }

    /**
     * 按内容长度自适应分配列宽。
     *
     * <p>POI 的 {@code createTable(rows, cols)} 生成的列是**等宽**的：9 列的表每列只有
     * 约 58pt，「郑58-5B-3平2」会被折成「郑58-5B-3 / 平2」两行（实测表2 套管数据表）。
     * 这里按「该列最长文本的显示宽度」加权分配，同时给每列一个最小值，
     * 保证短列不塌、长列不挤。总宽固定 = 版心宽度（{@link #IMAGE_MAX_WIDTH_PT} 同级常量）。
     */
    private void applyColumnWidths(XWPFTable table, List<HtmlNode> rows, int maxCols) {
        if (maxCols <= 0) return;
        try {
            // 每列取「最长单元格文本」的显示宽度（中日韩字符按 2 计，其余按 1）
            int[] weight = new int[maxCols];
            for (HtmlNode r : rows) {
                List<HtmlNode> cells = cellsOf(r);
                for (int ci = 0; ci < maxCols && ci < cells.size(); ci++) {
                    String t = cells.get(ci).text();
                    if (t == null) continue;
                    int w = displayWidth(t.replaceAll("\\s+", "").trim());
                    if (w > weight[ci]) weight[ci] = w;
                }
            }
            double total = 0;
            // 列宽敏感度：单元格越长，单列越不该按线性比例吃满整行（否则一列长文本
            // 会把「井名」这类关键短列挤到折行）。这里用平方根压缩权重，
            // 让 12 字与 3 字的比例从 4:1 收敛到约 2:1。
            double[] compressed = new double[maxCols];
            for (int ci = 0; ci < maxCols; ci++) {
                // 下限 4、上限 24，避免超长单元格吃掉整行
                int w = Math.max(4, Math.min(24, weight[ci]));
                compressed[ci] = Math.sqrt(w);
                total += compressed[ci];
            }
            if (total <= 0) return;

            // 井名/井号列是最关键的列（「郑58-5B-3平2」这类值不可折行），
            // 单独抬权重，避免被长文本列挤爆。
            for (int ci = 0; ci < maxCols; ci++) {
                if (isWellNameColumn(rows, ci)) {
                    compressed[ci] = Math.max(compressed[ci], Math.sqrt(24));
                }
            }
            // 重新归一化（上面可能改过 compressed）
            total = 0;
            for (int ci = 0; ci < maxCols; ci++) total += compressed[ci];

            double avail = TABLE_MAX_WIDTH_PT;
            // 先按权重分配，再把「低于最小宽度的列」补到最小，其余等比例收缩
            double[] widthPt = new double[maxCols];
            double minPt = Math.min(36.0, avail / maxCols);
            for (int ci = 0; ci < maxCols; ci++) {
                widthPt[ci] = avail * compressed[ci] / total;
            }
            double deficit = 0;
            int flexible = 0;
            for (int ci = 0; ci < maxCols; ci++) {
                if (widthPt[ci] < minPt) {
                    deficit += minPt - widthPt[ci];
                    widthPt[ci] = minPt;
                } else {
                    flexible++;
                }
            }
            if (deficit > 0 && flexible > 0) {
                double surplus = 0;
                for (int ci = 0; ci < maxCols; ci++) {
                    if (widthPt[ci] > minPt) surplus += widthPt[ci] - minPt;
                }
                if (surplus > 0) {
                    for (int ci = 0; ci < maxCols; ci++) {
                        if (widthPt[ci] > minPt) {
                            widthPt[ci] -= deficit * (widthPt[ci] - minPt) / surplus;
                        }
                    }
                }
            }

            // 写入 tblGrid 的 gridCol（POI 已按等分建好，这里覆盖 w）
            CTTblGrid grid = table.getCTTbl().getTblGrid();
            if (grid != null) {
                List<CTTblGridCol> cols = grid.getGridColList();
                for (int ci = 0; ci < maxCols && ci < cols.size(); ci++) {
                    cols.get(ci).setW(BigInteger.valueOf(Math.round(widthPt[ci] * 20)));   // pt → twips
                }
            }
            // 同时给每个单元格设 tcW，否则 Word 仍按等分渲染（gridCol 只在部分版本生效）
            for (int ri = 0; ri < rows.size(); ri++) {
                XWPFTableRow row = table.getRow(ri);
                if (row == null) continue;
                for (int ci = 0; ci < maxCols; ci++) {
                    XWPFTableCell cell = row.getCell(ci);
                    if (cell == null) continue;
                    CTTcPr tcPr = cell.getCTTc().isSetTcPr()
                            ? cell.getCTTc().getTcPr() : cell.getCTTc().addNewTcPr();
                    CTTblWidth tcW = tcPr.isSetTcW() ? tcPr.getTcW() : tcPr.addNewTcW();
                    tcW.setType(STTblWidth.DXA);
                    tcW.setW(BigInteger.valueOf(Math.round(widthPt[ci] * 20)));
                }
            }
        } catch (Throwable e) {
            log.warn("自适应列宽失败（沿用等分）: {}", e.toString());
        }
    }

    /**
     * 该列是否是「井名 / 井号」列（首列表头命中即算）。
     * 井名值（郑58-5B-3平2）不可折行，需要更高的最小宽度。
     */
    private boolean isWellNameColumn(List<HtmlNode> rows, int col) {
        if (rows == null || rows.isEmpty()) return false;
        List<HtmlNode> cells = cellsOf(rows.get(0));
        if (col >= cells.size()) return false;
        String t = cells.get(col).text();
        if (t == null) return false;
        String s = t.replaceAll("\\s+", "").trim();
        return s.equals("井名") || s.equals("井号") || s.equals("井别")
                || s.equals("井名井号") || s.equals("井号井名");
    }

    /** 文本显示宽度：中日韩字符按 2、其余按 1 计。 */
    private static int displayWidth(String s) {
        if (s == null) return 0;
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            w += (c >= 0x2E80) ? 2 : 1;
        }
        return w;
    }

    private void setBorder(CTBorder border) {
        border.setVal(STBorder.SINGLE);
        border.setSz(BigInteger.valueOf(4));
        border.setSpace(BigInteger.ZERO);
        border.setColor(DEFAULT_BORDER_COLOR);
    }

    private void shadeCell(XWPFTableCell cell, String hexColor) {
        try {
            CTTcPr tcPr = cell.getCTTc().isSetTcPr() ? cell.getCTTc().getTcPr() : cell.getCTTc().addNewTcPr();
            CTShd shd = tcPr.isSetShd() ? tcPr.getShd() : tcPr.addNewShd();
            shd.setVal(STShd.CLEAR);
            shd.setColor("auto");
            shd.setFill(hexColor);
        } catch (Exception e) {
            log.debug("设置单元格底纹失败: {}", e.getMessage());
        }
    }

    /* ============================================================
     *  列表
     * ============================================================ */

    private void renderList(XWPFDocument doc, HtmlNode listNode, boolean ordered) {
        int idx = 1;
        FontSpec fs = font("body");
        for (HtmlNode li : listNode.findChildren("li")) {
            XWPFParagraph p = doc.createParagraph();
            p.setSpacingAfter(40);
            setLeftIndent(p, 480);
            XWPFRun bullet = p.createRun();
            applyFont(bullet, fs);
            bullet.setText(ordered ? (idx + ". ") : "· ");
            renderInlines(p, li, fs, false, null);
            idx++;
        }
    }

    private void setLeftIndent(XWPFParagraph p, int twips) {
        try {
            CTPPr pPr = p.getCTP().isSetPPr() ? p.getCTP().getPPr() : p.getCTP().addNewPPr();
            CTInd ind = pPr.isSetInd() ? pPr.getInd() : pPr.addNewInd();
            ind.setLeft(BigInteger.valueOf(twips));
        } catch (Exception e) {
            log.debug("设置左缩进失败: {}", e.getMessage());
        }
    }

    /* ============================================================
     *  字体应用
     * ============================================================ */

    /**
     * 新建 run 并应用字体规格。
     */
    private XWPFRun addRun(XWPFParagraph p, String text, FontSpec fs) {
        XWPFRun run = p.createRun();
        applyFont(run, fs);
        run.setText(unescape(text));
        return run;
    }

    /**
     * 把 {@link FontSpec} 落到 run 上。
     *
     * <p>中文字体必须写 {@code w:rFonts/@w:eastAsia}，只设 {@code setFontFamily} 对中文无效
     * —— 这是 Word 处理 CJK 字体的硬性要求，也是导出后中文仍是默认字体的根因。
     */
    private void applyFont(XWPFRun run, FontSpec fs) {
        if (fs == null) return;
        if (fs.size > 0) {
            // 注意：POI 3.16 的 setFontSize(int) 只接受整数 pt，会丢掉 0.5pt
            // （21 half-points → 10pt → 序列化回 w:sz=20，字号凭空小半号）。
            // 直接写底层 w:sz / w:szCs（半点单位），保证与模板完全一致。
            try {
                CTRPr rPr0 = run.getCTR().isSetRPr() ? run.getCTR().getRPr() : run.getCTR().addNewRPr();
                CTHpsMeasure hs = rPr0.isSetSz() ? rPr0.getSz() : rPr0.addNewSz();
                hs.setVal(BigInteger.valueOf(fs.size));
                CTHpsMeasure hcs = rPr0.isSetSzCs() ? rPr0.getSzCs() : rPr0.addNewSzCs();
                hcs.setVal(BigInteger.valueOf(fs.size));
            } catch (Throwable e) {
                run.setFontSize(fs.size / 2);        // 退路：整数近似
            }
        }
        run.setBold(fs.bold);
        if (fs.color != null) {
            run.setColor(fs.color);
        }
        try {
            CTRPr rPr = run.getCTR().isSetRPr() ? run.getCTR().getRPr() : run.getCTR().addNewRPr();
            CTFonts rFonts = rPr.isSetRFonts() ? rPr.getRFonts() : rPr.addNewRFonts();
            if (fs.ascii != null) {
                rFonts.setAscii(fs.ascii);
                rFonts.setHAnsi(fs.hAnsi != null ? fs.hAnsi : fs.ascii);
            }
            if (fs.eastAsia != null) {
                rFonts.setEastAsia(fs.eastAsia);
                rFonts.setCs(fs.eastAsia);
            }
        } catch (Throwable e) {
            log.debug("设置字体失败: {}", e.getMessage());
        }
    }

    private FontSpec cloneFont(FontSpec src) {
        FontSpec f = new FontSpec();
        if (src == null) return f;
        f.eastAsia = src.eastAsia;
        f.ascii = src.ascii;
        f.hAnsi = src.hAnsi;
        f.size = src.size;
        f.bold = src.bold;
        f.color = src.color;
        f.shading = src.shading;
        f.outlineLevel = src.outlineLevel;
        f.alignment = src.alignment;
        f.firstLineIndent = src.firstLineIndent;
        return f;
    }

    /* ============================================================
     *  图片
     * ============================================================ */

    private void renderStandaloneImage(XWPFDocument doc, HtmlNode imgNode) {
        if (!isDataImage(imgNode)) return;
        XWPFParagraph p = doc.createParagraph();
        p.setAlignment(ParagraphAlignment.CENTER);
        p.setSpacingAfter(60);
        addPictureToParagraph(p, imgNode, font("body"));
        // 图注：只有当 alt 是「真图注」时才输出。
        // 前端占位图注形如「图片3」，属于噪声，直接跳过（避免出现「图片3」这种无意义行）。
        String alt = imgNode.attr("alt");
        if (alt == null || alt.isEmpty() || isPlaceholderAlt(alt)) return;
        // 去重：源文档里「附图1 …」这类图题往往已经作为独立段落出现在图片上方，
        // 而 img 的 alt 又是同一句文本。若上一段（或图片段本身）已含该图题，就不再重复输出。
        if (lastCaptionLabel != null && lastCaptionLabel.equals(labelOf(alt))) {
            return;
        }
        XWPFParagraph cap = doc.createParagraph();
        cap.setAlignment(ParagraphAlignment.CENTER);
        cap.setSpacingAfter(120);
        XWPFRun r = cap.createRun();
        applyFont(r, font("caption"));
        r.setText(alt);
        lastCaptionLabel = labelOf(alt);
    }

    /** 是否是前端自动生成的占位图注（「图片1」/「图1」/「image2」…），不应写进正式文档。 */
    private static boolean isPlaceholderAlt(String alt) {
        String t = alt.trim();
        if (t.isEmpty()) return true;
        return t.matches("(?i)^(图片|图像|image|img|figure|photo)\\s*\\d*$")
                || t.matches("^图\\s*\\d+$");
    }

    private boolean isDataImage(HtmlNode n) {
        String src = n.attr("src");
        return src != null && src.startsWith("data:image/");
    }

    /**
     * 插入 {@code <img src="data:image/png;base64,...">}。
     *
     * <p>缩放策略：按原始像素尺寸换算 pt（96dpi → 0.75），并把宽度夹在
     * {@code IMAGE_MAX_WIDTH_PT} 以内，等比缩放，保证不超出正文宽度。
     */
    private void addPictureToParagraph(XWPFParagraph p, HtmlNode imgNode, FontSpec fallback) {
        if (!isDataImage(imgNode)) return;
        try {
            String src = imgNode.attr("src");
            int comma = src.indexOf(',');
            if (comma < 0) return;
            String meta = src.substring(5, comma);           // image/png;base64
            String b64 = src.substring(comma + 1);
            if (b64.isEmpty()) return;

            String mime = meta.split(";")[0].trim().toLowerCase(Locale.ROOT);
            byte[] data = Base64.getMimeDecoder().decode(b64);

            int picType = pictureTypeOf(mime);
            if (picType < 0) {
                log.warn("不支持的图片类型，跳过: {}", mime);
                return;
            }

            int widthEmu;
            int heightEmu;
            // ① 优先采用前端显式给出的原始尺寸（data-w-cm / data-h-cm，单位 cm）。
            //    源文档里的图多为「附图」页宽大图，按像素比例还原会失真，故由前端把
            //    DocumentImageService 抽到的原始尺寸带下来，这里严格照用。
            //    注意：原稿有意让部分整页大图超出版心（如 24.92cm 的附图、19.39cm 的签字表），
            //    所以这里**不再按版心宽 482pt 钳制**，只挡 >30cm 的异常值，否则会与预期文档不一致。
            double[] explicitCm = explicitSizeCm(imgNode);
            int[] wh = readImageSize(data);
            if (explicitCm != null && explicitCm[0] > 0 && explicitCm[1] > 0) {
                double rawW = explicitCm[0] * 28.3465;
                double wPt = Math.min(IMAGE_HARD_MAX_WIDTH_PT, rawW);
                double hPt = explicitCm[1] * 28.3465;
                if (rawW > IMAGE_HARD_MAX_WIDTH_PT) {
                    hPt = hPt * (wPt / rawW);                 // 仅异常超宽时等比缩
                }
                widthEmu = Units.toEMU(wPt);
                heightEmu = Units.toEMU(hPt);
            } else if (wh != null && wh[0] > 0 && wh[1] > 0) {
                double ratio = (double) wh[1] / (double) wh[0];
                double pt = Math.min(IMAGE_MAX_WIDTH_PT, wh[0] * 0.75);
                widthEmu = Units.toEMU(pt);
                heightEmu = Units.toEMU(pt * ratio);
            } else {
                widthEmu = Units.toEMU(IMAGE_MAX_WIDTH_PT);
                heightEmu = Units.toEMU(IMAGE_MAX_WIDTH_PT * 0.6);
            }

            XWPFRun run = p.createRun();
            applyFont(run, fallback);
            String alt = imgNode.attr("alt");
            String name = (alt == null || alt.isEmpty() ? "image" : alt) + extOf(mime);
            run.addPicture(new ByteArrayInputStream(data), picType, name, widthEmu, heightEmu);
        } catch (Exception e) {
            log.warn("插入图片失败，跳过该图片: {}", e.getMessage());
        }
    }

    /**
     * 读取前端给出的原始尺寸（cm）。
     *
     * <p>支持 `data-w-cm` / `data-h-cm`，以及 `style="width:12.6cm;height:10.8cm"`。
     * 返回 {w, h}，缺失或非法返回 null。
     */
    private static double[] explicitSizeCm(HtmlNode imgNode) {
        Double w = null, h = null;
        String dw = imgNode.attr("data-w-cm");
        String dh = imgNode.attr("data-h-cm");
        w = parseCm(dw);
        h = parseCm(dh);
        if (w == null || h == null) {
            String style = imgNode.attributes.get("style");
            if (style != null && !style.isEmpty()) {
                Double sw = cmFromStyle(style, "width");
                Double sh = cmFromStyle(style, "height");
                if (w == null) w = sw;
                if (h == null) h = sh;
            }
        }
        if (w == null || h == null) return null;
        return new double[]{w, h};
    }

    private static Double parseCm(String v) {
        if (v == null || v.isEmpty()) return null;
        try {
            return Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double cmFromStyle(String style, String prop) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile(prop + "\\s*:\\s*([0-9.]+)\\s*cm", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(style);
        if (m.find()) {
            try {
                return Double.parseDouble(m.group(1));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private int pictureTypeOf(String mime) {
        if (mime.contains("png")) return Document.PICTURE_TYPE_PNG;
        if (mime.contains("jpeg") || mime.contains("jpg")) return Document.PICTURE_TYPE_JPEG;
        if (mime.contains("gif")) return Document.PICTURE_TYPE_GIF;
        if (mime.contains("bmp")) return Document.PICTURE_TYPE_BMP;
        if (mime.contains("tiff")) return Document.PICTURE_TYPE_TIFF;
        return -1;
    }

    private String extOf(String mime) {
        if (mime.contains("png")) return ".png";
        if (mime.contains("gif")) return ".gif";
        if (mime.contains("bmp")) return ".bmp";
        if (mime.contains("tiff")) return ".tiff";
        return ".jpg";
    }

    private int[] readImageSize(byte[] data) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis);
                return new int[]{reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(data));
                if (img != null) return new int[]{img.getWidth(), img.getHeight()};
            } catch (Exception ignored) {
                // 忽略
            }
            return null;
        }
    }

    /* ============================================================
     *  占位符
     * ============================================================ */

    /**
     * 构造占位符上下文。
     *
     * <p>除了调用方显式传入的井名/标题，还会补一批「空串兜底」的键，
     * 这样模板里写了 {@code {#designer}} 之类的字段而前端没传时，导出结果是空而不是
     * 留下 {@code {#designer}} 这种半成品文本。
     */
    private Map<String, String> buildPlaceholderContext(String wellName, String docTitle, ObjectNode cover) {
        Map<String, String> ctx = new HashMap<>();
        String well = wellName == null ? "" : wellName.trim();
        ctx.put("wellName", well);
        ctx.put("wellNumber", well);
        ctx.put("docTitle", docTitle == null ? (cover == null ? "" : textOf(cover, "title", "")) : docTitle);
        ctx.put("designDate", LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy年M月d日")));
        ctx.put("date", LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd")));
        ctx.put("year", String.valueOf(LocalDate.now().getYear()));

        // 预置一批常见空值键，避免模板占位符裸露
        String[] blankKeys = {
                "wellSection", "designer", "designUnit", "buildUnit", "superUnit",
                "checker", "approver", "block", "platform", "company"
        };
        for (String k : blankKeys) {
            ctx.putIfAbsent(k, "");
        }
        return ctx;
    }

    /**
     * 用正文内容回填封面占位符：{@code wellSection}（水平井段）与 {@code block}（区块）。
     *
     * <p>模板封面副标题是「（水平井段{#wellSection}）」，其中 {@code wellSection}
     * 在前端并不传，只能从正文「表1 基础数据表」里反算：
     * <pre>
     * 水平井段结束 = 完钻井深（m）        // 如 2130
     * 水平井段长度 = 纯煤进尺（m）        // 如 751
     * 水平井段开始 = 结束 - 长度          // 2130 - 751 = 1379
     * → 1379-2130m，长度751m
     * </pre>
     * 这与模板批注「水平井段结束值 = 完钻井深 / 水平井段长度 = 纯煤进尺 /
     * 水平井段开始值 = 结束 - 长度」的口径一致。
     *
     * <p>区块名从「构造位置」里取（如「沁水盆地南部晋城斜坡带<b>郑庄区块</b>北部」→「郑庄区块」）。
     */
    private void fillCoverContextFromBody(Map<String, String> ctx, String html) {
        if (ctx == null || html == null || html.isEmpty()) return;
        try {
            String text = html.replaceAll("<[^>]+>", "\n");
            text = text.replace("&nbsp;", " ").replace("&amp;", "&");

            // ---- 水平井段 ----
            Double total = regexNumber(text, "完\\s*钻\\s*井\\s*深[^0-9]{0,8}([0-9]+(?:\\.[0-9]+)?)");
            Double seam = regexNumber(text, "纯\\s*煤\\s*进\\s*尺[^0-9]{0,8}([0-9]+(?:\\.[0-9]+)?)");
            if (total == null) {
                seam = null; // 缺主要数据时不猜
            }
            if (total != null && seam != null && total > seam && seam > 0) {
                String start = fmtNum(total - seam);
                String end = fmtNum(total);
                String len = fmtNum(seam);
                ctx.put("wellSection", start + "-" + end + "m，长度" + len + "m");
                ctx.put("wellSectionStart", start);
                ctx.put("wellSectionEnd", end);
                ctx.put("wellSectionLength", len);
                log.info("封面水平井段已回填: {}", ctx.get("wellSection"));
            }

            // ---- 区块：从「构造位置」里取，如「沁水盆地南部晋城斜坡带郑庄区块北部」→「郑庄区块」 ----
            java.util.regex.Matcher bm = java.util.regex.Pattern
                    .compile("[\\u4e00-\\u9fa5]{1,8}区块").matcher(text);
            while (bm.find()) {
                String block = bm.group();
                // 跳过「本区块」「该区块」这类指代
                if (block.startsWith("本") || block.startsWith("该") || block.startsWith("全")) continue;
                ctx.put("block", block);
                log.info("封面区块已回填: {}", block);
                break;
            }
        } catch (Throwable e) {
            log.warn("封面上下文回填失败（忽略）: {}", e.toString());
        }
    }

    private static Double regexNumber(String text, String regex) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(text);
            if (m.find()) return Double.valueOf(m.group(1));
        } catch (Exception ignored) {
            // 忽略
        }
        return null;
    }

    /** 2130.0 → "2130"；1379.5 → "1379.5" */
    private static String fmtNum(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-6) return String.valueOf((long) Math.rint(v));
        return String.valueOf(v);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** 替换 {@code {#key}}；未知 key 保留原样（便于发现模板笔误）。 */
    private String resolve(String text, Map<String, String> ctx) {
        if (text == null || text.isEmpty()) return text;
        if (ctx == null || ctx.isEmpty()) return text;
        java.util.regex.Matcher m = PLACEHOLDER.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1);
            String val = ctx.get(key);
            if (val == null) {
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(m.group(0)));
            } else {
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(val));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /* ============================================================
     *  样式辅助
     * ============================================================ */

    private boolean isCentered(HtmlNode node) {
        String align = node.attr("align");
        if ("center".equalsIgnoreCase(align)) return true;
        if (node.hasClass("center") || node.hasClass("text-center")) return true;
        String style = node.attr("style");
        return style != null && style.replace(" ", "").toLowerCase(Locale.ROOT)
                .contains("text-align:center");
    }

    private boolean isTagOnly(HtmlNode node) {
        for (HtmlNode s : node.findChildren("span")) {
            if (s.hasClass("annotation-tag")) return true;
        }
        return false;
    }

    private String extractStyleColor(HtmlNode node) {
        String style = node.attr("style");
        if (style == null) return null;
        for (String part : style.split(";")) {
            String[] kv = part.split(":", 2);
            if (kv.length == 2 && "color".equalsIgnoreCase(kv[0].trim())) {
                return normalizeColor(kv[1].trim());
            }
        }
        return null;
    }

    /** 把 #AABBCC / rgb(...) / 颜色名 归一化成 6 位 hex（POI 只认 hex）。 */
    private String normalizeColor(String raw) {
        if (raw == null) return null;
        String c = raw.trim();
        if (c.startsWith("#")) {
            String hex = c.substring(1);
            if (hex.length() == 3) {
                StringBuilder sb = new StringBuilder();
                for (char ch : hex.toCharArray()) sb.append(ch).append(ch);
                hex = sb.toString();
            }
            return hex.length() == 6 && hex.matches("[0-9a-fA-F]{6}") ? hex.toUpperCase(Locale.ROOT) : null;
        }
        if (c.toLowerCase(Locale.ROOT).startsWith("rgb")) {
            int l = c.indexOf('(');
            int r = c.indexOf(')');
            if (l > 0 && r > l) {
                String[] parts = c.substring(l + 1, r).split(",");
                if (parts.length >= 3) {
                    try {
                        int rr = Integer.parseInt(parts[0].trim());
                        int gg = Integer.parseInt(parts[1].trim());
                        int bb = Integer.parseInt(parts[2].trim());
                        return String.format("%02X%02X%02X", clamp255(rr), clamp255(gg), clamp255(bb));
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                }
            }
        }
        switch (c.toLowerCase(Locale.ROOT)) {
            case "red": return "FF0000";
            case "black": return "000000";
            case "blue": return "0000FF";
            case "gray":
            case "grey": return "808080";
            default: return null;
        }
    }

    private int clamp255(int v) {
        return Math.max(0, Math.min(255, v));
    }

    /* ============================================================
     *  HTML 预处理
     * ============================================================ */

    private String stripNoise(String html) {
        String s = html;
        s = s.replaceAll("(?is)<!--.*?-->", "");
        s = s.replaceAll("(?is)<script\\b[^>]*>.*?</script>", "");
        s = s.replaceAll("(?is)<style\\b[^>]*>.*?</style>", "");
        s = s.replaceAll("(?is)<span[^>]*class=\"[^\"]*typing-cursor[^\"]*\"[^>]*>.*?</span>", "");
        return s;
    }

    /* ============================================================
     *  极简 HTML 解析
     * ============================================================ */

    static class HtmlCursor {
        final String src;
        int pos;

        HtmlCursor(String src) {
            this.src = src;
            this.pos = 0;
        }

        boolean eof() {
            return pos >= src.length();
        }

        String rest() {
            return src.substring(pos);
        }
    }

    private List<HtmlNode> parseNodes(HtmlCursor cur, HtmlNode parent) {
        List<HtmlNode> result = new ArrayList<>();
        while (!cur.eof()) {
            if (cur.src.charAt(cur.pos) == '<') {
                if (cur.pos + 1 < cur.src.length() && cur.src.charAt(cur.pos + 1) == '/') {
                    // 顶层（parent == null）遇到游离的闭合标签必须跳过，不能据此终止解析。
                    // 成因：<p><table>…</table></p> 这类「段落里裹表格」的 HTML，
                    // 表格解析完后游标正好停在 <p> 的 </p> 上（因为 <p> 已被块级 table 提前收束，
                    // 它的 </p> 属于上层可见的游离标签）。旧实现此处直接 return，
                    // 导致该 </p> 之后的所有内容（实测「2、套管数据」+ 表2 + 后续全部章节）
                    // 被静默丢弃 —— 导出文档里只剩「1、基本数据」一张表。
                    if (parent == null) {
                        int gt = cur.src.indexOf('>', cur.pos);
                        cur.pos = gt < 0 ? cur.src.length() : gt + 1;
                        continue;
                    }
                    return result;
                }
                if (cur.rest().startsWith("<!--")) {
                    int end = cur.src.indexOf("-->", cur.pos);
                    cur.pos = end < 0 ? cur.src.length() : end + 3;
                    continue;
                }
                if (cur.pos + 1 < cur.src.length() && cur.src.charAt(cur.pos + 1) == '!') {
                    int end = cur.src.indexOf('>', cur.pos);
                    cur.pos = end < 0 ? cur.src.length() : end + 1;
                    continue;
                }

                if (parent != null && isParagraphLike(parent.name) && shouldImplicitlyClose(cur)) {
                    return result;
                }
                // 段落类容器（p / h1~h6 / li / td / th）绝不能包含块级子元素：
                // 浏览器按 HTML5 规则会在 <p> 里遇到 table/div/ul 等块级标签时自动闭合段落。
                // 旧实现只在「循环顶部」检查 shouldImplicitlyClose（table/tr/td 已经覆盖，
                // 但 div/ul/ol/blockquote 未覆盖），且递归进入子层后会一路吃到某个 </xxx>
                // 才停 —— 实测源 HTML「<p>表1…</p>」右侧紧跟的 <p><table>…</table></p>
                // 会把其后的 <h2>2、套管数据</h2>、表2 整段吞进 <p> 内；p 不是透明容器、
                // 不会上提子级块 → 「2、套管数据」的数据表被静默丢弃，导出只剩表1。
                // 这里把判定提前到 parseTag 之前，遇到块级标签立刻收束当前段落。
                if (parent != null && isParagraphLike(parent.name) && isBlockTagAt(cur)) {
                    // td/th 里出现 <p> 是合法的（单元格内多段落），此时不能收束，
                    // 否则单元格被切断、表格结构塌掉。其他块级标签（table/div/ul…）
                    // 出现在单元格里仍应提前收束，交给上层处理。
                    boolean cellWithParagraph = ("td".equals(parent.name) || "th".equals(parent.name))
                            && startsWithTag(cur, "p");
                    if (!cellWithParagraph) return result;
                }

                HtmlNode node = parseTag(cur);
                if (node == null) continue;

                if (node.selfClosing || isVoidTag(node.name)) {
                    if (parent != null) parent.mixed.add(node);
                    result.add(node);
                } else {
                    List<HtmlNode> children = parseNodes(cur, node);
                    node.children = children;
                    consumeCloseTag(cur, node.name);
                    // 透明容器：div/span 只是排版壳，内部若含块级元素（h1~h6 / p / table …），
                    // 必须把这些块「上提」到当前层。否则 renderBodyBySkeleton 的章节切分
                    // 看不见它们（div 不是标题），整块内容会被当成「前言」堆到文末 →
                    // 图片也会跟着跑到最后。行内内容（含 img）仍留在容器内，由
                    // renderMixedInOrder 顺序重放。
                    if (isTransparentContainer(node.name) && containsBlockChild(children)) {
                        // 关键：上提时必须从 node.mixed 里摘掉已被上提的块级子节点，
                        // 否则该块会「在 roots 里出现一次 + 仍在容器 mixed 里出现一次」，
                        // 渲染时被画两遍（图片会重复一份）。
                        for (HtmlNode c : children) {
                            if (isBlockNode(c)) {
                                node.mixed.remove(c);       // 摘除，避免重复渲染
                                if (parent != null) parent.mixed.add(c);
                                result.add(c);
                            } else {
                                node.mixed.add(c);
                            }
                        }
                        if (!node.mixed.isEmpty()) {
                            if (parent != null) parent.mixed.add(node);
                            result.add(node);
                        }
                    } else {
                        if (parent != null) parent.mixed.add(node);
                        result.add(node);
                    }
                }
            } else {
                int next = cur.src.indexOf('<', cur.pos);
                String text;
                if (next < 0) {
                    text = cur.src.substring(cur.pos);
                    cur.pos = cur.src.length();
                } else {
                    text = cur.src.substring(cur.pos, next);
                    cur.pos = next;
                }
                if (!text.isEmpty()) {
                    HtmlNode textNode = HtmlNode.text(text);
                    if (parent != null) parent.mixed.add(text);
                    result.add(textNode);
                }
                if (parent != null && isParagraphLike(parent.name)
                        && !cur.eof() && shouldImplicitlyClose(cur)) {
                    return result;
                }
            }
        }
        return result;
    }

    private boolean isParagraphLike(String tag) {
        switch (tag) {
            case "p":
            case "h1":
            case "h2":
            case "h3":
            case "h4":
            case "h5":
            case "h6":
            case "li":
            case "td":
            case "th":
                return true;
            default:
                return false;
        }
    }

    private boolean shouldImplicitlyClose(HtmlCursor cur) {
        if (cur.pos + 1 >= cur.src.length()) return false;
        if (cur.src.charAt(cur.pos + 1) == '/') return false;
        String tag = peekTagName(cur);
        if (tag == null) return false;
        switch (tag) {
            case "p":
            case "h1":
            case "h2":
            case "h3":
            case "h4":
            case "h5":
            case "h6":
            case "table":
            case "ul":
            case "ol":
            case "tr":
            case "td":
            case "th":
                return true;
            default:
                return false;
        }
    }

    /** 当前位置是否以 {@code <tag ...>} 开头（不消费游标）。 */
    private boolean startsWithTag(HtmlCursor cur, String tag) {
        String t = peekTagName(cur);
        return t != null && t.equals(tag);
    }

    /** 当前位置的标签是否是「不能被段落包含」的块级标签（不消费游标）。 */
    private boolean isBlockTagAt(HtmlCursor cur) {
        if (cur.pos + 1 >= cur.src.length()) return false;
        if (cur.src.charAt(cur.pos + 1) == '/') return false;
        String tag = peekTagName(cur);
        if (tag == null) return false;
        switch (tag) {
            case "p":
            case "div":
            case "table":
            case "thead":
            case "tbody":
            case "tfoot":
            case "ul":
            case "ol":
            case "blockquote":
            case "section":
            case "article":
            case "figure":
            case "pre":
            case "hr":
            case "h1":
            case "h2":
            case "h3":
            case "h4":
            case "h5":
            case "h6":
                return true;
            default:
                return false;
        }
    }

    private String peekTagName(HtmlCursor cur) {
        int i = cur.pos + 1;
        int j = i;
        while (j < cur.src.length() && Character.isLetterOrDigit(cur.src.charAt(j))) j++;
        return j == i ? null : cur.src.substring(i, j).toLowerCase(Locale.ROOT);
    }

    private HtmlNode parseTag(HtmlCursor cur) {
        int start = cur.pos;
        // 修复：注释 <!-- ... --> 内部可能含 '>'（例如 <!-- 图1 > 说明 -->），
        // 若直接 indexOf('>') 会把注释从中截断，产生名称为 "!--" 的伪标签，
        // 其后的文本（含 <img ...>）被当成普通文本 → 图片整段丢失。
        if (cur.src.startsWith("<!--", start)) {
            int close = cur.src.indexOf("-->", start + 4);
            cur.pos = close < 0 ? cur.src.length() : close + 3;
            return null;                 // 注释整体丢弃
        }
        int end = cur.src.indexOf('>', start);
        if (end < 0) {
            cur.pos = cur.src.length();
            return null;
        }
        String inner = cur.src.substring(start + 1, end);
        // DOCTYPE / 处理指令同样丢弃
        if (inner.startsWith("!") || inner.startsWith("?")) {
            cur.pos = end + 1;
            return null;
        }
        cur.pos = end + 1;

        boolean selfClosing = inner.endsWith("/");
        if (selfClosing) inner = inner.substring(0, inner.length() - 1).trim();

        int k = 0;
        while (k < inner.length() && !Character.isWhitespace(inner.charAt(k))) k++;
        String name = inner.substring(0, k).toLowerCase(Locale.ROOT);
        if (name.isEmpty()) return null;

        HtmlNode node = new HtmlNode(name);
        node.selfClosing = selfClosing;
        parseAttributes(node, inner.substring(k));
        return node;
    }

    private void parseAttributes(HtmlNode node, String attrStr) {
        int i = 0;
        int n = attrStr.length();
        while (i < n) {
            while (i < n && Character.isWhitespace(attrStr.charAt(i))) i++;
            if (i >= n) break;
            int k = i;
            while (k < n && !Character.isWhitespace(attrStr.charAt(k)) && attrStr.charAt(k) != '=') k++;
            String key = attrStr.substring(i, k).toLowerCase(Locale.ROOT);
            i = k;
            while (i < n && Character.isWhitespace(attrStr.charAt(i))) i++;
            String value = "";
            if (i < n && attrStr.charAt(i) == '=') {
                i++;
                while (i < n && Character.isWhitespace(attrStr.charAt(i))) i++;
                if (i < n && (attrStr.charAt(i) == '"' || attrStr.charAt(i) == '\'')) {
                    char quote = attrStr.charAt(i);
                    int close = attrStr.indexOf(quote, i + 1);
                    if (close < 0) close = n;
                    value = attrStr.substring(i + 1, Math.min(close, n));
                    i = Math.min(close + 1, n);
                } else {
                    int k2 = i;
                    while (k2 < n && !Character.isWhitespace(attrStr.charAt(k2))) k2++;
                    value = attrStr.substring(i, k2);
                    i = k2;
                }
            }
            if (!key.isEmpty()) node.attributes.put(key, value);
        }
    }

    private void consumeCloseTag(HtmlCursor cur, String name) {
        if (cur.eof()) return;
        if (cur.src.charAt(cur.pos) != '<' || cur.pos + 1 >= cur.src.length()
                || cur.src.charAt(cur.pos + 1) != '/') {
            return;
        }
        int end = cur.src.indexOf('>', cur.pos);
        if (end < 0) {
            cur.pos = cur.src.length();
            return;
        }
        String inner = cur.src.substring(cur.pos + 2, end).trim().toLowerCase(Locale.ROOT);
        cur.pos = end + 1;
        if (!inner.isEmpty() && !inner.equals(name)) {
            log.trace("闭合标签不匹配: expected </{}>, actual </{}>", name, inner);
        }
    }

    /**
     * HTML 空元素（void element）——没有结束标签、不能有子节点。
     *
     * <p>⚠️ 这个集合必须**完整**，漏一个就会静默吞掉它后面的整段内容。
     * 解析器对非 void 标签的处理是「递归 parseNodes 直到读到自己的 </xxx>」，
     * 而 HTML 里这类标签压根不会出现结束标签，于是递归一路吃到底、
     * 直到撞上外层某个 </yyy> 才 return —— 被吃掉的兄弟节点全部丢失。
     *
     * <p>实测踩过的坑：{@code <colgroup><col ...><col ...></colgroup><tbody>…</tbody>}
     * 里 {@code col} 漏了，解析第一个 {@code <col>} 时进入递归，
     * 把后面所有 {@code <col>} 和整个 {@code <tbody>} 都收进了第一个 col 的 children。
     * 结果 {@code <table>} 的直接子级只剩 {@code <thead>} 和 {@code <colgroup>}，
     * 表格渲染出来**只有 2 行表头、数据行全丢**（泵注程序表就是这个症状）。
     *
     * <p>标准列表见 HTML 规范 §13.1.2：area base br col embed hr img input
     * link meta param source track wbr（外加已废弃的 basefont bgsound frame keygen）。
     */
    private boolean isVoidTag(String name) {
        switch (name) {
            case "area":
            case "base":
            case "basefont":
            case "bgsound":
            case "br":
            case "col":
            case "embed":
            case "frame":
            case "hr":
            case "img":
            case "input":
            case "keygen":
            case "link":
            case "meta":
            case "param":
            case "source":
            case "track":
            case "wbr":
                return true;
            default:
                return false;
        }
    }

    /** 是否「透明容器」——只做排版分组，不承载语义，可把内部块级元素上提。 */
    private static boolean isTransparentContainer(String name) {
        switch (name) {
            case "div":
            case "span":
            case "section":
            case "article":
            case "main":
            case "header":
            case "footer":
            case "aside":
            case "center":
            case "font":
                return true;
            default:
                return false;
        }
    }

    private static boolean containsBlockChild(List<HtmlNode> children) {
        for (HtmlNode c : children) {
            if (isBlockNode(c)) return true;
        }
        return false;
    }

    /* ============================================================
     *  HTML 实体
     * ============================================================ */

    static String unescape(String s) {
        if (s == null) return "";
        if (s.indexOf('&') < 0) return s;
        String r = s
                .replace("&nbsp;", "\u00A0")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&ldquo;", "“")
                .replace("&rdquo;", "”")
                .replace("&lsquo;", "‘")
                .replace("&rsquo;", "’")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&hellip;", "…")
                .replace("&middot;", "·");
        if (r.indexOf("&#") >= 0) {
            StringBuilder sb = new StringBuilder();
            int i = 0;
            while (i < r.length()) {
                if (r.charAt(i) == '&' && i + 2 < r.length() && r.charAt(i + 1) == '#') {
                    int semi = r.indexOf(';', i);
                    if (semi > i) {
                        String num = r.substring(i + 2, semi);
                        try {
                            int cp = (num.startsWith("x") || num.startsWith("X"))
                                    ? Integer.parseInt(num.substring(1), 16)
                                    : Integer.parseInt(num);
                            sb.appendCodePoint(cp);
                            i = semi + 1;
                            continue;
                        } catch (NumberFormatException ignored) {
                            // 落到原样输出
                        }
                    }
                }
                sb.append(r.charAt(i));
                i++;
            }
            r = sb.toString();
        }
        return r.replace('\u00A0', ' ');
    }

    /* ============================================================
     *  节点模型
     * ============================================================ */

    /**
     * 极简 HTML 节点。
     *
     * <p>{@code mixed} 保存文本与子节点的原始顺序，是「div 里的文本 + 图片不丢」的关键；
     * 旧实现只遍历 {@code children}（只含元素节点），所以 div 内的独立 img 被丢弃。
     */
    static class HtmlNode {
        /** 非 final：源软件未加标题样式的「一、xxx / 1）xxx」块需要在解析后就地提升为 h1~h3。 */
        String name;
        java.util.Map<String, String> attributes = new HashMap<>();
        List<HtmlNode> children = new ArrayList<>();
        /** 元素类型：String（文本）或 HtmlNode（元素） */
        List<Object> mixed = new ArrayList<>();
        boolean selfClosing;

        static HtmlNode text(String raw) {
            HtmlNode n = new HtmlNode("#text");
            n.mixed.add(raw);
            return n;
        }

        HtmlNode(String name) {
            this.name = name;
        }

        /** 是否是「纯文本载体」节点 */
        boolean isTextCarrier() {
            return "#text".equals(name);
        }

        String attr(String key) {
            String v = attributes.get(key == null ? null : key.toLowerCase(Locale.ROOT));
            return (v == null || v.isEmpty()) ? null : v;
        }

        boolean hasClass(String cls) {
            String c = attributes.get("class");
            if (c == null || c.isEmpty()) return false;
            for (String part : c.split("\\s+")) {
                if (part.equalsIgnoreCase(cls)) return true;
            }
            return false;
        }

        boolean styleContains(String frag) {
            String s = attributes.get("style");
            return s != null && s.replace(" ", "").toLowerCase(Locale.ROOT)
                    .contains(frag.toLowerCase(Locale.ROOT));
        }

        String text() {
            StringBuilder sb = new StringBuilder();
            collectText(this, sb);
            return sb.toString();
        }

        private void collectText(HtmlNode node, StringBuilder sb) {
            for (Object o : node.mixed) {
                if (o instanceof String) {
                    sb.append(WordExportService.unescape((String) o));
                } else if (o instanceof HtmlNode) {
                    collectText((HtmlNode) o, sb);
                }
            }
        }

        List<HtmlNode> findChildren(String tag) {
            List<HtmlNode> out = new ArrayList<>();
            for (HtmlNode c : children) {
                if (tag.equals(c.name)) out.add(c);
            }
            return out;
        }

        List<HtmlNode> findChildrenMatching(String... tags) {
            List<HtmlNode> out = new ArrayList<>();
            for (HtmlNode c : children) {
                for (String t : tags) {
                    if (t.equals(c.name)) {
                        out.add(c);
                        break;
                    }
                }
            }
            return out;
        }
    }
}
