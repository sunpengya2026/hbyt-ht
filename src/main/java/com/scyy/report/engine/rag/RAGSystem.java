package com.scyy.report.engine.rag;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * RAG (Retrieval-Augmented Generation) 系统
 * 对接 RagFlow 知识库，实现从企业知识库检索压裂设计相关内容
 */
@Slf4j
@Component
public class RAGSystem {

    // ============================================
    // 配置
    // ============================================
    @Value("${ragflow.enabled:false}")
    private boolean ragflowEnabled;

    @Value("${ragflow.base-url:}")
    private String ragflowBaseUrl;

    @Value("${ragflow.api-key:}")
    private String ragflowApiKey;

    @Value("${ragflow.dataset-ids:}")
    private String ragflowDatasetIds;

    @Value("${ragflow.similarity-threshold:0.1}")
    private double similarityThreshold;

    @Value("${ragflow.vector-similarity-weight:0.3}")
    private double vectorSimilarityWeight;

    // ============================================
    // 内部类
    // ============================================

    /**
     * 知识块
     */
    public record KnowledgeChunk(
        String chunkId,
        String content,
        String category,
        Map<String, Object> metadata
    ) {}

    /**
     * 检索选项
     */
    public record RetrievalOptions(
        int maxResults,
        double minSimilarity,
        String category,
        List<String> excludeIds
    ) {}

    /**
     * 检索结果
     */
    public record RetrievalResult(
        List<KnowledgeChunk> chunks,
        Map<String, Object> metadata
    ) {}

    // ============================================
    // HTTP 客户端（复用实例，避免重复创建）
    // ============================================
    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    // ============================================
    // 模拟知识库（降级兜底）
    // ============================================
    private final Map<String, List<KnowledgeChunk>> fallbackKnowledgeBase = new HashMap<>();

    public RAGSystem() {
        initializeFallback();
    }

    private void initializeFallback() {
        // 压裂相关知识
        fallbackKnowledgeBase.put("压裂", List.of(
            new KnowledgeChunk(
                "frac_001",
                "压裂设计应考虑地层特性、岩石力学参数、施工压力等因素。",
                "压裂设计",
                Map.of("source", "技术规范", "reliability", 0.95)
            ),
            new KnowledgeChunk(
                "frac_002",
                "压裂液的选择应根据储层特性优化，确保携砂能力和滤失控制。",
                "压裂液配方",
                Map.of("source", "工程手册", "reliability", 0.90)
            ),
            new KnowledgeChunk(
                "frac_003",
                "压裂施工过程中应实时监测井底压力和排量，及时调整施工参数。",
                "施工监控",
                Map.of("source", "操作规程", "reliability", 0.95)
            )
        ));

        // 钻井相关知识
        fallbackKnowledgeBase.put("钻井", List.of(
            new KnowledgeChunk(
                "drill_001",
                "钻井液性能直接影响井壁稳定性和钻进效率。",
                "钻井液",
                Map.of("source", "钻井工程", "reliability", 0.92)
            ),
            new KnowledgeChunk(
                "drill_002",
                "定向井钻井需要精确的井眼轨迹控制。",
                "定向钻井",
                Map.of("source", "技术手册", "reliability", 0.88)
            )
        ));

        // 安全规范
        fallbackKnowledgeBase.put("安全", List.of(
            new KnowledgeChunk(
                "safety_001",
                "施工作业前必须进行安全风险评估，制定应急预案。",
                "安全管理",
                Map.of("source", "安全规程", "reliability", 1.0)
            ),
            new KnowledgeChunk(
                "safety_002",
                "作业人员必须佩戴合格的个人防护装备。",
                "个人防护",
                Map.of("source", "安全规范", "reliability", 1.0)
            )
        ));
    }

    // ============================================
    // 核心检索方法
    // ============================================

    /**
     * 检索相关知识
     * 优先使用 RagFlow API，失败时降级到本地模拟知识库
     */
    public List<KnowledgeChunk> retrieve(String query, RetrievalOptions options) {
        log.info("Retrieving knowledge for query: {}", query);

        // 优先 RagFlow
        if (ragflowEnabled && ragflowBaseUrl != null && !ragflowBaseUrl.isBlank()) {
            try {
                List<KnowledgeChunk> results = retrieveFromRagFlow(query, options);
                if (!results.isEmpty()) {
                    log.info("RagFlow retrieval returned {} chunks", results.size());
                    return results;
                }
            } catch (Exception e) {
                log.warn("RagFlow retrieval failed, falling back to local knowledge base: {}", e.getMessage());
            }
        } else {
            log.info("RagFlow not enabled or not configured, using local knowledge base");
        }

        // 降级到本地
        return retrieveFromLocal(query, options);
    }

