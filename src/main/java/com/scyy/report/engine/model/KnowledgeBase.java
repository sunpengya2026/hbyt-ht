package com.scyy.report.engine.model;

import lombok.Data;
import java.util.List;

/**
 * 知识库实体
 */
@Data
public class KnowledgeBase {
    /**
     * 知识库ID
     */
    private String kbId;

    /**
     * 知识库名称
     */
    private String name;

    /**
     * 描述
     */
    private String description;

    /**
     * 图标
     */
    private String icon;

    /**
     * 文档数量
     */
    private Integer documentCount;

    /**
     * 类型
     */
    private String type;
}
