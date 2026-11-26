package com.scyy.report.engine.service.pump;

import com.scyy.report.engine.model.pump.PumpTableRecord;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 把「泵注程序」结构化表（{@link PumpTableRecord}）导出成一段一个工作表的 xlsx。
 *
 * <p>数据源是用户在泵注功能页上传/填写并保存的那一版，<b>不是</b>工程设计文档。
 * 与 {@link PumpProgramExcelService}（从 docx 第六章解析）的区别就在这里：
 * 那个的输入是文档，这个的输入是库里已经存好的结构化数据。
 *
 * <p>两点必须注意：
 * <ol>
 *   <li><b>表头行不算明细</b>：{@code rows[0]} 往往是 {@code stageName="阶段"}、
 *       {@code note="备注"} 的表头占位行，直接导出会出现两行表头；</li>
 *   <li><b>引用段没有明细行</b>：{@code refStageNo != null} 的段在库里
 *       不存 COMM_WB_PUMP_ROW，导出时单独标出「引用第 N 段」，不能当空表。</li>
 * </ol>
 */
@Slf4j
@Service
public class PumpTableExcelService {

    /**
     * 明细列（与泵注功能页表格一致）。
     *
     * <p>⚠️ 字段语义以 {@code PumpTableRecord.Row} 为准，容易搞反：
     * {@code fluid}=<b>净液量</b>、{@code liquidVol}=<b>砂液量</b>（不是液量）、
     * {@code ratio}=砂比、{@code minutes}=时间。
     */
    private static final String[] HEADERS = {
            "序号", "阶段", "净液量(m³)", "砂比(%)", "排量(m³/min)",
            "砂液量(m³)", "时间(min)", "液体类型", "支撑剂"
    };

    /** 判定「表头占位行」的字样：这些值出现在 stageName 上，说明是列名不是数据 */
    private static final Set<String> HEADER_WORDS = new LinkedHashSet<>();

    static {
        HEADER_WORDS.add("阶段");
        HEADER_WORDS.add("序号");
        HEADER_WORDS.add("液体");
        HEADER_WORDS.add("液体类型");
    }

    /**
     * 导出一整版泵注表。
     *
     * @param record   库里读出的当前版本（null 或 0 段时抛异常，由调用方转成提示）
     * @param wellName 裸井名（不带「井」字），仅用于首行标题
     * @return xlsx 字节
     */
    public byte[] export(PumpTableRecord record, String wellName) throws Exception {
        if (record == null || record.getStages() == null || record.getStages().isEmpty()) {
            throw new IllegalArgumentException("本井还没有保存过泵注程序，请先进入泵注程序功能页填写或上传");
        }
        String bare = wellName == null ? "" : wellName.trim();

        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Styles st = new Styles(wb);
            Set<String> used = new LinkedHashSet<>();

            for (PumpTableRecord.Stage s : record.getStages()) {
                if (s == null) continue;
                XSSFSheet sh = wb.createSheet(uniqueSheetName(used, sheetBaseName(s, record, bare)));
                buildSheet(wb, sh, st, s, record, bare);
            }
            // 一个段都没写出来（全是 null）时留一张说明页，避免产出 0 个工作表的坏文件
            if (wb.getNumberOfSheets() == 0) {
                XSSFSheet sh = wb.createSheet("泵注程序");
                Row r = sh.createRow(0);
                r.createCell(0).setCellValue("本井泵注程序表没有可导出的段");
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            wb.write(bos);
            return bos.toByteArray();
        }
    }

    /* ============================================================
     *  sheet 构建
     * ============================================================ */

