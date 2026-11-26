package com.scyy.report.engine.service;

import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 源文档「结构化骨架」解析器。
 *
 * <p>压裂设计生成智能体需要按「章节 → 段落/表格/图片」的顺序定位数据，
 * 而现有服务是割裂的：{@code DocumentTableService} 只吐表格、
 * {@code DocumentImageService} 只吐图片、{@code /v1/annotation/content} 只吐压平后的 HTML。
 * 三者都丢失了「这块内容属于哪一章」的上下文，无法支撑「第5章 → 2）改造目的 下的全部内容」
 * 这类按章节边界取数的规则。
 *
 * <p>因此这里做一个单遍扫描：按 {@code document.getBodyElements()} 的真实顺序，
 * 把段落、表格、图片统一成一个 {@link Block} 序列，并用「标题识别 + 编号层级」
 * 还原出 {@link Chapter}（含起止块下标）。智能体的 {@code SOURCE_SECTION} /
 * {@code SOURCE_TABLE} 规则都基于它取数。
 */
@Slf4j
@Service
public class SourceDocumentOutlineService {

    /** 块类型 */
    public enum BlockType { PARAGRAPH, TABLE, IMAGE }

    /** 文档块（段落/表格/图片的统一表示） */
    public static class Block {
        public BlockType type;
        public int index;            // 在全文块序列中的下标
        public int pageIdx;          // 所属章节下标（-1 表示在第一个章节之前，如封面）
        public String text = "";     // 段落文本 / 表格首行文本 / 图片图题
        public boolean centered;     // 段落是否居中（图题通常居中）
        public boolean bold;         // 段落是否含加粗
        public String styleId = "";   // 段落样式 id
        public String styleName = ""; // 段落样式名（如 List Paragraph）
        public int listLevel = -1;    // Word 自动编号层级（-1 = 无自动编号）
        public int outlineLevel = -1; // 大纲级别
        public int fontSize = -1;     // 首个 run 的字号（半点）
        public boolean heading;      // 是否判定为标题

        /** 表格专属 */
        public List<String> headers = new ArrayList<>();
        public List<List<String>> rows = new ArrayList<>();
        /** 完整行（含第一行）—— 转置表里第一行是数据而不是表头 */
        public List<List<String>> allRows = new ArrayList<>();
        /**
         * 按 <b>grid 列</b>展开后的完整行（含第一行）。
         *
         * <p>{@link #allRows} 用的是 {@code getTableCells()}，它会把 {@code vMerge=continue}
         * 的单元格合并掉，且不展开 {@code gridSpan}，于是「一行 6 个 tc、实际占 7 列」这类
         * 两行表头 / 合并单元格的表格会与别的表列数对不上，拼成一张表时整列错位。
         *
         * <p>这里按 {@code gridSpan} 把每格复制成对应份数（文字只在第一份、其余补空），
         * 保证同一张表里所有行的列数恒等于 {@code tblGrid} 的列数。
         * 仅有横向合并时 {@code allRows} 与它等价；有纵向合并时本字段才是对的。
         */
        public List<List<String>> gridRows = new ArrayList<>();
        /** tblGrid 的列数（跨表对齐的基准） */
        public int gridCols = 0;

        /** 图片专属 */
        public int imageIndex = -1;      // 图片在文档中的序号
        public String imageId = "";
        public byte[] imageBytes;
        public String contentType = "";
        public double widthCm;
        public double heightCm;
        public String imageContext = "";  // 图片前的最后一段文字（图题锚点）
        public String imageCaption = "";   // 图片所在段落自身的文字（图题与图片同段时用它）

        public String tableText() {
            StringBuilder sb = new StringBuilder();
            for (String h : headers) sb.append(h).append(" | ");
            for (List<String> r : rows) {
                sb.append('\n');
                for (String c : r) sb.append(c).append(" | ");
            }
            return sb.toString();
        }
    }

    /** 章节（标题 + 内容区间） */
    public static class Chapter {
        public int index;        // 章节序号（0 起）
        public int level;        // 1=一级标题（如「5、历史措施…」），2=二级（如「2）改造目的」）
        public String no = "";   // 编号，如 "5"、"2）"
        public String title = ""; // 标题正文（已去掉编号）
        public int startBlock;   // 标题所在块下标
        public int endBlock;     // 结束块下标（不含）
        public int parent = -1;  // 上级章节下标
    }

    /** 解析结果 */
    public static class Outline {
        public String documentName = "";
        public List<Block> blocks = new ArrayList<>();
        public List<Chapter> chapters = new ArrayList<>();

