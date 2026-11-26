package com.scyy.report.engine.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;

/**
 * 提取结果实体
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ExtractionResult {
    /**
     * 字段名称
     */
    private String fieldName;

    /**
     * 提取内容
     */
    private String content;

    /**
     * 数据来源
     */
    private String source;

    /**
     * 来源标签
     */
    private String sourceTag;

    /**
     * 置信度
     */
    private Double confidence;

    /**
     * 提取时间
     */
    private Long extractTime;

    /**
     * 文件ID（用于下载原始文件）
     */
    private String fileId;

    /**
     * 旧版构造函数（兼容知识库提取）
     */
    public ExtractionResult(String fieldName, String content, String source, String sourceTag, Double confidence, Long extractTime) {
        this.fieldName = fieldName;
        this.content = content;
        this.source = source;
        this.sourceTag = sourceTag;
        this.confidence = confidence;
        this.extractTime = extractTime;
        this.fileId = null;
    }
}