    private void buildSheet(XSSFWorkbook wb, XSSFSheet sh, Styles st,
                            PumpTableRecord.Stage s, PumpTableRecord record, String bare) {
        List<PumpTableRecord.Row> detail = detailRows(s);

        // 第 1 行：段标题（跨全宽合并）
        Row title = sh.createRow(0);
        title.setHeightInPoints(24f);
        Cell tc = title.createCell(0);
        tc.setCellValue(buildTitle(s, detail, bare));
        tc.setCellStyle(st.title);
        sh.addMergedRegion(new CellRangeAddress(0, 0, 0, HEADERS.length - 1));

        // 第 2 行：表头
        Row head = sh.createRow(1);
        head.setHeightInPoints(20f);
        for (int i = 0; i < HEADERS.length; i++) {
            Cell c = head.createCell(i);
            c.setCellValue(HEADERS[i]);
            c.setCellStyle(st.head);
        }

        // 第 3 行起：明细
        int r = 2;
        if (detail.isEmpty()) {
            Row row = sh.createRow(r);
            Cell c = row.createCell(0);
            c.setCellValue(s.getRefStageNo() != null
                    ? "本段引用第 " + s.getRefStageNo() + " 段泵注程序，无独立明细"
                    : "本段没有保存明细数据");
            c.setCellStyle(st.note);
            sh.addMergedRegion(new CellRangeAddress(r, r, 0, HEADERS.length - 1));
            r++;
        } else {
            int seq = 0;
            for (PumpTableRecord.Row pr : detail) {
                seq++;
                Row row = sh.createRow(r++);
                row.setHeightInPoints(18f);
                int ci = 0;
                putNum(row, ci++, (double) seq, st.num);
                putStr(row, ci++, pr.getStageName(), st.text);
                putNum(row, ci++, pr.getFluid(), st.num);       // 净液量
                putNum(row, ci++, pr.getRatio(), st.num);       // 砂比
                putNum(row, ci++, pr.getRate(), st.num);        // 排量
                putNum(row, ci++, pr.getLiquidVol(), st.num);   // 砂液量
                putNum(row, ci++, pr.getMinutes(), st.num);     // 时间
                putStr(row, ci++, pr.getNote(), st.text);       // 液体类型
                putStr(row, ci, pr.getProppant(), st.text);
            }
        }

        // 段参数脚注（总液量/总砂量/桥塞位置），放在明细下方空一行
        r++;
        r = footnote(sh, st, r, s, detail, bare);

        sh.createFreezePane(0, 2);
        for (int i = 0; i < HEADERS.length; i++) {
            sh.setColumnWidth(i, colWidth(i) * 256);
        }
        // 段参数脚注可能超出 HEADERS 宽度，补一句列宽
        if (r > 0 && sh.getRow(r - 1) != null) {
            sh.setColumnWidth(0, Math.max(sh.getColumnWidth(0) / 256, 16) * 256);
        }
    }

    private int footnote(XSSFSheet sh, Styles st, int r,
                         PumpTableRecord.Stage s, List<PumpTableRecord.Row> detail, String bare) {
        List<String> lines = new ArrayList<>();
        StringBuilder head = new StringBuilder();
        head.append("第 ").append(s.getStageNo()).append(" 段");
        if (s.getPlugDepth() != null) {
            head.append("　桥塞位置 ").append(fmt(s.getPlugDepth())).append(" m");
        }
        if (s.getStartDepth() != null && s.getEndDepth() != null) {
            head.append("　井段 ").append(fmt(s.getStartDepth())).append(" ~ ")
                    .append(fmt(s.getEndDepth())).append(" m");
        }
        lines.add(head.toString());

        if (s.getRefStageNo() != null) {
            lines.add("引用第 " + s.getRefStageNo() + " 段泵注程序（本段不单独存明细）");
        } else if (!detail.isEmpty()) {
            /*
             * 只累加可靠字段，砂量做估算：
             *   净液量 = Σ fluid
             *   砂液量 = Σ liquidVol（为空时用 fluid 顶上，否则一行砂液量为空会把总数拉小）
             *   砂量   ≈ Σ（砂液量 × 砂比/100 ÷ 1.58）—— 1.58 是砂液量→砂量的常用折算系数，
             *            仅作参考值写进脚注，不作为正式数据
             *   时间   = Σ minutes
             */
            double fluid = 0, slurry = 0, sand = 0, minutes = 0;
            for (PumpTableRecord.Row pr : detail) {
                double f = nz(pr.getFluid());
                double lv = nz(pr.getLiquidVol());
                fluid += f;
                slurry += (lv > 0 ? lv : f);
                minutes += nz(pr.getMinutes());
                if (pr.getRatio() != null && pr.getRatio() > 0) {
                    sand += (lv > 0 ? lv : f) * pr.getRatio() / 100.0 / 1.58;
                }
            }
            StringBuilder line = new StringBuilder("合计　");
            line.append("净液量 ").append(fmt(fluid)).append(" m³");
            if (slurry > 0) {
                line.append("　砂液量 ").append(fmt(slurry)).append(" m³");
            }
            if (sand > 0) {
                line.append("　砂量约 ").append(fmt(sand)).append(" t");
            }
            line.append("　时间 ").append(fmt(minutes)).append(" min");
            lines.add(line.toString());
        }
        // 井名已在第 1 行标题里，脚注不再重复

        for (String line : lines) {
            Row row = sh.createRow(r++);
            Cell c = row.createCell(0);
            c.setCellValue(line);
            c.setCellStyle(st.foot);
            sh.addMergedRegion(new CellRangeAddress(r - 1, r - 1, 0, HEADERS.length - 1));
        }
        return r;
    }

