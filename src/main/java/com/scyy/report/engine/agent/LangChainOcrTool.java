package com.scyy.report.engine.agent;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.scyy.report.engine.service.OcrService;
import com.scyy.report.engine.util.MultipartFileUtil;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

/**
 * LangChain4j OCR 工具
 * 集成到 LangChain4j Agent 系统中，支持 LLM Function Calling
 */
@Slf4j
@Component
public class LangChainOcrTool {

    @Autowired
    private OcrService ocrService;

    /**
     * OCR 识别工具
     * LLM 会自动识别何时需要调用此工具
     *
     * @param imageBase64 图片的 Base64 编码
     * @param filename     文件名（包含扩展名）
     * @param description   图片内容描述
     * @return 识别结果
     */
    @Tool(name = "ocr_image", value = "识别图片中的文字内容。当文档中包含扫描件、截图、照片等图片，且需要提取其中的文字信息时使用。")
    public String recognizeImageText(
            String imageBase64,
            String filename,
            String description
    ) {
        log.info("LLM 调用 OCR 工具 - 图片: {}, 描述: {}", filename, description);

        try {
            // Base64 转 MultipartFile
            MultipartFile file = MultipartFileUtil.createFromBase64(imageBase64, filename);

            // 执行 OCR
            OcrService.OcrResult result = ocrService.recognizeText(file);

            if (result.isSuccess()) {
                StringBuilder sb = new StringBuilder();
                sb.append("图片识别成功！\n");
                sb.append("文件名: ").append(filename).append("\n");
                sb.append("识别行数: ").append(result.getLines().size()).append("\n");
                sb.append("平均置信度: ").append(String.format("%.2f", result.getAverageConfidence())).append("\n");
                sb.append("\n识别内容:\n");
                sb.append(result.getFullText());

                log.info("OCR 识别成功: {} 行文字", result.getLines().size());
                return sb.toString();
            } else {
                return "图片识别失败: " + result.getErrorMessage();
            }

        } catch (Exception e) {
            log.error("OCR 工具执行失败: {}", e.getMessage(), e);
            return "图片识别失败: " + e.getMessage();
        }
    }

    /**
     * 批量 OCR 识别
     */
    @Tool(name = "ocr_batch", value = "批量识别多张图片中的文字内容。当需要同时处理多张图片时使用。")
    public String recognizeBatchImages(
            String imageBase64List,
            String descriptions
    ) {
        log.info("LLM 调用批量 OCR 工具");

        // 解析 JSON 格式的图片列表
        // 格式: [{"base64": "...", "filename": "xxx.jpg", "description": "..."}]

        try {
            JSONArray images = JSONArray.parseArray(imageBase64List);

            if (images == null || images.isEmpty()) {
                return "没有图片需要识别";
            }

            StringBuilder results = new StringBuilder();
            results.append("批量识别完成，共 ").append(images.size()).append(" 张图片:\n\n");

            int successCount = 0;
            int failCount = 0;

            for (int i = 0; i < images.size(); i++) {
                JSONObject img = images.getJSONObject(i);
                String base64 = img.getString("base64");
                String filename = img.getString("filename");
                String desc = img.getString("description");

                try {
                    MultipartFile file = MultipartFileUtil.createFromBase64(base64, filename);

                    OcrService.OcrResult result = ocrService.recognizeText(file);

                    results.append("【").append(i + 1).append("】").append(filename).append("\n");
                    if (result.isSuccess()) {
                        results.append("识别行数: ").append(result.getLines().size()).append("\n");
                        results.append("内容: ").append(result.getFullText().substring(0,
                                Math.min(200, result.getFullText().length()))).append("\n\n");
                        successCount++;
                    } else {
                        results.append("识别失败: ").append(result.getErrorMessage()).append("\n\n");
                        failCount++;
                    }
                } catch (Exception e) {
                    results.append("【").append(i + 1).append("】").append(filename).append(" 处理失败\n\n");
                    failCount++;
                }
            }

            results.append("汇总: 成功 ").append(successCount).append(" 张, 失败 ").append(failCount).append(" 张");
            return results.toString();

        } catch (Exception e) {
            log.error("批量 OCR 执行失败: {}", e.getMessage());
            return "批量识别失败: " + e.getMessage();
        }
    }

    /**
     * 提取图片中的结构化数据
     */
    @Tool(name = "ocr_extract_structured", value = "从图片中提取结构化数据。当图片包含表格、表单、证件等需要提取特定字段时使用。")
    public String extractStructuredFromImage(
            String imageBase64,
            String filename,
            String dataType,
            String requiredFields
    ) {
        log.info("LLM 调用结构化提取工具 - 类型: {}, 字段: {}", dataType, requiredFields);

        try {
            MultipartFile file = MultipartFileUtil.createFromBase64(imageBase64, filename);

            // 根据数据类型构建提取规则
            StringBuilder prompt = new StringBuilder();
            prompt.append("请从以下图片中提取 ").append(dataType).append(" 的以下字段：\n");
            prompt.append(requiredFields).append("\n\n");

            // 先 OCR 识别
            OcrService.OcrResult ocrResult = ocrService.recognizeText(file);

            if (!ocrResult.isSuccess()) {
                return "图片识别失败: " + ocrResult.getErrorMessage();
            }

            prompt.append("识别内容:\n").append(ocrResult.getFullText());

            // 这里可以进一步调用 LLM 提取结构化数据
            // 简化版本直接返回识别的文本
            return "已识别内容:\n" + ocrResult.getFullText();

        } catch (Exception e) {
            log.error("结构化提取失败: {}", e.getMessage());
            return "提取失败: " + e.getMessage();
        }
    }
}
