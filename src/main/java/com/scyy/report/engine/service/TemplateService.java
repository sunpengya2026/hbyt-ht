package com.scyy.report.engine.service;

import com.scyy.report.engine.model.ReportTemplate;

/**
 * 模板服务接口
 *
 * 职责：
 * - 模板的CRUD操作
 * - 模板解析和验证
 * - 模板版本管理
 */
public interface TemplateService {

    /**
     * 获取模板
     *
     * @param templateId 模板ID
     * @return 报告模板
     */
    ReportTemplate getTemplate(String templateId);

    /**
     * 获取模板列表
     *
     * @param type 模板类型
     * @return 模板列表
     */
    java.util.List<ReportTemplate> listTemplates(String type);

    /**
     * 创建模板
     *
     * @param template 模板
     * @return 模板ID
     */
    String createTemplate(ReportTemplate template);

    /**
     * 更新模板
     *
     * @param templateId 模板ID
     * @param template 模板
     */
    void updateTemplate(String templateId, ReportTemplate template);

    /**
     * 删除模板
     *
     * @param templateId 模板ID
     */
    void deleteTemplate(String templateId);

    /**
     * 解析模板
     *
     * @param templateId 模板ID
     * @return 解析后的模板对象
     */
    ReportTemplate parseTemplate(String templateId);

    /**
     * 验证模板
     *
     * @param template 模板
     * @return 验证结果
     */
    ValidationResult validateTemplate(ReportTemplate template);

    /**
     * 验证结果
     */
    record ValidationResult(
        boolean valid,
        java.util.List<String> errors,
        java.util.List<String> warnings
    ) {}
}