    /** 段标题：第N段（桥塞位置xxxm）泵注程序 */
    private String buildTitle(PumpTableRecord.Stage s, List<PumpTableRecord.Row> detail, String bare) {
        StringBuilder sb = new StringBuilder();
        sb.append("第 ").append(s.getStageNo()).append(" 段");
        if (s.getPlugDepth() != null) {
            sb.append("（桥塞位置").append(fmt(s.getPlugDepth())).append("m）");
        }
        if (s.getRefStageNo() != null) {
            sb.append(" 引用第 ").append(s.getRefStageNo()).append(" 段");
        }
        sb.append("　施工泵注程序");
        if (!bare.isEmpty()) {
            sb.append("　—　").append(bare).append("井");
        }
        if (detail.isEmpty() && s.getRefStageNo() == null) {
            sb.append("　（无明细数据）");
        }
        return sb.toString();
    }

    /**
     * 取出真正的明细行，剔除表头占位行。
     *
     * <p>库里 {@code rows[0]} 常常是 {@code stageName="阶段" / note="备注" / proppant="支撑剂"}
     * 这一行列名，它是前端表格的表头落到数据里的产物，不是一条泵注记录。
     */
    private List<PumpTableRecord.Row> detailRows(PumpTableRecord.Stage s) {
        List<PumpTableRecord.Row> out = new ArrayList<>();
        if (s.getRows() == null) return out;
        for (PumpTableRecord.Row r : s.getRows()) {
            if (r == null) continue;
            if (isHeaderRow(r)) continue;
            out.add(r);
        }
        return out;
    }

    private boolean isHeaderRow(PumpTableRecord.Row r) {
        String name = r.getStageName() == null ? "" : r.getStageName().trim();
        if (!HEADER_WORDS.contains(name)) return false;
        /*
         * 双重确认：表头行不该有任何施工量。
         * ⚠️ 不能只判 null —— 实测库里的表头行是 liquidVol=0.0 / minutes=0.0 这种零值，
         *    只判 null 会漏掉它，导出的第 1 段会多出第二行表头。
         */
        return zero(r.getFluid()) && zero(r.getRatio())
                && zero(r.getRate()) && zero(r.getLiquidVol()) && zero(r.getMinutes());
    }

    private static boolean zero(Double d) {
        return d == null || Math.abs(d) < 1e-9;
    }

    private String sheetBaseName(PumpTableRecord.Stage s, PumpTableRecord record, String bare) {
        StringBuilder sb = new StringBuilder();
        sb.append("第").append(s.getStageNo()).append("段");
        if (s.getPlugDepth() != null) {
            sb.append("-").append(fmt(s.getPlugDepth()));
        }
        return sb.toString();
    }

