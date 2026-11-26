package com.scyy.report.engine.controller;

import com.scyy.report.engine.config.PySkillProperties;
import com.scyy.report.engine.service.pyskill.PySkillClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Python 技能服务运维接口。
 *
 * <p>只做观测，不做业务。放在这里而不是混进 {@code FracturingAgentController}
 * 是因为它服务于**运维排障**而非文档生成 —— 出问题时不想在一堆业务接口里找。
 */
@Slf4j
@RestController
@RequestMapping("/v1/py-skill")
public class PySkillController {

    @Autowired
    private PySkillClient client;

    @Autowired
    private PySkillProperties props;

    /**
     * 章节级 LLM 超时，与 {@code FracturingDesignAgent} 读同一个配置项。
     *
     * <p>刻意再读一遍而不是去问 Agent：本控制器服务于运维排障，
     * 不应该为了取一个数字而依赖一条很重的生成链路。
     * 但两处必须跟着同一个 {@code @Value} 键，否则「自检说够用、真实生成却超时」。
     */
    @org.springframework.beans.factory.annotation.Value("${agent.section-llm.timeout-ms:25000}")
    private long javaSectionLlmTimeoutMs = 25000L;

    @Autowired(required = false)
    private com.scyy.report.engine.service.pyskill.TextSkillFacade textSkillFacade;

