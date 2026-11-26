package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.model.perforation.PerforationTableRecord;
import com.scyy.report.engine.model.perforation.PerforationTableSaveRequest;
import com.scyy.report.engine.service.PerforationAgentSpec;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 分段射孔方案两张表的导出服务。
 *
 * <p>三种格式都从结构化数据现场渲染，不做二次存储：
 * <ul>
 *   <li><b>xlsx</b>：两个 sheet（分段射孔方案计算 / 煤岩破碎指数），带表头样式与冻结首行</li>
 *   <li><b>docx</b>：两张制式表，带表题与表头底色，可直接插进设计文档</li>
 *   <li><b>csv</b>：单文件，两段用标题行分隔，兼容原有「导出Excel」按钮的消费习惯</li>
 * </ul>
 */
@Slf4j
@Service
public class PerforationTableExportService {

    /** 射孔方式规则来源（templates 里的 perforationTypeFirst / perforationTypeOthers） */
    private final PerforationAgentSpec agentSpec;

    public PerforationTableExportService(PerforationAgentSpec agentSpec) {
        this.agentSpec = agentSpec;
    }

    /*
     * 表头定义：列名与顺序唯一来源，三处共用。
     *
     * ⚠️ 列结构严格对齐《压裂工程设计》模板的两张制式表（副标头两行表头）：
     *   表 1「（2）分段射孔方案」11 列 —— 分段 分簇 射孔井段(顶深/底深) 厚度
     *        簇（段）间距 垂深 封隔器位置 套管接箍位置 射孔方向 射孔方式
     *   表 2「（3）计算煤岩破碎指数」8 列 —— 分段 分簇 射孔井段(顶深/底深)
     *        煤岩破碎指数 孔密 射孔枪 射孔弹
     * 导出的表格是「扁平化」的：模板里靠合并单元格表达的「射孔井段（m）」
     * 在导出侧拆成「射孔井段顶深(m) / 射孔井段底深(m)」两个独立列，
     * 这样 CSV 不会因为合并而丢信息，xlsx/docx 则另做两行表头还原。
     */
    public static final String[] SEG_PLAN_HEADERS = {
            "分段", "分簇", "射孔井段顶深(m)", "射孔井段底深(m)", "厚度(m)",
            "簇（段）间距(m)", "垂深(m)", "封隔器位置(m)", "套管接箍位置(m)", "射孔方向", "射孔方式"
    };

    public static final String[] CRUSH_IDX_HEADERS = {
            "分段", "分簇", "射孔井段顶深(m)", "射孔井段底深(m)",
            "煤岩破碎指数", "孔密（孔/m）", "射孔枪", "射孔弹"
    };

    /** 导出范围：两张表一起（原有行为） */
    public static final String SCOPE_ALL = "all";
    /** 导出范围：只导分段射孔方案表 */
    public static final String SCOPE_SEG_PLAN = "segPlan";
    /** 导出范围：只导煤岩破碎指数表 */
    public static final String SCOPE_CRUSH_IDX = "crushIdx";

    public static final String TITLE_SEG_PLAN = "（2）分段射孔方案";
    public static final String TITLE_CRUSH_IDX = "（3）计算煤岩破碎指数";

    /* ============================================================
     *  CSV（兼容旧行为：一个文件、两张表顺序排下来）
     * ============================================================ */

    /**
     * 生成 CSV 字节（带 BOM，Excel 直接打开不乱码）。
     */
    public byte[] exportCsv(PerforationTableRecord rec) {
        return exportCsv(rec, SCOPE_ALL);
    }

