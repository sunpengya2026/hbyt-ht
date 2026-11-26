package com.scyy.report.engine.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import javax.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scyy.report.engine.config.DeerFlowProperties;
import com.scyy.report.engine.feign.DeerFlowFeignClient;
import com.scyy.report.engine.model.ApiResponse;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * DeerFlow 网关服务
 * 
 * <p>
 * 职责:
 * <ul>
 *   <li>管理 DeerFlow 认证 Token</li>
 *   <li>发起报告执行请求</li>
 *   <li>处理 SSE 流式响应，转换为 WebSocket 推送</li>
 * </ul>
 */
@Slf4j
@Service
public class DeerFlowService {

    @Autowired
    private DeerFlowFeignClient deerFlowFeignClient;

    @Autowired
    private DeerFlowProperties deerFlowProperties;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WebSocketPushService webSocketPushService;

    /** 缓存的认证 Token */
    private String cachedToken;

    /** Token 过期时间 */
    private long tokenExpireTime;

    /** SSE 连接映射: executionId -> List<SseEmitter> */
    private final Map<String, List<SseEmitter>> sseEmitters = new ConcurrentHashMap<>();

    /** WebClient for SSE */
    private WebClient webClient;

    @PostConstruct
    public void init() {
        if (deerFlowProperties.isEnabled()) {
            webClient = WebClient.builder()
                    .baseUrl(deerFlowProperties.getBaseUrl())
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .build();

            // 初始化认证
            initAuth();
        }
    }

    /**
     * 初始化认证 (可选，使用 DeerFlow 自带认证)
     */
    private void initAuth() {
        try {
            Map<String, Object> health = deerFlowFeignClient.healthCheck();
            log.info("DeerFlow health check: {}", health);
        } catch (Exception e) {
            log.warn("DeerFlow not available, will use local LLM fallback: {}", e.getMessage());
        }
    }

