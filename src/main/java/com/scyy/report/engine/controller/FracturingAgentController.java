package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.DocTemplate;
import com.scyy.report.engine.model.ExportWordRequest;
import com.scyy.report.engine.service.AgentFieldExtractor;
import com.scyy.report.engine.service.DocTemplateService;
import com.scyy.report.engine.service.FracturingAgentService;
import com.scyy.report.engine.service.FracturingDesignAgent;
import com.scyy.report.engine.service.SourceDocumentOutlineService;
import com.scyy.report.engine.service.WordExportService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 压裂设计文档生成智能体 接口。
 *
 * <p><b>与旧接口的区别</b>：旧链路需要用户先上传「带批注的模板」再生成；
 * 本控制器把模板结构与数据来源规则内置，用户<b>只上传地质设计文档</b>即可。
 *
 * <p>接口一览：
 * <ul>
 *   <li>{@code GET  /v1/agent/fracturing/info}     智能体元信息（名称/版本/字段规则/章节计划）</li>
 *   <li>{@code GET  /v1/agent/fracturing/health}   规格自检（缺失项列表）</li>
 *   <li>{@code POST /v1/agent/fracturing/outline}  解析源文档骨架（不生成）</li>
 *   <li>{@code POST /v1/agent/fracturing/extract}  只抽字段（不生成正文）</li>
 *   <li>{@code POST /v1/agent/fracturing/generate} 生成正文 HTML（编辑器用）</li>
 *   <li>{@code POST /v1/agent/fracturing/generate/stream} 同上，但用 SSE 逐条推真实进度</li>
 *   <li>{@code POST /v1/agent/fracturing/export}   直接导出 docx</li>
 * </ul>
 *
 * <p><b>中文参数约定</b>：{@code wellName} 走 query 而非 multipart 表单字段 ——
 * Tomcat 会按 ISO-8859-1 解码 multipart 文本字段，中文会乱码。
 */
@Slf4j
@RestController
@RequestMapping("/v1/agent/fracturing")
@Api(tags = "压裂设计生成智能体")
public class FracturingAgentController {

    @Autowired
    private FracturingAgentService agentService;

    @Autowired
    private FracturingDesignAgent designAgent;

    @Autowired
    private SourceDocumentOutlineService outlineService;

    @Autowired
    private AgentFieldExtractor fieldExtractor;

    @Autowired
    private WordExportService wordExportService;

    @Autowired
    private DocTemplateService docTemplateService;

    /**
     * 按射孔方式解析模板编码。
     *
     * <p>需求：智能生成压裂设计文档时，从文档中心（经 {@code COMM_DOC_TEMPLATE} 索引）
     * 按射孔方式取对应模板。取不到（未配置 / 老库无该列）时回退通用压裂模板，
     * 保证生成链路任何情况下都不中断。
     *
     * @param perforationMethod 射孔方式：全程固井 / 半程固井 / 滑套压裂，可空
     * @return 实际使用的模板编码
     */
    private String resolveTemplateCode(String perforationMethod) {
        String m = fixEncoded(perforationMethod);
        if (m == null || m.trim().isEmpty()) {
            return FracturingAgentService.TEMPLATE_CODE;
        }
        try {
            DocTemplate t = docTemplateService.getByPerforationMethod(m.trim());
            if (t != null && "1".equals(t.getStatus() == null ? "1" : t.getStatus())) {
                docTemplateService.increaseUseCount(t.getTemplateId());
                log.info("按射孔方式命中模板：method={}, templateCode={}, fileId={}",
                        m, t.getTemplateCode(), t.getFileId());
                return t.getTemplateCode();
            }
            log.warn("射孔方式 {} 未配置模板，回退 {}", m, FracturingAgentService.TEMPLATE_CODE);
        } catch (Exception e) {
            log.warn("按射孔方式取模板失败（回退默认）：{}", e.getMessage());
        }
        return FracturingAgentService.TEMPLATE_CODE;
    }

    /* ============================================================
     *  元信息
     * ============================================================ */

