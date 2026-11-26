package com.scyy.report.engine.service;

import com.scyy.report.engine.feign.OcrServiceClient;
import com.scyy.report.engine.feign.OcrServiceClient.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.PostConstruct;
import java.util.*;
import java.util.stream.Collectors;

/**
 * OCR 文字识别服务
 * 集成 PaddleOCR 进行文档文字识别
 */
@Slf4j
@Service
public class OcrService {

    @Autowired
    private OcrServiceClient ocrServiceClient;

    @Value("${ocr.service.enabled:false}")
    private boolean ocrEnabled;

    private boolean serviceAvailable = false;

    @PostConstruct
    public void init() {
        checkServiceAvailability();
    }

    /**
     * 检查 OCR 服务可用性
     */
    public void checkServiceAvailability() {
        try {
            OcrHealthResponse health = ocrServiceClient.health();
            serviceAvailable = "healthy".equals(health.getStatus());
            log.info("OCR 服务状态: {}", serviceAvailable ? "可用" : "不可用");
        } catch (Exception e) {
            serviceAvailable = false;
            log.warn("OCR 服务不可用: {}", e.getMessage());
        }
    }

    /**
     * 判断 OCR 服务是否可用
     */
    public boolean isAvailable() {
        return ocrEnabled && serviceAvailable;
    }

    /**
     * OCR 识别结果
     */
    public static class OcrResult {
        private String filename;
        private String fullText;
        private List<OcrTextLine> lines;
        private double averageConfidence;
        private double processingTime;
        private boolean success;
        private String errorMessage;

        public static OcrResult fromResponse(OcrDocumentResponse response) {
            OcrResult result = new OcrResult();
            result.setFilename(response.getFilename());
            result.setFullText(response.getFullText());
            result.setAverageConfidence(response.getAverageConfidence());
            result.setProcessingTime(response.getProcessingTime());
            result.setSuccess(response.isSuccess());

            result.setLines(response.getResults() == null ? new ArrayList<>() :
                    response.getResults().stream()
                            .map(r -> {
                                OcrTextLine line = new OcrTextLine();
                                line.setText(r.getText());
                                line.setConfidence(r.getConfidence());
                                line.setBbox(r.getBbox());
                                return line;
                            })
                            .collect(Collectors.toList())
            );

            return result;
        }

        public static OcrResult error(String filename, String error) {
            OcrResult result = new OcrResult();
            result.setFilename(filename);
            result.setSuccess(false);
            result.setErrorMessage(error);
            return result;
        }

        // Getters and Setters
        public String getFilename() { return filename; }
        public void setFilename(String filename) { this.filename = filename; }
        public String getFullText() { return fullText; }
        public void setFullText(String fullText) { this.fullText = fullText; }
        public List<OcrTextLine> getLines() { return lines; }
        public void setLines(List<OcrTextLine> lines) { this.lines = lines; }
        public double getAverageConfidence() { return averageConfidence; }
        public void setAverageConfidence(double averageConfidence) { this.averageConfidence = averageConfidence; }
        public double getProcessingTime() { return processingTime; }
        public void setProcessingTime(double processingTime) { this.processingTime = processingTime; }
        public boolean isSuccess() { return success; }
        public void setSuccess(boolean success) { this.success = success; }
        public String getErrorMessage() { return errorMessage; }
        public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    }

    /**
     * 单行识别结果
     */
    public static class OcrTextLine {
        private String text;
        private double confidence;
        private List<List<Double>> bbox;

        public String getText() { return text; }
        public void setText(String text) { this.text = text; }
        public double getConfidence() { return confidence; }
        public void setConfidence(double confidence) { this.confidence = confidence; }
        public List<List<Double>> getBbox() { return bbox; }
        public void setBbox(List<List<Double>> bbox) { this.bbox = bbox; }
    }

