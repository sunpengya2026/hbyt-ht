package com.scyy.report.engine.agent;

import java.util.Map;
import java.util.List;

/**
 * 智能代理接口
 *
 * 职责：
 * - 自主决策报告生成策略
 * - 处理复杂嵌套任务
 * - 多步骤推理和规划
 * - 异常情况自主处理
 */
public interface Agent {

    /**
     * 执行任务
     *
     * @param task 任务
     * @return 执行结果
     */
    AgentResponse execute(AgentTask task);

    /**
     * 制定执行计划
     *
     * @param objective 目标
     * @return 执行计划
     */
    Plan plan(String objective);

    /**
     * 从反馈中学习
     *
     * @param feedback 反馈
     */
    void learnFromFeedback(Feedback feedback);

    /**
     * 代理任务
     */
    record AgentTask(
        String taskId,
        String type,
        String objective,
        Map<String, Object> context,
        List<Constraint> constraints
    ) {}

    /**
     * 代理响应
     */
    record AgentResponse(
        String taskId,
        boolean success,
        String result,
        Map<String, Object> metadata,
        List<AgentTask> followUpTasks
    ) {}

    /**
     * 执行计划
     */
    record Plan(
        String planId,
        List<PlanStep> steps,
        Map<String, Object> estimatedCost,
        List<String> assumptions
    ) {}

    /**
     * 计划步骤
     */
    record PlanStep(
        int stepNumber,
        String action,
        String description,
        Map<String, Object> parameters,
        List<String> dependencies
    ) {}

    /**
     * 反馈
     */
    record Feedback(
        String taskId,
        FeedbackType type,
        String content,
        Map<String, Object> details
    ) {}

    /**
     * 约束
     */
    record Constraint(
        String type,
        String description,
        Object value
    ) {}

    /**
     * 反馈类型
     */
    enum FeedbackType {
        APPROVAL,
        REJECTION,
        REVISION,
        ERROR
    }
}