        public List<Block> blocksBetween(int from, int to) {
            List<Block> out = new ArrayList<>();
            for (int i = Math.max(0, from); i < Math.min(to, blocks.size()); i++) {
                out.add(blocks.get(i));
            }
            return out;
        }

        public List<Block> tables() {
            List<Block> out = new ArrayList<>();
            for (Block b : blocks) if (b.type == BlockType.TABLE) out.add(b);
            return out;
        }

        public List<Block> images() {
            List<Block> out = new ArrayList<>();
            for (Block b : blocks) if (b.type == BlockType.IMAGE) out.add(b);
            return out;
        }
    }

    /**
     * 编号前缀正则（两组，优先匹配「括号编号」，因为 {@code 1）} 同时满足「数字 + 分隔符」）。
     *
     * <pre>
     * 组 1：括号编号  （一） / （1） / (1) / 1） / 1)
     *       子组 1 = 编号本体，子组 5 = 标题正文
     * 组 2：其他编号  第五章 / 5、 / 5. / 5 xxx / 2.1 / 五、
     *       子组 3 = 编号本体，子组 5 = 标题正文
     * </pre>
     */
    private static final Pattern P_NUM_PAREN = Pattern.compile(
            "^\\s*[（(]?([0-9]{1,3}(?:\\.[0-9]{1,2})?|[一二三四五六七八九十]{1,3})[）)]\\s*[、.．:：]?\\s*(.+)$");

    private static final Pattern P_NUM_PLAIN = Pattern.compile(
            "^\\s*(?:第([一二三四五六七八九十]+)章[\\s、.．:：]*"
                    + "|([0-9]{1,2}(?:\\.[0-9]{1,2}){0,2})\\s*[、.．]\\s*"
                    + "|([0-9]{1,2})\\s+"
                    + "|([一二三四五六七八九十]{1,3})\\s*[、.．]\\s*)"
                    + "(.+)$");

    /** 标题黑名单：这些命中说明是正文而不是标题 */
    private static final Pattern P_NOT_TITLE = Pattern.compile(
            "。$|，.*，|^表\\s*\\d|^图\\s*\\d|^附图\\s*\\d|^注[：:]|^[①-⑩]");

    /**
     * 解析一份源文档（地质设计）。
     *
     * @param in        docx 输入流
     * @param imageMode 是否抽取图片字节（false 则只记录图题与位置，省内存）
     */
    public Outline parse(InputStream in, boolean imageMode) throws Exception {
        Outline outline = new Outline();
        try (XWPFDocument doc = new XWPFDocument(in)) {
            // 1) 先扫一遍段落，建立「图片 → 图题」的前置文字锚点
            List<Object> elements = new ArrayList<>();
            for (Object o : doc.getBodyElements()) {
                elements.add(o);
            }

            int imageCounter = 0;
            String lastText = "";
            int chapterCursor = -1;
            int paragraphOrdinal = 0;          // 正文段落序号（用于自动编号推算）
            boolean started = false;           // 是否已进入正文（封面之后）
            boolean listNumbering = useListNumbering(elements);

            for (int i = 0; i < elements.size(); i++) {
                Object el = elements.get(i);
                if (el instanceof XWPFParagraph) {
                    XWPFParagraph p = (XWPFParagraph) el;
                    String text = p.getText() == null ? "" : p.getText().trim();

                    // 段落内的图片：单独成为一个 IMAGE 块（排在段落文本之前）
                    List<Block> imgs = collectParagraphImages(p, outline, imageCounter, imageMode);
                    for (Block img : imgs) {
                        img.index = outline.blocks.size();
                        img.pageIdx = chapterCursor;
                        // 图片块排在段落文本块之前，所以「上一段文本」是前一段；
                        // 本段文本（若与图片同段，通常是图题）另存一份供精确定位。
                        img.imageContext = lastText;
                        img.imageCaption = text;
                        outline.blocks.add(img);
                        imageCounter++;
                    }

                    if (text.isEmpty()) continue;
                    paragraphOrdinal++;

                    Block b = new Block();
                    b.type = BlockType.PARAGRAPH;
                    b.index = outline.blocks.size();
                    b.text = text;
                    b.centered = isCentered(p);
                    b.styleId = p.getStyleID() == null ? "" : p.getStyleID();
                    b.styleName = p.getStyle() == null ? "" : p.getStyle();
                    b.outlineLevel = outlineLevel(p);
                    b.listLevel = listLevel(p);
                    b.bold = isBold(p);
                    b.fontSize = firstFontSize(p);

                    // 封面（前置区）不参与章节划分：直到出现第一个「编号 + 短标题」的段落为止
                    if (!started) {
                        if (isBodyStart(text, b, paragraphOrdinal)) {
                            started = true;
                        } else {
                            b.pageIdx = -1;
                            b.heading = false;
                            outline.blocks.add(b);
                            lastText = text;
                            continue;
                        }
                    }

                    b.heading = started && looksLikeHeading(text, b, listNumbering);

                    if (b.heading) {
                        Chapter c = buildChapter(b, listNumbering);
                        if (c != null) {
                            // 关闭上一章
                            if (chapterCursor >= 0) {
                                outline.chapters.get(chapterCursor).endBlock = b.index;
                            }
                            c.index = outline.chapters.size();
                            c.startBlock = b.index;
                            c.endBlock = outline.blocks.size() + 1;
                            c.parent = findParentIndex(outline.chapters, c.level);
                            outline.chapters.add(c);
                            chapterCursor = c.index;
                            b.pageIdx = c.index;
                        } else {
                            b.pageIdx = chapterCursor;
                        }
                    } else {
                        b.pageIdx = chapterCursor;
                    }
                    outline.blocks.add(b);
                    lastText = text;

                } else if (el instanceof XWPFTable) {
                    Block b = tableBlock((XWPFTable) el);
                    b.index = outline.blocks.size();
                    b.pageIdx = chapterCursor;
                    outline.blocks.add(b);
                }
            }
            // 收尾：最后一章的 endBlock = 块总数
            if (!outline.chapters.isEmpty()) {
                outline.chapters.get(outline.chapters.size() - 1).endBlock = outline.blocks.size();
            }
            // 补齐结束边界（章节树中父章节应覆盖其最后一个子章节）
            fixChapterBounds(outline.chapters);
            log.info("源文档骨架解析完成：{} 块（{} 表 / {} 图），{} 个章节{}",
                    outline.blocks.size(), outline.tables().size(),
                    outline.images().size(), outline.chapters.size(),
                    listNumbering ? "（自动编号）" : "");
        }
        return outline;
    }

