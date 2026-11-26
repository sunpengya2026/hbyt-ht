package com.scyy.report.engine.model;

import lombok.Data;

/**
 * 冲突信息模型
 * 用于记录数据冲突的详细信息
 */
@Data
public class ConflictInfo {

    /**
     * 字段名（如：施工井段）
     */
    private String fieldName;

    /**
     * 第一个值（如：69.5m/7层，明细层相加）
     */
    private String value1;

    /**
     * 第二个值（如：65.3m/7层，表格汇总）
     */
    private String value2;

    /**
     * 冲突原因描述
     */
    private String reason;

    /**
     * 严重程度：high/medium/low
     */
    private String severity;

    /**
     * 冲突来源1的描述
     */
    private String source1;

    /**
     * 冲突来源2的描述
     */
    private String source2;

    public ConflictInfo() {
    }

    public ConflictInfo(String fieldName, String value1, String value2, String reason, String severity) {
        this.fieldName = fieldName;
        this.value1 = value1;
        this.value2 = value2;
        this.reason = reason;
        this.severity = severity;
    }

    public ConflictInfo(String fieldName, String value1, String value2, String reason, String severity,
                       String source1, String source2) {
        this.fieldName = fieldName;
        this.value1 = value1;
        this.value2 = value2;
        this.reason = reason;
        this.severity = severity;
        this.source1 = source1;
        this.source2 = source2;
    }
}