    /**
     * 获取认证头
     */
    private Map<String, String> getAuthHeaders() {
        Map<String, String> headers = new HashMap<>();
        if (cachedToken != null && System.currentTimeMillis() < tokenExpireTime) {
            headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + cachedToken);
        }
        return headers;
    }

    /**
     * 创建执行
     */
    public Map<String, Object> createExecution(Map<String, Object> request) {
        try {
            ApiResponse<Map<String, Object>> response = deerFlowFeignClient.createExecution(request);
            if (response != null && response.getCode() == 200) {
                return response.getData();
            }
        } catch (Exception e) {
            log.error("Failed to create execution", e);
        }
        return null;
    }

    /**
     * 获取执行状态
     */
    public Map<String, Object> getExecutionStatus(String executionId) {
        try {
            ApiResponse<Map<String, Object>> response = deerFlowFeignClient.getExecutionStatus(executionId);
            if (response != null && response.getCode() == 200) {
                return response.getData();
            }
        } catch (Exception e) {
            log.error("Failed to get execution status: {}", executionId, e);
        }
        return null;
    }

    /**
     * 取消执行
     */
    public boolean cancelExecution(String executionId) {
        try {
            ApiResponse<Void> response = deerFlowFeignClient.cancelExecution(executionId);
            return response != null && response.getCode() == 200;
        } catch (Exception e) {
            log.error("Failed to cancel execution: {}", executionId, e);
        }
        return false;
    }

    /**
     * 执行报告 (SSE 流式)
     * 
     * <p>
     * 流程:
     * 1. 调用 DeerFlow SSE 接口
     * 2. 接收 SSE 事件
     * 3. 转换为 WebSocket 消息推送给前端
     * 4. 同时通过 SSE 返回给调用方
     */
    @Async
    public void executeReportSSE(String executionId, Map<String, Object> request) {
        if (!deerFlowProperties.isEnabled()) {
            log.warn("DeerFlow is disabled, skipping SSE execution");
            return;
        }

        String url = deerFlowProperties.getBaseUrl() + "/api/execution/" + executionId + "/stream";

        log.info("Starting SSE execution: {}", executionId);

        try {
            webClient.post()
                    .uri("/api/execution/create", executionId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request)
                    .retrieve()
                    .toEntity(String.class)
                    .block();

            // SSE 流式调用
            Flux<String> sseFlux = webClient.post()
                    .uri("/api/execution/{executionId}/stream", executionId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request)
                    .retrieve()
                    .bodyToFlux(String.class);

            sseFlux.subscribe(
                    event -> handleSSEEvent(executionId, event),
                    error -> handleSSEError(executionId, error),
                    () -> handleSSEComplete(executionId)
            );

        } catch (WebClientResponseException e) {
            log.error("SSE execution failed: {} - {}", e.getStatusCode(), e.getResponseBodyAsString());
            webSocketPushService.sendError(executionId, null, e.getMessage());
        } catch (Exception e) {
            log.error("SSE execution error: {}", executionId, e);
            webSocketPushService.sendError(executionId, null, e.getMessage());
        }
    }

    /**
     * 处理 SSE 事件
     */
    private void handleSSEEvent(String executionId, String event) {
        try {
            // 解析 SSE 事件
            if (event.startsWith("data: ")) {
                String data = event.substring(6);
                if ("[DONE]".equals(data)) {
                    return;
                }

                JsonNode node = objectMapper.readTree(data);
                String eventType = node.has("event") ? node.get("event").asText() : "messages";

                Map<String, Object> message = new HashMap<>();
                message.put("type", eventType);
                message.put("data", objectMapper.convertValue(node, Map.class));

                // 通过 WebSocket 推送
                webSocketPushService.broadcast(executionId, message);

                // 广播给 SSE 订阅者
                broadcastToSSEClients(executionId, event);
            }
        } catch (Exception e) {
            log.error("Failed to handle SSE event", e);
        }
    }

    /**
     * 处理 SSE 错误
     */
    private void handleSSEError(String executionId, Throwable error) {
        log.error("SSE error for execution {}: {}", executionId, error.getMessage());
        webSocketPushService.sendError(executionId, null, error.getMessage());
    }

    /**
     * 处理 SSE 完成
     */
    private void handleSSEComplete(String executionId) {
        log.info("SSE completed for execution: {}", executionId);
        webSocketPushService.sendExecutionFinished(executionId, "success", null);
    }

    /**
     * 注册 SSE 客户端
     */
    public SseEmitter registerSSEClient(String executionId) {
        SseEmitter emitter = new SseEmitter(Long.MAX_VALUE);

        sseEmitters.computeIfAbsent(executionId, k -> new ArrayList<>()).add(emitter);

        emitter.onCompletion(() -> removeSSEClient(executionId, emitter));
        emitter.onTimeout(() -> removeSSEClient(executionId, emitter));
        emitter.onError(e -> removeSSEClient(executionId, emitter));

        return emitter;
    }

    /**
     * 移除 SSE 客户端
     */
    private void removeSSEClient(String executionId, SseEmitter emitter) {
        List<SseEmitter> emitters = sseEmitters.get(executionId);
        if (emitters != null) {
            emitters.remove(emitter);
            if (emitters.isEmpty()) {
                sseEmitters.remove(executionId);
            }
        }
    }

    /**
     * 广播给 SSE 客户端
     */
    private void broadcastToSSEClients(String executionId, String event) {
        List<SseEmitter> emitters = sseEmitters.get(executionId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }

        List<SseEmitter> deadEmitters = new ArrayList<>();

        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(event);
            } catch (Exception e) {
                deadEmitters.add(emitter);
            }
        }

        // 清理断开的连接
        for (SseEmitter dead : deadEmitters) {
            removeSSEClient(executionId, dead);
        }
    }

    /**
     * 健康检查
     */
    public boolean isHealthy() {
        try {
            Map<String, Object> health = deerFlowFeignClient.healthCheck();
            return health != null && "healthy".equals(health.get("status"));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 是否启用 DeerFlow
     */
    public boolean isEnabled() {
        return deerFlowProperties.isEnabled();
    }
}
