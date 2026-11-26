package com.scyy.report.engine.agent;

import com.scyy.report.engine.agent.Agent.*;
import com.scyy.report.engine.core.ContentGenerator;
import com.scyy.report.engine.rag.RAGSystem;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import java.util.*;

/**
 * 写作代理 - 负责内容撰写和优化
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WritingAgent implements Agent {

    private final ContentGenerator contentGenerator;
    private final RAGSystem ragSystem;

    @Override
    public AgentResponse execute(AgentTask task) {
        log.info("WritingAgent executing task: {}", task.taskId());

        try {
            String content = generateContent(task);

            return new AgentResponse(
                task.taskId(),
                true,
                content,
                Map.of(
                    "word_count", content.length(),
                    "generated_at", System.currentTimeMillis()
                ),
                Collections.emptyList()
            );

        } catch (Exception e) {
            log.error("WritingAgent execution failed", e);
            return new AgentResponse(
                task.taskId(),
                false,
                null,
                Map.of("error", e.getMessage()),
                Collections.emptyList()
            );
        }
    }

    @Override
    public Plan plan(String objective) {
        return new Plan(
            UUID.randomUUID().toString(),
            List.of(
                new PlanStep(1, "PREPARE_CONTEXT", "准备写作上下文",
                    Map.of(), List.of()),
                new PlanStep(2, "RETRIEVE_KNOWLEDGE", "检索相关知识",
                    Map.of(), List.of("1")),
                new PlanStep(3, "WRITE_DRAFT", "撰写初稿",
                    Map.of(), List.of("1", "2")),
                new PlanStep(4, "OPTIMIZE_CONTENT", "优化内容",
                    Map.of(), List.of("3"))
            ),
            Map.of("estimated_time", 120),
            List.of()
        );
    }

    @Override
    public void learnFromFeedback(Feedback feedback) {
        log.info("WritingAgent received feedback: {}", feedback.type());
    }

    /**
     * 生成内容
     */
    private String generateContent(AgentTask task) {
        Map<String, Object> context = task.context();

        // 获取相关知识
        List<RAGSystem.KnowledgeChunk> knowledgeChunks =
            ragSystem.retrieve(
                task.objective(),
                new RAGSystem.RetrievalOptions(5, 0.7, null, null)
            );

        // 构建上下文
        StringBuilder knowledgeContext = new StringBuilder();
        for (RAGSystem.KnowledgeChunk chunk : knowledgeChunks) {
            knowledgeContext.append(chunk.content()).append("\n\n");
        }

        // 生成内容
        ContentGenerator.SectionContext sectionContext = new ContentGenerator.SectionContext(
            (String) context.getOrDefault("section_id", "unknown"),
            (String) context.getOrDefault("section_title", task.objective()),
            (String) context.getOrDefault("section_type", "general"),
            context,
            knowledgeChunks.stream().map(RAGSystem.KnowledgeChunk::chunkId).toList(),
            "professional",
            Map.of()
        );

        ContentGenerator.GeneratedContent generated =
            contentGenerator.generateSection(sectionContext);

        return generated.content();
    }
}
