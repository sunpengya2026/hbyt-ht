package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.service.ExtractionRuleAnalyzerService;
import com.scyy.report.engine.service.ExtractionRuleAnalyzerService.RuleAnalysisResult;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * 智能提取规则分析控制器
 */
@Slf4j
@RestController
@RequestMapping("/v1/extraction-rules")
@Api(tags = "提取规则分析")
public class ExtractionRuleController {

    @Autowired
    private ExtractionRuleAnalyzerService ruleAnalyzerService;

    /**
     * 分析两个文档并生成提取规则
     */
    @PostMapping("/analyze")
    @ApiOperation("分析文档并生成提取规则")
    public ApiResponse<RuleAnalysisResult> analyzeDocuments(
            @RequestParam("engineeringDoc") MultipartFile engineeringDoc,
            @RequestParam("geologicalDoc") MultipartFile geologicalDoc,
            @RequestParam(value = "saveRule", defaultValue = "true") boolean saveRule) {

        log.info("========== 规则分析请求 ==========");
        log.info("工程设计文档: {}", engineeringDoc.getOriginalFilename());
        log.info("地质设计文档: {}", geologicalDoc.getOriginalFilename());
        log.info("保存规则: {}", saveRule);

        try {
            RuleAnalysisResult result = ruleAnalyzerService.analyzeAndGenerateRules(
                    engineeringDoc, geologicalDoc, saveRule);
            return ApiResponse.success(result);
        } catch (Exception e) {
            log.error("规则分析失败", e);
            return ApiResponse.error("规则分析失败: " + e.getMessage());
        }
    }

    /**
     * 获取所有保存的规则
     */
    @GetMapping("/list")
    @ApiOperation("获取所有保存的提取规则")
    public ApiResponse<List<RuleAnalysisResult>> getAllRules() {
        try {
            List<RuleAnalysisResult> rules = ruleAnalyzerService.getAllRules();
            return ApiResponse.success(rules);
        } catch (Exception e) {
            log.error("获取规则列表失败", e);
            return ApiResponse.error("获取规则列表失败: " + e.getMessage());
        }
    }

    /**
     * 获取单个规则详情
     */
    @GetMapping("/{ruleId}")
    @ApiOperation("获取规则详情")
    public ApiResponse<RuleAnalysisResult> getRule(@PathVariable String ruleId) {
        try {
            RuleAnalysisResult rule = ruleAnalyzerService.loadRule(ruleId);
            return ApiResponse.success(rule);
        } catch (Exception e) {
            log.error("获取规则详情失败", e);
            return ApiResponse.error("获取规则详情失败: " + e.getMessage());
        }
    }

    /**
     * 使用指定规则提取数据
     */
    @PostMapping("/extract/{ruleId}")
    @ApiOperation("使用指定规则提取数据")
    public ApiResponse<Map<String, String>> extractWithRule(
            @PathVariable String ruleId,
            @RequestParam("sourceDoc") MultipartFile sourceDoc) {

        log.info("========== 使用规则提取 ==========");
        log.info("规则ID: {}", ruleId);
        log.info("源文档: {}", sourceDoc.getOriginalFilename());

        try {
            RuleAnalysisResult rule = ruleAnalyzerService.loadRule(ruleId);
            Map<String, String> extractedData = ruleAnalyzerService.extractWithRules(sourceDoc, rule);
            return ApiResponse.success(extractedData);
        } catch (Exception e) {
            log.error("规则提取失败", e);
            return ApiResponse.error("规则提取失败: " + e.getMessage());
        }
    }

    /**
     * 删除规则
     */
    @DeleteMapping("/{ruleId}")
    @ApiOperation("删除提取规则")
    public ApiResponse<Void> deleteRule(@PathVariable String ruleId) {
        try {
            ruleAnalyzerService.deleteRule(ruleId);
            return ApiResponse.success(null);
        } catch (Exception e) {
            log.error("删除规则失败", e);
            return ApiResponse.error("删除规则失败: " + e.getMessage());
        }
    }
}
