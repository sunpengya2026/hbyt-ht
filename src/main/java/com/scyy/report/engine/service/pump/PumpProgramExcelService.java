package com.scyy.report.engine.service.pump;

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
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.util.List;

/**
 * 泵注程序 Excel 导出：<b>一段一个 sheet</b>。
 *
 * <p>为什么一段一个 sheet 而不是拼成一张大表：
 * 源文档各段表的<b>列结构天生不统一</b>（7 列空模板 / 12 列实测），
 * 拼一张表必须拉齐列数，会把 7 列的表整体右移 5 格，
 * 「砂浓度」列显示 2、「砂比」列显示 1 —— 用户看不出哪里错了，但数据全串位。
 *
 * <p>版式约定（与工程习惯对齐）：
 * <ul>
 *   <li>第 1 行：段标题（如「第一段（桥塞位置2890m）施工泵注程序」），跨全表宽合并</li>
 *   <li>第 2 行：表头（源表原表头，不重命名、不翻译）</li>
 *   <li>第 3 行起：明细，数字型单元格写成数值，单位换算交给阅读方</li>
 * </ul>
 */
@Slf4j
@Service
public class PumpProgramExcelService {

    /**
     * 把整章泵注程序导出为一个 xlsx。
     *
     * @param result 预览结果（已按段分好）
     * @param wellName 井名，写进首页说明与文件名
     * @return xlsx 字节
     */
    public byte[] export(PumpProgramPreviewService.PreviewResult result, String wellName) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            CellStyle titleStyle = titleStyle(wb);
            CellStyle headStyle = headStyle(wb);
            CellStyle bodyStyle = bodyStyle(wb);
            CellStyle numStyle = numStyle(wb);

            List<PumpProgramPreviewService.StageTable> stages = result.getStages();
            if (stages == null || stages.isEmpty()) {
                // 没有数据也导出一个说明页，而不是抛异常：
                // 用户点「下载」得到一份空的 Excel 比得到报错弹窗更容易理解。
                Sheet s = wb.createSheet("无泵注程序");
                Row r = s.createRow(0);
                Cell c = r.createCell(0);
                String srcName = result.sourceFileName;
                c.setCellValue("未从《" + safe(srcName) + "》中识别到施工泵注程序表格");
                c.setCellStyle(titleStyle);
                s.setColumnWidth(0, 60 * 256);
                Row r2 = s.createRow(2);
                String msg = result.message;
                r2.createCell(0).setCellValue(safe(msg));
                wb.write(out);
                return out.toByteArray();
            }

