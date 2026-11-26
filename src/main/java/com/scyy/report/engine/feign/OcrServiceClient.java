package com.scyy.report.engine.feign;

import lombok.Data;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * OCR 服务 Feign 客户端
 * 调用 PaddleOCR 服务进行文字识别
 */
@FeignClient(name = "paddle-ocr-service", url = "${ocr.service.url:http://localhost:8088}")
public interface OcrServiceClient {

    /**
     * 文档文字识别
     *
     * @param file 图片文件
     * @return OCR 识别结果
     */
    @PostMapping(value = "/ocr/document", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    OcrDocumentResponse ocrDocument(@RequestPart("file") MultipartFile file);

    /**
     * 批量文档识别
     *
     * @param files 图片文件列表
     * @return 批量识别结果
     */
    @PostMapping(value = "/ocr/batch", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    OcrBatchResponse ocrBatch(@RequestPart("file") List<MultipartFile> files);

    /**
     * 健康检查
     */
    @GetMapping("/health")
    OcrHealthResponse health();

    /**
     * 服务信息
     */
    @GetMapping("/info")
    OcrInfoResponse info();

    // ========== 响应对象 ==========

    @Data
    class OcrDocumentResponse {
        private boolean success;
        private String filename;
        private int totalLines;
        private String fullText;
        private double averageConfidence;
        private double processingTime;
        private List<OcrLineResult> results;
    }

    @Data
    class OcrLineResult {
        private String text;
        private double confidence;
        private List<List<Double>> bbox;
    }

    @Data
    class OcrBatchResponse {
        private boolean success;
        private int totalFiles;
        private int processed;
        private int errors;
        private double processingTime;
        private List<BatchResult> results;
        private List<BatchError> errorFiles;
    }

    @Data
    class BatchResult {
        private String filename;
        private boolean success;
        private int lines;
        private String text;
    }

    @Data
    class BatchError {
        private String filename;
        private boolean success;
        private String error;
    }

    @Data
    class OcrHealthResponse {
        private String status;
        private String service;
        private String version;
    }

    @Data
    class OcrInfoResponse {
        private String service;
        private String version;
        private String ocrEngine;
        private List<String> supportedFormats;
        private String language;
    }
}
