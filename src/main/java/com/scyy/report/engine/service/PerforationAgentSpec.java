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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 射孔方案智能生成 Agent —— 内置规格（Spec）。
 *
 * <p>规格来源：{@code classpath:agent/perforation-agent-spec.json}。
 */
@Slf4j
@Service
public class PerforationAgentSpec {

    /** 智能体编码 */
    public static final String AGENT_CODE = "PERFORATION_DESIGN_AGENT";

    /** 内置规格资源 */
    private static final String SPEC_RESOURCE = "agent/perforation-agent-spec.json";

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
            log.info("射孔方案智能生成 Agent 规格已载入：版本 {}", version());
        } catch (Exception e) {
            log.error("载入射孔方案智能生成 Agent 规格失败: {}", e.getMessage());
            this.spec = objectMapper.createObjectNode();
        }
    }

    /** 规格根节点（永不为 null）。 */
    public JsonNode raw() {
        JsonNode s = spec;
        return s == null ? objectMapper.createObjectNode() : s;
    }

    public String agentName() {
        return text(raw(), "name", "射孔方案智能生成Agent");
    }

    public String version() {
        return text(raw(), "version", "1.0.0");
    }

    public String description() {
        return text(raw(), "description", "");
    }

    /** 取射孔方式模板规则。 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> templateRules(String perforationMethod) {
        JsonNode templates = raw().get("templates");
        if (templates == null || !templates.isObject()) {
            return new LinkedHashMap<>();
        }
        JsonNode t = templates.get(perforationMethod);
        if (t == null || !t.isObject()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> map = new LinkedHashMap<>();
        t.fields().forEachRemaining(entry -> map.put(entry.getKey(), entry.getValue().asText()));
        return map;
    }

    /**
     * 按「模板 + 段号」取射孔方式。
     *
     * <p>业务口径（2026-11-16）：
     * <ul>
     *   <li>全程固井：第 1 段「油管传输」，其余段「电缆输送」</li>
     *   <li>滑套压裂：第 1 段「滑套开启后压裂」，其余段「电缆输送」</li>
     *   <li>半程固井：全部段「电缆输送」</li>
     * </ul>
     *
     * <p>取值优先级：
     * {@code perforationTypeFirst/Others}（新二元结构）→ {@code perforationType}（旧单值兜底）。
     * 兜底是必须的：旧 spec 只有单值，若模板被替换成旧格式，这里不能返回 null
     * ——否则「射孔方式」整列静默变空，且一路无报错。
     *
     * @param perforationMethod 模板名（全程固井 / 半程固井 / 滑套压裂）
     * @param stageNo           段号，从 1 开始；≤0 时按「其余段」处理
     */
    public String perforationTypeOf(String perforationMethod, int stageNo) {
        Map<String, Object> rules = templateRules(perforationMethod);
        if (rules.isEmpty()) return perforationMethod;   // spec 缺失时退回模板名，至少不空
        String key = stageNo <= 1 ? "perforationTypeFirst" : "perforationTypeOthers";
        Object v = rules.get(key);
        if (v == null || String.valueOf(v).isEmpty()) {
            // 旧格式兜底：只有单值 perforationType
            v = rules.get("perforationType");
        }
        if (v == null) return "";
        return String.valueOf(v);
    }

    /** 所有模板名称列表。 */
    public List<String> templateNames() {
        List<String> out = new ArrayList<>();
        JsonNode templates = raw().get("templates");
        if (templates != null && templates.isObject()) {
            templates.fieldNames().forEachRemaining(out::add);
        }
        return out;
    }

    /** 输入参数说明。 */
    public List<Map<String, Object>> inputs() {
        return nodeToMapList(raw().get("inputs"));
    }

    /** 计算参数说明。 */
    public List<Map<String, Object>> params() {
        return nodeToMapList(raw().get("params"));
    }

    /** 输出说明。 */
    public List<Map<String, Object>> outputs() {
        return nodeToMapList(raw().get("outputs"));
    }

    /** 规格自检。 */
    public List<String> validate() {
        List<String> problems = new ArrayList<>();
        if (raw().isMissingNode() || raw().size() == 0) {
            problems.add("规格未载入");
            return problems;
        }
        if (agentName().isEmpty()) problems.add("缺少 name");
        if (version().isEmpty()) problems.add("缺少 version");
        JsonNode templates = raw().get("templates");
        if (templates == null || !templates.isObject() || templates.size() == 0) {
            problems.add("缺少 templates");
        }
        return problems;
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    private static String text(JsonNode parent, String field, String def) {
        if (parent == null) return def;
        JsonNode n = parent.get(field);
        if (n == null || n.isNull()) return def;
        String v = n.asText();
        return v == null || v.isEmpty() ? def : v;
    }

    private List<Map<String, Object>> nodeToMapList(JsonNode node) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (node == null || !node.isObject()) return out;
        node.fields().forEachRemaining(entry -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", entry.getKey());
            JsonNode v = entry.getValue();
            if (v.isObject()) {
                v.fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asText()));
            } else {
                m.put("value", v.asText());
            }
            out.add(m);
        });
        return out;
    }
}
