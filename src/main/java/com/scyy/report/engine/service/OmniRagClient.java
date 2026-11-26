package com.scyy.report.engine.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.scyy.report.engine.config.OmniRagProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpEntity;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * OmniRAG Public API V1 客户端。
 *
 * <p>只做「协议层」：认证头、路径拼接、multipart 拼装、错误码识别、
 * 异步 operation 轮询。业务语义（知识库/文档的统一模型）由
 * {@link RagFlowService} 适配。
 *
 * <p><b>路径约定</b>：所有请求为 {@code {baseUrl}/api/v1/...}，
 * {@code baseUrl} 不含 {@code /api/v1}。
 *
 * <p><b>认证</b>：{@code Authorization: Bearer omr_xxx}。
 * {@code omr_} 前缀缺失或 Key 被吊销/过期时返回 401 {@code API_KEY_INVALID}。
 *
 * <p><b>错误模型</b>：失败时响应体形如
 * <pre>
 * {"error":{"code":"PERMISSION_DENIED","message":"...","request_id":"req_xxx",
 *          "retryable":false,"details":{}}}
 * </pre>
 * 这里统一解析为 {@link OmniRagException}，只对 {@code retryable=true} 的错误重试。
 */
@Slf4j
@Service
public class OmniRagClient {

    /**
     * OmniRAG 调用异常。
     *
     * <p>区分「协议/网络错误」与「业务错误码」，便于上层决定是降级还是直接报错。
     */
    public static class OmniRagException extends RuntimeException {
        private final int httpStatus;
        private final String code;
        private final String requestId;
        private final boolean retryable;

        public OmniRagException(String message, int httpStatus, String code,
                                String requestId, boolean retryable) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
            this.requestId = requestId;
            this.retryable = retryable;
        }

        public int getHttpStatus() {
            return httpStatus;
        }

        public String getCode() {
            return code;
        }

        public String getRequestId() {
            return requestId;
        }

