package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.model.perforation.CasingCollar;
import com.scyy.report.engine.model.perforation.ClusterCurveData;
import com.scyy.report.engine.model.perforation.CurvePoint;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 曲线数据文件解析器。
 *
 * <p>支持 xlsx、xls（Excel 工作簿）、docx（Word 表格）、csv、txt 五种格式，
 * 自动识别列名并提取：
 * <ul>
 *   <li>MD / 深度 → md</li>
 *   <li>MSE / 机械比能 / 比能 → mseCurve</li>
 *   <li>全烃 / C1 / total hydrocarbon → totalHydrocarbon</li>
 *   <li>伽马 / GR / gamma → gammaCurve</li>
 *   <li>纯数字列（无字母标签）→ casingCollarDepths</li>
 * </ul>
 *
 * <p>所有文件流均在 try-with-resources 中自动关闭。
 */
@Slf4j
@Service
public class CurveDataParser {

    /**
     * 解析上传文件，提取全部曲线与套管接箍数据。
     *
     * @param inputStream 文件输入流（xlsx 或 docx）
     * @param fileName    原始文件名，用于判定格式（.xlsx/.docx）
     * @return {@link ClusterCurveData}，包含解析出的全部曲线点与接箍深度
     */
    public ClusterCurveData parse(InputStream inputStream, String fileName) {
        if (fileName == null || inputStream == null) {
            throw new IllegalArgumentException("文件流与文件名均不可为空");
        }
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".xlsx")) {
            return parseXlsx(inputStream);
        } else if (lower.endsWith(".xls")) {
            return parseXls(inputStream);
        } else if (lower.endsWith(".docx")) {
            return parseDocx(inputStream);
        } else if (lower.endsWith(".doc")) {
            return parseDoc(inputStream);
        } else if (lower.endsWith(".csv")) {
            return parseCsv(inputStream);
        } else if (lower.endsWith(".txt")) {
            return parseTxt(inputStream);
        } else {
            throw new IllegalArgumentException("不支持的文件格式：" + fileName + "，仅支持 .xlsx .xls .docx .doc .csv .txt");
        }
    }

    /* ============================================================
     *  xlsx 解析
     * ============================================================ */

    private ClusterCurveData parseXlsx(InputStream in) {
        try (Workbook wb = new XSSFWorkbook(in)) {
            Sheet sheet = wb.getSheetAt(0);
            return parseSheet(sheet);
        } catch (Exception e) {
            log.error("xlsx 解析失败", e);
            throw new IllegalArgumentException("xlsx 解析失败：" + e.getMessage(), e);
        }
    }

    /* ============================================================
     *  xls 解析（Excel 97-2003）
     * ============================================================ */

    private ClusterCurveData parseXls(InputStream in) {
        try (Workbook wb = new HSSFWorkbook(in)) {
            Sheet sheet = wb.getSheetAt(0);
            return parseSheet(sheet);
        } catch (Exception e) {
            log.error("xls 解析失败", e);
            throw new IllegalArgumentException("xls 解析失败：" + e.getMessage(), e);
        }
    }

    /* ============================================================
     *  CSV 解析（GBK/UTF-8 自动识别）
     * ============================================================ */

    private ClusterCurveData parseCsv(InputStream in) {
        try {
            byte[] raw = in.readAllBytes();
            String content = detectAndDecode(raw);
            String[] lines = content.split("\r?\n");
            if (lines.length < 2) {
                throw new IllegalArgumentException("CSV 文件内容不足，无法解析");
            }
            // 按逗号分列，支持引号包裹的字段
            String[] headers = splitCsvLine(lines[0].trim());
            int[] mapping = mapCsvColumns(headers);

            ClusterCurveData data = new ClusterCurveData();
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                String[] cols = splitCsvLine(line);
                if (cols.length == 0) continue;

                Double md = resolveMd(getCsvNumeric(cols, mapping[0]), getCsvNumeric(cols, mapping[4]));
                if (md == null || md < 0) continue;

                Double mse = getCsvNumeric(cols, mapping[1]);
                if (mse != null) data.getMseCurve().add(new CurvePoint(md, mse));
                Double hc = getCsvNumeric(cols, mapping[2]);
                if (hc != null) data.getTotalHydrocarbon().add(new CurvePoint(md, hc));
                Double gr = getCsvNumeric(cols, mapping[3]);
                if (gr != null) data.getGammaCurve().add(new CurvePoint(md, gr));
                Double collar = getCsvNumeric(cols, mapping[4]);
                if (collar != null) data.addCollar(collar);
                Double ac = getCsvNumeric(cols, mapping[5]);
                if (ac != null) data.getAcCurve().add(new CurvePoint(md, ac));
                // 钻井参数曲线（同文件的其他列）
                addDrillingCurves(data, md, mapping, i2 -> getCsvNumeric(cols, i2));
            }

            log.info("csv 解析完成：MSE={}, pressureMse={}, 地层应力={}, 钻速={}, 钻压={}, 转速={}, 全烃={}, 伽马={}, AC={}, 接箍={}",
                    data.getMseCurve().size(), data.getPressureMseCurve().size(), data.getStressCurve().size(),
                    data.getRopCurve().size(), data.getWobCurve().size(), data.getRpmCurve().size(),
                    data.getTotalHydrocarbon().size(), data.getGammaCurve().size(),
                    data.getAcCurve().size(), data.getCasingCollarDepths().size());
            return data;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("csv 解析失败", e);
            throw new IllegalArgumentException("csv 解析失败：" + e.getMessage(), e);
        }
    }

    /**
     * GBK/UTF-8 自动识别（参考 DocumentTableService 逻辑）。
     */
    private String detectAndDecode(byte[] raw) throws java.io.IOException {
        if (raw.length >= 3
                && (raw[0] & 0xFF) == 0xEF
                && (raw[1] & 0xFF) == 0xBB
                && (raw[2] & 0xFF) == 0xBF) {
            return new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        }
        if (raw.length >= 2
                && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
            return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
        }
        String utf8 = new String(raw, StandardCharsets.UTF_8);
        if (utf8.contains("\ufffd")) {
            return new String(raw, Charset.forName("GBK"));
        }
        return utf8;
    }

    /**
     * CSV 分列：处理引号包裹的字段和双引号转义。
     */
    private String[] splitCsvLine(String line) {
        List<String> out = new ArrayList<>();
        boolean inQuote = false;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (inQuote && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    sb.append('"');
                    i++;
                } else {
                    inQuote = !inQuote;
                }
            } else if (ch == ',' && !inQuote) {
                out.add(sb.toString().trim());
                sb.setLength(0);
            } else {
                sb.append(ch);
            }
        }
        out.add(sb.toString().trim());
        return out.toArray(new String[0]);
    }

    /**
     * 列映射：[0]MD [1]MSE [2]全烃 [3]伽马 [4]接箍 [5]AC
     *          [6]pressure_mse [7]地层应力 [8]钻速 [9]钻压 [10]转速 [11]井斜
     *
     * <p>⚠️ 判断顺序有讲究：
     * <ul>
     *   <li>pressure_mse 必须在 MSE 之前 —— "pressure_mse" 含 "mse"；</li>
     *   <li>钻速 必须在 转速 之前 —— 两者都含 "速"，isRopColumn 内部靠 "转" 排除转速；</li>
     *   <li>MD 放最后兜底 —— 避免「入口密度」之类被宽松规则误判成深度列。</li>
     * </ul>
     */
    private int[] mapCsvColumns(String[] headers) {
        int[] out = {-1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1};
        for (int i = 0; i < headers.length; i++) {
            String norm = normalize(headers[i]);
            if (norm.isEmpty()) continue;
            if (out[6] < 0 && isPressureMseColumn(norm)) out[6] = i;
            else if (out[1] < 0 && isMseColumn(norm)) out[1] = i;
            else if (out[7] < 0 && isStressColumn(norm)) out[7] = i;
            else if (out[8] < 0 && isRopColumn(norm)) out[8] = i;
            else if (out[9] < 0 && isWobColumn(norm)) out[9] = i;
            else if (out[10] < 0 && isRpmColumn(norm)) out[10] = i;
            else if (out[11] < 0 && isInclinationColumn(norm)) out[11] = i;
            else if (out[2] < 0 && isHydrocarbonColumn(norm)) out[2] = i;
            else if (out[3] < 0 && isGammaColumn(norm)) out[3] = i;
            else if (out[5] < 0 && isAcColumn(norm)) out[5] = i;
            else if (out[4] < 0 && isCollarColumn(norm)) out[4] = i;
            else if (out[0] < 0 && isMdColumn(norm)) out[0] = i;
        }
        return out;
    }

    private Double getCsvNumeric(String[] cols, int idx) {
        if (idx < 0 || idx >= cols.length) return null;
        return parseNumber(cols[idx]);
    }

    /** 按列下标取数值的函数式接口，供三种解析器复用 {@link #addDrillingCurves} */
    @FunctionalInterface
    private interface CellReader {
        Double read(int colIndex);
    }

    /**
     * 把「钻井参数曲线」的 6 个列写进 {@link ClusterCurveData}。
     *
     * <p>这 6 列来自同一份「机械比能数据表」，解析器在 csv/txt/xlsx/docx 四个分支里
     * 都要走一遍，所以抽出来统一处理，避免四处复制粘贴导致漏列。
     *
     * @param data    目标容器
     * @param md      当前行的井深
     * @param mapping 列映射（长度须 ≥ 12）
     * @param reader  按列下标取值的函数
     */
    private void addDrillingCurves(ClusterCurveData data, double md, int[] mapping, CellReader reader) {
        if (mapping == null || mapping.length < 12) return;
        Double v;
        if (mapping[6] >= 0 && (v = reader.read(mapping[6])) != null) {
            data.getPressureMseCurve().add(new CurvePoint(md, v));
        }
        if (mapping[7] >= 0 && (v = reader.read(mapping[7])) != null) {
            data.getStressCurve().add(new CurvePoint(md, v));
        }
        if (mapping[8] >= 0 && (v = reader.read(mapping[8])) != null) {
            data.getRopCurve().add(new CurvePoint(md, v));
        }
        if (mapping[9] >= 0 && (v = reader.read(mapping[9])) != null) {
            data.getWobCurve().add(new CurvePoint(md, v));
        }
        if (mapping[10] >= 0 && (v = reader.read(mapping[10])) != null) {
            data.getRpmCurve().add(new CurvePoint(md, v));
        }
        if (mapping[11] >= 0 && (v = reader.read(mapping[11])) != null) {
            data.getInclinationCurve().add(new CurvePoint(md, v));
        }
    }

    /* ============================================================
     *  TXT 解析（Tab 或多空格分隔）
     * ============================================================ */

    private ClusterCurveData parseTxt(InputStream in) {
        try {
            byte[] raw = in.readAllBytes();
            String content = detectAndDecode(raw);
            String[] lines = content.split("\r?\n");

            if (lines.length < 2) {
                throw new IllegalArgumentException("TXT 文件内容不足，无法解析");
            }
            // 尝试 Tab 分隔；若无 Tab 则用连续空格替换为单空格后分列
            String headerLine = lines[0].trim();
            String[] headers;
            if (headerLine.contains("\t")) {
                headers = headerLine.split("\t", -1);
            } else {
                headers = headerLine.replaceAll(" {2,}", "\t").split("\t", -1);
            }

            int[] mapping = mapCsvColumns(headers);

            ClusterCurveData data = new ClusterCurveData();
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                String[] cols;
                if (line.contains("\t")) {
                    cols = line.split("\t", -1);
                } else {
                    cols = line.replaceAll(" {2,}", "\t").split("\t", -1);
                }
                if (cols.length == 0) continue;

                Double md = resolveMd(getCsvNumeric(cols, mapping[0]), getCsvNumeric(cols, mapping[4]));
                if (md == null || md < 0) continue;

                Double mse = getCsvNumeric(cols, mapping[1]);
                if (mse != null) data.getMseCurve().add(new CurvePoint(md, mse));
                Double hc = getCsvNumeric(cols, mapping[2]);
                if (hc != null) data.getTotalHydrocarbon().add(new CurvePoint(md, hc));
                Double gr = getCsvNumeric(cols, mapping[3]);
                if (gr != null) data.getGammaCurve().add(new CurvePoint(md, gr));
                Double collar = getCsvNumeric(cols, mapping[4]);
                if (collar != null) data.addCollar(collar);
                Double ac = getCsvNumeric(cols, mapping[5]);
                if (ac != null) data.getAcCurve().add(new CurvePoint(md, ac));
                addDrillingCurves(data, md, mapping, ci -> getCsvNumeric(cols, ci));
            }

            log.info("txt 解析完成：MSE={}, pressureMse={}, 地层应力={}, 钻速={}, 钻压={}, 转速={}, 全烃={}, 伽马={}, AC={}, 接箍={}",
                    data.getMseCurve().size(), data.getPressureMseCurve().size(), data.getStressCurve().size(),
                    data.getRopCurve().size(), data.getWobCurve().size(), data.getRpmCurve().size(),
                    data.getTotalHydrocarbon().size(), data.getGammaCurve().size(),
                    data.getAcCurve().size(), data.getCasingCollarDepths().size());
            return data;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("txt 解析失败", e);
            throw new IllegalArgumentException("txt 解析失败：" + e.getMessage(), e);
        }
    }

    private ClusterCurveData parseSheet(Sheet sheet) {
        ClusterCurveData data = new ClusterCurveData();
        if (sheet == null || sheet.getPhysicalNumberOfRows() == 0) {
            return data;
        }

        Row headerRow = sheet.getRow(sheet.getFirstRowNum());
        if (headerRow == null) {
            return data;
        }

        int[] mapping = mapColumns(headerRow);
        int mdCol = mapping[0];
        int mseCol = mapping[1];
        int hcCol = mapping[2];
        int grCol = mapping[3];
        int collarCol = mapping[4];
        int acCol = mapping[5];

        for (int i = sheet.getFirstRowNum() + 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row == null) continue;

            Double md = resolveMd(getNumericCell(row, mdCol), getNumericCell(row, collarCol));
            if (md == null || md < 0) continue;

            if (mseCol >= 0) {
                Double v = getNumericCell(row, mseCol);
                if (v != null) data.getMseCurve().add(new CurvePoint(md, v));
            }
            if (hcCol >= 0) {
                Double v = getNumericCell(row, hcCol);
                if (v != null) data.getTotalHydrocarbon().add(new CurvePoint(md, v));
            }
            if (grCol >= 0) {
                Double v = getNumericCell(row, grCol);
                if (v != null) data.getGammaCurve().add(new CurvePoint(md, v));
            }
            if (collarCol >= 0) {
                Double v = getNumericCell(row, collarCol);
                if (v != null) data.addCollar(v);
            }
            if (acCol >= 0) {
                Double v = getNumericCell(row, acCol);
                if (v != null) data.getAcCurve().add(new CurvePoint(md, v));
            }
            final Row curRow = row;
            addDrillingCurves(data, md, mapping, ci -> getNumericCell(curRow, ci));
        }

        log.info("xlsx 解析完成：MSE={}, pressureMse={}, 地层应力={}, 钻速={}, 钻压={}, 转速={}, 全烃={}, 伽马={}, AC={}, 接箍={}",
                data.getMseCurve().size(), data.getPressureMseCurve().size(), data.getStressCurve().size(),
                data.getRopCurve().size(), data.getWobCurve().size(), data.getRpmCurve().size(),
                data.getTotalHydrocarbon().size(), data.getGammaCurve().size(),
                data.getAcCurve().size(), data.getCasingCollarDepths().size());
        return data;
    }

    /* ============================================================
     *  doc 解析（Word 97-2003，HWPF）
     * ============================================================ */

    private ClusterCurveData parseDoc(InputStream in) {
        try (org.apache.poi.hwpf.HWPFDocument doc = new org.apache.poi.hwpf.HWPFDocument(in)) {
            org.apache.poi.hwpf.usermodel.Range range = doc.getRange();
            List<org.apache.poi.hwpf.usermodel.Table> tables = new ArrayList<>();

            // ⚠️ 性能关键：不要写成 for (i < numParagraphs) { if (p.isInTable()) getTable(p) }。
            //  ① POI 的 Table 没有重写 equals，`tables.contains(t)` 恒为 false，
            //    每遇到一个「表格内段落」就把同一个表重复加一次，列表涨到段落量级，
            //    contains 退化成 O(n²)；
            //  ② range.getTable(p) 每次都要在 TableStarts 里二分 + 新建 Table 对象。
            //  实测 1MB 的 .doc（套管数据表）会在这里跑几十秒以上，SSE 线程挂死、
            //  前端永远停在「解析辅助曲线文件 progress:30」。
            // 正确做法：以表格起始偏移量去重，并一次跳过整张表的所有段落 → O(n + k)。
            java.util.Set<Integer> seenTableStarts = new java.util.HashSet<>();
            int i = 0;
            int paragraphCount = range.numParagraphs();
            while (i < paragraphCount) {
                org.apache.poi.hwpf.usermodel.Paragraph p = range.getParagraph(i);
                if (p.isInTable()) {
                    org.apache.poi.hwpf.usermodel.Table t = range.getTable(p);
                    if (t != null) {
                        if (seenTableStarts.add(t.getStartOffset())) {
                            tables.add(t);
                        }
                        // 整张表直接跳过，避免逐段落重复解析
                        int n = t.numParagraphs();
                        if (n > 0) {
                            i += n;
                            continue;
                        }
                    }
                }
                i++;
            }

            // 兜底：若按段落跳表一个都没拿到（极少数畸形文档），退回逐段落扫描，
            // 但用起始偏移去重，保证不会退化成 O(n²)。
            if (tables.isEmpty() && paragraphCount > 0) {
                for (int k = 0; k < paragraphCount; k++) {
                    org.apache.poi.hwpf.usermodel.Paragraph p = range.getParagraph(k);
                    if (p.isInTable()) {
                        org.apache.poi.hwpf.usermodel.Table t = range.getTable(p);
                        if (t != null && seenTableStarts.add(t.getStartOffset())) {
                            tables.add(t);
                        }
                    }
                }
            }

            if (tables.isEmpty()) {
                throw new IllegalArgumentException("doc 中未找到任何表格");
            }
            log.info("doc 解析：共找到 {} 张表格，段落总数 {}", tables.size(), paragraphCount);

            /*
             * ⚠️ 必须合并**所有**表格，不能「第一张有数据就 return」。
             *
             * 原因：套管数据表（.doc）在 Word 里被拆成了 8 张连续表格
             * （每张 37~38 行，对应分页）。旧写法遇到第 0 张表（表层套管，
             * 下深 94.69 → 递减）就命中 return，后面 7 张（油层套管，下深
             * 2865.62 → 递减到 308）全部丢掉 —— 接箍只剩 36 个，
             * 而实际有约 290 个，覆盖的井段完全不够用。
             *
             * 这个错误不会报任何异常：接箍列有值（只是少 87%），
             * 避让逻辑照样跑，只是绝大部分候选点「附近没有接箍」，
             * 于是输出看起来「没避让」——极易误判成避让算法没生效。
             */
            ClusterCurveData merged = null;
            int usedTables = 0;
            for (org.apache.poi.hwpf.usermodel.Table table : tables) {
                ClusterCurveData part = parseHwpfTable(table);
                if (!hasAnyCurve(part)) continue;
                usedTables++;
                if (merged == null) {
                    merged = part;
                } else {
                    mergeCurveData(merged, part);
                }
            }
            if (merged == null) {
                // 一张有数据的都没有：沿用旧行为返回首表（可能是空表），让上层给提示
                return parseHwpfTable(tables.get(0));
            }
            if (usedTables > 1) {
                log.info("doc 多表合并：{} 张表有数据，合并后 接箍={} 条，MSE={} 条",
                        usedTables, merged.getCasingCollarDepths().size(), merged.getMseCurve().size());
            }
            return merged;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("doc 解析失败", e);
            throw new IllegalArgumentException("doc 解析失败（建议另存为 .docx 后重试）：" + e.getMessage(), e);
        }
    }

    /**
     * 判断一份解析结果里是否读到了任何数据。
     *
     * <p>用于「多表合并」时跳过表头没识别出来的空表。
     */
    private boolean hasAnyCurve(ClusterCurveData d) {
        return d != null && (!d.getMseCurve().isEmpty()
                || !d.getTotalHydrocarbon().isEmpty()
                || !d.getGammaCurve().isEmpty()
                || !d.getAcCurve().isEmpty()
                || !d.getCasingCollarDepths().isEmpty()
                || !d.getPressureMseCurve().isEmpty());
    }

    /**
     * 把 {@code part} 的曲线与接箍追加到 {@code merged} 里。
     *
     * <p>用于「一份文档被 Word 拆成多张表格」的场景（套管数据表就是 8 张）。
     * 各曲线按键追加，接箍走 {@link ClusterCurveData#addCollar(double)} 保证
     * 权威集合与派生视图同步。
     */
    private void mergeCurveData(ClusterCurveData merged, ClusterCurveData part) {
        if (merged == null || part == null) return;
        merged.getMseCurve().addAll(part.getMseCurve());
        merged.getTotalHydrocarbon().addAll(part.getTotalHydrocarbon());
        merged.getGammaCurve().addAll(part.getGammaCurve());
        merged.getAcCurve().addAll(part.getAcCurve());
        merged.getPressureMseCurve().addAll(part.getPressureMseCurve());
        merged.getStressCurve().addAll(part.getStressCurve());
        merged.getRopCurve().addAll(part.getRopCurve());
        merged.getWobCurve().addAll(part.getWobCurve());
        merged.getRpmCurve().addAll(part.getRpmCurve());
        merged.getInclinationCurve().addAll(part.getInclinationCurve());
        for (CasingCollar c : part.getCasingCollars()) {
            merged.addCollar(c);
        }
    }

    /**
     * 解析 HWPF 表格：首行为表头，按列名识别各曲线。
     */
    private ClusterCurveData parseHwpfTable(org.apache.poi.hwpf.usermodel.Table table) {
        ClusterCurveData data = new ClusterCurveData();
        if (table == null) return data;

        int rowCount = table.numRows();
        if (rowCount < 2) return data;

        // 表头
        List<String> headers = new ArrayList<>();
        int cols = table.getRow(0).numCells();
        for (int c = 0; c < cols; c++) {
            headers.add(table.getRow(0).getCell(c).text());
        }
        int[] mapping = mapCsvColumns(headers.toArray(new String[0]));
        int mdCol = mapping[0];
        int mseCol = mapping[1];
        int hcCol = mapping[2];
        int grCol = mapping[3];
        int collarCol = mapping[4];
        int acCol = mapping[5];

        for (int r = 1; r < rowCount; r++) {
            org.apache.poi.hwpf.usermodel.TableRow row = table.getRow(r);
            int cellCount = row.numCells();
            if (cellCount == 0) continue;

            /*
             * ⚠️ MD 缺失时不能直接跳过整行（详见 {@link #resolveMd}）。
             *
             * 套管数据表（如「安13-7-3平3井套管数据表.doc」）根本没有「深度」列，
             * 表头只有：序号 | 尺寸 | 产地 | 钢级 | 壁厚 | 单根长 | 累长 | 下深 | 备注。
             * 它的「下深」既是接箍位置、也是该行的深度。旧写法
             *   Double md = cellNumeric(row, mdCol, ...); if (md == null) continue;
             * 在 mdCol = -1 时把所有行全丢掉 → 接箍一条都读不出来（日志「接箍=0」），
             * 而整条避让链路静默空转、页面不报错。
             */
            Double collar = cellNumeric(row, collarCol, cellCount);
            Double md = resolveMd(cellNumeric(row, mdCol, cellCount), collar);
            if (md == null || md < 0) continue;

            Double mse = cellNumeric(row, mseCol, cellCount);
            if (mse != null) data.getMseCurve().add(new CurvePoint(md, mse));
            Double hc = cellNumeric(row, hcCol, cellCount);
            if (hc != null) data.getTotalHydrocarbon().add(new CurvePoint(md, hc));
            Double gr = cellNumeric(row, grCol, cellCount);
            if (gr != null) data.getGammaCurve().add(new CurvePoint(md, gr));
            if (collar != null) data.addCollar(collar);
            Double ac = cellNumeric(row, acCol, cellCount);
            if (ac != null) data.getAcCurve().add(new CurvePoint(md, ac));
            final org.apache.poi.hwpf.usermodel.TableRow curRow = row;
            final int curCellCount = cellCount;
            addDrillingCurves(data, md, mapping, ci -> cellNumeric(curRow, ci, curCellCount));
        }

        log.info("doc 解析完成：MSE={}, pressureMse={}, 地层应力={}, 钻速={}, 钻压={}, 转速={}, 全烃={}, 伽马={}, AC={}, 接箍={}",
                data.getMseCurve().size(), data.getPressureMseCurve().size(), data.getStressCurve().size(),
                data.getRopCurve().size(), data.getWobCurve().size(), data.getRpmCurve().size(),
                data.getTotalHydrocarbon().size(), data.getGammaCurve().size(),
                data.getAcCurve().size(), data.getCasingCollarDepths().size());
        return data;
    }

    private Double cellNumeric(org.apache.poi.hwpf.usermodel.TableRow row, int col, int cellCount) {
        if (col < 0 || col >= cellCount) return null;
        return parseNumber(row.getCell(col).text());
    }

    /**
     * 决定本行使用的「深度」。
     *
     * <p>正常曲线表都有独立的「深度 / MD」列，直接用。
     *
     * <p>但<b>套管数据表没有深度列</b>（表头只有 序号|尺寸|产地|钢级|壁厚|单根长|累长|下深|备注），
     * 它的「下深」既是接箍位置也是本行深度。旧写法在 MD 为 null 时直接
     * {@code continue} 丢掉整行，结果接箍一条都读不出来 —— 日志只有「接箍=0」，
     * 页面不报错，整条接箍避让链路静默空转。这里在 MD 缺失时退回用接箍值。
     *
     * @param md     深度列读到的值，可为 null
     * @param collar 接箍列读到的值，可为 null
     * @return 本行深度；两者都没有时返回 null
     */
    private Double resolveMd(Double md, Double collar) {
        return md != null ? md : collar;
    }

    /* ============================================================
     *  docx 解析（Word 表格）
     * ============================================================ */

    private ClusterCurveData parseDocx(InputStream in) {
        try (XWPFDocument doc = new XWPFDocument(in)) {
            List<XWPFTable> tables = doc.getTables();
            if (tables.isEmpty()) {
                throw new IllegalArgumentException("docx 中未找到任何表格");
            }
            // 同 parseDoc：必须合并全部表格。套管数据表常被 Word 按页拆成多张表，
            // 「第一张有数据就 return」会丢掉后面所有套管记录（接箍严重不全）。
            ClusterCurveData merged = null;
            int usedTables = 0;
            for (XWPFTable table : tables) {
                ClusterCurveData part = parseWordTable(table);
                if (!hasAnyCurve(part)) continue;
                usedTables++;
                if (merged == null) {
                    merged = part;
                } else {
                    mergeCurveData(merged, part);
                }
            }
            if (merged == null) {
                return parseWordTable(tables.get(0));
            }
            if (usedTables > 1) {
                log.info("docx 多表合并：{} 张表有数据，合并后 接箍={} 条，MSE={} 条",
                        usedTables, merged.getCasingCollarDepths().size(), merged.getMseCurve().size());
            }
            return merged;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("docx 解析失败", e);
            throw new IllegalArgumentException("docx 解析失败：" + e.getMessage(), e);
        }
    }

    private ClusterCurveData parseWordTable(XWPFTable table) {
        ClusterCurveData data = new ClusterCurveData();
        if (table == null || table.getRows().isEmpty()) {
            return data;
        }

        List<XWPFTableRow> rows = table.getRows();
        List<XWPFTableCell> headerCells = rows.get(0).getTableCells();

        int[] mapping = mapWordColumns(headerCells);
        int mdCol = mapping[0];
        int mseCol = mapping[1];
        int hcCol = mapping[2];
        int grCol = mapping[3];
        int collarCol = mapping[4];
        int acCol = mapping[5];

        for (int i = 1; i < rows.size(); i++) {
            List<XWPFTableCell> cells = rows.get(i).getTableCells();
            if (cells.isEmpty()) continue;

            Double md = resolveMd(getWordNumericCell(cells, mdCol), getWordNumericCell(cells, collarCol));
            if (md == null || md < 0) continue;

            if (mseCol >= 0 && mseCol < cells.size()) {
                Double v = parseNumber(cells.get(mseCol).getText());
                if (v != null) data.getMseCurve().add(new CurvePoint(md, v));
            }
            if (hcCol >= 0 && hcCol < cells.size()) {
                Double v = parseNumber(cells.get(hcCol).getText());
                if (v != null) data.getTotalHydrocarbon().add(new CurvePoint(md, v));
            }
            if (grCol >= 0 && grCol < cells.size()) {
                Double v = parseNumber(cells.get(grCol).getText());
                if (v != null) data.getGammaCurve().add(new CurvePoint(md, v));
            }
            if (collarCol >= 0 && collarCol < cells.size()) {
                Double v = parseNumber(cells.get(collarCol).getText());
                if (v != null) data.addCollar(v);
            }
            if (acCol >= 0 && acCol < cells.size()) {
                Double v = parseNumber(cells.get(acCol).getText());
                if (v != null) data.getAcCurve().add(new CurvePoint(md, v));
            }
            final List<XWPFTableCell> curCells = cells;
            addDrillingCurves(data, md, mapping, ci -> (ci >= 0 && ci < curCells.size())
                    ? parseNumber(curCells.get(ci).getText()) : null);
        }

        log.info("docx 解析完成：MSE={}条, 全烃={}条, 伽马={}条, AC={}条, 接箍={}条",
                data.getMseCurve().size(), data.getTotalHydrocarbon().size(),
                data.getGammaCurve().size(), data.getAcCurve().size(), data.getCasingCollarDepths().size());
        return data;
    }

    /* ============================================================
     *  列名识别
     * ============================================================ */

    /** 统一列映射：xlsx 表头 → 列下标数组（12 项，见 {@link #mapCsvColumns}） */
    private int[] mapColumns(Row headerRow) {
        List<String> headers = new ArrayList<>();
        for (int i = headerRow.getFirstCellNum(); i < headerRow.getLastCellNum(); i++) {
            Cell cell = headerRow.getCell(i);
            String text = null;
            if (cell != null) {
                try {
                    text = cell.getStringCellValue();
                } catch (Exception ignore) {
                    // 表头单元格是数值时 getStringCellValue 会抛，当作空表头
                    text = null;
                }
            }
            headers.add(text == null ? "" : text);
        }
        int[] shifted = mapCsvColumns(headers.toArray(new String[0]));
        // mapCsvColumns 的下标是相对 headers 数组（从 0 开始），
        // 而 xlsx 的列下标从 getFirstCellNum() 起算，需要平移回去
        int base = headerRow.getFirstCellNum();
        if (base > 0) {
            for (int k = 0; k < shifted.length; k++) {
                if (shifted[k] >= 0) shifted[k] += base;
            }
        }
        return shifted;
    }

    /** 统一列映射：Word 表格表头 → 列下标数组 */
    private int[] mapWordColumns(List<XWPFTableCell> headerCells) {
        List<String> headers = new ArrayList<>();
        for (XWPFTableCell c : headerCells) {
            headers.add(c == null ? "" : c.getText());
        }
        return mapCsvColumns(headers.toArray(new String[0]));
    }

    private boolean isMdColumn(String norm) {
        // ⚠️ 不能只用 contains("md")：
        //   「pressure_mse」下划线归一化后可能含 "md"？实际不会，但
        //   「入口密度」拼音/英文 "md" 缩写、以及 "md" 出现在其他列名里都会误抢。
        //   这里要求「整列名就是深度相关词」或明确以 md 开头/结尾才是 MD。
        if (norm.contains("深度") || norm.contains("井深") || norm.contains("测深")) return true;
        if (norm.equals("md") || norm.equals("md(m)") || norm.equals("measureddepth")) return true;
        if (norm.startsWith("md(") || norm.startsWith("井深(")) return true;
        return false;
    }

    private boolean isMseColumn(String norm) {
        return norm.contains("mse") || norm.contains("机械比能") || norm.contains("比能");
    }

    /**
     * pressure_mse 列。
     *
     * <p>⚠️ 必须**先于** {@link #isMseColumn} 判断，因为 "pressure_mse" 里也含 "mse"，
     * 否则 pressure_mse 会被当成 MSE 抢走，真正的 MSE 列反而拿不到。
     */
    private boolean isPressureMseColumn(String norm) {
        return norm.contains("pressure_mse") || norm.contains("pressuremse")
                || (norm.contains("压力") && norm.contains("mse"))
                || norm.contains("压力型mse");
    }

    /** 地层应力：注意与「入口密度」「井斜」区分 */
    private boolean isStressColumn(String norm) {
        return norm.contains("地层应力") || norm.contains("地应力")
                || norm.contains("应力") || norm.equals("stress");
    }

    /** 钻速 ROP：排除「转速」（含"速"字的还有钻速/转速，靠"转"排除） */
    private boolean isRopColumn(String norm) {
        if (norm.contains("转速") || norm.contains("rpm")) return false;
        return norm.contains("钻速") || norm.contains("机械钻速") || norm.contains("rop")
                || norm.equals("penetrationrate");
    }

    /** 钻压 WOB */
    private boolean isWobColumn(String norm) {
        return norm.contains("钻压") || norm.contains("wob") || norm.contains("weightonbit");
    }

    /** 转速 RPM */
    private boolean isRpmColumn(String norm) {
        return norm.contains("转速") || norm.contains("rpm") || norm.contains("rotaryspeed");
    }

    /** 井斜（仅解析备用，默认不画） */
    private boolean isInclinationColumn(String norm) {
        return norm.contains("井斜") || norm.contains("inclination") || norm.contains("deviation");
    }

    private boolean isHydrocarbonColumn(String norm) {
        return norm.contains("全烃") || norm.contains("c1") || norm.contains("totalhydrocarbon") || norm.contains("烃");
    }

    private boolean isGammaColumn(String norm) {
        return norm.contains("伽马") || norm.contains("gr") || norm.contains("gamma") || norm.contains("自然伽马");
    }

    /**
     * 套管接箍列。
     *
     * <p>套管数据表（如「安13-7-3平3井套管数据表.doc」）的表头是
     * {@code 序号 | 尺寸(mm) | 产地 | 钢级 | 壁厚(mm) | 单根长(m) | 累长(m) | 下深(m) | 备注}，
     * <b>没有「接箍」二字</b>，接箍位置就是每根套管的「下深」。
     * 所以「下深」必须算作接箍列，否则整张表的接箍数据一条都读不出来。
     *
     * <p>⚠️ 与 {@link #isMdColumn} 的关系：本方法在列映射里<b>先于</b> MD 判定，
     * 因此一张表若同时有「深度」和「下深」，深度归 MD、下深归接箍，互不抢占。
     * 反过来若表里只有「下深」没有「深度」，则 MD 为空、接箍有值 —— 这是对的：
     * 这类表本来就是纯套管记录，没有测井曲线。
     */
    private boolean isCollarColumn(String norm) {
        if (norm.contains("接箍") || norm.contains("collar")) return true;
        // 套管数据表的「下深」列 = 该根套管的底端深度 = 接箍位置。
        // 排除「下深度」之类的干扰后仍以「下深」为主判定词。
        if (norm.contains("下深")) return true;
        // ⚠️ 必须排除空串：`"".matches("^[0-9\\.\\s]+$")` 为 false，但
        //    纯空白表头（如样本文件第 1 列表头是 None）归一化后是 ""，
        //    旧写法 "^[0-9\\.\\s]+$" 对 "" 不匹配，可一旦混入空格就误判成接箍列，
        //    把「序号」这类无名列当接箍读。这里要求至少含一个数字。
        if (norm.isEmpty()) return false;
        return norm.matches("^[0-9\\.\\s]+$") && norm.matches(".*[0-9].*");
    }

    private boolean isAcColumn(String norm) {
        return norm.contains("ac") || norm.contains("时差") || norm.contains("夹层时差") || norm.contains("acoustic") || norm.contains("dt");
    }

    /* ============================================================
     *  单元格取值（POI 3.16 兼容）
     * ============================================================ */

    private Double getNumericCell(Row row, int col) {
        if (col < 0) return null;
        Cell cell = row.getCell(col);
        if (cell == null) return null;
        // POI 3.16 使用 CellTypeEnum
        if (cell.getCellTypeEnum() == CellType.NUMERIC) {
            return cell.getNumericCellValue();
        } else if (cell.getCellTypeEnum() == CellType.STRING) {
            return parseNumber(cell.getStringCellValue());
        } else if (cell.getCellTypeEnum() == CellType.FORMULA) {
            try {
                return cell.getNumericCellValue();
            } catch (Exception e) {
                return parseNumber(cell.getStringCellValue());
            }
        }
        return null;
    }

    private Double getWordNumericCell(List<XWPFTableCell> cells, int col) {
        if (col < 0 || col >= cells.size()) return null;
        return parseNumber(cells.get(col).getText());
    }

    private Double parseNumber(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        String t = text.replace(",", "").replace("，", "").trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("-?[0-9]+(\\.[0-9]+)?").matcher(t);
        if (m.find()) {
            try {
                return Double.valueOf(m.group());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * 表头 / 文本归一化：去空白、转小写。
     *
     * <p>⚠️ 必须同时去<b>全角空格</b>（U+3000）和<b>不换行空格</b>（U+00A0）。
     * Word 里的套管数据表表头为了让两字对齐，常用全角空格写成
     * {@code 下　深(m)}、{@code 单　根　长(m)}，旧写法只 replace(" ") 去半角空格，
     * 归一化后仍然是 {@code 下　深(m)}，于是：
     * <ul>
     *   <li>{@code isCollarColumn} 认不出「接箍」，接箍列 = -1 → <b>整条接箍避让链路静默空转</b>；</li>
     *   <li>{@code isMdColumn} 也认不出「下深」，深度列丢失。</li>
     * </ul>
     * 这两个失败都<b>不报错</b>，只在日志里表现为「接箍=0」，极易误判成源文档没有数据。
     */
    private String normalize(String s) {
        if (s == null) return "";
        return s.toLowerCase()
                .replace("\u3000", "")   // 全角空格（Word 对齐用）
                .replace("\u00a0", "")   // 不换行空格
                .replace("\u200b", "")   // 零宽空格
                .replace("\ufeff", "")   // BOM
                .replace(" ", "").replace("\t", "").replace("\n", "").replace("\r", "")
                .trim();
    }
}
