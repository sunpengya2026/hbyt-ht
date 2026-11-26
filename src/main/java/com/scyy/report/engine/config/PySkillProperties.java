package com.scyy.report.engine.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Python 技能服务配置。
 *
 * <p>对应 {@code application.yml} 的 {@code py-skill} 段：
 * <pre>
 * py-skill:
 *   enabled: true
 *   base-url: http://127.0.0.1:5001
 *   connect-timeout-ms: 2000
 *   read-timeout-ms: 30000
 *   fail-fast: false
 *   skills:
 *     curve: true      # 煤岩破碎指数解析走 Python
 *     text: true       # LLM 章节生成走 Python
 *     annotation: true # 模板批注归一化走 Python
 * </pre>
 *
 * <p><b>设计要点：默认全关。</b>{@code enabled=false} 时所有技能调用直接返回
 * 「未启用」，Java 侧走原有实现 —— 保证「Python 服务没部署」这件事
 * 永远不会成为线上故障。
 */
@Data
@Component
@ConfigurationProperties(prefix = "py-skill")
public class PySkillProperties {

    /** 总开关。false 时所有调用短路，不影响任何既有功能 */
    private boolean enabled = false;

    /** 服务地址，不含末尾斜杠 */
    private String baseUrl = "http://127.0.0.1:5001";

    /**
     * 连接超时。
     *
     * <p>必须短（默认 2s）：本机服务连不上时应该 2 秒内失败并降级，
     * 而不是挂 30 秒让整个章节生成卡住。
     */
    private int connectTimeoutMs = 2000;

    /**
     * 读超时。
     *
     * <p>默认 30s 是给「LLM 章节生成」留的余量 —— 那个技能内部还要调大模型。
     * 曲线解析走同一个值虽然偏大，但它是纯计算，正常情况下几十毫秒就返回，
     * 真超时了说明服务确实挂了。
     */
    private int readTimeoutMs = 30000;

    /**
     * 是否快速失败。
     *
     * <p>false（默认）：单次调用失败只记日志 + 降级，不影响后续调用。
     * true：一次失败即熔断 60 秒，期间所有调用直接短路 —— 用于
     * 「已知 Python 服务挂了，不想每次都等超时」的场景。
     */
    private boolean failFast = false;

    /** 单个技能开关，可精准关闭某个技能而不影响其他 */
    private Skills skills = new Skills();

    @Data
    public static class Skills {
        /** 煤岩破碎指数 / 曲线解析 */
        private boolean curve = false;

        /** LLM 章节文本生成 */
        private boolean text = false;

        /**
         * 模板批注归一化。
         *
         * <p>把模板里的 Word 批注做「分类 + 过滤 + 补壳」：
         * 剔除字体字号类纯格式批注、把口语批注补成可执行指令。
         * <b>只做归一化，不做内容生成</b> —— 内容来源仍是源文档。
         */
        private boolean annotation = false;
    }

    /**
     * 判断某技能是否可用（总开关 + 单技能开关都为真）。
     */
    public boolean isSkillOn(String name) {
        if (!enabled) {
            return false;
        }
        if (skills == null) {
            return false;
        }
        switch (name) {
            case "curve":
                return skills.isCurve();
            case "text":
                return skills.isText();
            case "annotation":
                return skills.isAnnotation();
            default:
                return false;
        }
    }

    /** 已启用的技能名列表，仅用于启动日志 */
    public List<String> enabledSkills() {
        List<String> out = new ArrayList<>();
        if (!enabled) {
            return out;
        }
        if (skills != null) {
            if (skills.isCurve()) {
                out.add("curve");
            }
            if (skills.isText()) {
                out.add("text");
            }
            if (skills.isAnnotation()) {
                out.add("annotation");
            }
        }
        return out;
    }

    /** 去掉末尾斜杠的 baseUrl */
    public String normalizedBaseUrl() {
        if (baseUrl == null) {
            return "";
        }
        String s = baseUrl.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
