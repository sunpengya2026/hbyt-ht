package com.scyy.report.engine.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpEntity;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpUriRequest;
/* [安全清理-中风险] TrustAll 相关 import 已删除
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.conn.ssl.TrustAllStrategy;
*/
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
/* [安全清理-中风险]
import org.apache.http.ssl.SSLContexts;
*/
import org.apache.http.util.EntityUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/* [安全清理-中风险]
import javax.net.ssl.SSLContext;
*/
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 知识库客户端（双 provider：OmniRAG / RagFlow）。
 *
 * <p>对外暴露一套统一的知识库语义（数据集 / 文档 / 上传 / 下载 / 删除 / 检索），
 * 内部按 {@code knowledge.provider} 开关路由到具体实现：
 * <ul>
 *   <li>{@code omnirag} —— 走 {@link OmniRagClient}（OmniRAG Public API V1）</li>
 *   <li>{@code ragflow} —— 走原有的 RagFlow HTTP API（保留，可随时切回）</li>
 * </ul>
 *
 * <p>之所以在这里做适配而不是新建一个 Service，是为了让
 * {@link KnowledgeQaService}、{@code RagFlowController} 这两个上游调用方
 * <b>完全不需要改动</b>：它们只依赖 {@code RagDataset} / {@code RagDocument} /
 * {@code RagHit} 这几个模型和方法签名，换后端对它们透明。
 *
 * <p><b>OmniRAG 认证</b>：{@code Authorization: Bearer omr_...}。
 * 注意 OmniRAG 网页后台的用户名密码登录只拿 session cookie，不能用于 API；
 * API Key 必须为「调用方账号」签发，且该账号要额外获授目标知识库，否则列库为空。
 *
 * <p><b>RagFlow TLS</b>：目标站点证书 CN 为 {@code hbytfly.petrochina}，与访问主机名
 * {@code ragflow-teyauvvq.hbytfly.petrochina} 不匹配，且证书链为企业内部 CA，
 * JDK 默认信任库无法验证 → 使用「信任全部 + 跳过主机名校验」。
 */
@Slf4j
@Service
public class RagFlowService {

    /** 后端类型：omnirag / ragflow */
    @Value("${knowledge.provider:ragflow}")
    private String provider;

    @Value("${ragflow.enabled:false}")
    private boolean enabled;

    @Autowired
    private OmniRagClient omniRag;

    @Autowired
    private com.scyy.report.engine.config.OmniRagProperties omniRagProps;

    @Value("${ragflow.base-url:}")
    private String baseUrl;

    @Value("${ragflow.api-key:}")
    private String apiKey;

    /**
     * 是否对 RagFlow 放宽证书校验（企业 CA 自签场景）。
     *
     * <p>★ 审计 H-04：默认 false。原实现是无条件 TrustAll，
     * 现改为「显式开关 + 主机白名单」双重放行。
     */
    @Value("${ragflow.trust-all-certs:false}")
    private boolean trustAllCerts;

    /** 允许放宽证书校验的主机白名单，逗号分隔 */
    @Value("${ragflow.insecure-hosts:}")
    private String insecureHosts;

    /**
     * 工作台默认使用的知识库 ID（压裂知识库）。
     * 留空时按名称自动探测。
     */
    @Value("${ragflow.workbench-dataset-id:}")
    private String workbenchDatasetId;

    @Value("${ragflow.workbench-dataset-name:压裂知识库}")
    private String workbenchDatasetName;

    /**
     * 配置的库 ID 清单（逗号分隔）。仅作为 {@link #resolveAllDatasetIds()} 枚举失败时的兜底，
     * 正常路径走实时枚举，避免手工清单与现实脱节。
     */
    @Value("${ragflow.dataset-ids:}")
    private String datasetIds;

    /** RagFlow 向量检索是否可用（当前部署的 Embedding 模型不可用，默认关闭） */
    @Value("${ragflow.retrieval-enabled:false}")
    private boolean retrievalEnabled;

    @Value("${ragflow.similarity-threshold:0.1}")
    private double similarityThreshold;

    @Value("${ragflow.vector-similarity-weight:0.3}")
    private double vectorSimilarityWeight;

    /* ============================================================
     *  内部结构
     * ============================================================ */

    /** 一份 RAGFlow 原始文档的描述 */
    @lombok.Data
    public static class RagDocument {
        private String id;
        private String name;
        private String location;
        private Long size;
        private String suffix;
        private String run;
        private Integer chunkCount;
        private String createDate;
        private String updateDate;
        private String datasetId;
    }

    /** 一个知识库（数据集）的描述 */
    @lombok.Data
    public static class RagDataset {
        private String id;
        private String name;
        private Integer documentCount;
        private Integer chunkCount;
        private String owner;
        private String createDate;
        private String updateDate;
    }

    /** 检索命中的一个片段（统一 RagFlow 向量召回 与 本地切块 两种来源） */
    @lombok.Data
    public static class RagHit {
        /** 片段正文 */
        private String content;
        /** 来源文档名 */
        private String documentName;
        /** 来源文档 ID */
        private String documentId;
        /** 相似度（本地检索为关键词覆盖率，0~1） */
        private double similarity;
        /** 来源类型：ragflow / local */
        private String source;
    }

    /* ============================================================
     *  对外方法
     * ============================================================ */

    /** 是否启用（任一 provider 可用即为 true） */
    public boolean isEnabled() {
        if (useOmniRag()) return omniRag.isConfigured();
        return enabled && baseUrl != null && !baseUrl.trim().isEmpty();
    }

    /** 当前是否走 OmniRAG */
    public boolean useOmniRag() {
        return "omnirag".equalsIgnoreCase(provider == null ? "" : provider.trim());
    }

    /** 当前后端名称，用于日志与健康检查展示 */
    public String providerName() {
        return useOmniRag() ? "omnirag" : "ragflow";
    }

    /* ============================================================
     *  知识库（数据集）
     * ============================================================ */

    /** 知识库列表 */
    public List<RagDataset> listDatasets() {
        if (useOmniRag()) return listDatasetsOmni();
        return listDatasetsRagflow();
    }

    private List<RagDataset> listDatasetsOmni() {
        return listDatasetsOmni(true);
    }

    /**
     * @param withActiveCount 是否逐库统计 active 文档数。
     *                        只在真正展示列表时为 true；内部「找一个库 ID」的场景传 false，
     *                        避免每次解析工作台知识库都多打 N 次网络请求。
     */
    private List<RagDataset> listDatasetsOmni(boolean withActiveCount) {
        List<RagDataset> out = new ArrayList<>();
        for (JSONObject o : omniRag.listKnowledgeBases()) {
            out.add(toDataset(o));
        }
        // 配置里显式指定、但不在 Key 授权范围内的库，尝试单独拉一次详情补进来，
        // 这样「工作台默认知识库」即使授权范围变化也不会突然消失
        if (omniRagProps.getKbIds() != null) {
            for (String extra : omniRagProps.getKbIds()) {
                String id = extra == null ? "" : extra.trim();
                if (id.isEmpty()) continue;
                boolean exists = false;
                for (RagDataset d : out) {
                    if (id.equals(d.getId())) {
                        exists = true;
                        break;
                    }
                }
                if (exists) continue;
                try {
                    out.add(toDataset(omniRag.getKnowledgeBase(id)));
                } catch (Exception e) {
                    log.debug("附加知识库 {} 读取失败（可能未授权）: {}", id, e.getMessage());
                }
            }
        }
        // capability_summary.document_count 含 status=deleted 的审计记录，
        // 与文档列表的 active 口径不一致（已删文档仍计入，会显示「库里有 N 份」但列表为空），
        // 这里按单库实际 active 数修正。
        if (withActiveCount) {
            for (RagDataset d : out) {
                if (d.getId() == null) continue;
                try {
                    d.setDocumentCount(omniRag.listDocuments(d.getId(), "active", 200).size());
                } catch (Exception e) {
                    log.debug("统计知识库 {} active 文档数失败，沿用目录值: {}", d.getId(), e.getMessage());
                }
            }
        }
        return out;
    }

