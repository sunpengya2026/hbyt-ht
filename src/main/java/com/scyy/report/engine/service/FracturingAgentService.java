package com.scyy.report.engine.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 压裂设计文档生成智能体 —— 内置规格（Spec）。
 *
 * <p>规格来源：{@code classpath:agent/fracturing-agent-spec.json}，内容固化自
 * 《压裂工程设计方案智能生成-模板梳理-1011-批注优化版-v2.docx》的正文结构与 21 条批注规则。
 *
 * <p><b>设计意图</b>：把「文档结构」和「数据来源」从用户每次上传的模板文件，变成系统内置资产。
 * 用户此后只需提供地质设计文档（或井号），智能体按内置规格自行决定：每章内容从哪取、
 * 怎么取、取不到时用什么兜底，不再需要上传模板。
 *
 * <p><b>与旧链路的关系</b>：旧的 {@code POST /v1/annotation/structure} +
 * {@code POST /v1/annotation/read} 需要用户上传模板；本服务输出的 {@link SectionSpec}
 * 与旧接口的 {@code Section} 结构兼容（level/title/no/order），可直接用于
 * {@link WordExportService#exportHtmlToDocx} 的模板骨架。
 */
@Slf4j
@Service
public class FracturingAgentService {

    /** 智能体编码 */
    public static final String AGENT_CODE = "FRACTURING_DESIGN_AGENT";

    /** 内置规格资源 */
    private static final String SPEC_RESOURCE = "agent/fracturing-agent-spec.json";

    /** 落库使用的模板编码（与 COMM_DOC_TEMPLATE 对应） */
    public static final String TEMPLATE_CODE = "FRACTURING";

    private final ObjectMapper objectMapper = new ObjectMapper();

    private volatile JsonNode spec;

    @PostConstruct
    void load() {
        try (InputStream in = new ClassPathResource(SPEC_RESOURCE).getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            this.spec = objectMapper.readTree(new String(bo.toByteArray(), StandardCharsets.UTF_8));
            log.info("压裂设计生成智能体规格已载入：{} 个字段，{} 个章节",
                    fields().size(), sections().size());
        } catch (Exception e) {
            log.error("载入压裂设计生成智能体规格失败: {}", e.getMessage());
            this.spec = objectMapper.createObjectNode();
        }
    }

    /* ============================================================
     *  规格读取
     * ============================================================ */

    /** 规格根节点（永不为 null）。 */
    public JsonNode raw() {
        JsonNode s = spec;
        return s == null ? objectMapper.createObjectNode() : s;
    }

    public String agentName() {
        return text(raw(), "agentName", "压裂设计文档生成智能体");
    }

    public String version() {
        return text(raw(), "version", "1.0.0");
    }

    /** 字段定义列表（顺序即规格顺序）。 */
    public List<JsonNode> fields() {
        return arrayOf(raw().get("fields"));
    }

    /**
     * 章节定义列表，已按 {@code order} 排序。
     *
     * <p>排序是必需的：规格里 JSON 顺序就是文档顺序，但为防止人工编辑时插错位置，
     * 这里统一按 {@code order} 字段稳定排序。
     */
    public List<JsonNode> sections() {
        List<JsonNode> list = arrayOf(raw().get("sections"));
        list.sort((a, b) -> Integer.compare(a.path("order").asInt(0), b.path("order").asInt(0)));
        return list;
    }

    /** 只取某一层级的章节。 */
    public List<JsonNode> sectionsOfLevel(int level) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode s : sections()) {
            if (s.path("level").asInt(1) == level) out.add(s);
        }
        return out;
    }

    /** 按 key 取字段定义。 */
    public JsonNode field(String key) {
        for (JsonNode f : fields()) {
            if (key != null && key.equals(f.path("key").asText())) return f;
        }
        return null;
    }

    /** 按 key 取章节定义。 */
    public JsonNode section(String key) {
        for (JsonNode s : sections()) {
            if (key != null && key.equals(s.path("key").asText())) return s;
        }
        return null;
    }

    /** 取某个章节声明的字段 key 列表。 */
    public List<String> fieldKeysOf(JsonNode section) {
        List<String> out = new ArrayList<>();
        JsonNode arr = section == null ? null : section.get("fields");
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) out.add(n.asText());
        }
        return out;
    }

    /** 封面定义。 */
    public JsonNode cover() {
        JsonNode c = raw().get("cover");
        return c == null ? objectMapper.createObjectNode() : c;
    }

    /** 页面定义。 */
    public JsonNode page() {
        JsonNode p = raw().get("page");
        return p == null ? objectMapper.createObjectNode() : p;
    }

    public String headerText() {
        return text(raw(), "headerText", "{#wellName}井压裂工程设计");
    }

    public String footerText() {
        return text(raw(), "footerText", "第 {#page} 页 共 {#pages} 页");
    }

    public String tocEnabled() {
        return text(raw(), "tocEnabled", "1");
    }

    public int tocDepth() {
        return raw().path("tocDepth").asInt(3);
    }

    /** 设计执行的标准（[标准号, 名称] 二元组）。 */
    public List<String[]> standards() {
        List<String[]> out = new ArrayList<>();
        for (JsonNode n : arrayOf(raw().get("standards"))) {
            if (n.isArray() && n.size() >= 2) {
                out.add(new String[]{n.get(0).asText(), n.get(1).asText()});
            }
        }
        return out;
    }

    /** 压裂液检测指标表。 */
    public List<JsonNode> fluidStandards() {
        return arrayOf(raw().get("fluidStandards"));
    }

    /** 泵注程序配置。 */
    public JsonNode pumpProgram() {
        JsonNode p = raw().get("pumpProgram");
        return p == null ? objectMapper.createObjectNode() : p;
    }

    /**
     * 压前测试（小压测试）泵注程序模板。
     *
     * <p>含 12方 / 15方 两套内置档位，由用户在生成页面选择；
     * 对应工程设计文档章节「六、压前测试（小压测试）泵注程序」。
     */
    public JsonNode preTestProgram() {
        JsonNode p = raw().get("preTestProgram");
        return p == null ? objectMapper.createObjectNode() : p;
    }

    /**
     * 把内置规格转换成「模板骨架 JSON」。
     *
     * <p>目的是让内置智能体复用现有的 {@link WordExportService} 排版链路：
     * 骨架只保留 {@code key/no/title/level/order/boilerplate} 五要素，
     * 生成策略相关的字段（generation/fields/locate）不进入骨架，避免污染导出逻辑。
     */
    public String sectionsJson() {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (JsonNode s : sections()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"key\":").append(quote(s.path("key").asText()))
                    .append(",\"no\":").append(quote(s.path("no").asText("")))
                    .append(",\"title\":").append(quote(s.path("title").asText("")))
                    .append(",\"level\":").append(s.path("level").asInt(1))
                    .append(",\"order\":").append(s.path("order").asInt(0));
            String boiler = s.path("boilerplate").asText("");
            if (!boiler.isEmpty()) {
                sb.append(",\"boilerplate\":").append(quote(boiler));
            }
            sb.append('}');
        }
        return sb.append(']').toString();
    }

    /**
     * 输出「数据来源规则清单」，供前端/接口展示或人工核对。
     *
     * <p>每条形如：{@code 字段名 | 类型 | 来源 | 规则}。
     */
    public List<Map<String, Object>> fieldRules() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode f : fields()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", f.path("key").asText());
            m.put("label", f.path("label").asText());
            m.put("type", f.path("type").asText());
            m.put("source", f.path("source").asText());
            m.put("rule", f.path("rule").asText());
            m.put("annotationRef", f.path("annotationRef").asText(""));
            m.put("coverage", joinCoverage(f.get("coverage")));
            out.add(m);
        }
        return out;
    }

    /**
     * 输出「章节 → 生成策略」清单，供前端展示智能体能力边界。
     */
    public List<Map<String, Object>> sectionPlan() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode s : sections()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", s.path("key").asText());
            m.put("no", s.path("no").asText(""));
            m.put("title", s.path("title").asText(""));
            m.put("level", s.path("level").asInt(1));
            m.put("generation", s.path("generation").asText(""));
            m.put("fields", fieldKeysOf(s));
            String boiler = s.path("boilerplate").asText("");
            m.put("boilerplateLength", boiler.length());
            out.add(m);
        }
        return out;
    }

    /**
     * 规格自检：返回缺失项列表（空表示健康）。
     *
     * <p>检查项：每个章节引用的字段必须存在；每个字段必须有 rule；
     * 一级章节必须至少有一条；章节 key 不得重复。
     */
    public List<String> validate() {
        List<String> problems = new ArrayList<>();
        if (raw().isMissingNode() || raw().size() == 0) {
            problems.add("规格未载入");
            return problems;
        }
        List<JsonNode> secs = sections();
        if (secs.isEmpty()) problems.add("章节列表为空");
        if (fields().isEmpty()) problems.add("字段列表为空");

        java.util.Set<String> keys = new java.util.HashSet<>();
        for (JsonNode s : secs) {
            String key = s.path("key").asText();
            if (key.isEmpty()) {
                problems.add("存在无 key 的章节：" + s.path("title").asText());
                continue;
            }
            if (!keys.add(key)) problems.add("章节 key 重复：" + key);
            for (String fk : fieldKeysOf(s)) {
                if (field(fk) == null) problems.add("章节 " + key + " 引用了不存在的字段：" + fk);
            }
            if (s.path("level").asInt(1) == 1 && s.path("generation").asText("").isEmpty()) {
                problems.add("一级章节缺少 generation：" + key);
            }
        }
        for (JsonNode f : fields()) {
            // rule 既可能是字符串（普通抽取规则），也可能是对象（智能计算类字段的结构化规则，
            // 含 description/columns/generationModes）。asText() 对 Object 节点返回空串，
            // 直接判空会把这类字段误报为「缺少 rule」。
            JsonNode rule = f.path("rule");
            boolean hasRule = rule.isObject()
                    ? !rule.path("description").asText("").isEmpty()
                    : !rule.asText("").isEmpty();
            if (!hasRule) {
                problems.add("字段缺少 rule：" + f.path("key").asText());
            }
        }
        return problems;
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    private static List<JsonNode> arrayOf(JsonNode n) {
        List<JsonNode> out = new ArrayList<>();
        if (n != null && n.isArray()) {
            for (JsonNode x : n) out.add(x);
        }
        return out;
    }

    private static String text(JsonNode parent, String field, String def) {
        if (parent == null) return def;
        JsonNode n = parent.get(field);
        if (n == null || n.isNull()) return def;
        String v = n.asText();
        return v == null || v.isEmpty() ? def : v;
    }

    private static String joinCoverage(JsonNode n) {
        if (n == null || !n.isArray()) return "";
        List<String> parts = new ArrayList<>();
        for (JsonNode x : n) parts.add(x.asText());
        return String.join(",", parts);
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }

    /** 供调用方列出的生成策略说明（枚举语义，便于前端做图例）。 */
    public static Map<String, String> generationLegend() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("FIELDS", "按声明字段逐一渲染（一级章节容器）");
        m.put("FIELD_TEXT", "字段值作为正文段落");
        m.put("FIELD_TABLE", "字段值作为表格");
        m.put("TEMPLATE_TEXT", "内置固定文本（含占位符替换）");
        m.put("PUMP_PROGRAM", "按泵注公式自动生成多段泵注表");
        m.put("PRE_TEST_PROGRAM", "内置压前测试（小压测试）泵注表，按档位取一套");
        m.put("PUMP_PROGRAM_WITH_PRETEST", "施工泵注程序整章：先小压测试表，再逐段主压裂泵注表");
        m.put("LLM", "结合上游字段由大模型归纳生成");
        m.put("MIXED", "容器章节，内容来自子章节");
        m.put("FIGURES", "附图容器");
        m.put("SOURCE_FIGURE", "从源文档按图题匹配图片");
        m.put("USER_UPLOAD", "需用户上传图片");
        m.put("STANDARDS", "内置标准清单表");
        m.put("FLUID_STANDARD", "内置压裂液检测指标表");
        m.put("PENDING_DEV", "待开发，输出占位提示");
        return m;
    }

    /** 只读的章节 key 集合（调试用）。 */
    public List<String> sectionKeys() {
        List<String> out = new ArrayList<>();
        for (JsonNode s : sections()) out.add(s.path("key").asText());
        return Collections.unmodifiableList(out);
    }

    /** 章节树（level 1 → children），便于前端渲染大纲。 */
    public List<Map<String, Object>> sectionTree() {
        List<Map<String, Object>> roots = new ArrayList<>();
        Map<String, Map<String, Object>> stack = new LinkedHashMap<>();
        for (JsonNode s : sections()) {
            int level = s.path("level").asInt(1);
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("key", s.path("key").asText());
            node.put("no", s.path("no").asText(""));
            node.put("title", s.path("title").asText(""));
            node.put("level", level);
            node.put("generation", s.path("generation").asText(""));
            List<Map<String, Object>> kids = new ArrayList<>();
            node.put("children", kids);

            if (level <= 1) {
                roots.add(node);
            } else {
                Map<String, Object> parent = findParent(stack, level);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> pc = parent == null
                        ? null : (List<Map<String, Object>>) parent.get("children");
                if (pc != null) pc.add(node); else roots.add(node);
            }
            stack.put(node.get("key").toString(), node);
        }
        return roots;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> findParent(Map<String, Map<String, Object>> stack, int level) {
        List<Map<String, Object>> all = new ArrayList<>(stack.values());
        for (int i = all.size() - 1; i >= 0; i--) {
            Map<String, Object> n = all.get(i);
            if ((Integer) n.get("level") < level) return n;
        }
        return null;
    }

    /** 便捷：把 [a,b] 形式的 JSON 数组转 List<List<String>>（标准表用）。 */
    public static List<List<String>> toRows(JsonNode rowsNode) {
        List<List<String>> out = new ArrayList<>();
        if (rowsNode == null || !rowsNode.isArray()) return out;
        for (JsonNode row : rowsNode) {
            List<String> cells = new ArrayList<>();
            if (row.isArray()) {
                for (JsonNode c : row) cells.add(c.asText());
            }
            out.add(cells);
        }
        return out;
    }

    /** 便捷：逗号分隔字符串转 list。 */
    public static List<String> splitPipe(String s) {
        if (s == null || s.trim().isEmpty()) return new ArrayList<>();
        return Arrays.asList(s.split("\\|"));
    }
}