    /**
     * 技能状态总览。
     *
     * <p>一次看全：配置开关、真实探活结果、历史调用统计、熔断状态。
     * 排障时先打这个接口，能立刻分清是「没开」还是「开了但服务没起」。
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("config", snapshot());
        out.put("stats", client.stats());

        if (props.isEnabled()) {
            Map<String, Object> h = client.health();
            out.put("health", h);
            out.put("reachable", h != null);
            if (h == null) {
                out.put("hint", "Python 服务不可达。启动方式：cd python-skills && "
                        + "python -m uvicorn app.main:app --host 127.0.0.1 --port 5001");
            }
        } else {
            out.put("reachable", false);
            out.put("hint", "py-skill.enabled=false，本层未启用。改为 true 并配 skills.* 后重启");
        }
        return out;
    }

    /**
     * 探活。不依赖缓存，直接打 Python 的 /health。
     */
    @GetMapping("/ping")
    public Map<String, Object> ping() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!props.isEnabled()) {
            out.put("ok", false);
            out.put("reason", "py-skill.enabled=false");
            return out;
        }
        Map<String, Object> h = client.health();
        out.put("ok", h != null);
        out.put("health", h);
        return out;
    }

    /**
     * 自检：走一次**真实的技能调用**（不是探活）。
     *
     * <p>为什么需要它：{@code /ping} 只证明 HTTP 通，{@code /status} 只证明服务活着，
     * 两者都测不出「请求体结构对不对」「技能逻辑能不能跑」。上线前想确认整条
     * Java→Python 链路，除了真上传一份 Excel 之外就没有抓手了 —— 而上传要依赖
     * 达梦、文档中心、前端一整串，任何一环断了都测不了技能层。
     *
     * <p>样本是固定的 {@code tests/curve_payload.json} 同源数据，刻意含三个坑：
     * 全角空格表头、{@code pressure_mse} 与 {@code MSE} 并存、MSE 混入两个异常值。
     * 若返回 {@code ok:true} 且 {@code outliers} 有两条，说明列识别与 MAD 判定都正常。
     */
    @GetMapping("/selftest")
    public Map<String, Object> selftest() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!props.isEnabled() || !props.isSkillOn("curve")) {
            out.put("ok", false);
            out.put("reason", "curve 技能未启用（py-skill.enabled + py-skill.skills.curve）");
            return out;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("fileName", "selftest.xlsx");
        payload.put("headers", SelfTestData.HEADERS);
        payload.put("rows", SelfTestData.ROWS);
        payload.put("stages", SelfTestData.STAGES);

        PySkillClient.SkillResult r = client.call("curve", payload);
        out.put("ok", r.isOk());
        out.put("kind", r.getKind().name());
        out.put("costMs", r.getCostMs());
        if (!r.isOk()) {
            out.put("error", r.getError());
            out.put("hint", r.getHint());
            return out;
        }
        // 只回关键结论，别把整份 analyses 吐出来（太长，运维也看不懂）
        com.fasterxml.jackson.databind.JsonNode d = r.getData();
        Map<String, Object> summary = new LinkedHashMap<>();
        // ⚠️ 键名是 mapping 不是 columns —— Python 侧 analyze() 里就叫 mapping，
        // 这里取错只会返回 null，不会报错
        summary.put("mapping", d.path("mapping"));
        summary.put("collarDepths", d.path("collarDepths"));
        summary.put("stageStatistics", d.path("stageStatistics"));
        summary.put("outliers", d.path("outliers"));
        summary.put("warnings", d.path("warnings"));
        out.put("data", summary);
        out.put("assertion", assertSample(d));
        out.put("stats", client.stats());
        return out;
    }

    /**
     * 对自检结果做断言，返回逐项通过/失败。
     *
     * <p>光看 JSON 判断不了「对不对」—— 运维看到 {@code ok:true} 就以为好了，
     * 但可能列全认错、异常点一个没抓。把预期写死在代码里，红绿一目了然。
     */
    private Map<String, Object> assertSample(com.fasterxml.jackson.databind.JsonNode d) {
        Map<String, Object> a = new LinkedHashMap<>();
        com.fasterxml.jackson.databind.JsonNode m = d.path("mapping");

        // 1) pressure_mse 不能被 MSE 抢走，也不能反过来抢
        //    HEADERS = [井深(0), pressure_mse(1), MSE(2), 全烃(3), 伽马(4), 夹层时差(5),
        //               地层应力(6), 钻速(7), 钻压(8), 转速(9), 井斜(10), 下　深(11)]
        //    ⚠️ 这里最容易写错：脑子里想着「MSE 应该在前面」，但表头里 pressure_mse 在前
        a.put("mse列=MSE(索引2)", m.path("mse").asInt(-1) == 2);
        a.put("pressureMse列=pressure_mse(索引1)", m.path("pressureMse").asInt(-1) == 1);
        // 2) 全角空格的「下　深(m)」必须被认成接箍列
        a.put("接箍列=下　深(索引11)", m.path("collar").asInt(-1) == 11);
        // 3) 井深必须落在第 0 列，不能落到接箍列上
        a.put("md列=井深(索引0)", m.path("md").asInt(-1) == 0);

        // 3) 必须恰好抓出 2 个 MSE 异常点（31.8 与 99.5）
        com.fasterxml.jackson.databind.JsonNode o = d.path("outliers").path("mse");
        a.put("MSE异常点=2个", o.size() == 2);
        boolean hit318 = false;
        boolean hit995 = false;
        for (com.fasterxml.jackson.databind.JsonNode p : o) {
            double v = p.path("value").asDouble();
            if (Math.abs(v - 31.8) < 1e-6) {
                hit318 = true;
            }
            if (Math.abs(v - 99.5) < 1e-6) {
                hit995 = true;
            }
        }
        a.put("抓出31.8", hit318);
        a.put("抓出99.5", hit995);

        // 4) 两段分段统计都要有破碎指数
        com.fasterxml.jackson.databind.JsonNode st = d.path("stageStatistics");
        a.put("分段统计=2段", st.size() == 2);
        boolean ci = st.size() == 2;
        for (com.fasterxml.jackson.databind.JsonNode s : st) {
            if (s.path("crushIndex").isNull() || s.path("crushIndex").isMissingNode()) {
                ci = false;
            }
        }
        a.put("每段crushIndex非空", ci);

        // 5) 恒值曲线必须被识别出来（stress/wob/rpm 三列在本样本里恒定）
        String w = d.path("warnings").toString();
        a.put("恒值曲线已识别", w.contains("恒定值"));

        boolean allPass = true;
        for (Object v : a.values()) {
            if (!Boolean.TRUE.equals(v)) {
                allPass = false;
                break;
            }
        }
        a.put("全部通过", allPass);
        return a;
    }

    /**
     * 自检用固定样本。
     *
     * <p>与 {@code python-skills/tests/curve_payload.json} **同源同分布** —— 两边改了必须同步，
     * 否则「Python 侧测过」与「Java 侧测过」说的不是同一件事。
     *
     * <p>⚠️ 曾经踩过的坑：第一版把 MSE 基线写成 21~27，结果 31.8 只偏离中位数 6.6，
     * MAD 判不出来，只抓到一个异常点 —— 差点误判成 Python 的 MAD 算法有 bug。
     * 实际是样本的问题：**异常点必须真的离群**，31.8 必须落在一堆 12.x 里面。
     */
    private static final class SelfTestData {
        /** 列序刻意与 Python 测试用例一致：pressure_mse 在前，MSE 在后 */
        static final java.util.List<String> HEADERS = java.util.Arrays.asList(
                "井深(m)", "pressure_mse", "MSE", "全烃(%)", "伽马", "夹层时差",
                "地层应力", "钻速", "钻压", "转速", "井斜", "下　深(m)");

        /**
         * 12 列，10 行。刻意含三个坑：
         * 1. 第 12 列表头「下　深(m)」带全角空格 → 归一化不去掉就认不出接箍
         * 2. 「pressure_mse」与「MSE」并存 → 判断顺序错了会互相抢占
         * 3. MSE 基线 12.x，混入 31.8 与 99.5 两个真离群点
         */
        static final java.util.List<java.util.List<Object>> ROWS = java.util.Arrays.asList(
                java.util.Arrays.<Object>asList(2700.0, 22.1, 12.4, 1.21, 45, 210, 19, 3.2, 40, 30, 1.2, 2698.3),
                java.util.Arrays.<Object>asList(2700.5, 22.4, 12.9, 1.25, 46, 212, 19, 3.3, 40, 30, 1.2, null),
                java.util.Arrays.<Object>asList(2701.0, 23.0, 31.8, 1.31, 47, 215, 19, 3.1, 40, 30, 1.3, null),
                java.util.Arrays.<Object>asList(2701.5, 22.8, 13.1, 1.28, 46, 214, 19, 3.0, 40, 30, 1.3, null),
                java.util.Arrays.<Object>asList(2702.0, 22.5, 12.6, 1.22, 45, 211, 19, 3.2, 40, 30, 1.2, null),
                java.util.Arrays.<Object>asList(2702.5, 22.2, 12.2, 1.19, 44, 209, 19, 3.4, 40, 30, 1.2, null),
                java.util.Arrays.<Object>asList(2703.0, 22.0, 12.0, 1.15, 43, 207, 19, 3.5, 40, 30, 1.1, 2703.0),
                java.util.Arrays.<Object>asList(2703.5, 21.9, 99.5, 1.12, 43, 206, 19, 3.5, 40, 30, 1.1, null),
                java.util.Arrays.<Object>asList(2704.0, 21.8, 11.8, 1.10, 42, 205, 19, 3.6, 40, 30, 1.1, null),
                java.util.Arrays.<Object>asList(2704.5, 21.7, 11.6, 1.08, 42, 204, 19, 3.6, 40, 30, 1.0, null));

        static final java.util.List<Map<String, Object>> STAGES = new java.util.ArrayList<>();

        static {
            // ⚠️ 字段名必须与 stage_statistics() 的入参一致：stageNo / top / bottom
            // 写成 startMd/endMd 不会报错，只会静默不生效 —— 这类错最难查
            Map<String, Object> s1 = new LinkedHashMap<>();
            s1.put("stageNo", 1);
            s1.put("top", 2700.0);
            s1.put("bottom", 2702.0);
            STAGES.add(s1);

            Map<String, Object> s2 = new LinkedHashMap<>();
            s2.put("stageNo", 2);
            s2.put("top", 2702.0);
            s2.put("bottom", 2704.5);
            STAGES.add(s2);
        }

        private SelfTestData() {
        }
    }

    /**
     * text 技能自检：真实调一次 LLM，生成「现场井控风险提示」正文。
     *
     * <p>为什么不复用完整的 {@code /v1/agent/fracturing/generate/stream} 验证：
     * 那条链路要先达梦查井、再上传源文档、再跑 41 个节点，任何一环断了都到不了
     * text 技能。而这里只想回答一个问题 —— 「Java 下发超时预算 → Python 调 LLM →
     * 清洗成段落」这三步通不通。
     *
     * <p>⚠️ 这个接口会真实消耗一次 LLM 调用，耗时可达 2 分钟。仅用于运维验证。
     */
    @GetMapping("/selftest-text")
    public Map<String, Object> selftestText(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "C8-4-2") String sectionKey,
            @org.springframework.web.bind.annotation.RequestParam(required = false) Long timeoutMs) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!props.isEnabled() || !props.isSkillOn("text")) {
            out.put("ok", false);
            out.put("reason", "text 技能未启用（py-skill.enabled + py-skill.skills.text）");
            return out;
        }
        if (textSkillFacade == null) {
            out.put("ok", false);
            out.put("reason", "TextSkillFacade 未注入");
            return out;
        }

        // 默认取下发给 Python 的预算：留 5 秒给传输，且必须 > 8 秒
        long budget = timeoutMs != null ? timeoutMs : javaSectionLlmTimeoutMs;
        Map<String, String> wellParams = new LinkedHashMap<>();
        wellParams.put("井名", "自检井");
        wellParams.put("井组", "自检井组");
        wellParams.put("目的层", "3# 煤层");
        wellParams.put("射孔方式", "套管射孔");
        wellParams.put("压裂井段顶(m)", "2698.3");
        wellParams.put("压裂井段底(m)", "2704.5");

        long t0 = System.currentTimeMillis();
        com.scyy.report.engine.service.pyskill.TextSkillFacade.TextResult tr =
                textSkillFacade.generate(sectionKey, "现场井控风险提示", wellParams,
                        "结合本井地质与工程条件，分 4 条说明现场井控风险与措施。", budget);

        out.put("ok", tr.ok);
        out.put("template", tr.template);
        out.put("costMs", tr.costMs);
        out.put("wallClockMs", System.currentTimeMillis() - t0);
        out.put("budgetMs", budget);
        out.put("timeoutSentSec", budget / 1000 - 5);
        if (!tr.ok) {
            out.put("error", tr.error);
            out.put("hint", tr.hint);
            return out;
        }
        out.put("paragraphCount", tr.paragraphs.size());
        out.put("paragraphs", tr.paragraphs);
        out.put("stats", client.stats());
        return out;
    }

    private Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.isEnabled());
        m.put("baseUrl", props.normalizedBaseUrl());
        m.put("connectTimeoutMs", props.getConnectTimeoutMs());
        m.put("readTimeoutMs", props.getReadTimeoutMs());
        m.put("failFast", props.isFailFast());
        Map<String, Object> s = new LinkedHashMap<>();
        if (props.getSkills() != null) {
            s.put("curve", props.getSkills().isCurve());
            s.put("text", props.getSkills().isText());
        }
        m.put("skills", s);
        return m;
    }
}
