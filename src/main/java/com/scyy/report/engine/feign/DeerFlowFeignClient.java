package com.scyy.report.engine.feign;

import java.util.Map;

import com.scyy.report.engine.config.DeerFlowFeignConfig;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.cloud.openfeign.SpringQueryMap;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

import com.scyy.report.engine.config.DeerFlowProperties;
import com.scyy.report.engine.model.ApiResponse;

/**
 * DeerFlow 网关 Feign 客户端
 * 
 * <p>
 * 架构说明:
 * <ul>
 *   <li>Spring Boot 处理业务逻辑、数据库、Redis、WebSocket</li>
 *   <li>DeerFlow 处理 AI Agent 执行 (LangGraph)</li>
 *   <li>两者通过 HTTP REST API 通信</li>
 * </ul>
 */
@FeignClient(
    name = "deerflow-gateway",
    url = "${deerflow.base-url:http://localhost:8000}",
    configuration = DeerFlowFeignConfig.class
)
public interface DeerFlowFeignClient {

    // ===============================
    // 认证
    // ===============================

    /**
     * 用户登录
     */
    @PostMapping("/api/auth/login")
    ApiResponse<Map<String, Object>> login(@RequestBody Map<String, String> request);

    /**
     * 刷新 Token
     */
    @PostMapping("/api/auth/refresh")
    ApiResponse<Map<String, Object>> refreshToken(@RequestBody Map<String, String> request);

    // ===============================
    // 执行管理
    // ===============================

    /**
     * 创建执行
     */
    @PostMapping("/api/execution/create")
    ApiResponse<Map<String, Object>> createExecution(@RequestBody Map<String, Object> request);

    /**
     * 获取执行状态
     */
    @GetMapping("/api/execution/{executionId}/status")
    ApiResponse<Map<String, Object>> getExecutionStatus(@PathVariable("executionId") String executionId);

    /**
     * 取消执行
     */
    @PostMapping("/api/execution/{executionId}/cancel")
    ApiResponse<Void> cancelExecution(@PathVariable("executionId") String executionId);

    // ===============================
    // MCP Server 管理
    // ===============================

    /**
     * 列出 MCP Servers
     */
    @GetMapping("/api/mcp/servers")
    ApiResponse<Object> listMcpServers();

    /**
     * 创建 MCP Server
     */
    @PostMapping("/api/mcp/servers")
    ApiResponse<Map<String, Object>> createMcpServer(@RequestBody Map<String, Object> request);

    /**
     * 连接 MCP Server
     */
    @PostMapping("/api/mcp/servers/{serverId}/connect")
    ApiResponse<Map<String, Object>> connectMcpServer(@PathVariable("serverId") String serverId);

    /**
     * 同步到 DeerFlow
     */
    @PostMapping("/api/mcp/servers/{serverId}/sync")
    ApiResponse<Void> syncToDeerflow(@PathVariable("serverId") String serverId);

    /**
     * 调用 MCP 工具
     */
    @PostMapping("/api/mcp/tools/call")
    ApiResponse<Map<String, Object>> callMcpTool(@RequestBody Map<String, Object> request);

    // ===============================
    // DeerFlow Thread
    // ===============================

    /**
     * 创建线程
     */
    @PostMapping("/api/deerflow/thread")
    ApiResponse<Map<String, Object>> createThread();

    /**
     * 获取线程历史
     */
    @GetMapping("/api/deerflow/thread/{threadId}/history")
    ApiResponse<Object> getThreadHistory(@PathVariable("threadId") String threadId);

    // ===============================
    // 健康检查
    // ===============================

    /**
     * 健康检查
     */
    @GetMapping("/health")
    Map<String, Object> healthCheck();

    /**
     * SSE 流式执行 (需要特殊处理)
     * 注意: SSE 不通过 Feign 调用，直接使用 RestTemplate 或 WebClient
     */
}
