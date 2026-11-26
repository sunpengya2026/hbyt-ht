package com.scyy.report.engine.service;

import com.scyy.report.engine.model.AnnotationInfo;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xwpf.usermodel.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 地质设计文档智能提取服务（流式版本）
 * 支持按章节分步提取，边提取边返回
 */
@Slf4j
@Service
public class StreamingExtractionService {

    @Autowired
    private AnnotationService annotationService;

    @Autowired
    private LLMService llmService;

    /**
     * 章节提取结果
     */
    public static class SectionExtractionResult {
        private String sectionName;           // 章节名称
        private String sectionContent;       // 章节完整内容
        private String extractedContent;     // 提取的关键内容
        private List<FieldItem> extractedFields; // 提取的字段列表
        private boolean completed;           // 是否完成
        private int progress;               // 进度百分比
        private String message;             // 状态消息

        public String getSectionName() { return sectionName; }
        public void setSectionName(String sectionName) { this.sectionName = sectionName; }
        public String getSectionContent() { return sectionContent; }
        public void setSectionContent(String sectionContent) { this.sectionContent = sectionContent; }
        public String getExtractedContent() { return extractedContent; }
        public void setExtractedContent(String extractedContent) { this.extractedContent = extractedContent; }
        public List<FieldItem> getExtractedFields() { return extractedFields; }
        public void setExtractedFields(List<FieldItem> extractedFields) { this.extractedFields = extractedFields; }
        public boolean isCompleted() { return completed; }
        public void setCompleted(boolean completed) { this.completed = completed; }
        public int getProgress() { return progress; }
        public void setProgress(int progress) { this.progress = progress; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
    }

    /**
     * 字段提取项
     */
    public static class FieldItem {
        private String fieldName;           // 字段名
        private String fieldValue;         // 字段值
        private String confidence;          // 置信度
        private String extractionMethod;    // 提取方式

        public String getFieldName() { return fieldName; }
        public void setFieldName(String fieldName) { this.fieldName = fieldName; }
        public String getFieldValue() { return fieldValue; }
        public void setFieldValue(String fieldValue) { this.fieldValue = fieldValue; }
        public String getConfidence() { return confidence; }
        public void setConfidence(String confidence) { this.confidence = confidence; }
        public String getExtractionMethod() { return extractionMethod; }
        public void setExtractionMethod(String extractionMethod) { this.extractionMethod = extractionMethod; }
    }

    /**
     * 字段提取规则定义
     */
    private static final Map<String, FieldRule> EXTRACTION_RULES = new LinkedHashMap<>();

    static {
        // 基础信息
        EXTRACTION_RULES.put("wellName", new FieldRule("井号", Arrays.asList("井名", "井号", "井名称"), true));
        EXTRACTION_RULES.put("location", new FieldRule("井位坐标", Arrays.asList("井位坐标", "坐标", "位置"), false));
        EXTRACTION_RULES.put("purpose", new FieldRule("目的层", Arrays.asList("目的层", "目的煤层", "目的层位"), true));

        // 地质参数
        EXTRACTION_RULES.put("coalSeamDepth", new FieldRule("煤层埋深", Arrays.asList("煤层埋深", "煤层深度", "深度", "顶板深度", "底板深度"), true));
        EXTRACTION_RULES.put("coalSeamThickness", new FieldRule("煤层厚度", Arrays.asList("煤层厚度", "厚度", "煤层净厚度"), true));
        EXTRACTION_RULES.put("coalSeamStructure", new FieldRule("煤层结构", Arrays.asList("煤层结构", "结构", "夹矸"), false));

        // 压裂设计
        EXTRACTION_RULES.put("fracturingMethod", new FieldRule("压裂方式", Arrays.asList("压裂方式", "压裂工艺", "工艺", "施工工艺"), true));
        EXTRACTION_RULES.put("fluidType", new FieldRule("压裂液类型", Arrays.asList("压裂液类型", "压裂液", "液体类型"), true));
        EXTRACTION_RULES.put("fluidVolume", new FieldRule("入井液量", Arrays.asList("入井液量", "液量", "总液量", "压裂液量"), true));
        EXTRACTION_RULES.put("sandVolume", new FieldRule("加砂量", Arrays.asList("加砂量", "砂量", "支撑剂量"), true));
        EXTRACTION_RULES.put("pumpRate", new FieldRule("施工排量", Arrays.asList("施工排量", "排量", "泵注排量"), true));
    }

    public static class FieldRule {
        private String targetField;
        private List<String> sourceKeywords;
        private boolean required;

        public FieldRule(String targetField, List<String> sourceKeywords, boolean required) {
            this.targetField = targetField;
            this.sourceKeywords = sourceKeywords;
            this.required = required;
        }

        public String getTargetField() { return targetField; }
        public List<String> getSourceKeywords() { return sourceKeywords; }
        public boolean isRequired() { return required; }
    }