    /** OmniRAG 知识库 JSON → 统一模型 */
    private RagDataset toDataset(JSONObject o) {
        RagDataset d = new RagDataset();
        if (o == null) return d;
        d.setId(o.getString("knowledge_base_id"));
        d.setName(o.getString("display_name"));
        JSONObject cap = o.getJSONObject("capability_summary");
        if (cap != null) {
            d.setDocumentCount(cap.getInteger("document_count"));
            // OmniRAG 没有 chunk 概念，用「文本检索就绪数」近似表示已建索引的文档数
            d.setChunkCount(cap.getInteger("text_search_ready"));
        }
        d.setOwner(o.getString("owner_user_id"));
        d.setCreateDate(o.getString("created_at"));
        d.setUpdateDate(o.getString("updated_at"));
        return d;
    }

    private List<RagDataset> listDatasetsRagflow() {
        JSONObject root = getJson("/api/v1/datasets?page=1&page_size=100");
        List<RagDataset> out = new ArrayList<>();
        JSONArray arr = root.getJSONArray("data");
        if (arr == null) return out;
        for (int i = 0; i < arr.size(); i++) {
            JSONObject o = arr.getJSONObject(i);
            RagDataset d = new RagDataset();
            d.setId(o.getString("id"));
            d.setName(o.getString("name"));
            d.setDocumentCount(o.getInteger("document_count"));
            d.setChunkCount(o.getInteger("chunk_count"));
            d.setOwner(o.getString("nickname"));
            d.setCreateDate(o.getString("create_date"));
            d.setUpdateDate(o.getString("update_date"));
            out.add(d);
        }
        return out;
    }

    /**
     * 解析工作台要用的知识库 ID。
     * 优先用配置；配置为空时按名称匹配；都没有则取第一个。
     *
     * <p><b>配置的库「有文档但零切片」时自动回退</b>：
     * 压裂库 39b974aa… 有 12 份文档，但整库 chunk_count=0（所有文档解析报
     * 「Fail to bind embedding model: Connection error」，实例级 embedding 服务不通，
     * 新建数据集也一样失败）。这种库检索结果恒为空，用户问什么都是「未找到」。
     * 此时不能死守配置值，要回退到真正有切片的库，让问答至少可用，
     * 同时打 WARN 把「配置的库不可用」明确暴露出来，而不是静默降级。
     */
    public String resolveWorkbenchDatasetId() {
        String configured = null;
        if (useOmniRag()) {
            String cfg = omniRagProps.getWorkbenchKbId();
            if (cfg != null && !cfg.trim().isEmpty()) configured = cfg.trim();
        } else if (workbenchDatasetId != null && !workbenchDatasetId.trim().isEmpty()) {
            configured = workbenchDatasetId.trim();
        }
        if (configured != null) {
            return fallbackIfEmpty(configured);
        }

        String wantName = useOmniRag()
                ? omniRagProps.getWorkbenchKbName()
                : workbenchDatasetName;
        // 只为了「找一个库 ID」，不需要逐库统计文档数
        List<RagDataset> list = useOmniRag() ? listDatasetsOmni(false) : listDatasets();
        if (wantName != null && !wantName.trim().isEmpty()) {
            for (RagDataset d : list) {
                if (d.getName() != null && d.getName().contains(wantName.trim())) {
                    return fallbackIfEmpty(d.getId());
                }
            }
        }
        if (!list.isEmpty()) return list.get(0).getId();
        throw new IllegalStateException(providerName() + " 中没有可用知识库"
                + (useOmniRag() ? "（请确认调用方账号已获授目标知识库）" : ""));
    }

    /** 回退结果缓存：datasetId → 实际可用 id（30 分钟内不重复探测） */
    private final Map<String, Object[]> wbFallbackCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 回退缓存有效期 */
    @Value("${ragflow.wb-fallback-cache-ms:1800000}")
    private long wbFallbackCacheMs;

    /**
     * 若给定库「没有可用切片」，回退到有切片的库。
     *
     * <p>判定口径用 <b>chunk_count</b> 而不是 document_count：
     * 压裂库有 12 份文档但 chunk_count=0，按文档数看是「有内容」，
     * 按切片看才是「检索恒空」——真正决定能不能问答的是后者。
     *
     * @param wanted 配置里指定的库 id
     * @return 可用库 id（wanted 本身可用时原样返回）
     */
    private String fallbackIfEmpty(String wanted) {
        if (wanted == null || wanted.trim().isEmpty()) return wanted;
        long now = System.currentTimeMillis();
        Object[] hit = wbFallbackCache.get(wanted);
        if (hit != null && now - (Long) hit[0] < wbFallbackCacheMs) {
            return (String) hit[1];
        }
        String resolved = wanted;
        try {
            List<RagDataset> list = useOmniRag() ? listDatasetsOmni(false) : listDatasets();
            RagDataset target = null;
            RagDataset best = null;
            for (RagDataset d : list) {
                if (d == null || d.getId() == null) continue;
                if (d.getId().equals(wanted)) target = d;
                int cc = d.getChunkCount() == null ? 0 : d.getChunkCount();
                if (cc > 0 && (best == null
                        || cc > (best.getChunkCount() == null ? 0 : best.getChunkCount()))) {
                    best = d;
                }
            }
            int targetChunks = target == null || target.getChunkCount() == null
                    ? 0 : target.getChunkCount();
            if (targetChunks <= 0 && best != null && !best.getId().equals(wanted)) {
                resolved = best.getId();
                log.warn("[知识库] 配置的工作台库 {} 切片数为 0（解析失败/未完成），"
                                + "已自动回退到「{}」({}) chunk={} 保证问答可用。"
                                + "修复后会自动切回。",
                        wanted,
                        best.getName(), best.getId(), best.getChunkCount());
            }
        } catch (Exception e) {
            log.debug("[知识库] 校验工作台库 {} 可用性失败，按原值使用: {}", wanted, e.getMessage());
        }
        wbFallbackCache.put(wanted, new Object[]{now, resolved});
        return resolved;
    }

    /**
     * 全部可见知识库 ID 列表（跨库问答用）。
     *
     * <p><b>为什么不直接用 {@code ragflow.dataset-ids}</b>：那是手工维护的静态清单，
     * 新建的库不会自动进来，删掉的库要手动清，时间一长必然与实际不一致。
     * 这里走 {@link #listDatasets()} 实时枚举，只有「调用方账号真正可见」的库才在列表里，
     * 天然与权限对齐。
     *
     * <p><b>排序为什么要「有切块的库优先」</b>：RagFlow 多库检索共用同一个
     * {@code top_n} 名额，一个只有 12 份文档、chunk_count=0 的空库（例如当前解析失败的
     * 压裂知识库）混进去不影响结果，但把「有真实切块」的库排在前面有助于先取到高价值片段。
     * 排序只作偏好，不排除任何库 —— 空库的召回本来就为空，代价可忽略。
     */
    public List<String> resolveAllDatasetIds() {
        List<String> out = new ArrayList<>();
        try {
            List<RagDataset> list = useOmniRag() ? listDatasetsOmni(false) : listDatasets();
            if (list == null || list.isEmpty()) return out;
            List<RagDataset> sorted = new ArrayList<>(list);
            sorted.sort((a, b) -> Integer.compare(
                    b.getChunkCount() == null ? 0 : b.getChunkCount(),
                    a.getChunkCount() == null ? 0 : a.getChunkCount()));
            for (RagDataset d : sorted) {
                if (d.getId() != null && !d.getId().trim().isEmpty()) out.add(d.getId().trim());
            }
        } catch (Exception e) {
            log.warn("枚举全部知识库失败，退回配置项 dataset-ids: {}", e.getMessage());
            if (datasetIds != null) {
                for (String s : datasetIds.split(",")) {
                    if (s != null && !s.trim().isEmpty()) out.add(s.trim());
                }
            }
        }
        return out;
    }

    /** 某知识库下的文档列表 */
    public List<RagDocument> listDocuments(String datasetId, int page, int pageSize) {
        if (useOmniRag()) return listDocumentsOmni(datasetId, page, pageSize);
        return listDocumentsRagflow(datasetId, page, pageSize);
    }

