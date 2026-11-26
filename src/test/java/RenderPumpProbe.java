import com.scyy.report.engine.model.pump.PumpTableRecord;

import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 离线验证 FracturingDesignAgent.renderPumpFromRecord 的渲染结果。
 *
 * 为什么离线跑：COMM_WB_PUMP_TABLE 还没建，走不了真实链路；
 * 这里直接构造 PumpTableRecord，用反射调私有方法，比对生成的 HTML。
 *
 * 期望：引用段不出表，合并成一句话
 *   「3、第三段（桥塞位置1747m）、第七段（1340m）…泵注程序同第二段，按深度减少相应顶替量。」
 *
 * 运行：java -cp target/classes RenderPumpProbe
 */
public class RenderPumpProbe {

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8.name());

        PumpTableRecord rec = new PumpTableRecord();

        // 第 1 段：自带（含泵送桥塞/送球液）
        rec.getStages().add(stage(1, null, 2779.0, rows1(2779.0, 12.0, true)));
        // 第 2 段：自带（基准段，被 3/7/8/9 引用）
        rec.getStages().add(stage(2, null, 2668.0, rows1(2668.0, 12.0, false)));
        // 第 3 段：引用第 2 段
        rec.getStages().add(stage(3, 2, 2571.0, null));
        // 第 7 段：引用第 2 段
        rec.getStages().add(stage(7, 2, 2175.0, null));
        // 第 8 段：引用第 2 段
        rec.getStages().add(stage(8, 2, 2088.0, null));
        // 第 9 段：引用第 2 段
        rec.getStages().add(stage(9, 2, 1987.0, null));

        Class<?> cls = Class.forName("com.scyy.report.engine.service.FracturingDesignAgent");
        Object agent = cls.getDeclaredConstructor().newInstance();
        Method m = cls.getDeclaredMethod("renderPumpFromRecord", PumpTableRecord.class);
        m.setAccessible(true);
        String html = (String) m.invoke(agent, rec);

        out.println("========== 渲染结果（原始 HTML 片段） ==========");
        out.println(html);
        out.println();
        out.println("========== 断言 ==========");

        int checks = 0, pass = 0;
        checks++; if (html.contains("1、第1段泵注程序")) { pass++; out.println("PASS  第1段有独立标题"); } else out.println("FAIL  第1段标题");
        checks++; if (html.contains("2、第2段泵注程序")) { pass++; out.println("PASS  第2段有独立标题"); } else out.println("FAIL  第2段标题");
        checks++; if (!html.contains("3、第3段泵注程序")) { pass++; out.println("PASS  第3段不出表（引用段）"); } else out.println("FAIL  第3段不应出表");
        checks++; if (!html.contains("7、第7段泵注程序")) { pass++; out.println("PASS  第7段不出表（引用段）"); } else out.println("FAIL  第7段不应出表");

        // 合并句：序号阿拉伯 + 段名中文，桥塞位置只在首个括号里带「桥塞位置」字样
        String expect = "3、第三段（桥塞位置2571m）、7、第七段（2175m）、8、第八段（2088m）、9、第九段（1987m）泵注程序同第二段，按深度减少相应顶替量。";
        checks++; if (html.contains(expect)) { pass++; out.println("PASS  合并句与预期一致"); }
        else {
            out.println("FAIL  合并句不符");
            out.println("  期望：" + expect);
            int i = html.indexOf("泵注程序同第");
            if (i > 0) out.println("  实际：" + html.substring(Math.max(0, i - 120), Math.min(html.length(), i + 40)));
        }

        // 阶段名（前置液/携砂液 组首行要有名字）
        checks++; if (html.contains(">前置液<")) { pass++; out.println("PASS  前置液组首行有阶段名"); } else out.println("FAIL  缺少前置液阶段名");
        checks++; if (html.contains(">携砂液<")) { pass++; out.println("PASS  携砂液组首行有阶段名"); } else out.println("FAIL  缺少携砂液阶段名");
        checks++; if (html.contains(">顶替液<")) { pass++; out.println("PASS  顶替液组首行有阶段名"); } else out.println("FAIL  缺少顶替液阶段名");

        // 第 2 段顶替液 = 2668*12.15/1000+2 = 34.42
        checks++; if (html.contains("34.42")) { pass++; out.println("PASS  第2段顶替液 34.42 m³"); } else out.println("FAIL  第2段顶替液");

        /*
         * 总计行必须「不含送塞送球」。
         * 第 1 段：净液量全量 = 50+25+156+156+3*191.7778+35.8 ≈ 998.13，扣掉 75 后 = 923.1；
         *          阶段时间扣掉泵送桥塞(20)+送球液(10) = 30 后才是真值。
         * 旧实现只从净液量/砂液量里减 headFluid、阶段时间压根没减，
         * 于是第 1 段总计比第 2 段多出 30 分钟，明显不对。
         */
        checks++; if (html.contains(">923.1<")) { pass++; out.println("PASS  第1段总计净液量 923.1（已扣送塞送球 75）"); }
        else out.println("FAIL  第1段总计净液量，实际 =" + between(html, "pump-total", 3));
        checks++; if (html.contains(">103.2<")) { pass++; out.println("PASS  第1段总计阶段时间 103.2（已扣 30min）"); }
        else out.println("FAIL  第1段总计阶段时间，实际 =" + between(html, "pump-total", 9));

        out.println();
        out.println("结果 " + pass + "/" + checks);
        System.out.flush();
        if (pass != checks) System.exit(1);
    }

    /** 取第 nth 个 <td> 的文字（相对全文），用于失败时打印实际值 */
    private static String between(String html, String cls, int nth) {
        int i = html.indexOf("<tr class=\"" + cls + "\">");
        if (i < 0) return "<未找到 " + cls + ">";
        String seg = html.substring(i, Math.min(html.length(), i + 2000));
        int p = 0;
        for (int k = 0; k < nth; k++) {
            p = seg.indexOf("<td", p);
            if (p < 0) return "<不够 " + nth + " 列>";
            p += 3;
        }
        int a = seg.indexOf(">", p);
        int b = seg.indexOf("</td>", a);
        return (a < 0 || b < 0) ? "<解析失败>" : seg.substring(a + 1, b);
    }

    private static PumpTableRecord.Stage stage(int no, Integer ref, double plug, List<PumpTableRecord.Row> rows) {
        PumpTableRecord.Stage s = new PumpTableRecord.Stage();
        s.setStageNo(no);
        s.setRefStageNo(ref);
        s.setPlugDepth(plug);
        if (rows != null) s.setRows(rows);
        return s;
    }

    /** 造一段：泵送桥塞/送球液 + 2 前置液 + 3 携砂液 + 顶替液 */
    private static List<PumpTableRecord.Row> rows1(double plug, double maxRate, boolean withPlug) {
        List<PumpTableRecord.Row> list = new ArrayList<>();
        int no = 0;
        if (withPlug) {
            list.add(row(++no, "泵送桥塞", "PLUG", 50.0, null, 2.5));
            list.add(row(++no, "送球液", "BALL", 25.0, null, 2.5));
        }
        list.add(row(++no, "前置液", "PAD", 156.0, null, 6.0));
        list.add(row(++no, "", "PAD", 156.0, null, 7.0));
        list.add(row(++no, "携砂液", "CARRY", 191.7778, 5.0, 11.0));
        list.add(row(++no, "携砂液", "CARRY", 191.7778, 9.0, 12.0));
        list.add(row(++no, "携砂液", "CARRY", 191.7778, 12.0, 12.0));
        double flush = Math.round((plug * 12.15 / 1000 + 2) * 100) / 100.0;
        list.add(row(++no, "顶替液", "FLUSH", flush, null, maxRate));
        return list;
    }

    private static PumpTableRecord.Row row(int no, String name, String grp, Double fluid, Double ratio, Double rate) {
        PumpTableRecord.Row r = new PumpTableRecord.Row();
        r.setRowNo(no);
        r.setStageName(name);
        r.setStageGroup(grp);
        r.setFluid(fluid);
        r.setRatio(ratio);
        r.setRate(rate);
        r.setNote("活性水");
        return r;
    }
}
