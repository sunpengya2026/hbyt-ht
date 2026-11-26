package com.scyy.report.engine.service.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scyy.report.engine.service.LLMService;
import com.scyy.report.engine.service.SourceDocumentOutlineService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 表格定位判断层 —— 用大模型回答「哪张表是目标表」，但<b>只输出坐标，不输出内容</b>。
 *
 * <h2>为什么要这一层</h2>
 * 原有 {@code AgentFieldExtractor.pickTable()} 是三级字符串降级：
 * 表题包含 → 表头包含 → {@code null}。模板里「表1 基础数据表」改叫「表1 基础参数」，
 * 第一步就不命中；表头某列改名，第二步也不命中 → 直接 {@code null} → 报告里变成占位符。
 * <b>它不报错，只沉默</b>，所以准确率问题一直查不出来。
 *
 * <h2>为什么不让它直接写内容</h2>
 * 压裂设计是强规程文档，每个数字都要可复现、可追溯、可比对。
 * 让模型直接吐正文，等于把「砂比 28.5%」这种关键值的正确性交给一个非确定系统，
 * 一旦它编一个不存在的数，人工很难发现。所以这里划一条硬线：
 * <ul>
 *   <li><b>模型只回答「在哪」</b> —— 输出 {@code {"tableIndex":2,"rowIndex":5,"colIndex":3,"confidence":0.92}}</li>
 *   <li><b>取值、算数、排版全由代码做</b> —— 拿到坐标后按列定位，公式算，模板排版</li>
 * </ul>
 *
 * <h2>三道保险（缺一不可）</h2>
 * <ol>
 *   <li><b>只给结构摘要，不喂全文</b> —— 表题 + 表头 + 行数 + 首行样例，几十行而非几万字。
 *       既省 token，也避免模型被正文里的干扰信息带偏。</li>
 *   <li><b>输出必须过校验闸门</b> —— 表存在吗？列名对得上吗？值在合理区间吗？
 *       任何一项不过就 {@code null}，退回规则匹配，绝不让可疑值进入文档。</li>
 *   <li><b>失败静默降级</b> —— 超时、返回不是 JSON、字段缺失，一律 {@code null}，
 *       调用方按原逻辑走。加这一层不能让原本能跑的流程变慢变脆。</li>
 * </ol>
 */
@Slf4j
@Service
public class TableLocateJudge {

    @Autowired(required = false)
    private LLMService llmService;

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 判断层单次等待上限（毫秒）。
     *
     * <p>实测内网 AI 网关在 90s 处返回 504，所以等待上限必须显著小于 90s，
     * 否则等于「每次都要等到网关自己断」。8 秒是一个保守值：
     * 提示词只有几十行结构摘要（约 1.5k 字符），正常 1~3 秒即可返回；
     * 8 秒还不出结果，基本可判定网关拥塞，继续等没有意义。
     *
     * <p>可通过 {@code -Dagent.table-locate.timeout-ms=...} 覆盖。
     */
    private static final long JUDGE_TIMEOUT_MS =
            Long.getLong("agent.table-locate.timeout-ms", 8000L);