    /**
     * OmniRAG 文档列表。
     *
     * <p>OmniRAG 用 cursor 翻页而非 page/page_size，这里按「累计跳过 (page-1)*pageSize 条」
     * 的语义模拟，保证上游分页参数仍然有效。
     *
     * <p>默认按 {@code status=active} 过滤：删除成功的文档会保留审计记录（status=deleted），
     * 业务列表不应展示它们。
     */
    private List<RagDocument> listDocumentsOmni(String kbId, int page, int pageSize) {
        int size = Math.max(1, pageSize);
        int skip = Math.max(0, (Math.max(1, page) - 1) * size);
        // 多取 skip+size 条以便跳过前页
        List<JSONObject> all = omniRag.listDocuments(kbId, "active", skip + size);
        List<RagDocument> out = new ArrayList<>();
        for (int i = skip; i < all.size() && out.size() < size; i++) {
            out.add(toDocument(all.get(i), kbId));
        }
        return out;
    }

    /** OmniRAG 文档 JSON → 统一模型 */
    private RagDocument toDocument(JSONObject o, String kbId) {
        RagDocument d = new RagDocument();
        if (o == null) return d;
        d.setId(o.getString("document_id"));
        d.setName(o.getString("filename"));
        d.setLocation(o.getString("external_id"));
        d.setSize(o.getLong("size_bytes"));
        String name = o.getString("filename");
        if (name != null && name.lastIndexOf('.') > 0) {
            d.setSuffix(name.substring(name.lastIndexOf('.') + 1));
        }
        // run 用文本检索能力状态映射：ready→DONE，failed→FAIL，其余原样
        String cap = OmniRagClient.capabilityStatus(o, "text_search");
        d.setRun(cap == null ? o.getString("status")
                : ("ready".equals(cap) ? "DONE" : ("failed".equals(cap) ? "FAIL" : cap)));
        d.setChunkCount(null);
        d.setCreateDate(o.getString("created_at"));
        d.setUpdateDate(o.getString("updated_at"));
        d.setDatasetId(kbId != null ? kbId : o.getString("knowledge_base_id"));
        return d;
    }

    private List<RagDocument> listDocumentsRagflow(String datasetId, int page, int pageSize) {
        String path = "/api/v1/datasets/" + datasetId + "/documents?page=" + page + "&page_size=" + pageSize;
        JSONObject root = getJson(path);
        List<RagDocument> out = new ArrayList<>();
        JSONObject data = root.getJSONObject("data");
        if (data == null) return out;
        JSONArray arr = data.getJSONArray("docs");
        if (arr == null) return out;
        for (int i = 0; i < arr.size(); i++) {
            JSONObject o = arr.getJSONObject(i);
            RagDocument d = new RagDocument();
            d.setId(o.getString("id"));
            d.setName(o.getString("name"));
            d.setLocation(o.getString("location"));
            d.setSize(o.getLong("size"));
            d.setSuffix(o.getString("suffix"));
            d.setRun(o.getString("run"));
            d.setChunkCount(o.getInteger("chunk_count"));
            d.setCreateDate(o.getString("create_date"));
            d.setUpdateDate(o.getString("update_date"));
            d.setDatasetId(o.getString("dataset_id"));
            out.add(d);
        }
        return out;
    }

    /** 文档总数（用于分页） */
    public int countDocuments(String datasetId) {
        if (useOmniRag()) {
            // 注意：不能用 capability_summary.document_count —— 那是「全部文档」，
            // 含 status=deleted 的审计记录，与列表的 status=active 过滤口径不一致，
            // 会导致「total=1 但 list=[]」。这里直接按 active 口径拉一遍统计。
            try {
                return omniRag.listDocuments(datasetId, "active", 200).size();
            } catch (Exception e) {
                log.warn("统计 OmniRAG 知识库 {} 文档数失败: {}", datasetId, e.getMessage());
                return 0;
            }
        }
        String path = "/api/v1/datasets/" + datasetId + "/documents?page=1&page_size=1";
        JSONObject root = getJson(path);
        JSONObject data = root.getJSONObject("data");
        return data == null ? 0 : (data.getInteger("total") == null ? 0 : data.getInteger("total"));
    }

