package com.scyy.report.engine.service.pyskill;

import com.fasterxml.jackson.databind.JsonNode;
import com.scyy.report.engine.config.LLMProperties;
import com.scyy.report.engine.config.PySkillProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 章节文本生成的「Python 优先 + Java 兜底」门面。
 *
 * <p>对应 {@code FracturingDesignAgent.renderByLlm()} 中「调模型拿正文」这一段。
 * 原有实现保留不动，本类只提供一条可选的旁路：
 *
 * <pre>
 *   renderByLlm()
 *     ├─ Python 技能可用 → TextSkillFacade.generate() → 直接拿段落
 *     └─ 不可用 / 失败   → 原 llmService.generate(prompt, input)（原样不动）
 * </pre>
 *
 * <h3>为什么值得绕这一道</h3>
 *
 * <p>原实现把提示词硬编码在 Java 里（`renderByLlm` 的兜底分支拼了一百多行字符串）。
 * 改一句提示词要重新打包 143MB 的 jar，而且没法 A/B 对比。
 * 搬到 Python 后提示词是模板文件，改完重启 Python 服务（几百毫秒）即可生效。
 *
 * <h3>超时口径必须对齐（关键）</h3>
 *
 * <p>实测 2026-11-15：Python 侧一次**成功**调用耗时 <b>105 秒</b>。
 * 起初 Java 侧 {@code agent.section-llm.timeout-ms} 是 25000ms，
 * 若不在 Python 侧收紧超时，「Java 先放弃、Python 还在跑」会成为常态 ——
 * 每次生成都白烧一次 LLM 调用，章节照样占位，比不接 Python 更差。
 *
 * <p>后来的决策反过来：<b>把 Java 侧放宽到 120 秒</b>，让这条链路真正跑通。
 * 依据是两种取舍的实际对比 ——
 * {@code 25 秒 → 用户等 25 秒看到占位（内容永远为空）}，
 * {@code 120 秒 → 用户等 2 分钟拿到真实正文}。选后者。
 *
 * <p>本类仍然把超时**从 Java 配置传下去**，不写死在 Python：
 * {@code timeoutSec = sectionLlmTimeoutMs / 1000 - 5}（留 5 秒给传输），
 * 低于 8 秒则不下发（说明业务把超时调得太小，Python 注定来不及）。
 * 这样即使日后有人把 timeout-ms 改回 30 秒，行为也是「自动回退 Java」
 * 而不是「两个进程各烧一次」。
 */
@Slf4j
@Service
public class TextSkillFacade {

    @Autowired
    private PySkillClient client;

    @Autowired
    private PySkillProperties props;

    @Autowired(required = false)
    private LLMProperties llmProperties;

    /**
     * 生成结果。
     */
    public static class TextResult {
        /** 是否成功拿到正文 */
        public boolean ok;

        /** 段落列表（已清洗掉 Markdown 装饰） */
        public List<String> paragraphs = new ArrayList<>();

        /** 耗时 */
        public long costMs;

        /** 使用的模板，便于判断走的是专用模板还是兜底模板 */
        public String template;

        /** 失败原因 */
        public String error;

        /** 给用户看的修复提示 */
        public String hint;

        public String joinText() {
            return String.join("\n", paragraphs);
        }
    }