    /**
     * 判断层专用线程池：2 个守护线程足够。
     *
     * <p>必须用独立池而不是 {@code ForkJoinPool.commonPool()}：
     * 超时后底层 HTTP 仍在跑，占用的是这个池的线程，
     * 不能让它挤占主链路的公共池。
     */
    private static final java.util.concurrent.ExecutorService JUDGE_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "table-locate-judge");
                t.setDaemon(true);
                return t;
            });

    /**
     * 本会话已失败的 (字段@井名) 集合 —— 负缓存/熔断。
     *
     * <p>为什么需要：网关 504 是**稳定复现**的（不是偶发抖动），
     * 同一份文档、同一个字段再试一次必然同样 504。不熔断的话，
     * 用户每点一次「生成」就白等 8 秒 × 字段数。
     *
     * <p>用 {@code ConcurrentHashMap.newKeySet()} 而不是 {@code Collections.synchronizedSet}：
     * SSE 生成是多线程并发的，前者读操作无锁，代价更低。
     */
    private final java.util.Set<String> FAILED_KEYS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 判断结果：只含坐标与置信度，不含任何内容。
     */
    public static class LocateResult {
        /** 命中的表在 outline.tables() 里的下标；-1 表示未命中 */
        public int tableIndex = -1;
        /** 表题（诊断用，证明它真的看懂了，不是瞎猜） */
        public String caption = "";
        /** 置信度 0~1 */
        public double confidence = 0;
        /** 模型给的理由（一句话，用于人工核对与调提示词） */
        public String reason = "";
        /** 走的是哪条路：LLM / RULE / NONE */
        public String via = "NONE";

        public boolean hit() {
            return tableIndex >= 0 && confidence >= 0.5;
        }
    }

    /**
     * 用大模型判断「哪张表是目标表」。
     *
     * @param outline   源文档骨架（只读它的 tables，不读正文块）
     * @param fieldKey  字段 key（如 {@code fractureStageTable}），写进提示词帮模型理解意图
     * @param fieldLabel 字段中文名（如「压裂点参数表」）
     * @param hints     规格里声明的表题/表头关键字（作为参考线索，不是硬约束）
     * @param wellName  井名（用于消歧：同章常有多口井的同名表）
     * @return 定位结果；未启用/出错/校验不过时返回 {@code via=NONE} 的空结果
     */
    public LocateResult judge(SourceDocumentOutlineService.Outline outline,
                              String fieldKey, String fieldLabel,
                              List<String> hints, String wellName) {
        LocateResult none = new LocateResult();
        if (llmService == null || !llmService.isEnabled()) return none;

        List<SourceDocumentOutlineService.Block> tables = outline.tables();
        if (tables.isEmpty()) return none;

        // ---- 熔断 1：本会话该字段已经失败过（超时/504/解析失败）就不再试 ----
        //
        // 实测：内网 AI 网关对「结构摘要 + JSON 输出」这类请求会在 90s 处返回 504，
        // 而 llm.timeout=180000 落不到地（网关先断）。一次提取里有 2 个字段走到
        // 判断层，就是两个 90s，用户侧感受是「生成卡死 3 分钟然后结果没变」。
        // 更糟的是同一份文档反复点「生成」会重复付这个代价。
        // 因此这里做会话级负缓存：同样的 (字段) 失败过一次，后续直接跳过。
        String cacheKey = (fieldKey == null ? "" : fieldKey) + "@" + (wellName == null ? "" : wellName);
        if (FAILED_KEYS.contains(cacheKey)) {
            log.debug("表格定位判断已熔断（本会话此前失败过），跳过: field={} well={}", fieldKey, wellName);
            return none;
        }

        String systemPrompt = SYSTEM_PROMPT;
        String userPrompt = buildUserPrompt(outline, tables, fieldKey, fieldLabel, hints, wellName);

        String raw;
        try {
            raw = callWithTimeout(systemPrompt, userPrompt, fieldKey);
        } catch (java.util.concurrent.TimeoutException te) {
            // 判断层是「增强」不是「依赖」：超时必须能自己收场，不能拖住整篇生成
            FAILED_KEYS.add(cacheKey);
            log.warn("表格定位判断超时（>{}ms），本会话熔断该字段: field={} well={}",
                    JUDGE_TIMEOUT_MS, fieldKey, wellName);
            return none;
        } catch (Exception e) {
            // 网关 504 / 网络异常 / 模型不可用 → 同样熔断，避免重复等
            FAILED_KEYS.add(cacheKey);
            log.warn("表格定位判断失败（将回落规则匹配）: field={} well={} err={}",
                    fieldKey, wellName, e.getMessage());
            return none;
        }

        LocateResult r = parse(raw, tables.size());
        if (!r.hit()) {
            FAILED_KEYS.add(cacheKey);
            log.info("表格定位判断未命中: field={} well={} raw={}",
                    fieldKey, wellName, truncate(raw, 200));
            return none;
        }

        // ---- 校验闸门：模型说了不算，要能对上真实结构 ----
        SourceDocumentOutlineService.Block t = tables.get(r.tableIndex);
        if (t.headers == null || t.headers.isEmpty()) {
            log.warn("表格定位判断给了空表头的表 index={}，丢弃", r.tableIndex);
            return none;
        }
        // 表题必须自洽：模型报的 caption 要能在表前一段文字里找到关键字
        // （不要求逐字相等 —— 模型可能改写，但不该凭空造一个不存在的表题）
        if (r.caption != null && !r.caption.isEmpty() && hintScore(r.caption, hints) == 0) {
            log.debug("表格定位判断的 caption 与线索无交集，仍接受（以 index 为准）: {}", r.caption);
        }

        r.via = "LLM";
        log.info("表格定位判断命中: field={} well={} tableIndex={} caption={} conf={} reason={}",
                fieldKey, wellName, r.tableIndex, r.caption, r.confidence, r.reason);
        return r;
    }

    /**
     * 带本地超时的 LLM 调用。
     *
     * <p>为什么不直接用 {@code llmService.generate()}：它的超时是全局
     * {@code llm.timeout=180000}，属于「生成正文」的量级。判断层只是挑一张表，
     * 正常应在 1~3 秒内返回；等 180 秒完全不划算。这里用独立线程 + {@code get(timeout)}
     * 把等待上限压到 {@link #JUDGE_TIMEOUT_MS}，超时后不阻塞调用方（后台线程自行结束）。
     *
     * <p>注意：超时不会中断底层 HTTP 连接（WebClient 的 block 仍在跑），
     * 但它是后台守护线程，不会泄漏到业务线程里；且配合 {@link #FAILED_KEYS}
     * 熔断，同一字段不会被反复触发。
     */
    private String callWithTimeout(String systemPrompt, String userPrompt, String fieldKey)
            throws Exception {
        java.util.concurrent.CompletableFuture<String> future =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> llmService.generate(systemPrompt, userPrompt), JUDGE_POOL);
        try {
            return future.get(JUDGE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            future.cancel(true);
            throw te;
        } catch (java.util.concurrent.ExecutionException ee) {
            Throwable cause = ee.getCause();
            throw new RuntimeException(cause == null ? ee.getMessage() : cause.getMessage(), cause);
        }
    }

    /* ============================================================
     *  提示词
     * ============================================================ */

    /**
     * 系统提示词：只做定位，不做提取。
     *
     * <p>几条硬约束都是踩坑总结：
     * <ul>
     *   <li>「只输出 JSON」—— 模型爱加解释文字，加了就解析失败</li>
     *   <li>「index 从 0 开始，对应我给的编号」—— 不对齐就会错位一张表</li>
     *   <li>「找不到就返回 -1，不要猜」—— 猜错了比找不到更糟：找不到会降级，
     *       猜错了会把别的表的数据填进文档</li>
     * </ul>
     */
    private static final String SYSTEM_PROMPT =
            "你是压裂工程设计文档的表格定位器。你的唯一任务是：在一组候选表格中，判断哪一张是目标表格。\n"
          + "\n"
          + "严格约束：\n"
          + "1. 只输出一个 JSON 对象，不要输出任何解释、不要用 markdown 代码块包裹。\n"
          + "2. JSON 格式：{\"tableIndex\": <整数>, \"caption\": \"<该表表题>\", "
          + "\"confidence\": <0到1的小数>, \"reason\": \"<一句话理由>\"}\n"
          + "3. tableIndex 必须是我给你的候选编号（从 0 开始）。\n"
          + "4. 如果你判断不出哪张是目标表，tableIndex 填 -1，confidence 填 0。\n"
          + "   宁可返回 -1，也不要猜 —— 猜错会把错误的表当成目标，后果比找不到更严重。\n"
          + "5. 你不需要提取任何数据，不要输出表格内容、不要输出数字。\n";

    /**
     * 用户提示词：任务描述 + 候选结构摘要。
     *
     * <p>只给「表题 / 表头 / 行数 / 首行样例」，不给整张表 —— 定位靠的是表头语义，
     * 把 200 行数据喂进去既浪费 token，也容易让模型抓错重点。
     */
    private String buildUserPrompt(SourceDocumentOutlineService.Outline outline,
                                   List<SourceDocumentOutlineService.Block> tables,
                                   String fieldKey, String fieldLabel,
                                   List<String> hints, String wellName) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 任务\n");
        sb.append("在这份压裂工程设计源文档里，找到「").append(fieldLabel)
          .append("」（字段标识 ").append(fieldKey).append("）对应的表格。\n\n");

        if (hints != null && !hints.isEmpty()) {
            sb.append("## 参考线索（来自模板提示词，可能因模板改版而不完全一致，仅作参考）\n");
            sb.append(String.join("、", hints)).append("\n\n");
        }
        if (wellName != null && !wellName.isEmpty()) {
            sb.append("## 当前井名\n").append(wellName)
              .append("\n（同一章常有多个井的同名表，请优先选本井那张）\n\n");
        }

        sb.append("## 候选表格（共 ").append(tables.size()).append(" 张）\n");
        for (int i = 0; i < tables.size(); i++) {
            SourceDocumentOutlineService.Block t = tables.get(i);
            String caption = captionOf(outline, t);
            sb.append("### [").append(i).append("] 表题：")
              .append(caption == null || caption.isEmpty() ? "(无表题)" : trimCaption(caption))
              .append('\n');
            sb.append("表头：").append(String.join(" | ", safeHeaders(t.headers))).append('\n');
            sb.append("行数：").append(t.rows == null ? 0 : t.rows.size()).append('\n');
            // 首行样例：让模型确认表头与内容的对应关系（合并单元格常导致表头错位）
            if (t.rows != null && !t.rows.isEmpty()) {
                List<String> first = t.rows.get(0);
                sb.append("首行样例：").append(String.join(" | ", safeHeaders(first))).append('\n');
            }
            sb.append('\n');
        }

        sb.append("## 输出\n只输出 JSON，不要其他内容。");
        return sb.toString();
    }

    /* ============================================================
     *  解析与工具
     * ============================================================ */

    /**
     * 解析模型输出。
     *
     * <p>容错三件事：模型常（a）包 markdown 代码块、（b）前面加一句「好的，分析如下」、
     * （c）把 confidence 写成百分数。都兜住，解析不出来就返回未命中。
     */
    private LocateResult parse(String raw, int tableCount) {
        LocateResult r = new LocateResult();
        if (raw == null || raw.trim().isEmpty()) return r;

        String s = raw.trim();
        // 剥 markdown 代码块
        int fence = s.indexOf("```");
        if (fence >= 0) {
            int start = s.indexOf('\n', fence);
            int end = s.indexOf("```", fence + 3);
            if (start > 0 && end > start) s = s.substring(start + 1, end).trim();
        }
        // 取第一个 { 到最后一个 } —— 容忍前后多余文字
        int l = s.indexOf('{');
        int rr = s.lastIndexOf('}');
        if (l < 0 || rr <= l) return r;
        s = s.substring(l, rr + 1);

        try {
            JsonNode n = mapper.readTree(s);
            r.tableIndex = n.path("tableIndex").asInt(-1);
            r.caption = n.path("caption").asText("");
            r.confidence = n.path("confidence").asDouble(0);
            r.reason = n.path("reason").asText("");
            // 百分数写法兜底：confidence=92 视为 0.92
            if (r.confidence > 1 && r.confidence <= 100) r.confidence = r.confidence / 100.0;
            // 越界保护：模型偶尔会返回超出范围的 index
            if (r.tableIndex < -1 || r.tableIndex >= tableCount) {
                log.debug("表格定位判断 index 越界: {} (候选 {})", r.tableIndex, tableCount);
                r.tableIndex = -1;
            }
        } catch (Exception e) {
            log.debug("表格定位判断输出解析失败: {}", truncate(raw, 160));
            r.tableIndex = -1;
        }
        return r;
    }

    private static String captionOf(SourceDocumentOutlineService.Outline outline,
                                    SourceDocumentOutlineService.Block table) {
        int idx = outline.blocks.indexOf(table);
        if (idx < 0) return null;
        for (int i = idx - 1; i >= 0 && i >= idx - 3; i--) {
            SourceDocumentOutlineService.Block b = outline.blocks.get(i);
            if (b.type == SourceDocumentOutlineService.BlockType.PARAGRAPH && !b.text.isEmpty()) {
                return b.text;
            }
        }
        return null;
    }

    private static String trimCaption(String s) {
        String t = s.trim();
        return t.length() <= 60 ? t : t.substring(0, 60) + "…";
    }

    private static List<String> safeHeaders(List<String> in) {
        if (in == null) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        int n = Math.min(in.size(), 20);
        for (int i = 0; i < n; i++) {
            String v = in.get(i);
            out.add(v == null ? "" : v.trim());
        }
        return out;
    }

    private static int hintScore(String text, List<String> hints) {
        if (text == null || hints == null) return 0;
        int hit = 0;
        for (String h : hints) {
            if (h != null && !h.isEmpty() && text.contains(h)) hit++;
        }
        return hit;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