    /**
     * 上传文档到指定知识库。
     *
     * <p><b>OmniRAG</b>：上传返回 202 只代表「已受理」，必须等 import operation
     * 走到 succeeded 且 {@code text_search} capability 为 ready，文档才真正可检索。
     * 这里按 {@code omnirag.wait-for-import} 决定是否阻塞等待。
     *
     * <p><b>RagFlow 中文文件名</b>：不能直接用 {@code MultipartEntityBuilder.addBinaryBody}。
     * httpclient 4.5 的 {@code ContentDisposition.toString()} 内部固定用 ISO-8859-1
     * 编码 filename，中文字符在<b>请求发出前</b>就被替换成 {@code '?'}。
     * 因此手工拼 multipart 报文，让 filename 以 UTF-8 原始字节写出。
     *
     * @return 新文档的 id 列表
     */
    public List<String> uploadDocument(String datasetId, MultipartFile file) {
        if (useOmniRag()) return uploadDocumentOmni(datasetId, file);

        try {
            byte[] content = file.getBytes();
            String fileName = file.getOriginalFilename();
            if (fileName == null || fileName.trim().isEmpty()) fileName = "upload.bin";
            // 文件名里不能出现引号/换行，否则会破坏 multipart 头
            fileName = fileName.replace("\r", "").replace("\n", "").replace("\"", "'");

            String boundary = "----WorkBuddyRagFlow" + UUID.randomUUID().toString().replace("-", "");

            HttpPost post = new HttpPost(uri("/api/v1/datasets/" + datasetId + "/documents"));
            post.setHeader("Authorization", "Bearer " + apiKey);
            // Content-Type 手写：ContentType.create 不接受带 ";" 的 mime 串
            post.setHeader("Content-Type", "multipart/form-data; boundary=" + boundary);
            post.setEntity(new ByteArrayEntity(buildMultipartBody(boundary, fileName, content)));

            String body = execute(post);
            JSONObject root = JSON.parseObject(body);
            checkCode(root, "上传文档");
            List<String> ids = new ArrayList<>();
            JSONArray arr = root.getJSONArray("data");
            if (arr != null) {
                for (int i = 0; i < arr.size(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    if (o != null && o.getString("id") != null) ids.add(o.getString("id"));
                }
            }
            return ids;
        } catch (Exception e) {
            throw new IllegalStateException("上传到 RagFlow 失败: " + e.getMessage(), e);
        }
    }

    /**
     * 上传后复核文档是否真正可检索。
     *
     * @return null 表示已就绪；非 null 是给用户的失败原因
     */
    private String verifySearchable(String docId) {
        try {
            JSONObject doc = omniRag.getDocument(docId);
            JSONObject d = doc == null ? null : doc.getJSONObject("document");
            if (d == null) d = doc;
            if (d == null) return null;
            String docStatus = d.getString("status");
            String cap = OmniRagClient.capabilityStatus(d, "text_search");
            if ("ready".equalsIgnoreCase(cap)) return null;
            if ("queued".equalsIgnoreCase(cap) || "building".equalsIgnoreCase(cap)
                    || "processing".equalsIgnoreCase(docStatus)) {
                // 还在处理，交给后台，不判失败
                return null;
            }
            String reason = "text_search=" + cap + ", status=" + docStatus;
            return explainImportFailure(reason, d.getString("filename"));
        } catch (Exception e) {
            log.debug("复核文档 {} 可检索性失败: {}", docId, e.getMessage());
            return null;
        }
    }

    /**
     * 判断 precheck 命中的同内容文档能否直接复用。
     *
     * <p>「可复用」= 文档 status=active 且 text_search 能力 ready。
     * failed / deleted / 仍在 processing 的都不算——复用它只会让用户以为上传成功、
     * 实际检索不到任何内容。
     */
    private boolean isReusableDocument(String docId) {
        if (docId == null || docId.trim().isEmpty()) return false;
        try {
            JSONObject doc = omniRag.getDocument(docId);
            JSONObject d = doc == null ? null : doc.getJSONObject("document");
            if (d == null) d = doc;
            if (d == null) return false;
            String status = d.getString("status");
            if (!"active".equalsIgnoreCase(status)) return false;
            return "ready".equalsIgnoreCase(OmniRagClient.capabilityStatus(d, "text_search"));
        } catch (Exception e) {
            log.debug("检查同内容文档 {} 可复用性失败: {}", docId, e.getMessage());
            return false;
        }
    }

    /**
     * 清理入库失败的文档记录。
     *
     * <p>OmniRAG 的 failed 文档仍会占用「内容指纹」与审计列表：既不可检索，
     * 又会让同内容重传被判 already_indexed，导致用户重试永远失败。
     * 这里尽力清理，清理本身失败不影响把原始错误抛给用户。
     */
    private void purgeFailedDocument(String docId) {
        if (docId == null || docId.trim().isEmpty()) return;
        try {
            omniRag.deleteDocument(docId, "purge");
            log.info("已清理 OmniRAG 入库失败文档 {}", docId);
        } catch (Exception e) {
            log.warn("清理 OmniRAG 入库失败文档 {} 未成功: {}", docId, e.getMessage());
        }
    }

    /**
     * 把 OmniRAG 的英文入库失败原因翻译成对用户有意义的中文提示。
     *
     * <p>这些是运维侧常见但用户无法自行归因的情况，直接透传英文原文会让人以为是程序 bug。
     */
    private static String explainImportFailure(String rawMsg, String fileName) {
        String m = rawMsg == null ? "" : rawMsg;
        String lower = m.toLowerCase();
        if (lower.contains("already indexed") || lower.contains("duplicate")) {
            return "文档入库失败：相同内容的文档已在本工作区其他知识库中建立过索引，无法重复入库。"
                    + "请先在原知识库删除该文档并等待删除任务完成后再上传。原始信息：" + m;
        }
        if (lower.contains("mineru")) {
            return "文档入库失败：知识库服务端的文档解析服务未配置（原文：" + m + "）。"
                    + "该问题影响 doc/docx/pdf/ppt/xls 等所有需要解析的格式，且不是本系统的代码问题——"
                    + "需平台管理员在 OmniRAG 部署环境的 .env 中补充解析服务密钥（MINERU_API_KEY）后重启服务。"
                    + "在此之前仅 txt/md 纯文本文件可正常入库。";
        }
        if (lower.contains("unsupported") || lower.contains("file type")) {
            return "文档入库失败：服务端不支持该文件类型（" + m + "）。";
        }
        if (lower.contains("too large") || lower.contains("size")) {
            return "文档入库失败：文件超过服务端大小限制（" + m + "）。";
        }
        return "文档入库失败: " + m;
    }

    /**
     * OmniRAG 上传。
     *
     * <p>先做一次 precheck，能提前识别「同内容已存在 / 文件名相同但内容不同」，
     * 避免把重复文件塞进知识库。precheck 失败不影响主流程（服务端上传时会再校验一次）。
     *
     * <p>解析失败（例如服务端没配解析服务密钥，或同内容已在本工作区其他知识库建立索引）时，
     * 由 {@link #explainImportFailure(String, String)} 翻译为可操作的中文提示。
     */
    private List<String> uploadDocumentOmni(String datasetId, MultipartFile file) {
        try {
            byte[] content = file.getBytes();
            String fileName = file.getOriginalFilename();
            if (fileName == null || fileName.trim().isEmpty()) fileName = "upload.bin";

            String sha = OmniRagClient.sha256(content);
            try {
                JSONObject pre = omniRag.precheck(datasetId, fileName, content.length, sha);
                JSONArray items = pre == null ? null : pre.getJSONArray("items");
                if (items != null && !items.isEmpty()) {
                    JSONObject it = items.getJSONObject(0);
                    String verdict = it.getString("verdict");
                    if ("exact_duplicate".equals(verdict)) {
                        String existing = it.getString("existing_document_id");
                        // 只有「已就绪」的文档才能复用。failed / processing 的文档复用等于
                        // 把一个不可检索的残留当成功返回——用户会看到上传成功但知识库里查不到。
                        if (isReusableDocument(existing)) {
                            log.info("OmniRAG 知识库 {} 已存在同内容文档 {}，直接复用", datasetId, existing);
                            List<String> ids = new ArrayList<>();
                            ids.add(existing);
                            return ids;
                        }
                        log.info("OmniRAG 知识库 {} 存在同内容文档 {} 但状态不可复用，清理后重新上传", datasetId, existing);
                        purgeFailedDocument(existing);
                    }
                    if ("file_type_unsupported".equals(verdict) || "file_too_large".equals(verdict)) {
                        throw new IllegalStateException("文件不可入库（" + verdict + "），请检查类型或大小");
                    }
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                log.debug("OmniRAG precheck 跳过: {}", e.getMessage());
            }

            JSONObject root = omniRag.uploadDocument(datasetId, file, null);
            JSONObject doc = root.getJSONObject("document");
            JSONObject op = root.getJSONObject("operation");
            String docId = doc == null ? null : doc.getString("document_id");
            String opId = op == null ? null : op.getString("operation_id");
            log.info("OmniRAG 上传受理: doc={}, operation={}", docId, opId);

            if (docId == null) {
                throw new IllegalStateException("OmniRAG 上传未返回 document_id");
            }

            if (omniRagProps.isWaitForImport() && opId != null) {
                JSONObject done = omniRag.awaitOperation(opId, omniRagProps.getImportTimeoutSeconds());
                String st = done == null ? null : done.getString("status");
                if ("failed".equals(st)) {
                    JSONObject err = done.getJSONObject("error");
                    String msg = err == null ? "未知原因" : err.getString("message");
                    // 失败文档必须清掉：它既不可检索，又占着内容指纹，
                    // 重传同内容会被判 already indexed，形成连锁失败。
                    purgeFailedDocument(docId);
                    throw new IllegalStateException(explainImportFailure(msg, fileName));
                }
                if (!"succeeded".equals(st)) {
                    log.warn("OmniRAG 文档 {} 入库未在 {}s 内完成，current={}，转后台继续",
                            docId, omniRagProps.getImportTimeoutSeconds(), st);
                }
            }

            // 兜底复核：operation 报 succeeded 不等于 text_search 就绪，
            // 解析链路可能把文档置成 blocked/not_applicable。这里必须确认，
            // 否则前端显示「上传成功」但检索为空。
            if (omniRagProps.isWaitForImport()) {
                String cap = verifySearchable(docId);
                if (cap != null) {
                    purgeFailedDocument(docId);
                    throw new IllegalStateException(cap);
                }
            }
            List<String> ids = new ArrayList<>();
            ids.add(docId);
            return ids;
        } catch (IllegalStateException e) {
            throw e;
        } catch (OmniRagClient.OmniRagException e) {
            throw new IllegalStateException("上传到 OmniRAG 失败: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new IllegalStateException("上传到 OmniRAG 失败: " + e.getMessage(), e);
        }
    }

    /**
     * 手工拼装 multipart/form-data 报文。
     *
     * <p>filename 以 UTF-8 字节写入（不经 ISO-8859-1 转码），
     * 服务端按 RFC 7578 的 UTF-8 约定解析即可还原中文名。
     */
    private byte[] buildMultipartBody(String boundary, String fileName, byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 512);
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write("Content-Disposition: form-data; name=\"file\"; filename=\""
                .getBytes(StandardCharsets.UTF_8));
        out.write(fileName.getBytes(StandardCharsets.UTF_8));
        out.write("\"\r\n".getBytes(StandardCharsets.UTF_8));
        out.write("Content-Type: application/octet-stream\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        out.write(content);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    /**
     * 下载知识库中的原始文档字节。
     *
     * <p><b>OmniRAG</b>：没有「按 doc_id 直接取原件」的端点，
     * 需先列 artifacts 找到 {@code kind=original} 的那条，再读它的 content。
     * 若只有 {@code preview_pdf} 可用（原件被策略清理），退回使用 preview。
     *
     * <p><b>RagFlow</b>：{@code GET /api/v1/datasets/{ds}/documents/{doc}} 直接返回文件原始内容。
     */
    /**
     * 取知识库文档的原始文件名（含扩展名）。
     *
     * <p>下载接口的 {@code Content-Disposition} 和预览接口的格式判定都依赖它：
     * 前端传了 fileName 就直接用，没传（例如直接用 Swagger/curl 调接口）时回查服务端，
     * 避免把 {@code .txt}、{@code .pdf} 一律当成 {@code .docx} 丢给 OOXML 解析器。
     *
     * @return 查不到时返回 null，由调用方降级处理
     */
    public String getDocumentFileName(String datasetId, String documentId) {
        if (documentId == null || documentId.trim().isEmpty()) return null;
        try {
            if (useOmniRag()) {
                JSONObject doc = omniRag.getDocument(documentId);
                if (doc == null) return null;
                JSONObject d = doc.getJSONObject("document");
                if (d == null) d = doc;
                String name = d == null ? null : d.getString("filename");
                return (name == null || name.trim().isEmpty()) ? null : name.trim();
            }
            HttpGet get = new HttpGet(uri("/api/v1/datasets/" + datasetId
                    + "/documents/" + documentId));
            get.setHeader("Authorization", "Bearer " + apiKey);
            try (CloseableHttpClient client = buildClient();
                 CloseableHttpResponse resp = client.execute(get)) {
                if (resp.getStatusLine().getStatusCode() != 200) return null;
                HttpEntity entity = resp.getEntity();
                if (entity == null) return null;
                JSONObject root = JSON.parseObject(EntityUtils.toString(entity, StandardCharsets.UTF_8));
                JSONArray docs = root == null ? null : root.getJSONArray("docs");
                if (docs == null || docs.isEmpty()) return null;
                String name = docs.getJSONObject(0).getString("name");
                return (name == null || name.trim().isEmpty()) ? null : name.trim();
            }
        } catch (Exception e) {
            log.debug("查询文档 {} 文件名失败: {}", documentId, e.getMessage());
            return null;
        }
    }

    public byte[] downloadDocument(String datasetId, String documentId, String fileName) {
        if (useOmniRag()) return downloadDocumentOmni(documentId);
        // ★ 审计 M-05：ID 拼进 URL path 前必须校验，避免 ../ 越库
        requireSafeId("datasetId", datasetId);
        requireSafeId("documentId", documentId);
        try {
            HttpGet get = new HttpGet(uri("/api/v1/datasets/" + datasetId + "/documents/" + documentId));
            get.setHeader("Authorization", "Bearer " + apiKey);
            try (CloseableHttpClient client = buildClient();
                 CloseableHttpResponse resp = client.execute(get)) {
                int status = resp.getStatusLine().getStatusCode();
                if (status != 200) {
                    String msg = readError(resp);
                    throw new IllegalStateException("从 RagFlow 下载文档失败（HTTP " + status + "）: " + msg);
                }
                HttpEntity entity = resp.getEntity();
                if (entity == null) return new byte[0];
                try (InputStream in = entity.getContent();
                     ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    return bos.toByteArray();
                }
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("从 RagFlow 下载文档失败: " + e.getMessage(), e);
        }
    }

    /**
     * OmniRAG 取原件。
     *
     * <p>优先级：{@code original} → {@code preview_pdf} → 任意可用 artifact。
     * 之所以保留 preview 兜底，是因为 shared 资源可能关闭了原件下载
     * （{@code allow_original_download=false}），但预览 PDF 通常仍可读，
     * 对「用库内文件重新生成设计文档」这个场景已经够用。
     */
    private byte[] downloadDocumentOmni(String documentId) {
        JSONArray arts = omniRag.listArtifacts(documentId);
        String wantOriginal = null;
        String wantPreview = null;
        String anyAvailable = null;
        for (int i = 0; i < arts.size(); i++) {
            JSONObject a = arts.getJSONObject(i);
            if (a == null) continue;
            if (!"available".equals(a.getString("status"))) continue;
            String kind = a.getString("kind");
            String aid = a.getString("artifact_id");
            if (aid == null) continue;
            if ("original".equals(kind) && wantOriginal == null) wantOriginal = aid;
            else if ("preview_pdf".equals(kind) && wantPreview == null) wantPreview = aid;
            if (anyAvailable == null) anyAvailable = aid;
        }
        String pick = wantOriginal != null ? wantOriginal
                : (wantPreview != null ? wantPreview : anyAvailable);
        if (pick == null) {
            throw new IllegalStateException("OmniRAG 文档 " + documentId
                    + " 没有可用的原件/预览制品（可能仍在解析或已被清理）");
        }
        if (wantOriginal == null) {
            log.warn("OmniRAG 文档 {} 无 original 制品，退回使用 {}", documentId,
                    wantPreview != null ? "preview_pdf" : "首个可用制品");
        }
        return omniRag.downloadArtifact(documentId, pick);
    }

    /**
     * 删除知识库中的文档。
     *
     * <p><b>OmniRAG</b>：删除是异步 operation，这里逐个提交并等待到终态，
     * 只有 {@code succeeded} 才计入删除数。
     */
    public int deleteDocuments(String datasetId, List<String> documentIds) {
        if (documentIds == null || documentIds.isEmpty()) return 0;
        if (useOmniRag()) {
            int ok = 0;
            for (String id : documentIds) {
                if (id == null || id.trim().isEmpty()) continue;
                try {
                    JSONObject op = omniRag.deleteDocument(id.trim(), "purge");
                    String opId = op == null ? null : op.getString("operation_id");
                    JSONObject done = opId == null ? op : omniRag.awaitOperation(opId, 60);
                    String st = done == null ? null : done.getString("status");
                    if ("succeeded".equals(st) || opId == null) {
                        ok++;
                    } else {
                        log.warn("OmniRAG 删除文档 {} 未成功: status={}", id, st);
                    }
                } catch (Exception e) {
                    log.warn("OmniRAG 删除文档 {} 失败: {}", id, e.getMessage());
                }
            }
            return ok;
        }
        try {
            // HttpDelete 在 httpclient 4.5 里不能带请求体，
            // 而 RagFlow 的删除接口要求 body 里传 ids → 用自定义的 DELETE+body 请求
            HttpDeleteWithBody del = new HttpDeleteWithBody(uri("/api/v1/datasets/" + datasetId + "/documents"));
            del.setHeader("Authorization", "Bearer " + apiKey);
            del.setHeader("Content-Type", "application/json");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ids", documentIds);
            del.setEntity(new StringEntity(JSON.toJSONString(body), StandardCharsets.UTF_8));

            String resp = execute(del);
            JSONObject root = JSON.parseObject(resp);
            checkCode(root, "删除文档");
            JSONObject data = root.getJSONObject("data");
            return data == null ? 0 : (data.getInteger("deleted") == null ? 0 : data.getInteger("deleted"));
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("删除 RagFlow 文档失败: " + e.getMessage(), e);
        }
    }

    /** 带请求体的 DELETE 请求（httpclient 的 HttpDelete 不支持 entity） */
    static class HttpDeleteWithBody extends org.apache.http.client.methods.HttpEntityEnclosingRequestBase {
        HttpDeleteWithBody(URI uri) {
            super();
            setURI(uri);
        }

        @Override
        public String getMethod() {
            return "DELETE";
        }
    }

    /* ============================================================
     *  检索 / 问答支撑
     * ============================================================ */

    /** 向量检索是否可用（配置开关 / OmniRAG 恒可用） */
    public boolean isVectorRetrievalEnabled() {
        // OmniRAG 自带完整检索链路，不存在 RagFlow 那种 Embedding 不可用的问题
        if (useOmniRag()) return true;
        return retrievalEnabled;
    }

    /** 一次检索最多取多少块 */
    public int defaultTopK() {
        return useOmniRag() ? Math.max(1, omniRagProps.getTopK()) : 10;
    }

    /**
     * 服务端检索（OmniRAG 为 {@code /retrievals}，RagFlow 为 {@code /retrieval}）。
     *
     * <p>失败不抛异常，返回空列表交由调用方降级到本地检索——
     * 知识库问答不应因为检索服务抖动而整体不可用。
     */
    public List<RagHit> retrieveByVector(String datasetId, String question, int topK) {
        // 单库入口：内部委托给多库版本，语义完全等价
        return retrieveByVector(datasetId == null || datasetId.trim().isEmpty()
                ? java.util.Collections.<String>emptyList()
                : java.util.Collections.singletonList(datasetId.trim()), question, topK);
    }

    /**
     * 服务端检索（<b>多库合并</b>）。
     *
     * <p><b>为什么需要多库</b>：知识库按盆地/专题拆分（河套盆地、二连盆地、油气集输……），
     * 用户问「二连的井」时若只查工作台默认库，必然召回一屏无关内容。RagFlow 的
     * {@code /api/v1/retrieval} 支持一次传多个 {@code dataset_ids} 并统一排序返回，
     * 实测：问「集输管线腐蚀」时单查河套库只回钻井文档，三库合并才能召回
     * {@code 巴712X/巴96X/巴713X} 等二连井的片段。
     *
     * <p><b>⚠️ {@code dataset_ids} 是必填参数</b>：不传或传空数组，RagFlow 返回
     * {@code code:102 "dataset_ids is required."}（已实测）。所以「访问整个知识库」
     * 在协议层不存在，必须显式枚举库 ID —— 调用方应传入
     * {@link #resolveAllDatasetIds()} 的结果。
     *
     * <p>失败不抛异常，返回空列表交由调用方降级到本地检索。
     */
    public List<RagHit> retrieveByVector(List<String> datasetIds, String question, int topK) {
        if (datasetIds == null || datasetIds.isEmpty()) return new ArrayList<>();
        if (useOmniRag()) return retrieveOmni(datasetIds.get(0), question, topK);

        List<RagHit> out = new ArrayList<>();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dataset_ids", datasetIds);
        body.put("question", question);
        body.put("top_n", topK);
        body.put("similarity_threshold", similarityThreshold);
        body.put("vector_similarity_weight", vectorSimilarityWeight);

        JSONObject root;
        try {
            root = postJson("/api/v1/retrieval", body);
        } catch (Exception e) {
            log.warn("RagFlow 向量检索不可用: {}", e.getMessage());
            return out;
        }
        if (root == null) return out;
        Integer code = root.getInteger("code");
        if (code == null || code != 0) {
            log.warn("RagFlow 向量检索返回错误: code={}, message={}", code, root.getString("message"));
            return out;
        }
        JSONObject data = root.getJSONObject("data");
        if (data == null) return out;
        JSONArray chunks = data.getJSONArray("chunks");
        if (chunks == null) return out;

        for (int i = 0; i < chunks.size(); i++) {
            JSONObject c = chunks.getJSONObject(i);
            if (c == null) continue;
            String content = c.getString("content");
            if (content == null || content.trim().isEmpty()) continue;
            RagHit h = new RagHit();
            h.setContent(content.trim());
            h.setDocumentName(c.getString("document_keyword"));
            h.setDocumentId(c.getString("document_id"));
            Double sim = c.getDouble("similarity");
            h.setSimilarity(sim == null ? 0d : sim);
            h.setSource("ragflow");
            out.add(h);
        }
        return out;
    }

    /**
     * OmniRAG 检索。
     *
     * <p>响应里的 {@code sources[]} 每项含 {@code content}、{@code rank}、
     * {@code document.title}、{@code section.title}、{@code content_type}。
     * 这里映射到 {@link RagHit}：
     * <ul>
     *   <li>{@code content} 取片段正文；表格类内容用 {@code [表格] 前缀} 标注</li>
     *   <li>{@code similarity} 由 {@code rank} 反推为单调递减的 0~1 值
     *       （OmniRAG V1 不直接返回 cosine 分数）</li>
     *   <li>{@code documentName} 优先用文档标题，缺失时用 section 标题</li>
     * </ul>
     * <p><b>为什么这里必须重试</b>：OmniRAG 的 {@code /retrievals} 会偶发返回
     * {@code 503 / QUERY_FAILED}（实测同一问题连续请求约 1/3 概率命中），
     * 且错误体里 {@code retryable=false} —— 服务端自己认为不可重试，但实测
     * 紧接着重试几乎必然成功。若不重试，一次抖动就会让整条问答链路降级到
     * 本地关键词检索，用户看到的是「原文摘录」而非模型归纳，且来源标记为
     * {@code local}，排查时极易误判成「OmniRAG 没接通」。
     *
     * <p><b>为什么是「时间预算」而不是「固定次数」</b>：OmniRAG 单次检索本身就要
     * 7~12 秒（实测 6 连测全部 200，7.3/7.5/7.6/7.7/12.3/12.6 秒），
     * 固定 3 次 ≈ 24 秒，一旦碰上「连续 503」就必然降级。这里以
     * {@link #OMNI_RETRY_BUDGET_MS} 为总预算、{@link #OMNI_MAX_ATTEMPTS} 为次数上限，
     * 两者先到者为限 —— 服务端恢复快就少等，恢复慢也不会把请求挂死。
     * <p><b>退避为什么这么短</b>：单次请求已经耗 8~12 秒，服务端上一个 query 任务
     * 基本已经释放，再叠加长退避只会让用户干等，收益极低。
     */
    private static final int OMNI_MAX_ATTEMPTS = 6;

    /**
     * 检索重试总预算（毫秒）。
     *
     * <p>按「单次 8~12s × 4~5 次」估，取 60s；前端 {@code request.js} 超时 300s，
     * 留足余量。注意本预算只覆盖检索阶段，之后还有 LLM 与本地组装。
     */
    private static final long OMNI_RETRY_BUDGET_MS = 60_000L;

    private List<RagHit> retrieveOmni(String datasetId, String question, int topK) {
        List<RagHit> out = new ArrayList<>();
        JSONArray sources = null;
        long start = System.currentTimeMillis();
        int attempt = 0;
        while (true) {
            attempt++;
            try {
                long t1 = System.currentTimeMillis();
                sources = omniRag.retrieve(datasetId, question, Math.max(1, topK));
                if (attempt > 1) {
                    log.info("OmniRAG 检索第 {} 次尝试成功（本次 {}ms，累计 {}ms）",
                            attempt, System.currentTimeMillis() - t1,
                            System.currentTimeMillis() - start);
                }
                break;
            } catch (Exception e) {
                long elapsed = System.currentTimeMillis() - start;
                boolean noBudget = elapsed >= OMNI_RETRY_BUDGET_MS;
                boolean last = attempt >= OMNI_MAX_ATTEMPTS || noBudget;
                log.warn("OmniRAG 检索失败（第 {}/{} 次，已耗 {}ms）{}: {}",
                        attempt, OMNI_MAX_ATTEMPTS, elapsed,
                        last ? "，放弃并降级本地检索" : "，稍后重试",
                        e.getMessage());
                if (last) return out;
                try {
                    // 短退避即可：单次请求已耗 8~12s，服务端上一个 query 早已释放。
                    // 300/600/900/1200/1500ms，总退避约 4.5s，相对 60s 预算可忽略。
                    Thread.sleep(300L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return out;
                }
            }
        }
        if (sources == null || sources.isEmpty()) return out;

        for (int i = 0; i < sources.size(); i++) {
            JSONObject s = sources.getJSONObject(i);
            if (s == null) continue;
            String content = s.getString("content");
            if (content == null || content.trim().isEmpty()) continue;

            String type = s.getString("content_type");
            String prefix = "";
            if ("table".equals(type) || "table_slice".equals(type)) prefix = "[表格] ";
            else if ("image".equals(type) || "chart".equals(type)) prefix = "[图片] ";

            RagHit h = new RagHit();
            h.setContent(prefix + content.trim());

            JSONObject doc = s.getJSONObject("document");
            JSONObject sec = s.getJSONObject("section");
            String docTitle = doc == null ? null : doc.getString("title");
            String secTitle = sec == null ? null : sec.getString("title");
            String name = docTitle;
            if (name == null || name.trim().isEmpty()) name = secTitle;
            if ((name == null || name.trim().isEmpty())
                    || (secTitle != null && !secTitle.trim().isEmpty()
                    && !secTitle.equals(name))) {
                // 章节信息对定位很关键，拼进来源名方便前端展示「文档 > 章节」
                String d = (docTitle == null || docTitle.trim().isEmpty()) ? "未命名文档" : docTitle.trim();
                if (secTitle != null && !secTitle.trim().isEmpty()) {
                    name = d + " > " + secTitle.trim();
                } else if (name == null || name.trim().isEmpty()) {
                    name = d;
                }
            }
            h.setDocumentName(name);
            h.setDocumentId(doc == null ? null : doc.getString("document_id"));

            Integer rank = s.getInteger("rank");
            int r = rank == null ? (i + 1) : rank;
            // rank 1 → 1.0，rank 越大越趋近 0.5，保持「第一命中分最高」的单调性
            h.setSimilarity(Math.max(0.5d, 1.0d - (r - 1) * 0.05d));
            h.setSource("omnirag");
            out.add(h);
        }
        return out;
    }

    /**
     * 读取知识库全部文档的纯文本，切块后做本地关键词检索。
     *
     * <p>这是 {@code KnowledgeQaService} 在服务端检索不可用时的兜底路径。
     * 压裂设计文档单份 1~3 万字，一个知识库通常只有十几份，直接读原文是可行的。
     *
     * <p><b>OmniRAG 的差异</b>：{@code status=active} 的文档里，
     * 只有 {@code text_search} capability 为 ready 的才真正可读；
     * 解析失败或仍在处理的文档直接跳过，避免读到空内容或半成品。
     *
     * @param datasetId 知识库 ID
     * @param maxDocs   最多读取的文档数（防止知识库过大拖慢响应）
     */
    public List<DocumentText> loadDocumentTexts(String datasetId, int maxDocs) {
        List<DocumentText> out = new ArrayList<>();
        if (useOmniRag()) {
            List<JSONObject> docs = omniRag.listDocuments(datasetId, "active", Math.max(1, maxDocs));
            for (JSONObject o : docs) {
                if (o == null) continue;
                String cap = OmniRagClient.capabilityStatus(o, "text_search");
                if (!"ready".equals(cap)) {
                    log.debug("跳过未就绪文档 {}: text_search={}", o.getString("filename"), cap);
                    continue;
                }
                String id = o.getString("document_id");
                String name = o.getString("filename");
                try {
                    byte[] bytes = downloadDocumentOmni(id);
                    if (bytes == null || bytes.length == 0) continue;
                    String text = DocTextExtractor.extract(name, bytes);
                    if (text == null || text.trim().isEmpty()) continue;
                    out.add(new DocumentText(id, name, text));
                } catch (Exception e) {
                    log.warn("读取知识库文档 {} 失败: {}", name, e.getMessage());
                }
            }
            return out;
        }

        List<RagDocument> docs = listDocumentsRagflow(datasetId, 1, Math.max(1, maxDocs));
        for (RagDocument d : docs) {
            try {
                byte[] bytes = downloadDocument(datasetId, d.getId(), d.getName());
                if (bytes == null || bytes.length == 0) continue;
                String text = DocTextExtractor.extract(d.getName(), bytes);
                if (text == null || text.trim().isEmpty()) continue;
                out.add(new DocumentText(d.getId(), d.getName(), text));
            } catch (Exception e) {
                log.warn("读取知识库文档 {} 失败: {}", d.getName(), e.getMessage());
            }
        }
        return out;
    }

    /**
     * 批量读取「可被本地检索」的全部文档正文。
     *
     * <p>与 {@link #loadDocumentTexts} 的区别：这里**全量遍历**（内部循环翻页），
     * 而不是只取前 N 份。用于统计「这个库整体在讲什么」这类需求——
     * 只抽样前 30 份会得出错误结论：实测河套库里「压裂知识库」「油气生产与集输」
     * 排在文档列表最前面，只抓前 30 份就会推荐「压裂有哪些要求？」，
     * 而该库 278 份中压裂类仅占 2 份。
     *
     * @param datasetId 知识库 ID
     * @param maxDocs   硬上限（防止超大库拖死），传 0 或负数表示不设额外限制
     */
    public List<DocumentText> loadAllDocumentTexts(String datasetId, int maxDocs) {
        return loadAllDocumentTexts(datasetId, maxDocs, 300);
    }

    /**
     * @param maxDocs     文档总硬上限（<=0 不限制）
     * @param pageSize    每页拉取的文档元数据条数
     */
    public List<DocumentText> loadAllDocumentTexts(String datasetId, int maxDocs, int pageSize) {
        List<DocumentText> out = new ArrayList<>();
        if (datasetId == null || datasetId.trim().isEmpty()) return out;
        int ps = Math.max(10, pageSize);
        int limit = maxDocs <= 0 ? Integer.MAX_VALUE : maxDocs;

        if (useOmniRag()) {
            // OmniRAG 侧直接多取，省去多次往返
            List<JSONObject> docs = omniRag.listDocuments(datasetId, "active", Math.min(limit, 500));
            for (JSONObject o : docs) {
                if (o == null || out.size() >= limit) break;
                String cap = OmniRagClient.capabilityStatus(o, "text_search");
                if (!"ready".equals(cap)) continue;
                String name = o.getString("filename");
                try {
                    byte[] bytes = downloadDocumentOmni(o.getString("document_id"));
                    if (bytes == null || bytes.length == 0) continue;
                    String text = DocTextExtractor.extract(name, bytes);
                    if (text == null || text.trim().isEmpty()) continue;
                    out.add(new DocumentText(o.getString("document_id"), name, text));
                } catch (Exception e) {
                    log.debug("读取文档 {} 失败: {}", name, e.getMessage());
                }
            }
            return out;
        }

        int page = 1;
        while (out.size() < limit) {
            List<RagDocument> docs;
            try {
                docs = listDocumentsRagflow(datasetId, page, ps);
            } catch (Exception e) {
                log.warn("枚举文档失败 dataset={} page={}: {}", datasetId, page, e.getMessage());
                break;
            }
            if (docs == null || docs.isEmpty()) break;
            for (RagDocument d : docs) {
                if (out.size() >= limit) break;
                try {
                    byte[] bytes = downloadDocument(datasetId, d.getId(), d.getName());
                    if (bytes == null || bytes.length == 0) continue;
                    String text = DocTextExtractor.extract(d.getName(), bytes);
                    if (text == null || text.trim().isEmpty()) continue;
                    out.add(new DocumentText(d.getId(), d.getName(), text));
                } catch (Exception e) {
                    log.debug("读取文档 {} 失败: {}", d.getName(), e.getMessage());
                }
            }
            if (docs.size() < ps) break;   // 已到最后一页
            page++;
        }
        return out;
    }

    /**
     * 只拉「文档名清单」，不下载正文。用于需要全量文档名做统计、但正文代价过高的场景。
     *
     * @param datasetId 知识库 ID
     * @param maxDocs   最多取多少条，<=0 表示不限
     */
    public List<String> listAllDocumentNames(String datasetId, int maxDocs) {
        List<String> out = new ArrayList<>();
        for (RagDocument d : listAllDocuments(datasetId, maxDocs)) {
            if (d.getName() != null) out.add(d.getName());
        }
        return out;
    }

    /**
     * 全量拉文档元数据（翻页取齐），含 id。用于「按名挑出某几份文档再精确下载」。
     *
     * <p>为什么需要「按名精确下载」：{@link #loadAllDocumentTexts} 只能从第一份开始顺序取，
     * 若调用方只想要清单里第 1、50、100、150 份，它会把中间不需要的也一并下载+解析。
     * 实测 30 份采样因此白下载了 23 份（只有 7 份命中），耗时 37s。
     *
     * @param maxDocs 最多取多少条，<=0 表示不限
     */
    public List<RagDocument> listAllDocuments(String datasetId, int maxDocs) {
        List<RagDocument> out = new ArrayList<>();
        if (datasetId == null || datasetId.trim().isEmpty()) return out;
        int limit = maxDocs <= 0 ? Integer.MAX_VALUE : maxDocs;
        int ps = 200;
        int page = 1;
        while (out.size() < limit) {
            List<RagDocument> docs;
            try {
                docs = listDocuments(datasetId, page, ps);
            } catch (Exception e) {
                log.warn("枚举文档失败 dataset={} page={}: {}", datasetId, page, e.getMessage());
                break;
            }
            if (docs == null || docs.isEmpty()) break;
            for (RagDocument d : docs) {
                if (out.size() >= limit) break;
                out.add(d);
            }
            if (docs.size() < ps) break;
            page++;
        }
        return out;
    }

    /**
     * 按文档元数据精确下载并解析正文（只处理传入的那几份，不做任何额外遍历）。
     *
     * @param datasetId 知识库 ID
     * @param docs      要读的文档（一般来自 {@link #listAllDocuments}）
     * @param maxChars  单份最多保留多少字（<=0 表示不截断）
     */
    public List<DocumentText> loadTextsByDocs(String datasetId, List<RagDocument> docs, int maxChars) {
        List<DocumentText> out = new ArrayList<>();
        if (datasetId == null || docs == null || docs.isEmpty()) return out;
        for (RagDocument d : docs) {
            if (d == null || d.getId() == null) continue;
            try {
                byte[] bytes = useOmniRag()
                        ? downloadDocumentOmni(d.getId())
                        : downloadDocument(datasetId, d.getId(), d.getName());
                if (bytes == null || bytes.length == 0) continue;
                String text = DocTextExtractor.extract(d.getName(), bytes);
                if (text == null || text.trim().isEmpty()) continue;
                if (maxChars > 0 && text.length() > maxChars) text = text.substring(0, maxChars);
                out.add(new DocumentText(d.getId(), d.getName(), text));
            } catch (Exception e) {
                log.debug("读取文档 {} 失败: {}", d.getName(), e.getMessage());
            }
        }
        return out;
    }

    /** 文档纯文本 */
    @lombok.Data
    @lombok.AllArgsConstructor
    public static class DocumentText {
        private String documentId;
        private String documentName;
        private String text;
    }

    /**
     * 按行/句切块。
     *
     * <p>文档正文按 {@code \n} 分段，累积到 {@code chunkSize} 字就成块，
     * 相邻块之间保留 {@code overlap} 字重叠，避免答案正好被切断在块边界。
     */
    public static List<String> chunk(String text, int chunkSize, int overlap) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        int size = Math.max(200, chunkSize);
        int ov = Math.max(0, Math.min(overlap, size / 2));

        String[] lines = text.split("\n");
        StringBuilder buf = new StringBuilder();
        for (String line : lines) {
            String ln = line.trim();
            if (ln.isEmpty()) continue;
            // 单行过长（表格行等）直接硬切
            if (ln.length() > size) {
                if (buf.length() > 0) {
                    out.add(buf.toString());
                    buf.setLength(0);
                }
                for (int i = 0; i < ln.length(); i += size - ov) {
                    out.add(ln.substring(i, Math.min(ln.length(), i + size)));
                    if (i + size >= ln.length()) break;
                }
                continue;
            }
            if (buf.length() + ln.length() + 1 > size && buf.length() > 0) {
                out.add(buf.toString());
                // 保留尾部作为重叠
                String prev = buf.toString();
                buf.setLength(0);
                if (ov > 0 && prev.length() > ov) {
                    buf.append(prev.substring(prev.length() - ov)).append('\n');
                }
            }
            buf.append(ln).append('\n');
        }
        if (buf.length() > 0) out.add(buf.toString());
        return out;
    }

    private JSONObject postJson(String path, Map<String, Object> body) throws Exception {
        HttpPost post = new HttpPost(uri(path));
        post.setHeader("Authorization", "Bearer " + apiKey);
        post.setHeader("Content-Type", "application/json");
        post.setEntity(new StringEntity(JSON.toJSONString(body), StandardCharsets.UTF_8));
        String resp = execute(post);
        return JSON.parseObject(resp);
    }

    /* ============================================================
     *  内部工具
     * ============================================================ */

    private JSONObject getJson(String path) {
        try {
            HttpGet get = new HttpGet(uri(path));
            get.setHeader("Authorization", "Bearer " + apiKey);
            String body = execute(get);
            JSONObject root = JSON.parseObject(body);
            checkCode(root, path);
            return root;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("调用 RagFlow 失败: " + e.getMessage(), e);
        }
    }

    private String execute(HttpUriRequest request) throws Exception {
        try (CloseableHttpClient client = buildClient();
             CloseableHttpResponse resp = client.execute(request)) {
            int status = resp.getStatusLine().getStatusCode();
            HttpEntity entity = resp.getEntity();
            String body = entity == null ? "" : EntityUtils.toString(entity, StandardCharsets.UTF_8);
            if (status != 200) {
                throw new IllegalStateException("RagFlow 返回 HTTP " + status + ": " + body);
            }
            return body;
        }
    }

    private String readError(CloseableHttpResponse resp) {
        try {
            HttpEntity entity = resp.getEntity();
            return entity == null ? "" : EntityUtils.toString(entity, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** RAGFlow 业务码检查：code != 0 一律视为失败 */
    private void checkCode(JSONObject root, String what) {
        if (root == null) throw new IllegalStateException("RagFlow 响应为空: " + what);
        Integer code = root.getInteger("code");
        if (code == null || code != 0) {
            String msg = root.getString("message");
            throw new IllegalStateException("RagFlow " + what + " 失败: " + (msg == null ? root.toJSONString() : msg));
        }
    }

    private URI uri(String path) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return URI.create(base + path);
    }

    /** RagFlow / OmniRAG 的资源 ID 只允许字母数字与 _ - . ，长度 1~128（不含 / 与 \） */
    private static final java.util.regex.Pattern SAFE_ID =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_.-]{1,128}$");

    /**
     * ID 合法性校验。
     *
     * <p><b>★ 审计修复 M-05</b>：RagFlow 的 REST 路径
     * {@code /api/v1/datasets/{id}/documents/{id}} 直接把 ID 拼进 URL path。
     * 若 ID 来自请求参数且未校验，传 {@code ..} 之类即可访问其它知识库的文档
     * （越权）。这里做严格白名单，不合格直接抛，不做「尽量清洗」。
     */
    private void requireSafeId(String name, String id) {
        if (id == null || !SAFE_ID.matcher(id).matches() || id.contains("..")) {
            throw new IllegalArgumentException("非法的 " + name + ": " + id);
        }
    }

    /**
     * 构建 HttpClient。
     *
     * <p><b>★ 安全审计修复 H-04</b>：原实现<b>无条件</b>使用
     * {@code TrustAllStrategy + NoopHostnameVerifier}，等于把 RagFlow 这条链路的
     * TLS 校验彻底关闭 —— 同网段任何人都能做中间人，读到知识库原文、篡改返回。
     * 这与 {@code LLMService} 已有的「开关 + 主机白名单」做法不一致。
     *
     * <p>现改为与 LLMService 对齐：
     * <ol>
     *   <li>默认走标准 TLS 校验；</li>
     *   <li>仅当 {@code ragflow.trust-all-certs=true} <b>且</b> 目标主机在
     *       {@code ragflow.insecure-hosts} 白名单内时才放宽（企业 CA 自签场景）；</li>
     *   <li>放宽时打 WARN，便于巡检发现。</li>
     * </ol>
     */
    private CloseableHttpClient buildClient() throws Exception {
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(15000)
                .setConnectionRequestTimeout(15000)
                .setSocketTimeout(300000)
                .build();

        if (!trustAllCerts || !hostInInsecureList()) {
            if (trustAllCerts) {
                log.warn("ragflow.trust-all-certs 已开启，但 {} 不在 insecure-hosts 白名单内，保持默认证书校验", hostOf(baseUrl));
            }
            return HttpClients.custom()
                    .setDefaultRequestConfig(config)
                    .build();
        }

        /* [安全清理-中风险] TrustAll / NoopHostnameVerifier 分支已删除，始终走默认证书校验
        log.warn("RagFlow 客户端对 {} 放宽了证书校验（ragflow.trust-all-certs=true）", hostOf(baseUrl));
        SSLContext sslContext = SSLContexts.custom()
                .loadTrustMaterial(null, new TrustAllStrategy())
                .build();
        SSLConnectionSocketFactory factory = new SSLConnectionSocketFactory(
                sslContext, NoopHostnameVerifier.INSTANCE);
        return HttpClients.custom()
                .setSSLSocketFactory(factory)
                .setDefaultRequestConfig(config)
                .build();
        */
        log.warn("ragflow.trust-all-certs 已忽略（安全清理）：对 {} 仍使用默认证书校验", hostOf(baseUrl));
        return HttpClients.custom()
                .setDefaultRequestConfig(config)
                .build();
    }

    /** 当前 baseUrl 的主机是否命中 insecure-hosts 白名单 */
    private boolean hostInInsecureList() {
        String host = hostOf(baseUrl);
        if (host == null || host.isEmpty()) return false;
        if (insecureHosts == null || insecureHosts.trim().isEmpty()) return false;
        for (String h : insecureHosts.split(",")) {
            if (h.trim().equalsIgnoreCase(host)) return true;
        }
        return false;
    }

    private static String hostOf(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            return java.net.URI.create(url).getHost();
        } catch (Exception e) {
            return "";
        }
    }
}
