package com.scyy.report.engine.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * OmniRAG 知识库配置。
 *
 * <p>对应 {@code application.yml} 的 {@code omnirag.*} 配置块。
 *
 * <p><b>地址</b>：{@code baseUrl} 是服务器根地址，<b>不含</b> {@code /api/v1}，
 * 也不含网页前缀 {@code /omnirag}。例如：
 * <pre>
 * http://11.11.183.209:18080
 * </pre>
 * 实际请求路径为 {@code {baseUrl}/api/v1/...}。
 *
 * <p><b>认证</b>：OmniRAG Public API V1 只接受 {@code Authorization: Bearer omr_...}。
 * 网页后台用户名密码登录拿到的是 session cookie，不能用于 API 调用；
 * API Key 需在「系统设置 - API 接入」中为调用方账号签发，
 * 或通过管理接口 {@code POST /api/admin/service-accounts/{id}/keys} 生成。
 *
 * <p><b>授权</b>：Key 有权限（scope）不代表能访问数据。
 * 必须额外把知识库授权给该调用方账号（{@code POST /api/admin/service-accounts/{id}/grants}），
 * 否则 {@code GET /api/v1/knowledge-bases} 返回空列表。
 */
@Data
@Component
@ConfigurationProperties(prefix = "omnirag")
public class OmniRagProperties {

    /** 是否启用 OmniRAG 作为知识库后端 */
    private boolean enabled = false;

    /** 服务器根地址，不含 /api/v1 */
    private String baseUrl = "";

    /** API Key，形如 omr_xxxxx */
    private String apiKey = "";

    /**
     * 工作台「压裂知识库」的 kb_id（UUID）。
     * 留空时按 {@link #workbenchKbName} 名称自动探测。
     */
    private String workbenchKbId = "";

    /** 工作台默认知识库名称（自动探测用） */
    private String workbenchKbName = "压裂知识库";

    /**
     * 额外的知识库 ID 列表（UUID，逗号分隔）。
     * {@code listDatasets()} 返回「已授权知识库」与这里的并集，
     * 用于把不在调用方账号授权范围内、但业务上希望展示的库补齐。
     */
    private List<String> kbIds = new ArrayList<>();

    /** 检索返回的最大片段数（1~50，服务端上限 50） */
    private int topK = 8;

    /** 上传后等待解析完成的最大秒数；超时不再阻塞，交由异步任务继续 */
    private int importTimeoutSeconds = 180;

    /** 上传后是否等待 import operation 到终态 */
    private boolean waitForImport = true;

    /** 建立连接超时（毫秒） */
    private int connectTimeoutMs = 15000;

    /** 读超时（毫秒）。问答接口服务端耗时较长，默认 180s */
    private int socketTimeoutMs = 180000;
}
