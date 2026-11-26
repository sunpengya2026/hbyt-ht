package com.scyy.report.engine.service;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.scyy.report.engine.model.AnnotationInfo;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xwpf.usermodel.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * 智能提取规则分析服务
 * 分析地质设计和工程设计文档，自动生成提取规则
 */
@Slf4j
@Service
public class ExtractionRuleAnalyzerService {

    @Autowired
    private LLMService llmService;

    @Autowired
    private AnnotationService annotationService;

    // 规则存储目录
    private static final String RULES_DIR = "extraction-rules";
    private static final String RULE_FILE_PREFIX = "rule_";

    /**
     * 规则分析结果
     */
    public static class RuleAnalysisResult {
        private String ruleId;                    // 规则ID
        private String sourceDocName;             // 源文档名称（工程设计）
        private String targetDocName;              // 目标文档名称（地质设计）
        private List<FieldMapping> mappings;      // 字段映射列表
        private String summary;                   // 分析摘要
        private Date createdAt;                   // 创建时间
        private double confidence;                 // 置信度

        public String getRuleId() { return ruleId; }
        public void setRuleId(String ruleId) { this.ruleId = ruleId; }
        public String getSourceDocName() { return sourceDocName; }
        public void setSourceDocName(String sourceDocName) { this.sourceDocName = sourceDocName; }
        public String getTargetDocName() { return targetDocName; }
        public void setTargetDocName(String targetDocName) { this.targetDocName = targetDocName; }
        public List<FieldMapping> getMappings() { return mappings; }
        public void setMappings(List<FieldMapping> mappings) { this.mappings = mappings; }
        public String getSummary() { return summary; }
        public void setSummary(String summary) { this.summary = summary; }
        public Date getCreatedAt() { return createdAt; }
        public void setCreatedAt(Date createdAt) { this.createdAt = createdAt; }
        public double getConfidence() { return confidence; }
        public void setConfidence(double confidence) { this.confidence = confidence; }
    }

    /**
     * 字段映射关系
     */
    public static class FieldMapping {
        private String sourceField;               // 源字段名（工程设计中的名称）
        private String targetField;               // 目标字段名（地质设计中的名称）
        private String sourceSection;             // 源文档中的来源章节
        private String extractionPattern;         // 提取模式（正则表达式）
        private String valueExample;              // 值示例
        private String description;                // 字段描述
        private boolean required;                 // 是否必填
        private double confidence;                 // 置信度

        public String getSourceField() { return sourceField; }
        public void setSourceField(String sourceField) { this.sourceField = sourceField; }
        public String getTargetField() { return targetField; }
        public void setTargetField(String targetField) { this.targetField = targetField; }
        public String getSourceSection() { return sourceSection; }
        public void setSourceSection(String sourceSection) { this.sourceSection = sourceSection; }
        public String getExtractionPattern() { return extractionPattern; }
        public void setExtractionPattern(String extractionPattern) { this.extractionPattern = extractionPattern; }
        public String getValueExample() { return valueExample; }
        public void setValueExample(String valueExample) { this.valueExample = valueExample; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }
        public boolean isRequired() { return required; }
        public void setRequired(boolean required) { this.required = required; }
        public double getConfidence() { return confidence; }
        public void setConfidence(double confidence) { this.confidence = confidence; }
    }

    /**
     * 分析两个文档，生成提取规则
     *
     * @param engineeringDoc 工程设计文档（源）
     * @param geologicalDoc  地质设计文档（目标模板）
     * @param saveRule      是否保存规则
     * @return 分析结果
     */
    public RuleAnalysisResult analyzeAndGenerateRules(MultipartFile engineeringDoc,
                                                     MultipartFile geologicalDoc,
                                                     boolean saveRule) throws Exception {
        log.info("========== 开始智能规则分析 ==========");
        log.info("工程设计文档: {}", engineeringDoc.getOriginalFilename());
        log.info("地质设计文档: {}", geologicalDoc.getOriginalFilename());

        // 1. 读取两个文档的内容
        Map<String, String> engineeringContent = readDocumentContent(engineeringDoc);
        Map<String, String> geologicalContent = readDocumentContent(geologicalDoc);

        log.info("工程设计文档章节数: {}", engineeringContent.size());
        log.info("地质设计文档章节数: {}", geologicalContent.size());

        // 2. 读取地质设计文档的批注
        List<AnnotationInfo> annotations = annotationService.readAnnotations(geologicalDoc);
        log.info("地质设计文档批注数: {}", annotations.size());

        // 3. 构建分析上下文
        StringBuilder context = new StringBuilder();
        context.append("【工程设计文档结构】\n");
        for (Map.Entry<String, String> entry : engineeringContent.entrySet()) {
            context.append("章节: ").append(entry.getKey()).append("\n");
            String content = entry.getValue();
            if (content.length() > 300) {
                content = content.substring(0, 300) + "...";
            }
            context.append("内容: ").append(content).append("\n\n");
        }

        context.append("\n【地质设计文档结构】\n");
        for (Map.Entry<String, String> entry : geologicalContent.entrySet()) {
            context.append("章节: ").append(entry.getKey()).append("\n");
            String content = entry.getValue();
            if (content.length() > 300) {
                content = content.substring(0, 300) + "...";
            }
            context.append("内容: ").append(content).append("\n\n");
        }

        if (annotations != null && !annotations.isEmpty()) {
            context.append("\n【地质设计文档批注】\n");
            for (AnnotationInfo ann : annotations) {
                context.append("- ").append(ann.getContent()).append("\n");
            }
        }

        // 4. 使用 LLM 分析字段映射关系
        RuleAnalysisResult result = analyzeFieldMappings(context.toString(), engineeringDoc.getOriginalFilename(),
                geologicalDoc.getOriginalFilename());

        // 5. 保存规则
        if (saveRule && result.getMappings() != null && !result.getMappings().isEmpty()) {
            saveRuleToFile(result);
        }

        log.info("========== 规则分析完成 ==========");
        log.info("发现 {} 个字段映射关系", result.getMappings().size());

        return result;
    }