    /**
     * 读取源文档内容（按章节）
     * 返回 <章节名称, 章节内容> 的有序映射
     */
    public LinkedHashMap<String, String> readSourceDocumentSections(MultipartFile sourceDoc) throws Exception {
        LinkedHashMap<String, String> sections = new LinkedHashMap<>();
        StringBuilder currentContent = new StringBuilder();
        String currentTitle = "文档开头";

        try (InputStream is = sourceDoc.getInputStream();
             XWPFDocument document = new XWPFDocument(is)) {

            for (IBodyElement element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph) {
                    XWPFParagraph paragraph = (XWPFParagraph) element;
                    String text = paragraph.getText().trim();

                    if (text.isEmpty()) {
                        currentContent.append("\n");
                        continue;
                    }

                    int headingLevel = getHeadingLevel(paragraph);

                    if (headingLevel > 0) {
                        // 保存上一个章节
                        if (currentContent.length() > 0) {
                            sections.put(currentTitle, currentContent.toString().trim());
                        }
                        // 开始新章节
                        currentTitle = text;
                        currentContent = new StringBuilder();
                    } else {
                        currentContent.append(text).append("\n");
                    }
                }
            }

            // 保存最后一个章节
            if (currentContent.length() > 0) {
                sections.put(currentTitle, currentContent.toString().trim());
            }
        }

        return sections;
    }

    private int getHeadingLevel(XWPFParagraph paragraph) {
        String style = paragraph.getStyle();
        if (style == null) {
            if (paragraph.getRuns().isEmpty()) return 0;
            XWPFRun run = paragraph.getRuns().get(0);
            if (run.getCTR().getRPr() != null && run.getCTR().getRPr().sizeOfBArray() > 0) {
                String text = paragraph.getText();
                if (text.length() < 50 && (text.matches("^[一二三四五六七八九十]+、.*") ||
                        text.matches("^第[一二三四五六七八九十]+.*") ||
                        text.matches("^\\d+\\.\\s.*"))) {
                    return 1;
                }
            }
            return 0;
        }

        if (style.contains("Heading1") || style.equals("1") || style.contains("标题1")) return 1;
        if (style.contains("Heading2") || style.equals("2") || style.contains("标题2")) return 2;
        if (style.contains("Heading3") || style.equals("3") || style.contains("标题3")) return 3;

        return 0;
    }

    /**
     * 从指定章节提取内容
     * 返回包含提取结果的章节对象
     */
    public SectionExtractionResult extractFromSection(String sectionName, String sectionContent,
                                                     List<AnnotationInfo> annotations,
                                                     Map<String, String> allSections) {
        SectionExtractionResult result = new SectionExtractionResult();
        result.setSectionName(sectionName);
        result.setSectionContent(sectionContent);
        result.setExtractedFields(new ArrayList<>());

        // 在当前章节中提取字段
        List<FieldItem> extractedFields = new ArrayList<>();
        StringBuilder extractedContent = new StringBuilder();

        for (Map.Entry<String, FieldRule> entry : EXTRACTION_RULES.entrySet()) {
            FieldRule rule = entry.getValue();

            // 检查关键词是否在本章节中
            for (String keyword : rule.getSourceKeywords()) {
                if (sectionContent.contains(keyword) || sectionName.contains(keyword)) {
                    // 提取值
                    String value = extractValueFromContent(keyword, sectionContent);
                    if (value != null) {
                        FieldItem item = new FieldItem();
                        item.setFieldName(rule.getTargetField());
                        item.setFieldValue(value);
                        item.setConfidence("高");
                        item.setExtractionMethod("auto");
                        extractedFields.add(item);

                        // 添加到提取内容摘要
                        extractedContent.append("【").append(rule.getTargetField()).append("】").append(value).append("\n");
                    }
                    break;
                }
            }
        }

        result.setExtractedFields(extractedFields);
        result.setExtractedContent(extractedContent.toString());

        // 截取章节内容的前500字符作为预览
        String preview = sectionContent;
        if (preview.length() > 500) {
            preview = preview.substring(0, 500) + "...";
        }
        result.setSectionContent(preview);

        return result;
    }

    /**
     * 从内容中提取值
     */
    private String extractValueFromContent(String keyword, String content) {
        String[] patterns = {
                keyword + "[：:]*\\s*([^\n，,。]+)",
                keyword + "\\s+([^\n，,。]+)",
                keyword + "\\s{2,}([^\n，,。]+)"
        };

        for (String pattern : patterns) {
            Pattern p = Pattern.compile(pattern);
            Matcher m = p.matcher(content);
            if (m.find()) {
                String value = m.group(1).trim();
                value = value.replaceAll("[【】\\[\\]]", "").trim();
                if (!value.isEmpty() && value.length() < 500) {
                    return value;
                }
            }
        }

        // 尝试匹配数值（带单位）
        String numberPattern = keyword + "[：:]*\\s*([\\d.]+\\s*[a-zA-Zμ%m³m³/min米段个mD]*)";
        Pattern p = Pattern.compile(numberPattern);
        Matcher m = p.matcher(content);
        if (m.find()) {
            return m.group(1).trim();
        }

        return null;
    }

    /**
     * 获取文档章节列表
     */
    public List<String> getDocumentSections(MultipartFile sourceDoc) throws Exception {
        LinkedHashMap<String, String> sections = readSourceDocumentSections(sourceDoc);
        return new ArrayList<>(sections.keySet());
    }

    /**
     * 读取模板文档的批注
     */
    public List<AnnotationInfo> readTemplateAnnotations(MultipartFile templateDoc) {
        try {
            return annotationService.readAnnotations(templateDoc);
        } catch (Exception e) {
            log.warn("读取模板批注失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }
}
