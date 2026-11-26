package com.scyy.report.engine.rule;

import java.util.Map;
import java.util.List;

/**
 * 规则引擎接口
 *
 * 职责：
 * - 管理报告生成规则
 * - 执行数据验证和转换
 * - 应用业务逻辑约束
 * - 定义章节生成规则
 */
public interface RuleEngine {

    /**
     * 验证数据
     *
     * @param data 待验证数据
     * @return 验证结果
     */
    ValidationResult validate(Map<String, Object> data);

    /**
     * 应用规则
     *
     * @param sectionType 章节类型
     * @param data 输入数据
     * @return 处理后的数据
     */
    Map<String, Object> applyRules(String sectionType, Map<String, Object> data);

    /**
     * 检查条件
     *
     * @param ruleId 规则ID
     * @param context 上下文
     * @return 是否满足条件
     */
    boolean checkCondition(String ruleId, Map<String, Object> context);

    /**
     * 执行规则脚本
     *
     * @param ruleScript 规则脚本
     * @param context 上下文
     * @return 执行结果
     */
    Object executeRule(String ruleScript, Map<String, Object> context);

    /**
     * 获取规则列表
     *
     * @param category 规则分类
     * @return 规则列表
     */
    List<Rule> getRules(String category);

    /**
     * 加载规则文件
     *
     * @param ruleFile 规则文件路径
     */
    void loadRules(String ruleFile);

    /**
     * 规则定义
     */
    record Rule(
        String id,
        String name,
        String category,
        String type,
        String condition,
        String action,
        int priority
    ) {}

    /**
     * 验证结果
     */
    record ValidationResult(
        boolean valid,
        List<ValidationError> errors,
        List<String> warnings
    ) {}

    /**
     * 验证错误
     */
    record ValidationError(
        String field,
        String ruleId,
        String message,
        Object invalidValue
    ) {}
}
