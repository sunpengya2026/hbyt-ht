package com.scyy.report.engine.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 大模型配置属性
 */
@Data
@Component
@ConfigurationProperties(prefix = "llm")
public class LLMProperties {

    /**
     * 是否启用大模型
     */
    private boolean enabled = true;

    /**
     * API 基础地址
     */
    private String baseUrl;

    /**
     * API 密钥
     */
    private String apiKey;

    /**
     * 模型名称
     */
    private String model = "deepseek-v4.1-flash";

    /**
     * 调用协议。
     *
     * <p>2026-11-15 实测昆仑网关（e.cnpc.com.cn/klzm-ai-proxy），三个端点对模型的
     * 路由是<b>互斥</b>的，不存在「随便挑一个」：
     * <pre>
     *   端点                          deepseek-v4.1-flash        qwen3.8-max
     *   /v1/chat/completions   403 forbidden model         200 ✅
     *   /v1/responses          200 ✅                 403 forbidden model
     *   /anthropic/v1/messages  400 no models available  400（整体不可用）
     * </pre>
     *
     * <p>可选值：{@code chat}（OpenAI 兼容，默认）/{@code responses}。
     * 由 {@code LLMService} 依据本字段选择请求体结构与响应解析方式。
     *
     * <p>切换依据（同题连测 3 次）：deepseek@responses 短问答 2.6s、长文本 9.2s；
     * qwen@chat 短问答 7.6~15.7s、长文本 20.1s。故默认取 responses。
     */
    private String api = "responses";

    /**
     * Responses 协议专属的模型名。
     *
     * <p>为什么不能复用 {@link #model}：deepseek 只能走 responses、qwen 只能走 chat，
     * 两者是不同协议的模型，切换时只改 {@link #api} 会让模型名对不上端点 → 403。
     * 分别配置后，{@link #modelForCurrentApi()} 会自动取对应值。
     */
    private String responsesModel = "deepseek-v4.1-flash";

    /**
     * chat/completions 协议专属的模型名（同时用作 responses 失败后的降级目标）。
     */
    private String chatModel = "qwen3.8-max";

    /**
     * responses 调用失败时，是否自动降级到 chat/completions + {@link #chatModel}。
     *
     * <p>为什么需要：responses 端点目前只对 deepseek 开放，若网关日后收回该权限
     * （返回 403 forbidden model），整条 LLM 链路会全断。降级开关让它在
     * 一次失败后自动改用 qwen@chat，代价是慢 2~4 倍，但不至于不可用。
     */
    private boolean fallbackToChat = true;

    /**
     * 温度参数 (0-1)，控制随机性
     */
    private double temperature = 0.7;

    /**
     * 最大生成 token 数
     */
    private int maxTokens = 4096;

    /**
     * 超时时间 (毫秒)
     */
    private long timeout = 120000;

    /**
     * 是否信任内网自签名证书。
     *
     * <p>AI 中台（aiproxy.hbytfly.petrochina）使用 CNPC 企业 CA 签发的证书，
     * 根证书「中国石油认证中心」不在 JDK 默认 cacerts 里，JDK 会直接抛
     * {@code PKIX path building failed}。这是内网部署的常见情况，
     * 置 true 后仅对 {@link #insecureHosts} 里的域名生效。
     */
    private boolean trustAllCerts = false;

    /**
     * 允许跳过证书校验的域名（逗号分隔）。
     * 留空表示对 {@code baseUrl} 的主机名生效。
     */
    private String insecureHosts;

    /**
     * 当前协议下应使用的模型名。
     *
     * <p>responses → {@link #responsesModel}；chat → {@link #chatModel}。
     * 任一为空时回退到 {@link #model}，兼容只配了 model 的旧配置。
     */
    public String modelForCurrentApi() {
        return modelFor(isResponsesApi());
    }

    /** 是否使用 Responses 协议（{@code /v1/responses}）。 */
    public boolean isResponsesApi() {
        return "responses".equalsIgnoreCase(api == null ? "" : api.trim());
    }

    /** 按指定协议取模型名。 */
    public String modelFor(boolean responses) {
        String m = responses ? responsesModel : chatModel;
        if (m == null || m.trim().isEmpty()) {
            return model;
        }
        return m.trim();
    }
}
