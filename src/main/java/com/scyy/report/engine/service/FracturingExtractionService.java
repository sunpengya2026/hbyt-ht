package com.scyy.report.engine.service;

import com.scyy.report.engine.model.AnnotationInfo;
import com.scyy.report.engine.model.ConflictInfo;
import com.scyy.report.engine.model.FracturingExtractionResult;
import com.scyy.report.engine.model.FracturingExtractionResult.ExtractionItem;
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
 * 压裂文档自动生成服务
 * 从Word文档提取压裂相关字段，进行冲突检测，并生成标准化文档
 */
@Slf4j
@Service
public class FracturingExtractionService {

    @Autowired
    private AnnotationService annotationService;

    @Autowired
    private LLMService llmService;

    @Autowired
    private ExtractionService extractionService;

    /**
     * 压裂文档提取规则定义
     */
    private static final Map<String, FieldRule> EXTRACTION_RULES = new LinkedHashMap<>();

    static {
        // 基础信息
        EXTRACTION_RULES.put("wellName", new FieldRule("井号", Arrays.asList("井号", "井名", "井名称"), true));
        EXTRACTION_RULES.put("block", new FieldRule("区块", Arrays.asList("区块", "构造带", "构造位置"), true));
        EXTRACTION_RULES.put("formation", new FieldRule("层位", Arrays.asList("层位", "层系", "目的层"), true));
        EXTRACTION_RULES.put("wellSection", new FieldRule("施工井段", Arrays.asList("施工井段", "井段", "压裂井段"), true));
        EXTRACTION_RULES.put("wellSectionValue", new FieldRule("厚度层数", Arrays.asList("m/层", "米/层"), true));
        EXTRACTION_RULES.put("wellControlLevel", new FieldRule("井控级别", Arrays.asList("井控级别", "井控", "井控等级"), true));
        EXTRACTION_RULES.put("fracturingType", new FieldRule("类型", Arrays.asList("类型", "压裂类型", "压裂方式"), true));

        // 单位信息
        EXTRACTION_RULES.put("clientUnit", new FieldRule("委托单位", Arrays.asList("委托单位", "委托方", "甲方"), true));
        EXTRACTION_RULES.put("designUnit", new FieldRule("设计单位", Arrays.asList("设计单位", "设计方", "乙方"), true));
        EXTRACTION_RULES.put("completionDate", new FieldRule("完成日期", Arrays.asList("完成日期", "编制日期", "设计日期"), false));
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
     * 从压裂文档提取数据
     *
     * @param fracturingDoc 压裂设计文档
     * @param wellName     井号（可选，用于知识库关联）
     * @return 提取结果
     */
    public FracturingExtractionResult extractFromDocument(MultipartFile fracturingDoc, String wellName) {
        log.info("========== 开始压裂文档提取 ==========");
        log.info("压裂文档: {}", fracturingDoc.getOriginalFilename());
        log.info("井号: {}", wellName);

        FracturingExtractionResult result = new FracturingExtractionResult();

        try {
            // 1. 读取文档内容
            Map<String, String> docContent = readDocumentContent(fracturingDoc);
            log.info("文档读取完成，章节数: {}", docContent.size());

            // 2. 读取文档批注
            List<AnnotationInfo> annotations = annotationService.readAnnotations(fracturingDoc);
            log.info("读取到 {} 条批注", annotations.size());

            // 3. 执行字段提取
            for (Map.Entry<String, FieldRule> entry : EXTRACTION_RULES.entrySet()) {
                String fieldKey = entry.getKey();
                FieldRule rule = entry.getValue();
                ExtractionItem item = extractField(fieldKey, rule, docContent, annotations);
                result.addItem(item);

                // 设置到结果对象的对应字段
                setResultField(result, fieldKey, item.getFieldValue());

                if (item.getFieldValue() == null || item.getFieldValue().isEmpty()) {
                    if (rule.isRequired()) {
                        result.getMissingFields().add(rule.getTargetField());
                    }
                }
            }

            // 4. 冲突检测
            detectConflicts(result, docContent);

            // 5. 如果提供了井号，尝试从知识库补充数据
            if (wellName != null && !wellName.isEmpty() && !result.getMissingFields().isEmpty()) {
                supplementFromKnowledgeBase(result, wellName);
            }

            // 6. LLM补充
            if (!result.getMissingFields().isEmpty() && llmService.isEnabled()) {
                supplementWithLLM(result, docContent);
            }

            log.info("========== 压裂文档提取完成 ==========");
            log.info("提取字段数: {}", result.getTotalFields());
            log.info("已确认: {}, 待处理: {}, 冲突: {}",
                    result.getConfirmedFields(), result.getPendingFields(), result.getConflictFields());
            log.info("缺失字段: {}", result.getMissingFields());
            log.info("冲突数: {}", result.getConflicts().size());

        } catch (Exception e) {
            log.error("压裂文档提取失败", e);
            result.getWarnings().add("提取过程出错: " + e.getMessage());
        }

        return result;
    }

    /**
     * 设置结果对象的字段值
     */
    private void setResultField(FracturingExtractionResult result, String fieldKey, String value) {
        if (value == null || value.isEmpty()) return;

        switch (fieldKey) {
            case "wellName": result.setWellName(value); break;
            case "block": result.setBlock(value); break;
            case "formation": result.setFormation(value); break;
            case "wellSection": result.setWellSection(value); break;
            case "wellSectionValue": result.setWellSectionValue(value); break;
            case "wellControlLevel": result.setWellControlLevel(value); break;
            case "fracturingType": result.setFracturingType(value); break;
            case "clientUnit": result.setClientUnit(value); break;
            case "designUnit": result.setDesignUnit(value); break;
            case "completionDate": result.setCompletionDate(value); break;
        }
    }

    /**
     * 读取文档内容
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

                    int headingLevel = getHeadingLevel(paragraph);

                    if (headingLevel > 0) {
                        if (currentSection.length() > 0) {
                            contentMap.put(currentTitle, currentSection.toString().trim());
                        }
                        currentTitle = text;
                        currentSection = new StringBuilder();
                    } else {
                        currentSection.append(text).append("\n");
                    }
                }
            }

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
                if (text.length() < 50 && (text.matches("^[一二三四五六七八九十]+[、.].*") ||
                        text.matches("^第[一二三四五六七八九十]+[章节部分].*") ||
                        text.matches("^\\d+[.、].*"))) {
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
     * 提取单个字段
     */
    private ExtractionItem extractField(String fieldKey, FieldRule rule,
                                       Map<String, String> docContent,
                                       List<AnnotationInfo> annotations) {
        ExtractionItem item = new ExtractionItem();
        item.setFieldKey(fieldKey);
        item.setFieldName(rule.getTargetField());
        item.setExtractionMethod("auto");

        // 在文档内容中搜索
        String extractedValue = searchInContent(rule.getSourceKeywords(), docContent, item);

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
                item.setSourceSection("文档批注");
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
    private String searchInContent(List<String> keywords, Map<String, String> docContent, ExtractionItem item) {
        // 特殊处理施工井段
        if (keywords.contains("m/层")) {
            String value = extractWellSectionValue(docContent);
            if (value != null) return value;
        }

        for (Map.Entry<String, String> entry : docContent.entrySet()) {
            String sectionTitle = entry.getKey();
            String sectionContent = entry.getValue();

            for (String keyword : keywords) {
                if (sectionTitle.contains(keyword) || sectionContent.contains(keyword)) {
                    String value = extractValueFromSection(keyword, sectionContent, sectionTitle);
                    if (value != null) return value;
                }
            }
        }
        return null;
    }

    /**
     * 提取施工井段数值（专门处理69.5m/7层 vs 65.3m/7层的冲突）
     */
    private String extractWellSectionValue(Map<String, String> docContent) {
        List<String> foundValues = new ArrayList<>();
        String sourceInfo = "";

        Pattern pattern = Pattern.compile("(\\d+\\.?\\d*)\\s*m/\\s*(\\d+)\\s*层");

        for (Map.Entry<String, String> entry : docContent.entrySet()) {
            String sectionTitle = entry.getKey();
            String sectionContent = entry.getValue();

            Matcher matcher = pattern.matcher(sectionContent);
            while (matcher.find()) {
                String value = matcher.group(1) + "m/" + matcher.group(2) + "层";
                if (!foundValues.contains(value)) {
                    foundValues.add(value);
                    // 记录来源
                    String shortTitle = sectionTitle.length() > 15 ? sectionTitle.substring(0, 15) + "..." : sectionTitle;
                    sourceInfo = shortTitle;
                }
            }

            // 也检查标题
            matcher = pattern.matcher(sectionTitle);
            while (matcher.find()) {
                String value = matcher.group(1) + "m/" + matcher.group(2) + "层";
                if (!foundValues.contains(value)) {
                    foundValues.add(value);
                    sourceInfo = sectionTitle;
                }
            }
        }

        if (foundValues.size() == 1) {
            return foundValues.get(0);
        } else if (foundValues.size() > 1) {
            // 返回第一个值，冲突检测会在后面处理
            return foundValues.get(0) + " (存在多个值)";
        }

        return null;
    }

    /**
     * 从章节中提取值
     */
    private String extractValueFromSection(String keyword, String sectionContent, String sectionTitle) {
        String[] patterns = {
                keyword + "[：:]*\\s*([^\n，,。;；]+)",
                keyword + "\\s+([^\n，,。;；]+)"
        };

        for (String patternStr : patterns) {
            Pattern p = Pattern.compile(patternStr);
            Matcher m = p.matcher(sectionTitle + "\n" + sectionContent);
            if (m.find()) {
                String value = m.group(1).trim();
                value = value.replaceAll("[【】\\[\\]()（）]", "").trim();
                if (!value.isEmpty() && value.length() < 200) {
                    return value;
                }
            }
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
                    String shortTitle = sectionTitle.length() > 20 ? sectionTitle.substring(0, 20) + "..." : sectionTitle;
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
        Pattern p = Pattern.compile("([\\d.]+\\s*[a-zA-Zμ%m³m³/min米段个mD°]+)");
        Matcher m = p.matcher(text);
        if (m.find()) {
            return m.group(1).trim();
        }
        return null;
    }

    /**
     * 冲突检测
     * 检测同一字段是否存在多个不同的值
     */
    private void detectConflicts(FracturingExtractionResult result, Map<String, String> docContent) {
        log.info("========== 开始冲突检测 ==========");

        // 检测施工井段的冲突（明细层相加 vs 表格汇总）
        detectWellSectionConflict(result, docContent);

        // 检测其他可能的数值冲突
        detectNumericalConflicts(result, docContent);

        log.info("冲突检测完成，共发现 {} 个冲突", result.getConflicts().size());
    }

    /**
     * 检测施工井段冲突
     */
    private void detectWellSectionConflict(FracturingExtractionResult result, Map<String, String> docContent) {
        List<String> thicknessValues = new ArrayList<>();
        Map<String, String> valueSources = new HashMap<>();

        // 提取所有厚度层数
        Pattern pattern = Pattern.compile("(\\d+\\.?\\d*)\\s*m/\\s*(\\d+)\\s*层");
        String currentSection = "";

        for (Map.Entry<String, String> entry : docContent.entrySet()) {
            String sectionTitle = entry.getKey();
            String sectionContent = entry.getValue();

            Matcher matcher = pattern.matcher(sectionContent);
            while (matcher.find()) {
                String value = matcher.group(1) + "m/" + matcher.group(2) + "层";
                if (!thicknessValues.contains(value)) {
                    thicknessValues.add(value);
                    valueSources.put(value, sectionTitle);
                }
            }
        }

        if (thicknessValues.size() > 1) {
            // 存在多个不同的厚度层数值，检测是否为明细层相加 vs 汇总的冲突
            StringBuilder reason = new StringBuilder();
            reason.append("知识库中累计层厚存在两个明确但冲突的值：");

            for (int i = 0; i < thicknessValues.size() && i < 2; i++) {
                String value = thicknessValues.get(i);
                String source = valueSources.get(value);

                // 判断来源
                if (source.contains("明细") || source.contains("分层") || source.contains("分层数据")) {
                    reason.append("明细层相加：").append(value);
                } else if (source.contains("汇总") || source.contains("合计") || source.contains("总计")) {
                    reason.append("表格汇总：").append(value);
                } else {
                    reason.append(value).append("（来源：").append(source).append("）");
                }

                if (i < thicknessValues.size() - 1 && thicknessValues.size() > 1) {
                    reason.append("；");
                }
            }
            reason.append("。");

            ConflictInfo conflict = new ConflictInfo(
                    "施工井段",
                    thicknessValues.get(0),
                    thicknessValues.size() > 1 ? thicknessValues.get(1) : "",
                    reason.toString(),
                    "high",
                    "明细层相加",
                    "表格汇总"
            );

            result.addConflict(conflict);
            log.warn("检测到施工井段冲突: {}", reason);
        }
    }

    /**
     * 检测其他数值冲突
     */
    private void detectNumericalConflicts(FracturingExtractionResult result, Map<String, String> docContent) {
        // 可以扩展更多冲突检测规则
        // 例如：深度冲突、压力值冲突等
    }

    /**
     * 从知识库补充数据
     */
    private void supplementFromKnowledgeBase(FracturingExtractionResult result, String wellName) {
        log.info("从知识库补充数据，井号: {}", wellName);

        try {
            // 从历史压裂文档库获取数据
            List<?> historyData = extractionService.extractFromKnowledgeBase("history", wellName);
            if (historyData != null && !historyData.isEmpty()) {
                result.getWarnings().add("已从知识库获取历史数据补充");
                log.info("从知识库获取到 {} 条历史数据", historyData.size());
            }
        } catch (Exception e) {
            log.warn("从知识库补充数据失败: {}", e.getMessage());
        }
    }

    /**
     * 使用LLM补充缺失字段
     */
    private void supplementWithLLM(FracturingExtractionResult result, Map<String, String> docContent) {
        log.info("使用LLM补充缺失字段...");

        try {
            StringBuilder context = new StringBuilder();
            context.append("以下是压裂工程设计文档的部分内容：\n\n");

            int sectionCount = 0;
            for (Map.Entry<String, String> entry : docContent.entrySet()) {
                if (sectionCount++ > 10) break;
                context.append("【").append(entry.getKey()).append("】\n");
                String content = entry.getValue();
                if (content.length() > 500) {
                    content = content.substring(0, 500) + "...";
                }
                context.append(content).append("\n\n");
            }

            context.append("\n缺失的字段：").append(String.join("、", result.getMissingFields()));

            String prompt = "你是一个石油工程专家。请根据上述压裂工程设计文档内容，提取以下字段的值：" +
                    String.join("、", result.getMissingFields()) + "\n\n" +
                    "如果某个字段在文档中有明确提到，请给出提取值；如果没有提到，请回复'未找到'。\n" +
                    "请用以下JSON格式返回：\n" +
                    "{\"字段名\": \"提取值\", ...}";

            String response = llmService.generate(context.toString(), prompt);

            if (response != null && !response.isEmpty()) {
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
     * 解析LLM响应
     */
    private Map<String, String> parseLLMResponse(String response) {
        Map<String, String> results = new HashMap<>();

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
     * 生成压裂文档
     */
    public byte[] generateFracturingDocument(FracturingExtractionResult result) {
        log.info("开始生成压裂文档...");

        try (XWPFDocument document = new XWPFDocument()) {
            // 1. 创建标题
            XWPFParagraph titlePara = document.createParagraph();
            titlePara.setAlignment(ParagraphAlignment.CENTER);
            XWPFRun titleRun = titlePara.createRun();
            String title = (result.getWellName() != null ? result.getWellName() : "未知井") + "压裂工程设计";
            titleRun.setText(title);
            titleRun.setBold(true);
            titleRun.setFontSize(22);

            // 2. 添加分隔线
            document.createParagraph();

            // 3. 基本信息
            addSectionHeading(document, "一、基本信息", 1);
            addFieldRow(document, "井号", result.getWellName());
            addFieldRow(document, "区块", result.getBlock());
            addFieldRow(document, "层位", result.getFormation());
            addFieldRow(document, "施工井段", result.getWellSection());
            addFieldRow(document, "井控级别", result.getWellControlLevel());
            addFieldRow(document, "类型", result.getFracturingType());

            // 4. 单位信息
            addSectionHeading(document, "二、单位信息", 1);
            addFieldRow(document, "委托单位", result.getClientUnit());
            addFieldRow(document, "设计单位", result.getDesignUnit());

            // 5. 添加冲突警告
            if (!result.getConflicts().isEmpty()) {
                document.createParagraph();
                addSectionHeading(document, "三、数据冲突警告", 1);

                for (ConflictInfo conflict : result.getConflicts()) {
                    XWPFParagraph warningPara = document.createParagraph();
                    XWPFRun warningRun = warningPara.createRun();
                    warningRun.setText("⚠ " + conflict.getFieldName() + "存在冲突：" + conflict.getReason());
                    warningRun.setColor("FF0000");
                }
            }

            // 6. 添加缺失字段备注
            if (!result.getMissingFields().isEmpty()) {
                document.createParagraph();
                addSectionHeading(document, "四、待确认字段", 1);
                XWPFParagraph notePara = document.createParagraph();
                XWPFRun noteRun = notePara.createRun();
                noteRun.setText("以下字段未能自动提取，需手动填写：" + String.join("、", result.getMissingFields()));
                noteRun.setColor("FF6600");
            }

            // 7. 输出文档
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.write(out);
            log.info("压裂文档生成完成");

            return out.toByteArray();

        } catch (Exception e) {
            log.error("生成压裂文档失败", e);
            throw new RuntimeException("生成文档失败: " + e.getMessage(), e);
        }
    }

    /**
     * 添加章节标题
     */
    private void addSectionHeading(XWPFDocument document, String text, int level) {
        XWPFParagraph para = document.createParagraph();
        XWPFRun run = para.createRun();
        run.setText(text);
        run.setBold(true);
        run.setFontSize(level == 1 ? 16 : 14);
    }

    /**
     * 添加字段行
     */
    private void addFieldRow(XWPFDocument document, String fieldName, String fieldValue) {
        if (fieldValue == null || fieldValue.isEmpty()) return;

        XWPFParagraph para = document.createParagraph();
        XWPFRun labelRun = para.createRun();
        labelRun.setText(fieldName + "：");
        labelRun.setBold(true);

        XWPFRun valueRun = para.createRun();
        valueRun.setText(fieldValue);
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
