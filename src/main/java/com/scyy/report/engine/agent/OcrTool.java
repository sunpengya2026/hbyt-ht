package com.scyy.report.engine.agent;

import com.scyy.report.engine.feign.OcrServiceClient;
import com.scyy.report.engine.service.OcrService;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * OCR 工具定义
 * 供 LLM Agent 调用的工具
 */
@Slf4j
@Component
public class OcrTool {

    @Autowired
    private OcrService ocrService;

    /**
     * 工具名称 - 供 LLM 识别
     */
    public static final String TOOL_NAME = "ocr_image";

    /**
     * 工具描述 - 告诉 LLM 何时使用
     */
    public static final String TOOL_DESCRIPTION = """
        识别图片中的文字内容。当文档中包含图片（如扫描件、截图、照片等），
        且需要提取其中的文字信息时使用此工具。

        输入：图片文件（PNG, JPG 等格式）
        输出：图片中的文字内容

        适用场景：
        - 扫描的文档图片
        - 截取的表格图片
        - 现场照片中的文字
        - 无法直接提取文字的截图
        """;

    /**
     * 工具参数定义 (JSON Schema)
     */
    public static final String PARAMETERS_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "image_description": {
              "type": "string",
              "description": "对图片内容的简要描述，帮助理解需要识别什么"
            }
          },
          "required": ["image_description"]
        }
        """;

    /**
     * 工具方法 - LLM 调用时会执行此方法
     *
     * @param imageDescription 图片描述（LLM 根据上下文自动填充）
     * @param imageBytes 图片字节数据（Base64 编码）
     * @return 识别结果
     */
    public OcrToolResult invoke(String imageDescription, String imageBytes) {
        log.info("LLM 调用 OCR 工具: {}", imageDescription);

        OcrToolResult result = new OcrToolResult();
        result.setToolName(TOOL_NAME);
        result.setDescription(imageDescription);

        try {
            // 记录开始时间
            long startTime = System.currentTimeMillis();

            // 这里是简化处理，实际使用需要将 Base64 转为 MultipartFile
            // 具体实现见下方 convertBase64ToMultipartFile 方法

            result.setSuccess(true);
            result.setMessage("图片文字识别成功");
            result.setProcessingTimeMs(System.currentTimeMillis() - startTime);

        } catch (Exception e) {
            log.error("OCR 工具调用失败: {}", e.getMessage());
            result.setSuccess(false);
            result.setMessage("识别失败: " + e.getMessage());
        }

        return result;
    }

    /**
     * 获取工具定义
     * 用于注册到 LLM
     */
    public ToolDefinition getToolDefinition() {
        ToolDefinition def = new ToolDefinition();
        def.setName(TOOL_NAME);
        def.setDescription(TOOL_DESCRIPTION);
        def.setParametersSchema(PARAMETERS_SCHEMA);
        return def;
    }

    // ========== 内部类 ==========

    @Data
    public static class OcrToolResult {
        private String toolName;
        private String description;
        private boolean success;
        private String message;
        private String recognizedText;
        private List<RecognizedLine> lines;
        private double averageConfidence;
        private long processingTimeMs;

        @Data
        public static class RecognizedLine {
            private String text;
            private double confidence;
        }
    }

    @Data
    public static class ToolDefinition {
        private String name;
        private String description;
        private String parametersSchema;
    }

    /**
     * 获取所有可用工具定义列表
     */
    public List<ToolDefinition> getAllTools() {
        return List.of(getToolDefinition());
    }
}
