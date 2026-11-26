package com.scyy.report.engine.model;

import lombok.Data;
import java.util.Date;
import java.util.Map;

/**
 * 数据源实体
 */
@Data
public class DataSource {

    private Long id;

    /**
     * 数据源名称
     */
    private String name;

    /**
     * 数据源类型: mysql, mcp, file
     */
    private String type;

    /**
     * 描述
     */
    private String description;

    /**
     * 所有者ID
     */
    private Long ownerId;

    /**
     * 连接状态: connected, disconnected
     */
    private String status;

    /**
     * 连接配置（JSON）
     */
    private String configJson;

    /**
     * 最后测试时间
     */
    private Date lastTestTime;

    /**
     * 创建时间
     */
    private Date createTime;

    /**
     * 更新时间
     */
    private Date updateTime;

    /**
     * MySQL 数据源配置
     */
    @Data
    public static class MySQLConfig {
        private String host;
        private Integer port;
        private String database;
        private String username;
        private String password;
    }

    /**
     * MCP Server 配置
     */
    @Data
    public static class MCPConfig {
        private String protocol;  // stdio, sse, http
        private String command;
        private String url;
        private Map<String, String> env;
    }

    /**
     * 文件数据源配置
     */
    @Data
    public static class FileConfig {
        private String path;
        private String[] allowedExtensions;
        private Long maxFileSize;
    }
}
