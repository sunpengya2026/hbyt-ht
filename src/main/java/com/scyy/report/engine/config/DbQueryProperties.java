package com.scyy.report.engine.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 数据库查询配置属性
 */
@Data
@Component
@ConfigurationProperties(prefix = "db-query")
public class DbQueryProperties {

    /**
     * SQL生成超时(秒)
     */
    private int sqlGenerateTimeout = 30;

    /** 是否启用带语法检查的 SQL 生成。 */
    private boolean enableSqlGuard = true;

    /**
     * Schema缓存过期时间(分钟)
     */
    private int schemaCacheMinutes = 30;
}
