package com.scyy.report.engine.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import lombok.Data;

/**
 * DeerFlow 网关配置
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "deerflow")
public class DeerFlowProperties {

    /**
     * DeerFlow 服务地址
     */
    private String host = "localhost";

    /**
     * DeerFlow 端口
     */
    private int port = 8000;

    /**
     * 完整基础 URL
     */
    private String baseUrl;

    /**
     * 连接超时 (ms)
     */
    private int connectTimeout = 5000;

    /**
     * 读取超时 (ms)
     */
    private int readTimeout = 30000;

    /**
     * 是否启用 DeerFlow
     */
    private boolean enabled = true;

    public String getBaseUrl() {
        if (baseUrl != null && !baseUrl.isEmpty()) {
            return baseUrl;
        }
        return String.format("http://%s:%d", host, port);
    }
}