        public boolean isRetryable() {
            return retryable;
        }
    }

    @Autowired
    private OmniRagProperties props;

    /* ============================================================
     *  基础信息
     * ============================================================ */

    public boolean isConfigured() {
        return props.isEnabled()
                && notBlank(props.getBaseUrl())
                && notBlank(props.getApiKey());
    }

    /** 服务健康检查。{@code GET /api/v1/status} 免 Key，可用于启动自检 */
    public JSONObject status() {
        return getJson("/api/v1/status", false);
    }

    /** 当前 Key 的身份、scope 与资源授权 */
    public JSONObject me() {
        return getJson("/api/v1/me", true);
    }

    /* ============================================================
     *  启动自检
     * ============================================================ */

    /**
     * 启动时打印知识库连接情况（只打日志，绝不抛异常）。
     *
     * <p><b>为什么要单独做这件事</b>：线上曾出现「后端连不上知识库，
     * 但页面只有一个模糊报错」的情况，排查全靠翻日志。
     * 这里在启动阶段就把 4 件事一次说清楚：
     * <ol>
     *   <li>配置是否完整（enabled / base-url / api-key）</li>
     *   <li>HTTP 是否通（{@code /api/v1/status}，免 Key）</li>
     *   <li>Key 是否有效（{@code /api/v1/me}，验认证）</li>
     *   <li>能列出几个知识库（{@code /api/v1/knowledge-bases}，验授权）</li>
     * </ol>
     *
     * <p>⚠️ 这里必须 catch Throwable：线上网络不通时，
     * 如果让异常冒出去会导致整个应用启动失败，那是不可接受的。
     *
     * @param startupRetries 首次失败后额外重试次数（网络抖动很常见）
     * @return 自检结论；任何一步失败都返回 failed=true 的结果对象，不抛异常
     */
    public StartupCheck startupCheck(int startupRetries) {
        StartupCheck r = new StartupCheck();
        r.baseUrl = props.getBaseUrl();
        r.enabled = props.isEnabled();
        r.configured = isConfigured();
        r.workbenchKbId = props.getWorkbenchKbId();

        // ① 配置不全，直接给出结论，不发请求
        if (!r.configured) {
            r.failed = true;
            r.stage = "配置检查";
            r.message = !props.isEnabled()
                    ? "omnirag.enabled=false，未启用"
                    : (!notBlank(props.getBaseUrl()) ? "omnirag.base-url 为空"
                    : "omnirag.api-key 为空");
            return r;
        }

        long t0 = System.currentTimeMillis();
        int attempts = Math.max(1, startupRetries + 1);
        Exception last = null;

        for (int i = 1; i <= attempts; i++) {
            try {
                // ② 服务存活（免 Key）
                r.stage = "服务连通性";
                JSONObject st = status();
                r.statusOk = true;
                r.serviceVersion = st == null ? null : st.getString("version");
                r.serviceName = st == null ? null : st.getString("name");

                // ③ Key 有效性 + 账号授权范围
                r.stage = "API Key 校验";
                JSONObject me = me();
                if (me != null) {
                    r.apiKeyValid = true;
                    r.accountName = firstNonBlank(
                            me.getString("display_name"),
                            me.getString("name"),
                            me.getString("service_account_name"),
                            me.getString("id"));
                    // ⚠️ /me 的 resource_grants 为空数组 = 该调用方账号一个库都没被授权。
                    //    此时 /knowledge-bases 会返回 items:[]（HTTP 200，不报错），
                    //    极易被误判成「知识库是空的」，实际是授权没做。
                    JSONArray grants = me.getJSONArray("resource_grants");
                    r.grantCount = grants == null ? 0 : grants.size();
                }

                r.stage = "知识库授权";
                List<JSONObject> kbs = listKnowledgeBases();
                r.kbCount = kbs == null ? 0 : kbs.size();
                r.kbNames = new ArrayList<>();
                if (kbs != null) {
                    for (JSONObject kb : kbs) {
                        String n = kb == null ? null : kb.getString("display_name");
                        if (n == null && kb != null) n = kb.getString("name");
                        if (n != null) r.kbNames.add(n);
                    }
                }

                // ⑤ 工作台要用的那个库是否在授权范围内
                String wantId = props.getWorkbenchKbId();
                if (notBlank(wantId) && kbs != null) {
                    for (JSONObject kb : kbs) {
                        if (kb != null && wantId.trim().equals(kb.getString("knowledge_base_id"))) {
                            r.workbenchKbAuthorized = true;
                            break;
                        }
                    }
                }

                r.costMs = System.currentTimeMillis() - t0;
                r.failed = false;
                return r;
            } catch (Exception e) {
                last = e;
                r.costMs = System.currentTimeMillis() - t0;
                if (i < attempts) {
                    try {
                        // 网络抖动常见，间隔 1s 重试
                        Thread.sleep(1000L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        r.failed = true;
        r.message = describe(last);
        return r;
    }

    /** 启动自检结果 */
    public static class StartupCheck {
        public boolean enabled;
        public boolean configured;
        public boolean failed;
        public String stage = "-";
        public String message;

        public String baseUrl;
        public String serviceName;
        public String serviceVersion;
        public String accountName;
        /** 期望的工作台知识库 id（omnirag.workbench-kb-id），用于零授权时直接给出要授权的目标 */
        public String workbenchKbId;

        public boolean statusOk;
        public boolean apiKeyValid;
        /** /me 返回的 resource_grants 条数。0 = 调用方账号未被授权任何知识库 */
        public int grantCount;
        public int kbCount;
        public boolean workbenchKbAuthorized;
        public List<String> kbNames = new ArrayList<>();

        public long costMs;
    }

    /**
     * 把异常翻译成「运维能直接行动」的一句话。
     *
     * <p>关键区分：<b>连接超时/拒绝 = 网络问题</b>，
     * <b>401 = Key 问题</b>，<b>403 = 授权问题</b>。三类的处理人完全不同。
     */
    private String describe(Exception e) {
        if (e == null) return "未知原因";
        Throwable root = e;
        while (root.getCause() != null) root = root.getCause();
        String msg = root.getMessage() == null ? "" : root.getMessage();
        String lower = msg.toLowerCase();

        if (lower.contains("connect timed out") || lower.contains("connection timed out")) {
            return "连接超时 —— 本机到 " + props.getBaseUrl()
                    + " 网络不通（跨网段/防火墙）。请检查网段策略，或临时切 knowledge.provider=ragflow";
        }
        if (lower.contains("connection refused")) {
            return "连接被拒 —— " + props.getBaseUrl() + " 端口未监听，服务可能没启动";
        }
        if (lower.contains("unknownhost")) {
            return "域名解析失败 —— 检查 DNS 或改用 IP";
        }
        if (e instanceof OmniRagException) {
            OmniRagException oe = (OmniRagException) e;
            if (oe.getHttpStatus() == 401) {
                return "API Key 无效或已过期（401 " + oe.getCode() + "）—— "
                        + "到 OmniRAG 后台重新生成 Key 覆盖 omnirag.api-key";
            }
            if (oe.getHttpStatus() == 403) {
                return "Key 无权访问该资源（403 " + oe.getCode() + "）—— "
                        + "需在 OmniRAG 后台把知识库授权给签发该 Key 的调用方账号";
            }
            return "OmniRAG 返回 " + oe.getHttpStatus() + " " + oe.getCode() + ": " + msg;
        }
        return root.getClass().getSimpleName() + ": " + msg;
    }

    private static String firstNonBlank(String... vs) {
        for (String v : vs) {
            if (notBlank(v)) return v;
        }
        return null;
    }

    /* ============================================================
     *  知识库
     * ============================================================ */

    /** 列出当前 Key 已获授权的知识库（自动翻页） */
    public List<JSONObject> listKnowledgeBases() {
        List<JSONObject> out = new ArrayList<>();
        String cursor = null;
        for (int guard = 0; guard < 20; guard++) {
            String path = "/api/v1/knowledge-bases?limit=100"
                    + (cursor == null ? "" : "&cursor=" + enc(cursor));
            JSONObject root = getJson(path, true);
            JSONArray items = root.getJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.size(); i++) {
                    JSONObject o = items.getJSONObject(i);
                    if (o != null) out.add(o);
                }
            }
            JSONObject pg = root.getJSONObject("pagination");
            if (pg == null || !Boolean.TRUE.equals(pg.getBoolean("has_more"))) break;
            cursor = pg.getString("next_cursor");
            if (cursor == null || cursor.isEmpty()) break;
        }
        return out;
    }

    /** 单个知识库详情 */
    public JSONObject getKnowledgeBase(String kbId) {
        return getJson("/api/v1/knowledge-bases/" + enc(kbId), true);
    }

    /* ============================================================
     *  文档
     * ============================================================ */

    /**
     * 列出知识库下的文档。
     *
     * @param status 可选 {@code processing/active/failed/deleting/deleted}，
     *               传 null 表示不过滤（已删除文档仍会保留审计记录）
     */
    public List<JSONObject> listDocuments(String kbId, String status, int limit) {
        List<JSONObject> out = new ArrayList<>();
        String cursor = null;
        int pageLimit = Math.min(100, Math.max(1, limit));
        for (int guard = 0; guard < 50 && out.size() < limit; guard++) {
            StringBuilder path = new StringBuilder("/api/v1/knowledge-bases/")
                    .append(enc(kbId)).append("/documents?limit=").append(pageLimit);
            if (status != null && !status.trim().isEmpty()) {
                path.append("&status=").append(enc(status.trim()));
            }
            if (cursor != null) path.append("&cursor=").append(enc(cursor));

            JSONObject root = getJson(path.toString(), true);
            JSONArray items = root.getJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.size() && out.size() < limit; i++) {
                    JSONObject o = items.getJSONObject(i);
                    if (o != null) out.add(o);
                }
            }
            JSONObject pg = root.getJSONObject("pagination");
            if (pg == null || !Boolean.TRUE.equals(pg.getBoolean("has_more"))) break;
            cursor = pg.getString("next_cursor");
            if (cursor == null || cursor.isEmpty()) break;
        }
        return out;
    }

    /** 单个文档的当前状态与 capability 快照 */
    public JSONObject getDocument(String docId) {
        return getJson("/api/v1/documents/" + enc(docId), true);
    }

    /** 文档章节目录（解析完成后才有内容） */
    public List<JSONObject> listSections(String docId) {
        List<JSONObject> out = new ArrayList<>();
        JSONObject root = getJson("/api/v1/documents/" + enc(docId) + "/sections?limit=100", true);
        JSONArray items = root.getJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                JSONObject o = items.getJSONObject(i);
                if (o != null) out.add(o);
            }
        }
        return out;
    }

    /**
     * 上传文档并创建异步 import operation。
     *
     * <p><b>中文文件名</b>：httpclient 4.5 的 {@code MultipartEntityBuilder}
     * 内部用 ISO-8859-1 编码 filename，中文会在请求发出前变成 {@code ?}。
     * 因此这里手工拼 multipart 报文，filename 以 UTF-8 原始字节写出，
     * 与浏览器行为一致（RFC 7578）。
     *
     * <p><b>Idempotency-Key</b>：必填，8~200 字符。同一 Key 重放不会重复创建文档。
     *
     * @return {@code {document, operation}} 两段
     */
    public JSONObject uploadDocument(String kbId, MultipartFile file, String docType) {
        try {
            byte[] content = file.getBytes();
            String fileName = file.getOriginalFilename();
            if (fileName == null || fileName.trim().isEmpty()) fileName = "upload.bin";
            // 文件名不能带引号/换行，否则会破坏 multipart 头
            fileName = fileName.replace("\r", "").replace("\n", "").replace("\"", "'");

            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("requested_capabilities", "[\"text_search\"]");
            // 同内容重复上传时直接复用已有文档，避免「换 Key 反复重传」的死循环
            fields.put("conflict_policy", "reuse_existing");
            if (docType != null && !docType.trim().isEmpty()) {
                fields.put("doc_type", docType.trim());
            }
            // external_id 取内容哈希前缀：同文件天然幂等，不同文件也不会撞车
            fields.put("external_id", "sha256:" + sha256(content).substring(0, 32));

            String boundary = "----OmniRAG" + UUID.randomUUID().toString().replace("-", "");
            byte[] body = buildMultipart(boundary, fields, "file", fileName, content,
                    "application/octet-stream");

            HttpPost post = new HttpPost(uri("/api/v1/knowledge-bases/" + enc(kbId) + "/documents"));
            post.setHeader("Accept", "application/json");
            post.setHeader("Authorization", "Bearer " + props.getApiKey());
            post.setHeader("Idempotency-Key", "report-engine:upload:" + UUID.randomUUID());
            // Content-Type 手写：ContentType.create 不接受带 ";" 的 mime 串
            post.setHeader("Content-Type", "multipart/form-data; boundary=" + boundary);
            post.setEntity(new ByteArrayEntity(body));

            JSONObject root = executeJson(post, "上传文档");
            return root == null ? new JSONObject() : root;
        } catch (OmniRagException e) {
            throw e;
        } catch (Exception e) {
            throw new OmniRagException("上传到 OmniRAG 失败: " + e.getMessage(), 0, "CLIENT_ERROR",
                    null, false);
        }
    }

    /** 预检：上传前判断类型/大小/重复，不占用资源 */
    public JSONObject precheck(String kbId, String fileName, long sizeBytes, String sha256) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("client_item_id", "local-" + UUID.randomUUID().toString().substring(0, 8));
        item.put("filename", fileName);
        item.put("size_bytes", sizeBytes);
        if (sha256 != null && !sha256.isEmpty()) item.put("sha256", sha256);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", java.util.Collections.singletonList(item));
        return postJson("/api/v1/knowledge-bases/" + enc(kbId) + "/documents/precheck", body, "预检文档");
    }

    /**
     * 异步删除文档。
     *
     * <p>返回 202 只代表「删除任务已受理」，并非删除完成。
     *
     * @return 删除 operation
     */
    public JSONObject deleteDocument(String docId, String artifactPolicy) {
        String policy = (artifactPolicy == null || artifactPolicy.trim().isEmpty())
                ? "purge" : artifactPolicy.trim();
        HttpPost post = new HttpPost(uri("/api/v1/documents/" + enc(docId)
                + "/delete?artifact_policy=" + enc(policy)));
        post.setHeader("Accept", "application/json");
        post.setHeader("Authorization", "Bearer " + props.getApiKey());
        post.setHeader("Idempotency-Key", "report-engine:delete:" + UUID.randomUUID());
        JSONObject root = executeJson(post, "删除文档");
        return root == null ? new JSONObject() : root;
    }

    /* ============================================================
     *  检索 / 问答
     * ============================================================ */

    /**
     * 只检索、不生成答案。
     *
     * @param question 问题原文
     * @param topK     返回片段数（服务端上限 50）
     * @return {@code sources[]} 原始数组，可能为空
     */
    public JSONArray retrieve(String kbId, String question, int topK) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", question);
        Map<String, Object> retrieval = new LinkedHashMap<>();
        retrieval.put("strategy", "auto");
        retrieval.put("top_k", Math.max(1, Math.min(50, topK)));
        body.put("retrieval", retrieval);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("include", java.util.Arrays.asList("sources", "locations", "usage"));
        body.put("output", output);

        JSONObject root = postJson("/api/v1/knowledge-bases/" + enc(kbId) + "/retrievals",
                body, "检索");
        JSONArray arr = root == null ? null : root.getJSONArray("sources");
        return arr == null ? new JSONArray() : arr;
    }

    /**
     * 同步问答（服务端生成答案 + 引用）。
     *
     * @return 完整 AnswerResponse
     */
    public JSONObject answer(String kbId, String question, List<Map<String, String>> history) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", question);
        if (history != null && !history.isEmpty()) {
            List<Map<String, Object>> msgs = new ArrayList<>();
            for (Map<String, String> h : history) {
                if (h == null) continue;
                String role = h.get("role");
                String content = h.get("content");
                if (content == null || content.trim().isEmpty()) continue;
                if (!"user".equals(role) && !"assistant".equals(role)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("role", role);
                m.put("content", content);
                msgs.add(m);
            }
            // 服务端上限 50 条，超出从最旧的截掉
            if (msgs.size() > 50) msgs = msgs.subList(msgs.size() - 50, msgs.size());
            if (!msgs.isEmpty()) body.put("messages", msgs);
        }
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("include", java.util.Arrays.asList("citations", "sources", "locations", "usage"));
        body.put("output", output);

        return postJson("/api/v1/knowledge-bases/" + enc(kbId) + "/answers", body, "问答");
    }

    /* ============================================================
     *  异步 operation
     * ============================================================ */

    /** 查询 operation 状态 */
    public JSONObject getOperation(String operationId) {
        return getJson("/api/v1/operations/" + enc(operationId), true);
    }

    /**
     * 轮询 operation 到终态。
     *
     * @return 终态 operation；超时返回最后一次快照（status 可能仍是 queued/running）
     */
    public JSONObject awaitOperation(String operationId, int timeoutSeconds) {
        if (operationId == null || operationId.trim().isEmpty()) return null;
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        JSONObject last = null;
        int backoff = 500;
        while (System.currentTimeMillis() < deadline) {
            try {
                last = getOperation(operationId);
            } catch (OmniRagException e) {
                log.warn("查询 OmniRAG operation {} 失败: {}", operationId, e.getMessage());
                return last;
            }
            String st = last == null ? null : last.getString("status");
            if ("succeeded".equals(st)) return last;
            if ("failed".equals(st) || "cancelled".equals(st)) {
                JSONObject err = last.getJSONObject("error");
                log.warn("OmniRAG operation {} 结束于 {}: {}", operationId, st,
                        err == null ? "无错误信息" : err.getString("message"));
                return last;
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return last;
            }
            // 前 10 秒快速轮询，之后逐步放慢，减少无谓请求
            backoff = Math.min(3000, backoff + 500);
        }
        log.warn("OmniRAG operation {} 轮询超时（{}s），仍未到终态", operationId, timeoutSeconds);
        return last;
    }

    /**
     * 从文档快照里判断指定 capability 是否 ready。
     * 上传成功 ≠ 可检索，必须等 capability 就绪。
     */
    public static String capabilityStatus(JSONObject document, String capability) {
        if (document == null) return null;
        JSONObject caps = document.getJSONObject("capabilities");
        if (caps == null) return null;
        JSONObject c = caps.getJSONObject(capability);
        return c == null ? null : c.getString("status");
    }

    /* ============================================================
     *  内部 HTTP
     * ============================================================ */

    private JSONObject getJson(String path, boolean auth) {
        HttpGet get = new HttpGet(uri(path));
        get.setHeader("Accept", "application/json");
        if (auth) get.setHeader("Authorization", "Bearer " + props.getApiKey());
        return executeJson(get, path);
    }

    private JSONObject postJson(String path, Map<String, Object> body, String what) {
        HttpPost post = new HttpPost(uri(path));
        post.setHeader("Accept", "application/json");
        post.setHeader("Authorization", "Bearer " + props.getApiKey());
        post.setHeader("Content-Type", "application/json; charset=UTF-8");
        post.setEntity(new StringEntity(JSON.toJSONString(body), StandardCharsets.UTF_8));
        return executeJson(post, what);
    }

    /**
     * 执行请求并解析 JSON。
     *
     * <p>2xx 视为成功。失败时按 OmniRAG 的 {@code error.code} 判定，
     * 401/403 直接抛出（不重试，凭据或授权问题重试无意义）。
     */
    private JSONObject executeJson(HttpUriRequest request, String what) {
        try (CloseableHttpClient client = buildClient();
             CloseableHttpResponse resp = client.execute(request)) {
            int status = resp.getStatusLine().getStatusCode();
            HttpEntity entity = resp.getEntity();
            String body = entity == null ? "" : EntityUtils.toString(entity, StandardCharsets.UTF_8);

            if (status >= 200 && status < 300) {
                if (body == null || body.trim().isEmpty()) return new JSONObject();
                try {
                    return JSON.parseObject(body);
                } catch (Exception e) {
                    throw new OmniRagException("OmniRAG " + what + " 返回非 JSON 内容: "
                            + brief(body), status, "INVALID_RESPONSE", null, false);
                }
            }

            // 解析标准错误体
            String code = null;
            String message = null;
            String requestId = null;
            boolean retryable = false;
            try {
                JSONObject err = JSON.parseObject(body);
                JSONObject e = err == null ? null : err.getJSONObject("error");
                if (e != null) {
                    code = e.getString("code");
                    message = e.getString("message");
                    requestId = e.getString("request_id");
                    retryable = Boolean.TRUE.equals(e.getBoolean("retryable"));
                } else if (err != null && err.getString("detail") != null) {
                    // FastAPI 默认校验错误格式
                    code = "VALIDATION_FAILED";
                    message = err.getString("detail");
                }
            } catch (Exception ignored) {
                // 非 JSON（例如 nginx 502 页面）忽略，走下面的兜底描述
            }
            if (message == null) message = brief(body);

            String full = "OmniRAG " + what + " 失败（HTTP " + status
                    + (code == null ? "" : ", code=" + code)
                    + "）: " + message
                    + (requestId == null ? "" : " [request_id=" + requestId + "]");
            throw new OmniRagException(full, status, code, requestId, retryable);
        } catch (OmniRagException e) {
            throw e;
        } catch (Exception e) {
            throw new OmniRagException("调用 OmniRAG " + what + " 失败: " + e.getMessage(),
                    0, "NETWORK_ERROR", null, true);
        }
    }

    private CloseableHttpClient buildClient() {
        RequestConfig config = RequestConfig.custom()
                .setConnectTimeout(props.getConnectTimeoutMs())
                .setConnectionRequestTimeout(props.getConnectTimeoutMs())
                .setSocketTimeout(props.getSocketTimeoutMs())
                .build();
        // OmniRAG 部署在内网 HTTP 端口上，无需定制 SSL；
        // 若后续切到 HTTPS 自签名证书，再按 RagFlowService.buildClient() 的方式注入 SSLContext
        return HttpClients.custom()
                .setDefaultRequestConfig(config)
                .build();
    }

    private URI uri(String path) {
        String base = props.getBaseUrl();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return URI.create(base + path);
    }

    /**
     * 手工拼 multipart/form-data。
     *
     * <p>filename 以 UTF-8 字节直接写入，避免 httpclient 的 ISO-8859-1 转码把中文变成 {@code ?}。
     */
    private byte[] buildMultipart(String boundary, Map<String, String> fields,
                                  String fileField, String fileName, byte[] content,
                                  String contentType) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 1024);
        for (Map.Entry<String, String> e : fields.entrySet()) {
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + e.getKey() + "\"\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(e.getValue().getBytes(StandardCharsets.UTF_8));
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"")
                .getBytes(StandardCharsets.UTF_8));
        out.write(fileName.getBytes(StandardCharsets.UTF_8));
        out.write("\"\r\n".getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(content);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    public static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return UUID.randomUUID().toString().replace("-", "");
        }
    }

    /** 下载原始字节（Artifact content） */
    public byte[] downloadArtifact(String docId, String artifactId) {
        String path = "/api/v1/documents/" + enc(docId) + "/artifacts/" + enc(artifactId) + "/content";
        HttpGet get = new HttpGet(uri(path));
        get.setHeader("Accept", "*/*");
        get.setHeader("Authorization", "Bearer " + props.getApiKey());
        try (CloseableHttpClient client = buildClient();
             CloseableHttpResponse resp = client.execute(get)) {
            int status = resp.getStatusLine().getStatusCode();
            HttpEntity entity = resp.getEntity();
            if (status != 200) {
                String body = entity == null ? "" : EntityUtils.toString(entity, StandardCharsets.UTF_8);
                throw new OmniRagException("从 OmniRAG 下载文档失败（HTTP " + status + "）: " + brief(body),
                        status, null, null, false);
            }
            if (entity == null) return new byte[0];
            try (InputStream in = entity.getContent();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return bos.toByteArray();
            }
        } catch (OmniRagException e) {
            throw e;
        } catch (Exception e) {
            throw new OmniRagException("从 OmniRAG 下载文档失败: " + e.getMessage(),
                    0, "NETWORK_ERROR", null, true);
        }
    }

    /** 列出文档的衍生文件（original / preview_pdf / page_image / extracted_image） */
    public JSONArray listArtifacts(String docId) {
        JSONObject root = getJson("/api/v1/documents/" + enc(docId) + "/artifacts", true);
        JSONArray arr = root == null ? null : root.getJSONArray("items");
        return arr == null ? new JSONArray() : arr;
    }

    private static String enc(String s) {
        if (s == null) return "";
        try {
            return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String brief(String body) {
        if (body == null) return "";
        String s = body.replace("\n", " ").replace("\r", " ").trim();
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }
}