    /* ============================================================
     *  正文起点 / 自动编号
     * ============================================================ */

    /**
     * 判断某一自然段是否是「正文第一章」。
     *
     * <p>源文档封面由 5~7 行加粗大字组成（区块名 / 文档名 / 井号 / 单位 / 日期），
     * 它们同样「加粗 + 大字号」，会被字号规则误判成标题。因此要求：
     * 编号开头，或者 Word 自动编号列表段落，且文本足够短。
     */
    private boolean isBodyStart(String text, Block b, int ordinal) {
        if (ordinal > 30) return true;
        boolean numbered = splitNumber(text) != null;
        boolean autoList = b.listLevel >= 0 && (b.outlineLevel >= 0 || text.length() <= 20);
        if (!numbered && !autoList) return false;
        // 以「。」「，」结尾的长句不是标题
        if (text.endsWith("。") || text.endsWith("，")) return false;
        if (P_NOT_TITLE.matcher(text).find()) return false;
        return text.length() <= 40;
    }

    /** 文档是否使用了 Word 自动编号（List Paragraph 且带 numPr） */
    private boolean useListNumbering(List<Object> elements) {
        int hits = 0;
        for (Object el : elements) {
            if (!(el instanceof XWPFParagraph)) continue;
            XWPFParagraph p = (XWPFParagraph) el;
            if (listLevel(p) >= 0 && p.getText() != null && !p.getText().trim().isEmpty()) hits++;
        }
        return hits >= 2;
    }

    /** 读取段落的自动编号层级；无编号返回 -1 */
    private static int listLevel(XWPFParagraph p) {
        try {
            if (p.getCTP().getPPr() == null || p.getCTP().getPPr().getNumPr() == null) return -1;
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTNumPr numPr =
                    p.getCTP().getPPr().getNumPr();
            if (numPr.getIlvl() == null) return 0;
            Object v = numPr.getIlvl().getVal();
            return v == null ? 0 : Integer.parseInt(String.valueOf(v));
        } catch (Exception e) {
            return -1;
        }
    }