    @GetMapping("/info")
    @ApiOperation("智能体元信息：字段规则与章节生成计划")
    public ApiResponse<Map<String, Object>> info() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("agentCode", FracturingAgentService.AGENT_CODE);
        data.put("agentName", agentService.agentName());
        data.put("version", agentService.version());
        data.put("description", agentService.raw().path("description").asText(""));
        data.put("templateCode", FracturingAgentService.TEMPLATE_CODE);
        data.put("needTemplateUpload", false);
        data.put("sourceDocTypes", agentService.raw().get("sourceDocTypes"));

        List<Map<String, Object>> fields = agentService.fieldRules();
        List<Map<String, Object>> sections = agentService.sectionPlan();
        data.put("fieldCount", fields.size());
        data.put("sectionCount", sections.size());
        data.put("fields", fields);
        data.put("sections", sections);
        data.put("sectionTree", agentService.sectionTree());
        data.put("generationLegend", FracturingAgentService.generationLegend());
        data.put("warnings", agentService.validate());
        return ApiResponse.success(data);
    }

    /**
     * 提取逻辑说明（人读版）。
     *
     * <p>与 {@link #info()} 的区别：{@code /info} 给的是机器视角的规则原文
     * （{@code fracturing-agent-spec.json}，含 tableHints / strategy 等字段名），
     * 本接口给的是<b>中文可读的「这条数据从哪来、怎么定位、怎么处理」</b>，
     * 供前端「查看提取逻辑」弹窗直接渲染。
     *
     * <p>数据来源：{@code classpath:agent/fracturing-extract-logic.json}，
     * 由模板批注（21 条「模板提示词」）与章节小标题归纳而来。
     * 文件不存在时返回空分组而不是报错——前端按钮仍可打开，只是没有内容。
     */
    @GetMapping("/extract-logic")
    @ApiOperation("提取逻辑说明（中文可读版，按章节分组）")
    public ApiResponse<Map<String, Object>> extractLogic() {
        try {
            org.springframework.core.io.ClassPathResource res =
                    new org.springframework.core.io.ClassPathResource("agent/fracturing-extract-logic.json");
            if (!res.exists()) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("groups", java.util.Collections.emptyList());
                empty.put("warnings", java.util.Collections.singletonList(
                        "未找到 agent/fracturing-extract-logic.json"));
                return ApiResponse.success(empty);
            }
            try (InputStream in = res.getInputStream()) {
                String json = new String(readAll(in), StandardCharsets.UTF_8);
                Map<String, Object> data = com.alibaba.fastjson.JSON.parseObject(json, Map.class);
                if (data == null) data = new LinkedHashMap<>();
                return ApiResponse.success(data);
            }
        } catch (Exception e) {
            log.error("读取提取逻辑说明失败", e);
            return ApiResponse.error("读取提取逻辑说明失败: " + e.getMessage());
        }
    }

    @GetMapping("/health")
    @ApiOperation("规格自检")
    public ApiResponse<Map<String, Object>> health() {
        List<String> problems = agentService.validate();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", problems.isEmpty());
        data.put("agentCode", FracturingAgentService.AGENT_CODE);
        data.put("version", agentService.version());
        data.put("fieldCount", agentService.fields().size());
        data.put("sectionCount", agentService.sections().size());
        data.put("problems", problems);
        return ApiResponse.success(data);
    }

    /* ============================================================
     *  骨架 / 字段
     * ============================================================ */

    @PostMapping("/outline")
    @ApiOperation("解析源文档骨架（章节 + 表格 + 图片）")
    public ApiResponse<Map<String, Object>> outline(@RequestParam("file") MultipartFile file) {
        try (InputStream in = file.getInputStream()) {
            SourceDocumentOutlineService.Outline o = outlineService.parse(in, false);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("documentName", file.getOriginalFilename());
            data.put("blockCount", o.blocks.size());
            data.put("tableCount", o.tables().size());
            data.put("imageCount", o.images().size());
            List<Map<String, Object>> chapters = new java.util.ArrayList<>();
            for (SourceDocumentOutlineService.Chapter c : o.chapters) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("index", c.index);
                m.put("level", c.level);
                m.put("no", c.no);
                m.put("title", c.title);
                m.put("startBlock", c.startBlock);
                m.put("endBlock", c.endBlock);
                m.put("parent", c.parent);
                chapters.add(m);
            }
            data.put("chapters", chapters);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("解析文档骨架失败", e);
            return ApiResponse.error("解析文档骨架失败: " + e.getMessage());
        }
    }

    @PostMapping("/extract")
    @ApiOperation("只抽取字段（不生成正文）")
    public ApiResponse<Map<String, Object>> extract(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "wellName", required = false) String wellName) {
        try (InputStream in = file.getInputStream()) {
            SourceDocumentOutlineService.Outline o = outlineService.parse(in, false);
            String well = fixEncoded(wellName);
            if (well == null) well = "";
            AgentFieldExtractor.ExtractBundle bundle = fieldExtractor.extract(o, well, false);

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("wellName", well);
            data.put("blockCount", bundle.sourceBlocks);
            data.put("tableCount", bundle.sourceTables);
            data.put("imageCount", bundle.sourceImages);

            List<Map<String, Object>> rows = new java.util.ArrayList<>();
            int found = 0;
            for (AgentFieldExtractor.ExtractResult r : bundle.fields.values()) {
                if (r.found) found++;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("key", r.key);
                m.put("label", r.label);
                m.put("type", r.type);
                m.put("found", r.found);
                m.put("confidence", r.confidence);
                m.put("locate", r.locateDesc);
                m.put("rule", r.rule);
                if (r.value instanceof AgentFieldExtractor.TableValue) {
                    AgentFieldExtractor.TableValue tv = (AgentFieldExtractor.TableValue) r.value;
                    m.put("value", "[表格 " + tv.rows.size() + " 行]");
                } else if (r.value instanceof AgentFieldExtractor.ImageValue) {
                    m.put("value", "[图片]");
                } else {
                    m.put("value", r.value == null ? "" : String.valueOf(r.value));
                }
                rows.add(m);
            }
            data.put("foundCount", found);
            data.put("totalCount", bundle.fields.size());
            data.put("fields", rows);
            data.put("warnings", bundle.warnings);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("字段抽取失败", e);
            return ApiResponse.error("字段抽取失败: " + e.getMessage());
        }
    }

    /* ============================================================
     *  生成
     * ============================================================ */

    @PostMapping("/generate")
    @ApiOperation("生成正文 HTML（供编辑器展示，不含封面/目录）")
    public ApiResponse<Map<String, Object>> generate(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "wellName", required = false) String wellName,
            @RequestParam(value = "preTestVariant", required = false) String preTestVariant,
            @RequestParam(value = "wbWellId", required = false) String wbWellId,
            @RequestParam(value = "perforationMethod", required = false) String perforationMethod) {
        try (InputStream in = file.getInputStream()) {
            FracturingDesignAgent.AgentResult r = designAgent.generate(in, fixEncoded(wellName),
                    preTestVariant, wbWellId, fixEncoded(perforationMethod), null);
            return ApiResponse.success(toDataMap(r));
        } catch (Exception e) {
            log.error("智能体生成失败", e);
            return ApiResponse.error("智能体生成失败: " + e.getMessage());
        }
    }

    /**
     * 流式生成（SSE）。
     *
     * <p>与 {@link #generate} 产出完全一致，区别只是「过程中的每一步都推给前端」：
     * <ul>
     *   <li>{@code event: stage}   — 阶段状态：outline / extract / render 的 running|done</li>
     *   <li>{@code event: field}   — 每个字段抽完就推一条（含来源描述、命中与否）</li>
     *   <li>{@code event: section} — 每个章节节点渲染完就推一条（含字数、累计进度）</li>
     *   <li>{@code event: result}  — 最终完整结果（结构与 /generate 的 data 相同）</li>
     *   <li>{@code event: error}   — 失败</li>
     * </ul>
     *
     * <p><b>为什么不用普通 @RequestParam 中文</b>：wellName 仍走 query，
     * 与 /generate 一样由 {@code fixEncoded} 兜底二次编码。
     *
     * <p><b>超时</b>：5 分钟。生成一次约 6–8 s，留足 LLM 章节的余量。
     */
    @PostMapping(value = "/generate/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ApiOperation("流式生成正文 HTML（SSE：阶段 / 字段 / 章节逐条推送）")
    public ResponseBodyEmitter generateStream(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "wellName", required = false) String wellName,
            @RequestParam(value = "preTestVariant", required = false) String preTestVariant,
            @RequestParam(value = "wbWellId", required = false) String wbWellId,
            @RequestParam(value = "perforationMethod", required = false) String perforationMethod) {

        final ResponseBodyEmitter emitter = new ResponseBodyEmitter(300000L);
        final String well = fixEncoded(wellName);
        final String wbId = wbWellId == null ? null : wbWellId.trim();
        // 射孔方式（= 文档类型）：中文，同样要过 fixEncoded（qiankun 主应用会二次编码）
        final String porMethod = fixEncoded(perforationMethod);
        final String fname = file.getOriginalFilename();
        // MultipartFile 在请求线程结束后可能被容器清理，先把字节读进内存再交给后台线程
        final byte[] bytes;
        try (InputStream in = file.getInputStream()) {
            bytes = readAll(in);
        } catch (Exception e) {
            emitter.completeWithError(e);
            return emitter;
        }

        log.info("智能体流式生成开始: {}", fname);
        Thread t = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            try {
                sendEvent(emitter, "init", mapOf(
                        "fileName", fname,
                        "wellName", well == null ? "" : well,
                        "wbWellId", wbId == null ? "" : wbId,
                        "preTestVariant", preTestVariant == null ? "" : preTestVariant,
                        "perforationMethod", porMethod == null ? "" : porMethod,
                        "agentCode", FracturingAgentService.AGENT_CODE,
                        // 章节树一次给全：前端首帧就能把 41 个节点铺出来，
                        // 不必等渲染到某节点才知道它在树上什么位置
                        "sectionTree", agentService.sectionTree(),
                        "sectionCount", agentService.sections().size(),
                        "fieldCount", agentService.fields().size(),
                        "generationLegend", FracturingAgentService.generationLegend(),
                        "version", agentService.version()));

                FracturingDesignAgent.Progress progress = (event, payload) -> {
                    if (payload != null) payload.put("elapsedMs", System.currentTimeMillis() - t0);
                    sendEvent(emitter, event, payload);
                };

                FracturingDesignAgent.AgentResult r =
                        designAgent.generate(new java.io.ByteArrayInputStream(bytes), well,
                                preTestVariant, wbId, porMethod, progress);

                sendEvent(emitter, "result", toDataMap(r));
                emitter.complete();
                log.info("智能体流式生成完成: 井={}, 正文 {} 字, 耗时 {}ms",
                        r.wellName, r.bodyHtml == null ? 0 : r.bodyHtml.length(),
                        System.currentTimeMillis() - t0);
            // 捕获 Throwable：Error（如 NoClassDefFoundError）逃出去会让 emitter 永不 complete，
            // 前端就会永久卡在「生成中…」且没有任何报错
            } catch (Throwable e) {
                log.error("智能体流式生成失败", e);
                sendEvent(emitter, "error", mapOf("message",
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                try {
                    emitter.complete();
                } catch (Throwable ignore) {
                    // 连接已断，忽略
                }
            }
        }, "fracturing-agent-sse");
        t.setDaemon(true);
        t.start();
        return emitter;
    }

    /** 生成结果 → 前端可用的 Map（/generate 与 /generate/stream 共用同一份结构） */
    private Map<String, Object> toDataMap(FracturingDesignAgent.AgentResult r) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("agentCode", r.agentCode);
        data.put("agentName", r.agentName);
        data.put("version", r.version);
        data.put("wellName", r.wellName);
        data.put("wellGroup", r.wellGroup);
        data.put("targetLayer", r.targetLayer);
        data.put("docTitle", r.docTitle);
        data.put("preTestVariant", r.preTestVariant);
        // 射孔方式 = 文档类型（全程固井 / 半程固井 / 滑套压裂），前端用它区分三种文档
        data.put("perforationMethod", r.perforationMethod);
        data.put("templateLabel", r.templateLabel);
        data.put("bodyHtml", r.bodyHtml);
        data.put("bodyLength", r.bodyHtml == null ? 0 : r.bodyHtml.length());
        // 封面宝石花图标：随生成结果一起给前端，导出时回传即可（也可由后端从源文档兜底）
        data.put("coverIcon", r.coverIconBase64);
        data.put("coverIconContentType", r.coverIconContentType);
        data.put("coverIconWidthCm", r.coverIconWidthCm);
        data.put("coverIconHeightCm", r.coverIconHeightCm);
        data.put("fieldReport", r.fieldReport);
        data.put("sectionReport", r.sectionReport);
        data.put("warnings", r.warnings);
        data.put("sourceBlocks", r.sourceBlocks);
        data.put("sourceTables", r.sourceTables);
        data.put("sourceImages", r.sourceImages);
        data.put("filledFields", r.filledFields);
        data.put("costMs", r.costMs);
        return data;
    }

    /* ============================================================
     *  SSE 工具
     * ============================================================ */

    /** 发一条 SSE 事件；data 用 fastjson 序列化（项目里已在用） */
    private static void sendEvent(ResponseBodyEmitter emitter, String event, Map<String, Object> data) {
        try {
            String json = com.alibaba.fastjson.JSON.toJSONString(data);
            emitter.send("event: " + event + "\ndata: " + json + "\n\n", MediaType.TEXT_PLAIN);
        } catch (Exception e) {
            // 前端已断开 / 浏览器取消：不抛出去打断生成（生成结果仍会落库/返回）
            log.debug("SSE 发送失败（{}）: {}", event, e.getMessage());
        }
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    @PostMapping("/export")
    @ApiOperation("智能体直接导出 docx（按射孔方式从模板库取模板，无需上传模板）")
    public ResponseEntity<byte[]> export(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "wellName", required = false) String wellName,
            @RequestParam(value = "wbWellId", required = false) String wbWellId,
            @RequestParam(value = "perforationMethod", required = false) String perforationMethod,
            @RequestParam(value = "preTestVariant", required = false) String preTestVariant) {
        try (InputStream in = file.getInputStream()) {
            /*
             * wbWellId 必须透传。
             *
             * 「用户上传类附图」（附图5 施工管柱、附图6 井场布置）要走
             * COMM_WB_ATTACHMENT 按 wbWellId + ATTACHMENT_TYPE 取图。
             * 这里原来硬编码传 null，导致同一份源文档：
             *   - /generate（传了 wbWellId）→ 正文里附图 5/6 有图
             *   - /export  （没传）        → 导出的 docx 里附图 5/6 只有占位文字
             * 用户看到的就是「明明上传了，导出的文档里却没有」。
             */
            FracturingDesignAgent.AgentResult r = designAgent.generate(in, fixEncoded(wellName),
                    preTestVariant, wbWellId == null ? null : wbWellId.trim(),
                    fixEncoded(perforationMethod), null);

            String fileName = (r.wellName == null || r.wellName.isEmpty()
                    ? "压裂工程设计" : r.wellName + "井压裂工程设计") + ".docx";

            byte[] docx = wordExportService.exportHtmlToDocx(
                    r.bodyHtml, fileName, resolveTemplateCode(perforationMethod),
                    r.wellName, r.docTitle, null, null,
                    null, null, null, null, false);
            if (docx == null || docx.length == 0) {
                return ResponseEntity.internalServerError().build();
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
            headers.setContentDispositionFormData("attachment",
                    URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()));
            headers.setContentLength(docx.length);
            headers.add("X-Agent-Code", r.agentCode);
            headers.add("X-Agent-Version", r.version);
            return ResponseEntity.ok().headers(headers).body(docx);
        } catch (Exception e) {
            log.error("智能体导出失败", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 用智能体已生成的 HTML 导出（编辑器改完内容后点导出走这里，
     * 避免二次解析源文档）。
     */
    @PostMapping("/export-html")
    @ApiOperation("用已有正文 HTML 导出 docx（按射孔方式取模板）")
    public ResponseEntity<byte[]> exportHtml(@RequestBody ExportWordRequest request) {
        String html = request == null ? null : request.getHtml();
        // 编辑器回传的 JSON 里井号也可能带二次编码，统一兜底后再用于标题与文件名
        String wellName = request == null ? null : fixEncoded(request.getWellName());
        String docTitle = request == null ? null : request.getDocTitle();
        String fileName = request == null ? null : request.getFileName();
        if (fileName == null || fileName.trim().isEmpty()) {
            fileName = (wellName == null || wellName.isEmpty() ? "压裂工程设计" : wellName + "井压裂工程设计") + ".docx";
        }
        if (!fileName.toLowerCase().endsWith(".docx")) fileName = fileName + ".docx";

        try {
            // 封面图标兜底：前端没传时，用智能体从源文档抽出的宝石花图标。
            // 抽出来的图标可能有几十 KB，超过 Tomcat 表单字段上限，所以不放在编辑器的 HTML 里，
            // 而由后端自己重新解析一次源文档拿到（sourceFile 可选传）。
            String coverIcon = request == null ? null : request.getCoverIcon();
            String coverIconType = request == null ? null : request.getCoverIconContentType();
            Double coverW = request == null ? null : request.getCoverIconWidthCm();
            Double coverH = request == null ? null : request.getCoverIconHeightCm();
            if ((coverIcon == null || coverIcon.isEmpty())
                    && request != null && request.getSourceFile() != null
                    && !request.getSourceFile().isEmpty()) {
                try (InputStream in = request.getSourceFile().getInputStream()) {
                    FracturingDesignAgent.AgentResult ar = designAgent.generate(in, fixEncoded(wellName),
                            request.getPreTestVariant(), null);
                    if (ar.coverIconBase64 != null && !ar.coverIconBase64.isEmpty()) {
                        coverIcon = ar.coverIconBase64;
                        coverIconType = ar.coverIconContentType;
                        coverW = ar.coverIconWidthCm;
                        coverH = ar.coverIconHeightCm;
                        log.info("封面图标兜底：从源文档取到图标 {}cm×{}cm", coverW, coverH);
                    }
                } catch (Exception e) {
                    log.warn("封面图标兜底失败：{}", e.getMessage());
                }
            }
            byte[] docx = wordExportService.exportHtmlToDocx(
                    html, fileName, resolveTemplateCode(request == null ? null : request.getPerforationMethod()),
                    wellName, docTitle,
                    request == null ? null : request.getAnnotations(),
                    request == null ? null : request.getAnnotationAuthor(),
                    coverIcon, coverIconType, coverW, coverH,
                    false);
            if (docx == null || docx.length == 0) {
                return ResponseEntity.internalServerError().build();
            }
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
            headers.setContentDispositionFormData("attachment",
                    URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()));
            headers.setContentLength(docx.length);
            headers.add("X-Agent-Code", FracturingAgentService.AGENT_CODE);
            return ResponseEntity.ok().headers(headers).body(docx);
        } catch (Exception e) {
            log.error("导出失败", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /* ============================================================
     *  参数兜底
     * ============================================================ */

    /**
     * 修正「被二次编码」的中文参数。
     *
     * <p>浏览器 / axios 发的 query 里中文已由前端 {@code encodeURIComponent} 处理，
     * Spring 会解码一次；但用 curl {@code -F "wellName=%E9%83%91..."}、
     * 或某些代理（qiankun 主应用转发）会再编码一次，落到 Controller 里就成了
     * 字面量 {@code %E9%83%9158-5B-3%E5%B9%B31}，直接写进封面标题。
     *
     * <p>判定与修复：含 {@code %}且紧跟两位十六进制} 视为未解码，按 UTF-8 解一次；
     * 解完仍是原样（非法转义）就放弃，保持原文不动。
     */
    private static String fixEncoded(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.indexOf('%') < 0 || !s.matches(".*%[0-9A-Fa-f]{2}.*")) return s;
        try {
            String d = java.net.URLDecoder.decode(s, StandardCharsets.UTF_8.name());
            // 解码后仍含 %E? 说明只是普通百分号（如「浓度 5%」），不当作编码串
            return d.equals(s) ? s : d;
        } catch (Exception e) {
            return s;
        }
    }
}