    /**
     * 使用 LLM 分析字段映射关系
     */
    private RuleAnalysisResult analyzeFieldMappings(String context, String sourceDocName, String targetDocName) {
        RuleAnalysisResult result = new RuleAnalysisResult();
        result.setSourceDocName(sourceDocName);
        result.setTargetDocName(targetDocName);
        result.setCreatedAt(new Date());
        result.setMappings(new ArrayList<>());

        if (!llmService.isEnabled()) {
            log.warn("LLM 服务未启用，使用基础规则分析");
            return fallbackRuleAnalysis(context, result);
        }

        try {
            String prompt = buildAnalysisPrompt(context);

            log.info("开始调用 LLM 分析字段映射...");
            String llmResponse = llmService.generate(context, prompt);

            if (llmResponse != null && !llmResponse.isEmpty()) {
                parseLLMAnalysisResponse(llmResponse, result);
                result.setSummary("通过 LLM 智能分析生成，共发现 " + result.getMappings().size() + " 个字段映射关系");
            } else {
                log.warn("LLM 返回为空，使用基础规则分析");
                return fallbackRuleAnalysis(context, result);
            }

        } catch (Exception e) {
            log.error("LLM 分析失败: {}", e.getMessage());
            return fallbackRuleAnalysis(context, result);
        }

        return result;
    }

    /**
     * 构建分析提示词
     */
    private String buildAnalysisPrompt(String context) {
        return """
            你是一个石油工程文档专家。请分析以下两个文档的内容，找出字段映射关系：

            ## 任务
            1. 分析工程设计文档中的哪些章节包含哪些数据
            2. 分析地质设计文档中需要哪些字段
            3. 建立从工程设计文档到地质设计文档的字段映射关系

            ## 输出格式
            请以 JSON 格式返回分析结果，格式如下：
            {
                "mappings": [
                    {
                        "sourceField": "工程设计文档中的字段/关键词",
                        "targetField": "地质设计文档中的目标字段",
                        "sourceSection": "在工程设计文档中的来源章节",
                        "extractionPattern": "提取模式或正则表达式",
                        "valueExample": "值的示例",
                        "description": "字段描述",
                        "required": true或false,
                        "confidence": 0.0到1.0之间的置信度
                    }
                ],
                "summary": "分析摘要"
            }

            ## 注意事项
            1. sourceField 应该是工程设计文档中实际出现的关键词或字段名
            2. 如果某个字段在工程设计文档中有明确的对应关系，confidence 应该较高（0.7-1.0）
            3. 如果是推测的映射关系，confidence 应该较低（0.3-0.6）
            4. 常见的字段包括：井号、井深、压裂液量、加砂量、施工排量、煤层参数等

            请仔细分析并返回 JSON 结果：
            """ + context;
    }

