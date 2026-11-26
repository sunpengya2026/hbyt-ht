package com.scyy.report.engine.service;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * WebSocket 推送服务
 * 
 * <p>
 * 处理 SSE -> WebSocket 的消息转换和推送
 * 
 * <p>
 * 消息类型:
 * <ul>
 *   <li>node_status - 节点状态变更</li>
 *   <li>source_progress - 数据源查询进度</li>
 *   <li>messages - AI 流式 token</li>
 *   <li>values - LangGraph state 快照</li>
 *   <li>node_completed - 节点完成</li>
 *   <li>execution_finished - 整体执行完成</li>
 *   <li>error - 错误</li>
 * </ul>
 */
@Slf4j
@Service
public class WebSocketPushService {

    /** WebSocket 主题前缀 */
    private static final String TOPIC_PREFIX = "/topic/execution/";

    /** 用户私有消息前缀 */
    private static final String USER_PREFIX = "/user/execution/";

    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    /** 活跃连接计数 */
    private final Map<String, Integer> connectionCounts = new ConcurrentHashMap<>();

    /**
     * 广播消息到执行主题
     */
    public void broadcast(String executionId, Map<String, Object> message) {
        try {
            String destination = TOPIC_PREFIX + executionId;
            messagingTemplate.convertAndSend(destination, message);
            log.debug("Broadcast to {}: type={}", destination, message.get("type"));
        } catch (Exception e) {
            log.error("Failed to broadcast message", e);
        }
    }

    /**
     * 发送消息给指定用户
     */
    public void sendToUser(String userId, String executionId, Map<String, Object> message) {
        try {
            String destination = USER_PREFIX + userId + "/" + executionId;
            messagingTemplate.convertAndSend(destination, message);
        } catch (Exception e) {
            log.error("Failed to send to user", e);
        }
    }

    /**
     * 发送节点状态
     */
    public void sendNodeStatus(String executionId, String nodeId, String status, String message) {
        broadcast(executionId, buildMessage("node_status", executionId, nodeId, 
                Map.of("status", status, "message", message)));
    }

    /**
     * 发送数据源进度
     */
    public void sendSourceProgress(String executionId, String nodeId, String sourceName, 
                                   double progress, String message) {
        broadcast(executionId, buildMessage("source_progress", executionId, nodeId,
                Map.of("sourceName", sourceName, "progress", progress, "message", message)));
    }

    /**
     * 发送 AI 流式消息
     */
    public void sendMessages(String executionId, String nodeId, String content, String delta) {
        broadcast(executionId, buildMessage("messages", executionId, nodeId,
                Map.of("content", content, "delta", delta)));
    }

    /**
     * 发送 LangGraph values
     */
    public void sendValues(String executionId, String nodeId, Map<String, Object> values) {
        broadcast(executionId, buildMessage("values", executionId, nodeId,
                Map.of("values", values)));
    }

    /**
     * 发送节点完成
     */
    public void sendNodeCompleted(String executionId, String nodeId, String status, 
                                  Map<String, Object> result, Long durationMs) {
        broadcast(executionId, buildMessage("node_completed", executionId, nodeId,
                Map.of("status", status, "result", result != null ? result : Map.of(),
                       "durationMs", durationMs != null ? durationMs : 0)));
    }

    /**
     * 发送执行完成
     */
    public void sendExecutionFinished(String executionId, String status, Map<String, Object> summary) {
        broadcast(executionId, buildMessage("execution_finished", executionId, null,
                Map.of("status", status, 
                       "summary", summary != null ? summary : Map.of(),
                       "finishedAt", System.currentTimeMillis())));
    }

    /**
     * 发送错误
     */
    public void sendError(String executionId, String nodeId, String error) {
        broadcast(executionId, buildMessage("error", executionId, nodeId,
                Map.of("error", error)));
    }

    /**
     * 构建消息
     */
    private Map<String, Object> buildMessage(String type, String executionId, 
                                             String nodeId, Map<String, Object> data) {
        Map<String, Object> message = new ConcurrentHashMap<>();
        message.put("type", type);
        message.put("executionId", executionId);
        if (nodeId != null) {
            message.put("nodeId", nodeId);
        }
        message.put("data", data);
        message.put("timestamp", System.currentTimeMillis());
        return message;
    }

    /**
     * 记录连接
     */
    public void onConnect(String executionId) {
        connectionCounts.merge(executionId, 1, Integer::sum);
        log.info("WebSocket connected: executionId={}, count={}", 
                executionId, connectionCounts.get(executionId));
    }

    /**
     * 断开连接
     */
    public void onDisconnect(String executionId) {
        connectionCounts.merge(executionId, -1, (old, delta) -> {
            int newVal = old + delta;
            if (newVal <= 0) {
                return 0;
            }
            return newVal;
        });
        log.info("WebSocket disconnected: executionId={}, count={}", 
                executionId, connectionCounts.get(executionId));
    }

    /**
     * 获取连接数
     */
    public int getConnectionCount(String executionId) {
        return connectionCounts.getOrDefault(executionId, 0);
    }
}
