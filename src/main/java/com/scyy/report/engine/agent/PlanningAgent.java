package com.scyy.report.engine.agent;

import com.scyy.report.engine.agent.Agent.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import java.util.*;

/**
 * 规划代理 - 负责任务分解和执行计划制定
 */
@Slf4j
@Component
public class PlanningAgent implements Agent {

    @Override
    public AgentResponse execute(AgentTask task) {
        log.info("PlanningAgent executing task: {}", task.taskId());

        Plan plan = plan(task.objective());

        return new AgentResponse(
            task.taskId(),
            true,
            "Plan created: " + plan.planId(),
            Map.of("plan", plan),
            generateFollowUpTasks(plan)
        );
    }

    @Override
    public Plan plan(String objective) {
        log.info("Planning agent creating plan for objective: {}", objective);

        List<PlanStep> steps = new ArrayList<>();

        // 任务类型识别
        if (objective.contains("压裂") && objective.contains("设计")) {
            steps.addAll(createFracturingDesignPlan(objective));
        } else if (objective.contains("钻井")) {
            steps.addAll(createDrillingDesignPlan(objective));
        } else {
            steps.addAll(createDefaultPlan(objective));
        }

        return new Plan(
            UUID.randomUUID().toString(),
            steps,
            Map.of("estimated_time", steps.size() * 60, "complexity", steps.size()),
            List.of("数据源可用", "模板存在", "LLM服务正常")
        );
    }

    @Override
    public void learnFromFeedback(Feedback feedback) {
        log.info("PlanningAgent received feedback: {}", feedback.type());
        // 后续实现：基于反馈调整计划策略
    }

    /**
     * 创建压裂设计计划
     */
    private List<PlanStep> createFracturingDesignPlan(String objective) {
        return List.of(
            new PlanStep(1, "DATA_COLLECTION", "数据采集",
                Map.of("data_sources", List.of("well_data_db", "historical_db")),
                List.of()),

            new PlanStep(2, "KNOWLEDGE_RETRIEVAL", "知识检索",
                Map.of("categories", List.of("压裂目的", "设计依据", "安全规范")),
                List.of("1")),

            new PlanStep(3, "CONTENT_GENERATION", "生成基础数据章节",
                Map.of("section_id", "section_1"),
                List.of("1")),

            new PlanStep(4, "CONTENT_GENERATION", "生成设计依据章节",
                Map.of("section_id", "section_2"),
                List.of("2", "3")),

            new PlanStep(5, "CONTENT_GENERATION", "生成压裂方案章节",
                Map.of("section_id", "section_3"),
                List.of("4")),

            new PlanStep(6, "CONTENT_GENERATION", "生成准备和步骤章节",
                Map.of("sections", List.of("section_4", "section_5", "section_6", "section_7")),
                List.of("5")),

            new PlanStep(7, "CONTENT_GENERATION", "生成注意事项章节",
                Map.of("section_id", "section_8"),
                List.of("6")),

            new PlanStep(8, "CONTENT_GENERATION", "生成附图附表",
                Map.of("section_id", "section_9"),
                List.of("7")),

            new PlanStep(9, "QUALITY_CHECK", "质量审核",
                Map.of("check_items", List.of("数据准确性", "格式规范性", "内容完整性")),
                List.of("8")),

            new PlanStep(10, "DOCUMENT_OUTPUT", "文档输出",
                Map.of("formats", List.of("DOCX", "PDF")),
                List.of("9"))
        );
    }

    /**
     * 创建钻井设计计划
     */
    private List<PlanStep> createDrillingDesignPlan(String objective) {
        return List.of(
            new PlanStep(1, "DATA_COLLECTION", "数据采集",
                Map.of("data_sources", List.of("well_data_db")),
                List.of()),

            new PlanStep(2, "KNOWLEDGE_RETRIEVAL", "知识检索",
                Map.of("categories", List.of("钻井规范", "地质数据")),
                List.of("1")),

            new PlanStep(3, "CONTENT_GENERATION", "生成钻井设计章节",
                Map.of("sections", List.of("section_1", "section_2", "section_3")),
                List.of("1", "2")),

            new PlanStep(4, "QUALITY_CHECK", "质量审核",
                Map.of(),
                List.of("3")),

            new PlanStep(5, "DOCUMENT_OUTPUT", "文档输出",
                Map.of("formats", List.of("DOCX", "PDF")),
                List.of("4"))
        );
    }

    /**
     * 创建默认计划
     */
    private List<PlanStep> createDefaultPlan(String objective) {
        return List.of(
            new PlanStep(1, "DATA_COLLECTION", "数据采集",
                Map.of(),
                List.of()),

            new PlanStep(2, "CONTENT_GENERATION", "生成报告内容",
                Map.of(),
                List.of("1")),

            new PlanStep(3, "DOCUMENT_OUTPUT", "文档输出",
                Map.of("formats", List.of("DOCX")),
                List.of("2"))
        );
    }

    /**
     * 根据计划生成后续任务
     */
    private List<AgentTask> generateFollowUpTasks(Plan plan) {
        List<AgentTask> followUpTasks = new ArrayList<>();

        for (PlanStep step : plan.steps()) {
            followUpTasks.add(new AgentTask(
                step.action() + "_" + step.stepNumber(),
                step.action(),
                step.description(),
                step.parameters(),
                List.of()
            ));
        }

        return followUpTasks;
    }
}
