package com.scyy.report.engine.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 压裂文档提取结果模型
 */
@Data
public class FracturingExtractionResult {

    /**
     * 井号
     */
    private String wellName;

    /**
     * 区块
     */
    private String block;

    /**
     * 层位
     */
    private String formation;

    /**
     * 施工井段
     */
    private String wellSection;

    /**
     * 施工井段数值（用于冲突检测）
     */
    private String wellSectionValue;

    /**
     * 井控级别
     */
    private String wellControlLevel;

    /**
     * 类型（常规压裂/大型压裂等）
     */
    private String fracturingType;

    /**
     * 委托单位
     */
    private String clientUnit;

    /**
     * 设计单位
     */
    private String designUnit;

    /**
     * 完成日期
     */
    private String completionDate;

    /**
     * 提取的字段列表
     */
    private List<ExtractionItem> items;

    /**
     * 冲突信息列表
     */
    private List<ConflictInfo> conflicts;

    /**
     * 未提取到的必填字段
     */
    private List<String> missingFields;

    /**
     * 警告信息
     */
    private List<String> warnings;

    /**
     * 总字段数
     */
    private int totalFields;

    /**
     * 已确认字段数
     */
    private int confirmedFields;

    /**
     * 待处理字段数
     */
    private int pendingFields;

    /**
     * 冲突字段数
     */
    private int conflictFields;

    public FracturingExtractionResult() {
        this.items = new ArrayList<>();
        this.conflicts = new ArrayList<>();
        this.missingFields = new ArrayList<>();
        this.warnings = new ArrayList<>();
    }

    /**
     * 提取项内部类
     */
    @Data
    public static class ExtractionItem {
        /**
         * 字段名
         */
        private String fieldName;

        /**
         * 字段Key
         */
        private String fieldKey;

        /**
         * 提取的值
         */
        private String fieldValue;

        /**
         * 来源章节
         */
        private String sourceSection;

        /**
         * 置信度：高/中/低
         */
        private String confidence;

        /**
         * 提取方式：auto/manual/llm
         */
        private String extractionMethod;

        /**
         * 状态：confirmed/pending/conflict
         */
        private String status;

        public ExtractionItem() {
        }

        public ExtractionItem(String fieldKey, String fieldName, String fieldValue, String confidence, String extractionMethod) {
            this.fieldKey = fieldKey;
            this.fieldName = fieldName;
            this.fieldValue = fieldValue;
            this.confidence = confidence;
            this.extractionMethod = extractionMethod;
            this.status = fieldValue != null && !fieldValue.isEmpty() ? "confirmed" : "pending";
        }
    }

    /**
     * 添加提取项并更新统计
     */
    public void addItem(ExtractionItem item) {
        if (this.items == null) {
            this.items = new ArrayList<>();
        }
        this.items.add(item);
        this.totalFields++;

        if (item.getStatus() == null) {
            if (item.getFieldValue() != null && !item.getFieldValue().isEmpty()) {
                item.setStatus("confirmed");
                this.confirmedFields++;
            } else {
                item.setStatus("pending");
                this.pendingFields++;
            }
        } else if ("confirmed".equals(item.getStatus())) {
            this.confirmedFields++;
        } else if ("pending".equals(item.getStatus())) {
            this.pendingFields++;
        } else if ("conflict".equals(item.getStatus())) {
            this.conflictFields++;
        }
    }

    /**
     * 添加冲突并更新相关项状态
     */
    public void addConflict(ConflictInfo conflict) {
        if (this.conflicts == null) {
            this.conflicts = new ArrayList<>();
        }
        this.conflicts.add(conflict);

        // 更新对应字段的状态为冲突
        if (this.items != null) {
            for (ExtractionItem item : this.items) {
                if (conflict.getFieldName().equals(item.getFieldName())) {
                    item.setStatus("conflict");
                    this.confirmedFields = Math.max(0, this.confirmedFields - 1);
                    this.conflictFields++;
                    break;
                }
            }
        }
    }
}
