package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.ConflictInfo;
import com.scyy.report.engine.model.FracturingExtractionResult;
import com.scyy.report.engine.model.Well;
import com.scyy.report.engine.service.FracturingExtractionService;
import com.scyy.report.engine.service.WellService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * 压裂文档自动生成控制器
 * 提供压裂设计文档的智能提取、冲突检测和文档生成功能
 */
@Slf4j
@RestController
@RequestMapping("/v1/fracturing-extraction")
@Api(tags = "压裂文档自动生成")
public class FracturingExtractionController {

    @Autowired
    private FracturingExtractionService fracturingExtractionService;

    @Autowired
    private WellService wellService;

    /**
     * 获取支持的提取字段列表
     */
    @GetMapping("/fields")
    @ApiOperation("获取支持的压裂文档提取字段")
    public ApiResponse<List<Map<String, Object>>> getSupportedFields() {
        List<Map<String, Object>> fields = fracturingExtractionService.getSupportedFields();
        return ApiResponse.success(fields);
    }

    /**
     * 仅执行提取，返回提取结果（不生成文档）
     *
     * @param fracturingDoc 压裂设计文档（必填）
     * @param wellName     井号（可选，用于知识库关联）
     */
    @PostMapping("/extract-only")
    @ApiOperation("仅执行提取，返回提取结果（不生成文档）")
    public ApiResponse<FracturingExtractionResult> extractOnly(
            @RequestParam("fracturingDoc") MultipartFile fracturingDoc,
            @RequestParam(value = "wellName", required = false, defaultValue = "") String wellName) {

        log.info("========== 压裂文档提取 ==========");
        log.info("压裂文档: {}", fracturingDoc.getOriginalFilename());
        log.info("井号: {}", wellName);

        try {
            FracturingExtractionResult result = fracturingExtractionService.extractFromDocument(fracturingDoc, wellName);

            log.info("提取结果: 总字段={}, 已确认={}, 待处理={}, 冲突={}",
                    result.getTotalFields(),
                    result.getConfirmedFields(),
                    result.getPendingFields(),
                    result.getConflictFields());

            return ApiResponse.success(result);

        } catch (Exception e) {
            log.error("压裂文档提取失败", e);
            return ApiResponse.error("提取失败: " + e.getMessage());
        }
    }

    /**
     * 提取并生成压裂文档
     *
     * @param fracturingDoc 压裂设计文档（必填）
     * @param wellName     井号（可选，用于知识库关联）
     */
    @PostMapping("/extract-and-generate")
    @ApiOperation("提取并生成压裂文档")
    public ResponseEntity<byte[]> extractAndGenerate(
            @RequestParam("fracturingDoc") MultipartFile fracturingDoc,
            @RequestParam(value = "wellName", required = false, defaultValue = "") String wellName) {

        log.info("========== 压裂文档提取并生成 ==========");
        log.info("压裂文档: {}", fracturingDoc.getOriginalFilename());
        log.info("井号: {}", wellName);

        try {
            // 1. 执行提取
            FracturingExtractionResult result = fracturingExtractionService.extractFromDocument(fracturingDoc, wellName);

            log.info("提取完成: 总字段={}, 已确认={}, 待处理={}, 冲突={}",
                    result.getTotalFields(),
                    result.getConfirmedFields(),
                    result.getPendingFields(),
                    result.getConflictFields());

            // 2. 生成文档
            byte[] documentBytes = fracturingExtractionService.generateFracturingDocument(result);

            // 3. 构建文件名
            String fileName = (result.getWellName() != null ? result.getWellName() : "未知井") + "_压裂工程设计.docx";

            // 4. 返回文档
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
            headers.setContentDispositionFormData("attachment", java.net.URLEncoder.encode(fileName, "UTF-8"));

            return ResponseEntity.ok().headers(headers).body(documentBytes);

        } catch (Exception e) {
            log.error("压裂文档提取并生成失败", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 检测文档冲突
     *
     * @param fracturingDoc 压裂设计文档
     * @param wellName     井号（可选）
     */
    @PostMapping("/conflict-check")
    @ApiOperation("检测文档中的数据冲突")
    public ApiResponse<List<ConflictInfo>> checkConflicts(
            @RequestParam("fracturingDoc") MultipartFile fracturingDoc,
            @RequestParam(value = "wellName", required = false, defaultValue = "") String wellName) {

        log.info("========== 冲突检测 ==========");
        log.info("压裂文档: {}", fracturingDoc.getOriginalFilename());

        try {
            FracturingExtractionResult result = fracturingExtractionService.extractFromDocument(fracturingDoc, wellName);
            return ApiResponse.success(result.getConflicts());

        } catch (Exception e) {
            log.error("冲突检测失败", e);
            return ApiResponse.error("冲突检测失败: " + e.getMessage());
        }
    }

    /**
     * 预览提取结果
     */
    @GetMapping("/preview")
    @ApiOperation("预览提取结果")
    public ApiResponse<Map<String, Object>> previewResult(
            @RequestParam("documentName") String documentName) {

        log.info("预览提取结果: {}", documentName);

        return ApiResponse.success(Map.of(
                "documentName", documentName,
                "supportedFields", fracturingExtractionService.getSupportedFields().size(),
                "message", "请上传压裂设计文档以执行提取"
        ));
    }

    /**
     * 获取井列表（用于左侧展示）
     *
     * @param keyword 搜索关键字（可选）
     * @param page 页码（默认1）
     * @param pageSize 每页数量（默认20）
     */
    @GetMapping("/wells")
    @ApiOperation("获取井列表")
    public ApiResponse<Map<String, Object>> getWellList(
            @RequestParam(value = "keyword", required = false, defaultValue = "") String keyword,
            @RequestParam(value = "page", required = false, defaultValue = "1") int page,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") int pageSize) {

        log.info("========== 获取井列表 ==========");
        log.info("关键字: {}, 页码: {}, 每页: {}", keyword, page, pageSize);

        try {
            Map<String, Object> result = wellService.getWellList(keyword, page, pageSize);
            return ApiResponse.success(result);
        } catch (Exception e) {
            log.error("获取井列表失败", e);
            return ApiResponse.error("获取井列表失败: " + e.getMessage());
        }
    }

    /**
     * 根据井号获取井信息
     *
     * @param wellId 井ID
     */
    @GetMapping("/wells/{wellId}")
    @ApiOperation("获取井详情")
    public ApiResponse<Well> getWellById(@PathVariable String wellId) {

        log.info("========== 获取井详情 ==========");
        log.info("井ID: {}", wellId);

        try {
            Well well = wellService.getWellById(wellId);
            if (well == null) {
                return ApiResponse.error("井不存在");
            }
            return ApiResponse.success(well);
        } catch (Exception e) {
            log.error("获取井详情失败", e);
            return ApiResponse.error("获取井详情失败: " + e.getMessage());
        }
    }
}