    private static int outlineLevel(XWPFParagraph p) {
        try {
            if (p.getCTP().getPPr() == null || p.getCTP().getPPr().getOutlineLvl() == null) return -1;
            Object v = p.getCTP().getPPr().getOutlineLvl().getVal();
            return v == null ? -1 : Integer.parseInt(String.valueOf(v));
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 章节结束边界修正：父章节的 endBlock 应不小于其最后子章节的 endBlock。
     */
    private void fixChapterBounds(List<Chapter> chapters) {
        for (int i = chapters.size() - 1; i >= 0; i--) {
            Chapter c = chapters.get(i);
            int end = c.endBlock;
            for (Chapter child : chapters) {
                if (child.parent == i && child.endBlock > end) end = child.endBlock;
            }
            c.endBlock = end;
        }
    }

    /* ============================================================
     *  标题识别
     * ============================================================ */

    private boolean looksLikeHeading(String text, Block b, boolean listNumbering) {
        if (text.length() > 60) return false;
        if (P_NOT_TITLE.matcher(text).find()) return false;
        // ① 显式编号（5、xxx / 1）xxx / 第五章 xxx）—— 最可靠
        String[] parts = splitNumber(text);
        if (parts != null) {
            return !parts[1].isEmpty() && parts[1].length() <= 40;
        }
        // ② Word 自动编号（源文档「基本数据」「4）效果预测」用 List Paragraph 自动编号）
        if (listNumbering && b.listLevel >= 0) {
            // outlineLvl 0/1/2 是明确的大纲标题；无 outlineLvl 时要求短文本
            if (b.outlineLevel >= 0 && b.outlineLevel <= 2) return true;
            return text.length() <= 20;
        }
        // ③ 大纲级别
        if (b.outlineLevel >= 0 && b.outlineLevel <= 2) return true;
        // ④ 样式名
        String sn = (b.styleId + " " + b.styleName).toLowerCase();
        if (sn.contains("heading") || sn.contains("标题")) return true;
        return false;
    }

    /**
     * 编号 → 层级。
     *
     * <pre>
     * 第五章 / 五、 / 5、/ 5. / 5 xxx  → 1
     * （一）                          → 1
     * 1）/ （1）                       → 2（单层括号编号在源文档里是子节）
     * （2.1）                         → 3
     * 2.1 / 2.1.3                     → 点段数 + 1
     * </pre>
     */
    private static int numberLevel(String token, boolean paren) {
        if (token == null || token.isEmpty()) return 1;
        int dots = token.length() - token.replace(".", "").length();
        boolean cn = token.matches("[一二三四五六七八九十]+");
        if (paren) {
            if (dots > 0) return dots + 2;
            return cn ? 1 : 2;
        }
        if (dots > 0) return dots + 1;
        return 1;
    }

    /** 从文本里剥离编号；返回 {编号, 标题正文, 层级}，无编号返回 null */
    private static String[] splitNumber(String text) {
        Matcher mp = P_NUM_PAREN.matcher(text);
        if (mp.matches()) {
            String token = mp.group(1);
            return new String[]{token, mp.group(2).trim(), String.valueOf(numberLevel(token, true))};
        }
        Matcher mn = P_NUM_PLAIN.matcher(text);
        if (mn.matches()) {
            int last = mn.groupCount();
            for (int g = 1; g < last; g++) {
                String t = mn.group(g);
                if (t == null || t.isEmpty()) continue;
                return new String[]{t, mn.group(last).trim(), String.valueOf(numberLevel(t, false))};
            }
        }
        return null;
    }

    private Chapter buildChapter(Block b, boolean listNumbering) {
        String text = b.text;
        Chapter c = new Chapter();
        c.level = 1;

        String[] parts = splitNumber(text);
        if (parts != null) {
            c.no = parts[0];
            c.title = parts[1];
            c.level = Integer.parseInt(parts[2]);
            return c;
        }
        // 自动编号段落：编号由 Word 渲染，文本里没有。层级优先看 outlineLvl，再看 ilvl
        if (b.listLevel >= 0) {
            c.no = "";
            c.title = text;
            if (b.outlineLevel >= 0) {
                c.level = b.outlineLevel + 1;
            } else {
                c.level = b.listLevel == 0 ? 1 : 2;
            }
            return c;
        }
        if (b.outlineLevel >= 0 && b.outlineLevel <= 2) {
            c.level = b.outlineLevel + 1;
            c.title = text;
            return c;
        }
        return null;
    }

    private int findParentIndex(List<Chapter> chapters, int level) {
        for (int i = chapters.size() - 1; i >= 0; i--) {
            if (chapters.get(i).level < level) return i;
        }
        return -1;
    }

    /* ============================================================
     *  表格 / 图片
     * ============================================================ */

    private Block tableBlock(XWPFTable table) {
        Block b = new Block();
        b.type = BlockType.TABLE;
        List<XWPFTableRow> rows = table.getRows();
        if (rows == null || rows.isEmpty()) return b;

        // 表头取第一行（合并单元格按文本去重）
        List<String> headers = new ArrayList<>();
        for (XWPFTableCell cell : rows.get(0).getTableCells()) {
            headers.add(cell.getText() == null ? "" : cell.getText().trim());
        }
        b.headers = headers;

        for (int r = 0; r < rows.size(); r++) {
            List<String> row = new ArrayList<>();
            for (XWPFTableCell cell : rows.get(r).getTableCells()) {
                row.add(cell.getText() == null ? "" : cell.getText().trim());
            }
            b.allRows.add(row);
            if (r == 0) continue;
            b.rows.add(row);
        }
        b.text = String.join(" | ", headers);

        // 按 gridSpan 展开的版本（跨表拼接泵注表时必须用这个，否则列错位）
        for (int r = 0; r < rows.size(); r++) {
            List<String> expanded = new ArrayList<>();
            for (XWPFTableCell cell : rows.get(r).getTableCells()) {
                String v = cell.getText() == null ? "" : cell.getText().trim();
                int span = 1;
                try {
                    org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr pr =
                            cell.getCTTc() == null ? null : cell.getCTTc().getTcPr();
                    if (pr != null && pr.isSetGridSpan()) {
                        span = Math.max(1, pr.getGridSpan().getVal().intValue());
                    }
                } catch (Exception ignore) {
                    // 取不到就当 1 列，不影响其它单元格
                }
                expanded.add(v);
                for (int s = 1; s < span; s++) expanded.add("");
            }
            b.gridRows.add(expanded);
        }
        // gridCols 一律取各行展开后的最大列数，比读 tblGrid 更稳（有些文档 tblGrid 缺失）
        int gc = 0;
        for (List<String> gRow : b.gridRows) gc = Math.max(gc, gRow.size());
        b.gridCols = gc;
        return b;
    }

    /**
     * 抽出段落里的图片。
     *
     * <p>调用方需保证 {@code imageCounterRef} 递增，这里用返回值让外部累加。
     */
    private List<Block> collectParagraphImages(XWPFParagraph p, Outline outline,
                                               int startImageIndex, boolean imageMode) {
        List<Block> out = new ArrayList<>();
        List<org.apache.poi.xwpf.usermodel.XWPFRun> runs = p.getRuns();
        if (runs == null) return out;
        int idx = startImageIndex;
        for (org.apache.poi.xwpf.usermodel.XWPFRun run : runs) {
            List<org.apache.poi.xwpf.usermodel.XWPFPicture> pics;
            try {
                pics = run.getEmbeddedPictures();
            } catch (Exception e) {
                continue;
            }
            if (pics == null) continue;
            for (org.apache.poi.xwpf.usermodel.XWPFPicture pic : pics) {
                Block b = new Block();
                b.type = BlockType.IMAGE;
                b.imageIndex = idx++;
                try {
                    b.imageId = "IMG_" + b.imageIndex;
                    org.apache.poi.xwpf.usermodel.XWPFPictureData pd = pic.getPictureData();
                    if (pd != null) {
                        b.contentType = pd.getPackagePart().getContentType();
                        if (imageMode) {
                            b.imageBytes = pd.getData();
                        }
                    }
                    // 尺寸：CTPicture/spPr/xfrm/ext 的 cx 以 EMU 计，360000 EMU = 1cm
                    if (pic.getCTPicture() != null && pic.getCTPicture().getSpPr() != null
                            && pic.getCTPicture().getSpPr().getXfrm() != null
                            && pic.getCTPicture().getSpPr().getXfrm().getExt() != null) {
                        long cx = pic.getCTPicture().getSpPr().getXfrm().getExt().getCx();
                        long cy = pic.getCTPicture().getSpPr().getXfrm().getExt().getCy();
                        if (cx > 0) b.widthCm = cx / 360000.0;
                        if (cy > 0) b.heightCm = cy / 360000.0;
                    }
                } catch (Exception e) {
                    log.debug("读取图片元数据失败: {}", e.getMessage());
                }
                out.add(b);
            }
        }
        return out;
    }

    private static boolean isCentered(XWPFParagraph p) {
        try {
            return p.getAlignment() == org.apache.poi.xwpf.usermodel.ParagraphAlignment.CENTER;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isBold(XWPFParagraph p) {
        try {
            for (org.apache.poi.xwpf.usermodel.XWPFRun r : p.getRuns()) {
                if (r.isBold()) return true;
            }
        } catch (Exception ignore) {
        }
        return false;
    }

    private static int firstFontSize(XWPFParagraph p) {
        try {
            for (org.apache.poi.xwpf.usermodel.XWPFRun r : p.getRuns()) {
                if (r.getFontSize() > 0) return r.getFontSize();
            }
        } catch (Exception ignore) {
        }
        return -1;
    }
}
