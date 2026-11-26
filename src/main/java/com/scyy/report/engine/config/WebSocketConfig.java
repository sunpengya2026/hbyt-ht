package com.scyy.report.engine.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

/**
 * WebSocket 配置
 *
 * <p><b>★ 安全审计修复 M-07</b>：原实现两个端点都用
 * {@code setAllowedOriginPatterns("*")}。WebSocket 握手<b>不受同源策略限制</b>，
 * 允许任意来源即等于开放「跨站 WebSocket 劫持（CSWSH）」：攻击者页面可以
 * 连上 {@code /ws} 订阅 {@code /topic/**}，拿到生成进度乃至文档内容。
 *
 * <p>现改为读 {@code app.ws.allowed-origins}（逗号分隔），默认只放本地开发端口。
 */
@Slf4j
@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    @Value("${app.ws.allowed-origins:http://localhost:8082,http://127.0.0.1:8082,https://www.hbepicp.petrochina}")
    private String allowedOrigins;

    private String[] origins() {
        return java.util.Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        // 配置消息代理前缀
        // /topic - 广播消息
        // /queue - 点对点消息
        config.enableSimpleBroker("/topic", "/queue");

        // 应用目的地前缀（客户端发送消息时使用）
        config.setApplicationDestinationPrefixes("/app");

        // 用户目的地前缀（点对点消息使用）
        config.setUserDestinationPrefix("/user");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        String[] allow = origins();
        log.info("WebSocket 允许来源: {}", java.util.Arrays.toString(allow));

        // 注册 STOMP 端点，客户端通过该端点连接 WebSocket
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns(allow)
                .withSockJS();

        // 不使用 SockJS 的端点
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns(allow);
    }
}