    /**
     * 从 RagFlow 知识库检索
     */
    private List<KnowledgeChunk> retrieveFromRagFlow(String query, RetrievalOptions options) throws IOException, InterruptedException {
        List<String> datasetIds = getTargetDatasetIds();

        // 构建检索请求
        Map<String, Object> reqBody = new HashMap<>();
        reqBody.put("dataset_ids", datasetIds);
        reqBody.put("question", query);
        reqBody.put("top_n", options.maxResults());
        reqBody.put("similarity_threshold", Math.max(similarityThreshold, options.minSimilarity()));
        reqBody.put("vector_similarity_weight", vectorSimilarityWeight);

        String jsonBody = toJson(reqBody);

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(ragflowBaseUrl + "/api/v1/retrieval"))
            .header("Authorization", "Bearer " + ragflowApiKey)
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
            .build();

        log.debug("Sending RagFlow retrieval request to {}", ragflowBaseUrl + "/api/v1/retrieval");

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            log.warn("RagFlow API returned status {}: {}", response.statusCode(), response.body());
            throw new IOException("RagFlow API returned " + response.statusCode());
        }

        return parseRagFlowResponse(response.body(), options);
    }

    /**
     * 解析 RagFlow 检索响应
     */
    private List<KnowledgeChunk> parseRagFlowResponse(String jsonBody, RetrievalOptions options) {
        List<KnowledgeChunk> results = new ArrayList<>();

        try {
            Map<String, Object> response = parseJson(jsonBody);

            Integer code = getInt(response, "code");
            if (code == null || code != 0) {
                String message = (String) response.getOrDefault("message", "unknown error");
                log.warn("RagFlow API error: code={}, message={}", code, message);
                return results;
            }

            Map<String, Object> data = (Map<String, Object>) response.get("data");
            if (data == null) {
                log.warn("RagFlow response has no data field");
                return results;
            }

            List<Map<String, Object>> chunks = (List<Map<String, Object>>) data.get("chunks");
            if (chunks == null || chunks.isEmpty()) {
                log.info("RagFlow returned no chunks for the query");
                return results;
            }

            for (Map<String, Object> chunk : chunks) {
                // 相似度过滤
                Double similarity = toDouble(chunk.get("similarity"));
                if (similarity != null && similarity < options.minSimilarity()) {
                    continue;
                }

                String chunkId = (String) chunk.getOrDefault("id", UUID.randomUUID().toString());
                // 优先取 content_ltks（纯文本），fallback 到 content
                String content = (String) chunk.getOrDefault("content_ltks",
                    chunk.getOrDefault("content", ""));

                if (content == null || content.isBlank()) {
                    continue;
                }

                // 类别：从文档名或关键词推断
                String category = inferCategory(chunk);
                String docName = (String) chunk.getOrDefault("document_keyword", "");
                if (docName == null) docName = "";

                // 元数据
                Map<String, Object> metadata = new HashMap<>();
                metadata.put("source", docName);
                metadata.put("document_id", chunk.getOrDefault("document_id", ""));
                metadata.put("dataset_id", chunk.getOrDefault("dataset_id", ""));
                metadata.put("similarity", similarity);
                metadata.put("important_keywords", chunk.getOrDefault("important_keywords", List.of()));
                metadata.put("doc_type", chunk.getOrDefault("doc_type_kwd", List.of()));

                results.add(new KnowledgeChunk(chunkId, content.trim(), category, metadata));
            }

        } catch (Exception e) {
            log.error("Failed to parse RagFlow response: {}", e.getMessage(), e);
        }

        return results;
    }

    /**
     * 从 RagFlow 获取知识库列表（用于调试）
     */
    public List<Map<String, Object>> listDatasets() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(ragflowBaseUrl + "/api/v1/datasets"))
            .header("Authorization", "Bearer " + ragflowApiKey)
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(15))
            .GET()
            .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("List datasets failed: " + response.statusCode());
        }

        List<Map<String, Object>> datasets = new ArrayList<>();
        Map<String, Object> resp = parseJson(response.body());
        List<Map<String, Object>> data = (List<Map<String, Object>>) resp.get("data");
        if (data != null) {
            for (Map<String, Object> ds : data) {
                datasets.add(Map.of(
                    "id", ds.getOrDefault("id", ""),
                    "name", ds.getOrDefault("name", ""),
                    "document_count", ds.getOrDefault("document_count", 0),
                    "chunk_count", ds.getOrDefault("chunk_count", 0)
                ));
            }
        }
        return datasets;
    }

    // ============================================
    // 本地降级检索
    // ============================================

    private List<KnowledgeChunk> retrieveFromLocal(String query, RetrievalOptions options) {
        List<KnowledgeChunk> results = new ArrayList<>();
        String lowerQuery = query.toLowerCase();

        for (Map.Entry<String, List<KnowledgeChunk>> entry : fallbackKnowledgeBase.entrySet()) {
            if (lowerQuery.contains(entry.getKey().toLowerCase())) {
                results.addAll(entry.getValue());
            }
        }

        if (results.isEmpty()) {
            for (List<KnowledgeChunk> chunks : fallbackKnowledgeBase.values()) {
                results.addAll(chunks);
                if (results.size() >= options.maxResults()) {
                    break;
                }
            }
        }

        if (results.size() > options.maxResults()) {
            results = results.subList(0, options.maxResults());
        }

        log.info("Local knowledge base returned {} chunks", results.size());
        return results;
    }

    // ============================================
    // 工具方法
    // ============================================

    /**
     * 获取目标知识库 ID 列表
     * 优先使用配置中的 dataset-ids，否则自动探测河套盆地（最大的压裂知识库）
     */
    private List<String> getTargetDatasetIds() {
        List<String> ids = new ArrayList<>();

        if (ragflowDatasetIds != null && !ragflowDatasetIds.isBlank()) {
            // 逗号分隔
            for (String id : ragflowDatasetIds.split(",")) {
                id = id.trim();
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            }
        }

        if (ids.isEmpty()) {
            // 默认：河套盆地知识库（d12674466c45011f18cc711d1baa48c6d -> 实际是 d12674466a1811f1abf02590af2f2de6）
            // 也包含其他盆地知识库
            ids.add("d12674466a1811f1abf02590af2f2de6"); // 河套盆地
            ids.add("cdc0a846920711f1841db586463f71ed"); // 二连盆地
            ids.add("ac8e7cd6c45011f18cc711d1baa48c6d"); // 油气集输
        }

        return ids;
    }

    /**
     * 从 chunk 推断类别
     */
    private String inferCategory(Map<String, Object> chunk) {
        List<String> keywords = (List<String>) chunk.getOrDefault("important_keywords", List.of());
        List<String> docTypes = (List<String>) chunk.getOrDefault("doc_type_kwd", List.of());
        String docName = (String) chunk.getOrDefault("document_keyword", "");

        if (docName != null && docName.contains("压裂")) return "压裂设计";
        if (docName != null && docName.contains("地质")) return "地质设计";
        if (docName != null && docName.contains("射孔")) return "射孔工艺";
        if (docName != null && docName.contains("酸化")) return "酸化工艺";

        if (docTypes != null && docTypes.contains("table")) return "数据表格";
        if (docTypes != null && docTypes.contains("image")) return "图片图件";

        if (keywords != null) {
            for (String kw : keywords) {
                if (kw.contains("压裂")) return "压裂设计";
                if (kw.contains("射孔")) return "射孔工艺";
                if (kw.contains("酸化")) return "酸化工艺";
                if (kw.contains("地质")) return "地质设计";
            }
        }

        return "通用技术";
    }

    // ---- 极简 JSON 解析（避免引入 Gson/Jackson 依赖）----

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(String json) {
        Map<String, Object> result = new LinkedHashMap<>();
        json = json.trim();
        if (json.startsWith("{")) {
            parseObject(json, 1, result);
        } else if (json.startsWith("[")) {
            // 数组包对象: {"data": [...]}
            Map<String, Object> wrapper = new LinkedHashMap<>();
            parseObject(json, 0, wrapper);
            return wrapper;
        }
        return result;
    }

    private int parseObject(String s, int start, Map<String, Object> result) {
        int i = start + 1; // skip '{'
        while (i < s.length()) {
            skipWhitespace(s, i);
            if (i >= s.length() || s.charAt(i) == '}') {
                i++;
                break;
            }
            if (s.charAt(i) == ',') {
                i++;
                skipWhitespace(s, i);
            }
            // key
            String key;
            if (s.charAt(i) == '"') {
                StringBuilder sb = new StringBuilder();
                i = parseString(s, i + 1, sb);
                key = sb.toString();
            } else {
                i++;
                continue;
            }
            skipWhitespace(s, i);
            if (i < s.length() && s.charAt(i) == ':') {
                i++;
                skipWhitespace(s, i);
            }
            // value
            Object val;
            if (s.charAt(i) == '"') {
                StringBuilder sb = new StringBuilder();
                i = parseString(s, i + 1, sb);
                val = sb.toString();
            } else if (s.charAt(i) == '{') {
                Map<String, Object> nested = new LinkedHashMap<>();
                i = parseObject(s, i, nested);
                val = nested;
            } else if (s.charAt(i) == '[') {
                List<Object> list = new ArrayList<>();
                i = parseArray(s, i, list);
                val = list;
            } else {
                StringBuilder sb = new StringBuilder();
                i = parseValue(s, i, sb);
                String raw = sb.toString().trim();
                val = parsePrimitive(raw);
            }
            result.put(key, val);
            skipWhitespace(s, i);
        }
        return i;
    }

    private int parseArray(String s, int start, List<Object> result) {
        int i = start + 1; // skip '['
        while (i < s.length()) {
            skipWhitespace(s, i);
            if (i >= s.length() || s.charAt(i) == ']') {
                i++;
                break;
            }
            if (s.charAt(i) == ',') {
                i++;
                skipWhitespace(s, i);
                continue;
            }
            if (s.charAt(i) == '"') {
                StringBuilder sb = new StringBuilder();
                i = parseString(s, i + 1, sb);
                result.add(sb.toString());
            } else if (s.charAt(i) == '{') {
                Map<String, Object> nested = new LinkedHashMap<>();
                i = parseObject(s, i, nested);
                result.add(nested);
            } else if (s.charAt(i) == '[') {
                List<Object> nested = new ArrayList<>();
                i = parseArray(s, i, nested);
                result.add(nested);
            } else {
                StringBuilder sb = new StringBuilder();
                i = parseValue(s, i, sb);
                result.add(parsePrimitive(sb.toString().trim()));
            }
            skipWhitespace(s, i);
        }
        return i;
    }

    private int parseString(String s, int start, StringBuilder out) {
        int i = start;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                switch (next) {
                    case 'n': out.append('\n'); break;
                    case 't': out.append('\t'); break;
                    case 'r': out.append('\r'); break;
                    case '"': out.append('"'); break;
                    case '\\': out.append('\\'); break;
                    default: out.append(next); break;
                }
                i += 2;
            } else if (c == '"') {
                i++;
                break;
            } else {
                out.append(c);
                i++;
            }
        }
        return i;
    }

    private int parseValue(String s, int start, StringBuilder out) {
        int i = start;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ',' || c == ']' || c == '}') break;
            out.append(c);
            i++;
        }
        return i;
    }

    private void skipWhitespace(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
    }

    private Object parsePrimitive(String raw) {
        if (raw.equals("null")) return null;
        if (raw.equals("true")) return true;
        if (raw.equals("false")) return false;
        try {
            if (raw.contains(".")) {
                return Double.parseDouble(raw);
            }
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return raw;
        }
    }

    private Integer getInt(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt((String) v); } catch (Exception ignored) {}
        }
        return null;
    }

    private Double toDouble(Object v) {
        if (v == null) return null;
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try { return Double.parseDouble((String) v); } catch (Exception ignored) {}
        }
        return null;
    }

    private String toJson(Object obj) {
        return toJsonValue(obj);
    }

    private String toJsonValue(Object v) {
        if (v == null) return "null";
        if (v instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            Map<?, ?> m = (Map<?, ?>) v;
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(",");
                sb.append("\"").append(e.getKey()).append("\":");
                sb.append(toJsonValue(e.getValue()));
                first = false;
            }
            sb.append("}");
            return sb.toString();
        }
        if (v instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object item : (List<?>) v) {
                if (!first) sb.append(",");
                sb.append(toJsonValue(item));
                first = false;
            }
            sb.append("]");
            return sb.toString();
        }
        if (v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        // string
        return "\"" + escapeJson(String.valueOf(v)) + "\"";
    }

    private String escapeJson(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    // ============================================
    // 兼容方法
    // ============================================

    public List<KnowledgeChunk> search(String keyword) {
        return retrieve(keyword, new RetrievalOptions(10, 0.0, null, null));
    }

    public void addKnowledge(String category, KnowledgeChunk chunk) {
        fallbackKnowledgeBase.computeIfAbsent(category, k -> new ArrayList<>()).add(chunk);
        log.info("Added knowledge chunk: {} to category: {}", chunk.chunkId(), category);
    }
}
