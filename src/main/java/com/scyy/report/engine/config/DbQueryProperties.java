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
     * 最大返回行数
     */
    private int maxRows = 1000;

    /**
     * SQL生成超时(秒)
     */
    private int sqlGenerateTimeout = 30;

    /**
     * 查询超时(秒)
     */
    private int queryTimeout = 60;

    /**
     * 是否启用危险SQL检测
     *
     * <p>注意语义已变更（安全审计 H-02）：关闭它<b>不是「不做检查」</b>，
     * 而是「禁止 SQL 直执行能力」。原来的 fail-open 行为等于给了一行配置的后门。
     */
    private boolean enableSqlGuard = true;

    /**
     * 是否允许执行原始 SQL（{@code POST /v1/db/sql/execute}）
     *
     * <p>默认 false。只有本地调试、需要临时核查数据时才打开；
     * 生产 profile 下无论如何都会被拒绝（见 DatabaseQueryController）。
     */
    private boolean enableRawSqlExecute = false;

    /**
     * Schema缓存过期时间(分钟)
     */
    private int schemaCacheMinutes = 30;
}