    /**
     * 解析 LLM 分析响应
     */
    private void parseLLMAnalysisResponse(String response, RuleAnalysisResult result) {
        try {
            // 提取 JSON
            int jsonStart = response.indexOf("{");
            int jsonEnd = response.lastIndexOf("}");
            if (jsonStart >= 0 && jsonEnd > jsonStart) {
                String jsonStr = response.substring(jsonStart, jsonEnd + 1);
                JSONObject json = new JSONObject(jsonStr);

                // 解析映射关系
                if (json.containsKey("mappings")) {
                    JSONArray mappings = json.getJSONArray("mappings");
                    for (int i = 0; i < mappings.size(); i++) {
                        JSONObject mapping = mappings.getJSONObject(i);
                        FieldMapping fm = new FieldMapping();
                        fm.setSourceField(mapping.getStr("sourceField", ""));
                        fm.setTargetField(mapping.getStr("targetField", ""));
                        fm.setSourceSection(mapping.getStr("sourceSection", ""));
                        fm.setExtractionPattern(mapping.getStr("extractionPattern", ""));
                        fm.setValueExample(mapping.getStr("valueExample", ""));
                        fm.setDescription(mapping.getStr("description", ""));
                        fm.setRequired(mapping.getBool("required", false));
                        fm.setConfidence(mapping.getDouble("confidence", 0.5));

                        if (!fm.getSourceField().isEmpty() && !fm.getTargetField().isEmpty()) {
                            result.getMappings().add(fm);
                        }
                    }
                }

                // 解析摘要
                if (json.containsKey("summary")) {
                    result.setSummary(json.getStr("summary"));
                }

                // 计算总体置信度
                if (!result.getMappings().isEmpty()) {
                    double totalConfidence = result.getMappings().stream()
                            .mapToDouble(FieldMapping::getConfidence)
                            .average()
                            .orElse(0.5);
                    result.setConfidence(totalConfidence);
                }

                log.info("解析到 {} 个字段映射", result.getMappings().size());
            }
        } catch (Exception e) {
            log.error("解析 LLM 响应失败: {}", e.getMessage());
        }
    }

    /**
     * 备用规则分析方法（不使用 LLM）
     */
    private RuleAnalysisResult fallbackRuleAnalysis(String context, RuleAnalysisResult result) {
        result.setSummary("使用基础规则分析");

        // 预设的基础映射规则
        List<FieldMapping> defaultMappings = Arrays.asList(
                createMapping("井号", "井号", "基本信息", "井号[：:]*\\s*([^\n，,。]+)", true, 0.9),
                createMapping("目的层", "目的层", "基本信息", "目的层[：:]*\\s*([^\n，,。]+)", true, 0.9),
                createMapping("压裂液", "压裂液类型", "压裂设计", "压裂液[：:]*\\s*([^\n，,。]+)", true, 0.8),
                createMapping("入井液量", "入井液量", "压裂设计", "入井液量[：:]*\\s*([^\n，,。]+)", true, 0.8),
                createMapping("加砂量", "加砂量", "压裂设计", "加砂量[：:]*\\s*([^\n，,。]+)", true, 0.8),
                createMapping("施工排量", "施工排量", "压裂设计", "施工排量[：:]*\\s*([^\n，,。]+)", true, 0.8),
                createMapping("煤层埋深", "煤层埋深", "地质参数", "煤层埋深[：:]*\\s*([^\n，,。]+)", true, 0.7),
                createMapping("煤层厚度", "煤层厚度", "地质参数", "煤层厚度[：:]*\\s*([^\n，,。]+)", true, 0.7)
        );

        result.setMappings(defaultMappings);
        result.setConfidence(0.6);

        return result;
    }

