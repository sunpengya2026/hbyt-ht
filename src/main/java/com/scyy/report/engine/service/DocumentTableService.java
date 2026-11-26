package com.scyy.report.engine.service;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.*;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 文档表格提取服务
 *
 * <p>支持从以下格式的文件中提取表格数据：
 * <ul>
 *   <li>.docx  — Word 文档中的嵌入式表格</li>
 *   <li>.xlsx  — Excel 2007+ 工作簿</li>
 *   <li>.xls   — Excel 97-2003 工作簿</li>
 *   <li>.csv   — 逗号分隔值文件（GBK/UTF-8 自动识别）</li>
 *   <li>.txt   — 制表符/空格分隔的文本表格</li>
 * </ul>
 *
 * <p>统一输出 {@link TableExtractionResult}，其中每个 {@link TableInfo}
 * 包含 headers / rows 结构，格式与前端 docx-preview 消费结构对齐。
 */
@Slf4j
@Service
public class DocumentTableService {

    /** MIME → 是否为 Excel */
    private static final Set<String> EXCEL_TYPES = new HashSet<>(Arrays.asList(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",   // xlsx
            "application/vnd.ms-excel"                                               // xls
    ));

    @Data
    public static class TableInfo {
        private int index;
        private String title;
        private int rowCount;
        private int colCount;
        private List<String> headers;
        private List<List<String>> rows;
        private String sourceParagraph;
        private String context;
        private String sourceFile;   // 来自哪个 sheet/table
    }

    @Data
    public static class TableExtractionResult {
        private String documentName;
        private int totalTables;
        private List<TableInfo> tables;
        private String summary;
    }

    /* ============================================================
     *  入口：按文件扩展名分发
     * ============================================================ */

    /**
     * 从任意格式文档中提取表格。
     * 根据文件名后缀自动路由到对应解析器。
     */
    public TableExtractionResult extractTablesFromDocument(MultipartFile file) {
        String name = file.getOriginalFilename();
        log.info("开始提取文档表格: {}", name);

        TableExtractionResult result = new TableExtractionResult();
        result.setDocumentName(name);
        result.setTables(new ArrayList<>());

        try {
            String lower = (name == null ? "" : name).toLowerCase();
            if (lower.endsWith(".xlsx") || lower.endsWith(".xls")) {
                extractFromExcel(file, result, lower.endsWith(".xlsx") ? "xlsx" : "xls");
            } else if (lower.endsWith(".csv")) {
                extractFromCsv(file, result);
            } else if (lower.endsWith(".txt")) {
                extractFromText(file, result);
            } else {
                // 其余默认走 docx（含 .doc / .docx / pdf 等）
                extractFromDocx(file, result);
            }
        } catch (IllegalArgumentException e) {
            log.warn("表格提取业务异常: {}", e.getMessage());
            result.setSummary("表格提取失败: " + e.getMessage());
        } catch (Exception e) {
            log.error("提取文档表格失败: {}", e.getMessage(), e);
            result.setSummary("表格提取失败: " + e.getMessage());
        }

        result.setSummary(buildSummary(result));
        log.info("文档表格提取完成: {} 个表格", result.getTotalTables());
        return result;
    }

    /* ============================================================
     *  docx 解析
     * ============================================================ */

    private void extractFromDocx(MultipartFile file, TableExtractionResult result) throws IOException {
        try (InputStream is = file.getInputStream();
             XWPFDocument doc = new XWPFDocument(is)) {

            List<String> paragraphs = collectParagraphs(doc);
            int idx = 0;
            for (XWPFTable table : doc.getTables()) {
                TableInfo info = extractDocxTable(table, idx, paragraphs, file.getOriginalFilename());
                result.getTables().add(info);
                idx++;
            }
            // docx 没有 sheet，用文档名标记
            if (result.getTables().isEmpty()) {
                log.info("docx 中未找到表格（可能仅含图片或纯文本）");
            }
            result.setTotalTables(idx);
        }
    }