    /**
     * 识别图片中的文字
     *
     * @param file 图片文件
     * @return 识别结果
     */
    public OcrResult recognizeText(MultipartFile file) {
        if (!isAvailable()) {
            log.warn("OCR 服务不可用，跳过识别");
            return OcrResult.error(file.getOriginalFilename(), "OCR 服务不可用");
        }

        try {
            log.info("开始 OCR 识别: {}", file.getOriginalFilename());
            OcrDocumentResponse response = ocrServiceClient.ocrDocument(file);
            OcrResult result = OcrResult.fromResponse(response);
            log.info("OCR 识别完成: {} 行文字, 置信度: {}",
                    result.getLines().size(), result.getAverageConfidence());
            return result;
        } catch (Exception e) {
            log.error("OCR 识别失败: {}", e.getMessage(), e);
            return OcrResult.error(file.getOriginalFilename(), e.getMessage());
        }
    }

    /**
     * 批量识别图片
     *
     * @param files 图片文件列表
     * @return 识别结果列表
     */
    public List<OcrResult> recognizeTextBatch(List<MultipartFile> files) {
        if (!isAvailable()) {
            log.warn("OCR 服务不可用，跳过批量识别");
            return files.stream()
                    .map(f -> OcrResult.error(f.getOriginalFilename(), "OCR 服务不可用"))
                    .collect(Collectors.toList());
        }

        try {
            log.info("开始批量 OCR 识别: {} 个文件", files.size());
            OcrBatchResponse response = ocrServiceClient.ocrBatch(files);

            List<OcrResult> results = new ArrayList<>();
            for (BatchResult batchResult : response.getResults()) {
                OcrResult result = new OcrResult();
                result.setFilename(batchResult.getFilename());
                result.setFullText(batchResult.getText());
                result.setSuccess(batchResult.isSuccess());
                results.add(result);
            }

            // 添加错误结果
            if (response.getErrorFiles() != null) {
                for (BatchError error : response.getErrorFiles()) {
                    results.add(OcrResult.error(error.getFilename(), error.getError()));
                }
            }

            log.info("批量 OCR 识别完成: 成功 {} 个, 失败 {} 个",
                    response.getProcessed(), response.getErrors());
            return results;

        } catch (Exception e) {
            log.error("批量 OCR 识别失败: {}", e.getMessage(), e);
            return files.stream()
                    .map(f -> OcrResult.error(f.getOriginalFilename(), e.getMessage()))
                    .collect(Collectors.toList());
        }
    }

    /**
     * 从图片提取结构化文本
     * 结合地质/工程文档的特点，提取关键信息
     */
    public Map<String, String> extractStructuredData(MultipartFile file) {
        OcrResult result = recognizeText(file);
        Map<String, String> extracted = new HashMap<>();

        if (!result.isSuccess() || result.getFullText() == null) {
            return extracted;
        }

        String fullText = result.getFullText();

        // 提取井号
        extractField(fullText, extracted, "井号", "井号[：:]*\\s*([^\\n，,。]+)");
        extractField(fullText, extracted, "目的层", "目的层[：:]*\\s*([^\\n，,。]+)");
        extractField(fullText, extracted, "压裂液量", "压裂液[量：]+([^\\n，,。]+)");
        extractField(fullText, extracted, "加砂量", "加砂[量：]+([^\\n，,。]+)");
        extractField(fullText, extracted, "施工排量", "排量[：:]*\\s*([^\\n，,。]+)");

        return extracted;
    }

    /**
     * 从文本中提取字段值
     */
    private void extractField(String text, Map<String, String> result, String fieldName, String pattern) {
        try {
            java.util.regex.Pattern p = java.util.regex.Pattern.compile(pattern);
            java.util.regex.Matcher m = p.matcher(text);
            if (m.find()) {
                result.put(fieldName, m.group(1).trim());
            }
        } catch (Exception e) {
            log.debug("提取字段 {} 失败: {}", fieldName, e.getMessage());
        }
    }
}
