package com.scyy.report.engine.service.pyskill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scyy.report.engine.config.PySkillProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Python 技能服务的调用框架。
 *
 * <p>这是「Java ↔ Python」之间唯一的通道，所有技能都经由它调用，
 * 好处是超时、熔断、统计、日志只在这里做一次。
 *
 * <h3>三个必须守住的约定</h3>
 *
 * <p><b>1. 任何异常都不向上抛。</b>调用方拿到的一定是 {@link SkillResult}，
 * 用 {@code result.isOk()} 判断。理由是：Python 服务是可选的加速/增强层，
 * 它挂了不能把章节生成也带挂。{@code call()} 里是 {@code catch (Throwable)}，
 * 不是 {@code Exception} —— 裸线程里 {@code NoClassDefFoundError} 会绕过
 * {@code Exception}，这个坑在 SSE 章节生成上已经踩过一次。
 *
 * <p><b>2. HTTP 状态码只用于区分「服务级故障」与「业务级失败」。</b>
 * Python 侧所有业务失败都返回 200 + {@code ok:false}，只有服务本身挂了
 * 才会出现连接失败/5xx。前者不熔断，后者才熔断。
 *
 * <p><b>3. 连续失败达到阈值就熔断 60 秒。</b>避免「Python 服务挂了，
 * 每个章节还要等 30 秒读超时」把整个生成拖成十分钟。
 */
@Slf4j
@Service
public class PySkillClient {

    /** 连续失败多少次后熔断 */
    private static final int CIRCUIT_THRESHOLD = 3;

    /** 熔断持续时长（毫秒） */
    private static final long CIRCUIT_OPEN_MS = 60_000L;

