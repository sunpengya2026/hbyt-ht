package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.AnnotationInfo;
import com.scyy.report.engine.service.StreamingExtractionService;
import com.scyy.report.engine.service.StreamingExtractionService.SectionExtractionResult;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 流式文档提取控制器
 * 支持按章节分步提取，边提取边返回
 */
@Slf4j
@RestController
@RequestMapping("/v1/streaming-extraction")
@Api(tags = "流式文档提取")
public class StreamingExtractionController {

    @Autowired
    private StreamingExtractionService streamingService;

    /**
     * 获取文档章节列表
     */
    @PostMapping("/sections")
    @ApiOperation("获取文档章节列表")
    public ApiResponse<Map<String, Object>> getSections(
            @RequestParam("sourceDoc") MultipartFile sourceDoc) {

        log.info("========== 获取文档章节列表 ==========");
        log.info("源文档: {}", sourceDoc.getOriginalFilename());

        try {
            List<String> sections = streamingService.getDocumentSections(sourceDoc);
            log.info("章节数量: {}", sections.size());

            Map<String, Object> result = new HashMap<>();
            result.put("totalSections", sections.size());
            result.put("sections", sections);

            return ApiResponse.success(result);

        } catch (Exception e) {
            log.error("获取章节列表失败", e);
            return ApiResponse.error("获取章节列表失败: " + e.getMessage());
        }
    }

    /**
     * 从指定章节提取内容
     */
    @PostMapping("/extract-section")
    @ApiOperation("从指定章节提取内容")
    public ApiResponse<SectionExtractionResult> extractSection(
            @RequestParam("sourceDoc") MultipartFile sourceDoc,
            @RequestParam("sectionIndex") int sectionIndex) {

        log.info("========== 从章节提取内容 ==========");
        log.info("章节索引: {}", sectionIndex);

        try {
            // 获取所有章节
            List<String> sections = streamingService.getDocumentSections(sourceDoc);

            if (sectionIndex < 0 || sectionIndex >= sections.size()) {
                return ApiResponse.error("章节索引超出范围");
            }

            String sectionName = sections.get(sectionIndex);
            Map<String, String> allSections = streamingService.readSourceDocumentSections(sourceDoc);
            String sectionContent = allSections.get(sectionName);

            // 读取模板批注
            List<AnnotationInfo> annotations = streamingService.readTemplateAnnotations(sourceDoc);

            // 执行提取
            SectionExtractionResult result = streamingService.extractFromSection(
                    sectionName, sectionContent, annotations, allSections);

            // 设置进度
            result.setProgress((sectionIndex + 1) * 100 / sections.size());
            result.setMessage("已提取 " + (sectionIndex + 1) + "/" + sections.size() + " 个章节");

            if (sectionIndex == sections.size() - 1) {
                result.setCompleted(true);
            } else {
                result.setCompleted(false);
            }

            return ApiResponse.success(result);

        } catch (Exception e) {
            log.error("章节提取失败", e);
            return ApiResponse.error("章节提取失败: " + e.getMessage());
        }
    }

    /**
     * 一次性提取所有章节
     */
    @PostMapping("/extract-all")
    @ApiOperation("一次性提取所有章节内容")
    public ApiResponse<Map<String, Object>> extractAll(
            @RequestParam("sourceDoc") MultipartFile sourceDoc,
            @RequestParam("templateDoc") MultipartFile templateDoc) {

        log.info("========== 提取所有章节内容 ==========");
        log.info("源文档: {}", sourceDoc.getOriginalFilename());

        try {
            // 获取所有章节
            List<String> sectionNames = streamingService.getDocumentSections(sourceDoc);
            Map<String, String> allSections = streamingService.readSourceDocumentSections(sourceDoc);
            List<AnnotationInfo> annotations = streamingService.readTemplateAnnotations(templateDoc);

            Map<String, Object> result = new HashMap<>();
            result.put("totalSections", sectionNames.size());
            result.put("wellName", extractWellName(allSections));

            // 提取每个章节的内容
            List<Map<String, Object>> sectionsData = new java.util.ArrayList<>();
            int index = 0;
            for (String sectionName : sectionNames) {
                String sectionContent = allSections.get(sectionName);
                SectionExtractionResult sectionResult = streamingService.extractFromSection(
                        sectionName, sectionContent, annotations, allSections);

                Map<String, Object> sectionData = new HashMap<>();
                sectionData.put("index", index);
                sectionData.put("name", sectionName);
                sectionData.put("content", sectionContent);
                sectionData.put("extractedFields", sectionResult.getExtractedFields());
                sectionData.put("extractedContent", sectionResult.getExtractedContent());
                sectionData.put("progress", (index + 1) * 100 / sectionNames.size());

                sectionsData.add(sectionData);
                index++;
            }

            result.put("sections", sectionsData);

            return ApiResponse.success(result);

        } catch (Exception e) {
            log.error("提取所有章节失败", e);
            return ApiResponse.error("提取失败: " + e.getMessage());
        }
    }

    /**
     * 提取井名
     */
    private String extractWellName(Map<String, String> sections) {
        if (!sections.isEmpty()) {
            String firstTitle = sections.keySet().iterator().next();
            java.util.regex.Pattern p = java.util.regex.Pattern.compile("[\\u4e00-\\u9fa5]+[\\u4e00-\\u9fa5a-zA-Z0-9]+井");
            java.util.regex.Matcher m = p.matcher(firstTitle);
            if (m.find()) {
                return m.group();
            }
        }
        return "未知井";
    }
}