    /** Excel 工作表名：≤31 字符、不能含 []:*?/\，且同簿内不可重名 */
    private String uniqueSheetName(Set<String> used, String base) {
        String clean = base.replaceAll("[\\[\\]:*?/\\\\]", "_");
        if (clean.length() > 31) clean = clean.substring(0, 31);
        String name = clean;
        int i = 2;
        while (used.contains(name)) {
            String suffix = "(" + i++ + ")";
            name = (clean.length() + suffix.length() > 31
                    ? clean.substring(0, 31 - suffix.length())
                    : clean) + suffix;
        }
        used.add(name);
        return name;
    }

    private int colWidth(int idx) {
        switch (idx) {
            case 0: return 6;
            case 1: return 16;
            case 2: return 14;
            case 3: return 10;
            case 4: return 14;
            case 5: return 12;
            case 6: return 11;
            case 7: return 20;
            default: return 14;
        }
    }

    /* ============================================================
     *  小工具
     * ============================================================ */

    private void putNum(Row row, int ci, Double v, CellStyle style) {
        Cell c = row.createCell(ci);
        if (v == null) {
            // POI 3.17 没有 Cell#setBlank()，写空串保持单元格存在且带边框
            c.setCellValue("");
        } else {
            c.setCellValue(v);
        }
        c.setCellStyle(style);
    }

    private void putStr(Row row, int ci, String v, CellStyle style) {
        Cell c = row.createCell(ci);
        c.setCellValue(v == null ? "" : v);
        c.setCellStyle(style);
    }

    private static double nz(Double d) {
        return d == null ? 0d : d;
    }

    /** 整数去掉 .0，其余保留至多 2 位小数 */
    static String fmt(Double d) {
        if (d == null) return "";
        if (Math.abs(d - Math.rint(d)) < 1e-9) {
            return String.valueOf((long) Math.rint(d));
        }
        return String.valueOf(Math.round(d * 100) / 100.0);
    }

    /** 样式集合（独立持有，避免每次取样式重建） */
    private static class Styles {
        final XSSFCellStyle title;
        final XSSFCellStyle head;
        final XSSFCellStyle text;
        final XSSFCellStyle num;
        final XSSFCellStyle note;
        final XSSFCellStyle foot;

        Styles(XSSFWorkbook wb) {
            title = wb.createCellStyle();
            XSSFFont tf = wb.createFont();
            tf.setBold(true);
            tf.setFontHeightInPoints((short) 12);
            title.setFont(tf);
            title.setAlignment(HorizontalAlignment.CENTER);
            title.setVerticalAlignment(VerticalAlignment.CENTER);

            head = cell(wb);
            XSSFFont hf = wb.createFont();
            hf.setBold(true);
            head.setFont(hf);
            head.setAlignment(HorizontalAlignment.CENTER);
            head.setVerticalAlignment(VerticalAlignment.CENTER);

            text = cell(wb);
            text.setAlignment(HorizontalAlignment.LEFT);

            num = cell(wb);
            num.setAlignment(HorizontalAlignment.CENTER);

            note = cell(wb);
            note.setAlignment(HorizontalAlignment.LEFT);

            foot = wb.createCellStyle();
            XSSFFont ff = wb.createFont();
            ff.setItalic(true);
            ff.setFontHeightInPoints((short) 10);
            foot.setFont(ff);
            foot.setAlignment(HorizontalAlignment.LEFT);
        }

        private static XSSFCellStyle cell(XSSFWorkbook wb) {
            XSSFCellStyle s = wb.createCellStyle();
            s.setBorderTop(BorderStyle.THIN);
            s.setBorderBottom(BorderStyle.THIN);
            s.setBorderLeft(BorderStyle.THIN);
            s.setBorderRight(BorderStyle.THIN);
            s.setVerticalAlignment(VerticalAlignment.CENTER);
            return s;
        }
    }
}
