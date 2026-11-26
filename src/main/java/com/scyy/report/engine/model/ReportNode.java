package com.scyy.report.engine.model;

import lombok.Data;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * 动态节点实体
 */
@Data
public class ReportNode {

    private Long id;

    /**
     * 所属报告ID
     */
    private Long reportId;

    /**
     * 节点名称
     */
    private String name;

    /**
     * 节点类型: mysql, mcp, file, knowledge
     */
    private String nodeType;

    /**
     * 数据源ID
     */
    private Long dataSourceId;

    /**
     * 数据源类型
     */
    private String sourceType;

    /**
     * 数据源配置
     */
    private List<SourceConfig> sources;

    /**
     * 输出格式: paragraph, number, list, table, chart
     */
    private String outputFormat;

    /**
     * 查询步骤描述
     */
    private String querySteps;

    /**
     * 原始内容（用于对比验证）
     */
    private String originalContent;

    /**
     * 节点状态: idle, ready, running, completed, failed
     */
    private String status;

    /**
     * 节点排序
     */
    private Integer sortOrder;

    /**
     * 创建时间
     */
    private Date createTime;

    /**
     * 更新时间
     */
    private Date updateTime;

    /**
     * 执行结果
     */
    private String result;

    /**
     * 执行耗时（毫秒）
     */
    private Long executionTime;

    /**
     * 数据源配置
     */
    @Data
    public static class SourceConfig {
        /**
         * 数据源类型
         */
        private String type;

        /**
         * 数据源ID
         */
        private String sourceId;

        /**
         * 关联的表/工具/文件
         */
        private List<String> references;

        /**
         * 自定义SQL或查询条件
         */
        private String query;
    }
}