    private final PySkillProperties props;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 连续失败计数（连接级故障才累加，业务失败不累加） */
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);

    /** 熔断到期时间戳，0 表示未熔断 */
    private final AtomicLong circuitOpenUntil = new AtomicLong(0L);

    /** 统计：总调用 / 成功 / 业务失败 / 服务级失败 */
    private final AtomicLong totalCalls = new AtomicLong(0);
    private final AtomicLong successCalls = new AtomicLong(0);
    private final AtomicLong bizFailCalls = new AtomicLong(0);
    private final AtomicLong infraFailCalls = new AtomicLong(0);

    public PySkillClient(PySkillProperties props) {
        this.props = props;
    }

    @PostConstruct
    public void init() {
        List<String> on = props.enabledSkills();
        if (on.isEmpty()) {
            log.info("[Python 技能] 未启用（py-skill.enabled={}），全部走 Java 原生实现",
                    props.isEnabled());
            return;
        }
        log.info("[Python 技能] 已启用：{}，服务地址 {}", on, props.normalizedBaseUrl());
    }

    /* ============================================================
     *  健康检查
     * ============================================================ */

    /**
     * 探活。仅用于启动自检与运维排查，业务调用前不强制走它。
     *
     * <p>返回 {@code null} 表示不可用；否则返回 Python 侧 /health 的 JSON。
     */
    public Map<String, Object> health() {
        if (!props.isEnabled()) {
            return null;
        }
        try {
            String body = doHttp("GET", "/health", null, Math.min(props.getReadTimeoutMs(), 5000));
            if (body == null) {
                return null;
            }
            JsonNode node = mapper.readTree(body);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", node.path("status").asText("unknown"));
            out.put("version", node.path("version").asText(""));
            out.put("uptimeSec", node.path("uptimeSec").asLong());
            JsonNode skills = node.path("skills");
            Map<String, Boolean> skillState = new LinkedHashMap<>();
            if (skills.isObject()) {
                Iterator<String> it = skills.fieldNames();
                while (it.hasNext()) {
                    String k = it.next();
                    skillState.put(k, skills.path(k).path("available").asBoolean(false));
                }
            }
            out.put("skills", skillState);
            return out;
        } catch (Exception e) {
            log.debug("[Python 技能] 探活失败：{}", e.toString());
            return null;
        }
    }

    /* ============================================================
     *  统一调用入口
     * ============================================================ */

    /**
     * 调用一个技能。
     *
     * @param skill 技能名（curve / text）
     * @param payload 请求体，会被序列化成 JSON
     * @return 永不返回 null；失败时 {@code isOk()==false} 且带原因
     */
    public SkillResult call(String skill, Map<String, Object> payload) {
        if (!props.isSkillOn(skill)) {
            return SkillResult.notEnabled(skill);
        }

        long openUntil = circuitOpenUntil.get();
        if (openUntil > System.currentTimeMillis()) {
            long remain = (openUntil - System.currentTimeMillis()) / 1000;
            return SkillResult.circuitOpen(skill, remain);
        }

        totalCalls.incrementAndGet();
        long t0 = System.currentTimeMillis();
        String url = props.normalizedBaseUrl() + "/skills/" + skill + "/run";

        String reqBody;
        try {
            reqBody = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            return SkillResult.bizFail(skill, "请求序列化失败：" + e.getMessage(), 0);
        }

        String respBody = null;
        try {
            respBody = doHttp("POST", "/skills/" + skill + "/run", reqBody, props.getReadTimeoutMs());
        } catch (IOException e) {
            // 连接级故障：连不上 / 读超时 / 服务 5xx
            long cost = System.currentTimeMillis() - t0;
            infraFailCalls.incrementAndGet();
            int failures = consecutiveFailures.incrementAndGet();
            if (failures >= CIRCUIT_THRESHOLD && !isCircuitOpen()) {
                circuitOpenUntil.set(System.currentTimeMillis() + CIRCUIT_OPEN_MS);
                log.error("[Python 技能] 连续 {} 次调用失败，熔断 {} 秒。最后一次：{}",
                        failures, CIRCUIT_OPEN_MS / 1000, e.toString());
            }
            log.warn("[Python 技能] {} 调用失败（{}ms）：{}", skill, cost, e.toString());
            return SkillResult.infraFail(skill, describe(e), cost);
        }

        long cost = System.currentTimeMillis() - t0;

        JsonNode root;
        try {
            root = mapper.readTree(respBody == null ? "{}" : respBody);
        } catch (Exception e) {
            infraFailCalls.incrementAndGet();
            return SkillResult.infraFail(skill, "响应不是合法 JSON：" + brief(respBody), cost);
        }

        boolean ok = root.path("ok").asBoolean(false);
        if (!ok) {
            // 业务失败：不计入熔断，因为 Python 服务本身是活的
            bizFailCalls.incrementAndGet();
            consecutiveFailures.set(0);
            String err = root.path("error").asText("未知错误");
            String hint = root.path("hint").asText("");
            log.warn("[Python 技能] {} 业务失败（{}ms）：{} / {}", skill, cost, err, hint);
            return SkillResult.bizFail(skill, err, cost).withHint(hint);
        }

        successCalls.incrementAndGet();
        consecutiveFailures.set(0);
        JsonNode data = root.has("data") ? root.get("data") : root;
        log.debug("[Python 技能] {} 成功（{}ms）", skill, cost);
        return SkillResult.ok(skill, data, cost, url);
    }

    /** 熔断状态，供运维接口查询 */
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.isEnabled());
        m.put("baseUrl", props.normalizedBaseUrl());
        m.put("skillsEnabled", props.enabledSkills());
        m.put("totalCalls", totalCalls.get());
        m.put("success", successCalls.get());
        m.put("bizFail", bizFailCalls.get());
        m.put("infraFail", infraFailCalls.get());
        long openUntil = circuitOpenUntil.get();
        m.put("circuitOpen", openUntil > System.currentTimeMillis());
        m.put("circuitRemainSec", openUntil > System.currentTimeMillis()
                ? (openUntil - System.currentTimeMillis()) / 1000 : 0);
        m.put("consecutiveFailures", consecutiveFailures.get());
        return m;
    }

    private boolean isCircuitOpen() {
        return circuitOpenUntil.get() > System.currentTimeMillis();
    }

    /* ============================================================
     *  底层 HTTP
     * ============================================================ */

    /**
     * 极简 HTTP 调用。
     *
     * <p>不用 RestTemplate 的原因：这里只需要「POST 一段 JSON、读一段 JSON」，
     * 用 {@link HttpURLConnection} 反而能把超时、错误流、字符集完全握在手里，
     * 少一层异常包装（RestTemplate 会把 4xx/5xx 包成 HttpClientErrorException，
     * 而这里恰恰需要拿到 5xx 的响应体做诊断）。
     *
     * @return 响应体；非 2xx 抛 IOException（由调用方按服务级故障处理）
     */
    private String doHttp(String method, String path, String body, int readTimeoutMs)
            throws IOException {
        URL url = new URL(props.normalizedBaseUrl() + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(props.getConnectTimeoutMs());
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");

            if (body != null) {
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (java.io.OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }

            int code = conn.getResponseCode();
            java.io.InputStream is = (code >= 200 && code < 300)
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = is == null ? "" : readAll(is);

            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + "：" + brief(text));
            }
            return text;
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(java.io.InputStream is) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= 300 ? t : t.substring(0, 300) + "...";
    }

    /**
     * 把网络异常翻译成运维能直接行动的一句话。
     *
     * <p>与知识库自检里的 {@code describe()} 同一套思路：日志要写「怎么修」，
     * 不能只写「Connection refused」。
     */
    private String describe(IOException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        String lower = msg.toLowerCase();
        String where = props.normalizedBaseUrl();

        if (lower.contains("connection refused") || lower.contains("connect failed")) {
            return "连接被拒 —— " + where + " 端口未监听，Python 服务可能没启动。"
                    + "启动方式：cd python-skills && python -m uvicorn app.main:app --port 5001";
        }
        if (lower.contains("connect timed out") || lower.contains("timed out")) {
            return "连接超时 —— " + where + " 网络不通或服务卡死";
        }
        if (lower.contains("read timed out") || lower.contains("timeout")) {
            return "读超时 —— Python 侧处理超过 " + props.getReadTimeoutMs() + "ms，"
                    + "若为 text 技能请检查 Python 到 LLM 的连通性";
        }
        if (lower.contains("unknownhost")) {
            return "域名解析失败 —— 检查 py-skill.base-url";
        }
        return msg;
    }

    /* ============================================================
     *  结果对象
     * ============================================================ */

    /**
     * 技能调用结果。
     *
     * <p>刻意做成「不抛异常」的返回值：调用方写 {@code if (!r.isOk()) { 走原实现 }}，
     * 比 try-catch 更能表达「这是可选增强」这件事。
     */
    public static class SkillResult {

        public enum Kind {
            /** 成功 */
            OK,
            /** 技能未启用（配置开关关着） */
            NOT_ENABLED,
            /** 熔断中 */
            CIRCUIT_OPEN,
            /** 业务失败（Python 服务返回 ok:false） */
            BIZ_FAIL,
            /** 服务级故障（连不上 / 5xx / 非法 JSON） */
            INFRA_FAIL
        }

        private final String skill;
        private final Kind kind;
        private final JsonNode data;
        private final String error;
        private String hint = "";
        private final long costMs;
        private String endpoint = "";

        private SkillResult(String skill, Kind kind, JsonNode data, String error, long costMs) {
            this.skill = skill;
            this.kind = kind;
            this.data = data;
            this.error = error;
            this.costMs = costMs;
        }

        static SkillResult ok(String skill, JsonNode data, long costMs, String endpoint) {
            SkillResult r = new SkillResult(skill, Kind.OK, data, null, costMs);
            r.endpoint = endpoint == null ? "" : endpoint;
            return r;
        }

        static SkillResult notEnabled(String skill) {
            return new SkillResult(skill, Kind.NOT_ENABLED, null,
                    "技能 " + skill + " 未启用（py-skill.enabled / py-skill.skills." + skill + "）", 0);
        }

        static SkillResult circuitOpen(String skill, long remainSec) {
            return new SkillResult(skill, Kind.CIRCUIT_OPEN, null,
                    "Python 服务熔断中，剩余 " + remainSec + " 秒", 0);
        }

        static SkillResult bizFail(String skill, String error, long costMs) {
            return new SkillResult(skill, Kind.BIZ_FAIL, null, error, costMs);
        }

        static SkillResult infraFail(String skill, String error, long costMs) {
            return new SkillResult(skill, Kind.INFRA_FAIL, null, error, costMs);
        }

        SkillResult withHint(String h) {
            this.hint = h == null ? "" : h;
            return this;
        }

        public boolean isOk() {
            return kind == Kind.OK && data != null;
        }

        /** 是否应该走 Java 原生实现。除 OK 外全部为 true */
        public boolean shouldFallback() {
            return !isOk();
        }

        public String getSkill() {
            return skill;
        }

        public Kind getKind() {
            return kind;
        }

        public JsonNode getData() {
            return data;
        }

        public String getError() {
            return error;
        }

        public String getHint() {
            return hint;
        }

        public long getCostMs() {
            return costMs;
        }

        public String getEndpoint() {
            return endpoint;
        }

        @Override
        public String toString() {
            return isOk()
                    ? "OK(" + skill + ", " + costMs + "ms)"
                    : kind + "(" + skill + ", " + error + ")";
        }
    }
}
