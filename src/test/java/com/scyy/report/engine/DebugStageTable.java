package com.scyy.report.engine;

import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 独立验证：真实「安13-5井组压裂设计（3口井）」地质设计 docx 里
 * 压裂点参数表经 readDocxTablesWithCaption 后是什么样子，
 * 以及 mapDetailStageTable 的表头识别 / 段号继承为什么返回空。
 *
 * <p>只复刻主类的纯解析逻辑（不启动 Spring），把每一步中间量打印出来。
 */
public class DebugStageTable {

    public static void main(String[] args) throws Exception {
        String path = args != null && args.length > 0
                ? args[0]
                : "C:/Users/linyanbo/AppData/Local/Temp/geo.docx";
        String wellName = args != null && args.length > 1 ? args[1] : "安13-5-3平1";

        List<Object[]> tables = new ArrayList<>(); // [caption, rows]
        try (InputStream in = new FileInputStream(path)) {
            XWPFDocument doc = new XWPFDocument(in);
            String lastCaption = "";
            for (IBodyElement el : doc.getBodyElements()) {
                if (el instanceof XWPFParagraph) {
                    String txt = ((XWPFParagraph) el).getText();
                    if (txt != null && !txt.trim().isEmpty()) lastCaption = txt.trim();
                } else if (el instanceof XWPFTable) {
                    XWPFTable table = (XWPFTable) el;
                    List<List<String>> rows = new ArrayList<>();
                    for (XWPFTableRow r : table.getRows()) {
                        List<String> cells = new ArrayList<>();
                        for (XWPFTableCell c : r.getTableCells()) cells.add(normText(c.getText()));
                        rows.add(cells);
                    }
                    tables.add(new Object[]{lastCaption, rows});
                }
            }
        }

        System.out.println("== 文档共 " + tables.size() + " 张表 ==");
        for (int i = 0; i < tables.size(); i++) {
            String cap = (String) tables.get(i)[0];
            @SuppressWarnings("unchecked")
            List<List<String>> rows = (List<List<String>>) tables.get(i)[1];
            int maxCols = 0;
            for (List<String> r : rows) maxCols = Math.max(maxCols, r.size());
            System.out.printf("  #%d rows=%d cols=%d caption=「%s」%n", i, rows.size(), maxCols, shortCap(cap));
        }

        // 选表：与主类 pickStageTable 同策略
        String w = squash(wellName);
        List<Object[]> candidates = new ArrayList<>();
        for (Object[] t : tables) {
            String cap = (String) t[0];
            if (cap != null && squash(cap).contains(w)) candidates.add(t);
        }
        System.out.println("\n== 按井名「" + wellName + "」命中 " + candidates.size() + " 张 ==");
        for (Object[] t : candidates) System.out.println("   caption=「" + shortCap((String) t[0]) + "」");

        for (Object[] t : candidates) {
            @SuppressWarnings("unchecked")
            List<List<String>> rows = (List<List<String>>) t[1];
            System.out.println("\n---- 分析表：「" + shortCap((String) t[0]) + "」 rows=" + rows.size() + " ----");
            dumpRows(rows, 4);
            analyzeHeader(rows);
        }
    }

    private static void dumpRows(List<List<String>> rows, int n) {
        for (int i = 0; i < Math.min(n, rows.size()); i++) {
            System.out.println("  r" + i + "=" + rows.get(i));
        }
    }

    private static void analyzeHeader(List<List<String>> rows) {
        int limit = Math.min(6, rows.size());
        int headerIdx = -1;
        for (int i = 0; i < limit; i++) {
            List<String> r = rows.get(i);
            if (r == null || r.isEmpty()) continue;
            String joined = squash(String.join("", r));
            if (joined.isEmpty()) continue;
            if (joined.contains("分段") || joined.contains("段号") || joined.contains("压裂段")) {
                headerIdx = i;
                break;
            }
        }
        System.out.println("  findHeader(分段/段号/压裂段) -> " + headerIdx);
        if (headerIdx < 0) {
            System.out.println("  ✗ 表头未命中，mapDetailStageTable 会直接 return 空");
            return;
        }
        List<String> header = rows.get(headerIdx);
        System.out.println("  header = " + header);
        int iStage = -1, iMd = -1, iTvd = -1;
        for (int j = 0; j < header.size(); j++) {
            String n = squash(header.get(j));
            if (n.isEmpty()) continue;
            if (iStage < 0 && (n.contains("分段") || n.contains("段号") || n.contains("压裂段"))) iStage = j;
            if (iTvd < 0 && (n.startsWith("TVD") || n.contains("垂深") || n.contains("垂直深度"))) iTvd = j;
            if (iMd < 0 && (n.equals("MD(m)") || n.startsWith("MD") || n.contains("斜深") || n.contains("井深"))) iMd = j;
        }
        System.out.println("  列索引 iStage=" + iStage + " iTvd=" + iTvd + " iMd=" + iMd);
        if (iStage < 0 || iMd < 0) {
            System.out.println("  ✗ 段号或 MD 列未识别，返回空");
            return;
        }
        Integer last = null;
        int ok = 0, skipped = 0;
        for (int i = headerIdx + 1; i < rows.size(); i++) {
            List<String> cells = rows.get(i);
            if (cells == null || cells.isEmpty()) continue;
            String stageTxt = cell(cells, iStage);
            Double md = parseNum(cell(cells, iMd));
            Integer stageNo = parseIntSafe(stageTxt);
            if (md == null) {
                System.out.println("    r" + i + " 跳过(md=null) stageTxt=「" + stageTxt + "」 cells=" + cells);
                skipped++;
                continue;
            }
            if (isNoiseRow(stageTxt)) {
                System.out.println("    r" + i + " 跳过(噪声) stageTxt=「" + stageTxt + "」");
                skipped++;
                continue;
            }
            if (stageNo != null) last = stageNo;
            else if (last == null) {
                System.out.println("    r" + i + " 跳过(无段号) stageTxt=「" + stageTxt + "」");
                skipped++;
                continue;
            }
            System.out.println("    r" + i + " -> 段" + (stageNo != null ? stageNo : last) + " MD=" + md
                    + " TVD=" + (iTvd >= 0 ? parseNum(cell(cells, iTvd)) : null));
            ok++;
        }
        System.out.println("  明细行：有效 " + ok + "，跳过 " + skipped);
    }

    private static String shortCap(String s) {
        if (s == null) return "";
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }

    private static String normText(String s) {
        if (s == null) return "";
        return s.replace("\u0007", "").replace("\r", "").replace("\n", "").trim();
    }

    private static String squash(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s\\u00a0]", "");
    }

    private static boolean isNoiseRow(String joined) {
        return joined.contains("合计") || joined.contains("小计")
                || joined.contains("总计") || joined.contains("段号")
                || joined.contains("分段") && joined.contains("序号");
    }

    private static String cell(List<String> cells, int idx) {
        if (idx < 0 || idx >= cells.size()) return "";
        String v = cells.get(idx);
        return v == null ? "" : v.trim();
    }

    private static Integer parseIntSafe(String s) {
        if (s == null || s.isEmpty()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)").matcher(s);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    private static Double parseNum(String s) {
        if (s == null || s.isEmpty()) return null;
        String cleaned = s.replaceAll("[^0-9.\\-]", "");
        if (cleaned.isEmpty() || cleaned.equals("-") || cleaned.equals(".")) return null;
        try {
            return Double.valueOf(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
