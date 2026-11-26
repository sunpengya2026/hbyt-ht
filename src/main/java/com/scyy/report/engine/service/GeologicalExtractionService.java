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
 * 地质设计文档智能提取服务
 * 从工程设计文档提取数据，根据地质设计模板和批注生成地质设计文档
 */
@Slf4j
@Service
public class GeologicalExtractionService {

    @Autowired
    private AnnotationService annotationService;

    @Autowired
    private LLMService llmService;

    /**
     * 提取结果
     */
    public static class ExtractionItem {
        private String fieldName;      // 字段名（如：目的层、煤层厚度）
        private String fieldValue;     // 提取的值
        private String sourceSection;  // 来源章节
        private String confidence;      // 置信度
        private String extractionMethod; // 提取方式：auto/manual/llm

        public String getFieldName() { return fieldName; }
        public void setFieldName(String fieldName) { this.fieldName = fieldName; }
        public String getFieldValue() { return fieldValue; }
        public void setFieldValue(String fieldValue) { this.fieldValue = fieldValue; }
        public String getSourceSection() { return sourceSection; }
        public void setSourceSection(String sourceSection) { this.sourceSection = sourceSection; }
        public String getConfidence() { return confidence; }
        public void setConfidence(String confidence) { this.confidence = confidence; }
        public String getExtractionMethod() { return extractionMethod; }
        public void setExtractionMethod(String extractionMethod) { this.extractionMethod = extractionMethod; }
    }

    /**
     * 提取结果包装
     */
    public static class ExtractionResult {
        private String wellName;              // 井名
        private List<ExtractionItem> items;   // 提取的字段列表
        private List<String> missingFields;   // 未提取到的字段
        private List<String> warnings;        // 警告信息

        public String getWellName() { return wellName; }
        public void setWellName(String wellName) { this.wellName = wellName; }
        public List<ExtractionItem> getItems() { return items; }
        public void setItems(List<ExtractionItem> items) { this.items = items; }
        public List<String> getMissingFields() { return missingFields; }
        public void setMissingFields(List<String> missingFields) { this.missingFields = missingFields; }
        public List<String> getWarnings() { return warnings; }
        public void setWarnings(List<String> warnings) { this.warnings = warnings; }
    }