    private List<String> collectParagraphs(XWPFDocument doc) {
        List<String> out = new ArrayList<>();
        for (XWPFParagraph p : doc.getParagraphs()) {
            String t = p.getText().trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private TableInfo extractDocxTable(XWPFTable table, int idx, List<String> paragraphs, String docName) {
        TableInfo info = new TableInfo();
        info.setIndex(idx);
        info.setSourceFile(docName);

        try {
            List<XWPFTableRow> rows = table.getRows();
            if (rows.isEmpty()) return info;

            info.setRowCount(rows.size());
            info.setColCount(rows.get(0).getTableCells().size());

            List<String> headers = new ArrayList<>();
            for (XWPFTableCell cell : rows.get(0).getTableCells()) {
                headers.add(nz(cell.getText().trim(), "列" + (headers.size() + 1)));
            }
            info.setHeaders(headers);

            List<List<String>> dataRows = new ArrayList<>();
            for (int i = 1; i < rows.size(); i++) {
                List<String> row = new ArrayList<>();
                for (XWPFTableCell cell : rows.get(i).getTableCells()) {
                    row.add(cell.getText().trim());
                }
                if (!row.stream().allMatch(String::isEmpty)) {
                    dataRows.add(row);
                }
            }
            info.setRows(dataRows);

            info.setTitle(inferTitle(paragraphs, idx));
            info.setSourceParagraph(paragraphs.isEmpty() ? docName : paragraphs.get(0));

        } catch (Exception e) {
            log.warn("提取 docx 表格 #{} 失败: {}", idx, e.getMessage());
        }
        return info;
    }

    /* ============================================================
     *  Excel 解析（xlsx / xls）
     * ============================================================ */

    private void extractFromExcel(MultipartFile file, TableExtractionResult result, String type) throws IOException {
        try (InputStream is = file.getInputStream()) {
            Workbook wb;
            if ("xlsx".equals(type)) {
                wb = new XSSFWorkbook(is);
            } else {
                wb = new HSSFWorkbook(is);
            }

            int sheets = wb.getNumberOfSheets();
            int globalIdx = result.getTotalTables();

            for (int s = 0; s < sheets; s++) {
                Sheet sheet = wb.getSheetAt(s);
                if (sheet.getPhysicalNumberOfRows() < 2) continue;

                // 跳过空 sheet
                boolean allEmpty = true;
                for (int r = sheet.getFirstRowNum(); r <= sheet.getLastRowNum(); r++) {
                    Row row = sheet.getRow(r);
                    if (row != null && row.getPhysicalNumberOfCells() > 0) {
                        allEmpty = false;
                        break;
                    }
                }
                if (allEmpty) continue;

                TableInfo info = extractExcelSheet(sheet, globalIdx, file.getOriginalFilename());
                info.setSourceFile(wb.getSheetName(s));
                result.getTables().add(info);
                globalIdx++;
            }

            result.setTotalTables(globalIdx);
            wb.close();
        }
    }

    private TableInfo extractExcelSheet(Sheet sheet, int idx, String docName) {
        TableInfo info = new TableInfo();
        info.setIndex(idx);
        info.setSourceFile(sheet.getSheetName());

        try {
            int first = sheet.getFirstRowNum();
            int last  = sheet.getLastRowNum();
            Row headerRow = sheet.getRow(first);

            // 找第一行非空行作为表头
            while (headerRow != null && isEmptyRow(headerRow) && first < last) {
                first++;
                headerRow = sheet.getRow(first);
            }
            if (headerRow == null || isEmptyRow(headerRow)) {
                log.info("Sheet[{}] 无有效表头行，跳过", sheet.getSheetName());
                return info;
            }

            List<String> headers = new ArrayList<>();
            int lastCell = headerRow.getLastCellNum();
            for (int c = headerRow.getFirstCellNum(); c < lastCell; c++) {
                Cell cell = headerRow.getCell(c);
                String h = cell == null ? "" : cellToString(cell).trim();
                headers.add(h.isEmpty() ? ("列" + (c + 1)) : h);
            }
            info.setHeaders(headers);
            info.setColCount(headers.size());

            List<List<String>> dataRows = new ArrayList<>();
            int dataRowsCount = 0;
            for (int r = first + 1; r <= last; r++) {
                Row row = sheet.getRow(r);
                if (row == null || isEmptyRow(row)) continue;

                List<String> rowData = new ArrayList<>();
                for (int c = headerRow.getFirstCellNum(); c < lastCell; c++) {
                    Cell cell = row.getCell(c);
                    rowData.add(cell == null ? "" : cellToString(cell).trim());
                }
                dataRows.add(rowData);
                dataRowsCount++;
            }
            info.setRows(dataRows);
            info.setRowCount(dataRowsCount + 1);
            info.setTitle(sheet.getSheetName());

        } catch (Exception e) {
            log.warn("提取 Excel Sheet[{}] 失败: {}", sheet.getSheetName(), e.getMessage());
        }
        return info;
    }

    private String cellToString(Cell cell) {
        if (cell == null) return "";
        switch (cell.getCellTypeEnum()) {
            case STRING:     return cell.getStringCellValue();
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(cell)) {
                    return cell.getDateCellValue().toString();
                }
                double v = cell.getNumericCellValue();
                // 整数不要小数位
                return (v == Math.floor(v) && !Double.isInfinite(v))
                        ? String.valueOf((long) v)
                        : String.valueOf(v);
            case BOOLEAN:    return String.valueOf(cell.getBooleanCellValue());
            case FORMULA:
                try { return String.valueOf(cell.getNumericCellValue()); }
                catch (Exception e) { return cell.getStringCellValue(); }
            default:          return "";
        }
    }

    private boolean isEmptyRow(Row row) {
        if (row == null) return true;
        for (int c = row.getFirstCellNum(); c < row.getLastCellNum(); c++) {
            Cell cell = row.getCell(c);
            if (cell != null && cell.getCellTypeEnum() != CellType.BLANK) {
                String t = cellToString(cell).trim();
                if (!t.isEmpty()) return false;
            }
        }
        return true;
    }

    /* ============================================================
     *  CSV 解析（GBK/UTF-8 自动识别）
     * ============================================================ */

    private void extractFromCsv(MultipartFile file, TableExtractionResult result) throws IOException {
        byte[] raw = file.getBytes();
        String csv = detectAndDecode(raw);
        TableInfo info = new TableInfo();
        info.setIndex(0);
        info.setSourceFile(file.getOriginalFilename());

        String[] lines = csv.split("\\r?\\n");
        List<String> headers = new ArrayList<>();
        List<List<String>> dataRows = new ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            List<String> row = splitCsvLine(line);
            if (i == 0) {
                headers = row;
            } else {
                dataRows.add(row);
            }
        }

        info.setHeaders(headers.isEmpty() ? Collections.singletonList("列1") : headers);
        info.setRows(dataRows);
        info.setRowCount(dataRows.size() + 1);
        info.setColCount(info.getHeaders().size());
        info.setTitle("CSV 数据");
        result.getTables().add(info);
        result.setTotalTables(1);
    }

