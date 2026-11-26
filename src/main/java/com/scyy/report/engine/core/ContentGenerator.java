package com.scyy.report.engine.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 内容生成器
 */
@Slf4j
@Component
public class ContentGenerator {

    /**
     * 章节上下文
     */
    public record SectionContext(
        String sectionId,
        String sectionTitle,
        String sectionType,
        Map<String, Object> context,
        List<String> knowledgeChunkIds,
        String style,
        Map<String, Object> metadata
    ) {}

    /**
     * 生成的内容
     */
    public record GeneratedContent(
        String content,
        String sectionId,
        Map<String, Object> metadata
    ) {}

    /**
     * 生成章节内容
     */
    public GeneratedContent generateSection(SectionContext context) {
        log.info("Generating section: {} ({})", context.sectionTitle(), context.sectionId());

        StringBuilder content = new StringBuilder();

        // 根据章节类型生成不同内容
        switch (context.sectionType()) {
            case "data_collection":
                content.append(generateDataCollectionSection(context));
                break;
            case "design_basis":
                content.append(generateDesignBasisSection(context));
                break;
            case "solution":
                content.append(generateSolutionSection(context));
                break;
            case "preparation":
                content.append(generatePreparationSection(context));
                break;
            case "steps":
                content.append(generateStepsSection(context));
                break;
            case "cautions":
                content.append(generateCautionsSection(context));
                break;
            case "appendices":
                content.append(generateAppendicesSection(context));
                break;
            default:
                content.append(generateGeneralSection(context));
        }

        return new GeneratedContent(
            content.toString(),
            context.sectionId(),
            Map.of("generated_at", System.currentTimeMillis())
        );
    }

    /**
     * 生成数据采集章节
     */
    private String generateDataCollectionSection(SectionContext context) {
        return String.format("""
            ## %s

            ### 1.1 数据采集概述
            本章节介绍数据采集的具体内容和步骤。

            ### 1.2 数据来源
            - 井口数据
            - 历史数据库
            - 实时监测数据

            ### 1.3 数据采集方法
            1. 数据抽取
            2. 数据清洗
            3. 数据转换
            4. 数据加载

            ### 1.4 数据质量控制
            确保采集数据的准确性、完整性和一致性。
            """, context.sectionTitle());
    }

    /**
     * 生成设计依据章节
     */
    private String generateDesignBasisSection(SectionContext context) {
        return String.format("""
            ## %s

            ### 2.1 设计原则
            遵循安全、高效、环保的设计原则。

            ### 2.2 法规标准
            - 国家标准
            - 行业规范
            - 企业标准

            ### 2.3 设计参数
            根据实际工况确定设计参数。
            """, context.sectionTitle());
    }

    /**
     * 生成解决方案章节
     */
    private String generateSolutionSection(SectionContext context) {
        return String.format("""
            ## %s

            ### 3.1 方案概述
            提出具体的技术解决方案。

            ### 3.2 技术路线
            采用先进可靠的技术路线。

            ### 3.3 方案优势
            - 技术先进
            - 安全可靠
            - 经济合理
            """, context.sectionTitle());
    }

    /**
     * 生成准备工作章节
     */
    private String generatePreparationSection(SectionContext context) {
        return String.format("""
            ## %s

            ### 4.1 设备准备
            - 主设备
            - 辅助设备
            - 监测仪器

            ### 4.2 人员准备
            - 技术团队
            - 操作人员
            - 安全人员

            ### 4.3 场地准备
            确保作业场地满足要求。
            """, context.sectionTitle());
    }

    /**
     * 生成操作步骤章节
     */
    private String generateStepsSection(SectionContext context) {
        return String.format("""
            ## %s

            ### 5.1 步骤一
            第一步操作内容...

            ### 5.2 步骤二
            第二步操作内容...

            ### 5.3 步骤三
            第三步操作内容...

            ### 5.4 质量检验
            每步完成后进行质量检验。
            """, context.sectionTitle());
    }

    /**
     * 生成注意事项章节
     */
    private String generateCautionsSection(SectionContext context) {
        return String.format("""
            ## %s

            ### 6.1 安全注意事项
            - 严格遵守安全规程
            - 佩戴防护装备
            - 设置安全警示

            ### 6.2 技术注意事项
            - 控制关键参数
            - 监测运行状态
            - 及时处理异常

            ### 6.3 环保注意事项
            - 防止环境污染
            - 废弃物处理
            - 生态保护
            """, context.sectionTitle());
    }

    /**
     * 生成附图附表章节
     */
    private String generateAppendicesSection(SectionContext context) {
        return String.format("""
            ## %s

            ### 附录A 附图清单
            1. 工艺流程图
            2. 设备布置图
            3. 仪表控制图

            ### 附录B 附表清单
            1. 设备材料表
            2. 技术参数表
            3. 检测记录表
            """, context.sectionTitle());
    }

    /**
     * 生成通用章节
     */
    private String generateGeneralSection(SectionContext context) {
        return String.format("""
            ## %s

            %s

            ### 内容说明
            本章节详细介绍相关内容。

            ### 关键要点
            - 要点1
            - 要点2
            - 要点3
            """,
            context.sectionTitle(),
            context.context().getOrDefault("description", "")
        );
    }
}
