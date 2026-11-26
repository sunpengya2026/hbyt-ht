package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.service.OcrService;
import com.scyy.report.engine.service.OcrService.OcrResult;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/**
 * OCR 文字识别控制器
 * 提供文档图片文字识别接口
 */
@Slf4j
@RestController
@RequestMapping("/v1/ocr")
@Api(tags = "OCR文字识别")
public class OcrController {

    @Autowired
    private OcrService ocrService;

    /**
     * 检查 OCR 服务状态
     */
    @GetMapping("/status")
    @ApiOperation("检查OCR服务状态")
    public ApiResponse<Map<String, Object>> checkStatus() {
        boolean available = ocrService.isAvailable();
        return ApiResponse.success(Map.of(
                "available", available,
                "service", "PaddleOCR",
                "message", available ? "服务正常" : "服务不可用"
        ));
    }

    /**
     * 识别图片中的文字
     */
    @PostMapping("/recognize")
    @ApiOperation("识别图片文字")
    public ApiResponse<OcrResult> recognizeText(
            @RequestParam("file") MultipartFile file) {

        log.info("========== OCR 文字识别请求 ==========");
        log.info("文件名: {}", file.getOriginalFilename());
        log.info("文件大小: {} bytes", file.getSize());

        try {
            if (!ocrService.isAvailable()) {
                return ApiResponse.error("OCR 服务不可用，请检查服务配置");
            }

            OcrResult result = ocrService.recognizeText(file);

            if (result.isSuccess()) {
                return ApiResponse.success(result);
            } else {
                return ApiResponse.error(result.getErrorMessage());
            }

        } catch (Exception e) {
            log.error("OCR 识别失败: {}", e.getMessage(), e);
            return ApiResponse.error("OCR 识别失败: " + e.getMessage());
        }
    }

    /**
     * 批量识别图片
     */
    @PostMapping("/recognize-batch")
    @ApiOperation("批量识别图片文字")
    public ApiResponse<List<OcrResult>> recognizeTextBatch(
            @RequestParam("files") List<MultipartFile> files) {

        log.info("========== OCR 批量识别请求 ==========");
        log.info("文件数量: {}", files.size());

        try {
            if (!ocrService.isAvailable()) {
                return ApiResponse.error("OCR 服务不可用，请检查服务配置");
            }

            List<OcrResult> results = ocrService.recognizeTextBatch(files);
            return ApiResponse.success(results);

        } catch (Exception e) {
            log.error("批量 OCR 识别失败: {}", e.getMessage(), e);
            return ApiResponse.error("批量 OCR 识别失败: " + e.getMessage());
        }
    }

    /**
     * 从图片提取结构化数据
     */
    @PostMapping("/extract")
    @ApiOperation("提取结构化数据")
    public ApiResponse<Map<String, String>> extractStructuredData(
            @RequestParam("file") MultipartFile file) {

        log.info("========== OCR 结构化数据提取 ==========");

        try {
            if (!ocrService.isAvailable()) {
                return ApiResponse.error("OCR 服务不可用，请检查服务配置");
            }

            Map<String, String> extracted = ocrService.extractStructuredData(file);
            return ApiResponse.success(extracted);

        } catch (Exception e) {
            log.error("结构化数据提取失败: {}", e.getMessage(), e);
            return ApiResponse.error("数据提取失败: " + e.getMessage());
        }
    }
}
