package com.scyy.report.engine.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.Map;

/**
 * 报告生成结果
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReportGenerationResult {

    /**
     * 报告ID
     */
    private String reportId;

    /**
     * 任务ID
     */
    private String taskId;

    /**
     * 生成状态
     */
    private GenerationStatus status;

    /**
     * 生成的报告内容（JSON格式的章节数据）
     */
    private Map<String, Object> content;

    /**
     * 输出文件路径
     */
    private Map<String, String> outputFiles;

    /**
     * 错误信息
     */
    private String errorMessage;

    /**
     * 生成耗时（毫秒）
     */
    private Long duration;

    /**
     * 生成状态枚举
     */
    public enum GenerationStatus {
        PENDING,
        PROCESSING,
        COMPLETED,
        FAILED
    }
}
