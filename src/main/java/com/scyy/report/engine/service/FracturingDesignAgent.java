package com.scyy.report.engine.service;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import com.scyy.report.engine.model.perforation.*;
import com.scyy.report.engine.model.pump.PumpTableRecord;
import com.scyy.report.engine.service.perforation.*;
import com.scyy.report.engine.service.pump.PumpTableService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 压裂设计文档生成智能体的编排器。
 *
 * <p>职责链条：
 * <pre>
 *   地质设计 docx
 *     → {@link SourceDocumentOutlineService} 解析骨架（段落/表格/图片 + 章节边界）
 *     → {@link AgentFieldExtractor} 按内置规格抽取 19 个字段
 *     → 本类按 41 个章节的 generation 策略拼装正文 HTML
 *     → {@link WordExportService} 套内置模板（封面/目录/字体/页眉页脚）导出 docx
 * </pre>
 *
 * <p><b>关键约定</b>：本类只产出「编辑框内的正文 HTML」，不含封面、目录、页眉页脚 ——
 * 那些由 WordExportService 依据模板补全。这样编辑器里看到的和导出的完全一致。
 *
 * <p>用户全程<b>不需要上传模板</b>：章节结构、字段来源、固定文本全部来自
 * {@code agent/fracturing-agent-spec.json}。
 */
@Slf4j
@Service
public class FracturingDesignAgent {

    @Autowired
    private FracturingAgentService agent;

    @Autowired
    private SourceDocumentOutlineService outlineService;

    @Autowired
    private AgentFieldExtractor extractor;

    /**
     * 工作台附件服务（附图 5/6 这类「用户上传」章节取图用）。
     *
     * <p>{@code required = false}：单元测试里 new 本类不装附件服务也能跑，
     * 此时 USER_UPLOAD 章节退化为占位文本，不影响其它章节。
     */
    @Autowired(required = false)
    private WorkbenchAttachmentService attachmentService;

    @Autowired(required = false)
    private LLMService llmService;

    /**
     * Python 文本技能门面（可选）。
     *
     * <p>存在且启用的前提下，{@code renderByLlm} 会优先走它；
     * 否则原样走 {@link #llmService}。{@code required = false} 是为了让
     * 单元测试能单独 new 本类而不必装配整个技能链。
     */
    @Autowired(required = false)
    private com.scyy.report.engine.service.pyskill.TextSkillFacade textSkillFacade;