    /**
     * CSV 行解析：处理引号包围的字段（含逗号/换行）
     */
    private List<String> splitCsvLine(String line) {
        List<String> out = new ArrayList<>();
        boolean inQuote = false;
        StringBuilder field = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (inQuote && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else {
                    inQuote = !inQuote;
                }
            } else if (ch == ',' && !inQuote) {
                out.add(field.toString().trim());
                field.setLength(0);
            } else {
                field.append(ch);
            }
        }
        out.add(field.toString().trim());
        return out;
    }

    /* ============================================================
     *  TXT 解析（制表符/空格分隔）
     * ============================================================ */

    private void extractFromText(MultipartFile file, TableExtractionResult result) throws IOException {
        byte[] raw = file.getBytes();
        String txt = detectAndDecode(raw);
        TableInfo info = new TableInfo();
        info.setIndex(0);
        info.setSourceFile(file.getOriginalFilename());

        String[] lines = txt.split("\\r?\\n");
        List<String> headers = new ArrayList<>();
        List<List<String>> dataRows = new ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            List<String> row = splitTextLine(line);
            if (i == 0) {
                headers = row;
            } else {
                dataRows.add(row);
            }
        }

        info.setHeaders(headers.isEmpty() ? Collections.singletonList("列1") : headers);
        info.setRows(dataRows);
        info.setRowCount(dataRows.size() + 1);
        info.setColCount(info.getHeaders().size());
        info.setTitle("TXT 数据");
        result.getTables().add(info);
        result.setTotalTables(1);
    }

    /**
     * 尝试用制表符分隔，若只有空格则按连续空格分割
     */
    private List<String> splitTextLine(String line) {
        if (line.contains("\t")) {
            return Arrays.asList(line.split("\t"));
        }
        // 多个空格分隔（保留单空格）
        String[] parts = line.split("\\s{2,}");
        return new ArrayList<>(Arrays.asList(parts));
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    /**
     * 自动识别 GBK / UTF-8 编码
     */
    private String detectAndDecode(byte[] raw) throws IOException {
        // BOM 优先
        if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
            return new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        }
        // 尝试 UTF-8（若无合法 UTF-8 字符则 fallback GBK）
        String utf8 = new String(raw, StandardCharsets.UTF_8);
        if (utf8.contains("\ufffd")) {
            return new String(raw, "GBK");
        }
        return utf8;
    }

    private String inferTitle(List<String> paragraphs, int idx) {
        for (String p : paragraphs) {
            if (p.contains("表") && p.length() < 60) {
                if (p.contains("表" + (idx + 1)) || p.contains("表" + toChineseNum(idx + 1))) {
                    return p;
                }
            }
        }
        return "表格 " + (idx + 1);
    }

    private String toChineseNum(int n) {
        String[] c = {"零","一","二","三","四","五","六","七","八","九","十"};
        if (n <= 10) return c[n - 1];
        if (n < 20) return "十" + c[n - 11];
        if (n < 100) return c[n / 10] + "十" + c[n % 10];
        return String.valueOf(n);
    }

    private String buildSummary(TableExtractionResult r) {
        if (r.getTables() == null || r.getTables().isEmpty()) {
            return "未从文档中提取到表格（文件可能为空或不包含表格）";
        }
        int totalRows = r.getTables().stream()
                .mapToInt(t -> t.getRows() == null ? 0 : t.getRows().size())
                .sum();
        return String.format("共提取 %d 个表格，合计 %d 行数据", r.getTotalTables(), totalRows);
    }

    private String nz(String s, String def) {
        return (s == null || s.trim().isEmpty()) ? def : s;
    }

    /* ============================================================
     *  格式转换（供外部调用）
     * ============================================================ */

    public String tableToCsv(TableInfo table) {
        if (table == null) return "";
        StringBuilder sb = new StringBuilder();
        if (table.getHeaders() != null && !table.getHeaders().isEmpty()) {
            sb.append(escapeCsvRow(table.getHeaders())).append("\n");
        }
        if (table.getRows() != null) {
            for (List<String> row : table.getRows()) {
                sb.append(escapeCsvRow(row)).append("\n");
            }
        }
        return sb.toString();
    }

    private String escapeCsvRow(List<String> row) {
        List<String> escaped = new ArrayList<>();
        for (String cell : row) {
            if (cell.contains(",") || cell.contains("\"") || cell.contains("\n")) {
                escaped.add("\"" + cell.replace("\"", "\"\"") + "\"");
            } else {
                escaped.add(cell);
            }
        }
        return String.join(",", escaped);
    }

    public String tableToMarkdown(TableInfo table) {
        if (table == null) return "";
        StringBuilder md = new StringBuilder();
        if (table.getTitle() != null && !table.getTitle().isEmpty()) {
            md.append("**").append(table.getTitle()).append("**\n\n");
        }
        if (table.getHeaders() != null && !table.getHeaders().isEmpty()) {
            md.append("| ").append(String.join(" | ", table.getHeaders())).append(" |\n");
            md.append("|").append(String.join("|---", Collections.nCopies(table.getColCount(), ""))).append("|\n");
        }
        if (table.getRows() != null) {
            for (List<String> row : table.getRows()) {
                md.append("| ").append(String.join(" | ", row)).append(" |\n");
            }
        }
        return md.toString();
    }

    public String tableToJson(TableInfo table) {
        if (table == null || table.getHeaders() == null || table.getRows() == null) return "[]";
        List<String> headers = table.getHeaders();
        StringBuilder sb = new StringBuilder("[\n");
        for (int i = 0; i < table.getRows().size(); i++) {
            List<String> row = table.getRows().get(i);
            sb.append("  { ");
            for (int j = 0; j < headers.size(); j++) {
                String v = j < row.size() ? row.get(j) : "";
                sb.append("\"").append(headers.get(j)).append("\": \"")
                        .append(v.replace("\"", "\\\"")).append("\"");
                if (j < headers.size() - 1) sb.append(", ");
            }
            sb.append(" }");
            if (i < table.getRows().size() - 1) sb.append(",");
            sb.append("\n");
        }
        sb.append("]");
        return sb.toString();
    }

    public String mergeTablesToText(TableExtractionResult result) {
        if (result.getTables() == null) return "";
        StringBuilder sb = new StringBuilder("【文档表格内容】\n\n");
        for (TableInfo t : result.getTables()) {
            sb.append("--- ").append(nz(t.getTitle(), "表格")).append(" ---\n");
            sb.append(tableToMarkdown(t)).append("\n");
        }
        return sb.toString();
    }
}