    /**
     * 调 Python 侧生成章节文本。
     *
     * @param sectionKey   章节 key（如 C8-4-2），决定用哪个提示词模板
     * @param sectionTitle 章节标题
     * @param wellParams   井参（中文标签 → 值），空值会被 Python 侧自动跳过
     * @param requirement  spec 里的 llmPrompt，作为额外要求拼入
     * @param javaTimeoutMs Java 侧为这个章节预留的总超时
     * @return 永不返回 null；失败时 {@code ok=false}
     */
    public TextResult generate(String sectionKey, String sectionTitle,
                               Map<String, String> wellParams, String requirement,
                               long javaTimeoutMs) {
        TextResult out = new TextResult();

        if (!props.isSkillOn("text")) {
            out.error = "技能未启用（py-skill.skills.text=false）";
            return out;
        }

        // 超时换算：留 5 秒给 HTTP 传输 + JSON 序列化 + Java 侧自己的重试退避
        long timeoutSec = javaTimeoutMs / 1000 - 5;
        if (timeoutSec < 8) {
            out.error = "Java 侧超时预算 " + javaTimeoutMs + "ms 不足以让 Python 完成一次 LLM 调用"
                    + "（建议 >= 13000ms）";
            out.hint = "调大 agent.section-llm.timeout-ms，或关闭 py-skill.skills.text 走 Java 原生实现";
            return out;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sectionKey", sectionKey == null ? "" : sectionKey);
        payload.put("sectionTitle", sectionTitle == null ? "" : sectionTitle);
        payload.put("wellParams", wellParams == null ? Collections.emptyMap() : wellParams);
        if (requirement != null && !requirement.trim().isEmpty()) {
            payload.put("requirement", requirement);
        }
        payload.put("llm", buildLlmConfig(timeoutSec));

        PySkillClient.SkillResult r = client.call("text", payload);
        out.costMs = r.getCostMs();

        if (!r.isOk()) {
            out.error = r.getError();
            out.hint = r.getHint();
            return out;
        }

        JsonNode d = r.getData();
        JsonNode arr = d.path("paragraphs");
        if (arr.isArray()) {
            for (JsonNode p : arr) {
                String t = p.asText("").trim();
                if (!t.isEmpty()) {
                    out.paragraphs.add(t);
                }
            }
        }
        if (out.paragraphs.isEmpty()) {
            out.error = "Python 返回成功但段落为空";
            return out;
        }
        out.ok = true;
        out.template = d.path("template").asText("");
        return out;
    }

    /**
     * 把 Java 侧的 LLM 配置传给 Python。
     *
     * <p>为什么不写在 Python 的配置文件里：LLM 的地址/Key/模型名在
     * {@code application.yml}（或 Nacos）里已经有一份，Python 再配一份必然漂移。
     * 由 Java 下发，保证两边用的是同一个网关、同一个模型。
     *
     * <p>⚠️ Key 会出现在 Python 侧的 HTTP 请求体里。Python 服务只绑 127.0.0.1，
     * 且不打日志输出 payload，可接受。若将来要把 Python 服务暴露到网络，
     * 必须先改成「Java 侧直接透传 Authorization，Python 不落地 Key」。
     */
    private Map<String, Object> buildLlmConfig(long timeoutSec) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        if (llmProperties == null) {
            return cfg;
        }
        cfg.put("baseUrl", llmProperties.getBaseUrl());
        cfg.put("apiKey", llmProperties.getApiKey());
        // 🔴 这里必须固定用 chat 协议 + chat 模型，不能跟主链路走。
        //    Python 侧（python-skills）只实现了 OpenAI /chat/completions，
        //    不知道 /responses 协议；而 2026-11-15 实测 deepseek 在 chat 端点返
        //    403 forbidden model。若把 llm.model 原样下发（现为 deepseek-v4.1-flash），
        //    Python 侧每次都会 403 → 技能全灭，且报错看起来像「Key 不对」，极难排查。
        cfg.put("api", "chat");
        cfg.put("model", llmProperties.modelFor(false));
        cfg.put("temperature", llmProperties.getTemperature());
        // 单章节不需要 8192 那么大的预算，压到 4096 能显著缩短生成时间
        cfg.put("maxTokens", Math.min(llmProperties.getMaxTokens(), 4096));
        cfg.put("timeoutSec", timeoutSec);
        cfg.put("verifySsl", !llmProperties.isTrustAllCerts());
        return cfg;
    }

    /**
     * 汇总井参供 Python 拼提示词。
     *
     * <p>键是**中文标签**，因为 Python 侧模板直接把它拼进正文给模型看。
     * 空值这里就丢掉，不必等 Python 侧再过滤一遍。
     */
    public Map<String, String> collectWellParams(Map<String, String> ctx) {
        Map<String, String> out = new LinkedHashMap<>();
        if (ctx == null) {
            return out;
        }
        String[][] mapping = {
                {"井名", "wellName"},
                {"井组", "wellGroup"},
                {"目的层", "targetLayer"},
                {"射孔方式", "perforationMethod"},
                {"射孔方向", "perforationDirection"},
                {"压裂井段顶(m)", "wellSectionStart"},
                {"压裂井段底(m)", "wellSectionEnd"},
                {"压裂井段长(m)", "wellSectionLength"},
                {"射孔位置", "perforationPosition"},
        };
        for (String[] m : mapping) {
            String v = ctx.get(m[1]);
            if (v != null && !v.trim().isEmpty()) {
                out.put(m[0], v.trim());
            }
        }
        return out;
    }
}
