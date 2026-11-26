package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.AnnotationInfo;
import com.scyy.report.engine.service.AnnotationService;
import com.scyy.report.engine.service.GeologicalExtractionService;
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
 * 地质设计智能提取控制器
 * 从工程设计文档提取数据，根据地质设计模板生成地质设计文档
 */
@Slf4j
@RestController
@RequestMapping("/v1/geological-extraction")
@Api(tags = "地质设计智能提取")
public class GeologicalExtractionController {

    @Autowired
    private GeologicalExtractionService geologicalExtractionService;

    @Autowired
    private AnnotationService annotationService;

    /**
     * 获取支持的提取字段列表
     */
    @GetMapping("/fields")
    @ApiOperation("获取支持的提取字段")
    public ApiResponse<List<Map<String, Object>>> getSupportedFields() {
        List<Map<String, Object>> fields = geologicalExtractionService.getSupportedFields();
        return ApiResponse.success(fields);
    }

    /**
     * 智能提取并生成地质设计文档
     *
     * @param engineeringDoc 工程设计文档（必填）
     * @param geologicalDoc  地质设计模板（必填）
     * @param wellName       井名（可选）
     */
    @PostMapping("/extract-and-generate")
    @ApiOperation("智能提取并生成地质设计文档")
    public ResponseEntity<byte[]> extractAndGenerate(
            @RequestParam("engineeringDoc") MultipartFile engineeringDoc,
            @RequestParam("geologicalDoc") MultipartFile geologicalDoc,
            @RequestParam(value = "wellName", required = false, defaultValue = "") String wellName) {

        log.info("========== 开始智能提取 ==========");
        log.info("工程设计文档: {}", engineeringDoc.getOriginalFilename());
        log.info("地质设计模板: {}", geologicalDoc.getOriginalFilename());

        try {
            // 1. 读取地质设计模板的批注
            List<AnnotationInfo> annotations = annotationService.readAnnotations(geologicalDoc);
            log.info("读取到 {} 条批注", annotations.size());

            // 2. 执行智能提取
            GeologicalExtractionService.ExtractionResult result =
                    geologicalExtractionService.extractFromDocuments(engineeringDoc, geologicalDoc, annotations);

            log.info("提取结果: {} 条字段, {} 个缺失", result.getItems().size(), result.getMissingFields().size());

            // 3. 生成地质设计文档
            byte[] documentBytes = geologicalExtractionService.generateGeologicalDocument(result, geologicalDoc);

            // 4. 构建文件名
            String fileName = (result.getWellName() != null ? result.getWellName() : "未知井") + "_地质设计.docx";

            // 5. 返回文档
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
            headers.setContentDispositionFormData("attachment", java.net.URLEncoder.encode(fileName, "UTF-8"));

            return ResponseEntity.ok().headers(headers).body(documentBytes);

        } catch (Exception e) {
            log.error("智能提取失败", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 仅执行提取，返回提取结果
     */
    @PostMapping("/extract-only")
    @ApiOperation("仅执行提取，返回提取结果（不生成文档）")
    public ApiResponse<GeologicalExtractionService.ExtractionResult> extractOnly(
            @RequestParam("engineeringDoc") MultipartFile engineeringDoc,
            @RequestParam("geologicalDoc") MultipartFile geologicalDoc) {

        log.info("========== 仅执行提取 ==========");
        log.info("工程设计文档: {}", engineeringDoc.getOriginalFilename());
        log.info("地质设计模板: {}", geologicalDoc.getOriginalFilename());

        try {
            // 1. 读取地质设计模板的批注
            List<AnnotationInfo> annotations = annotationService.readAnnotations(geologicalDoc);
            log.info("读取到 {} 条批注", annotations.size());

            // 2. 执行智能提取
            GeologicalExtractionService.ExtractionResult result =
                    geologicalExtractionService.extractFromDocuments(engineeringDoc, geologicalDoc, annotations);

            log.info("提取结果: {} 条字段, {} 个缺失", result.getItems().size(), result.getMissingFields().size());

            return ApiResponse.success(result);

        } catch (Exception e) {
            log.error("智能提取失败", e);
            return ApiResponse.error("提取失败: " + e.getMessage());
        }
    }

    /**
     * 预览提取结果
     */
    @GetMapping("/preview")
    @ApiOperation("预览提取结果")
    public ApiResponse<Map<String, Object>> previewResult(
            @RequestParam("engineeringDocName") String engineeringDocName,
            @RequestParam("geologicalDocName") String geologicalDocName) {

        log.info("预览提取结果: {} -> {}", engineeringDocName, geologicalDocName);

        // 返回预览信息
        return ApiResponse.success(Map.of(
                "engineeringDoc", engineeringDocName,
                "geologicalDoc", geologicalDocName,
                "supportedFields", geologicalExtractionService.getSupportedFields().size(),
                "message", "请上传文档以执行提取"
        ));
    }
}
