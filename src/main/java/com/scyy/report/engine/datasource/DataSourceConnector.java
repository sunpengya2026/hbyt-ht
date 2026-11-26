package com.scyy.report.engine.datasource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 数据源连接器接口
 *
 * 职责：
 * - 连接各种数据源（数据库、API、文档等）
 * - 执行查询和数据提取
 * - 数据转换和映射
 */
public interface DataSourceConnector {

    /**
     * 获取连接器类型
     *
     * @return 连接器类型
     */
    String getType();

    /**
     * 测试连接
     *
     * @return 是否连接成功
     */
    boolean testConnection();

    /**
     * 执行查询
     *
     * @param query 查询语句
     * @param params 参数
     * @return 查询结果
     */
    QueryResult executeQuery(String query, List<Object> params);

    /**
     * 异步执行查询
     *
     * @param query 查询语句
     * @param params 参数
     * @return 异步查询结果
     */
    CompletableFuture<QueryResult> executeQueryAsync(String query, List<Object> params);

    /**
     * 提取数据
     *
     * @param config 数据提取配置
     * @return 提取的数据
     */
    Map<String, Object> extractData(ExtractionConfig config);

    /**
     * 批量提取数据
     *
     * @param configs 提取配置列表
     * @return 提取的数据映射
     */
    Map<String, Map<String, Object>> extractBatch(List<ExtractionConfig> configs);

    /**
     * 连接器配置
     */
    record ConnectorConfig(
        String name,
        String type,
        Map<String, String> connectionParams,
        Map<String, String> authParams
    ) {}

    /**
     * 查询结果
     */
    record QueryResult(
        boolean success,
        List<Map<String, Object>> rows,
        List<String> columns,
        long totalRows,
        long queryTimeMs,
        String errorMessage
    ) {}

    /**
     * 数据提取配置
     */
    record ExtractionConfig(
        String targetField,
        String sourceQuery,
        List<Object> params,
        DataTransform transform
    ) {}

    /**
     * 数据转换
     */
    record DataTransform(
        String type,
        Map<String, Object> params
    ) {}
}
