package com.scyy.report.engine.service;

import cn.hutool.core.util.StrUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识库智能问答。
 *
 * <p>链路：<b>召回 → 组上下文 → 调 LLM → 回答案 + 引用来源</b>。
 *
 * <p><b>召回策略</b>（两级，自动降级）：
 * <ol>
 *   <li>RagFlow 原生向量检索 {@code /api/v1/retrieval}；
 *       但当前部署的 Embedding 模型不可用（{@code APIConnectionError}），该路默认关闭。</li>
 *   <li>因此默认走「本地检索」：读知识库文档原文 → 按 {@code ragflow.local-chunk-size}
 *       切块 → 用「查询词 / 二元组」命中率打分排序 → 取 TopK。
 *       对压裂设计文档（十几份、单份 1~3 万字）足够精准，且不依赖任何外部模型。</li>
 * </ol>
 *
 * <p><b>为什么不做全文塞给模型</b>：单次上下文有上限，且长上下文会显著拉低答案质量。
 * 这里固定只把 TopK 块（默认 6 块 / 9000 字）送进 prompt，并在回答后回传引用来源，
 * 让用户可以点开原文核对——这也是业务方一直强调的「带批注/可溯源」偏好。
 */
@Slf4j
@Service
public class KnowledgeQaService {

    @Autowired
    private RagFlowService ragFlowService;

    @Autowired
    private LLMService llmService;

    @Value("${ragflow.local-chunk-size:700}")
    private int chunkSize;

    @Value("${ragflow.local-chunk-overlap:100}")
    private int chunkOverlap;

    @Value("${ragflow.qa-top-k:6}")
    private int topK;

    @Value("${ragflow.qa-context-chars:9000}")
    private int contextChars;

    /** 单次问答最多读几份文档做本地检索（防止知识库过大拖慢响应） */
    @Value("${ragflow.qa-max-docs:20}")
    private int maxDocs;

    /** 跨库检索的占位 ID（前端与日志里显示为「全部知识库」） */
    public static final String ALL_SCOPE = "__ALL__";