    /**
     * 生成 CSV 字节（可按单表范围导出）。
     *
     * @param scope {@link #SCOPE_ALL} / {@link #SCOPE_SEG_PLAN} / {@link #SCOPE_CRUSH_IDX}
     */
    public byte[] exportCsv(PerforationTableRecord rec, String scope) {
        boolean withSeg = wantSeg(scope);
        boolean withCrush = wantCrush(scope);

        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');

        List<String> segHeaders = java.util.Arrays.asList(SEG_PLAN_HEADERS);
        List<List<Object>> segRows = withSeg ? segPlanRows(rec) : new ArrayList<>();
        List<String> crushHeaders = java.util.Arrays.asList(CRUSH_IDX_HEADERS);
        List<List<Object>> crushRows = withCrush ? crushIdxRows(rec) : new ArrayList<>();

        boolean wroteAny = false;
        if (!segRows.isEmpty()) {
            sb.append(TITLE_SEG_PLAN).append('\n');
            writeCsvBlock(sb, segHeaders, segRows);
            wroteAny = true;
        }
        if (!crushRows.isEmpty()) {
            if (wroteAny) sb.append('\n');
            sb.append(TITLE_CRUSH_IDX).append('\n');
            writeCsvBlock(sb, crushHeaders, crushRows);
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void writeCsvBlock(StringBuilder sb, List<String> headers, List<List<Object>> rows) {
        sb.append(joinCsv(headers)).append('\n');
        for (List<Object> r : rows) sb.append(joinCsv(r)).append('\n');
    }

    private String joinCsv(List<?> cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) sb.append(',');
            String s = cells.get(i) == null ? "" : String.valueOf(cells.get(i));
            if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0) {
                s = "\"" + s.replace("\"", "\"\"") + "\"";
            }
            sb.append(s);
        }
        return sb.toString();
    }

    /* ============================================================
     *  XLSX（两个 sheet）
     * ============================================================ */

    /**
     * 生成 xlsx：分段射孔方案计算 + 煤岩破碎指数 两个 sheet。
     */
    public byte[] exportXlsx(PerforationTableRecord rec) {
        return exportXlsx(rec, SCOPE_ALL);
    }

    /**
     * 生成 xlsx（可按单表范围导出）。
     *
     * <p>单表导出时只给一个 sheet，sheet 名就是表名，方便用户直接把
     * 「分段射孔方案」或「煤岩破碎指数」单独贴进设计文档。
     *
     * @param scope {@link #SCOPE_ALL} / {@link #SCOPE_SEG_PLAN} / {@link #SCOPE_CRUSH_IDX}
     */
    public byte[] exportXlsx(PerforationTableRecord rec, String scope) {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            CellStyle titleStyle = buildTitleStyle(wb);
            CellStyle headStyle = buildHeadStyle(wb);
            CellStyle bodyStyle = buildBodyStyle(wb);

            List<List<Object>> segRows = wantSeg(scope) ? segPlanRows(rec) : new ArrayList<>();
            List<List<Object>> crushRows = wantCrush(scope) ? crushIdxRows(rec) : new ArrayList<>();

            if (!segRows.isEmpty()) {
                fillSheet(wb, TITLE_SEG_PLAN, java.util.Arrays.asList(SEG_PLAN_HEADERS), segRows,
                        titleStyle, headStyle, bodyStyle, segColWidths());
            }
            if (!crushRows.isEmpty()) {
                fillSheet(wb, TITLE_CRUSH_IDX, java.util.Arrays.asList(CRUSH_IDX_HEADERS), crushRows,
                        titleStyle, headStyle, bodyStyle, crushColWidths());
            }
            // 两张表都为空时至少给一个空 sheet，避免打开报「文件损坏」
            if (segRows.isEmpty() && crushRows.isEmpty()) {
                wb.createSheet(wantCrush(scope) && !wantSeg(scope) ? TITLE_CRUSH_IDX : TITLE_SEG_PLAN);
            }

            wb.write(bos);
            return bos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("生成 xlsx 失败: " + e.getMessage(), e);
        }
    }

    /** 该范围是否要导分段射孔方案表 */
    private static boolean wantSeg(String scope) {
        return !SCOPE_CRUSH_IDX.equalsIgnoreCase(scope == null ? "" : scope);
    }

    /** 该范围是否要导煤岩破碎指数表 */
    private static boolean wantCrush(String scope) {
        return !SCOPE_SEG_PLAN.equalsIgnoreCase(scope == null ? "" : scope);
    }

    private void fillSheet(XSSFWorkbook wb, String sheetName, List<String> headers, List<List<Object>> rows,
                           CellStyle titleStyle, CellStyle headStyle, CellStyle bodyStyle, int[] widths) {
        Sheet sheet = wb.createSheet(sheetName);
        int rowIdx = 0;

        // 标题行（合并整行）
        Row titleRow = sheet.createRow(rowIdx++);
        titleRow.setHeightInPoints(24);
        Cell titleCell = titleRow.createCell(0);
        titleCell.setCellValue(sheetName);
        titleCell.setCellStyle(titleStyle);
        if (headers.size() > 1) {
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, headers.size() - 1));
        }

        // 表头
        Row headRow = sheet.createRow(rowIdx++);
        headRow.setHeightInPoints(30);
        for (int i = 0; i < headers.size(); i++) {
            Cell c = headRow.createCell(i);
            c.setCellValue(headers.get(i));
            c.setCellStyle(headStyle);
        }

        // 数据
        for (List<Object> r : rows) {
            Row row = sheet.createRow(rowIdx++);
            for (int i = 0; i < headers.size(); i++) {
                Cell c = row.createCell(i);
                Object v = i < r.size() ? r.get(i) : null;
                // 整数（段号/簇号/簇数）走 long 分支，否则 Excel 里会显示成 1.0 这种
                if (v instanceof Integer || v instanceof Long) {
                    c.setCellValue(((Number) v).longValue());
                } else if (v instanceof Number) {
                    double d = ((Number) v).doubleValue();
                    // 段号/簇号/簇数这类值在前端 JSON 往返后常变成 Double（1.0），
                    // 落成 double 会在 Excel 里显示成「1」（格式已屏蔽）但底层仍是 1.0，
                    // 复制/二次计算不干净 —— 整数就存整数
                    if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                        c.setCellValue((long) d);
                    } else {
                        c.setCellValue(d);
                    }
                } else {
                    c.setCellValue(v == null ? "" : String.valueOf(v));
                }
                c.setCellStyle(bodyStyle);
            }
        }

        for (int i = 0; i < widths.length && i < headers.size(); i++) {
            sheet.setColumnWidth(i, widths[i] * 256);
        }
        // 冻结表头（标题 + 表头共 2 行）
        sheet.createFreezePane(0, 2);
    }

    /**
     * 表 1 列宽：分段 分簇 顶深 底深 厚度 簇间距 垂深 封隔器 接箍 方向 方式（11 列）
     *
     * <p>「射孔方式」列 12 → 16（2026-11-16）：滑套压裂模板下该列取值是
     * 「滑套开启后压裂」7 个汉字，Excel 列宽 12 只放得下约 6 个汉字，
     * 单元格虽开了 wrapText 不溢出，但行高不会自动撑开 → 看起来像被截断。
     * 16 刚好容下 7 个汉字 + 内边距。
     */
    private int[] segColWidths() {
        return new int[]{9, 7, 12, 12, 10, 14, 11, 14, 14, 10, 16};
    }

    /** 表 2 列宽：分段 分簇 顶深 底深 破碎指数 孔密 射孔枪 射孔弹（8 列） */
    private int[] crushColWidths() {
        return new int[]{9, 7, 12, 12, 14, 12, 10, 12};
    }

    private CellStyle buildTitleStyle(XSSFWorkbook wb) {
        CellStyle s = wb.createCellStyle();
        Font f = wb.createFont();
        f.setBold(true);
        f.setFontHeightInPoints((short) 13);
        f.setFontName("宋体");
        s.setFont(f);
        s.setAlignment(HorizontalAlignment.CENTER);
        s.setVerticalAlignment(VerticalAlignment.CENTER);
        return s;
    }

    private CellStyle buildHeadStyle(XSSFWorkbook wb) {
        CellStyle s = wb.createCellStyle();
        Font f = wb.createFont();
        f.setBold(true);
        f.setFontHeightInPoints((short) 10);
        f.setFontName("宋体");
        s.setFont(f);
        s.setAlignment(HorizontalAlignment.CENTER);
        s.setVerticalAlignment(VerticalAlignment.CENTER);
        s.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        s.setBorderTop(BorderStyle.THIN);
        s.setBorderBottom(BorderStyle.THIN);
        s.setBorderLeft(BorderStyle.THIN);
        s.setBorderRight(BorderStyle.THIN);
        s.setWrapText(true);
        return s;
    }

    private CellStyle buildBodyStyle(XSSFWorkbook wb) {
        CellStyle s = wb.createCellStyle();
        Font f = wb.createFont();
        f.setFontHeightInPoints((short) 10);
        f.setFontName("宋体");
        s.setFont(f);
        s.setAlignment(HorizontalAlignment.CENTER);
        s.setVerticalAlignment(VerticalAlignment.CENTER);
        s.setBorderTop(BorderStyle.THIN);
        s.setBorderBottom(BorderStyle.THIN);
        s.setBorderLeft(BorderStyle.THIN);
        s.setBorderRight(BorderStyle.THIN);
        s.setWrapText(true);
        // 数值格式：最多 4 位小数，且去掉末尾多余的 0（8.0 → 8，8.42 → 8.42）
        // 整数单元格走 long 分支，不受该格式影响
        s.setDataFormat(wb.createDataFormat().getFormat("0.####"));
        return s;
    }

    /* ============================================================
     *  DOCX（两张制式表）
     * ============================================================ */

    /**
     * 生成 docx：两张带表题与表头底色的三线以外全框线表格。
     */
    public byte[] exportDocx(PerforationTableRecord rec) {
        return exportDocx(rec, SCOPE_ALL);
    }

    /**
     * 生成 docx（可按单表范围导出）。
     *
     * @param scope {@link #SCOPE_ALL} / {@link #SCOPE_SEG_PLAN} / {@link #SCOPE_CRUSH_IDX}
     */
    public byte[] exportDocx(PerforationTableRecord rec, String scope) {
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            String wellName = rec.getWellName() == null ? "" : rec.getWellName();
            String verText = rec.getVersionNo() == null ? "" : "（第 " + rec.getVersionNo() + " 版）";

            // 页边距收窄，给 11 列的表腾出横向空间（A4 纵向 11906 - 2×1100 ≈ 9700 dxa）
            setPageNarrowMargins(doc);

            // 总标题
            XWPFParagraph title = doc.createParagraph();
            title.setAlignment(ParagraphAlignment.CENTER);
            XWPFRun tr = title.createRun();
            // 井号本身可能已经带「分段射孔」字样，这里做一次去重，避免「XX分段射孔 分段射孔方案」
            tr.setText(wellName + " " + docTitle(wellName) + verText);
            tr.setBold(true);
            tr.setFontSize(16);
            tr.setFontFamily("宋体");

            // 说明行
            XWPFParagraph meta = doc.createParagraph();
            meta.setAlignment(ParagraphAlignment.LEFT);
            XWPFRun mr = meta.createRun();
            mr.setText(metaLine(rec));
            mr.setFontSize(9);
            mr.setFontFamily("宋体");
            mr.setColor("666666");

            List<List<Object>> segRows = wantSeg(scope) ? segPlanRows(rec) : new ArrayList<>();
            List<List<Object>> crushRows = wantCrush(scope) ? crushIdxRows(rec) : new ArrayList<>();

            if (!segRows.isEmpty()) {
                appendTable(doc, "表 1  " + TITLE_SEG_PLAN,
                        java.util.Arrays.asList(SEG_PLAN_HEADERS), segRows);
            }
            if (!crushRows.isEmpty()) {
                appendTable(doc, "表 2  " + TITLE_CRUSH_IDX,
                        java.util.Arrays.asList(CRUSH_IDX_HEADERS), crushRows);
            }

            doc.write(bos);
            return bos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("生成 docx 失败: " + e.getMessage(), e);
        }
    }

    private String metaLine(PerforationTableRecord rec) {
        StringBuilder sb = new StringBuilder();
        if (rec.getPerforationMethod() != null) sb.append("射孔方式：").append(rec.getPerforationMethod()).append("    ");
        if (rec.getAvoidDistance() != null) sb.append("避让距离：").append(rec.getAvoidDistance()).append("m    ");
        if (rec.getMseThreshold() != null) sb.append("MSE 阈值：").append(rec.getMseThreshold()).append("    ");
        if (rec.getMaxShift() != null) sb.append("最大移动：").append(rec.getMaxShift()).append("m    ");
        if (rec.getCreateDate() != null) sb.append("生成时间：").append(rec.getCreateDate());
        return sb.toString().trim();
    }

    /**
     * 文档主标题。
     *
     * <p>井号里常自带「分段射孔」「压裂」等字样（如「验证井-分段射孔」），
     * 直接拼「井号 + 分段射孔方案」会出现「验证井-分段射孔 分段射孔方案」这种重复。
     * 这里判断井号是否已含「射孔方案」，含了就只补「方案」以外的部分。
     */
    private static String docTitle(String wellName) {
        if (wellName != null && wellName.contains("射孔方案")) return "";
        if (wellName != null && wellName.contains("分段射孔")) return "方案";
        return "分段射孔方案";
    }

    private void appendTable(XWPFDocument doc, String caption, List<String> headers, List<List<Object>> rows) {
        // 表题
        XWPFParagraph cap = doc.createParagraph();
        cap.setAlignment(ParagraphAlignment.CENTER);
        cap.setSpacingBefore(160);
        XWPFRun cr = cap.createRun();
        cr.setText(caption);
        cr.setBold(true);
        cr.setFontSize(10);   // POI 3.17 的 setFontSize 是 int（磅值取整），不能传 10.5
        cr.setFontFamily("宋体");

        // 表格
        XWPFTable table = doc.createTable(rows.size() + 1, headers.size());
        // POI 3.17 的 setWidth 收 int（单位 dxa），不是 CSS 字符串
        table.setWidth(5000);
        // 单元格内边距（POI 3.17 的 CTTcPr 无 addNewTcMar，用 XML 兜底）
        setTableMargins(table);
        // A4 纵向可用宽度约 9026 dxa，按列数均分后再按语义微调
        applyColumnWidths(table, headers.size());

        // 表头
        XWPFTableRow headRow = table.getRow(0);
        for (int i = 0; i < headers.size(); i++) {
            setCellText(headRow.getCell(i), headers.get(i), true, "D9D9D9");
        }
        // 表头跨页重复（长表翻页后仍能看清列名）
        markRowAsHeader(headRow);

        // 数据
        for (int r = 0; r < rows.size(); r++) {
            XWPFTableRow row = table.getRow(r + 1);
            List<Object> data = rows.get(r);
            for (int i = 0; i < headers.size(); i++) {
                Object v = i < data.size() ? data.get(i) : null;
                setCellText(row.getCell(i), v == null ? "" : String.valueOf(v), false, null);
            }
        }
    }

    /**
     * 设置表格单元格内边距。
     *
     * <p>⚠️ 两个 POI 3.17 的坑：
     * <ol>
     *   <li>{@code CTTcPr} 在该版本没有 {@code addNewTcMar()}，调 API 编译不过；</li>
     *   <li>xmlbeans 3.x 的 {@code XmlCursor.insertElement} 只接受
     *       {@code QName} / {@code String}，**不接受 XmlObject**，想整段插 XML 会编译报错。</li>
     * </ol>
     * 所以改用「XPath 选到 tblPr → 手工建 CTTblCellMar → 用 set 挂上去」，
     * 全程走强类型 CT* 类，版本兼容性最好。
     */
    private void setTableMargins(XWPFTable table) {
        try {
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblPr pr = table.getCTTbl().getTblPr();
            if (pr == null) return;
            if (pr.isSetTblCellMar()) return;   // 已有就不重复设置

            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblCellMar mar =
                    org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblCellMar.Factory.newInstance();
            mar.setTop(twips(40));
            mar.setLeft(twips(60));
            mar.setBottom(twips(40));
            mar.setRight(twips(60));
            pr.setTblCellMar(mar);
        } catch (Throwable e) {
            // 内边距纯属排版美化，失败不影响表格内容正确性
            log.debug("设置表格内边距失败（不影响正确性）: {}", e.getMessage());
        }
    }

    /** 构造 `<w:xxx w:w="N" w:type="dxa"/>` 的强类型对象 */
    private static org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblWidth twips(int w) {
        org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblWidth width =
                org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblWidth.Factory.newInstance();
        width.setW(java.math.BigInteger.valueOf(w));
        width.setType(org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth.DXA);
        return width;
    }

    /**
     * 设置 A4 页面与较窄的左右页边距，给宽表腾空间。
     *
     * <p>本类用的是完整版 {@code ooxml-schemas}（pom 里已排除裁剪版），
     * 因此 {@code CTPageMar} / {@code CTPgSz} 这些顶层类可用。
     */
    private void setPageNarrowMargins(XWPFDocument doc) {
        try {
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr sect =
                    doc.getDocument().getBody().isSetSectPr()
                            ? doc.getDocument().getBody().getSectPr()
                            : doc.getDocument().getBody().addNewSectPr();

            // 纸张：A4 纵向 = 11906 × 16838 twips
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageSz sz = sect.getPgSz();
            if (sz == null) sz = sect.addNewPgSz();
            sz.setW(java.math.BigInteger.valueOf(11906));
            sz.setH(java.math.BigInteger.valueOf(16838));

            // 页边距（twips）：左右各 1100（约 1.94cm），上下 1440（约 2.54cm）
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageMar mar = sect.getPgMar();
            if (mar == null) mar = sect.addNewPgMar();
            mar.setLeft(java.math.BigInteger.valueOf(1100));
            mar.setRight(java.math.BigInteger.valueOf(1100));
            mar.setTop(java.math.BigInteger.valueOf(1440));
            mar.setBottom(java.math.BigInteger.valueOf(1440));
        } catch (Throwable e) {
            log.debug("设置页面尺寸/页边距失败（不影响表格内容）: {}", e.getMessage());
        }
    }

    /**
     * 为每列设置均衡宽度。
     *
     * <p>不设列宽时 Word 按内容自适应，「射孔方式」这种 4 字词会被压成两行（「全程/固井」），
     * 看起来很脏。这里按 A4 纵向版心（约 9026 dxa）等分，并对长文本列给两倍宽度。
     *
     * @param table      目标表
     * @param colCount   列数
     */
    private void applyColumnWidths(XWPFTable table, int colCount) {
        if (colCount <= 0) return;
        // A4 纵向版心（11906 - 左右各 1100）= 9706 dxa，留 6 给取整误差
        final int total = 9700;

        // 每张表哪几列需要更宽，按表头文字判断（避免依赖调用方传下标）
        // ⚠️ 权重按「最窄也要能放下 4 个中文字 + 内边距」估算：
        //    「全程固井」4 字 ≈ 4×210 = 840 dxa + 左右内边距 120 → 约 960 dxa，
        //    12 列表总宽 9026 时均分为 752，会折行；给到权重 3（约 1100）才够。
        String[] heads = colCount == SEG_PLAN_HEADERS.length ? SEG_PLAN_HEADERS : CRUSH_IDX_HEADERS;
        int[] weight = new int[colCount];
        int weightSum = 0;
        for (int i = 0; i < colCount; i++) {
            String h = i < heads.length ? heads[i] : "";
            int w = 1;
            /*
             * 「射孔方式」列宽（2026-11-16 修订）：
             *   值已从模板名（全程固井/半程固井/滑套压裂，4 字）改为
             *   油管传输 / 电缆输送（4 字）/ 滑套开启后压裂（7 字）。
             * 权重 3 约 1100 dxa，只够 4 字 —— 7 字会被压成两行，
             * 所以给到 4（约 1450 dxa）。
             */
            if (h.contains("射孔方式")) w = 4;
            else if (h.contains("射孔方向")) w = 2;
            else if (h.contains("套管接箍位置") || h.contains("封隔器位置")) w = 3;
            else if (h.contains("簇（段）间距") || h.contains("煤岩破碎指数")) w = 3;
            else if (h.contains("孔密") || h.contains("射孔枪") || h.contains("射孔弹")) w = 2;
            else if (h.contains("射孔井段") || h.contains("厚度") || h.contains("垂深")) w = 2;
            weight[i] = w;
            weightSum += w;
        }
        if (weightSum == 0) weightSum = colCount;

        int used = 0;
        for (int i = 0; i < colCount; i++) {
            int w = (i == colCount - 1) ? (total - used) : total * weight[i] / weightSum;
            used += w;
            // 列级宽度
            setColWidth(table, i, w);
            // 单元格级宽度（Word 以单元格 tcW 为准，只设 gridCol 不生效）
            for (XWPFTableRow row : table.getRows()) {
                if (i < row.getTableCells().size()) {
                    setCellWidth(row.getCell(i), w);
                }
            }
        }
    }

    private void setColWidth(XWPFTable table, int colIndex, int width) {
        try {
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblGrid grid = table.getCTTbl().getTblGrid();
            if (grid == null) return;
            if (colIndex >= grid.sizeOfGridColArray()) return;
            grid.getGridColArray(colIndex).setW(java.math.BigInteger.valueOf(width));
        } catch (Throwable e) {
            log.debug("设置列宽失败 col={}: {}", colIndex, e.getMessage());
        }
    }

    private void setCellWidth(XWPFTableCell cell, int width) {
        try {
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr pr = cell.getCTTc().getTcPr();
            if (pr == null) pr = cell.getCTTc().addNewTcPr();
            pr.setTcW(twips(width));
        } catch (Throwable e) {
            log.debug("设置单元格宽度失败: {}", e.getMessage());
        }
    }

    /**
     * 把某行标记为「跨页重复的表头行」。
     *
     * <p>对应的 OOXML 属性是 {@code <w:trPr><w:tblHeader/></w:trPr>}。
     * POI 3.17 的 {@code CTTrPr} 有 {@code addNewTblHeader()}，直接调即可。
     */
    private void markRowAsHeader(XWPFTableRow row) {
        try {
            row.setRepeatHeader(true);
        } catch (Throwable e) {
            log.debug("设置表头跨页重复失败: {}", e.getMessage());
        }
    }

    private void setCellText(XWPFTableCell cell, String text, boolean bold, String bgColor) {
        // 清空默认空段落，保留一个
        while (cell.getParagraphs().size() > 1) {
            cell.removeParagraph(1);
        }
        XWPFParagraph p = cell.getParagraphs().isEmpty() ? cell.addParagraph() : cell.getParagraphs().get(0);
        p.setAlignment(ParagraphAlignment.CENTER);
        p.setSpacingBefore(0);
        p.setSpacingAfter(0);
        XWPFRun run = p.createRun();
        run.setText(text == null ? "" : text);
        run.setBold(bold);
        // 12 列的表用 8 磅才放得下（9 磅时「全程固井」会折行）
        run.setFontSize(8);
        run.setFontFamily("宋体");

        if (bgColor != null) {
            cell.setColor(bgColor);
        }
        cell.setVerticalAlignment(XWPFTableCell.XWPFVertAlign.CENTER);
    }

    /* ============================================================
     *  结构化数据 → 行矩阵
     * ============================================================ */

    /**
     * 分段射孔方案：按簇。
     *
     * <p>模板表 1 是「一簇一行」（分段 | 分簇 | 顶深 | 底深 | …），
     * 段级属性（簇间距/封隔器/接箍/方向/方式）回填到该段的每个簇上，
     * 与前端 {@code segPlanRows} 的算法保持一致。
     */
    /**
     * 段级射孔长度（= Σ 各簇厚度）均摊成单簇厚度。
     *
     * <p>只在簇厚度缺失、需要拿段级值兜底时使用。段级长度是整段合计，
     * 直接当单簇厚度会偏大（多簇段翻倍），因此按该段实际簇数还原。
     *
     * <p>簇数优先取 {@code clusterCnt}，其次统计同段 crushIdx 行数，兜底按 1。
     */
    /**
     * 由段级射孔长度按簇数均摊，还原出<b>单簇厚度</b>。
     *
     * <p>2026-11-15 二次修订后口径自洽：段级 {@code perforationLength} 是
     * 「Σ 本段各簇厚度」（单簇段 2、两簇段 1+1=2），除以簇数正好得到每簇厚度
     * （两簇段 2/2=1，单簇段 2/1=2）。
     *
     * <p>⚠️ 只有 crushIdx 缺 {@code thickness} 时才走这里兜底；正常路径直接用
     * 簇级值。曾经段射孔长度被改成「max底−min顶」的跨度（段 1 得 192m），
     * 那时均摊会算出 96m 这种荒谬结果 —— 口径回退到 Σ厚度 后均摊才是安全的。
     */
    private Double perClusterThickness(PerforationTableSaveRequest.SegPlanRow s,
                                       List<PerforationTableSaveRequest.CrushIdxRow> crush) {
        if (s == null || s.getPerforationLength() == null) return null;
        int n = s.getClusters() != null && s.getClusters() > 0 ? s.getClusters() : 0;
        if (n <= 0 && s.getStageNo() != null) {
            for (PerforationTableSaveRequest.CrushIdxRow c : crush) {
                if (s.getStageNo().equals(c.getStageNo())) n++;
            }
        }
        if (n <= 0) n = 1;
        return Math.round(s.getPerforationLength() / n * 100) / 100.0;
    }

    /**
     * 导出用的「簇（段）间距」：簇级优先，段级兜底，都没有打「/」。
     *
     * <p>口径（2026-11-15 第三次修订）：逐簇 = |上一簇顶深 − 本簇底深|。
     * 簇级值存在 {@code CrushIdxRow.clusterSpacing}（库列 CLUSTER_SPACING_M）。
     *
     * <p>段级 {@code SegPlanRow.clusterSpacing} 只在簇级缺失时兜底 ——
     * 那是「本段首簇」的值，历史数据（新增列之前保存的）会走到这里，
     * 至少不至于整列空着。
     */
    private Object clusterSpacingOf(PerforationTableSaveRequest.SegPlanRow s,
                                    PerforationTableSaveRequest.CrushIdxRow c) {
        if (c != null && c.getClusterSpacing() != null) return c.getClusterSpacing();
        if (s != null && s.getClusterSpacing() != null) return s.getClusterSpacing();
        return "/";
    }

    /**
     * 导出用的「封隔器位置」：段级优先、簇级回落，都没有打「/」。
     *
     * <p>2026-11-15 第三次修订后封隔器是<b>段级</b>值（本段最大顶深 + 20，
     * 同段各簇相同），第一段为 null（业务要求「第一段空着」）。
     * 段级取不到时回落簇级，保证「只跑了破碎指数、没存段级行」的旧数据也能导出。
     */
    private Object packerOf(PerforationTableSaveRequest.SegPlanRow s,
                            PerforationTableSaveRequest.CrushIdxRow c) {
        if (s != null && s.getPackerPosition() != null) return s.getPackerPosition();
        if (c != null && c.getPackerPosition() != null) return c.getPackerPosition();
        return "/";
    }

    /**
     * 按「模板 + 段号」取射孔方式（段级兜底用）。
     *
     * <p>模板名取记录上的 {@code perforationMethod}（保存时落的就是
     * 全程固井 / 半程固井 / 滑套压裂）。取不到模板时返回空串，
     * 让单元格空着 —— 不要再回落到硬编码「油管传输」，
     * 那会让半程固井 / 滑套压裂的记录导出成错误的射孔方式。
     */
    private String perforationTypeOfStage(PerforationTableRecord rec, Integer stageNo) {
        String method = rec == null ? null : rec.getPerforationMethod();
        if (method == null || method.trim().isEmpty()) return "";
        int no = stageNo == null ? 1 : stageNo;
        String v = agentSpec == null ? null : agentSpec.perforationTypeOf(method, no);
        return v == null ? "" : v;
    }

    private List<List<Object>> segPlanRows(PerforationTableRecord rec) {
        List<List<Object>> rows = new ArrayList<>();
        if (rec == null) return rows;

        List<PerforationTableSaveRequest.SegPlanRow> segs =
                rec.getSegPlan() == null ? new ArrayList<>() : rec.getSegPlan();
        List<PerforationTableSaveRequest.CrushIdxRow> crush =
                rec.getCrushIdx() == null ? new ArrayList<>() : rec.getCrushIdx();

        java.util.Map<Integer, PerforationTableSaveRequest.SegPlanRow> byStage = new java.util.HashMap<>();
        for (PerforationTableSaveRequest.SegPlanRow s : segs) {
            if (s.getStageNo() != null) byStage.put(s.getStageNo(), s);
        }

        if (!crush.isEmpty()) {
            for (PerforationTableSaveRequest.CrushIdxRow c : crush) {
                PerforationTableSaveRequest.SegPlanRow s = byStage.get(c.getStageNo());
                List<Object> row = new ArrayList<>();
                row.add(stageText(c.getStageNo(), false));
                row.add(c.getClusterNo());
                row.add(c.getTopMD());
                row.add(c.getBottomMD());
                /*
                 * 厚度：优先取簇厚度（表 1 与表 2 这一列同源同为簇级 1/2m）；
                 * 没有时才由段射孔长度按簇数均摊还原。
                 */
                row.add(c.getThickness() != null ? c.getThickness()
                        : (s == null ? null : perClusterThickness(s, crush)));
                /*
                 * 簇（段）间距：**逐簇**取值（2026-11-15 第三次修订）。
                 *
                 *   第一段第 1 簇            → 「/」
                 *   其余每簇 = |上一簇顶深 − 本簇底深|
                 *
                 * ⚠️ 不能再用段级 s.getClusterSpacing() 铺满整段：
                 *   那是第 2 版口径（一段一个值）。第 3 版改成逐簇滚动后，
                 *   同段各簇的值本来就不同（例如段 2 是 114 / 25），
                 *   用段级值会让导出表与实际生成结果对不上。
                 */
                row.add(clusterSpacingOf(s, c));
                // 垂深：簇级属性，取本簇 TVD（与顶/底深同源于地质设计压裂点参数表）
                row.add(c.getTvd());
                // ⚠️ SegPlanRow 没有 packerPosition/perforationDirection/perforationType，
                //    这三个属性只在 CrushIdxRow 上（模板里也是按簇给的）。
                //
                // 封隔器位置：簇级字段用「段级优先、簇级回落」——
                //   第 3 版起封隔器是段级值（本段最大顶深 + 20，同段各簇相同），
                //   但落库时 SEG_PLAN 这一列可能是 null（第一段就该是 null），
                //   所以段级取不到时回落簇级值。第一段两者都是 null → 打「/」。
                row.add(packerOf(s, c));
                row.add(s == null || s.getCasingCollar() == null ? "/" : s.getCasingCollar());
                row.add(c.getPerforationDirection() != null ? c.getPerforationDirection() : "水平");
                row.add(c.getPerforationType() == null ? "" : c.getPerforationType());
                rows.add(row);
            }
            return rows;
        }

        // 兜底：只有段级数据时，一簇一行退化为一段一行
        for (PerforationTableSaveRequest.SegPlanRow s : segs) {
            List<Object> row = new ArrayList<>();
            row.add(stageText(s.getStageNo(), false));
            row.add(1);
            row.add(s.getStartDepth());
            row.add(s.getEndDepth());
            // 段级兜底：perforationLength 是段合计（Σ各簇厚度），按簇数均摊成单簇厚度
            row.add(perClusterThickness(s, crush));
            row.add(s.getClusterSpacing() == null ? "/" : s.getClusterSpacing());
            // 段级兜底时没有簇垂深，留空（不臆造数值）
            row.add(null);
            row.add(null);
            row.add(s.getCasingCollar() == null ? "/" : s.getCasingCollar());
            // 段级数据里没有方向，按模板默认值「水平」给出
            row.add("水平");
            /*
             * 射孔方式（2026-11-16）—— 不能再硬编码「油管传输」。
             *
             * 业务口径（按「模板 + 段号」二元取值）：
             *   全程固井：第 1 段「油管传输」，其余段「电缆输送」
             *   滑套压裂：第 1 段「滑套开启后压裂」，其余段「电缆输送」
             *   半程固井：全部段「电缆输送」
             *
             * ⚠️ 这里原本写死 row.add("油管传输")，注释还写着「模板所有行都是
             *   水平/油管传输」—— 于是「只有段级数据」的历史记录导出后，
             *   14 行全是「油管传输」，与页面生成结果不一致。
             *   规则本体在 spec 里（templates.perforationTypeFirst/Others），
             *   段号用原段号 s.getStageNo()。
             */
            row.add(perforationTypeOfStage(rec, s.getStageNo()));
            rows.add(row);
        }
        return rows;
    }

    /** 煤岩破碎指数：按簇 */
    private List<List<Object>> crushIdxRows(PerforationTableRecord rec) {
        List<List<Object>> rows = new ArrayList<>();
        if (rec == null || rec.getCrushIdx() == null) return rows;
        for (PerforationTableSaveRequest.CrushIdxRow r : rec.getCrushIdx()) {
            List<Object> row = new ArrayList<>();
            // 模板表 2 的段号是阿拉伯数字（第1段），表 1 是中文（第一段）
            row.add(stageText(r.getStageNo(), true));
            row.add(r.getClusterNo());
            row.add(r.getTopMD());
            row.add(r.getBottomMD());
            // 破碎指数口径：等于 MSE 值，crushIndex 缺失时回落 mseValue
            row.add(r.getCrushIndex() != null ? r.getCrushIndex() : r.getMseValue());
            row.add(r.getHoleDensity() != null ? r.getHoleDensity()
                    : PerforationTableSaveRequest.DEFAULT_HOLE_DENSITY);
            row.add(r.getGunType() != null && !r.getGunType().trim().isEmpty()
                    ? r.getGunType() : PerforationTableSaveRequest.DEFAULT_GUN_TYPE);
            row.add(r.getChargeType() != null && !r.getChargeType().trim().isEmpty()
                    ? r.getChargeType() : PerforationTableSaveRequest.DEFAULT_CHARGE_TYPE);
            rows.add(row);
        }
        return rows;
    }

    /**
     * 段号文案，严格对齐模板：表 1 用中文（第一段），表 2 用阿拉伯（第1段）。
     */
    private String stageText(Integer no, boolean arabic) {
        if (no == null || no <= 0) return "-";
        if (arabic) return "第" + no + "段";
        String[] cn = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        if (no <= 10) return "第" + cn[no] + "段";
        return "第" + no + "段";
    }

    /* ============================================================
     *  文件名
     * ============================================================ */

    /**
     * 生成下载文件名：{井号}_{表名}_{格式}.{ext}
     */
    public static String fileName(PerforationTableRecord rec, String ext) {
        return fileName(rec, ext, SCOPE_ALL);
    }

    /**
     * 生成下载文件名（按导出范围区分表名）。
     *
     * @param scope {@link #SCOPE_ALL} / {@link #SCOPE_SEG_PLAN} / {@link #SCOPE_CRUSH_IDX}
     */
    public static String fileName(PerforationTableRecord rec, String ext, String scope) {
        String well = rec != null && rec.getWellName() != null && !rec.getWellName().trim().isEmpty()
                ? rec.getWellName().trim() : "射孔方案";
        String tableName;
        if (SCOPE_SEG_PLAN.equalsIgnoreCase(scope == null ? "" : scope)) {
            tableName = "分段射孔方案";
        } else if (SCOPE_CRUSH_IDX.equalsIgnoreCase(scope == null ? "" : scope)) {
            tableName = "煤岩破碎指数";
        } else {
            tableName = "分段射孔方案";
        }
        return well + "_" + tableName + "." + ext;
    }
}
