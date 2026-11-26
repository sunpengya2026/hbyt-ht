package com.scyy.report.engine.model;

import lombok.Data;
import java.util.List;
import java.util.Map;

/**
 * 报告生成请求
 */
@Data
public class ReportRequest {

    /**
     * 报告类型
     */
    private String reportType;

    /**
     * 模板ID
     */
    private String templateId;

    /**
     * 业务ID（如井号、项目ID等）
     */
    private String businessId;

    /**
     * 数据源配置列表
     */
    private List<DataSourceConfig> dataSources;

    /**
     * 输出格式
     */
    private List<OutputFormat> outputFormats;

    /**
     * 扩展参数
     */
    private Map<String, Object> options;

    /**
     * 数据源配置
     */
    @Data
    public static class DataSourceConfig {
        private String name;
        private DataSourceType type;
        private String query;
        private List<Object> params;
        private Map<String, String> config;
    }

    /**
     * 数据源类型
     */
    public enum DataSourceType {
        DATABASE,
        API,
        DOCUMENT,
        VECTOR_DB,
        FILE
    }

    /**
     * 输出格式
     */
    public enum OutputFormat {
        DOCX,
        PDF,
        HTML,
        MARKDOWN
    }
}
