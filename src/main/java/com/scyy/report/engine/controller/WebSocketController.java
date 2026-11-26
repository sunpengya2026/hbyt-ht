package com.scyy.report.engine.controller;

import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.SendTo;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * WebSocket 控制器 - 实时执行监控
 */
@Slf4j
@RestController
@RequestMapping("/v1/ws")
@Api(tags = "WebSocket实时通信")
public class WebSocketController {

    private final SimpMessagingTemplate messagingTemplate;

    public WebSocketController(SimpMessagingTemplate messagingTemplate) {
        this.messagingTemplate = messagingTemplate;
    }

    /**
     * 节点状态变更消息
     */
    @MessageMapping("/execution/{sessionId}/node-status")
    @SendTo("/topic/execution/{sessionId}/node-status")
    public Map<String, Object> handleNodeStatus(
            @DestinationVariable String sessionId,
            Map<String, Object> message) {
        log.info("Node status update: {}", message);
        return message;
    }

    /**
     * 数据源查询进度消息
     */
    @MessageMapping("/execution/{sessionId}/source-progress")
    @SendTo("/topic/execution/{sessionId}/source-progress")
    public Map<String, Object> handleSourceProgress(
            @DestinationVariable String sessionId,
            Map<String, Object> message) {
        log.info("Source progress update: {}", message);
        return message;
    }

    /**
     * AI 消息透传
     */
    @MessageMapping("/execution/{sessionId}/ai-message")
    @SendTo("/topic/execution/{sessionId}/ai-message")
    public Map<String, Object> handleAIMessage(
            @DestinationVariable String sessionId,
            Map<String, Object> message) {
        log.debug("AI message: {}", message);
        return message;
    }

    /**
     * 发送节点完成消息
     */
    public void sendNodeCompleted(String sessionId, Long nodeId, String result) {
        Map<String, Object> message = new HashMap<>();
        message.put("type", "node_completed");
        message.put("nodeId", nodeId);
        message.put("result", result);
        message.put("timestamp", new Date().toString());

        messagingTemplate.convertAndSend("/topic/execution/" + sessionId + "/node-completed", message);
    }

    /**
     * 发送执行完成消息
     */
    public void sendExecutionFinished(String sessionId, String status, Map<String, Object> summary) {
        Map<String, Object> message = new HashMap<>();
        message.put("type", "execution_finished");
        message.put("status", status);
        message.put("summary", summary);
        message.put("timestamp", new Date().toString());

        messagingTemplate.convertAndSend("/topic/execution/" + sessionId + "/finished", message);
    }

    /**
     * 发送执行进度更新
     */
    public void sendProgressUpdate(String sessionId, Integer progress, Integer successCount, Integer failureCount) {
        Map<String, Object> message = new HashMap<>();
        message.put("type", "progress_update");
        message.put("progress", progress);
        message.put("successCount", successCount);
        message.put("failureCount", failureCount);
        message.put("timestamp", new Date().toString());

        messagingTemplate.convertAndSend("/topic/execution/" + sessionId + "/progress", message);
    }

    /**
     * 发送错误消息
     */
    public void sendError(String sessionId, String errorMessage) {
        Map<String, Object> message = new HashMap<>();
        message.put("type", "error");
        message.put("message", errorMessage);
        message.put("timestamp", new Date().toString());

        messagingTemplate.convertAndSend("/topic/execution/" + sessionId + "/error", message);
    }
}