    private FieldMapping createMapping(String source, String target, String section, String pattern, boolean required, double confidence) {
        FieldMapping fm = new FieldMapping();
        fm.setSourceField(source);
        fm.setTargetField(target);
        fm.setSourceSection(section);
        fm.setExtractionPattern(pattern);
        fm.setRequired(required);
        fm.setConfidence(confidence);
        return fm;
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
     * 保存规则到文件
     */
    public String saveRuleToFile(RuleAnalysisResult result) throws Exception {
        // 生成规则ID
        String ruleId = RULE_FILE_PREFIX + new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
        result.setRuleId(ruleId);

        // 确保目录存在
        Path rulesDir = Paths.get(RULES_DIR);
        if (!Files.exists(rulesDir)) {
            Files.createDirectories(rulesDir);
        }

        // 转换为 JSON
        JSONObject json = new JSONObject();
        json.set("ruleId", result.getRuleId());
        json.set("sourceDocName", result.getSourceDocName());
        json.set("targetDocName", result.getTargetDocName());
        json.set("summary", result.getSummary());
        json.set("createdAt", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(result.getCreatedAt()));
        json.set("confidence", result.getConfidence());

        JSONArray mappingsArray = new JSONArray();
        for (FieldMapping mapping : result.getMappings()) {
            JSONObject mappingJson = new JSONObject();
            mappingJson.set("sourceField", mapping.getSourceField());
            mappingJson.set("targetField", mapping.getTargetField());
            mappingJson.set("sourceSection", mapping.getSourceSection());
            mappingJson.set("extractionPattern", mapping.getExtractionPattern());
            mappingJson.set("valueExample", mapping.getValueExample());
            mappingJson.set("description", mapping.getDescription());
            mappingJson.set("required", mapping.isRequired());
            mappingJson.set("confidence", mapping.getConfidence());
            mappingsArray.add(mappingJson);
        }
        json.set("mappings", mappingsArray);

        // 保存文件
        Path filePath = rulesDir.resolve(ruleId + ".json");
        Files.write(filePath, json.toStringPretty().getBytes(StandardCharsets.UTF_8));

        log.info("规则已保存: {}", filePath);
        return ruleId;
    }

    /**
     * 加载规则
     */
    public RuleAnalysisResult loadRule(String ruleId) throws Exception {
        Path filePath = Paths.get(RULES_DIR, ruleId + ".json");
        if (!Files.exists(filePath)) {
            throw new FileNotFoundException("规则文件不存在: " + ruleId);
        }

        String content = new String(Files.readAllBytes(filePath), StandardCharsets.UTF_8);
        return parseRuleFromJson(content);
    }

    /**
     * 获取所有保存的规则
     */
    public List<RuleAnalysisResult> getAllRules() throws Exception {
        List<RuleAnalysisResult> rules = new ArrayList<>();
        Path rulesDir = Paths.get(RULES_DIR);

        if (!Files.exists(rulesDir)) {
            return rules;
        }

        Files.list(rulesDir)
                .filter(path -> path.toString().endsWith(".json"))
                .forEach(path -> {
                    try {
                        String content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
                        rules.add(parseRuleFromJson(content));
                    } catch (Exception e) {
                        log.error("加载规则失败: {}", path, e);
                    }
                });

        // 按创建时间倒序
        rules.sort((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()));
        return rules;
    }

    /**
     * 解析 JSON 为规则对象
     */
    private RuleAnalysisResult parseRuleFromJson(String content) {
        RuleAnalysisResult result = new RuleAnalysisResult();
        result.setMappings(new ArrayList<>());

        try {
            JSONObject json = new JSONObject(content);
            result.setRuleId(json.getStr("ruleId"));
            result.setSourceDocName(json.getStr("sourceDocName"));
            result.setTargetDocName(json.getStr("targetDocName"));
            result.setSummary(json.getStr("summary"));
            result.setConfidence(json.getDouble("confidence"));

            String createdAtStr = json.getStr("createdAt");
            result.setCreatedAt(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").parse(createdAtStr));

            JSONArray mappings = json.getJSONArray("mappings");
            for (int i = 0; i < mappings.size(); i++) {
                JSONObject mapping = mappings.getJSONObject(i);
                FieldMapping fm = new FieldMapping();
                fm.setSourceField(mapping.getStr("sourceField"));
                fm.setTargetField(mapping.getStr("targetField"));
                fm.setSourceSection(mapping.getStr("sourceSection"));
                fm.setExtractionPattern(mapping.getStr("extractionPattern"));
                fm.setValueExample(mapping.getStr("valueExample"));
                fm.setDescription(mapping.getStr("description"));
                fm.setRequired(mapping.getBool("required"));
                fm.setConfidence(mapping.getDouble("confidence"));
                result.getMappings().add(fm);
            }
        } catch (Exception e) {
            log.error("解析规则 JSON 失败: {}", e.getMessage());
        }

        return result;
    }

    /**
     * 使用规则提取数据
     */
    public Map<String, String> extractWithRules(MultipartFile sourceDoc, RuleAnalysisResult rule) throws Exception {
        Map<String, String> extractedData = new HashMap<>();
        Map<String, String> docContent = readDocumentContent(sourceDoc);

        for (FieldMapping mapping : rule.getMappings()) {
            String value = extractValueByPattern(docContent, mapping);
            if (value != null) {
                extractedData.put(mapping.getTargetField(), value);
            }
        }

        return extractedData;
    }

    /**
     * 根据模式提取值
     */
    private String extractValueByPattern(Map<String, String> docContent, FieldMapping mapping) {
        String pattern = mapping.getExtractionPattern();
        if (pattern == null || pattern.isEmpty()) {
            // 使用默认关键词搜索
            pattern = mapping.getSourceField() + "[：:]*\\s*([^\n，,。]+)";
        }

        try {
            java.util.regex.Pattern p = java.util.regex.Pattern.compile(pattern);
            for (Map.Entry<String, String> entry : docContent.entrySet()) {
                String searchText = entry.getKey() + "\n" + entry.getValue();
                java.util.regex.Matcher m = p.matcher(searchText);
                if (m.find()) {
                    return m.group(1).trim();
                }
            }
        } catch (Exception e) {
            log.warn("提取失败 {}: {}", mapping.getTargetField(), e.getMessage());
        }

        return null;
    }

    /**
     * 删除规则
     */
    public void deleteRule(String ruleId) throws Exception {
        Path filePath = Paths.get(RULES_DIR, ruleId + ".json");
        if (Files.exists(filePath)) {
            Files.delete(filePath);
            log.info("规则已删除: {}", ruleId);
        }
    }
}
