package com.scyy.report.engine.model;

import lombok.Data;
import java.util.Map;

/**
 * 报告模板定义
 */
@Data
public class ReportTemplate {

    /**
     * 模板ID
     */
    private String templateId;

    /**
     * 模板名称
     */
    private String name;

    /**
     * 模板类型
     */
    private String type;

    /**
     * 模板版本
     */
    private String version;

    /**
     * 章节列表
     */
    private java.util.List<Section> sections;

    /**
     * 模板元数据
     */
    private Map<String, Object> metadata;

    /**
     * 章节定义
     */
    @Data
    public static class Section {
        /**
         * 章节ID
         */
        private String sectionId;

        /**
         * 章节标题
         */
        private String title;

        /**
         * 章节级别（1=一级, 2=二级, ...）
         */
        private int level;

        /**
         * 章节内容模板
         */
        private String contentTemplate;

        /**
         * 子章节
         */
        private java.util.List<Section> children;

        /**
         * 关联的数据源
         */
        private String dataSource;

        /**
         * 关联的知识库分类
         */
        private String knowledgeCategory;

        /**
         * 是否必填
         */
        private boolean required;
    }
}
