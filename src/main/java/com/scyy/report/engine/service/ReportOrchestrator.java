package com.scyy.report.engine.service;

import com.scyy.report.engine.model.ReportRequest;
import com.scyy.report.engine.model.ReportGenerationResult;

/**
 * 报告编排器接口
 *
 * 职责：
 * - 接收用户请求，解析报告生成需求
 * - 协调各组件工作流程
 * - 管理任务调度和状态追踪
 * - 处理异常和回退逻辑
 */
public interface ReportOrchestrator {

    /**
     * 生成报告
     *
     * @param request 报告生成请求
     * @return 报告生成结果
     */
    ReportGenerationResult generateReport(ReportRequest request);

    /**
     * 异步生成报告
     *
     * @param request 报告生成请求
     * @return 任务ID，用于查询进度
     */
    String generateReportAsync(ReportRequest request);

    /**
     * 获取任务状态
     *
     * @param taskId 任务ID
     * @return 任务状态
     */
    TaskStatus getTaskStatus(String taskId);

    /**
     * 取消任务
     *
     * @param taskId 任务ID
     * @return 是否成功取消
     */
    boolean cancelTask(String taskId);

    /**
     * 获取生成的报告
     *
     * @param reportId 报告ID
     * @param format 输出格式
     * @return 报告文件路径
     */
    String getReport(String reportId, String format);

    /**
     * 任务状态
     */
    record TaskStatus(
        String taskId,
        String status,
        int progress,
        String currentStep,
        String errorMessage
    ) {}
}