            int idx = 0;
            for (PumpProgramPreviewService.StageTable st : stages) {
                String sheetName = uniqueSheetName(wb, st.getSheetName(), ++idx);
                Sheet sheet = wb.createSheet(sheetName);

                List<String> headers = st.getHeaders();
                int cols = Math.max(1, headers == null ? 0 : headers.size());

                // ---- 第 1 行：段标题 ----
                Row titleRow = sheet.createRow(0);
                titleRow.setHeightInPoints(24);
                Cell tc = titleRow.createCell(0);
                StringBuilder title = new StringBuilder();
                title.append("第").append(st.getStageNo() == null ? st.getSeq() : st.getStageNo()).append("段");
                if (st.getPlugDepth() != null) {
                    title.append("（桥塞位置").append(fmtDepth(st.getPlugDepth())).append("m）");
                }
                title.append(" 施工泵注程序");
                if (!blank(wellName)) {
                    title.append("  —  ").append(wellName).append("井");
                }
                tc.setCellValue(title.toString());
                tc.setCellStyle(titleStyle);
                if (cols > 1) {
                    sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, cols - 1));
                }

                // ---- 第 2 行：表头 ----
                Row headRow = sheet.createRow(1);
                headRow.setHeightInPoints(20);
                for (int c = 0; c < cols; c++) {
                    Cell cell = headRow.createCell(c);
                    cell.setCellValue(headers != null && c < headers.size() ? safe(headers.get(c)) : "");
                    cell.setCellStyle(headStyle);
                }

                // ---- 第 3 行起：明细 ----
                int r = 2;
                for (List<String> data : st.getRows()) {
                    Row row = sheet.createRow(r++);
                    for (int c = 0; c < cols; c++) {
                        String v = data != null && c < data.size() ? data.get(c) : "";
                        Cell cell = row.createCell(c);
                        Double num = parseNum(v);
                        if (num != null) {
                            // 数字写成数值型，用户才能直接求和/排序；
                            // 写成文本会让 Excel 报「以文本形式存储的数字」且公式全失效。
                            cell.setCellValue(num);
                            cell.setCellStyle(numStyle);
                        } else {
                            cell.setCellValue(safe(v));
                            cell.setCellStyle(bodyStyle);
                        }
                    }
                }

                // 列宽：按内容长度自适应（中文按 2 字符宽度估），限制在 6~26
                for (int c = 0; c < cols; c++) {
                    int width = 8;
                    if (headers != null && c < headers.size()) {
                        width = Math.max(width, visualWidth(headers.get(c)));
                    }
                    for (List<String> data : st.getRows()) {
                        if (data != null && c < data.size()) {
                            width = Math.max(width, visualWidth(data.get(c)));
                        }
                    }
                    sheet.setColumnWidth(c, Math.min(26, Math.max(6, width + 2)) * 256);
                }

                // 冻结表头：段表动辄 20+ 行，滚下去看不见列名会读错列
                sheet.createFreezePane(0, 2);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    /* ============================================================
     *  样式
     * ============================================================ */

    private CellStyle titleStyle(XSSFWorkbook wb) {
        CellStyle s = wb.createCellStyle();
        Font f = wb.createFont();
        f.setBold(true);
        f.setFontHeightInPoints((short) 13);
        f.setFontName("微软雅黑");
        s.setFont(f);
        s.setAlignment(HorizontalAlignment.CENTER);
        s.setVerticalAlignment(VerticalAlignment.CENTER);
        return s;
    }

    private CellStyle headStyle(XSSFWorkbook wb) {
        CellStyle s = wb.createCellStyle();
        Font f = wb.createFont();
        f.setBold(true);
        f.setFontHeightInPoints((short) 10);
        f.setFontName("微软雅黑");
        s.setFont(f);
        s.setAlignment(HorizontalAlignment.CENTER);
        s.setVerticalAlignment(VerticalAlignment.CENTER);
        s.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        s.setBorderTop(BorderStyle.THIN);
        s.setBorderBottom(BorderStyle.THIN);
        s.setBorderLeft(BorderStyle.THIN);
        s.setBorderRight(BorderStyle.THIN);
        return s;
    }

    private CellStyle bodyStyle(XSSFWorkbook wb) {
        CellStyle s = wb.createCellStyle();
        Font f = wb.createFont();
        f.setFontHeightInPoints((short) 10);
        f.setFontName("微软雅黑");
        s.setFont(f);
        s.setAlignment(HorizontalAlignment.CENTER);
        s.setVerticalAlignment(VerticalAlignment.CENTER);
        s.setBorderTop(BorderStyle.THIN);
        s.setBorderBottom(BorderStyle.THIN);
        s.setBorderLeft(BorderStyle.THIN);
        s.setBorderRight(BorderStyle.THIN);
        return s;
    }

    private CellStyle numStyle(XSSFWorkbook wb) {
        CellStyle s = bodyStyle(wb);
        s.setDataFormat(wb.createDataFormat().getFormat("0.###"));
        return s;
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    /**
     * sheet 名去重。
     *
     * <p>POI 对重名会直接抛 {@code IllegalArgumentException}，
     * 整份导出失败。源文档里可能出现两张都叫「第一段」的表（复制粘贴残留），
     * 所以必须自己保证唯一，不能指望上游。
     */
    private String uniqueSheetName(XSSFWorkbook wb, String base, int idx) {
        String name = blank(base) ? ("第" + idx + "段") : base;
        // Excel 硬限制 31 字符 + 禁用字符
        name = name.replaceAll("[:\\\\/?*\\[\\]]", "-");
        if (name.length() > 31) name = name.substring(0, 31);

        String candidate = name;
        int n = 2;
        while (wb.getSheet(candidate) != null) {
            String suffix = "(" + n + ")";
            String cut = name.length() + suffix.length() > 31
                    ? name.substring(0, 31 - suffix.length()) : name;
            candidate = cut + suffix;
            n++;
        }
        return candidate;
    }

    /** 视觉宽度估算：中文算 2 个字符宽 */
    private int visualWidth(String s) {
        if (blank(s)) return 0;
        int w = 0;
        for (char c : s.trim().toCharArray()) {
            w += c > 127 ? 2 : 1;
        }
        return w;
    }

    /** 纯数字（含小数、负数）才转数值；带单位的一律保留文本 */
    private Double parseNum(String v) {
        if (blank(v)) return null;
        String t = v.trim();
        if (!t.matches("-?[0-9]+(?:\\.[0-9]+)?")) return null;
        // 过长数字（如井号 13163001）按文本处理，转数值会变成科学计数法看不出来
        if (t.replace("-", "").replace(".", "").length() > 12) return null;
        try {
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String fmtDepth(double d) {
        return d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    private boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }
}
