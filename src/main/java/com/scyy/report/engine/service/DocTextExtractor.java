package com.scyy.report.engine.service;

import com.itextpdf.text.pdf.PdfReader;
import com.itextpdf.text.pdf.parser.PdfTextExtractor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.List;
import java.util.Locale;

/**
 * 文档纯文本抽取（知识库问答用）。
 *
 * <p>只做一件事：把 docx / doc / pdf / txt 里的正文拉成纯文本，
 * 供本地切块检索使用。这里刻意不追求版式还原，段落与表格行按 {@code \n} 分隔即可。
 */
@Slf4j
public final class DocTextExtractor {

    private DocTextExtractor() {
    }

    /**
     * 按文件名后缀分发抽取。
     *
     * @param fileName 文件名（用于判断后缀）
     * @param bytes    文件字节
     * @return 纯文本；不支持的类型返回空串
     */
    public static String extract(String fileName, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        try {
            if (name.endsWith(".docx")) return fromDocx(bytes);
            if (name.endsWith(".doc")) return fromDoc(bytes);
            if (name.endsWith(".pdf")) return fromPdf(bytes);
            if (name.endsWith(".txt") || name.endsWith(".md") || name.endsWith(".csv")) {
                return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            }
            // 无后缀时按魔数猜测
            if (bytes.length > 4 && bytes[0] == 'P' && bytes[1] == 'K') return fromDocx(bytes);
            if (bytes.length > 4 && bytes[0] == '%' && bytes[1] == 'P') return fromPdf(bytes);
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("抽取文档正文失败（{}）: {}", fileName, e.getMessage());
            return "";
        }
    }

    /** docx：段落 + 表格（按行拼接，单元格以 " | " 分隔） */
    public static String fromDocx(byte[] bytes) throws Exception {
        StringBuilder sb = new StringBuilder(bytes.length / 2);
        try (InputStream in = new ByteArrayInputStream(bytes);
             XWPFDocument doc = new XWPFDocument(in)) {

            // 按 body 元素原始顺序输出，保证段落和表格交错关系正确
            for (org.apache.poi.xwpf.usermodel.IBodyElement el : doc.getBodyElements()) {
                if (el instanceof XWPFParagraph) {
                    XWPFParagraph p = (XWPFParagraph) el;
                    String t = p.getText();
                    if (t != null && !t.trim().isEmpty()) sb.append(t.trim()).append('\n');
                } else if (el instanceof XWPFTable) {
                    XWPFTable tbl = (XWPFTable) el;
                    for (XWPFTableRow row : tbl.getRows()) {
                        StringBuilder line = new StringBuilder();
                        List<XWPFTableCell> cells = row.getTableCells();
                        for (int i = 0; i < cells.size(); i++) {
                            String ct = cells.get(i).getText();
                            if (i > 0) line.append(" | ");
                            line.append(ct == null ? "" : ct.trim().replace("\n", " "));
                        }
                        if (line.length() > 0) sb.append(line).append('\n');
                    }
                }
            }
        }
        return sb.toString();
    }

    /** doc（Word 97-2003）：poi-scratchpad 的 WordExtractor（3.16 里是实例方法） */
    public static String fromDoc(byte[] bytes) throws Exception {
        try (InputStream in = new ByteArrayInputStream(bytes);
             HWPFDocument doc = new HWPFDocument(in);
             WordExtractor extractor = new WordExtractor(doc)) {
            return extractor.getText();
        }
    }

    /** pdf：iText 逐页取文本 */
    public static String fromPdf(byte[] bytes) throws Exception {
        StringBuilder sb = new StringBuilder(bytes.length / 2);
        PdfReader reader = new PdfReader(bytes);
        try {
            int pages = reader.getNumberOfPages();
            for (int i = 1; i <= pages; i++) {
                try {
                    String page = PdfTextExtractor.getTextFromPage(reader, i);
                    if (page != null && !page.trim().isEmpty()) sb.append(page.trim()).append('\n');
                } catch (Exception e) {
                    log.debug("PDF 第 {} 页取文本失败: {}", i, e.getMessage());
                }
            }
        } finally {
            reader.close();
        }
        return sb.toString();
    }

    /** 仅为消除未使用告警保留（SimpleDateFormat 在后续扩展中可能用于日期抽取） */
    @SuppressWarnings("unused")
    private static final ThreadLocal<SimpleDateFormat> DATE_FMT =
            ThreadLocal.withInitial(() -> new SimpleDateFormat("yyyy-MM-dd"));
}
