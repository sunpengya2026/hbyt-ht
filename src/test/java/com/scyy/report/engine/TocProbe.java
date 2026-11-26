package com.scyy.report.engine;

import com.scyy.report.engine.service.AnnotationService;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;

import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 离线验证「目录区 / 封面元数据」识别。
 *
 * <p>用真实 40+ 章模板（out_郑58-5B-3平1_修正后.docx，3237 段 / 20 表）跑，
 * 通过反射调用私有的 isTocMarker / isTocEntryLine，逐段打印判定结果，
 * 确认：
 * <ul>
 *   <li>「目  录」被识别为目录标志</li>
 *   <li>目录条目（一、基本数据 / 1、套管数据 / (1)分段射孔方案）被判为条目</li>
 *   <li>正文里的真实标题<b>不被</b>误判为目录条目</li>
 * </ul>
 */
public class TocProbe {

    @Test
    public void probe() throws Exception {
        String path = System.getProperty("docx",
                "C:/Users/linyanbo/AppData/Local/Temp/wk_h/tpl_real_116.docx");

        AnnotationService svc = new AnnotationService();
        Method mMarker = AnnotationService.class
                .getDeclaredMethod("isTocMarker", XWPFParagraph.class, String.class);
        Method mEntry = AnnotationService.class
                .getDeclaredMethod("isTocEntryLine", XWPFParagraph.class, String.class);
        mMarker.setAccessible(true);
        mEntry.setAccessible(true);

        List<String> markers = new ArrayList<>();
        List<String> entries = new ArrayList<>();
        List<String> falsePositives = new ArrayList<>();

        try (XWPFDocument doc = new XWPFDocument(new FileInputStream(path))) {
            for (XWPFParagraph p : doc.getParagraphs()) {
                String t = p.getText() == null ? "" : p.getText().trim();
                if (t.isEmpty()) continue;
                boolean isMarker = (Boolean) mMarker.invoke(svc, p, t);
                boolean isEntry = (Boolean) mEntry.invoke(svc, p, t);
                if (isMarker) {
                    markers.add(t);
                    System.out.println("[MARKER] " + t);
                } else if (isEntry) {
                    entries.add(t.length() > 46 ? t.substring(0, 46) + "…" : t);
                }
            }
        }

        System.out.println("\n=== 目录标志命中 " + markers.size() + " 条 ===");
        System.out.println("=== 目录条目命中 " + entries.size() + " 条（打印前 40）===");
        for (int i = 0; i < Math.min(40, entries.size()); i++) {
            System.out.println("   " + entries.get(i));
        }

        // 真标题不该被误判：从文档里挑几个确知的正文标题
        String[] realHeads = {
                "一、基本数据", "二、设计依据", "三、压裂工程设计方案",
                "五、压裂施工步骤", "六、施工泵注程序", "八、施工注意事项",
                "1、基本数据", "2、套管数据", "4、邻井压裂及排采情况"
        };
        System.out.println("\n=== 真标题误判检查（目录区外应全部 false）===");
        System.out.println("注：本检查看不到上下文，目录区内的同名行本来就会 true；");
        System.out.println("    所以这里只输出「文本层面」判定，用于人工比对排版特征。");
        try (XWPFDocument doc = new XWPFDocument(new FileInputStream(path))) {
            for (XWPFParagraph p : doc.getParagraphs()) {
                String t = p.getText() == null ? "" : p.getText().trim();
                boolean hit = false;
                for (String h : realHeads) if (h.equals(t)) { hit = true; break; }
                if (!hit) continue;
                boolean isEntry = (Boolean) mEntry.invoke(svc, p, t);
                if (!isEntry) falsePositives.add(t);
                System.out.printf("   %-24s entry=%-5s tab=%-5s%n",
                        t, isEntry, t.indexOf('\t') >= 0);
            }
        }

        System.out.println("\n=== 结论 ===");
        System.out.println("目录标志识别: " + (markers.isEmpty() ? "🔴 未识别到「目录」" : "✅ 命中 " + markers.size()));
        System.out.println("目录条目识别: " + entries.size() + " 条");
    }
}