    /**
     * 字段提取规则定义
     * 工程设计文档 -> 地质设计文档的字段映射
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
        EXTRACTION_RULES.put("coalRank", new FieldRule("煤阶", Arrays.asList("煤阶", "煤级", "煤质"), false));
        EXTRACTION_RULES.put("adsorptionCapacity", new FieldRule("吸附能力", Arrays.asList("吸附能力", "兰氏量", "吸附量"), false));

        // 储层参数
        EXTRACTION_RULES.put("porosity", new FieldRule("孔隙度", Arrays.asList("孔隙度", "孔隙率"), false));
        EXTRACTION_RULES.put("permeability", new FieldRule("渗透率", Arrays.asList("渗透率", "渗透性"), false));
        EXTRACTION_RULES.put("reservoirPressure", new FieldRule("储层压力", Arrays.asList("储层压力", "地层压力", "原始地层压力"), false));

        // 压裂设计
        EXTRACTION_RULES.put("fracturingMethod", new FieldRule("压裂方式", Arrays.asList("压裂方式", "压裂工艺", "工艺", "施工工艺"), true));
        EXTRACTION_RULES.put("fluidType", new FieldRule("压裂液类型", Arrays.asList("压裂液类型", "压裂液", "液体类型"), true));
        EXTRACTION_RULES.put("fluidVolume", new FieldRule("入井液量", Arrays.asList("入井液量", "液量", "总液量", "压裂液量"), true));
        EXTRACTION_RULES.put("sandVolume", new FieldRule("加砂量", Arrays.asList("加砂量", "砂量", "支撑剂量"), true));
        EXTRACTION_RULES.put("pumpRate", new FieldRule("施工排量", Arrays.asList("施工排量", "排量", "泵注排量"), true));
        EXTRACTION_RULES.put("pressurization", new FieldRule("施工压力", Arrays.asList("施工压力", "破裂压力", "压力"), false));

        // 设备参数
        EXTRACTION_RULES.put("wellType", new FieldRule("井型", Arrays.asList("井型", "井别", "井类型"), true));
        EXTRACTION_RULES.put("wellDepth", new FieldRule("完钻井深", Arrays.asList("完钻井深", "井深", "井深"), false));
        EXTRACTION_RULES.put("casingProgram", new FieldRule("套管程序", Arrays.asList("套管程序", "套管", "套管柱"), false));
    }

    /**
     * 字段提取规则
     */
    public static class FieldRule {
        private String targetField;           // 目标字段名
        private List<String> sourceKeywords; // 源文档关键词
        private boolean required;             // 是否必填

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
     * 从工程设计文档智能提取数据
     *
     * @param engineeringDoc 工程设计文档
     * @param geologicalDoc  地质设计模板（带批注）
     * @param annotations    地质设计文档的批注
     * @return 提取结果
     */
    public ExtractionResult extractFromDocuments(MultipartFile engineeringDoc,
                                                 MultipartFile geologicalDoc,
                                                 List<AnnotationInfo> annotations) {
        log.info("========== 开始智能提取 ==========");
        log.info("工程设计文档: {}", engineeringDoc.getOriginalFilename());
        log.info("地质设计模板: {}", geologicalDoc.getOriginalFilename());
        log.info("批注数量: {}", annotations != null ? annotations.size() : 0);

        ExtractionResult result = new ExtractionResult();
        result.setItems(new ArrayList<>());
        result.setMissingFields(new ArrayList<>());
        result.setWarnings(new ArrayList<>());

        try {
            // 1. 读取工程设计文档内容
            Map<String, String> docContent = readDocumentContent(engineeringDoc);
            log.info("工程设计文档读取完成，章节数: {}", docContent.size());

            // 2. 解析批注，提取需要的数据项
            List<String> requiredFields = parseAnnotations(annotations, result.getWarnings());

            // 3. 智能提取数据
            for (String fieldKey : EXTRACTION_RULES.keySet()) {
                FieldRule rule = EXTRACTION_RULES.get(fieldKey);
                ExtractionItem item = extractField(fieldKey, rule, docContent, annotations);
                result.getItems().add(item);

                if (item.getFieldValue() == null || item.getFieldValue().isEmpty()) {
                    if (rule.isRequired()) {
                        result.getMissingFields().add(rule.getTargetField());
                    }
                }
            }

            // 4. 使用 LLM 进行智能补充（如果有未提取到的必填字段）
            if (!result.getMissingFields().isEmpty() && llmService.isEnabled()) {
                supplementWithLLM(result, docContent);
            }

            // 5. 提取井名
            result.setWellName(extractWellName(docContent, annotations));

            log.info("========== 智能提取完成 ==========");
            log.info("提取字段数: {}", result.getItems().size());
            log.info("缺失必填字段: {}", result.getMissingFields().size());

        } catch (Exception e) {
            log.error("智能提取失败", e);
            result.getWarnings().add("提取过程出错: " + e.getMessage());
        }

        return result;
    }

