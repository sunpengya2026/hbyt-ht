package com.scyy.report.engine.service;

import cn.hutool.core.util.StrUtil;
import com.scyy.report.engine.config.LLMProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * 大模型服务
 */
@Slf4j
@Service
public class LLMService {

    @Autowired
    private LLMProperties llmProperties;

    private WebClient webClient;

    /**
     * 最近一次调用的失败原因（成功时置 null）。
     *
     * <p>用 ThreadLocal 而非普通字段：{@link #doCall} 内部 {@code block()} 同步返回，
     * 同线程读取即可，但 LLMService 是单例，多线程并发（SSE 章节生成）时普通字段会串值。
     */
    private static final ThreadLocal<String> LAST_ERROR = new ThreadLocal<>();

    /**
     * 消息角色
     */
    public static final String ROLE_SYSTEM = "system";
    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";

    @Autowired(required = false)
    public void initWebClient(WebClient.Builder builder) {
        reactor.netty.http.client.HttpClient httpClient = buildHttpClient();
        builder = builder.baseUrl(llmProperties.getBaseUrl())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + llmProperties.getApiKey());
        if (httpClient != null) {
            builder = builder.clientConnector(
                    new org.springframework.http.client.reactive.ReactorClientHttpConnector(httpClient));
        }
        this.webClient = builder.build();
    }

    /**
     * 内网 AI 中台证书由 CNPC 企业 CA 签发，根证书不在 JDK cacerts 里，
     * JDK 默认握手会抛 {@code PKIX path building failed}。
     *
     * <p>这里按 {@code llm.trust-all-certs} 开关，构造一个「信任全部 + 跳过主机名校验」
     * 的 Netty HttpClient。仅当开关打开且目标域名在白名单内才放宽，
     * 避免把整个进程的 HTTPS 校验都关掉。
     */
    private reactor.netty.http.client.HttpClient buildHttpClient() {
        if (!llmProperties.isTrustAllCerts()) {
            return null;
        }
        String host = hostOf(llmProperties.getBaseUrl());
        String white = llmProperties.getInsecureHosts();
        if (StrUtil.isNotBlank(white)) {
            boolean matched = false;
            for (String h : white.split(",")) {
                String t = h.trim();
                if (!t.isEmpty() && t.equalsIgnoreCase(host)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                log.warn("llm.trust-all-certs 已开启，但 {} 不在 insecure-hosts 白名单内，保持默认校验", host);
                return null;
            }
        }
        /* [安全清理-中风险] InsecureTrustManagerFactory 放宽证书校验已删除
        try {
            io.netty.handler.ssl.SslContext ssl = io.netty.handler.ssl.SslContextBuilder
                    .forClient()
                    .trustManager(io.netty.handler.ssl.util.InsecureTrustManagerFactory.INSTANCE)
                    .build();
            log.info("LLM 客户端已对内网域名 {} 放宽证书校验（CNPC 企业 CA）", host);
            return reactor.netty.http.client.HttpClient.create()
                    .secure(sslSpec -> sslSpec.sslContext(ssl));
        } catch (Exception e) {
            log.error("构造放宽校验的 LLM HttpClient 失败，回退默认校验: {}", e.getMessage());
            return null;
        }
        */
        log.warn("llm.trust-all-certs 已忽略（安全清理）：对 {} 仍使用默认证书校验", host);
        return null;
    }

    private static String hostOf(String url) {
        if (StrUtil.isBlank(url)) return "";
        try {
            return java.net.URI.create(url).getHost();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 同步调用 - 生成文本
     */
    public String generate(String prompt) {
        return generate(Collections.singletonList(
                Map.of("role", ROLE_USER, "content", prompt)
        ));
    }

    /**
     * 同步调用 - 生成文本（带系统提示）
     */
    public String generate(String systemPrompt, String userPrompt) {
        List<Map<String, String>> messages = new ArrayList<>();
        if (StrUtil.isNotBlank(systemPrompt)) {
            messages.add(Map.of("role", ROLE_SYSTEM, "content", systemPrompt));
        }
        messages.add(Map.of("role", ROLE_USER, "content", userPrompt));
        return generate(messages);
    }

    /**
     * 同步调用 - 生成文本
     *
     * <p>🔴 除了「首轮空 + finish_reason=length 加大预算重试」，还要处理一种更隐蔽的情况
     * （2026-11-22 实测）：<b>模型把全部内容当推理吐在 output[].type=reasoning_text 里，
     * 顶层 output_text 是空串</b>。此时 finish_reason=completed，旧的 length 判据不触发，
     * 上层只看到 null，于是「模型明明写了 12000 字，成品却整章空白」。
     *
     * <p>对策：这种响应说明当前<b>协议/模型组合</b>不吐正文，直接改用 chat 协议再要一次。
     * 注意这里<b>绝不</b>把 reasoning 当正文兜底 —— 那是模型内心独白，
     * 一旦写进交付文档就是「整章『我们需要回答用户…』」。
     */
    public String generate(List<Map<String, String>> messages) {
        final int baseTokens = llmProperties.getMaxTokens();
        String response = doCall(messages, baseTokens);
        Parsed p = parse(response);
        final boolean wasResponses = Boolean.TRUE.equals(lastWasResponses.get());

        // 🔴🔴 预算翻倍重试（2026-11-22 实测，这是「章节正文只有 200~300 字」的真根因）。
        //
        // 实测数据：deepseek-v4.1-flash 走 responses 时，
        //   usage = {"output_tokens":6460, "output_tokens_details":{"reasoning_tokens":6200}}
        //   → 推理吃掉 6200，正文只剩 260 token；再长一点就直接
        //   status=incomplete + output_text=null + reasoning_text len=12029。
        // 46 次调用里 6 次 incomplete，且全是「推理把 8192 的预算吃光」。
        //
        // ⚠️ 旧代码只认 finish_reason=="length"，而 responses 协议给的是
        //   {"status":"incomplete"} —— 判据对不上，这个分支<b>从来没触发过</b>。
        //   必须把 incomplete / length / timeout 一起认。
        if (needsBiggerBudget(p)) {
            int bigger = Math.max(baseTokens * 2, 16384);
            log.warn("LLM 响应用尽输出预算（finish={}，正文 {} 字，推理 {} 字），以 max_tokens={} 重试一次",
                    p.finishReason, p.content == null ? 0 : p.content.length(), p.reasoningLength, bigger);
            String retry = doCall(messages, bigger);
            Parsed p2 = parse(retry);
            if (!p2.isEmptyContent && !needsBiggerBudget(p2)) {
                log.info("加大预算后取到完整正文：{} 字", p2.content.length());
                LAST_ERROR.remove();
                return p2.content;
            }
            // 加大预算仍不完整：若首轮至少有正文，宁可交付「有但可能被截断」的那版，
            // 上层 isTruncated() 会据此再决定要不要重试整章 —— 总比返回 null 让整章空白强。
            if (!p2.isEmptyContent && p2.content.length() > (p.content == null ? 0 : p.content.length())) {
                log.warn("加大预算后仍不完整（finish={}），但正文从 {} 涨到 {} 字，采用本次结果",
                        p2.finishReason, p.content == null ? 0 : p.content.length(), p2.content.length());
                return p2.content;
            }
            if (!p.isEmptyContent) {
                log.warn("加大预算重试未改善，回退首轮结果（{} 字，finish={}）", p.content.length(), p.finishReason);
                return p.content;
            }
            p = p2;   // 两轮都空，落到下面的空正文分支给统一提示
        }

        if (p.isEmptyContent && wasResponses && p.reasoningLength > 0
                && llmProperties.isFallbackToChat()) {
            // 🔴 换协议的同时必须一并放大预算：只换协议不给预算，
            //    qwen 一样会把 8192 花在推理上，重试等于白跑（实测耗时 43s 全废）。
            int bigger = Math.max(baseTokens * 2, 16384);
            log.warn("responses 只返回推理（{} 字）没有正文，改用 chat/completions + 模型 {}，max_tokens={}",
                    p.reasoningLength, llmProperties.modelFor(false), bigger);
            String retry = postOnce(messages, bigger, false);
            Parsed p3 = parse(retry);
            if (!p3.isEmptyContent) {
                log.info("chat 重试取到正文：{} 字", p3.content == null ? 0 : p3.content.length());
                LAST_ERROR.remove();
                return p3.content;
            }
            if (StrUtil.isBlank(LAST_ERROR.get())) {
                LAST_ERROR.set("模型只返回了推理过程（" + p.reasoningLength
                        + " 字）没有正文，换 chat 协议重试后仍为空，请检查模型配置");
            }
        }

        if (p.isEmptyContent) {
            log.warn("LLM 未返回有效正文（finish_reason={}，reasoning 长度={}）",
                    p.finishReason, p.reasoningLength);
            if (LAST_ERROR.get() == null) {
                LAST_ERROR.set("模型返回了响应但没有正文（finish_reason=" + p.finishReason
                        + (p.reasoningLength > 0 ? "，只有 " + p.reasoningLength + " 字推理" : "") + "）");
            }
            return null;
        }
        return p.content;
    }

    /**
     * 这次响应是否「还想继续说，但预算用完了」。
     *
     * <p>三种协议说法不同，必须一起认：
     * <ul>
     *   <li>responses：{@code {"status":"incomplete"}}（实测 deepseek-v4.1-flash 走这条）</li>
     *   <li>chat：{@code {"finish_reason":"length"}}</li>
     *   <li>网关超时：{@code timeout}</li>
     * </ul>
     *
     * <p>只看「有正文就收下」是不行的：{@code incomplete} 时正文是<b>有但不完整</b>的，
     * 半张表（只有表头）会被当成完整结果写进文档。
     */
    private boolean needsBiggerBudget(Parsed p) {
        if (p == null || p.finishReason == null) return false;
        String f = p.finishReason.toLowerCase(Locale.ROOT);
        return f.contains("incomplete") || f.contains("length") || f.contains("timeout");
    }

    /**
     * 本次响应实际来自哪个协议，供 {@link #parse} 选择解析规则。
     *
     * <p>为什么不用 {@code llm.api} 判断：降级后实际发出的请求已经是 chat，
     * 若仍按配置解析，会把 qwen 的 {@code choices} 结构当 {@code output_text} 读 → 恒空。
     * LLMService 是单例、SSE 多线程并发，必须 ThreadLocal。
     */
    private static final ThreadLocal<Boolean> lastWasResponses = new ThreadLocal<>();

    /** 上一次 {@link #postOnce} 的失败是否属于「该模型此协议不可用」（决定能否降级）。 */
    private static final ThreadLocal<Boolean> fallbackEligible = new ThreadLocal<>();

    /**
     * 执行一次 HTTP 调用，返回原始响应串（失败返回 null）。
     *
     * <p>按 {@code llm.api} 分流。responses 失败且开启了 {@code llm.fallback-to-chat} 时，
     * 自动降级到 chat/completions 再试一次 —— 理由见 {@code LLMProperties#fallbackToChat}。
     */
    private String doCall(List<Map<String, String>> messages, int maxTokens) {
        LAST_ERROR.remove();
        lastWasResponses.remove();
        boolean responses = llmProperties.isResponsesApi();

        String raw = postOnce(messages, maxTokens, responses);
        if (raw != null) {
            return raw;
        }

        // 🔴 网关不认这么大的预算（400 且带 max_tokens/output 字样）→ 退回配置基础值再试一次。
        //    因为 application.yml 里把 max-tokens 提到 32768 是为了让推理别把正文挤掉，
        //    但不同网关/不同模型对上限的硬限制不一样，撞上限制时不能整章直接失败。
        int floor = llmProperties.getMaxTokens();
        String err = LAST_ERROR.get();
        if (maxTokens > floor && err != null
                && (err.contains("HTTP 400") || err.contains("HTTP 422"))
                && (err.toLowerCase(Locale.ROOT).contains("max_tokens")
                    || err.toLowerCase(Locale.ROOT).contains("max_output_tokens")
                    || err.toLowerCase(Locale.ROOT).contains("maximum"))) {
            log.warn("网关不接受 max_tokens={}（{}），退回配置值 {} 重试", maxTokens, err, floor);
            LAST_ERROR.remove();
            raw = postOnce(messages, floor, responses);
            if (raw != null) {
                return raw;
            }
        }

        // 只对「端点级不可用」降级：403/404/400-forbidden 说明该模型没开通 responses 协议。
        // 超时不降级 —— 否则一次慢调用会变成「慢 + 再慢一遍」，用户等更久。
        if (responses && llmProperties.isFallbackToChat()
                && Boolean.TRUE.equals(fallbackEligible.get())) {
            log.warn("responses 调用失败（{}），自动降级到 chat/completions + 模型 {}",
                    LAST_ERROR.get(), llmProperties.modelFor(false));
            LAST_ERROR.remove();
            return postOnce(messages, Math.min(maxTokens, floor), false);
        }
        return null;
    }

    /**
     * 发一次请求。{@code responses=true} 走 /responses，否则走 /chat/completions。
     */
    private String postOnce(List<Map<String, String>> messages, int maxTokens, boolean responses) {
        fallbackEligible.remove();
        lastWasResponses.set(responses);
        try {
            Map<String, Object> requestBody = new HashMap<>();
            String model = llmProperties.modelFor(responses);
            requestBody.put("model", model);
            if (responses) {
                // Responses 协议字段名与 chat 完全不同：
                //   messages            → input（纯字符串；多轮拼成一段带角色标注的文本）
                //   max_tokens          → max_output_tokens
                //   无 temperature 之外的采样参数差异
                requestBody.put("input", flattenForResponses(messages));
                requestBody.put("max_output_tokens", maxTokens);
                requestBody.put("temperature", llmProperties.getTemperature());
            } else {
                requestBody.put("messages", messages);
                requestBody.put("temperature", llmProperties.getTemperature());
                requestBody.put("max_tokens", maxTokens);
            }

            String path = responses ? "/responses" : "/chat/completions";
            String requestJson = new cn.hutool.json.JSONObject(requestBody).toString();
            if (requestJson.length() > 500) {
                requestJson = requestJson.substring(0, 500) + "...(truncated)";
            }
            log.info("LLM 请求 - api: {}, model: {}, path: {}, messages count: {}, max_tokens: {}, total content length: {}",
                    responses ? "responses" : "chat", model, path, messages.size(), maxTokens,
                    messages.stream().mapToInt(m -> m.getOrDefault("content", "").length()).sum());
            log.debug("LLM request body preview: {}", requestJson);

            long t0 = System.currentTimeMillis();
            String response = webClient.post()
                    .uri(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .timeout(java.time.Duration.ofMillis(llmProperties.getTimeout()))
                    .block();

            log.info("LLM 响应成功 - api: {}, 耗时: {}ms, 长度: {}",
                    responses ? "responses" : "chat", System.currentTimeMillis() - t0,
                    response != null ? response.length() : 0);
            log.debug("LLM raw response: {}", response);
            return response;
        } catch (Exception e) {
            // 打印详细错误信息
            String errorDetail = e.getMessage();
            if (e instanceof org.springframework.web.reactive.function.client.WebClientResponseException) {
                org.springframework.web.reactive.function.client.WebClientResponseException wcre =
                        (org.springframework.web.reactive.function.client.WebClientResponseException) e;
                errorDetail = "HTTP " + wcre.getStatusCode() + ": " + wcre.getResponseBodyAsString();
                log.error("LLM 调用失败 - api: {}, HTTP {}: {}", responses ? "responses" : "chat",
                        wcre.getStatusCode(), wcre.getResponseBodyAsString());
                // 403/404 + 400("forbidden model"/"no models available") 才是「协议不支持」，
                // 值得降级；429/5xx 是网关侧临时问题，降级只会白多烧一次。
                int st = wcre.getRawStatusCode();
                String body = wcre.getResponseBodyAsString();
                boolean forbiddenModel = body != null
                        && (body.contains("forbidden model") || body.contains("no models available"));
                fallbackEligible.set(st == 403 || st == 404 || (st == 400 && forbiddenModel));
            } else {
                log.error("LLM 调用失败: {}", errorDetail);
            }
            LAST_ERROR.set(describeFailure(e, errorDetail));
            return null;
        }
    }

    /**
     * 把 chat 的多轮 messages 摊平成 Responses 的 {@code input} 字符串。
     *
     * <p>为什么用字符串而不是数组：实测该网关的 /v1/responses 对 {@code input} 数组形式
     * 支持不完整，字符串形式稳定通过。system 提示放在最前面并用分隔线隔开，
     * 避免与正文混在一起被模型当成普通段落。
     */
    private String flattenForResponses(List<Map<String, String>> messages) {
        StringBuilder sb = new StringBuilder();
        StringBuilder sys = new StringBuilder();
        for (Map<String, String> m : messages) {
            String role = m.getOrDefault("role", ROLE_USER);
            String content = m.getOrDefault("content", "");
            if (ROLE_SYSTEM.equals(role)) {
                sys.append(content).append("\n");
            } else {
                sb.append(content).append("\n\n");
            }
        }
        if (sys.length() > 0) {
            return "【系统指令】\n" + sys.toString().trim()
                    + "\n\n----------\n\n【用户请求】\n" + sb.toString().trim();
        }
        return sb.toString().trim();
    }

    /**
     * 把底层异常翻译成「一句人话」，供上层直接展示给用户。
     *
     * <p>为什么必须做这件事：原来 {@link #doCall} 失败只返回 null，
     * 异常信息全丢在日志里，上层（如 {@code KnowledgeQaService}）只能写死一句兜底文案，
     * 曾经因此把「模型不存在（400 unsupported model）」误报成「鉴权失败」，
     * 把排查方向完全带偏。
     */
    private String describeFailure(Exception e, String errorDetail) {
        try {
            if (e instanceof org.springframework.web.reactive.function.client.WebClientResponseException) {
                org.springframework.web.reactive.function.client.WebClientResponseException wcre =
                        (org.springframework.web.reactive.function.client.WebClientResponseException) e;
                int status = wcre.getRawStatusCode();
                String body = wcre.getResponseBodyAsString();
                // 网关统一错误体：{"code":400,"message":"unsupported model","extra":{"model":"..."}}
                String msg = null;
                try {
                    cn.hutool.json.JSONObject err = new cn.hutool.json.JSONObject(body);
                    msg = err.getStr("message");
                } catch (Exception ignored) {
                }
                if (status == 400 && msg != null && msg.contains("unsupported model")) {
                    return "网关不认这个模型名「" + llmProperties.getModel()
                            + "」，错误为 HTTP 400 " + (StrUtil.isBlank(msg) ? "unsupported model" : msg)
                            + "，请核对 llm.model 配置";
                }
                // 🔴 403 forbidden model 不是鉴权问题，别把 HTTP 状态码直接当结论。
                //    2026-11-15 实测：同一把 key 打同一网关，deepseek 在 /chat/completions 返 403
                //    "forbidden model"、在 /responses 返 200；qwen 恰好相反。
                //    把这种情况报成「请核对 llm.api-key」会让排查彻底跑偏。
                if (body != null && (body.contains("forbidden model")
                        || body.contains("no models available"))) {
                    boolean responses = Boolean.TRUE.equals(lastWasResponses.get());
                    return "网关不允许模型「" + llmProperties.modelFor(responses)
                            + "」走 " + (responses ? "/responses" : "/chat/completions") + " 端点"
                            + "（HTTP " + status + "），请核对 llm.api 与对应模型配置";
                }
                // 400 no models available ... for Anthropic protocol 同理，属于协议未开放
                if (status == 400 && body != null && body.contains("protocol")) {
                    return "网关未对该协议开放任何模型（HTTP 400），请改用 /chat/completions 或 /responses";
                }
                if (status == 401) {
                    return "网关鉴权失败，错误为 HTTP 401，请核对 llm.api-key";
                }
                if (status == 403) {
                    return "网关拒绝访问（HTTP 403），请核对 llm.api-key 是否有该模型的调用权限";
                }
                if (status >= 500) {
                    return "网关服务异常，错误为 HTTP " + status;
                }
                return "网关返回 HTTP " + status + (StrUtil.isBlank(msg) ? "" : "，" + msg);
            }
            if (e instanceof java.util.concurrent.TimeoutException
                    || (errorDetail != null && errorDetail.contains("Timeout"))) {
                return "调用网关超时，llm.timeout 配置为 " + llmProperties.getTimeout() + "ms";
            }
            if (e instanceof java.net.UnknownHostException
                    || (errorDetail != null && errorDetail.contains("UnknownHost"))) {
                return "无法解析网关域名";
            }
            if (e instanceof java.net.ConnectException
                    || (errorDetail != null && errorDetail.contains("Connection refused"))) {
                return "连不上网关（连接被拒绝）";
            }
        } catch (Exception ignored) {
        }
        return StrUtil.isBlank(errorDetail) ? "未知错误" : errorDetail;
    }

    /**
     * 最近一次调用的失败原因（失败时非 null，成功时清空）。
     *
     * <p>仅在当前线程内有效——调用方应在 {@link #generate} 返回 null 后立刻读取，
     * 用于向用户展示真实原因而不是写死的兜底文案。
     */
    public String getLastError() {
        return LAST_ERROR.get();
    }

    /**
     * 最近一次调用的结束原因（responses 的 {@code status} / chat 的 {@code finish_reason}）。
     *
     * <p>为什么要暴露出来：{@code status=incomplete} 时正文<b>是"有但不完整"</b>的，
     * {@link #generate} 会正常返回它 —— 上层只看「非 null 就收下」，于是把半张表
     * 当成完整结果写进文档，症状就是「表格只有表头没有数据行」。
     * 调用方需要这个值来判断「要不要重试求完整版」。
     */
    public String getLastFinishReason() {
        return LAST_FINISH.get();
    }

    /** 最近一次解析出的 finish_reason（ThreadLocal，见 {@link #LAST_ERROR} 的说明）。 */
    private static final ThreadLocal<String> LAST_FINISH = new ThreadLocal<>();

    /** 解析结果封装。 */
    private static class Parsed {
        String content;
        String finishReason;
        int reasoningLength;
        boolean isEmptyContent;
    }

    /**
     * 异步调用 - 生成文本
     */
    public CompletableFuture<String> generateAsync(String prompt) {
        return CompletableFuture.supplyAsync(() -> generate(prompt));
    }

    /**
     * 解析响应内容（按协议分流）
     *
     * 注意：兼容三类响应 ——
     *  - chat + 普通对话模型：正文在 choices[0].message.content
     *  - chat + 推理模型：思考过程在 choices[0].message.reasoning_content，正文仍在 content
     *  - responses：正文在顶层 output_text，思考量在 usage.output_tokens_details.reasoning_tokens
     *
     * 这里「只认正文」。reasoning 是模型内心独白（如「我们 need answer in Chinese」），
     * 绝不能作为正文返回，否则会被写进交付文档。
     *
     * <p>协议判定读 {@link #lastWasResponses} 而非 {@code llm.api}：降级后实际发出的
     * 请求已经是 chat，若仍按配置解析会把 qwen 的 choices 结构当 output_text 读 → 恒空。
     */
    private Parsed parse(String response) {
        Parsed p = new Parsed();
        p.isEmptyContent = true;
        LAST_FINISH.remove();
        if (response == null || response.trim().isEmpty()) {
            return p;
        }
        boolean responses = Boolean.TRUE.equals(lastWasResponses.get());
        try {
            cn.hutool.json.JSONObject json = new cn.hutool.json.JSONObject(response);

            // 🔴 检查错误时必须判空值，不能只用 containsKey。
            //    Responses 协议的正常响应里固定带 "error": null（实测报文）：
            //    {"error":null,"output_text":"...","status":"completed", ...}
            //    以前的写法 `if (json.containsKey("error"))` 会把 null 当错误，
            //    直接 return 一个空的 Parsed → 正文明明取到了却被丢弃，
            //    上层只看到「模型返回了响应但没有正文」，极难定位。
            Object errObj = json.get("error");
            if (errObj != null && !"null".equals(String.valueOf(errObj))) {
                String msg = errObj instanceof cn.hutool.json.JSONObject
                        ? ((cn.hutool.json.JSONObject) errObj).getStr("message", "未知错误")
                        : String.valueOf(errObj);
                log.error("LLM 返回错误: {}", msg);
                return p;
            }

            if (responses) {
                // Responses 协议：正文在顶层 output_text；状态在 status（completed/incomplete）
                p.finishReason = json.getStr("status");

                // 🔴🔴 必须先单独把 reasoning 抽出来算长度（2026-11-22 实测）：
                //     该网关有时把<b>全部内容</b>塞进 output[].content[]，且 type 标成
                //     reasoning_text，顶层 output_text 是空串 ""。
                //     此时若直接 `text = output_text`（空串）→ 跳过兜底 → isEmptyContent
                //     → 上层只看到「模型返回了响应但没有正文」，而正文其实有 12000+ 字。
                p.reasoningLength = reasoningLengthOf(json);

                String text = json.getStr("output_text");
                if (StrUtil.isBlank(text) || "null".equals(text)) {
                    // 兜底：只从 output[] 里取**真正的回答正文**，
                    // 绝不能把 reasoning_text 混进正文（否则整章「我们需要回答用户…」）。
                    text = joinOutputArray(json);
                }
                if (json.containsKey("usage")) {
                    try {
                        cn.hutool.json.JSONObject usage = json.getJSONObject("usage");
                        cn.hutool.json.JSONObject detail = usage.getJSONObject("output_tokens_details");
                        if (detail != null) {
                            Integer rt = detail.getInt("reasoning_tokens");
                            if (rt != null && rt > 0) p.reasoningLength = rt;
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (StrUtil.isNotBlank(text) && !"null".equals(text)) {
                    p.content = text;
                    p.isEmptyContent = false;
                } else if (p.reasoningLength > 0) {
                    // 只有推理、没有正文 —— 明确报出来，别让上层误以为「模型没响应」。
                    log.warn("LLM 只返回了 reasoning（{} 字），未取到正文：{}",
                            p.reasoningLength, summarizeResponsesShape(json));
                }
                // responses 的 status=incomplete 等价于 chat 的 finish_reason=length
                if ("incomplete".equals(p.finishReason)) {
                    p.finishReason = "length";
                }
                return p;
            }

            cn.hutool.json.JSONArray choices = json.getJSONArray("choices");
            if (choices != null && choices.size() > 0) {
                cn.hutool.json.JSONObject firstChoice = choices.getJSONObject(0);
                p.finishReason = firstChoice.getStr("finish_reason");
                cn.hutool.json.JSONObject message = firstChoice.getJSONObject("message");
                if (message != null) {
                    String content = message.getStr("content");
                    String reasoning = message.getStr("reasoning_content");
                    p.reasoningLength = (reasoning == null) ? 0 : reasoning.length();
                    if (StrUtil.isNotBlank(content) && !"null".equals(content)) {
                        p.content = content;
                        p.isEmptyContent = false;
                    }
                }
            }
        } catch (Exception e) {
            log.error("解析 LLM 响应失败: {}", e.getMessage());
        }
        // 🔴 无论哪条协议，结束原因都要发布出去 —— 上层靠它判断「正文是不是被截断」。
        LAST_FINISH.set(p.finishReason);
        return p;
    }

    /**
     * 从 responses 的 {@code output[]} 数组里把**正文**拼出来。
     *
     * <p>🔴🔴 这一版的核心是「按 type 分流」（2026-11-22 实测）：
     * 该网关 /responses 的 output[] 里有两类 item：
     * <pre>
     * {"type":"reasoning", "content":[{"type":"reasoning_text","text":"我们需要生成…"}]}
     * {"type":"message",   "content":[{"type":"output_text",   "text":"## 一、基础数据…"}]}
     * </pre>
     * 旧实现无脑拼所有 {@code content[].text}，于是：
     * ① 推理被当正文返回 → 整章独白；
     * ② 更隐蔽的是<b>正文为空串</b>的情况：顶层 {@code output_text=""}，
     *    item 只有一条 {@code type=reasoning}，旧代码只看「有没有 output 数组」，
     *    压根不会走到这里，正文 12000 字全被丢掉。
     *
     * <p>现在的取法（严格分层，宁可返回 null 也不糊进独白）：
     * <ol>
     *   <li>优先 {@code item.type=message} 的 {@code content[].type=output_text}</li>
     *   <li>其次 {@code content[].type} 不是 reasoning_* 的 text（有些实现省略 type）</li>
     *   <li>都空 → 返回 null，让上层明确知道「没有正文」</li>
     * </ol>
     */
    private String joinOutputArray(cn.hutool.json.JSONObject json) {
        try {
            cn.hutool.json.JSONArray output = json.getJSONArray("output");
            if (output == null) return null;

            StringBuilder prefer = new StringBuilder();   // message 里的正文
            StringBuilder weak = new StringBuilder();     // type 缺失时的次优候选
            for (int i = 0; i < output.size(); i++) {
                cn.hutool.json.JSONObject item = output.getJSONObject(i);
                if (item == null) continue;
                String itemType = item.getStr("type", "");
                boolean isReasoningItem = itemType != null
                        && itemType.toLowerCase(Locale.ROOT).contains("reasoning");
                if (isReasoningItem) continue;   // 整条丢弃，一个字都不进正文

                cn.hutool.json.JSONArray content = item.getJSONArray("content");
                if (content == null) continue;
                for (int j = 0; j < content.size(); j++) {
                    cn.hutool.json.JSONObject c = content.getJSONObject(j);
                    if (c == null) continue;
                    String cType = c.getStr("type", "");
                    String t = c.getStr("text");
                    if (StrUtil.isBlank(t) || "null".equals(t)) continue;
                    if (cType == null || cType.isEmpty()) {
                        weak.append(t);
                    } else if (cType.toLowerCase(Locale.ROOT).contains("reasoning")) {
                        // content 级也标了 reasoning → 丢弃
                        continue;
                    } else {
                        prefer.append(t);
                    }
                }
            }
            if (prefer.length() > 0) return prefer.toString();
            return weak.length() == 0 ? null : weak.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 统计 responses 里的 reasoning 长度（没有则为 0）。
     *
     * <p>为什么不能只读 {@code usage.output_tokens_details.reasoning_tokens}：
     * 实测该网关的 reasoning 内容直接以 {@code output[].content[].type=reasoning_text}
     * 形式给出，而 usage 里可能压根没有 output_tokens_details —— 这样「只返回推理」
     * 的情况会被静默当成「模型没有响应」，排查时完全看不出线索。
     */
    private int reasoningLengthOf(cn.hutool.json.JSONObject json) {
        int len = 0;
        try {
            cn.hutool.json.JSONArray output = json.getJSONArray("output");
            if (output != null) {
                for (int i = 0; i < output.size(); i++) {
                    cn.hutool.json.JSONObject item = output.getJSONObject(i);
                    if (item == null) continue;
                    String itemType = item.getStr("type", "");
                    boolean itemIsReasoning = itemType != null
                            && itemType.toLowerCase(Locale.ROOT).contains("reasoning");
                    cn.hutool.json.JSONArray content = item.getJSONArray("content");
                    if (content == null) continue;
                    for (int j = 0; j < content.size(); j++) {
                        cn.hutool.json.JSONObject c = content.getJSONObject(j);
                        if (c == null) continue;
                        String cType = c.getStr("type", "");
                        boolean cIsReasoning = cType != null
                                && cType.toLowerCase(Locale.ROOT).contains("reasoning");
                        if (itemIsReasoning || cIsReasoning) {
                            String t = c.getStr("text");
                            if (t != null) len += t.length();
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return len;
    }

    /**
     * 给日志用：把 responses 的结构压成一行（items / 每条 type / content type），
     * 排查「正文到底在哪个字段」时不用再全文 dump。
     */
    private String summarizeResponsesShape(cn.hutool.json.JSONObject json) {
        try {
            cn.hutool.json.JSONArray output = json.getJSONArray("output");
            if (output == null) {
                return "output_text=" + (json.getStr("output_text") == null ? "null" : "empty")
                        + " output=absent";
            }
            StringBuilder sb = new StringBuilder("output_text=");
            String ot = json.getStr("output_text");
            sb.append(ot == null ? "null" : (ot.isEmpty() ? "empty" : "len:" + ot.length()));
            sb.append(" items=").append(output.size());
            for (int i = 0; i < output.size(); i++) {
                cn.hutool.json.JSONObject item = output.getJSONObject(i);
                if (item == null) continue;
                sb.append(" | [").append(i).append("] type=").append(item.getStr("type", "?"));
                cn.hutool.json.JSONArray content = item.getJSONArray("content");
                if (content == null) {
                    sb.append(" content=null");
                    continue;
                }
                sb.append(" content=[");
                for (int j = 0; j < content.size(); j++) {
                    cn.hutool.json.JSONObject c = content.getJSONObject(j);
                    if (c == null) continue;
                    String t = c.getStr("text");
                    if (j > 0) sb.append(", ");
                    sb.append(c.getStr("type", "?")).append(" len=").append(t == null ? 0 : t.length());
                }
                sb.append("]");
            }
            return sb.toString();
        } catch (Exception e) {
            return "shape-unavailable";
        }
    }

    /**
     * 从 reasoning_content 中提取 JSON
     */
    private String extractJsonFromReasoning(String reasoning) {
        if (reasoning == null) return null;

        // 尝试找到 JSON 数组的开始和结束
        int start = reasoning.indexOf("[{");
        int end = reasoning.lastIndexOf("}]");

        if (start >= 0 && end > start) {
            return reasoning.substring(start, end + 2);
        }

        // 尝试找到 JSON 对象的开始和结束
        start = reasoning.indexOf("{\"index\"");
        if (start < 0) start = reasoning.indexOf("{\"results\"");
        if (start < 0) start = reasoning.indexOf("{\"dataSource\"");

        if (start >= 0) {
            // 找到对象开始，往前找到 {
            int objStart = reasoning.lastIndexOf("{", start);
            if (objStart >= 0) {
                // 尝试找到对应的结束
                int braceCount = 0;
                for (int i = objStart; i < reasoning.length(); i++) {
                    if (reasoning.charAt(i) == '{') braceCount++;
                    else if (reasoning.charAt(i) == '}') braceCount--;
                    if (braceCount == 0 && i > objStart) {
                        return reasoning.substring(objStart, i + 1);
                    }
                }
            }
        }

        return null;
    }

    /**
     * 是否启用
     */
    public boolean isEnabled() {
        return llmProperties.isEnabled() && StrUtil.isNotBlank(llmProperties.getApiKey());
    }
}