    /** 本地检索缓存：key = datasetId，value = 该库所有文档的切块（带文档名） */
    private final Map<String, CachedChunks> cache = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 本次召回是否为「弱召回」（主检索 0 命中后只用最长 1~2 个词兜底）。
     *
     * <p>用 ThreadLocal 而非改 {@link #retrieveLocal} 返回签名，避免影响向量检索分支；
     * 单次请求结束即 {@link #clearWeakFlag()}，防止线程复用串值。
     */
    private static final ThreadLocal<Boolean> WEAK_MATCH = ThreadLocal.withInitial(() -> false);

    /** 本次命中的检索词（回传给前端，便于排查「为什么答这个」） */
    private static final ThreadLocal<List<String>> USED_TERMS = new ThreadLocal<>();

    /** 本次检索词的 IDF 权重（抽取式回答也用同一套权重，否则会偏向噪声词） */
    private static final ThreadLocal<Map<String, Double>> USED_IDF = new ThreadLocal<>();

    private static class CachedChunks {
        final long ts = System.currentTimeMillis();
        final List<Chunk> chunks;
        final int docCount;

        CachedChunks(List<Chunk> chunks, int docCount) {
            this.chunks = chunks;
            this.docCount = docCount;
        }
    }

    private static class Chunk {
        String documentId;
        String documentName;
        String text;
        /** 检索用小写文本，避免每次打分都转 */
        String lower;
    }

    /* ============================================================
     *  对外：问答
     * ============================================================ */

    /**
     * 提问。
     *
     * @param datasetId 知识库 ID（为空则用工作台默认知识库）
     * @param question  用户问题
     * @param history   历史对话（role/content），可为 null
     */
    public Map<String, Object> ask(String datasetId, String question, List<Map<String, String>> history) {
        return ask(datasetId, question, history, false);
    }

    /**
     * 知识库问答（支持跨库 / 全库）。
     *
     * @param datasetId 指定知识库 ID；为空且 {@code allDatasets=true} 时查全部可见库
     * @param allDatasets true = 跨全部知识库检索（用户在浮窗里没选具体库时用）
     */
    public Map<String, Object> ask(String datasetId, String question,
                                   List<Map<String, String>> history, boolean allDatasets) {
        if (StrUtil.isBlank(question)) {
            throw new IllegalArgumentException("问题不能为空");
        }
        String ds;
        List<String> dsIds;
        if (allDatasets && StrUtil.isBlank(datasetId)) {
            dsIds = ragFlowService.resolveAllDatasetIds();
            ds = ALL_SCOPE;   // 跨库时没有单一 datasetId
        } else {
            ds = StrUtil.isBlank(datasetId) ? ragFlowService.resolveWorkbenchDatasetId() : datasetId.trim();
            dsIds = java.util.Collections.singletonList(ds);
        }
        long t0 = System.currentTimeMillis();
        clearWeakFlag();

        // 1) 召回
        List<RagFlowService.RagHit> hits = retrieve(dsIds, question);

        // 2) 组上下文
        StringBuilder ctx = new StringBuilder();
        List<Map<String, Object>> refs = new ArrayList<>();
        Set<String> seenDoc = new LinkedHashSet<>();
        int used = 0;
        for (int i = 0; i < hits.size(); i++) {
            RagFlowService.RagHit h = hits.get(i);
            String block = "【片段 " + (i + 1) + "｜来源：" + safe(h.getDocumentName()) + "】\n" + h.getContent() + "\n\n";
            if (ctx.length() + block.length() > contextChars && ctx.length() > 0) break;
            ctx.append(block);
            used++;

            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("index", i + 1);
            ref.put("documentId", h.getDocumentId());
            ref.put("documentName", h.getDocumentName());
            ref.put("similarity", Math.round(h.getSimilarity() * 1000d) / 1000d);
            ref.put("source", h.getSource());
            String preview = h.getContent().replace("\n", " ").trim();
            ref.put("preview", preview.length() > 180 ? preview.substring(0, 180) + "…" : preview);
            refs.add(ref);
            if (StrUtil.isNotBlank(h.getDocumentName())) seenDoc.add(h.getDocumentName());
        }

        // 3) 调模型
        String answer;
        String answerMode = "llm";
        String llmError = null;
        if (used == 0) {
            answer = "在「" + datasetName(ds) + "」中没有检索到与这个问题相关的内容。"
                    + "可以换个说法再问，或先确认相关文档已经上传并完成解析。";
            answerMode = "none";
        } else {
            answer = llmService.generate(buildSystemPrompt(), buildUserPrompt(question, ctx.toString(), history));
            if (StrUtil.isBlank(answer)) {
                // 大模型不可用（模型名失效/密钥失效/网关不通）时不能只回一句「失败」——
                // 退回抽取式回答：直接把最相关的原文片段整理给用户，仍然可读、可溯源。
                //
                // 必须把 LLMService 记下的真实原因透传给用户：原来这里写死
                // 「模型网关返回鉴权失败」，而实际错误是「400 unsupported model」，
                // 一句错误文案就能让排查方向完全跑偏（已真实发生过）。
                llmError = llmService.getLastError();
                log.warn("LLM 未返回答案，退回抽取式回答；真实原因：{}", llmError);
                answer = extractiveAnswer(question, hits, used, llmError);
                answerMode = "extractive";
            }
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("question", question);
        data.put("answer", answer.trim());
        data.put("references", refs);
        data.put("hitCount", used);
        data.put("docCount", seenDoc.size());
        data.put("datasetId", ds);
        data.put("datasetName", ALL_SCOPE.equals(ds) ? "全部知识库" : datasetName(ds));
        data.put("scopeCount", dsIds.size());
        data.put("answerMode", answerMode);
        // 模型不可用时的真实原因，前端可据此提示运维；answerMode=llm 时为 null
        data.put("llmError", llmError);
        data.put("retrievalMode", used == 0 ? "none"
                : (hits.get(0).getSource() != null ? hits.get(0).getSource() : "local"));
        // 弱召回：命中内容与问题相关度低，前端需提示「未精确命中，以下为相近内容」
        boolean weak = Boolean.TRUE.equals(WEAK_MATCH.get()) && used > 0;
        data.put("weakMatch", weak);
        List<String> usedTerms = USED_TERMS.get();
        data.put("terms", usedTerms == null ? Collections.emptyList() : usedTerms);
        data.put("costMs", System.currentTimeMillis() - t0);
        clearWeakFlag();
        return data;
    }

    private void clearWeakFlag() {
        WEAK_MATCH.remove();
        USED_TERMS.remove();
        USED_IDF.remove();
    }

    /**
     * 抽取式回答：不依赖大模型，把命中片段里「与问题最贴近的句子」按片段得分排序后拼成答案。
     *
     * <p>这是降级路径，输出会明确标注「大模型不可用 + 真实原因」，避免用户误以为是模型生成的结论。
     *
     * @param llmError LLM 失败的真实原因（可能为 null）；**不得**再用写死的兜底文案，
     *                 否则「模型名不存在」会被误读成「鉴权失败」
     */
    private String extractiveAnswer(String question, List<RagFlowService.RagHit> hits, int used, String llmError) {
        List<String> terms = tokenize(question);
        StringBuilder sb = new StringBuilder();
        sb.append("大模型当前不可用");
        if (StrUtil.isNotBlank(llmError)) {
            // 用「原因：」而非括号包裹 —— llmError 自身常含括号（如网关原始文案），
            // 直接套一层会变成「（…（HTTP 400 …）…）」这种读起来很吃力的嵌套括号。
            sb.append("。原因：").append(llmError);
        }
        sb.append("。以下为知识库**原文摘录**，未经模型归纳：\n\n");

        // 全部片段先各自挑出最佳句，再按「句子得分」重新排序——
        // 原实现按 hits 顺序取前 4 条，片段 1 若是「半缝长」这类噪声块就会被排到最前。
        List<Object[]> picked = new ArrayList<>();   // [句得分, 句文本, 文档名, 片段序号]
        for (int i = 0; i < used && i < hits.size(); i++) {
            RagFlowService.RagHit h = hits.get(i);
            Object[] best = bestSentenceScored(h.getContent(), terms);
            if (best == null) continue;
            picked.add(new Object[]{best[0], best[1], h.getDocumentName(), i + 1});
        }
        picked.sort((a, b) -> Double.compare((Double) b[0], (Double) a[0]));

        int shown = 0;
        for (Object[] p : picked) {
            String best = (String) p[1];
            // 同一句话不重复列（不同文档常有雷同表述）
            if (sb.indexOf(best.length() > 40 ? best.substring(0, 40) : best) >= 0) continue;
            sb.append("- ").append(best.trim());
            String docName = (String) p[2];
            if (StrUtil.isNotBlank(docName)) sb.append("（").append(docName).append("）");
            sb.append("[片段 ").append(p[3]).append("]\n");
            shown++;
            if (shown >= 4) break;
        }
        if (shown == 0) {
            sb.append("- 命中了 ").append(used).append(" 个片段，但未能抽出与问题直接相关的句子，请展开「引用来源」查看原文。");
        }

        // 追加一句「哪些查询词在知识库里根本不存在」——
        // 用户问「胍胶加量」而库里写的是「清水+KCL」时，这句提示比答案本身更有价值。
        String missing = describeMissingTerms(question, hits, used);
        if (StrUtil.isNotBlank(missing)) {
            sb.append("\n提示：").append(missing);
        }
        return sb.toString();
    }

    /**
     * 找出「问题里提到、但知识库中完全没有」的关键词，用一句话反馈给用户。
     *
     * <p>关键：候选词只用「按停用词切段后的片段」，**不用滑窗产物**。
     * 滑窗会产出「位置在哪」「孔位置在」这类跨词残片，它们本来就不该出现在文档里，
     * 报出来只会误导用户（实测第一版就误报了 3 个残片）。
     */
    private String describeMissingTerms(String question, List<RagFlowService.RagHit> hits, int used) {
        // 收集问题里所有连续汉字段，再按停用词切开，得到语义片段
        List<String> segs = new ArrayList<>();
        java.util.regex.Matcher cm = java.util.regex.Pattern.compile("[\\u4e00-\\u9fa5]+").matcher(question);
        while (cm.find()) {
            for (String seg : splitByStop(cm.group())) {
                if (seg.length() >= 2) segs.add(seg);
            }
        }
        if (segs.isEmpty()) return null;

        StringBuilder all = new StringBuilder();
        for (int i = 0; i < used && i < hits.size(); i++) {
            all.append(hits.get(i).getContent().toLowerCase());
        }
        if (all.length() == 0) return null;
        String corpus = all.toString();

        // 只报「整段都找不到」的，且跳过已被其他更长缺失片段包含的（如「压裂液体系」已报就不再报其内部切片）
        List<String> missing = new ArrayList<>();
        List<String> sorted = new ArrayList<>(segs);
        sorted.sort((a, b) -> b.length() - a.length());
        for (String seg : sorted) {
            if (GENERIC_TERMS.contains(seg)) continue;      // 「控制要求」这类通用词无信息量
            if (segmentCovered(corpus, seg)) continue;
            boolean covered = false;
            for (String m : missing) {
                if (m.contains(seg)) {
                    covered = true;
                    break;
                }
            }
            if (!covered) missing.add(seg);
            if (missing.size() >= 2) break;
        }
        if (missing.isEmpty()) return null;
        return "以下关键词在知识库中未检索到——"
                + String.join("、", missing) + "。知识库里可能没有相关描述，建议换个说法，或确认相关文档已上传。";
    }

    /**
     * 判断一个语义片段在语料里「是否算被覆盖」。
     *
     * <p>不能只做 {@code corpus.contains(seg)}：库里常写「压裂液」而问题写「压裂液体系」，
     * 整段匹配会误判为缺失。这里采用降级匹配——只要片段内**任一 3 字子串**在语料中出现，
     * 就认为该片段已被覆盖；3 字都没有，才算真正缺失（如「胍胶」）。
     */
    private boolean segmentCovered(String corpus, String seg) {
        if (corpus.contains(seg)) return true;
        int len = seg.length();
        if (len <= 3) return false;
        for (int i = 0; i + 3 <= len; i++) {
            if (corpus.contains(seg.substring(i, i + 3))) return true;
        }
        return false;
    }

    /** 在片段里挑出命中查询词最多的一句话（按句号/分号/换行切），返回 [得分, 句子] 或 null */
    private Object[] bestSentenceScored(String content, List<String> terms) {
        Map<String, Double> idf = USED_IDF.get();
        if (StrUtil.isBlank(content)) return null;
        String[] parts = content.split("[。；\\n]");
        String best = null;
        double bestScore = 0;
        for (String p : parts) {
            String s = p.trim();
            if (s.length() < 6) continue;

            // 表头行/分隔行没有信息量：含大量 "|" 或数字占比极低但竖线多的行直接跳过
            int pipes = countOccurrences(s, "|");
            if (pipes >= 2) continue;
            // 纯目录/编号行跳过
            if (s.matches("^[\\d\\s.、,，()（）\\-—]+$")) continue;

            String lower = s.toLowerCase();
            double sc = 0;
            int hit = 0;
            for (String t : terms) {
                if (lower.contains(t)) {
                    hit++;
                    // 权重 = 长度权重 × IDF，与召回归一化，保证抽句与召回看同一批「实词」
                    double w = (t.length() >= 4 ? 2.0 : (t.length() == 3 ? 1.5 : 1.0))
                            * (idf == null ? 1.0 : idf.getOrDefault(t, 0.35));
                    sc += w;
                }
            }
            if (hit == 0) continue;
            // 多词共现的句子明显更贴题（如同时含「压裂液」和「选型」）
            if (hit >= 3) sc += 1.5;
            // 长度适中（30~200 字）的句子更像「有效答案句」
            int len = s.length();
            if (len >= 30 && len <= 200) sc += 1.0;
            if (len > 300) sc -= 1.5;

            if (sc > bestScore) {
                bestScore = sc;
                best = s;
            }
        }
        if (best == null) return null;
        if (best.length() > 220) best = best.substring(0, 220) + "…";
        return new Object[]{bestScore, best};
    }

    /** 在片段里挑出命中查询词最多的一句话（按句号/分号/换行切） */
    private String bestSentence(String content, List<String> terms) {
        Object[] r = bestSentenceScored(content, terms);
        return r == null ? null : (String) r[1];
    }

    /* ============================================================
     *  召回
     * ============================================================ */

    /**
     * 召回：优先向量检索，不可用/无结果时降级本地检索。
     */
    public List<RagFlowService.RagHit> retrieve(String datasetId, String question) {
        return retrieve(java.util.Collections.singletonList(datasetId), question);
    }

    /**
     * 召回（单库/多库统一入口）。
     *
     * <p>多库时把 {@code datasetIds} 整体交给 RagFlow，由服务端统一排序取 TopK ——
     * 不是「每库各取 TopK 再合并」，那样会让小库挤掉大库的高分片段。
     */
    public List<RagFlowService.RagHit> retrieve(List<String> datasetIds, String question) {
        if (datasetIds == null || datasetIds.isEmpty()) return Collections.emptyList();
        if (ragFlowService.isVectorRetrievalEnabled()) {
            try {
                List<RagFlowService.RagHit> vec =
                        ragFlowService.retrieveByVector(datasetIds, question, Math.max(topK, 8));
                if (!vec.isEmpty()) {
                    log.info("知识库问答走 RagFlow 向量检索，库数={}，命中 {} 块", datasetIds.size(), vec.size());
                    return vec;
                }
            } catch (Exception e) {
                log.warn("向量检索失败，降级本地检索: {}", e.getMessage());
            }
        }
        // 本地检索只支持单库（要逐库下载全文、切块，多库成本过高）；
        // 跨库场景下列表里第一个通常是内容最丰富的库，作为兜底足够。
        return retrieveLocal(datasetIds.get(0), question);
    }

    /**
     * 本地检索：把知识库文档切块后按「查询词命中率」排序。
     *
     * <p>打分 = 0.65 × 查询词覆盖率 + 0.35 × 命中密度，
     * 同时对「整串问题原文出现」给额外加分——中文专业问句往往是「名词短语 + 疑问词」，
     * 关键词命中比向量余弦更稳。
     */
    private List<RagFlowService.RagHit> retrieveLocal(String datasetId, String question) {
        List<Chunk> chunks = getChunks(datasetId);
        if (chunks.isEmpty()) return Collections.emptyList();

        List<String> terms = tokenize(question);
        String qLower = question.toLowerCase();
        USED_TERMS.set(terms);

        Map<String, Double> idf = computeIdf(chunks, terms);
        USED_IDF.set(idf);

        List<Score> scored = new ArrayList<>();
        for (Chunk c : chunks) {
            double s = score(c.lower, qLower, terms, idf);
            if (s > 0) scored.add(new Score(c, s));
        }

        // 兜底：整句词全部落空（例如问的名词库里根本没有，如「胍胶」）时，
        // 退到「最长 1~2 个词」做一次弱召回，让用户至少看到库里实际写了什么
        // （库里写的是「清水+0.5%KCL」而非「胍胶」），而不是直接回「没找到」。
        boolean weak = false;
        if (scored.isEmpty()) {
            List<String> core = new ArrayList<>();
            for (String t : terms) {
                if (core.size() >= 2) break;
                core.add(t);
            }
            for (Chunk c : chunks) {
                for (String t : core) {
                    if (c.lower.contains(t)) {
                        scored.add(new Score(c, 0.05));
                        break;
                    }
                }
            }
            weak = !scored.isEmpty();
            if (weak) {
                log.info("主检索 0 命中，用弱召回兜底（词：{}），命中 {} 块", core, scored.size());
                USED_TERMS.set(core);
            }
        }
        WEAK_MATCH.set(weak);

        scored.sort(Comparator.comparingDouble((Score x) -> x.score).reversed());

        List<RagFlowService.RagHit> out = new ArrayList<>();
        Set<String> dedup = new HashSet<>();
        for (Score sc : scored) {
            if (out.size() >= Math.max(topK, 8)) break;
            // 同文档同开头视为重复块，跳过
            String key = sc.chunk.documentId + "#" + sc.chunk.text.substring(0, Math.min(40, sc.chunk.text.length()));
            if (!dedup.add(key)) continue;
            RagFlowService.RagHit h = new RagFlowService.RagHit();
            h.setContent(sc.chunk.text.trim());
            h.setDocumentName(sc.chunk.documentName);
            h.setDocumentId(sc.chunk.documentId);
            h.setSimilarity(Math.min(1d, sc.score));
            h.setSource("local");
            out.add(h);
        }
        log.info("知识库问答走本地检索（{} 块 / {} 份文档），命中 {}", chunks.size(),
                cache.get(datasetId) == null ? 0 : cache.get(datasetId).docCount, out.size());
        return out;
    }

    private static class Score {
        final Chunk chunk;
        final double score;

        Score(Chunk c, double s) {
            this.chunk = c;
            this.score = s;
        }
    }

    /**
     * 计算检索词的 IDF 权重。
     *
     * <p>关键作用：把「压裂液」这种高频实词抬起来，把「压裂液类」「型是」「液体系一」
     * 这种只因为滑窗才产生的跨词噪声压下去——它们通常在知识库里只出现 0~1 次，
     * IDF 极低，自然失去话语权。
     *
     * <p>公式：{@code idf = ln(1 + N / (1 + df))}，N = 片段总数，df = 含该词的片段数。
     * 再做 0.35~1.6 的截断，避免极罕见词（df=0，实际未命中）权重过高。
     *
     * @return term → idf 权重；未在库中出现的词给最小值 0.35
     */
    private Map<String, Double> computeIdf(List<Chunk> chunks, List<String> terms) {
        Map<String, Double> idf = new java.util.HashMap<>();
        int n = chunks.size();
        for (String t : terms) {
            int df = 0;
            for (Chunk c : chunks) {
                if (c.lower.contains(t)) df++;
            }
            double v = Math.log(1.0 + (double) n / (1.0 + df));
            idf.put(t, Math.max(0.35, Math.min(1.6, v)));
        }
        return idf;
    }

    private double score(String lower, String qLower, List<String> terms, Map<String, Double> idf) {
        if (lower.isEmpty() || terms.isEmpty()) return 0;
        int hit = 0;
        double density = 0;
        double weightSum = 0;
        double matchedWeight = 0;
        for (String t : terms) {
            // 词权重 = 长度权重 × IDF：长词有区分度，同时在库里高频出现的词更可信
            double w = (t.length() >= 3 ? 1.6 : 1.0) * (idf == null ? 1.0 : idf.getOrDefault(t, 0.35));
            weightSum += w;
            int n = countOccurrences(lower, t);
            if (n > 0) {
                hit++;
                // 单块内出现次数做对数压缩：出现 5 次和 10 次不应差 2 倍
                double tf = 1.0 + Math.log(n);
                density += tf * w;
                matchedWeight += w;
            }
        }
        if (hit == 0) return 0;

        // 覆盖率 = 命中词权重 / 全部查询词权重。
        // 分母只取「权重前 6 的量级」，避免长问句词数过多把覆盖率压到接近 0。
        double denom = Math.min(weightSum, 6.0);
        double coverage = Math.min(1.0, matchedWeight / denom);
        double dens = Math.min(1d, density / Math.max(2.0, denom));
        double s = 0.7 * coverage + 0.3 * dens;
        if (qLower.length() >= 4 && lower.contains(qLower)) s += 0.25;
        return s;
    }

    private static int countOccurrences(String text, String sub) {
        if (sub.isEmpty()) return 0;
        int n = 0;
        int i = 0;
        while ((i = text.indexOf(sub, i)) >= 0) {
            n++;
            i += sub.length();
        }
        return n;
    }

    /**
     * 中文分词退化方案：不做通用分词，只用「停用词切段 + 段内 2~4 字滑窗」抽候选词。
     *
     * <p>关键点：<b>必须先在停用词处把问句断开</b>，再在每段内部滑窗。
     * 否则「压裂液体系一般怎么选型」会滑出「液体系一」「般怎么选」「么选型」这类
     * 跨词边界的噪声——它们既不含疑问词（躲过 {@link #containsStop}），
     * 又会把「压裂液」「选型」等真实词从检索词里挤掉，最终导致 0 命中。
     *
     * <p>同一段内保留全部 2~4 字组合（因为「压裂液体系」里「压裂液」和「体系」
     * 都可能出现在文档中），但用「被更长的同段词包含则跳过」做裁剪。
     */    static List<String> tokenize(String question) {
        Set<String> out = new LinkedHashSet<>();
        if (StrUtil.isBlank(question)) return new ArrayList<>(out);

        // 1) 英文/数字词（如 HPF、0.45、2.5-3.0）
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("[A-Za-z][A-Za-z0-9_\\-]{1,20}|\\d+(?:\\.\\d+)?")
                .matcher(question);
        while (m.find()) {
            String w = m.group().toLowerCase();
            if (w.length() >= 2) out.add(w);
        }

        // 2) 汉字串先按「疑问词/停用词」切段，再在段内滑窗
        java.util.regex.Matcher cm = java.util.regex.Pattern.compile("[\\u4e00-\\u9fa5]+").matcher(question);
        List<String> runs = new ArrayList<>();
        while (cm.find()) {
            for (String seg : splitByStop(cm.group())) {
                if (StrUtil.isNotBlank(seg)) runs.add(seg);
            }
        }

        for (String run : runs) {
            int n = run.length();
            if (n < 2) continue;
            // 单段内的候选：4 字 > 3 字 > 2 字，长词优先。
            // 注意这里**不**做「被长词包含就丢弃」——中文里长词和其内嵌短词都可能
            // 单独出现在文档中（文档写「压裂液」，问题问「压裂液体系」；
            // 文档写「胍胶」，问题问「胍胶加量」），短词全部丢掉会直接漏召回。
            // 只做同段内完全去重，靠后面的加权让长词自然占更高比重。
            for (int len = Math.min(4, n); len >= 2; len--) {
                for (int i = 0; i + len <= n; i++) {
                    String t = run.substring(i, i + len);
                    if (containsStop(t)) continue;
                    out.add(t);
                }
            }
        }

        // 3) 截断：每段各取「前 8 个（长词优先）」，不做全局截断。
        //    全局按长度排序再截断会先把所有 4 字噪声词塞满名额、把「压裂液」
        //    「选型」「胍胶」这些真正命中的 2 字词全部挤掉——这正是长问句 0 命中的元凶。
        List<String> all = new ArrayList<>(out);
        if (all.size() <= 24) return all;
        List<String> picked = new ArrayList<>();
        for (String run : runs) {
            int taken = 0;
            for (int len = Math.min(4, run.length()); len >= 2 && taken < 8; len--) {
                for (int i = 0; i + len <= run.length() && taken < 8; i++) {
                    String t = run.substring(i, i + len);
                    if (containsStop(t) || picked.contains(t)) continue;
                    picked.add(t);
                    taken++;
                }
            }
        }
        return picked;
    }

    /**
     * 按停用词把一段连续汉字切成若干片段。
     *
     * <p>例：「压裂液体系一般怎么选型」→ {@code ["压裂液体系", "选型"]}。
     * 单字片段（长度 1）会被丢弃——它们没有检索价值。
     */
    private static List<String> splitByStop(String run) {
        List<String> segs = new ArrayList<>();
        if (StrUtil.isBlank(run)) return segs;
        // 贪心匹配最长的停用词，避免「怎么」被「怎」抢先切开
        List<String> stops = new ArrayList<>(STOP);
        stops.sort((a, b) -> b.length() - a.length());

        StringBuilder buf = new StringBuilder();
        int i = 0;
        while (i < run.length()) {
            String matched = null;
            for (String s : stops) {
                if (run.startsWith(s, i)) {
                    matched = s;
                    break;
                }
            }
            // 多字停用词不命中时，再看单字分隔符（「的/是/在」…）
            if (matched == null && SEG_DELIMS.contains(String.valueOf(run.charAt(i)))) {
                matched = String.valueOf(run.charAt(i));
            }
            if (matched != null) {
                if (buf.length() >= 2) segs.add(buf.toString());
                buf.setLength(0);
                i += matched.length();
            } else {
                buf.append(run.charAt(i));
                i++;
            }
        }
        if (buf.length() >= 2) segs.add(buf.toString());
        return segs;
    }

    private static final Set<String> STOP = new HashSet<>(java.util.Arrays.asList(
            "什么", "怎么", "如何", "为何", "哪些", "哪个", "多少", "是否", "可以", "能否",
            "请问", "帮我", "一下", "介绍", "说明", "告诉", "有没有", "以及", "还有", "这个",
            "那个", "我们", "你们", "他们", "一般", "通常", "主要", "具体", "相关", "以及",
            "的话", "时候", "情况", "问题", "方面", "内容", "进行", "使用", "采用", "需要"
    ));

    /**
     * 单字分隔符：只在 {@link #splitByStop} 里作为断句点使用。
     *
     * <p>为什么不放进 {@link #STOP}：`STOP` 还用于「词里夹带停用词就丢弃」的判断，
     * 若把「的/是/在」放进去，「射孔位置在哪」会被整词丢弃，反而更糟。
     */
    private static final Set<String> SEG_DELIMS = new HashSet<>(java.util.Arrays.asList(
            "的", "了", "是", "在", "有", "和", "与", "及", "或", "把", "被", "对", "从",
            "为", "以", "就", "也", "都", "还", "个", "些", "吗", "呢", "啊"
    ));

    /**
     * 通用/抽象词：不作为「知识库缺失关键词」上报。
     *
     * <p>这类词在任何文档里都未必原样出现（文档写「要求排量大于 600L/min」，
     * 用户问「控制要求是什么」），报出来会让提示变成噪音。
     */
    private static final Set<String> GENERIC_TERMS = new HashSet<>(java.util.Arrays.asList(
            "控制要求", "设计要求", "技术要求", "具体要求", "参数要求", "相关规定", "指标要求",
            "怎么选型", "选型原则", "选型依据", "一般做法", "标准做法"
    ));

    /** 词中是否夹带停用词（如「般怎么选」含「怎么」） */
    private static boolean containsStop(String t) {
        for (String s : STOP) {
            if (t.contains(s)) return true;
        }
        return false;
    }

    /** 取（并缓存）某知识库的全部切块 */
    private List<Chunk> getChunks(String datasetId) {
        CachedChunks cc = cache.get(datasetId);
        // 缓存 10 分钟：知识库变更频率低，问答要快
        if (cc != null && System.currentTimeMillis() - cc.ts < 10 * 60 * 1000L) {
            return cc.chunks;
        }
        List<RagFlowService.DocumentText> docs = ragFlowService.loadDocumentTexts(datasetId, maxDocs);
        List<Chunk> chunks = new ArrayList<>();
        for (RagFlowService.DocumentText d : docs) {
            for (String piece : RagFlowService.chunk(d.getText(), chunkSize, chunkOverlap)) {
                if (StrUtil.isBlank(piece)) continue;
                Chunk c = new Chunk();
                c.documentId = d.getDocumentId();
                c.documentName = d.getDocumentName();
                c.text = piece;
                c.lower = piece.toLowerCase();
                chunks.add(c);
            }
        }
        cache.put(datasetId, new CachedChunks(chunks, docs.size()));
        log.info("知识库 {} 载入 {} 份文档、{} 个片段（本地检索缓存 10 分钟）", datasetId, docs.size(), chunks.size());
        return chunks;
    }

    /** 清空缓存（上传/删除文档后调用） */
    public void evictCache(String datasetId) {
        if (StrUtil.isBlank(datasetId)) {
            cache.clear();
            suggestCacheValue.clear();
            suggestCacheStamp.clear();
        } else {
            cache.remove(datasetId);
            // 推荐问题缓存 key 是 datasetId#limit，限 1~8 条，逐个清掉即可
            for (int i = 1; i <= 8; i++) {
                suggestCacheValue.remove(datasetId + "#" + i);
                suggestCacheStamp.remove(datasetId + "#" + i);
            }
        }
    }

    /* ============================================================
     *  Prompt
     * ============================================================ */

    private String buildSystemPrompt() {
        return "你是华北油田压裂工程领域的知识库问答助手，服务对象是压裂设计工程师。\n"
                + "\n"
                + "回答规则（必须严格遵守）：\n"
                + "1. 只依据下方给定的【知识库片段】回答，禁止使用片段之外的知识、禁止编造数据；\n"
                + "2. 每个关键结论后用方括号标注来源片段编号，例如「胍胶体系占比 0.35%[片段 2]」；\n"
                + "3. 如果片段中没有足够信息，直接回答「知识库中未找到相关内容」，并说明缺少什么信息，不要猜；\n"
                + "4. 涉及参数、数值、井号、层位时，务必原样引用片段中的写法，不要改写或换算；\n"
                + "5. 用简体中文，结构化输出（短段落 + 必要时用「-」列表），不要写客套话和开场白；\n"
                + "6. 若多个片段对同一问题给出不同数值，要并列呈现并指出差异来源。";
    }

    private String buildUserPrompt(String question, String context, List<Map<String, String>> history) {
        StringBuilder sb = new StringBuilder();
        if (history != null && !history.isEmpty()) {
            sb.append("【历史对话】\n");
            int from = Math.max(0, history.size() - 6);
            for (int i = from; i < history.size(); i++) {
                Map<String, String> h = history.get(i);
                if (h == null) continue;
                String role = h.get("role");
                String content = h.get("content");
                if (StrUtil.isBlank(content)) continue;
                sb.append("assistant".equals(role) ? "助手：" : "用户：").append(content.trim()).append('\n');
            }
            sb.append('\n');
        }
        sb.append("【知识库片段】\n").append(context).append('\n');
        sb.append("【问题】\n").append(question.trim()).append('\n');
        sb.append("\n请按要求作答。");
        return sb.toString();
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    private String datasetName(String datasetId) {
        try {
            for (RagFlowService.RagDataset d : ragFlowService.listDatasets()) {
                if (datasetId.equals(d.getId())) return safe(d.getName());
            }
        } catch (Exception ignored) {
        }
        return "知识库";
    }

    /**
     * 推荐问题结果缓存：key = datasetId 或 {@link #ALL_SCOPE}，后缀 #limit。
     *
     * <p>为什么要缓存：生成一次要枚举全库文档名（十几页 HTTP）。而浮窗每次打开
     * （以及切换到「全部知识库」再切回来）都会请求一次，不缓存就是反复付费。
     * 知识库内容变化不频繁，10 分钟粒度足够；过期后自动重算。
     */
    private final Map<String, long[]> suggestCacheStamp = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, List<String>> suggestCacheValue = new java.util.concurrent.ConcurrentHashMap<>();

    /** 推荐问题缓存有效期（毫秒） */
    @Value("${ragflow.suggest-cache-ms:600000}")
    private long suggestCacheMs;

    /* ============================================================
     *  推荐问题（不再硬编码）
     * ============================================================ */

    /**
     * 按知识库真实内容生成「你可以问」的示例问题。
     *
     * <p><b>为什么要动态生成</b>：原先浮窗里 4 条示例问题是前端写死的
     * （「压裂液体系一般怎么选型？」等）。一旦知识库换成钻井/地质内容，
     * 用户点一下必然答「未找到相关内容」—— 示例问题本身在误导用户。
     * 现在从**库里真实存在的文档名 + 文档正文高频专业词**推导，问的一定有内容可答。
     *
     * <p><b>生成规则</b>（纯规则、不调 LLM，保证秒回且零成本）：
     * <ol>
     *   <li><b>按文档名</b>：取文档数最多的几个「井号」造问，如「临华5X 井的压裂设计内容有哪些」</li>
     *   <li><b>按主题词</b>：从正文里挑出高频专业词（压裂液、支撑剂、射孔、井底流压…），
     *       配成「X 有哪些要求 / 怎么确定」</li>
     *   <li><b>兜底</b>：内容太少时给「这个知识库包含哪些内容」这类通用问句</li>
     * </ol>
     *
     * @param datasetId   指定库；为空且 allDatasets=true 时统计全部库
     * @param allDatasets 是否跨全部库
     * @param limit       最多返回几条
     */
    public List<String> suggestQuestions(String datasetId, boolean allDatasets, int limit) {
        long t0 = System.currentTimeMillis();
        int max = limit <= 0 ? 4 : Math.min(limit, 8);

        List<String> dsIds;
        String label;
        String cacheKey;
        if (allDatasets && StrUtil.isBlank(datasetId)) {
            dsIds = ragFlowService.resolveAllDatasetIds();
            label = "全部知识库";
            cacheKey = ALL_SCOPE;
        } else {
            String ds = StrUtil.isBlank(datasetId) ? ragFlowService.resolveWorkbenchDatasetId() : datasetId.trim();
            dsIds = Collections.singletonList(ds);
            label = datasetName(ds);
            cacheKey = ds;
        }
        cacheKey = cacheKey + "#" + max;

        // 命中缓存直接返回（浮窗每次打开都会问一次，不缓存等于每次重算）
        long[] stamp = suggestCacheStamp.get(cacheKey);
        List<String> cached = suggestCacheValue.get(cacheKey);
        if (stamp != null && cached != null && System.currentTimeMillis() - stamp[0] < suggestCacheMs) {
            return new ArrayList<>(cached);
        }

        List<String> result = computeSuggestions(dsIds, label, max, t0);
        suggestCacheValue.put(cacheKey, new ArrayList<>(result));
        suggestCacheStamp.put(cacheKey, new long[]{System.currentTimeMillis()});
        return result;
    }

    private List<String> computeSuggestions(List<String> dsIds, String label, int max, long t0) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        // ---- ① 全量文档元数据（廉价，一次取齐）----
        // 🔴 踩过的坑：最初只抓每个库「前 30 份」文档名做统计，结果推荐出「压裂有哪些要求？」，
        //    而该库 278 份里压裂类只有 2 份——因为文档列表按上传时间倒序，
        //    最近上传的恰好是压裂/集输类，抽样前 N 份等于看了个「最新上传榜单」，不是「库的整体画像」。
        //    必须全量遍历，否则统计口径本身就是错的。
        // 按库分桶：跨库时记录「这个词在哪些库出现过」，
        // 否则 278 份的河套库会把 3 份的集输库完全淹没，切到「全部知识库」看到的题和单库一模一样。
        Map<String, List<String>> namesByDs = new LinkedHashMap<>();
        List<String> allNames = new ArrayList<>();
        for (String id : dsIds) {
            List<String> mine = new ArrayList<>();
            int chunks = 0;
            try {
                for (RagFlowService.RagDocument d : ragFlowService.listAllDocuments(id, suggestMaxDocs)) {
                    if (d.getName() != null) mine.add(d.getName());
                    if (d.getChunkCount() != null) chunks += d.getChunkCount();
                }
            } catch (Exception e) {
                log.debug("推荐问题：读库 {} 文档名失败: {}", id, e.getMessage());
            }
            // 🔴 只按「有没有文档」判定会推荐出问不出来的题：
            //   压裂库有 12 份文档但 chunk_count=0（解析失败，Embedding 模型绑不上），
            //   工程知识库 1 份也全为 0 —— 这类库检索结果恒为空。
            //   若按文档名统计，「压裂」在该库里占比 100%，会被推成首选题，
            //   用户点了必然得到「未找到相关内容」。所以必须用 chunk 数把空库剔掉。
            if (chunks <= 0) {
                log.debug("推荐问题：跳过空库 {}（文档 {} 份但 chunk=0，检索恒空）", id, mine.size());
                continue;
            }
            if (!mine.isEmpty()) {
                namesByDs.put(id, mine);
                allNames.addAll(mine);
            }
            if (allNames.size() >= suggestMaxDocs) break;
        }
        if (allNames.isEmpty()) {
            log.info("推荐问题：{} 无任何文档可读，退回通用兜底", label);
            return genericQuestions(label, max);
        }

        // ---- ② 井号：出现在几个文档里（df 高的才是这个库的主力井）----
        // 井号必须「后面紧跟井/设计/地质/钻井/录井/工程/资料/轨迹/任务书…」，
        // 否则「评价表2025」「方案2024」这类年份会被误判成井号（实测踩坑：
        // 旧正则把「扎格8X井圈闭评价表2025.xls」里的「评价表202」当成了一口井）。
        Map<String, Integer> wellDf = new LinkedHashMap<>();
        for (String name : allNames) {
            Set<String> hit = new LinkedHashSet<>();
            java.util.regex.Matcher m = WELL_PATTERN.matcher(name);
            while (m.find()) {
                hit.add(m.group(1));
            }
            for (String w : hit) wellDf.merge(w, 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> wells = new ArrayList<>(wellDf.entrySet());
        // 只保留 df>=2 的井（同一个井号至少出现在两份文档里才算真井），且最多取 2 口
        wells.removeIf(e -> e.getValue() < 2);
        wells.sort((a, b) -> b.getValue() - a.getValue());
        for (int i = 0; i < wells.size() && i < 2; i++) {
            addQuestion(out, seen, wells.get(i).getKey() + " 井的设计要点有哪些？");
        }

        // ---- ③ 主题统计：只读文档名，不下载正文 ----
        //
        // 🔴 这里有过一次完整的失败尝试，记下来免得后人重走：
        //   为了「真正按内容统计」，试过下载文档正文做词频统计。实测数据：
        //     · 30 份样本（等间隔抽样，覆盖全部上传时间）单次耗时 77s
        //     · 单份 PDF 下载+解析约 2.5s，30 份就是 75s — 结论：这条路在同步接口里不可能走通
        //     · 而且下载 30 份、命中主题 27 个，与只看文档名的结论几乎一样
        //   再看文档名本身的判别力（河套库 278 份实测）：
        //     地质 122 / 设计 79 / 井位 61 / 圈闭 51 / 评价 35 / 任务书 32 / 钻井 13 / 压裂 2
        //   → 文档名已经完整刻画了「这个库在讲什么」，下载正文不带来任何新信息，只带来 75s 延迟。
        //   ⇒ 最终只统计文档名：一次 HTTP 取齐全量元数据，实测 0.3s，比抽样正文快 250 倍。
        //
        //
        // 🔴 阈值必须「按库内比例」判，不能「按总文档数比例」判 —— 这是踩过的第二个坑：
        //   最初写的是 minDf = ceil(n * 0.1)，单库 278 份 → 28，看着没问题；
        //   但切到「全部知识库」n=329 → minDf=33，于是
        //     · 二连盆地 25 份、集输库 3 份、测试库 10 份里任何独有主题（集输/腐蚀/管线）
        //       最高 df 也不过 25，永远进不了候选集合 → 全部知识库的题与单库一模一样。
        //   改成「在任一库内占比达标即可入选」，小库的专有主题才有出头机会：
        //     集输 在 3 份的集输库里出现 3 次 → 库内占比 1.0 → 入选（哪怕它全局 df=3）。
        int n = allNames.size();
        List<TopicStat> topics = new ArrayList<>();
        for (String kw : KNOWLEDGE_KEYWORDS) {
            int df = 0;
            for (String name : allNames) {
                if (name.contains(kw)) df++;
            }
            if (df == 0) continue;

            // 逐库统计：该词在每个库里命中多少份、占该库多少比例；
            // 同时顺手判定「是否在某个库内已是主题」（小库专有词靠这个入选）
            int dsHit = 0;
            double bestRatio = 0.0;
            String bestDs = null;
            boolean localOk = false;
            for (Map.Entry<String, List<String>> e : namesByDs.entrySet()) {
                List<String> mine = e.getValue();
                int hit = 0;
                for (String name : mine) {
                    if (name.contains(kw)) hit++;
                }
                if (hit == 0) continue;
                dsHit++;
                double r = hit * 1.0 / mine.size();
                if (r > bestRatio) {
                    bestRatio = r;
                    bestDs = e.getKey();
                }
                if (hit >= minDfFor(mine.size())) localOk = true;
            }

            // 入选条件：在「全局」或「某一个库内」占到足够比例
            boolean globalOk = df >= minDfFor(n);
            if (!globalOk && !localOk) continue;

            topics.add(new TopicStat(kw, df, bestRatio, dsHit, bestDs));
        }
        // 排序：覆盖库数 → 加权占比 → 全局 df → 词性。
        //
        // 「加权占比」而非裸占比：裸 ratio 会被极小分母骗到——
        // 集输库 3 份里命中 2 份 = 0.67，比河套库 278 份里命中 146 份的 0.53 还高，
        // 于是 2 份文档就把 146 份文档压下去。用 ratio * log(1+df) 兼顾「比例」与「分量」。
        topics.sort((a, b) -> {
            int c = Integer.compare(b.dsHit, a.dsHit);
            if (c != 0) return c;
            c = Double.compare(b.score(), a.score());
            if (c != 0) return c;
            c = Integer.compare(b.df, a.df);
            if (c != 0) return c;
            return Integer.compare(typeRank(a.word), typeRank(b.word));
        });
        log.debug("推荐问题：{} 文档 {} 份（{} 个库），候选主题 {}/{}，明细 {}",
                label, n, namesByDs.size(), topics.size(), KNOWLEDGE_KEYWORDS.size(),
                topics.stream().limit(10)
                        .map(t -> t.word + "=df" + t.df + "/r" + String.format("%.2f", t.ratio)
                                + "/sc" + String.format("%.2f", t.score()) + "/ds" + t.dsHit)
                        .collect(java.util.stream.Collectors.joining(",")));

        // ---- ④ 选词：单库走「按分排序」，多库走「按库轮流 + 按分排序」----
        //
        // 🔴 这里是整段逻辑最反直觉的地方，值得写清楚：
        //   只靠排序永远解决不了「全部知识库」的问题。实测数据（4 个有内容的库）：
        //     ds3 = 地质            ← 只有它覆盖 3 个库
        //     ds2 = 地质设计/井位/论证书/圈闭/储量/评价/圈闭评价/任务书  ← 8 个词挤在第二档
        //   排序首键是 dsHit，于是 9 个候选天然裂成 [地质] 和 [其余 8 个] 两段，
        //   第二段内部按 score 排，前 6 名还是河套库那几个词 —— 最终结果与单库完全一致。
        //   问题不在排序，在「取前 N」这个动作本身：它天然被大库支配。
        //   ⇒ 改成「每个库轮流拿一个自己的招牌词」，全部知识库才是各家的并集。
        List<String> picked = new ArrayList<>();
        if (namesByDs.size() > 1) {
            // 按库分桶：一个词归到「它占比最高的那个库」名下
            Map<String, List<TopicStat>> byDs = new LinkedHashMap<>();
            for (TopicStat t : topics) {
                if (t.bestDs == null) continue;
                byDs.computeIfAbsent(t.bestDs, k -> new ArrayList<>()).add(t);
            }
            // 大库优先（文档多的库代表性更强），保证轮流从最有分量的库开始
            List<String> dsOrder = new ArrayList<>(byDs.keySet());
            dsOrder.sort((a, b) -> Integer.compare(
                    namesByDs.get(b).size(), namesByDs.get(a).size()));

            // 轮次制：第 1 轮每库出 1 个词，第 2 轮再每库出 1 个……直到凑满 max
            boolean progress = true;
            for (int round = 0; round < max && picked.size() < max && progress; round++) {
                progress = false;
                for (String ds : dsOrder) {
                    if (picked.size() >= max) break;
                    List<TopicStat> bucket = byDs.get(ds);
                    if (bucket == null) continue;
                    while (!bucket.isEmpty()) {
                        TopicStat t = bucket.remove(0); // 桶内已按 score 降序（继承 topics 排序）
                        if (isFamilyCovered(picked, t.word)) continue;
                        picked.add(t.word);
                        progress = true;
                        break;
                    }
                }
            }
        } else {
            // 单库：没有「跨库」可言，纯按 score 取前 max
            for (TopicStat t : topics) {
                if (picked.size() >= max) break;
                if (isFamilyCovered(picked, t.word)) continue;
                picked.add(t.word);
            }
        }

        for (String kw : picked) {
            if (out.size() >= max) break;
            addQuestion(out, seen, String.format(templateFor(kw), kw));
        }

        // ---- ④ 兜底 ----
        for (String f : genericQuestions(label, max)) {
            if (out.size() >= max) break;
            addQuestion(out, seen, f);
        }

        log.info("推荐问题生成完成：库={} 文档={} 耗时={}ms 结果={}",
                label, n, System.currentTimeMillis() - t0, out);
        return out.size() > max ? out.subList(0, max) : out;
    }

    /**
     * 同族词是否已被占位（「压裂」与「压裂液」、「地质」与「地质设计」）。
     *
     * <p>不去重会出现「压裂有哪些要求？压裂液有哪些要求？」连着两条，
     * 占掉一半浮窗位置却只覆盖一个话题。
     */
    private static boolean isFamilyCovered(List<String> picked, String word) {
        for (String p : picked) {
            if (p.contains(word) || word.contains(p)) return true;
        }
        return false;
    }

    /** 主题词统计项 */
    private static class TopicStat {
        final String word;
        /** 该词命中的文档总数（跨全部库） */
        final int df;
        /** 该词在**某一个库内**的最高占比（不是全局占比） */
        final double ratio;
        /** 该词在几个不同的知识库里出现过（跨库均衡排序用） */
        final int dsHit;
        /** 该词占比最高的那个库（按库分桶轮流取词时用） */
        final String bestDs;

        TopicStat(String word, int df, double ratio, int dsHit, String bestDs) {
            this.word = word;
            this.df = df;
            this.ratio = ratio;
            this.dsHit = dsHit;
            this.bestDs = bestDs;
        }

        /**
         * 排序打分：库内占比 × log(1+全局命中数)。
         *
         * <p>为什么要乘 log(1+df) 而不是直接用 ratio：见调用处的注释——
         * 裸占比会让「3 份里命中 2 份」（0.67）压过「278 份里命中 146 份」（0.53），
         * 相当于用 2 份文档否掉 146 份文档的统计结论。
         */
        double score() {
            return ratio * Math.log1p(df);
        }
    }

    /**
     * 计算「命中多少份文档」才算该库的主题词。
     *
     * <p>按给定文档数（= 某一个库的份数）的 10% 取整，小库按比例放宽。
     * 之所以做成方法、接受 {@code size} 参数，是因为它要同时服务于
     * 「全局 n」和「某一个库的 n」两种口径 —— 只按全局算会把小库的专有主题全灭掉。
     *
     * <p><b>小库为什么允许「1 份即成立」</b>：
     * 集输库只有 3 份（油气集输 / 地面分离 / 生产动态·举升），
     * 若要求命中 2 份（67%），则「集输」「举升」都只有 1 份命中 → 全灭，
     * 于是「全部知识库」里永远问不到集输相关的问题 —— 而这个库存在的意义
     * 恰恰就是这几份。文档数少的库不能套用比例阈值，1 份也该算数。
     */
    private static int minDfFor(int size) {
        if (size <= 10) return 1;          // 小库：命中 1 份就可代表该库
        return Math.max(2, (int) Math.ceil(size * 0.1));
    }

    /**
     * 按术语类型挑问句模板。
     *
     * <p>统一用「X 有哪些要求？」会显得机械且语义错位——
     * 「井位有哪些要求」「地质有哪些要求」都不像人话，
     * 「井位怎么部署」「地质条件怎么样」才对。按后缀分类，让问题读起来像业务人员会问的。
     */
    private static String templateFor(String kw) {
        // 文档体裁词 → 问它讲什么
        if (kw.endsWith("设计") || kw.endsWith("任务书") || kw.endsWith("论证书")
                || kw.endsWith("资料") || kw.endsWith("报告")) {
            return "%s一般包含哪些内容？";
        }
        // 评价类 → 问方法/标准
        if (kw.contains("评价") || kw.endsWith("分析")) return "%s的依据和标准是什么？";
        // 数值参数类 → 问取值
        if (kw.endsWith("参数") || kw.endsWith("压力") || kw.endsWith("深度")
                || kw.endsWith("强度") || kw.endsWith("含量") || kw.endsWith("率")
                || kw.endsWith("储量") || kw.endsWith("孔隙度") || kw.endsWith("饱和度")) {
            return "%s一般取什么值？";
        }
        // 学科/领域词 → 问该领域的关注点（「地质有哪些要求」不成立，「地质上要关注什么」成立）
        if ("地质".equals(kw) || "构造".equals(kw) || "储层".equals(kw) || "录井".equals(kw)
                || "测井".equals(kw) || "油藏".equals(kw) || "集输".equals(kw)) {
            return "%s方面需要关注哪些内容？";
        }
        // 位置/部署类
        if (kw.endsWith("井位") || kw.endsWith("轨迹") || kw.endsWith("结构")) {
            return "%s是怎么确定的？";
        }
        return "%s有哪些要求？";
    }

    /** 术语优先级：0=工艺/主题词（最想推荐），1=文档体裁词 */
    private static int typeRank(String kw) {
        // 体裁词放后面：先问「井位怎么确定」，再问「地质设计包含什么」，
        // 否则「XX设计包含哪些内容」会把真正有信息量的工艺术语挤掉。
        return isGenreWord(kw) ? 1 : 0;
    }

    private static boolean isGenreWord(String kw) {
        return kw.endsWith("设计") || kw.endsWith("报告") || kw.endsWith("任务书")
                || kw.endsWith("论证书") || kw.endsWith("资料");
    }

    /** 无正文可用时的通用问句（此时只能问「有哪些内容」，绝不能假装知道库的主题） */
    private List<String> genericQuestions(String label, int max) {
        String[] arr = {
            label + "里都包含哪些内容？",
            "这些文档涉及哪些井和区块？",
            "关键的技术参数有哪些？",
            "有哪些施工要求需要注意？"
        };
        List<String> out = new ArrayList<>();
        for (String s : arr) {
            if (out.size() >= max) break;
            out.add(s);
        }
        return out;
    }

    private void addQuestion(List<String> out, Set<String> seen, String q) {
        if (q == null) return;
        String s = q.trim();
        if (s.isEmpty() || seen.contains(s)) return;
        seen.add(s);
        out.add(s);
    }

    /**
     * 井号：中文前缀 1~3 字 + 数字 1~3 位 + 可选 X，且**后面必须紧跟井/业务词**。
     *
     * <p>「后面必须跟业务词」这一条是硬要求，不是保险：
     * 旧写法 {@code ([\u4e00-\u9fa5]{1,3}[0-9]{1,3}[Xx]?)井?} 里 {@code 井?} 是可选的，
     * 于是「扎格8X井圈闭评价表2025.xls」会被匹配成「评价表202」（表+202 恰好符合
     * 「1~3 个汉字 + 1~3 位数字」），推荐问题就变成了「评价表202 井的设计要点有哪些？」。
     * 现在要求 井号 后面必须是 井/设计/地质/任务书 等，年份、表号自然被排除。
     */
    private static final java.util.regex.Pattern WELL_PATTERN = java.util.regex.Pattern.compile(
            "([\\u4e00-\\u9fa5]{1,3}[0-9]{1,3}[Xx]?)(?=井|设计|地质|钻井|录井|工程|资料|轨迹|任务书|论证书|概要|构造|评价|区带|平台)");

    /**
     * 推荐问题时「最多统计多少份文档名」。
     *
     * <p>只取元数据，代价极低（278 份实测 0.3s），所以放得比较宽；它同时是全量统计的护栏。
     */
    @Value("${ragflow.suggest-max-docs:400}")
    private int suggestMaxDocs;

    /**
     * 领域术语词表 —— 用来判断「这个知识库到底在讲什么」。
     *
     * <p>注意：词表只提供<b>候选词</b>，最终是否采用完全由「该词出现在多少份文档里」决定，
     * 因此词表里有但库里没有的词（例如纯钻井库里的「压裂」）会被 df 阈值自动淘汰。
     * 新增领域只需往这里追加词，无需改逻辑。
     *
     * <p><b>为什么要有「地质/井位/任务书/评价」这类宽容词</b>：
     * 光靠「压裂液、固井、圈闭」这类精细术语，一个真实库往往一个都命中不到——
     * 因为文档名里写的是「XX井地质设计」「XX井井位设计数据表」这种业务口径。
     * 河套库 278 份实测：地质 122 / 设计 79 / 井位 61 / 圈闭 51 / 任务书 32 …
     * 精细术语里只有「圈闭」过阈值。所以词表必须同时包含两类：
     *   · 精细术语（压裂液、固井、导流能力）→ 命中就意味着该领域是库的主题
     *   · 业务体裁词（地质、井位、任务书、评价、储量）→ 真实文档名里的高频落点
     * 搭配 {@link #templateFor} 按后缀换句式，两类词问出来都像人话。
     */
    private static final List<String> KNOWLEDGE_KEYWORDS = java.util.Arrays.asList(
            // 压裂
            "压裂", "支撑剂", "压裂液", "射孔", "加砂", "砂比", "裂缝", "导流能力", "破裂压力",
            // 钻井
            "钻井液", "井控", "固井", "套管", "钻具", "泥浆", "井漏", "井斜", "钻头", "钻压",
            "机械钻速", "定向钻井", "水平井", "侧钻", "完井", "试油", "水泥浆",
            // 地质（精细术语）
            "地质设计", "工程设计", "施工设计", "储层", "构造", "断层", "圈闭", "油藏",
            "地层压力", "渗透率", "孔隙度", "含油饱和度", "砂体", "沉积相", "烃源岩",
            "储量", "探明储量", "地质模型", "甜点", "煤层气", "致密油", "页岩气",
            // 地质（业务体裁词，文档名里的实际落点）
            "地质", "井位", "任务书", "论证书", "构造带", "评价", "圈闭评价", "资料",
            // 录井/测井
            "录井", "测井", "岩心", "气测", "荧光", "干酪根",
            // 工程与经济
            "井身结构", "井眼轨迹", "钻井周期", "投资估算", "经济评价",
            // 集输/生产
            "集输", "管线", "腐蚀", "站场", "注水", "采油", "举升"
    );

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