    /**
     * 读取文档内容，返回 <章节标题, 章节内容> 的映射
     */
    private Map<String, String> readDocumentContent(MultipartFile file) throws Exception {
        Map<String, String> contentMap = new LinkedHashMap<>();
        StringBuilder currentSection = new StringBuilder();
        String currentTitle = "文档开头";

        try (InputStream is = file.getInputStream();
             XWPFDocument document = new XWPFDocument(is)) {

            for (IBodyElement element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph) {
                    XWPFParagraph paragraph = (XWPFParagraph) element;
                    String text = paragraph.getText().trim();

                    if (text.isEmpty()) {
                        currentSection.append("\n");
                        continue;
                    }

                    // 检查是否为标题
                    String style = paragraph.getStyle();
                    int headingLevel = getHeadingLevel(paragraph);

                    if (headingLevel > 0) {
                        // 保存上一个章节
                        if (currentSection.length() > 0) {
                            contentMap.put(currentTitle, currentSection.toString().trim());
                        }
                        // 开始新章节
                        currentTitle = text;
                        currentSection = new StringBuilder();
                    } else {
                        currentSection.append(text).append("\n");
                    }
                }
            }

            // 保存最后一个章节
            if (currentSection.length() > 0) {
                contentMap.put(currentTitle, currentSection.toString().trim());
            }
        }

        return contentMap;
    }

    /**
     * 获取标题级别
     */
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
     * 解析批注，提取需要的数据项
     */
    private List<String> parseAnnotations(List<AnnotationInfo> annotations, List<String> warnings) {
        List<String> requiredFields = new ArrayList<>();

        if (annotations == null || annotations.isEmpty()) {
            warnings.add("地质设计模板没有批注，将使用默认提取规则");
            return requiredFields;
        }

        for (AnnotationInfo annotation : annotations) {
            String content = annotation.getContent();
            if (content != null && !content.isEmpty()) {
                // 提取批注中提到的字段
                for (String fieldKey : EXTRACTION_RULES.keySet()) {
                    FieldRule rule = EXTRACTION_RULES.get(fieldKey);
                    for (String keyword : rule.getSourceKeywords()) {
                        if (content.contains(keyword)) {
                            if (!requiredFields.contains(rule.getTargetField())) {
                                requiredFields.add(rule.getTargetField());
                                log.info("从批注提取到需求字段: {} - {}", rule.getTargetField(), content);
                            }
                            break;
                        }
                    }
                }
            }
        }

        return requiredFields;
    }

    /**
     * 提取单个字段
     */
    private ExtractionItem extractField(String fieldKey, FieldRule rule,
                                       Map<String, String> docContent,
                                       List<AnnotationInfo> annotations) {
        ExtractionItem item = new ExtractionItem();
        item.setFieldName(rule.getTargetField());
        item.setExtractionMethod("auto");

        // 在文档内容中搜索
        String extractedValue = searchInContent(rule.getSourceKeywords(), docContent);

        if (extractedValue != null) {
            item.setFieldValue(extractedValue);
            item.setConfidence("高");
            item.setSourceSection(findSourceSection(rule.getSourceKeywords(), docContent));
            log.info("提取字段 {} = {}", rule.getTargetField(), extractedValue);
        } else {
            // 在批注中搜索
            extractedValue = searchInAnnotations(rule.getSourceKeywords(), annotations);
            if (extractedValue != null) {
                item.setFieldValue(extractedValue);
                item.setConfidence("中");
                item.setSourceSection("地质设计批注");
                item.setExtractionMethod("manual");
                log.info("从批注提取字段 {} = {}", rule.getTargetField(), extractedValue);
            } else {
                item.setFieldValue("");
                item.setConfidence("无");
                item.setSourceSection("");
            }
        }

        return item;
    }

    /**
     * 在文档内容中搜索关键词
     */
    private String searchInContent(List<String> keywords, Map<String, String> docContent) {
        for (Map.Entry<String, String> entry : docContent.entrySet()) {
            String sectionTitle = entry.getKey();
            String sectionContent = entry.getValue();

            for (String keyword : keywords) {
                // 优先在标题中搜索
                if (sectionTitle.contains(keyword)) {
                    String value = extractValueFromSection(keyword, sectionContent, sectionTitle);
                    if (value != null) return value;
                }

                // 在内容中搜索
                if (sectionContent.contains(keyword)) {
                    String value = extractValueFromSection(keyword, sectionContent, sectionTitle);
                    if (value != null) return value;
                }
            }
        }
        return null;
    }

