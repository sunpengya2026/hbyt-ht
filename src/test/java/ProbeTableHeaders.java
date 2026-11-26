import com.scyy.report.engine.service.AgentFieldExtractor;

import java.util.Arrays;
import java.util.List;

/**
 * 自检：两行表头（量名 + 单位）渲染出的 HTML 结构是否与模板逐格对应。
 *
 * <p>不依赖 Spring / 数据库，直接调静态方法。
 */
public class ProbeTableHeaders {

    public static void main(String[] args) {
        int fail = 0;

        /* ── 1) 泵注程序表：12 列，只有 净液量/砂浓度/砂比/砂量/累积砂量/砂液量/排量 有单位 ── */
        List<String> pump = Arrays.asList(
                "序号", "阶段", "净液量", "砂浓度", "砂比", "砂量",
                "累积砂量", "砂液量", "排量", "阶段时间(min)", "备注", "支撑剂");
        List<String> pumpSub = Arrays.asList(
                "", "", "(m³)", "(kg/m³)", "(%)", "(m³)",
                "(m³)", "(m³)", "(m³/min)", "", "", "");
        String pumpHead = AgentFieldExtractor.TableValue.theadHtml(pump, pumpSub);
        System.out.println("【泵注程序表】");
        System.out.println(pumpHead);

        fail += expect("泵注第一行 12 格", count(pumpHead, "<th", 0), 12);
        fail += expect("泵注第二行 12 格（与第一行对齐）", count(pumpHead, "<th", 1), 12);
        fail += expect("泵注逻辑列数 12", logicalCols(pumpHead), 12);
        fail += expect("泵注无 colspan", pumpHead.contains("colspan"), 0);
        fail += expect("泵注单位 (m³/min) 在第二行", pumpHead.contains("(m³/min)"), 1);

        /* ── 2) 分段射孔方案表：11 列物理格，射孔井段跨顶深/底深两列 ── */
        List<String> seg = Arrays.asList(
                "分段", "分簇", "射孔井段（m）", "射孔井段（m）", "厚度（m）",
                "簇（段）间距（m）", "垂深（m）", "封隔器位置（m）", "套管接箍位置",
                "射孔方向", "射孔方式");
        List<String> segSub = Arrays.asList("", "", "顶深", "底深", "", "", "", "", "", "", "");
        String segHead = AgentFieldExtractor.TableValue.theadHtml(seg, segSub);
        System.out.println();
        System.out.println("【分段射孔方案表】");
        System.out.println(segHead);

        fail += expect("射孔第一行 10 格（射孔井段合并成 1 格）", count(segHead, "<th", 0), 10);
        fail += expect("射孔逻辑列数 11（顶深+底深各占一列）", logicalCols(segHead), 11);
        fail += expect("射孔第二行 11 格（与第一行 span 之和一致）", count(segHead, "<th", 1), 11);
        fail += expect("射孔井段 colspan=2", segHead.contains("<th colspan=\"2\">射孔井段（m）</th>"), 1);
        fail += expect("顶深 在第二行", segHead.contains("<th>顶深</th>"), 1);
        fail += expect("底深 在第二行", segHead.contains("<th>底深</th>"), 1);

        /* ── 3) 煤岩破碎指数表：9 列物理格 ── */
        List<String> crush = Arrays.asList(
                "分段", "分簇", "射孔井段（m）", "射孔井段（m）", "厚度（m）",
                "煤岩破碎指数", "孔密（孔/m）", "射孔枪", "射孔弹");
        List<String> crushSub = Arrays.asList("", "", "顶深", "底深", "", "", "", "", "");
        String crushHead = AgentFieldExtractor.TableValue.theadHtml(crush, crushSub);
        System.out.println();
        System.out.println("【煤岩破碎指数表】");
        System.out.println(crushHead);

        fail += expect("破碎指数第一行 8 格", count(crushHead, "<th", 0), 8);
        fail += expect("破碎指数逻辑列数 9", logicalCols(crushHead), 9);
        fail += expect("破碎指数第二行 9 格", count(crushHead, "<th", 1), 9);

        /* ── 4) 不传副表头 → 退回单行，且不产生 colspan ── */
        String single = AgentFieldExtractor.TableValue.theadHtml(Arrays.asList("井号", "类别", "外径（mm）"), null);
        System.out.println();
        System.out.println("【单行表头兜底】");
        System.out.println(single);
        fail += expect("单行 3 个 th", count(single, "<th", 0), 3);
        fail += expect("单行无 colspan", single.contains("colspan"), 0);

        /* ── 5) 相邻空表头不得合并（否则整行塌成一格） ── */
        String blank = AgentFieldExtractor.TableValue.theadHtml(
                Arrays.asList("", "", ""), Arrays.asList("a", "b", "c"));
        fail += expect("相邻空表头不合并", blank.contains("colspan"), 0);

        System.out.println();
        System.out.println(fail == 0 ? ">>> 全部通过" : ">>> 失败 " + fail + " 项");
        if (fail != 0) System.exit(1);
    }

    /** 统计第 nth 行的 <th 个数（0=第一行，1=第二行）；行首的 <tr> 已经切掉 */
    private static int count(String html, String token, int nth) {
        String body = html.substring(html.indexOf("<thead>") + 7, html.indexOf("</thead>"));
        // 去掉行首的 <tr>，再按 <tr> 切 —— 否则 split 会因空串错位
        body = body.replaceFirst("^<tr>", "");
        String[] rows = body.split("<tr>");
        if (nth >= rows.length) return 0;
        String row = rows[nth];
        int n = 0, i = 0;
        while ((i = row.indexOf(token, i)) >= 0) {
            n++;
            i += token.length();
        }
        return n;
    }

    /** 第一行「逻辑列数」= 各格 colspan 之和（用来和模板物理列数核对） */
    private static int logicalCols(String html) {
        String body = html.substring(html.indexOf("<thead>") + 7, html.indexOf("</thead>"));
        body = body.replaceFirst("^<tr>", "");
        String first = body.split("<tr>")[0];
        int span = 0, i = 0;
        while ((i = first.indexOf("<th", i)) >= 0) {
            i += 3;
            span += 1;
            int c = first.indexOf("colspan=\"", i);
            int close = first.indexOf(">", i);
            if (c >= 0 && c < close) {
                int q = first.indexOf("\"", c + 9);
                try {
                    span += Integer.parseInt(first.substring(c + 9, q)) - 1;
                } catch (Exception ignored) {
                    // 解析失败按 1 格算
                }
            }
        }
        return span;
    }

    private static int expect(String name, int actual, int want) {
        boolean ok = actual == want;
        System.out.println((ok ? "  ✓ " : "  ✗ ") + name + "：期望 " + want + "，实际 " + actual);
        return ok ? 0 : 1;
    }

    private static int expect(String name, boolean actual, int want) {
        return expect(name, actual ? 1 : 0, want);
    }
}