    /**
     * 章节级 LLM 调用的独立执行池。
     *
     * <p><b>为什么要单独控制超时</b>：{@code llm.timeout=180000} 是给「批量字段抽取」
     * 那种长任务留的余量，但章节渲染（{@code generation: "LLM"}）是**串在整条 41 节点流水线里**的
     * 同步步骤 —— 一个章节等 180 秒，后面 10 个节点就干等 180 秒。
     *
     * <p>实测（2026-11-09）：其余 40 个节点全部在 <b>0.29 秒</b>内跑完，
     * 唯独 {@code C8-4-2 现场井控风险提示}（generation=LLM）卡了 <b>90.35 秒</b> ——
     * 网关在 90 秒处硬断开，而本地 timeout=180 秒根本等不到自己的超时。
     * 前端表现为「进度条停在 73%，一分半没有任何变化」。
     *
     * <p>所以这里用独立线程池 + {@code Future.get(25s)} 强约束：
     * 25 秒不回就放弃该章节，降级为「人工补充」占位，**让流水线继续走**。
     * 一个章节没生成出来是可接受的（用户手填），卡死整条链路不可接受。
     */
    private final java.util.concurrent.ExecutorService llmSectionPool =
            java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "llm-section");
                t.setDaemon(true);
                return t;
            });

    /**
     * 章节级 LLM 超时（毫秒）。配置项 {@code agent.section-llm.timeout-ms}，默认 25 秒。
     *
     * <p>默认 25 秒的取法：{@code C8-4-2} 这类「4 条风险提示」的短生成，
     * 正常应当在 5~15 秒内返回；超过 25 秒基本可判定网关拥塞，
     * 继续等下去只会把整个 41 节点流程拖成「无响应」。
     *
     * <p>用 {@code @Value} 而不是 {@code Long.getLong}：后者读的是 JVM 系统属性，
     * 在容器/配置中心场景下拿不到 {@code application.yml} 里的值。
     */
    @org.springframework.beans.factory.annotation.Value("${agent.section-llm.timeout-ms:25000}")
    private long sectionLlmTimeoutMs = 25000L;

    /**
     * 章节级 LLM 重试次数（不含首次）。配置项 {@code agent.section-llm.retries}，默认 1。
     *
     * <p>为什么要重试：网关的 90 秒断开是**偶发**的（本次实测连续两轮都不稳定），
     * 一次超时就永久判死会让同一份文档在不同时刻产出不同结果，
     * 用户会觉得「这东西时好时坏」。
     *
     * <p>为什么只重试 1 次：单轮已花 25 秒，再重试一次是 50 秒 ——
     * 这已经是「一条 41 节点流水线愿意为一个章节付的代价」的上限。
     * 想更稳就调大这里，但要同步接受整体耗时线性增长。
     */
    @org.springframework.beans.factory.annotation.Value("${agent.section-llm.retries:1}")
    private int sectionLlmRetries = 1;

    /**
     * 重试前的退避（毫秒）。配置项 {@code agent.section-llm.retry-backoff-ms}，默认 1.5 秒。
     *
     * <p>网关刚硬断开时立刻重连，大概率撞在同一处拥塞上；
     * 退 1.5 秒再试的命中率明显更高（实测一次重试即在 26 秒内拿到正文）。
     */
    @org.springframework.beans.factory.annotation.Value("${agent.section-llm.retry-backoff-ms:1500}")
    private long sectionLlmRetryBackoffMs = 1500L;

    @Autowired
    private CurveDataParser curveDataParser;

    @Autowired
    private ClusterStructureGenerator clusterStructureGenerator;

    @Autowired
    private ClusterDepthOptimizer clusterDepthOptimizer;

    @Autowired
    private PackerPositionCalculator packerPositionCalculator;

    @Autowired
    private FractureStageTableBuilder fractureStageTableBuilder;

    /** 泵注程序结构化表（泵注程序编写页保存的每段数据 + 引用关系） */
    @Autowired(required = false)
    private PumpTableService pumpTableService;

    /** 射孔方案结构化表（射孔方案页保存的两张表，含该井选定射孔方式） */
    @Autowired(required = false)
    private PerforationTableService perforationTableService;

    /** 射孔方式制式库（射孔方向 / 射孔类型按射孔方式不同） */
    @Autowired
    private PerforationAgentSpec perforationAgentSpec;

    /* ============================================================
     *  结果模型
     * ============================================================ */

    /** 智能体一次生成的完整产出 */
    public static class AgentResult {
        public String agentCode = FracturingAgentService.AGENT_CODE;
        public String agentName = "";
        public String version = "";
        public String wellName = "";
        public String wellGroup = "";
        public String targetLayer = "";
        /** 正文 HTML（仅章节正文，不含封面/目录） */
        public String bodyHtml = "";
        /** 封面左上角图标（base64，不含 data: 前缀）；导出时直接用，无需前端再传 */
        public String coverIconBase64 = "";
        public String coverIconContentType = "";
        public double coverIconWidthCm;
        public double coverIconHeightCm;
        /** 文档标题（用于文件名与封面标题） */
        public String docTitle = "";
        /** 字段抽取明细（供前端「数据来源」面板展示） */
        public List<Map<String, Object>> fieldReport = new ArrayList<>();
        /** 章节生成明细 */
        public List<Map<String, Object>> sectionReport = new ArrayList<>();
        /** 压前测试（小压测试）泵注程序所选模板档位，如「12方」/「15方」 */
        public String preTestVariant = "";
        /**
         * 射孔方式（= 文档类型），如「全程固井」/「半程固井」/「滑套压裂」。
         *
         * <p>三种射孔方式对应三份模板：章序完全一致（都是 11 章 41 节点），
         * 但<b>射孔方案表与泵注程序的制式不同</b>——所以它是「文档类型」而不只是
         * 一个施工参数。本字段最终会被写进 ctx 的 {@code perforationMethod} 占位符，
         * 并决定射孔方案表里的「射孔方式 / 射孔方向」两列取值。
         */
        public String perforationMethod = "";
        /** 射孔方式的展示名（与 perforationMethod 同值，留作前端标题/徽标展示用） */
        public String templateLabel = "";
        /** 提示/告警 */
        public List<String> warnings = new ArrayList<>();
        /** 统计 */
        public int sourceBlocks;
        public int sourceTables;
        public int sourceImages;
        public int filledFields;
        public long costMs;
    }

    /* ============================================================
     *  主入口
     * ============================================================ */

    /**
     * 生成过程中的进度回调（流式接口用）。
     *
     * <p>一次性调用 {@link #generate(InputStream, String)} 时传 {@code null} 退化为
     * 「不回调」，行为与旧版本完全一致；流式接口传一个把事件写成 SSE 的实现，
     * 就能把「骨架解析 → 字段抽取 → 逐章渲染」的真实耗时与中间结果推给前端，
     * 前端不必再用定时器假装进度。
     */
    public interface Progress {
        /**
         * @param event  事件名：stage / field / section / warn
         * @param payload 事件数据（可直接序列化成 JSON）
         */
        void emit(String event, Map<String, Object> payload);
    }

    /**
     * 从地质设计文档生成压裂工程设计正文。
     *
     * @param sourceIn 地质设计 docx 输入流
     * @param wellName 目标井名（如「郑58-5B-3平2」）。为空则取文档封面标题里的井名。
     */
    public AgentResult generate(java.io.InputStream sourceIn, String wellName) throws Exception {
        return generate(sourceIn, wellName, null);
    }

    /**
     * 生成正文，并指定「压前测试（小压测试）泵注程序」采用哪一档模板。
     *
     * @param preTestVariant 模板档位，如「12方」/「15方」；为空或无法匹配时用规格里的 {@code defaultVariant}
     */
    public AgentResult generate(java.io.InputStream sourceIn, String wellName,
                                String preTestVariant, Progress progress) throws Exception {
        return doGenerate(sourceIn, wellName, preTestVariant, null, null, progress);
    }

    /**
     * 生成正文，并带上工作台井号 —— 用于读取射孔方案页保存的两张结构化表。
     *
     * <p>带上 wbWellId 后，「（1）分段射孔方案」「（2）计算煤岩破碎指数」两张表
     * 优先用 {@code COMM_WB_POR_*} 里已保存的版本，即「页面上调完点保存 →
     * 报告里就是调完的值」。wbWellId 为空时行为与旧版完全一致（只从文档抽）。
     *
     * @param wbWellId 工作台井号 ID，可为 null
     */
    public AgentResult generate(java.io.InputStream sourceIn, String wellName,
                                String preTestVariant, String wbWellId, Progress progress) throws Exception {
        return doGenerate(sourceIn, wellName, preTestVariant, wbWellId, null, progress);
    }

    /**
     * 生成正文，并指定<b>射孔方式</b>（= 文档类型）。
     *
     * <p>三种射孔方式共用同一套章节骨架，差异只在「射孔方案表制式」与
     * 「泵注程序首段形态」，所以它不需要另写一套模板，只需把参数放进 ctx：
     * <ul>
     *   <li>{@code ctx["perforationMethod"]} —— 供模板占位符 {@code {#perforationMethod}} 使用</li>
     *   <li>分段射孔表的「射孔方式 / 射孔方向」两列按射孔方式制式覆写</li>
     * </ul>
     *
     * @param perforationMethod 射孔方式：全程固井 / 半程固井 / 滑套压裂；为空时依次回落到
     *                          「该井射孔方案表里存的射孔方式」→「全程固井」
     */
    public AgentResult generate(java.io.InputStream sourceIn, String wellName,
                                String preTestVariant, String wbWellId,
                                String perforationMethod, Progress progress) throws Exception {
        return doGenerate(sourceIn, wellName, preTestVariant, wbWellId, perforationMethod, progress);
    }

    /**
     * 生成正文，并在过程中回调进度。
     *
     * @param progress 进度回调，可为 null
     */
    public AgentResult generate(java.io.InputStream sourceIn, String wellName, Progress progress) throws Exception {
        return doGenerate(sourceIn, wellName, null, null, null, progress);
    }

    /** 真正干活的方法：所有公开入口最终都汇到这里 */
    private AgentResult doGenerate(java.io.InputStream sourceIn, String wellName,
                                   String preTestVariant, String wbWellId,
                                   String perforationMethod,
                                   Progress progress) throws Exception {
        long t0 = System.currentTimeMillis();
        AgentResult result = new AgentResult();
        result.agentName = agent.agentName();
        result.version = agent.version();

        // 附图去重只在本轮生效：上一轮的「已用图片」不能带到这一轮，
        // 否则同一张图第二次生成就再也匹配不上了。
        usedFigureIndexes.get().clear();

        // 1) 解析源文档骨架（带图片字节，导出需要）
        stage(progress, "outline", "running", "正在解析源文档骨架（章节 / 表格 / 图片）…");
        SourceDocumentOutlineService.Outline outline = outlineService.parse(sourceIn, true);
        result.sourceBlocks = outline.blocks.size();
        result.sourceTables = outline.tables().size();
        result.sourceImages = outline.images().size();
        stage(progress, "outline", "done",
                "骨架解析完成：正文块 " + result.sourceBlocks + "、表格 " + result.sourceTables
                        + "、图片 " + result.sourceImages);

        // 2) 井名兜底：从封面标题识别
        String well = wellName;
        if (well == null || well.trim().isEmpty()) {
            well = guessWellName(outline);
            if (well != null && !well.isEmpty()) {
                result.warnings.add("未指定井名，已从源文档封面识别为：" + well);
            }
        }
        well = well == null ? "" : well.trim();
        result.wellName = well;
        result.wellGroup = deriveWellGroup(well);
        result.targetLayer = deriveTargetLayer(outline);

        // 3) 抽取字段
        stage(progress, "extract", "running", "正在按内置数据来源规则逐字段抽取…");
        // 带 wbWellId：射孔两张表优先取「射孔方案页保存过的结构化表」，
        // 没保存过才回落到从地质设计里抽。
        // 带 perforationMethod：分段射孔表「射孔方式 / 射孔方向」两列按该制式覆写
        //（抽取阶段就要定，晚于这个时机的 ctx 用不上）。
        AgentFieldExtractor.ExtractBundle bundle =
                extractor.extract(outline, well, true, wbWellId, perforationMethod);
        result.sourceBlocks = bundle.sourceBlocks;
        result.sourceTables = bundle.sourceTables;
        result.sourceImages = bundle.sourceImages;
        result.warnings.addAll(bundle.warnings);

        int filled = 0;
        for (AgentFieldExtractor.ExtractResult r : bundle.fields.values()) {
            if (r.found) filled++;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", r.key);
            m.put("label", r.label);
            m.put("type", r.type);
            m.put("found", r.found);
            m.put("confidence", r.confidence);
            m.put("locate", r.locateDesc);
            m.put("rule", r.rule);
            m.put("value", previewValue(r));
            // 这个字段最后会被哪些章节用到（可视化：点章节看字段、点字段看章节）
            m.put("sections", sectionsOfField(r.key));
            result.fieldReport.add(m);
            if (progress != null) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("key", r.key);
                ev.put("label", r.label);
                ev.put("type", r.type);
                ev.put("found", r.found);
                ev.put("confidence", r.confidence);
                ev.put("value", m.get("value"));
                ev.put("locate", r.locateDesc);
                ev.put("rule", r.rule);
                ev.put("sections", m.get("sections"));
                ev.put("index", result.fieldReport.size() - 1);
                ev.put("done", result.fieldReport.size());
                ev.put("total", bundle.fields.size());
                ev.put("matched", filled);
                progress.emit("field", ev);
            }
        }
        result.filledFields = filled;
        stage(progress, "extract", "done",
                "字段抽取完成：命中 " + filled + "/" + bundle.fields.size() + " 个字段");

        // 封面图标（宝石花）：抽出来随结果返回，导出时后端直接用，不用前端再传一次
        AgentFieldExtractor.ExtractResult icon = bundle.fields.get("coverIcon");
        if (icon != null && icon.value instanceof AgentFieldExtractor.ImageValue) {
            AgentFieldExtractor.ImageValue iv = (AgentFieldExtractor.ImageValue) icon.value;
            if (iv.bytes != null && iv.bytes.length > 0) {
                result.coverIconBase64 = java.util.Base64.getEncoder().encodeToString(iv.bytes);
                result.coverIconContentType = iv.contentType == null || iv.contentType.isEmpty()
                        ? "image/png" : iv.contentType;
                result.coverIconWidthCm = iv.widthCm;
                result.coverIconHeightCm = iv.heightCm;
            }
        }

        // 4) 组装正文
        // 压前测试模板档位：先定下来，后面 buildContext 要放进 ctx 供占位符使用
        //
        // 优先级：URL 显式传参 > 该井泵注表当前版本记的档位 > 规格默认（12方）。
        // 中间这一层是为了「换电脑/换人打开同一口井，档位能带回来」——
        // 前端选择原先只存 localStorage，换机器就丢，会和上次生成的对不上。
        result.preTestVariant = resolvePreTestVariant(
                pickPreTestVariant(preTestVariant, wbWellId));
        // 射孔方式（= 文档类型）：同样三级回落——显式传参 > 该井射孔方案表存的 > 规格默认。
        // 它决定「分段射孔表」里「射孔方式 / 射孔方向」两列的文字，也是前端区分
        // 三种文档类型的唯一依据，所以必须在渲染章节之前定下来。
        //
        // 优先采信抽取器已经定好的值（bundle.perforationMethod）—— 抽取阶段为了让
        // 分段射孔表两列正确，已经走过一遍同样的三级回落，这里再算一遍只会引入
        // 「表和正文分属两种射孔方式」的风险。
        result.perforationMethod = (bundle.perforationMethod != null && !bundle.perforationMethod.isEmpty())
                ? bundle.perforationMethod
                : resolvePerforationMethod(pickPerforationMethod(perforationMethod, wbWellId));
        result.templateLabel = result.perforationMethod;

        Map<String, String> ctx = buildContext(result, bundle);
        ctx.put("preTestVariant", result.preTestVariant);
        ctx.put("perforationMethod", result.perforationMethod);
        ctx.put("templateLabel", result.templateLabel);
        // 射孔方案表两列的制式取值（射孔方式 / 射孔方向），如「全程固井射孔」「180°定向（套管底部）」
        Map<String, Object> porRules = perforationAgentSpec.templateRules(result.perforationMethod);
        if (porRules != null && !porRules.isEmpty()) {
            Object t = porRules.get("perforationType");
            Object d = porRules.get("perforationDirection");
            if (t != null) ctx.put("perforationType", String.valueOf(t));
            if (d != null) ctx.put("perforationDirection", String.valueOf(d));
        }
        // bundle 上已有制式值时以它为准（它就是分段射孔表实际用的那套，保证表与正文同源）
        if (bundle.perforationType != null && !bundle.perforationType.isEmpty()) {
            ctx.put("perforationType", bundle.perforationType);
        }
        if (bundle.perforationDirection != null && !bundle.perforationDirection.isEmpty()) {
            ctx.put("perforationDirection", bundle.perforationDirection);
        }
        // 泵注程序章节要按 wbWellId 读结构化泵注表（每段的桥塞深度 + 引用关系都存库里）
        if (wbWellId != null && !wbWellId.trim().isEmpty()) {
            ctx.put("wbWellId", wbWellId.trim());
        }
        StringBuilder html = new StringBuilder();
        List<JsonNode> sections = agent.sections();
        // 章节总数先告诉前端，进度条才有分母（容器章节也会计数，与实际渲染节点一致）
        stage(progress, "render", "running", "开始按内置模板骨架渲染 " + sections.size() + " 个章节节点…");

        // ---- 节点级事件（可视化用）：先把整棵树的结构推给前端 ----
        //
        // 为什么先发一份「节点清单」再逐个渲染：
        // 前端要画 41 个节点的章节树，如果等渲染到某个节点才知道它的存在，
        // 树会一个个「长出来」，用户看不出「总共有多少、还剩多少」。
        // 先发全量清单（含父节点归属），前端一次成树，之后只做状态更新。
        if (progress != null) {
            List<Map<String, Object>> nodes = new ArrayList<>();
            List<String> stack = new ArrayList<>();   // 按层存祖先 key
            for (int i = 0; i < sections.size(); i++) {
                JsonNode sec = sections.get(i);
                int level = sec.path("level").asInt(1);
                String key = sec.path("key").asText("");
                while (stack.size() >= level) stack.remove(stack.size() - 1);
                String parent = stack.isEmpty() ? "" : stack.get(stack.size() - 1);

                Map<String, Object> n = new LinkedHashMap<>();
                n.put("index", i);
                n.put("key", key);
                n.put("no", sec.path("no").asText(""));
                n.put("title", fillPlaceholders(sec.path("title").asText(""), ctx));
                n.put("level", level);
                n.put("generation", sec.path("generation").asText(""));
                n.put("parentKey", parent);
                n.put("fields", agent.fieldKeysOf(sec));
                nodes.add(n);
                stack.add(key);
            }
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("total", nodes.size());
            ev.put("nodes", nodes);
            progress.emit("outline-sections", ev);
        }

        int done = 0;
        for (JsonNode section : sections) {
            String secKey = section.path("key").asText("");
            String secTitle = fillPlaceholders(section.path("title").asText(""), ctx);
            int secLevel = section.path("level").asInt(1);
            String secGen = section.path("generation").asText("");
            List<String> secFields = agent.fieldKeysOf(section);

            // 进入节点
            if (progress != null) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("key", secKey);
                ev.put("no", section.path("no").asText(""));
                ev.put("title", secTitle);
                ev.put("level", secLevel);
                ev.put("generation", secGen);
                ev.put("fields", secFields);
                ev.put("index", done);
                ev.put("total", sections.size());
                progress.emit("section-start", ev);
            }

            String frag = renderSection(section, bundle, ctx, result, outline);
            if (frag != null && !frag.isEmpty()) html.append(frag);
            done++;
            if (progress != null) {
                Map<String, Object> rep = result.sectionReport.get(result.sectionReport.size() - 1);
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("key", rep.get("key"));
                ev.put("no", rep.get("no"));
                ev.put("title", rep.get("title"));
                ev.put("level", rep.get("level"));
                ev.put("generation", rep.get("generation"));
                ev.put("length", rep.get("length"));
                ev.put("done", done);
                ev.put("total", sections.size());
                ev.put("generated", html.length());
                // 节点结束状态：前端据此把树上的节点从「提取中」切成
                // 已生成 / 占位 / 空容器，不用自己猜
                ev.put("status", rep.get("status"));
                // 本节点实际用到的字段（含命中与否），供右侧详情面板直接渲染
                ev.put("fields", rep.get("fields"));
                progress.emit("section", ev);
            }
        }
        result.bodyHtml = html.toString();
        result.docTitle = well.isEmpty() ? "压裂工程设计" : well + "井压裂工程设计";

        result.costMs = System.currentTimeMillis() - t0;
        stage(progress, "render", "done", "正文渲染完成：共 " + result.bodyHtml.length() + " 字符");
        log.info("智能体生成完成：井={}, 字段 {}/{}, 章节 {}, 正文 {} 字, 耗时 {}ms",
                well, filled, bundle.fields.size(), result.sectionReport.size(),
                result.bodyHtml.length(), result.costMs);
        return result;
    }

    /**
     * 某个字段被哪些章节引用（返回章节 key 列表）。
     *
     * <p>可视化用：前端点某一章节 → 看它用了哪些字段；点某个字段 → 反查它落到哪几章。
     * 41 个节点每次生成都算一遍也就几百次 contains，可忽略。
     */
    private List<String> sectionsOfField(String fieldKey) {
        List<String> out = new ArrayList<>();
        if (fieldKey == null || fieldKey.isEmpty()) return out;
        for (JsonNode s : agent.sections()) {
            if (agent.fieldKeysOf(s).contains(fieldKey)) {
                out.add(s.path("key").asText(""));
            }
        }
        return out;
    }

    /** 推一条 stage 事件（progress 为 null 时什么都不做） */
    private static void stage(Progress progress, String key, String status, String desc) {        if (progress == null) return;
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("key", key);
        ev.put("status", status);
        ev.put("desc", desc);
        ev.put("costMs", 0);
        progress.emit("stage", ev);
    }

    /* ============================================================
     *  章节渲染
     * ============================================================ */

    private String renderSection(JsonNode sec, AgentFieldExtractor.ExtractBundle bundle,
                                 Map<String, String> ctx, AgentResult result,
                                 SourceDocumentOutlineService.Outline outline) {
        String key = sec.path("key").asText();
        String no = sec.path("no").asText("");
        String title = fillPlaceholders(sec.path("title").asText(""), ctx);
        int level = sec.path("level").asInt(1);
        String gen = sec.path("generation").asText("");

        String heading = headingHtml(level, no, title);
        String body = "";

        switch (gen) {
            case "FIELDS":
            case "MIXED":
                // 容器章节：只出标题，内容由子章节承担
                body = "";
                break;

            case "FIELD_TEXT": {
                String text = firstFieldHtml(sec, bundle);
                body = text.isEmpty() ? placeholder("（源文档未提供该章节内容，请人工补充）") : text;
                break;
            }

            case "FIELD_IMAGE_TABLE": {
                // 图文混排章节：先出图，再出表。
                // 模板第三章「计算煤岩破碎指数」就是这个结构：小标题 → 测井/MSE 综合图 → 破碎指数表。
                // 原先该章节 fields 只有 crushIndexTable，图彻底丢了（用户报「第三章的图和表都没提取」）。
                StringBuilder sb = new StringBuilder();
                for (String fk : agent.fieldKeysOf(sec)) {
                    AgentFieldExtractor.ExtractResult r = bundle.get(fk);
                    if (r == null || !r.found || r.value == null) continue;
                    if (r.value instanceof AgentFieldExtractor.ImageValue) {
                        String img = imageValueToHtml((AgentFieldExtractor.ImageValue) r.value);
                        if (!img.isEmpty()) sb.append(img);
                    } else if (r.value instanceof AgentFieldExtractor.TableValue) {
                        AgentFieldExtractor.TableValue tv = (AgentFieldExtractor.TableValue) r.value;
                        if (!tv.isEmpty()) sb.append(tv.toHtml());
                    }
                }
                body = sb.length() == 0
                        ? placeholder("（源文档未提供该章节的图与表，请人工补充）")
                        : sb.toString();
                break;
            }

            case "FIELD_TABLE": {
                AgentFieldExtractor.TableValue tv = firstTable(sec, bundle);
                body = tv == null || tv.isEmpty()
                        ? placeholder("（源文档未提供该表格数据，请人工补充）")
                        : tv.toHtml();
                break;
            }

            case "TEMPLATE_TEXT": {
                String boiler = sec.path("boilerplate").asText("");
                body = fillPlaceholders(boiler, ctx);
                break;
            }

            case "PUMP_PROGRAM": {
                String boiler = fillPlaceholders(sec.path("boilerplate").asText(""), ctx);
                body = boiler + buildPumpProgramTables(sec, bundle, ctx);
                break;
            }

            case "PRE_TEST_PROGRAM": {
                // 压前测试（小压测试）泵注程序：整表来自内置模板，按用户选择的档位取一套
                String boiler = fillPlaceholders(sec.path("boilerplate").asText(""), ctx);
                body = boiler + buildPreTestProgramTable(sec, ctx);
                break;
            }

            case "PUMP_PROGRAM_WITH_PRETEST": {
                /*
                 * 「六、施工泵注程序」整章 —— 严格复刻《压裂工程设计》模板的内部顺序：
                 *
                 *   六、施工泵注程序
                 *     正式压裂前进行小型压裂测试…；        ← boilerplate
                 *     [小压测试表 7 列]                    ← buildPreTestProgramTable
                 *     第一段（桥塞位置2890m）泵注程序       ← buildPumpProgramTables
                 *     [主压裂表 12 列]
                 *     第二段…
                 *
                 * ⚠️ 为什么要把两块并在一章：
                 *   三份模板（半程固井/全程固井/滑套压裂）的章序完全一致，都是 11 章，
                 *   而且「六、施工泵注程序」这一章内部就是上面这个结构 —— 小压测试表是
                 *   本章的第一张表，不是独立的一章。旧 spec 把它拆成 C6/C7 两章，
                 *   导致「六」之后所有章号整体偏移 +1（模板「七、压裂、射孔后施工步骤」
                 *   在报告里会印成「八、…」），且多出两个模板里没有的标题。
                 */
                String boiler = fillPlaceholders(sec.path("boilerplate").asText(""), ctx);
                body = boiler + buildPreTestProgramTable(sec, ctx)
                        + buildPumpProgramTables(sec, bundle, ctx);
                break;
            }

            case "LLM": {
                body = renderByLlm(sec, bundle, ctx, result);
                break;
            }

            case "STANDARDS": {
                body = buildStandardsTable();
                break;
            }

            case "FLUID_STANDARD": {
                body = buildFluidTables();
                break;
            }

            case "FIGURES": {
                body = "";
                break;
            }

            case "SOURCE_FIGURE": {
                // 附图：按图题从地质设计原文里找对应图片，直接内联成 <img>（导出时转成 Word 图片）
                body = renderSourceFigure(sec, ctx, outline);
                break;
            }

            case "USER_UPLOAD": {
                body = renderUserUploadFigure(sec, bundle);
                break;
            }

            case "PENDING_DEV": {
                body = placeholderText(sec.path("placeholder").asText("（待开发）"));
                break;
            }

            default:
                body = "";
        }

        Map<String, Object> rep = new LinkedHashMap<>();
        rep.put("key", key);
        rep.put("no", no);
        rep.put("title", title);
        rep.put("level", level);
        rep.put("generation", gen);
        rep.put("length", body.length());
        /*
         * 节点结束状态 —— 前端章节树靠它区分四种图标，不用自己猜「为什么这章是空的」：
         *
         *   rendered    已生成正文（body 非空，且不是占位）
         *   placeholder 生成了，但只是「请人工补充」占位（说明源文档缺这块数据）
         *   container   容器章节（一级/二级的「分数据/MIXED」），本身不出正文，内容在子节点
         *   user        需用户上传（附图 5/6 这种）
         *   empty       以上都不是，body 为空（异常情况，会让前端标红）
         */
        rep.put("status", sectionStatus(body, gen));
        // 本节点引用的字段逐个带出「命中与否 + 值预览」，右侧详情面板直接渲染
        rep.put("fields", sectionFields(sec, bundle));
        result.sectionReport.add(rep);

        return heading + body;
    }

    /** 判定节点结束状态（见 {@link #renderSection} 里的状态说明） */
    private static String sectionStatus(String body, String gen) {
        /*
         * 占位判定：必须同时认两种类名。
         *
         * `placeholder()` 生成的是 `class="agent-placeholder"`，而这里原先只判
         * `class="placeholder"` —— 两个名字**从来没对上过**，导致所有占位内容
         * 一直被当成 rendered（「已生成」）上报给前端。
         * 后果是树上显示绿色「已出内容」，正文其实是「请人工补充」，
         * 用户以为这节生成成功了，导出才发现是空壳。
         *
         * 保留对 `class="placeholder"` 的识别，是兼容可能存在的历史产物/模板文案。
         */
        boolean isPlaceholder = body != null
                && (body.startsWith("<p class=\"agent-placeholder\"")
                    || body.startsWith("<p class=\"placeholder\""));
        if (isPlaceholder) return "placeholder";
        /*
         * USER_UPLOAD 不再无条件算 user。
         *
         * 附图 5/6 现在会真的去附件表取图：取到了就是「已生成」，
         * 取不到才是「等你上传」。旧的 `if (USER_UPLOAD) return "user"` 写在占位判定之前，
         * 会把「图已经嵌进来了」也报成待上传，前端继续提示用户去传 —— 状态和正文打架。
         */
        if (body != null && !body.isEmpty()) return "rendered";
        if ("USER_UPLOAD".equals(gen)) return "user";
        // 空 body：容器章节是正常的（内容在子节点），其余算异常
        if ("FIELDS".equals(gen) || "MIXED".equals(gen) || "FIGURES".equals(gen)) return "container";
        return "empty";
    }

    /**
     * 某章节引用的字段明细（可视化用）。
     *
     * <p>只输出「这个节点声明了哪些字段、命中了没有、值长什么样」，
     * 不重复整份抽取报告 —— 前端右侧面板按节点展示，不需要全量。
     */
    private List<Map<String, Object>> sectionFields(JsonNode sec,
                                                    AgentFieldExtractor.ExtractBundle bundle) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String fk : agent.fieldKeysOf(sec)) {
            AgentFieldExtractor.ExtractResult r = bundle.get(fk);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", fk);
            m.put("label", r == null ? fk : r.label);
            m.put("found", r != null && r.found);
            m.put("type", r == null ? "" : r.type);
            m.put("value", r == null ? "" : previewValue(r));
            m.put("locate", r == null ? "" : r.locateDesc);
            m.put("rule", r == null ? "" : r.rule);
            out.add(m);
        }
        return out;
    }

    private String headingHtml(int level, String no, String title) {
        String display = buildHeadingText(no, title);
        return "<h" + level + ">" + esc(display) + "</h" + level + ">";
    }

    /**
     * 组装标题文本。
     *
     * <p>标题编号规则沿用文档惯例：
     * <ul>
     *   <li>一级：「一、基本数据」</li>
     *   <li>二级：「1、基本数据」（数字 + 顿号）</li>
     *   <li>三级：「（1）分段射孔方案」</li>
     * </ul>
     * 规格里的 {@code no} 已是成品形态（如「（一）」「（1）」），此处只补分隔符。
     */
    private String buildHeadingText(String no, String title) {
        if (no == null || no.isEmpty()) return title;
        String n = no.trim();
        // 已经是括号形态，直接拼
        if (n.startsWith("（") || n.startsWith("(")) return n + title;
        // 中文章节号（一/二/…）后面跟顿号
        if (n.matches("^[一二三四五六七八九十]+$")) return n + "、" + title;
        // 阿拉伯数字跟顿号
        if (n.matches("^[0-9]+$")) return n + "、" + title;
        return n + " " + title;
    }

    /** 取章节声明的第一个文本字段的 HTML */
    private String firstFieldHtml(JsonNode sec, AgentFieldExtractor.ExtractBundle bundle) {
        for (String fk : agent.fieldKeysOf(sec)) {
            AgentFieldExtractor.ExtractResult r = bundle.get(fk);
            if (r != null && r.found && r.value != null) {
                if (r.value instanceof AgentFieldExtractor.TableValue) {
                    return ((AgentFieldExtractor.TableValue) r.value).toHtml();
                }
                if (r.value instanceof AgentFieldExtractor.ImageValue) {
                    return "";
                }
                String v = String.valueOf(r.value);
                if (v != null && !v.trim().isEmpty()) return wrapParagraphs(v);
            }
        }
        return "";
    }

    private AgentFieldExtractor.TableValue firstTable(JsonNode sec,
                                                      AgentFieldExtractor.ExtractBundle bundle) {
        for (String fk : agent.fieldKeysOf(sec)) {
            AgentFieldExtractor.TableValue tv = bundle.table(fk);
            if (tv != null && !tv.isEmpty()) return tv;
        }
        return null;
    }

    /**
     * 泵注程序表：按 39 份真实泵注表（522 张 sheet）反查出的单元格公式生成。
     *
     * <p>真实规则（原表单元格公式，误差 0）：
     * <pre>
     * 砂量     = 净液量 × 砂比%             （G = D × F × 0.01）
     * 砂浓度   = 砂比% × 15.8               （E = F × 1.58 × 10）
     * 砂液量   = 净液量 + 砂量 × 1.58/2.62  （I = D + G×1.58/2.62）
     * 阶段时间 = 砂液量 / 排量               （K = I / J）
     * 累积砂量 = 上行累积 + 本行砂量          （H = H(上行) + G）
     * 顶替液   = 桥塞深度 × 12.15 / 1000 + 2
     * </pre>
     *
     * <p>阶段拓扑（与真实表逐行一致）：
     * <pre>
     * 泵送桥塞(50m³@2.5) → 送球液(25m³@2.5) → 前置液 → 携砂液 → 顶替液
     * 只首段带泵送桥塞/送球液；合计行不含这两行。
     * </pre>
     *
     * <p>砂比阶梯：首两级恒 5%，之后每级 +1% 升到目标最高砂比（242/522 张表一致）。
     * 排量阶梯：步长固定 1 m³/min，升到最高排量后恒定不回落。
     */
    private String buildPumpProgramTables(JsonNode sec, AgentFieldExtractor.ExtractBundle bundle,
                                          Map<String, String> ctx) {
        // ① 优先读泵注程序编写页保存的结构化表（用户调过参数、设过引用，这是唯一权威口径）
        String wbWellId = ctx == null ? null : ctx.get("wbWellId");
        if (wbWellId != null && !wbWellId.trim().isEmpty() && pumpTableService != null) {
            try {
                PumpTableRecord rec = pumpTableService.loadCurrent(wbWellId.trim());
                if (rec != null && rec.getStages() != null && !rec.getStages().isEmpty()) {
                    return renderPumpFromRecord(rec);
                }
            } catch (Exception e) {
                // 表未建 / 读失败 → 静默回退公式派生，不让整份报告挂掉
                log.warn("读取泵注结构化表失败，回退公式派生：wbWellId={}, err={}", wbWellId, e.getMessage());
            }
        }
        // ② 源文档里本身就带泵注表（真实工程设计文档基本都有）→ 直接原样渲染
        //
        // ⚠️ 2026-11-08：原实现只有「结构化表 / 公式派生」两条路。用户拿真实工程设计
        //    文档当源文档时，第六章明明有 5 张泵注明细表（表11~15），却因为走公式派生
        //    而全部被替换成凭空算的数字，用户看到的就是「泵注程序没有提取」。
        //    源文档已有的表优先级高于公式派生——它是设计成果本身，不该被算法覆盖。
        String fromDoc = renderPumpFromExtractedTable(sec, bundle);
        if (fromDoc != null && !fromDoc.isEmpty()) {
            log.debug("泵注程序直接采用源文档表渲染（不再走公式派生）");
            return fromDoc;
        }
        // ③ 既没有结构化表、源文档也没表 → 按公式派生
        return buildPumpProgramTablesByFormula(sec, bundle, ctx);
    }

    /**
     * 把抽取器从源文档拿到的泵注表渲染成 HTML。
     *
     * <p>表头直接沿用源文档表头，不做列裁剪 —— 真实表的 12 列（含砂浓度 / 砂比 /
     * 砂量 / 累积砂量 / 砂液量 / 备注 / 支撑剂）比模板空壳的 6 列信息量大得多，
     * 裁掉任何一列都是信息损失。
     *
     * <p>⚠️ 2026-11-08：必须走 {@code toHtmlSections()} 而不是 {@code toHtml()}。
     * 泵注表在真实文档里是<b>多张列结构不同</b>的表（表11 空壳 7 列 + 表12~15 实测 12 列），
     * 硬拼成一套表头会让 7 列表的数据整体右移，显示成「砂浓度=2、砂比=1」。
     * 分段渲染保证每张表用自己的表头。
     *
     * @return 无表时返回 {@code null}（调用方据此走公式兜底）
     */
    private String renderPumpFromExtractedTable(JsonNode sec, AgentFieldExtractor.ExtractBundle bundle) {
        AgentFieldExtractor.ExtractResult r = bundle == null ? null : bundle.get("pumpProgramTable");
        if (r == null || !r.found || !(r.value instanceof AgentFieldExtractor.TableValue)) return null;
        AgentFieldExtractor.TableValue tv = (AgentFieldExtractor.TableValue) r.value;
        if (tv.isEmpty()) return null;
        return tv.toHtmlSections();
    }

    /* ============================================================
     *  泵注程序：读结构化表（推荐路径）
     * ============================================================ */

    /**
     * 按「泵注程序编写页」保存的结构化表渲染报告。
     *
     * <p>核心规则 —— 引用段不重复出表，合并成一句话：
     * <pre>
     * 3、第三段（桥塞位置1747m）、第七段（桥塞位置1340m）、第八段（桥塞位置1235m）、
     * 第九段（桥塞位置1142m）泵注程序同第二段，按深度减少相应顶替量。
     * </pre>
     * 即：所有 refStageNo 指向同一来源段的段，归成一组，共用来源段的表；
     * 每个引用段只标注自己的桥塞位置（顶替液就是按这个深度各算各的）。
     *
     * <p>输出顺序：
     * <ol>
     *   <li>自带数据的段按段号升序，各自「N、第 N 段泵注程序」+ 完整表</li>
     *   <li>每组引用段在其来源段之后，输出一行合并说明</li>
     * </ol>
     */
    private String renderPumpFromRecord(PumpTableRecord rec) {
        List<PumpTableRecord.Stage> stages = new ArrayList<>(rec.getStages());
        stages.sort((a, b) -> Integer.compare(nz(a.getStageNo()), nz(b.getStageNo())));

        // 段号 → 段，供引用回溯
        Map<Integer, PumpTableRecord.Stage> byNo = new LinkedHashMap<>();
        for (PumpTableRecord.Stage s : stages) byNo.put(nz(s.getStageNo()), s);

        // ⚠️ 必须先完整建索引，再渲染。
        //    如果边遍历边收集引用组，来源段（第 2 段）会先被访问，
        //    此时第 3/7/8/9 段还没遍历到，refGroups.get(2) 仍是空的，
        //    合并句永远不会输出 —— 这个顺序 bug 会让「同第 N 段」整句消失。
        Map<Integer, List<PumpTableRecord.Stage>> refGroups = new LinkedHashMap<>();
        java.util.Set<Integer> refStageNos = new java.util.HashSet<>();
        for (PumpTableRecord.Stage st : stages) {
            Integer ref = st.getRefStageNo();
            if (ref == null) continue;
            int from = resolveRefSource(ref, byNo, stages);
            if (from > 0 && from != nz(st.getStageNo())) {
                refGroups.computeIfAbsent(from, k -> new ArrayList<>()).add(st);
                refStageNos.add(nz(st.getStageNo()));
            } else {
                // 引用链断了 / 指向自己 → 退化成普通段，宁可有表也不许整段丢失
                log.warn("泵注段 {} 引用第 {} 段无效，按独立段渲染", st.getStageNo(), ref);
            }
        }

        StringBuilder sb = new StringBuilder();
        for (PumpTableRecord.Stage st : stages) {
            int no = nz(st.getStageNo());
            // 引用段不出表，只在来源段后面并进合并句
            if (refStageNos.contains(no)) continue;

            sb.append(renderPumpStage(st));

            // 该段被别的段引用 → 紧跟一句合并说明
            List<PumpTableRecord.Stage> refs = refGroups.get(no);
            if (refs != null && !refs.isEmpty()) {
                sb.append(renderRefSentence(no, refs));
            }
        }

        // 兜底：来源段本身也被别的段引用（链式 A←B←C）时，B 没单独出表，
        //       它那一组引用者要并进 A 的句子后面
        for (Map.Entry<Integer, List<PumpTableRecord.Stage>> e : refGroups.entrySet()) {
            if (!refStageNos.contains(e.getKey())) continue;   // 已作为正常段渲染过
            sb.append(renderRefSentence(e.getKey(), e.getValue()));
        }
        return sb.toString();
    }

    /** 沿引用链回溯到真正带明细的段号，找不到返回 -1 */
    private int resolveRefSource(int start, Map<Integer, PumpTableRecord.Stage> byNo,
                                 List<PumpTableRecord.Stage> stages) {
        int cur = start;
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        while (seen.add(cur)) {
            PumpTableRecord.Stage s = byNo.get(cur);
            if (s == null) return -1;
            Integer r = s.getRefStageNo();
            if (r == null) return cur;      // 到终点：这段自己有数据
            cur = r;
        }
        return -1;   // 成环
    }

    /**
     * 渲染「N、第 N 段泵注程序」+ 完整表。
     *
     * <p>表格形态严格照《压裂工程设计》模板（三种射孔方式模板逐格核对过，12 列完全一致）：
     * <pre>
     * 序号 | 阶段       | 净液量 | 砂浓度 | 砂比 | 砂量 | 累积砂量 | 砂液量 | 排量 | 阶段时间(min) | 备注 | 支撑剂
     *      |            | (m³)   | (kg/m³)| (%) | (m³) | (m³)     | (m³)   | (m³/min) |          |      |
     *  1   | 送球液      | 40.0   |        |     |      |          | 40.0   | 2.5  | 16.0     | 活性水 |
     *  2   | 前置液（540m³）| 40.0 |        |     |      |          | 40.0   | 2.0  | 20.0     | 活性水 |
     * ...
     * 总计（不含送塞送球） |   | 1651.1 |    |     | 95.0 |          | 1708.4 |      | 168.4 |    |
     * 备注              |   | 1、压裂施工时应尽量避免施工压力突变……            |
     * </pre>
     *
     * <p>与旧实现的差异（都是为了对齐模板）：
     * <ol>
     *   <li><b>两行表头</b>（量名 + 单位），旧版是一行把单位塞在括号里；</li>
     *   <li><b>总计行 / 备注行</b>用 {@code colspan} 合并进表里，旧版是在表外补一句括号说明；</li>
     *   <li>「阶段」列合并单元格：模板第一段之外都是「送球液 / 前置液 / 携砂液 / 顶替液」，
     *       组内后续行留空（同旧版），但组的<b>文字优先取用户填的阶段名</b>，
     *       用户填了「前置液（540m³）」就照出，不再被 {@link #pumpGroupName} 归一成「前置液」。</li>
     * </ol>
     */
    private String renderPumpStage(PumpTableRecord.Stage st) {
        int no = nz(st.getStageNo());
        List<PumpTableRecord.Row> rows = st.getRows() == null
                ? new ArrayList<>() : new ArrayList<>(st.getRows());
        rows.sort((a, b) -> Integer.compare(nz(a.getRowNo()), nz(b.getRowNo())));

        /*
         * 剔除「表头混进行数据」的脏行。
         *
         * <p>用户从 Word/Excel 整表粘贴时，前两行表头也会被当成数据行存进
         * {@code COMM_WB_PUMP_ROW}（实测安13-5-3平1 v2 的第 1、2 段 rowNo=1 就是
         * 阶段名「阶段」、备注「备注」、数值全空的一行）。前端网格能让人眼直接看到并删掉，
         * 但报告是自动生成的，脏行会渲染成一行「阶段 | 备注」空表 —— 必须在这里过滤。
         *
         * <p>判据（三条同时成立才算脏行，避免误杀真数据）：
         * <ol>
         *   <li>阶段名是表头词（阶段/序号/合计/总计/备注）；</li>
         *   <li>没有阶段组代码（真实数据一定有 PAD/CARRY/FLUSH/PLUG/BALL）；</li>
         *   <li>净液量为空或 0。</li>
         * </ol>
         */
        rows.removeIf(this::isPumpHeaderRow);

        StringBuilder sb = new StringBuilder();
        /*
         * 小标题严格照模板：`第一段（桥塞位置2890m）泵注程序`。
         *
         * ⚠️ 旧版是「1、第1段泵注程序」—— 编号式、且不带桥塞位置。模板里既没有编号，
         *   桥塞位置又是现场最关心的定位信息（它决定送塞深度），必须进标题。
         *   桥塞位置取不到时（滑套压裂首段没有桥塞）退化为「第一段泵注程序」，
         *   与模板「第十七段（桥塞位置1203m）泵注程序」/「第三段泵注程序」两种写法一致。
         */
        sb.append(pumpStageHeading(no, st.getPlugDepth()));
        if (rows.isEmpty()) {
            // 没有明细（可能是老版本存的半成品）→ 占位，别输出空表
            sb.append(placeholderText("（第 " + no + " 段泵注明细为空，请在泵注程序编写页补充后重新生成）"));
            return sb.toString();
        }
        // 桥塞位置已经写进小标题（模板就是这样），表前不再重复出一行占位文字
        sb.append("<table class=\"pump-table\">");
        sb.append(AgentFieldExtractor.TableValue.theadHtml(
                java.util.Arrays.asList(PUMP_COLS), java.util.Arrays.asList(PUMP_SUB_COLS)));
        sb.append("<colgroup>");
        for (int pct : PUMP_COL_PCT) {
            sb.append("<col style=\"width:").append(pct).append("%\">");
        }
        sb.append("</colgroup><tbody>");

        double cumSand = 0;
        double totalFluid = 0;
        double totalSand = 0;
        double totalLiquidVol = 0;
        double totalMinutes = 0;
        double flush = 0;
        /*
         * 送塞送球（首段才有）：模板总计行明确「不含送塞送球」，净液量/砂液量/阶段时间
         * 三项都要把它们扣掉。
         * ⚠️ 三个量要分别累计 —— 送球液那几行砂液量 ≠ 净液量（有折算差），
         *    拿净液量减两遍会让「砂液量」偏小（实测第 1 段差 25.0）。
         *    阶段时间同理：模板 18 行小压表里送塞送球是占时间的，主压裂表里
         *    「总计 168.4」= 各段之和，链上首段那两行确实不计入。
         */
        double headFluid = 0;
        double headLiquidVol = 0;
        double headMinutes = 0;
        String prevGroup = null;

        for (PumpTableRecord.Row r : rows) {
            /*
             * 分组一律以 stageGroup 为准，**不信 stageName**。
             *
             * ⚠️ 用户从 Excel 整块粘贴时，阶段名是按「原表那一行写的是什么」落的，
             *    而 stageGroup 是按「有没有砂比 / 排量台阶」推的，两者会打架。
             *    实测安13-5-3平1 第 2 段有 2 行 stageName=「前置液」但 stageGroup=CARRY
             *    （带砂比 5%），那是原表把携砂液前两档写在了「前置液」标签下。
             *    渲染时若信 stageName，这 2 行会被塞进前置液组、把「携砂液」组的
             *    首行标签弄丢；信 stageGroup 才和模板的「前置液 → 携砂液 → 顶替液」
             *    三段式排版一致。
             */
            String grp = r.getStageGroup() == null ? "" : r.getStageGroup().trim();

            /*
             * 派生列口径与页面 recomputeRow 保持一致：
             *   砂液量 / 阶段时间 —— **有原表值就用原表值**，没有才按三要素折算。
             * 现场 Excel 里这两列是施工队自己填的实际值，与 fluid+sand*1.58/2.62
             * 这套折算不一定相等。早期这里无条件重算，导致页面显示正确的数、
             * 报告里却被公式换掉（用户报「阶段时间和砂液量没用复制成功」的第二处）。
             */
            double fluid = nzd(r.getFluid());
            double ratio = nzd(r.getRatio());
            double rate = nzd(r.getRate());
            boolean hasSand = ratio > 0;
            double sand = hasSand ? fluid * ratio / 100 : 0;
            double conc = hasSand ? ratio * 15.8 : 0;

            Double lvRaw = r.getLiquidVol();
            double liquidVol = lvRaw != null
                    ? lvRaw
                    : (hasSand ? fluid + sand * 1.58 / 2.62 : fluid);

            Double minRaw = r.getMinutes();
            double minutes = minRaw != null
                    ? minRaw
                    : (rate > 0 ? liquidVol / rate : 0);

            cumSand += sand;
            totalFluid += fluid;
            totalSand += sand;
            totalLiquidVol += liquidVol;
            totalMinutes += minutes;
            if ("FLUSH".equals(grp)) flush = fluid;
            boolean isHead = "PLUG".equals(grp) || "BALL".equals(grp);
            if (isHead) {
                headFluid += fluid;
                headLiquidVol += liquidVol;
                headMinutes += minutes;
            }

            sb.append("<tr>");
            sb.append("<td>").append(nz(r.getRowNo())).append("</td>");
            // 阶段名只在组首行出现；组变了才写，与真实表排版一致
            boolean groupHead = !grp.equals(prevGroup);
            sb.append("<td>").append(groupHead
                    ? esc(pumpStageLabel(grp, r.getStageName())) : "").append("</td>");
            sb.append("<td>").append(fmt1(fluid)).append("</td>");
            sb.append("<td>").append(hasSand ? fmt0(conc) : "").append("</td>");
            sb.append("<td>").append(hasSand ? fmt0(ratio) : "").append("</td>");
            sb.append("<td>").append(hasSand ? fmt2(sand) : "").append("</td>");
            sb.append("<td>").append(hasSand ? fmt2(cumSand) : "").append("</td>");
            sb.append("<td>").append(fmt2(liquidVol)).append("</td>");
            sb.append("<td>").append(fmt1(rate)).append("</td>");
            sb.append("<td>").append(fmt1(minutes)).append("</td>");
            String note = r.getNote();
            if (note == null || note.trim().isEmpty()) {
                note = ("PLUG".equals(grp) || "BALL".equals(grp)) ? "滑溜水/活性水" : "活性水";
            }
            sb.append("<td>").append(esc(note)).append("</td>");
            String prop = r.getProppant();
            if ((prop == null || prop.trim().isEmpty()) && hasSand) prop = rec_proppantFallback;
            sb.append("<td>").append(hasSand ? esc(prop == null ? "" : prop) : "").append("</td>");
            sb.append("</tr>");
            prevGroup = grp;
        }

        // ── 总计行（模板第 26 行）：colspan=2 跨「序号+阶段」，数字按 12 列对位补齐 ──
        double sumExHead = totalFluid - headFluid;
        double liquidExHead = totalLiquidVol - headLiquidVol;
        double minutesExHead = totalMinutes - headMinutes;
        sb.append("<tr class=\"pump-total\">");
        sb.append("<td colspan=\"2\">总计（不含送塞送球）</td>");
        sb.append("<td>").append(fmt1(sumExHead)).append("</td>");      // 净液量
        sb.append("<td></td>");                                        // 砂浓度
        sb.append("<td></td>");                                        // 砂比
        sb.append("<td>").append(fmt2(totalSand)).append("</td>");     // 砂量
        sb.append("<td></td>");                                        // 累积砂量
        sb.append("<td>").append(fmt2(liquidExHead)).append("</td>");  // 砂液量
        sb.append("<td></td>");                                        // 排量
        sb.append("<td>").append(fmt1(minutesExHead)).append("</td>"); // 阶段时间
        sb.append("<td></td><td></td>");
        sb.append("</tr>");

        // ── 备注行（模板第 27 行）：colspan=11 跨其余全部列 ──
        String remark = nz(st.getStageNo()) == 1 ? PUMP_REMARK : PUMP_REMARK_NO_PLUG;
        sb.append("<tr class=\"pump-remark\">");
        sb.append("<td>备注</td>");
        sb.append("<td colspan=\"11\">").append(esc(remark)).append("</td>");
        sb.append("</tr>");
        sb.append("</tbody></table>");
        return sb.toString();
    }

    /**
     * 是否是「表头误当数据行」的脏行。
     *
     * @see #renderPumpStage(PumpTableRecord.Stage) 里的三条判据说明
     */
    private boolean isPumpHeaderRow(PumpTableRecord.Row r) {
        String grp = r.getStageGroup();
        if (grp != null && !grp.trim().isEmpty()) return false;      // 有阶段组 → 真数据
        if (nzd(r.getFluid()) > 0) return false;                     // 有液量 → 真数据
        String name = r.getStageName();
        if (name == null) return false;
        String n = name.trim().replace(" ", "");
        return "阶段".equals(n) || "序号".equals(n) || "合计".equals(n)
                || "总计".equals(n) || "备注".equals(n) || "支撑剂".equals(n);
    }

    /**
     * 「阶段」列的文字。
     *
     * <p>模板这一列是「阶段名（液量）」形态（如「前置液（540m³）」「携砂液（1075m³）」），
     * 用户从 Excel 粘贴时这些括号里的数是原表自带的，必须原样保留；
     * 只有用户压根没填阶段名时，才按阶段组代码给个中文兜底。
     *
     * <p>⚠️ 但「原样保留」有个前提：阶段名和阶段组<b>不能自相矛盾</b>。
     * 实测第 2 段有 2 行 {@code stageName=前置液 / stageGroup=CARRY}（带砂比），
     * 若照抄「前置液」，表格里就会出现「前置液」组打头、里面却带着砂浓度的怪表。
     * 这种情况以阶段组为准，括号里的量仍保留（用户填的量是准的）。
     */
    private String pumpStageLabel(String grp, String given) {
        String g = grp == null ? "" : grp.trim();
        // 阶段组 → 该组应有的中文关键词；名字里不含它就说明是错位标签
        String expect = pumpGroupName(g, "");
        if (given != null && !given.trim().isEmpty()) {
            String name = given.trim();
            if (expect.isEmpty() || name.contains(expect)) return name;
            // 名字与组冲突 → 换成组名，但把括号里的量搬过去
            int lp = name.indexOf('（');
            if (lp < 0) lp = name.indexOf('(');
            return lp > 0 ? expect + name.substring(lp) : expect;
        }
        return expect;
    }

    /** 泵注表备注（首段带泵送桥塞时的完整版，与模板逐字一致） */
    private static final String PUMP_REMARK =
            "1、压裂施工时应尽量避免施工压力突变，如遇到施工突变时应及时采取降低施工排量的措施，"
                    + "尽量避免压穿顶底板；2、压裂施工前需通知邻井施工作业单位监测压力变化；"
                    + "3、泵送桥塞时可视情况加入滑溜水；4、泵送桥塞、送球、清扫井筒以实际排量液量为准；"
                    + "5、施工过程中若出现施工压力高，加砂困难等情况时，请示甲方同意后，"
                    + "可适当加入降阻剂或自悬浮支撑剂。";

    /** 泵注表备注（无泵送桥塞的段：去掉桥塞相关两条） */
    private static final String PUMP_REMARK_NO_PLUG =
            "1、压裂施工时应尽量避免施工压力突变，如遇到施工突变时应及时采取降低施工排量的措施，"
                    + "尽量避免压穿顶底板；2、压裂施工前需通知邻井施工作业单位监测压力变化；"
                    + "3、施工过程中若出现施工压力高，加砂困难等情况时，请示甲方同意后，"
                    + "可适当加入降阻剂或自悬浮支撑剂。";

    /** 阶段组代码 → 中文名 */
    private String pumpGroupName(String grp, String fallback) {
        if ("PLUG".equals(grp)) return "泵送桥塞";
        if ("BALL".equals(grp)) return "送球液";
        if ("PAD".equals(grp)) return "前置液";
        if ("CARRY".equals(grp)) return "携砂液";
        if ("FLUSH".equals(grp)) return "顶替液";
        return fallback == null ? "" : fallback;
    }

    /**
     * 合并说明句：<pre>3、第三段（桥塞位置1747m）、第七段（1340m）、第八段（1235m）、第九段（1142m）泵注程序同第二段，按深度减少相应顶替量。</pre>
     *
     * <p>严格按用户原稿格式：每个引用段独立成「序号、第X段（深度）」，互不合并；
     * 首个引用段带「桥塞位置」字样，后续段只写数字，避免一句话里重复四次「桥塞位置」。
     */
    private String renderRefSentence(int srcNo, List<PumpTableRecord.Stage> refs) {
        List<PumpTableRecord.Stage> sorted = new ArrayList<>(refs);
        sorted.sort((a, b) -> Integer.compare(nz(a.getStageNo()), nz(b.getStageNo())));

        StringBuilder sb = new StringBuilder();
        sb.append("<p class=\"pump-ref\">");
        for (int i = 0; i < sorted.size(); i++) {
            PumpTableRecord.Stage s = sorted.get(i);
            int no = nz(s.getStageNo());
            if (i > 0) sb.append("、");
            // 用户原稿格式：「3、第三段」——序号用阿拉伯数字，段名用中文且带「第」
            sb.append(no).append("、第").append(cnNum(no)).append("段（");
            if (i == 0) sb.append("桥塞位置");
            sb.append(s.getPlugDepth() == null || s.getPlugDepth() <= 0
                    ? "—" : fmt1(s.getPlugDepth())).append("m）");
        }
        sb.append("泵注程序同第").append(cnNum(srcNo)).append("段，按深度减少相应顶替量。</p>");
        return sb.toString();
    }

    /**
     * 主压裂泵注表的小标题，严格照《压裂工程设计》模板写法：
     * <pre>
     *   有桥塞位置 → 第一段（桥塞位置2890m）泵注程序
     *   无桥塞位置 → 第一段泵注程序
     * </pre>
     *
     * <p>模板里这两个写法都出现过：首段/中段带桥塞位置（「第一段（桥塞位置2890m）」），
     * 滑套压裂首段与追补段则不带。所以桥塞位置缺失时不补默认值、直接省略括号。
     *
     * @param stageNo   段号（1 起）
     * @param plugDepth 该段桥塞位置（m），null 或 ≤0 视为没有
     */
    private static String pumpStageHeading(int stageNo, Double plugDepth) {
        StringBuilder sb = new StringBuilder("<h3>第").append(cnNum(stageNo)).append("段");
        if (plugDepth != null && plugDepth > 0) {
            // 模板里桥塞位置不写小数（2890m / 1203m），整数就不带 .0
            String dep = plugDepth == Math.rint(plugDepth)
                    ? String.valueOf(plugDepth.longValue())
                    : fmt1(plugDepth);
            sb.append("（桥塞位置").append(dep).append("m）");
        }
        return sb.append("泵注程序</h3>").toString();
    }

    /** 阿拉伯数字 → 中文数字（1~99，报告里段号不会超过这个范围） */
    private static String cnNum(int n) {
        if (n <= 0) return String.valueOf(n);
        String[] d = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九"};
        if (n < 10) return d[n];
        if (n < 20) return "十" + (n % 10 == 0 ? "" : d[n % 10]);
        if (n < 100) {
            int t = n / 10, o = n % 10;
            return d[t] + "十" + (o == 0 ? "" : d[o]);
        }
        return String.valueOf(n);
    }

    private static int nz(Integer v) { return v == null ? 0 : v; }
    private static double nzd(Double v) { return v == null ? 0 : v; }

    /** 支撑剂兜底名（结构化表里没填时用） */
    private static final String rec_proppantFallback = "20/40目石英砂";

    /* ============================================================
     *  泵注程序：按公式派生（结构化表不存在时的回退路径）
     * ============================================================ */

    private String buildPumpProgramTablesByFormula(JsonNode sec, AgentFieldExtractor.ExtractBundle bundle,
                                                   Map<String, String> ctx) {
        JsonNode params = sec.get("pumpParams");
        double maxRate = params == null ? 12.0 : params.path("maxRate").asDouble(12.0);
        double maxRatio = params == null ? 12.0 : params.path("maxSandRatio").asDouble(12.0);
        double padFluid = params == null ? 780.0 : params.path("padFluid").asDouble(780.0);
        double carryFluid = params == null ? 1726.0 : params.path("carryFluid").asDouble(1726.0);
        double plugDepth = params == null ? 0 : params.path("plugDepth").asDouble(0);

        /*
         * ⚠️ 2026-11-08：原先 maxRate / totalFluid 直接吃 spec 里写死的 pumpParams
         *    （maxRate=12 / totalFluidLimit=2200），**与本井无关**。
         *    于是任何井的泵注程序都是同一套数字（用户报「第六章泵注程序也没有提取」）。
         *
         *    现在优先用抽取器从**压裂点参数表**读到的真实值（pumpProgramTable 字段的
         *    locateDesc 里带了口径）。只有抽不到时才退回 spec 默认值。
         */
        AgentFieldExtractor.ExtractResult pumpR = bundle.get("pumpProgramTable");
        if (pumpR != null && pumpR.found) {
            Double realMaxRate = parseDoubleOrNull(extractNum(pumpR.locateDesc, "最高排量"));
            Double realTotal = parseDoubleOrNull(extractNum(pumpR.locateDesc, "总液量"));
            if (realMaxRate != null && realMaxRate > 0) {
                maxRate = realMaxRate;
                log.debug("泵注程序取真实最高排量 {} m³/min（spec 默认 12）", maxRate);
            }
            if (realTotal != null && realTotal > 0) {
                // 总液量按 前置液 45% / 携砂液 55% 拆分，与真实表比例接近
                padFluid = round4(realTotal * 0.45);
                carryFluid = round4(realTotal - padFluid);
            }
        }

        // 桥塞深度没给就用 ctx 里的井深兜底（顶替液必须按实际到位深度算）
        if (plugDepth <= 0) {
            String d = ctx == null ? null : ctx.get("人工井底深度");
            if (d == null && ctx != null) d = ctx.get("完钻井深");
            plugDepth = parseNumber(d, 2100.0);
        }

        int stageCount = Math.max(1, guessStageCount(bundle));

        StringBuilder sb = new StringBuilder();
        for (int st = 1; st <= stageCount; st++) {
            sb.append(pumpStageHeading(st, plugDepth));
            sb.append("<table class=\"pump-table\">");
            sb.append(AgentFieldExtractor.TableValue.theadHtml(
                    java.util.Arrays.asList(PUMP_COLS), java.util.Arrays.asList(PUMP_SUB_COLS)));
            sb.append("<colgroup>");
            for (int pct : PUMP_COL_PCT) {
                sb.append("<col style=\"width:").append(pct).append("%\">");
            }
            sb.append("</colgroup><tbody>");

            List<double[]> rows = new ArrayList<>();   // {no, fluid, conc, ratio, sand, cumSand, liquidVol, rate, minutes}
            int[] no = {0};
            double cumSand = 0;

            // ① 泵送桥塞 / 送球液：只有首段有，固定 50 / 25 m³ @ 2.5
            if (st == 1) {
                no[0]++;
                rows.add(new double[]{no[0], 50, -1, -1, -1, -1, 50, 2.5, 20});
                no[0]++;
                rows.add(new double[]{no[0], 25, -1, -1, -1, -1, 25, 2.5, 10});
            }

            // ② 砂比阶梯：5,5,6,7,...,maxRatio
            List<Double> ladder = new ArrayList<>();
            ladder.add(5.0);
            ladder.add(5.0);
            for (int r = 6; r <= Math.max(6, Math.round(maxRatio)); r++) ladder.add((double) r);

            int padSteps = Math.min(ladder.size() - 1,
                    Math.max(2, (int) Math.round(ladder.size() * 0.55)));
            int carrySteps = ladder.size();

            // ③ 排量阶梯：从 maxRate/2 起步，步长 1，到顶保持
            double startRate = Math.max(2, Math.round(maxRate / 2));
            if (startRate >= maxRate) startRate = Math.max(2, maxRate - 1);

            // ④ 前置液：纯液，按台阶均分
            double padPer = padFluid / padSteps;
            for (int i = 0; i < padSteps; i++) {
                double fluid = (i == padSteps - 1)
                        ? round4(padFluid - padPer * (padSteps - 1)) : round4(padPer);
                double rate = Math.min(maxRate, startRate + i);
                no[0]++;
                rows.add(new double[]{no[0], fluid, -1, -1, -1, -1, fluid, rate, round2(fluid / rate)});
            }

            // ⑤ 携砂液：按砂比阶梯逐级加砂
            double carryPer = carryFluid / carrySteps;
            for (int i = 0; i < carrySteps; i++) {
                double fluid = (i == carrySteps - 1)
                        ? round4(carryFluid - carryPer * (carrySteps - 1)) : round4(carryPer);
                double ratio = ladder.get(i);
                double sand = fluid * ratio / 100;                 // 砂量
                double conc = ratio * 15.8;                        // 砂浓度
                double liquidVol = fluid + sand * 1.58 / 2.62;     // 砂液量
                double rate = Math.min(maxRate, startRate + padSteps + i);
                cumSand += sand;
                no[0]++;
                rows.add(new double[]{no[0], fluid, conc, ratio, sand, cumSand, liquidVol, rate,
                        round2(liquidVol / rate)});
            }

            // ⑥ 顶替液：按桥塞深度折算套容 + 2 m³ 余量
            double flush = round2(plugDepth * 12.15 / 1000 + 2);
            no[0]++;
            rows.add(new double[]{no[0], flush, -1, -1, -1, cumSand, flush, maxRate, round2(flush / maxRate)});

            // ⑦ 渲染
            double totalFluid = 0;
            String prevGroup = null;
            for (int i = 0; i < rows.size(); i++) {
                double[] r = rows.get(i);
                boolean head = st == 1 && i <= 1;      // 泵送桥塞 / 送球液
                // 按行自身特征定分组：砂比>0 即携砂液，否则纯液（前置液 / 顶替液）
                String grp;
                if (head) grp = (i == 0 ? "PLUG" : "BALL");
                else if (r[3] > 0) grp = "CARRY";
                else if (i == rows.size() - 1) grp = "FLUSH";
                else grp = "PAD";
                totalFluid += r[1];
                sb.append("<tr>");
                sb.append("<td>").append((int) r[0]).append("</td>");
                // 阶段名只在每组首行出现，与真实表一致
                sb.append("<td>").append(grp.equals(prevGroup) ? "" : pumpGroupName(grp, "")).append("</td>");
                prevGroup = grp;
                sb.append("<td>").append(fmt1(r[1])).append("</td>");
                sb.append("<td>").append(r[2] < 0 ? "-" : fmt0(r[2])).append("</td>");
                sb.append("<td>").append(r[3] < 0 ? "-" : fmt0(r[3])).append("</td>");
                sb.append("<td>").append(r[4] < 0 ? "-" : fmt2(r[4])).append("</td>");
                sb.append("<td>").append(r[5] < 0 ? "-" : fmt2(r[5])).append("</td>");
                sb.append("<td>").append(fmt2(r[6])).append("</td>");
                sb.append("<td>").append(fmt1(r[7])).append("</td>");
                sb.append("<td>").append(fmt1(r[8])).append("</td>");
                sb.append("<td>").append(head ? "滑溜水/活性水" : "活性水").append("</td>");
                sb.append("<td>").append(r[3] > 0 ? "20/40目石英砂" : "").append("</td>");
                sb.append("</tr>");
            }
            sb.append("</tbody></table>");

            // 合计不含送塞送球
            double sumExHead = totalFluid - (st == 1 ? 75 : 0);
            sb.append(placeholderText("（本段合计液量 " + fmt1(sumExHead)
                    + " m³（不含送塞送球），加砂量 " + fmt2(cumSand)
                    + " m³，顶替液 " + fmt2(flush) + " m³，泵注程序按公式自动生成，可编辑）"));
        }
        return sb.toString();
    }

    /** 泵注表列（主形态，396/522 张表一致） */
    private static final String[] PUMP_COLS = {
            "序号", "阶段", "净液量", "砂浓度", "砂比", "砂量",
            "累积砂量", "砂液量", "排量", "阶段时间(min)", "备注", "支撑剂"
    };

    /**
     * 泵注表第二行表头（单位行）。
     *
     * <p>照《压裂工程设计》模板：第一行写量名，第二行写单位，两者都有的表头只出现一次
     * （如「阶段时间(min)」量名单位合一，第二行留空）。
     */
    private static final String[] PUMP_SUB_COLS = {
            "", "", "(m³)", "(kg/m³)", "(%)", "(m³)",
            "(m³)", "(m³)", "(m³/min)", "", "", ""
    };

    /** 泵注表的列宽百分比（12 列，合计 100）—— 阶段/备注/支撑剂给宽一点，数字列收窄 */
    private static final int[] PUMP_COL_PCT = {
            5, 13, 8, 9, 6, 7, 9, 8, 9, 9, 7, 10
    };

    /** 宽松解析数字，失败返回 dft */
    private static double parseNumber(String s, double dft) {
        if (s == null) return dft;
        Matcher m = Pattern.compile("-?\\d+(\\.\\d+)?").matcher(s);
        return m.find() ? Double.parseDouble(m.group()) : dft;
    }

    private static double round2(double v) { return Math.round(v * 100) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10000) / 10000.0; }


    /* ============================================================
     *  射孔方式（= 文档类型）
     * ============================================================ */

    /** 规格里 {@code templates} 的默认键（三种射孔方式缺省都回落到它） */
    private static final String DEFAULT_PERFORATION_METHOD = "全程固井";

    /**
     * 定出本次生成用哪种射孔方式。
     *
     * <p>优先级与压前测试档位一致，都是「显式 &gt; 库里记的 &gt; 默认」：
     * <ol>
     *   <li>调用方显式传入 —— 用户在生成页当场选过，最高优先；</li>
     *   <li>该井<b>射孔方案表当前版本</b>里记的射孔方式 —— 射孔页调完保存时写进去的，
     *       保证「报告里的射孔方式」和「射孔页上算出来的表」始终一致；</li>
     *   <li>{@code null} —— 交给 {@link #resolvePerforationMethod(String)} 回落默认。</li>
     * </ol>
     */
    private String pickPerforationMethod(String explicit, String wbWellId) {
        if (explicit != null && !explicit.trim().isEmpty()) return explicit.trim();
        if (wbWellId == null || wbWellId.trim().isEmpty() || perforationTableService == null) return null;
        try {
            for (PerforationTableRecord rec : perforationTableService.loadCurrent(wbWellId.trim())) {
                String m = rec.getPerforationMethod();
                if (m != null && !m.trim().isEmpty()) return m.trim();
            }
        } catch (Exception e) {
            // 数据库不可用/未建表都可能：射孔方式是可选增强，读不到就走默认，不能让整篇生成失败
            log.debug("读取射孔方案表射孔方式失败，回落默认: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 归一化射孔方式名。
     *
     * <p>前端可能传「全程固井」「全程固井射孔」「全井段固井」「sleeve」等写法，
     * 统一收敛到 {@code perforation-agent-spec.json → templates} 的三个 key。
     * 匹配不上时退回 {@code 全程固井}（最常见工艺）。
     */
    private String resolvePerforationMethod(String wanted) {
        List<String> names = perforationAgentSpec == null
                ? java.util.Collections.emptyList() : perforationAgentSpec.templateNames();
        if (names.isEmpty()) {
            return DEFAULT_PERFORATION_METHOD;
        }
        if (wanted == null || wanted.trim().isEmpty()) return DEFAULT_PERFORATION_METHOD;
        String w = wanted.trim();
        // 1) 精确命中
        if (names.contains(w)) return w;
        // 2) 包含命中：先看谁被包含在入参里（「全程固井射孔」含「全程固井」）
        for (String n : names) {
            if (w.contains(n)) return n;
        }
        for (String n : names) {
            if (n.contains(w)) return n;
        }
        // 3) 关键词命中：「滑套/桥塞」这类特征词
        if (w.contains("滑套") || w.toLowerCase().contains("sleeve")) return "滑套压裂";
        if (w.contains("半程") || w.contains("半封")) return "半程固井";
        if (w.contains("全程") || w.contains("全封")) return "全程固井";
        log.warn("无法识别的射孔方式「{}」，回落 {}", w, DEFAULT_PERFORATION_METHOD);
        return DEFAULT_PERFORATION_METHOD;
    }

    /* ============================================================
     *  压前测试（小压测试）泵注程序
     * ============================================================ */

    /**
     * 定出本次生成用哪一档小压测试模板。
     *
     * <p>优先级：
     * <ol>
     *   <li>调用方显式传入（URL {@code ?preTestVariant=}）—— 用户在生成页当场切过档，最高优先；</li>
     *   <li>该井<b>泵注表当前版本</b>里记的档位 —— 保证「同一口井再次生成」与上次一致，
     *       不受换电脑/清缓存影响；</li>
     *   <li>{@code null} —— 交给 {@link #resolvePreTestVariant(String)} 回落到规格默认。</li>
     * </ol>
     *
     * <p>为什么第 2 步要看泵注表：小压测试的表数据本身不在库里（是内置工艺标准），
     * 库里只记「这口井选了哪一档」。泵注表是这口井压裂设计里唯一必填的结构化表，
     * 档位挂在它的版本记录上，天然跟着版本走，也能追溯历史。
     */
    private String pickPreTestVariant(String explicit, String wbWellId) {
        if (explicit != null && !explicit.trim().isEmpty()) return explicit.trim();
        if (wbWellId == null || wbWellId.trim().isEmpty() || pumpTableService == null) return null;
        try {
            PumpTableRecord rec = pumpTableService.loadCurrent(wbWellId.trim());
            if (rec != null && rec.getPretestVariant() != null
                    && !rec.getPretestVariant().trim().isEmpty()) {
                return rec.getPretestVariant().trim();
            }
        } catch (Exception e) {
            // 档位是可选增强，读不到就走默认档，不能因为它让整篇生成失败
            log.debug("读取泵注表小压测试档位失败，回落默认档: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 归一化档位名。
     *
     * <p>前端可能传来「12方」「12」「12m3」「12 方」等多种写法，统一收敛到规格里
     * {@code preTestProgram.variants} 的 key；匹配不上时退回 {@code defaultVariant}。
     */
    private String resolvePreTestVariant(String wanted) {
        JsonNode pp = agent.preTestProgram();
        JsonNode variants = pp.get("variants");
        String def = pp.path("defaultVariant").asText("12方");
        if (variants == null || !variants.isObject()) return def;
        if (wanted == null || wanted.trim().isEmpty()) return def;

        // 抽出数字部分比对：「15 m³」→15 → 再拼回「15方」
        String digits = wanted.replaceAll("[^0-9]", "");
        if (!digits.isEmpty()) {
            String k = digits + "方";
            if (variants.has(k)) return k;
        }
        String raw = wanted.trim();
        if (variants.has(raw)) return raw;

        // 兜底：遍历 key 做包含匹配
        java.util.Iterator<String> it = variants.fieldNames();
        while (it.hasNext()) {
            String key = it.next();
            if (key.contains(digits) || raw.contains(key)) return key;
        }
        return def;
    }

    /**
     * 渲染「压前测试（小压测试）泵注程序」整表。
     *
     * <p>数据全部来自 {@code fracturing-agent-spec.json → preTestProgram}，
     * 由用户在生成页面选择 12方 / 15方 档位后整体写入本节，不做任何计算。
     *
     * <p>对应工程设计文档章节：<b>六、压前测试（小压测试）泵注程序</b>
     * （来源资料：《小压测试.xlsx》的 12方 / 15方 两个 sheet）。
     */
    private String buildPreTestProgramTable(JsonNode sec, Map<String, String> ctx) {
        JsonNode pp = agent.preTestProgram();
        JsonNode variants = pp.get("variants");
        if (variants == null || !variants.isObject() || variants.size() == 0) {
            return placeholderText("（未配置压前测试泵注程序模板，请在 fracturing-agent-spec.json → preTestProgram 中补充）");
        }

        // 档位优先取 ctx（已归一化），其次章节自身的 defaultVariant，最后规格全局默认
        String variantKey = ctx.get("preTestVariant");
        if (variantKey == null || variantKey.isEmpty()) {
            variantKey = sec.path("defaultVariant").asText(pp.path("defaultVariant").asText("12方"));
        }
        JsonNode v = variants.get(variantKey);
        if (v == null) {
            v = variants.get(pp.path("defaultVariant").asText("12方"));
            variantKey = pp.path("defaultVariant").asText("12方");
        }
        if (v == null) return placeholderText("（压前测试模板档位缺失）");

        // 列名
        List<String> cols = new ArrayList<>();
        JsonNode colsNode = pp.get("columns");
        if (colsNode != null && colsNode.isArray()) {
            for (JsonNode c : colsNode) cols.add(c.asText());
        }
        if (cols.isEmpty()) {
            cols.add("序号");
            cols.add("阶段");
            cols.add("子阶段");
            cols.add("净液量(m³)");
            cols.add("套管排量(m³/min)");
            cols.add("阶段时间(min)");
            cols.add("压裂液");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("<table><thead><tr>");
        for (String c : cols) sb.append("<th>").append(esc(c)).append("</th>");
        sb.append("</tr></thead><tbody>");

        JsonNode rows = v.get("rows");
        if (rows != null && rows.isArray()) {
            for (JsonNode r : rows) {
                sb.append("<tr>");
                sb.append("<td>").append(r.path("no").asText("")).append("</td>");
                sb.append("<td>").append(esc(r.path("stage").asText(""))).append("</td>");
                sb.append("<td>").append(esc(r.path("sub").asText(""))).append("</td>");
                sb.append("<td>").append(numOrDash(r.get("fluid"))).append("</td>");
                sb.append("<td>").append(numOrDash(r.get("rate"))).append("</td>");
                sb.append("<td>").append(numOrDash(r.get("minutes"))).append("</td>");
                sb.append("<td>").append(esc(r.path("liquid").asText(""))).append("</td>");
                sb.append("</tr>");
            }
        }

        // 合计行：净液量 / 时间（排量列留空，合计无意义）。
        // 列数必须与数据行一致（7 列），否则导出时 Word 会把缺的列补成空格、整表错位。
        double totalFluid = v.path("totalFluid").asDouble(0);
        double totalTime = v.path("totalTime").asDouble(0);
        sb.append("<tr>");
        sb.append("<td colspan=\"3\">合计</td>");   // 序号+阶段+子阶段
        sb.append("<td>").append(fmtNum(totalFluid)).append("</td>");   // 净液量
        sb.append("<td></td>");                                          // 套管排量
        sb.append("<td>").append(fmtNum(totalTime)).append("</td>");     // 阶段时间
        sb.append("<td></td>");                                          // 压裂液
        sb.append("</tr>");

        sb.append("</tbody></table>");

        // 备注
        JsonNode notes = pp.get("notes");
        if (notes != null && notes.isArray() && notes.size() > 0) {
            sb.append("<p><b>备注：</b></p>");
            for (JsonNode n : notes) {
                sb.append("<p>").append(esc(n.asText(""))).append("</p>");
            }
        }

        return sb.toString();
    }

    /** 表格数值：null / 非数值 输出「-」，整数不带小数点 */
    private String numOrDash(JsonNode n) {
        if (n == null || n.isNull()) return "-";
        if (n.isNumber()) return fmtNum(n.asDouble());
        String s = n.asText("").trim();
        return s.isEmpty() ? "-" : esc(s);
    }

    private String fmtNum(double d) {
        if (Math.abs(d - Math.rint(d)) < 1e-9) return String.valueOf((long) Math.rint(d));
        return fmt1(d);
    }

    /** 从源文档压裂点表推断段数 */
    private int guessStageCount(AgentFieldExtractor.ExtractBundle bundle) {
        AgentFieldExtractor.TableValue tv = bundle.table("fractureStageTable");
        if (tv == null || tv.isEmpty()) return 1;
        int stageCol = -1;
        for (int i = 0; i < tv.headers.size(); i++) {
            if (tv.headers.get(i).contains("分段")) {
                stageCol = i;
                break;
            }
        }
        if (stageCol < 0) return Math.max(1, Math.min(tv.rows.size(), 12));
        java.util.Set<String> stages = new java.util.LinkedHashSet<>();
        for (List<String> row : tv.rows) {
            if (stageCol < row.size() && row.get(stageCol) != null && !row.get(stageCol).trim().isEmpty()) {
                stages.add(row.get(stageCol).trim());
            }
        }
        return Math.max(1, stages.size());
    }

    /**
     * LLM 生成章节（带<b>硬超时</b>，失败/超时一律回退占位）。
     *
     * <p>为什么必须硬超时：本方法是 41 节点流水线里的同步一步，
     * 上面 {@link #llmSectionPool} 的注释里记了实测数据 ——
     * 其余 40 个节点 0.29 秒跑完，这一个节点能卡 90 秒。
     * 不做超时控制的话，前端看到的就是「进度条停住不动」，用户会以为页面死了。
     *
     * <p>超时后的降级策略是「占位 + warning」，不是抛异常：
     * 一个章节没出来可以人工补，因为一个章节把整篇文档生成失败不划算。
     */
    private String renderByLlm(JsonNode sec, AgentFieldExtractor.ExtractBundle bundle,
                               Map<String, String> ctx, AgentResult result) {
        String prompt = sec.path("llmPrompt").asText("");
        if (prompt.isEmpty() || llmService == null || !llmService.isEnabled()) {
            result.warnings.add("章节「" + sec.path("title").asText()
                    + "」需要大模型生成，但大模型未启用，已置为占位");
            return placeholder("（该章节需大模型生成，当前未启用，请人工补充）");
        }
        StringBuilder input = new StringBuilder();
        boolean inputHasNoSourceField = true;
        for (String fk : agent.fieldKeysOf(sec)) {
            String v = bundle.text(fk);
            if (!v.isEmpty()) {
                inputHasNoSourceField = false;
                input.append("【").append(fk).append("】").append(truncate(v, 1200)).append('\n');
            }
        }
        input.append("井名：").append(ctx.getOrDefault("wellName", "")).append('\n');

        /*
         * 输入全空 → 不再「一律降级」，而是走**井参兜底**。
         *
         * 实测（2026-11-10）：本方法唯一的调用点 C8-4-2「现场井控风险提示」，
         * prompt 要求「第 2 条与第 4 条从井控提示文本自动分析得出」，
         * 而井控提示（wellControlText）在本井源文档里不存在 —— 送进模型的
         * 只有「井名：TEST」一行。
         *
         * 之前的做法是「输入空就立刻占位」。问题是：这一节的 4 条里有 3 条
         * （地面环境条件 / 施工生产状况 / 井控风险识别）本来就跟井控提示无关，
         * 只依赖井名、层位、压裂层段深度、射孔方式这些**我们确定掌握**的信息。
         * 直接判死等于让用户手写一整节，代价远高于「用井参生成 + 标注待核」。
         *
         * 所以分两档：
         * <ul>
         *   <li>有井名/层位/射孔方式可依 → 用<b>精简提示词</b>调一次，并把
         *       已掌握的井参显式写进提示词，要求模型在该条上「结合现场实际补充」；</li>
         *   <li>连井名都是空的（理论上不会发生）→ 才真的降级为占位。</li>
         * </ul>
         * 无论哪一档，只要本次有字段没抽到，都会往 warnings 里记一条，
         * 让用户在生成结果里看到「这节是基于井参推定，需现场核实」。
         */
        final String secKey = sec.path("key").asText();
        final String secTitle = sec.path("title").asText();
        String effectivePrompt = prompt;
        if (inputHasNoSourceField) {
            boolean hasWellParam = !ctx.getOrDefault("wellName", "").trim().isEmpty();
            if (!hasWellParam) {
                log.warn("LLM 章节跳过 {}：引用字段未抽取到且无井参可用，不发起大模型调用", secKey);
                result.warnings.add("章节「" + secTitle
                        + "」所需数据在源文档中未找到，已置为占位，请人工补充");
                return placeholder("（源文档未找到生成该章节所需的数据，请人工补充）");
            }
            log.warn("LLM 章节 {} 引用字段未抽取到，改用井参兜底生成", secKey);
            result.warnings.add("章节「" + secTitle
                    + "」所依赖的源文档数据未找到，本节依据井参推定生成，请现场核实");

            /*
             * 兜底提示词必须自带足够的井参。
             *
             * ⚠️ 上一版只写了「依据井基本信息合理推定」，而 user 消息里实际只有
             * 「井名：TEST」一行 —— 模型拿不到层位、深度、射孔方式，也就没有
             * 「合理推定」的依据，只能泛泛而谈或干脆不返回（实测两次都超时）。
             * 这里把 ctx 里已掌握的字段显式列出来，让模型有据可依。
             */
            StringBuilder params = new StringBuilder();
            appendCtx(params, ctx, "井名", "wellName");
            appendCtx(params, ctx, "井组", "wellGroup");
            appendCtx(params, ctx, "目的层", "targetLayer");
            appendCtx(params, ctx, "射孔方式", "perforationMethod");
            appendCtx(params, ctx, "射孔方向", "perforationDirection");
            // 井段三参在本规格里叫 wellSectionStart/End/Length，
            // 不要写成 layerTopDepth/totalDepth（规格里没有这两个键，会静默跳过）。
            appendCtx(params, ctx, "压裂井段顶(m)", "wellSectionStart");
            appendCtx(params, ctx, "压裂井段底(m)", "wellSectionEnd");
            appendCtx(params, ctx, "压裂井段长(m)", "wellSectionLength");
            appendCtx(params, ctx, "射孔位置", "perforationPosition");
            effectivePrompt = secTitle + "（"
                    + (prompt.isEmpty() ? "按煤层气压裂施工现场管理常规要求生成" : prompt)
                    + "）\n\n本井已掌握的基础信息如下，请据此推定，"
                    + "缺失项写「结合现场实际确定」，严禁编造具体监测数值：\n"
                    + params;
        }
        final String in = input.toString();
        // lambda 只能捕获 effectively-final 变量。effectivePrompt 在兜底分支里被赋值过，
        // 编译器不再认为它 effectively-final，必须拷贝一份 final 快照给线程池。
        final String promptForCall = effectivePrompt;

        /*
         * ============================================================
         *  Python 文本技能旁路（2026-11-15 新增）
         * ============================================================
         *
         * 顺序很重要：**先试 Python，失败再走原流程**。
         * 反过来（先 Java 失败再试 Python）会让总耗时变成 25s + 20s，
         * 用户等 45 秒看到占位，体验更差。
         *
         * Python 侧的超时由本类传下去，且被强制压到 sectionLlmTimeoutMs - 5s，
         * 原因见 TextSkillFacade 的类注释（实测一次成功调用 105 秒）。
         *
         * 注意：Python 成功后**直接 return**，不参与下面的 attempt 重试循环 ——
         * Python 内部已经做过自己的超时控制，再套一层重试只会翻倍浪费时间。
         */
        if (textSkillFacade != null) {
            long pyT0 = System.currentTimeMillis();
            /*
             * ⚠️ 必须走线程池 + fut.get 超时，不能直接同步调。
             *
             * PySkillClient 的 readTimeout 是 130 秒（要 > Python 侧 115 秒的 LLM 预算），
             * 如果这里直接 textSkillFacade.generate(...)，一旦 Python 卡在
             * 「连上了但迟迟不返回」，Java 会被拖满 130 秒 ——
             * 比下面 Java 原路径的 sectionLlmTimeoutMs 保护还长，
             * 等于把整个流水线最脆弱的一环放在了最没有保护的地方。
             *
             * 这里再套一层同等预算：到点就 cancel + Future.cancel(true)，
             * 然后把超时当成「Python 未生效」继续走 Java 实现。
             */
            java.util.concurrent.Future<com.scyy.report.engine.service.pyskill.TextSkillFacade.TextResult>
                    pyFut = llmSectionPool.submit(() -> textSkillFacade.generate(
                    sec.path("key").asText("-"),
                    secTitle,
                    textSkillFacade.collectWellParams(ctx),
                    prompt,
                    sectionLlmTimeoutMs));

            com.scyy.report.engine.service.pyskill.TextSkillFacade.TextResult tr = null;
            try {
                tr = pyFut.get(sectionLlmTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                pyFut.cancel(true);
                log.warn("LLM 章节 Python 技能超时 {}（超过 {}ms 上限），回退 Java 实现",
                        secKey, sectionLlmTimeoutMs);
                result.warnings.add("章节「" + secTitle + "」Python 技能超时，已回退 Java 实现");
            } catch (InterruptedException ie) {
                pyFut.cancel(true);
                Thread.currentThread().interrupt();
                log.warn("LLM 章节 Python 技能被中断 {}", secKey);
            } catch (Exception e) {
                pyFut.cancel(true);
                log.warn("LLM 章节 Python 技能异常 {}：{}", secKey, e.toString());
            }

            if (tr != null && tr.ok) {
                log.info("LLM 章节生成成功（Python 技能）{}（{}ms，{} 段，模板 {}）",
                        secKey, System.currentTimeMillis() - pyT0, tr.paragraphs.size(), tr.template);
                StringBuilder sb = new StringBuilder();
                for (String p : tr.paragraphs) {
                    sb.append("<p>").append(esc(p)).append("</p>");
                }
                return sb.toString();
            }
            if (tr != null) {
                // 失败不立即降级，继续走原来的 Java 实现 —— Python 只是加速层，
                // 不该因为它挂了就少一个章节。
                log.warn("LLM 章节 Python 技能未生效 {}（{}ms）：{} / {}",
                        secKey, tr.costMs, tr.error, tr.hint);
                result.warnings.add("章节「" + secTitle + "」Python 技能未生效，已回退 Java 实现："
                        + (tr.error == null ? "" : tr.error));
            }
        }

        String out = null;
        int attempt = 0;
        long t0 = System.currentTimeMillis();
        while (attempt <= sectionLlmRetries) {
            attempt++;
            java.util.concurrent.Future<String> fut = null;
            try {
                fut = llmSectionPool.submit(() -> llmService.generate(promptForCall, in));
                out = fut.get(sectionLlmTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                long cost = System.currentTimeMillis() - t0;
                if (out != null && !out.trim().isEmpty()) {
                    log.info("LLM 章节生成成功 {}（第 {} 次，{}ms，{} 字）",
                            secKey, attempt, cost, out.trim().length());
                    return wrapParagraphs(out.trim());
                }
                log.warn("LLM 章节返回空 {}（第 {} 次，{}ms）", secKey, attempt, cost);
            } catch (java.util.concurrent.TimeoutException te) {
                // 关键路径：网关 90 秒硬断开，本地 180 秒等不到自己的超时。
                // 这里主动放弃本轮，cancel 掉任务，避免线程泄漏后继续占着连接。
                if (fut != null) fut.cancel(true);
                log.warn("LLM 章节超时 {}（第 {} 次，超过 {}ms 上限）",
                        secKey, attempt, sectionLlmTimeoutMs);
            } catch (Exception e) {
                if (fut != null) fut.cancel(true);
                log.warn("LLM 章节生成失败 {}（第 {} 次）: {}", secKey, attempt, e.getMessage());
            }
            // 还有重试额度：稍稍退一步再试，避免网关刚断开就立刻二次撞上
            if (attempt <= sectionLlmRetries) {
                try {
                    Thread.sleep(sectionLlmRetryBackoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        /*
         * 全部尝试都没拿到内容 → 降级。
         *
         * <p>这里只剩「有数据（或已走井参兜底）但模型没吐出来」，
         * 措辞也不再提「源数据缺失」—— 那是调用前那条 warning 的职责。
         * 混着说会让用户搞不清该去补源文档还是该重试。
         */
        long totalMs = System.currentTimeMillis() - t0;
        log.warn("LLM 章节最终失败 {}（共 {} 次，{}ms），已降级为占位", secKey, attempt, totalMs);
        result.warnings.add("章节「" + secTitle + "」大模型生成失败（已尝试 "
                + attempt + " 次），已置为占位，请人工补充");
        return placeholder("（大模型生成失败，请人工补充）");
    }

    /**
     * 把 ctx 里某个井参拼成「标签：值」一行，值不存在就整行跳过。
     *
     * <p>为什么要逐项判空：兜底提示词的价值在于「把已知条件交给模型」，
     * 若把「压裂层段顶深(m)：null」这种行也拼进去，模型会把 null 当成数据，
     * 生成出对不上实际的句子，比不写更糟。
     *
     * @param sb 目标缓冲
     * @param ctx 上下文（键 → 值）
     * @param label 给模型看的中文标签
     * @param key ctx 的键
     */
    private static void appendCtx(StringBuilder sb, Map<String, String> ctx, String label, String key) {
        String v = ctx.get(key);
        if (v == null || v.trim().isEmpty()) return;
        sb.append("- ").append(label).append('：').append(v.trim()).append('\n');
    }

    /** 设计执行的标准表 */
    private String buildStandardsTable() {        List<String[]> std = agent.standards();
        StringBuilder sb = new StringBuilder();
        sb.append("<table><thead><tr><th>序号</th><th>名称</th><th>文号/标准号</th></tr></thead><tbody>");
        int i = 1;
        for (String[] s : std) {
            sb.append("<tr><td>").append(i++).append("</td><td>").append(esc(s[1]))
                    .append("</td><td>").append(esc(s[0])).append("</td></tr>");
        }
        return sb.append("</tbody></table>").toString();
    }

    /** 压裂液检测指标表 */
    private String buildFluidTables() {
        StringBuilder sb = new StringBuilder();
        for (JsonNode t : agent.fluidStandards()) {
            sb.append("<p>").append(esc(t.path("caption").asText(""))).append("</p>");
            sb.append("<table><thead><tr>");
            for (JsonNode h : t.path("headers")) {
                sb.append("<th>").append(esc(h.asText())).append("</th>");
            }
            sb.append("</tr></thead><tbody>");
            for (JsonNode row : t.path("rows")) {
                sb.append("<tr>");
                for (JsonNode c : row) sb.append("<td>").append(esc(c.asText())).append("</td>");
                sb.append("</tr>");
            }
            sb.append("</tbody></table>");
        }
        return sb.toString();
    }

    /* ============================================================
     *  上下文与占位符
     * ============================================================ */

    private Map<String, String> buildContext(AgentResult result,
                                             AgentFieldExtractor.ExtractBundle bundle) {
        Map<String, String> ctx = new LinkedHashMap<>();
        ctx.put("wellName", result.wellName);
        ctx.put("wellGroup", result.wellGroup);
        ctx.put("targetLayer", result.targetLayer);
        for (Map.Entry<String, AgentFieldExtractor.ExtractResult> e : bundle.fields.entrySet()) {
            AgentFieldExtractor.ExtractResult r = e.getValue();
            if (!r.found || r.value == null) continue;
            if (r.value instanceof AgentFieldExtractor.TableValue) continue;
            if (r.value instanceof AgentFieldExtractor.ImageValue) continue;
            String v = String.valueOf(r.value);
            if (r.value instanceof Double) v = AgentFieldExtractor.fmt((Double) r.value);
            ctx.put(e.getKey(), v);
        }
        return ctx;
    }

    private static final Pattern P_HOLDER = Pattern.compile("\\{#([A-Za-z0-9_]+)\\}");

    private String fillPlaceholders(String s, Map<String, String> ctx) {
        if (s == null || s.isEmpty()) return "";
        Matcher m = P_HOLDER.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1);
            String v = ctx.get(key);
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /* ============================================================
     *  井名 / 井组 / 目的层 推断
     * ============================================================ */

    /** 从源文档前若干段里找「XX井…设计」形式的标题 */
    private String guessWellName(SourceDocumentOutlineService.Outline outline) {
        Pattern p = Pattern.compile("([\\u4e00-\\u9fa5]{1,6}[0-9]+(?:-[0-9]+[A-Za-z]?)?(?:-[0-9]+[\\u4e00-\\u9fa5][0-9]+)?)井");
        int limit = Math.min(outline.blocks.size(), 40);
        for (int i = 0; i < limit; i++) {
            SourceDocumentOutlineService.Block b = outline.blocks.get(i);
            if (b.type != SourceDocumentOutlineService.BlockType.PARAGRAPH) continue;
            Matcher m = p.matcher(b.text);
            if (m.find()) return m.group(1);
        }
        return "";
    }

    /** 「郑58-5B-3平2」→「郑58-5B」 */
    public static String deriveWellGroup(String wellName) {
        if (wellName == null || wellName.isEmpty()) return "";
        Matcher m = Pattern.compile("^([\\u4e00-\\u9fa5]{1,6}[0-9]+-[0-9]+[A-Za-z]?)").matcher(wellName.trim());
        if (m.find()) return m.group(1);
        return wellName;
    }

    /** 从源文档找「N#煤」目的层 */
    private String deriveTargetLayer(SourceDocumentOutlineService.Outline outline) {
        Pattern p = Pattern.compile("([0-9]+)\\s*#\\s*煤");
        for (SourceDocumentOutlineService.Block b : outline.blocks) {
            if (b.type != SourceDocumentOutlineService.BlockType.PARAGRAPH) continue;
            Matcher m = p.matcher(b.text);
            if (m.find()) return m.group(1) + "#";
        }
        return "3#";
    }

    /* ============================================================
     *  小工具
     * ============================================================ */

    private String wrapParagraphs(String text) {
        if (text == null || text.trim().isEmpty()) return "";
        if (text.contains("<p>") || text.contains("<table")) return text;
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            sb.append("<p>").append(esc(t)).append("</p>");
        }
        return sb.toString();
    }

    private String placeholder(String msg) {
        // ⚠️ 类名 `agent-placeholder` 是 sectionStatus() 判定「placeholder」状态的依据。
        // 改这里必须同步改 sectionStatus()，否则占位会被当成「已生成」上报给前端。
        return "<p class=\"agent-placeholder\">" + esc(msg) + "</p>";
    }

    /**
     * 本轮生成中「已经被某张附图占用」的源图片序号。
     *
     * <h3>为什么需要去重</h3>
     * 附图 1~4 的 {@code titlePattern} 都是「精确图题 | 宽松兜底」两段式，
     * 比如附图 1 是 {@code {#wellName}井.*录井.*图|录井综合图}。
     * 一旦精确匹配失败（源文档图题措辞不同），就会落到宽松段，
     * 而宽松段在多口井合订的井组文档里可能同时命中「平1井录井综合图」和「平2井录井综合图」；
     * 更糟的是附图 2 的兜底段如果把「录井」也带上，就会和附图 1 抢同一张图。
     *
     * <p>表现就是用户说的「第九章附图很多重复」：同一张图在附图 1 和附图 2 下各印一遍。
     *
     * <h3>⚠️ 必须用 ThreadLocal，不能用普通字段</h3>
     * 本类是 Spring 单例，SSE 生成是多线程的。用实例字段的话，
     * 井 A 的生成会把井 B 的「已用图片序号」也当成自己的，
     * 导致井 B 的附图凭空丢失 —— 而且偶发、难复现。
     */
    private final ThreadLocal<java.util.Set<Integer>> usedFigureIndexes =
            ThreadLocal.withInitial(java.util.HashSet::new);

    /**
     * 附图：按 {@code locate.titlePattern}（支持 {@code |} 分隔的候选，可含占位符）
     * 在源地质设计里找对应图片，输出 base64 内联 {@code <img>}，导出时由
     * {@code WordExportService} 转成 Word 图片。
     *
     * <p>匹配锚点优先用图片所在段落自身的文本（图题常与图片同段或紧随其后）。
     */
    private String renderSourceFigure(JsonNode sec, Map<String, String> ctx,
                                      SourceDocumentOutlineService.Outline outline) {
        String raw = sec.path("locate").path("titlePattern").asText("");
        if (raw.isEmpty() || outline == null) return placeholder("（未配置附图匹配规则）");

        SourceDocumentOutlineService.Block hit = null;
        for (String one : raw.split("\\|")) {
            String pat = fillPlaceholders(one.trim(), ctx);
            if (pat.isEmpty()) continue;
            Pattern p;
            try {
                p = Pattern.compile(pat);
            } catch (Exception e) {
                p = Pattern.compile(Pattern.quote(pat));
            }
            /*
             * 本井优先。
             *
             * 源文档是井组多井合订本时，「导向图」「顶面构造图」这类兜底模式
             * 会同时命中「平1井导向图」和「平2井导向图」。取第一条的话，
             * 本井是平2却印了平1的图 —— 这比「图重复」更严重：图是错的。
             *
             * 所以先用「图题里含本井井号」过滤一遍，命中了就用；
             * 一个都没有（比如区块级构造图本来就不带单井井号）才退回原来的顺序取第一条。
             */
            String wellNameInCtx = ctx == null ? "" : ctx.getOrDefault("wellName", "");
            hit = findFigureOfWell(outline, p, wellNameInCtx);
            if (hit != null) break;
            hit = findFigure(outline, p);

            if (hit != null) break;
        }
        if (hit == null || hit.imageBytes == null || hit.imageBytes.length == 0) {
            return placeholder("（地质设计中未找到该附图，请人工补入）");
        }
        usedFigureIndexes.get().add(hit.imageIndex);
        String type = hit.contentType == null || hit.contentType.isEmpty() ? "image/png" : hit.contentType;
        String b64 = java.util.Base64.getEncoder().encodeToString(hit.imageBytes);
        String caption = hit.imageCaption == null || hit.imageCaption.trim().isEmpty()
                ? hit.imageContext : hit.imageCaption;
        log.info("附图嵌入：title={} ← 图片#{}（{}）", sec.path("title").asText(""),
                hit.imageIndex, caption == null ? "" : caption.trim());
        return "<p style=\"text-align:center\"><img src=\"data:" + type + ";base64," + b64 + "\" /></p>";
    }

    /**
     * 按图题找图，<b>跳过本轮已被其它附图用掉的图片</b>。
     *
     * <p>两轮匹配（先图题、后上下文）都要跳过已用图：否则第一轮全失败、
     * 第二轮仍会互相抢同一张，重复问题照旧。
     */
    private SourceDocumentOutlineService.Block findFigure(SourceDocumentOutlineService.Outline outline,
                                                          Pattern p) {
        for (SourceDocumentOutlineService.Block b : outline.images()) {
            if (usedFigureIndexes.get().contains(b.imageIndex)) continue;
            if (b.imageCaption != null && p.matcher(b.imageCaption).find()) return b;
        }
        for (SourceDocumentOutlineService.Block b : outline.images()) {
            if (usedFigureIndexes.get().contains(b.imageIndex)) continue;
            if (b.imageContext != null && p.matcher(b.imageContext).find()) return b;
        }
        return null;
    }

    /**
     * 在满足 {@code p} 的图片里，<b>优先返回图题含本井井号</b>的那一张。
     *
     * <p>用于井组多井合订的源文档：兜底模式命中多口井的同名图时，
     * 带本井井号的那张才是本井的。井号比较走 {@code norm()}（忽略全角/空格/大小写），
     * 因为源文档里「郑58-5B-3平2」常写成「郑58-5B-3平2 」「郑５８-5B-3平2」。
     *
     * @return 没有带本井井号的命中图时返回 {@code null}，由调用方退回普通匹配
     */
    private SourceDocumentOutlineService.Block findFigureOfWell(
            SourceDocumentOutlineService.Outline outline, Pattern p, String wellName) {
        String self = AgentFieldExtractor.norm(wellName);
        if (self.isEmpty()) return null;
        for (SourceDocumentOutlineService.Block b : outline.images()) {
            if (usedFigureIndexes.get().contains(b.imageIndex)) continue;
            String cap = b.imageCaption == null ? "" : b.imageCaption;
            String ctxText = b.imageContext == null ? "" : b.imageContext;
            if (!p.matcher(cap).find() && !p.matcher(ctxText).find()) continue;
            if (AgentFieldExtractor.norm(cap + ctxText).contains(self)) return b;
        }
        return null;
    }

    /**
     * 把抽取到的图片值渲染成内联 base64 {@code <img>}，供 WordExportService 转成 Word 图片。
     *
     * <p>宽度按图片自身 cm 值给上限，超宽时等比缩放——模板里破碎指数图约 15.9cm 宽，
     * 而正文区宽约 15.5cm，不设上限会被 Word 截掉右半边。
     */
    private String imageValueToHtml(AgentFieldExtractor.ImageValue iv) {
        if (iv == null || iv.bytes == null || iv.bytes.length == 0) {
            return placeholder("（该图片未能从源文档取到，请人工补充）");
        }
        String type = (iv.contentType == null || iv.contentType.trim().isEmpty())
                ? "image/png" : iv.contentType;
        String b64 = java.util.Base64.getEncoder().encodeToString(iv.bytes);
        // 正文可用宽度约 15.5cm，超出等比缩到 15.5
        double w = iv.widthCm > 0 ? Math.min(iv.widthCm, 15.5) : 15.5;
        return "<p style=\"text-align:center\"><img src=\"data:" + type + ";base64," + b64
                + "\" style=\"width:" + fmt1(w) + "cm\" /></p>";
    }

    /** 从「最高排量 12 m³/min，总液量 2200 m³」这类描述里抠出某个标签后的数字 */
    private static String extractNum(String desc, String label) {
        if (desc == null || label == null) return null;
        int i = desc.indexOf(label);
        if (i < 0) return null;
        String tail = desc.substring(i + label.length());
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\s*([0-9]+(?:\\.[0-9]+)?)").matcher(tail);
        return m.find() ? m.group(1) : null;
    }

    private static Double parseDoubleOrNull(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String placeholderText(String msg) {
        return placeholder(msg);
    }

    /**
     * 「用户上传」类附图（附图5 施工管柱示意图 / 附图6 井场布置图）取图。
     *
     * <h3>为什么需要这个方法</h3>
     * 这两张图在压裂地质设计里<b>本来就没有</b>（地质设计只到录井图、导向图、构造图、
     * 井位部署图这四张），所以 spec 早期把它们标成 {@code USER_UPLOAD}，
     * 渲染时直接吐一句「此处图片需用户上传」占位。问题是：
     * 用户在工作台「附图及附表」模块里<b>确实传了</b>这两张图
     * （attachmentType = {@code FIG_STRINGS} / {@code FIG_SITE}），
     * 但生成侧从来没去 {@code COMM_WB_ATTACHMENT} 查过 ——
     * 于是「传了也不显示」，用户只能看到占位。
     *
     * <h3>取图规则</h3>
     * <ol>
     *   <li>spec 里该章节配了 {@code attachmentType} 才查；没配直接占位（兼容旧规格）</li>
     *   <li>按 {@code WB_WELL_ID + ATTACHMENT_TYPE} 取<b>最新上传</b>的一条
     *       （{@link WorkbenchAttachmentService#findByType} 已按 UPLOAD_TIME DESC 取首条）</li>
     *   <li>读磁盘字节 → 内联 base64。和附图 1~4 走同一个 {@code data:image/...} 通道，
     *       导出时由 {@code WordExportService} 统一转成 Word 图片</li>
     *   <li>任何一步失败（没传 / 文件丢了 / 井号为空）都退化为占位，
     *       <b>文案要说清「是没传」还是「读失败」</b>，别让用户猜</li>
     * </ol>
     *
     * <p>⚠️ 不要把「读失败」静默成「没上传」：这两种情况用户要做的事完全不同
     * （一个去上传，一个找运维查磁盘）。
     */
    private String renderUserUploadFigure(JsonNode sec, AgentFieldExtractor.ExtractBundle bundle) {
        String type = sec.path("attachmentType").asText("").trim();
        if (type.isEmpty()) {
            return placeholder("（此处图片需用户上传）");
        }
        if (attachmentService == null) {
            return placeholder("（此处图片需用户上传：附件服务未启用）");
        }
        String wbWellId = bundle == null ? "" : (bundle.wbWellId == null ? "" : bundle.wbWellId.trim());
        if (wbWellId.isEmpty()) {
            return placeholder("（此处图片需用户上传：未指定工作台井号，无法定位附件）");
        }

        com.scyy.report.engine.model.WorkbenchAttachment att;
        try {
            att = attachmentService.findByType(wbWellId, type);
        } catch (Exception e) {
            log.warn("附图读取附件记录失败: wbWellId={}, type={}, err={}", wbWellId, type, e.getMessage());
            return placeholder("（附图读取失败：附件记录查询异常，请稍后重试或联系管理员）");
        }
        if (att == null || att.getAttachmentId() == null || att.getAttachmentId().trim().isEmpty()) {
            return placeholder("（此处图片需用户上传：尚未在「附图及附表」中上传）");
        }

        byte[] bytes;
        try {
            bytes = attachmentService.download(att.getAttachmentId());
        } catch (Exception e) {
            log.warn("附图读取附件内容失败: id={}, name={}, err={}",
                    att.getAttachmentId(), att.getFileName(), e.getMessage());
            // 文件在库里登记了但磁盘读不到 —— 必须说清是「读失败」，不是「没上传」
            return placeholder("（附图读取失败：文件「" + att.getFileName() + "」无法读取，请重新上传）");
        }
        if (bytes == null || bytes.length == 0) {
            return placeholder("（附图读取失败：文件「" + att.getFileName() + "」内容为空，请重新上传）");
        }

        String mime = guessImageMime(att.getFileName(), bytes);
        if (mime == null) {
            // 传了 PDF / docx 这类非图片文件：明确告诉用户，别静默吞掉
            return placeholder("（上传的文件「" + att.getFileName() + "」不是图片格式，请改传 png/jpg）");
        }

        String b64 = java.util.Base64.getEncoder().encodeToString(bytes);
        log.info("用户上传附图嵌入：section={} type={} ← {}（{} 字节, {}）",
                sec.path("key").asText(""), type, att.getFileName(), bytes.length, mime);
        // 与附图 1~4 一致的居中段落；宽度交给导出侧按正文可用宽度等比缩放
        return "<p style=\"text-align:center\"><img src=\"data:" + mime + ";base64," + b64 + "\" /></p>";
    }

    /**
     * 判定图片 MIME。优先按扩展名，扩展名不认识时嗅探文件头。
     *
     * <p>返回 {@code null} 表示「这不是图片」——调用方据此区分
     * 「传错格式」与「图片读不出来」，两种情况的处置建议不同。
     */
    private static String guessImageMime(String fileName, byte[] head) {
        String name = fileName == null ? "" : fileName.toLowerCase();
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".gif")) return "image/gif";
        if (name.endsWith(".bmp")) return "image/bmp";
        if (name.endsWith(".webp")) return "image/webp";
        // 扩展名缺失或异常时按文件头兜底
        if (head != null && head.length >= 4) {
            if ((head[0] & 0xFF) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G') return "image/png";
            if ((head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8) return "image/jpeg";
            if (head[0] == 'G' && head[1] == 'I' && head[2] == 'F') return "image/gif";
            if (head[0] == 'B' && head[1] == 'M') return "image/bmp";
        }
        return null;
    }

    private String previewValue(AgentFieldExtractor.ExtractResult r) {
        if (!r.found || r.value == null) return "";
        if (r.value instanceof AgentFieldExtractor.TableValue) {
            AgentFieldExtractor.TableValue tv = (AgentFieldExtractor.TableValue) r.value;
            return "[表格 " + tv.rows.size() + " 行 × " + tv.headers.size() + " 列]";
        }
        if (r.value instanceof AgentFieldExtractor.ImageValue) {
            AgentFieldExtractor.ImageValue iv = (AgentFieldExtractor.ImageValue) r.value;
            return "[图片 " + fmt1(iv.widthCm) + "cm]";
        }
        String v = String.valueOf(r.value);
        return truncate(v.replaceAll("<[^>]+>", "").trim(), 120);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static String fmt1(double d) {
        if (Math.abs(d - Math.rint(d)) < 1e-9) return String.valueOf((long) Math.rint(d));
        return String.valueOf(Math.round(d * 10) / 10.0);
    }

    /** 取整（砂浓度、砂比这类工程值不保留小数） */
    private static String fmt0(double d) {
        return String.valueOf((long) Math.rint(d));
    }

    /** 两位小数（砂量、累积砂量） */
    private static String fmt2(double d) {
        if (Math.abs(d - Math.rint(d)) < 1e-9) return String.valueOf((long) Math.rint(d));
        return String.valueOf(Math.round(d * 100) / 100.0);
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