    /**
     * 从章节中提取值
     */
    private String extractValueFromSection(String keyword, String sectionContent, String sectionTitle) {
        // 尝试匹配各种数值格式
        // 格式: "关键词: 值" 或 "关键词 值" 或 "关键词   值"
        String[] patterns = {
                keyword + "[：:]*\\s*([^\n，,。]+)",           // 关键词: 值
                keyword + "\\s+([^\n，,。]+)",                  // 关键词 值
                keyword + "\\s{2,}([^\n，,。]+)"                // 关键词   值（多个空格）
        };

        for (String pattern : patterns) {
            Pattern p = Pattern.compile(pattern);
            Matcher m = p.matcher(sectionTitle + "\n" + sectionContent);
            if (m.find()) {
                String value = m.group(1).trim();
                // 清理值
                value = value.replaceAll("[【】\\[\\]]", "").trim();
                if (!value.isEmpty() && value.length() < 500) {
                    return value;
                }
            }
        }

        // 尝试匹配数值（带单位）
        String numberPattern = keyword + "[：:]*\\s*([\\d.]+\\s*[a-zA-Zμ%m³m³/min米段个mD]*)";
        Pattern p = Pattern.compile(numberPattern);
        Matcher m = p.matcher(sectionTitle + "\n" + sectionContent);
        if (m.find()) {
            return m.group(1).trim();
        }

        return null;
    }

    /**
     * 查找值所在的章节
     */
    private String findSourceSection(List<String> keywords, Map<String, String> docContent) {
        for (Map.Entry<String, String> entry : docContent.entrySet()) {
            String sectionTitle = entry.getKey();
            String sectionContent = entry.getValue();

            for (String keyword : keywords) {
                if (sectionTitle.contains(keyword) || sectionContent.contains(keyword)) {
                    // 截取标题的一部分作为来源
                    String shortTitle = sectionTitle;
                    if (shortTitle.length() > 20) {
                        shortTitle = shortTitle.substring(0, 20) + "...";
                    }
                    return shortTitle;
                }
            }
        }
        return "未知";
    }

    /**
     * 在批注中搜索关键词
     */
    private String searchInAnnotations(List<String> keywords, List<AnnotationInfo> annotations) {
        if (annotations == null) return null;

        for (AnnotationInfo annotation : annotations) {
            String content = annotation.getContent();
            if (content == null) continue;

            for (String keyword : keywords) {
                if (content.contains(keyword)) {
                    // 尝试从批注中提取数值
                    String value = extractNumberFromText(content);
                    if (value != null) return value;
                }
            }
        }
        return null;
    }

    /**
     * 从文本中提取数值
     */
    private String extractNumberFromText(String text) {
        // 匹配数值和单位
        Pattern p = Pattern.compile("([\\d.]+\\s*[a-zA-Zμ%m³m³/min米段个mD°]+)");
        Matcher m = p.matcher(text);
        if (m.find()) {
            return m.group(1).trim();
        }
        return null;
    }

    /**
     * 使用 LLM 补充未提取到的字段
     */
    private void supplementWithLLM(ExtractionResult result, Map<String, String> docContent) {
        log.info("使用 LLM 补充缺失字段...");

        try {
            // 构建上下文
            StringBuilder context = new StringBuilder();
            context.append("以下是工程设计文档的部分内容：\n\n");

            int sectionCount = 0;
            for (Map.Entry<String, String> entry : docContent.entrySet()) {
                if (sectionCount++ > 10) break; // 限制上下文长度
                context.append("【").append(entry.getKey()).append("】\n");
                String content = entry.getValue();
                if (content.length() > 500) {
                    content = content.substring(0, 500) + "...";
                }
                context.append(content).append("\n\n");
            }

            context.append("\n缺失的字段：").append(String.join("、", result.getMissingFields()));

            String prompt = "你是一个石油工程专家。请根据上述工程设计文档内容，提取以下字段的值：" +
                    String.join("、", result.getMissingFields()) + "\n\n" +
                    "如果某个字段在文档中有明确提到，请给出提取值；如果没有提到，请回复'未找到'。\n" +
                    "请用以下JSON格式返回：\n" +
                    "{\"字段名\": \"提取值\", ...}";

            String response = llmService.generate(context.toString(), prompt);

            if (response != null && !response.isEmpty()) {
                // 解析 LLM 响应
                Map<String, String> llmResults = parseLLMResponse(response);
                for (ExtractionItem item : result.getItems()) {
                    if ((item.getFieldValue() == null || item.getFieldValue().isEmpty())
                            && llmResults.containsKey(item.getFieldName())) {
                        String llmValue = llmResults.get(item.getFieldName());
                        if (!"未找到".equals(llmValue)) {
                            item.setFieldValue(llmValue);
                            item.setConfidence("中(LLM)");
                            item.setExtractionMethod("llm");
                            result.getMissingFields().remove(item.getFieldName());
                            log.info("LLM补充字段 {} = {}", item.getFieldName(), llmValue);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.error("LLM补充失败", e);
            result.getWarnings().add("LLM补充失败: " + e.getMessage());
        }
    }

    /**
     * 解析 LLM 响应
     */
    private Map<String, String> parseLLMResponse(String response) {
        Map<String, String> results = new HashMap<>();

        // 尝试提取 JSON
        int jsonStart = response.indexOf("{");
        int jsonEnd = response.lastIndexOf("}");
        if (jsonStart >= 0 && jsonEnd > jsonStart) {
            String jsonStr = response.substring(jsonStart, jsonEnd + 1);
            try {
                cn.hutool.json.JSONObject json = new cn.hutool.json.JSONObject(jsonStr);
                for (String key : json.keySet()) {
                    results.put(key, json.getStr(key));
                }
            } catch (Exception e) {
                log.warn("解析LLM响应JSON失败: {}", e.getMessage());
            }
        }

        return results;
    }

    /**
     * 提取井名
     */
    private String extractWellName(Map<String, String> docContent, List<AnnotationInfo> annotations) {
        // 从第一个章节标题或文档名提取井名
        if (!docContent.isEmpty()) {
            String firstTitle = docContent.keySet().iterator().next();
            // 尝试匹配井名格式
            Pattern p = Pattern.compile("[\\u4e00-\\u9fa5]+[\\u4e00-\\u9fa5a-zA-Z0-9]+井");
            Matcher m = p.matcher(firstTitle);
            if (m.find()) {
                return m.group();
            }
        }
        return "未知井";
    }

    /**
     * 生成地质设计文档
     *
     * @param extractionResult 提取结果
     * @param templateDoc     地质设计模板
     * @return 生成的文档字节数组
     */
    public byte[] generateGeologicalDocument(ExtractionResult extractionResult, MultipartFile templateDoc) {
        log.info("开始生成地质设计文档...");

        try (XWPFDocument document = new XWPFDocument()) {
            // 1. 创建标题
            XWPFParagraph titlePara = document.createParagraph();
            titlePara.setAlignment(ParagraphAlignment.CENTER);
            XWPFRun titleRun = titlePara.createRun();
            titleRun.setText(extractionResult.getWellName() + "压裂地质设计");
            titleRun.setBold(true);
            titleRun.setFontSize(22);

            // 2. 创建基本信息章节
            document.createParagraph();
            addHeading(document, "一、基本信息", 1);

            // 字段分组
            Map<String, List<ExtractionItem>> fieldGroups = new LinkedHashMap<>();
            fieldGroups.put("井信息", Arrays.asList(
                    findItem(extractionResult, "井号"),
                    findItem(extractionResult, "井型"),
                    findItem(extractionResult, "完钻井深"),
                    findItem(extractionResult, "井位坐标")
            ));
            fieldGroups.put("目的层信息", Arrays.asList(
                    findItem(extractionResult, "目的层"),
                    findItem(extractionResult, "煤层埋深"),
                    findItem(extractionResult, "煤层厚度")
            ));
            fieldGroups.put("储层参数", Arrays.asList(
                    findItem(extractionResult, "孔隙度"),
                    findItem(extractionResult, "渗透率"),
                    findItem(extractionResult, "储层压力")
            ));
            fieldGroups.put("压裂设计", Arrays.asList(
                    findItem(extractionResult, "压裂方式"),
                    findItem(extractionResult, "压裂液类型"),
                    findItem(extractionResult, "入井液量"),
                    findItem(extractionResult, "加砂量"),
                    findItem(extractionResult, "施工排量")
            ));

            // 添加分组内容
            for (Map.Entry<String, List<ExtractionItem>> group : fieldGroups.entrySet()) {
                document.createParagraph();
                addHeading(document, group.getKey(), 2);

                for (ExtractionItem item : group.getValue()) {
                    if (item != null && item.getFieldValue() != null && !item.getFieldValue().isEmpty()) {
                        addFieldRow(document, item.getFieldName(), item.getFieldValue());
                    }
                }
            }

            // 3. 添加备注
            if (!extractionResult.getMissingFields().isEmpty()) {
                document.createParagraph();
                addHeading(document, "备注", 2);
                XWPFParagraph notePara = document.createParagraph();
                XWPFRun noteRun = notePara.createRun();
                noteRun.setText("以下字段未能自动提取，需手动填写：" + String.join("、", extractionResult.getMissingFields()));
                noteRun.setColor("FF0000");
            }

            // 4. 添加警告
            if (!extractionResult.getWarnings().isEmpty()) {
                document.createParagraph();
                XWPFParagraph warningPara = document.createParagraph();
                XWPFRun warningRun = warningPara.createRun();
                warningRun.setText("⚠️ 警告：" + String.join("；", extractionResult.getWarnings()));
                warningRun.setColor("FF6600");
            }

            // 5. 输出文档
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.write(out);
            log.info("地质设计文档生成完成");

            return out.toByteArray();

        } catch (Exception e) {
            log.error("生成地质设计文档失败", e);
            throw new RuntimeException("生成文档失败: " + e.getMessage(), e);
        }
    }

    /**
     * 查找指定名称的提取项
     */
    private ExtractionItem findItem(ExtractionResult result, String fieldName) {
        for (ExtractionItem item : result.getItems()) {
            if (fieldName.equals(item.getFieldName())) {
                return item;
            }
        }
        return null;
    }

    /**
     * 添加标题
     */
    private void addHeading(XWPFDocument document, String text, int level) {
        XWPFParagraph para = document.createParagraph();
        XWPFRun run = para.createRun();
        run.setText(text);
        run.setBold(true);
        if (level == 1) {
            run.setFontSize(16);
        } else {
            run.setFontSize(14);
        }
    }

    /**
     * 添加字段行
     */
    private void addFieldRow(XWPFDocument document, String fieldName, String fieldValue) {
        XWPFParagraph para = document.createParagraph();
        XWPFRun labelRun = para.createRun();
        labelRun.setText(fieldName + "：");
        labelRun.setBold(true);

        XWPFRun valueRun = para.createRun();
        valueRun.setText(fieldValue != null ? fieldValue : "");
    }

    /**
     * 获取所有支持的提取字段
     */
    public List<Map<String, Object>> getSupportedFields() {
        List<Map<String, Object>> fields = new ArrayList<>();
        for (Map.Entry<String, FieldRule> entry : EXTRACTION_RULES.entrySet()) {
            Map<String, Object> field = new HashMap<>();
            field.put("key", entry.getKey());
            field.put("name", entry.getValue().getTargetField());
            field.put("required", entry.getValue().isRequired());
            field.put("keywords", entry.getValue().getSourceKeywords());
            fields.add(field);
        }
        return fields;
    }
}
