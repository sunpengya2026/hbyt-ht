package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.perforation.OptimizedCluster;
import com.scyy.report.engine.model.perforation.PerforationOptimizeResult;
import com.scyy.report.engine.service.PerforationAgentSpec;
import com.scyy.report.engine.service.PerforationDesignAgent;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 射孔方案智能生成 Agent 控制器。
 *
 * <p>接口一览：
 * <ul>
 *   <li>{@code GET  /v1/agent/perforation/health}   规格自检</li>
 *   <li>{@code GET  /v1/agent/perforation/info}     智能体元信息</li>
 *   <li>{@code GET  /v1/agent/perforation/templates} 射孔方式模板列表</li>
 *   <li>{@code POST /v1/agent/perforation/upload-source}  上传地质设计文档</li>
 *   <li>{@code POST /v1/agent/perforation/upload-curves}  上传辅助曲线文件</li>
 *   <li>{@code POST /v1/agent/perforation/generate}       一次性生成</li>
 *   <li>{@code POST /v1/agent/perforation/generate/stream} SSE 流式生成</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/v1/agent/perforation")
@Api(tags = "射孔方案智能生成Agent")
public class PerforationAgentController {

    @Autowired
    private PerforationAgentSpec agentSpec;

    @Autowired
    private PerforationDesignAgent designAgent;

    @Autowired
    private com.scyy.report.engine.service.WorkbenchAttachmentService attachmentService;

    /* ============================================================
     *  曲线补取（回填旧版本时用）
     * ============================================================ */

    /**
     * 按井号解析辅助曲线，只返回曲线数据、不生成方案表。
     *
     * <p>解决的问题：结构化表只存数值列，不含曲线；用户第二次进页面时
     * 两张表能从库里回填，但「煤岩破碎指数图」需要 MSE/全烃 等几千个采样点
     * 才能画，这些点不适合入库 —— 于是前端在图 tab 发现 curves 为空时，
     * 调本接口回头把附件重新解析一遍。
     *
     * <p>附件类型与工作台模块卡片一致：MSE / CASING_COLLAR / TOTAL_HC / GAMMA。
     */
    @GetMapping("/curves")
    @ApiOperation("按井号重新解析辅助曲线（不生成方案表）")
    public ApiResponse<Map<String, Object>> curves(
            @RequestParam("wbWellId") String wbWellId) {
        try {
            List<com.scyy.report.engine.model.WorkbenchAttachment> list =
                    attachmentService.listByWell(wbWellId);
            MultipartFile[] slots = new MultipartFile[4];
            String[] types = {"MSE", "CASING_COLLAR", "TOTAL_HC", "GAMMA"};
            for (int i = 0; i < 4; i++) {
                com.scyy.report.engine.model.WorkbenchAttachment hit = null;
                for (com.scyy.report.engine.model.WorkbenchAttachment a : list) {
                    if (a.getAttachmentType() == null) continue;
                    if (!types[i].equalsIgnoreCase(a.getAttachmentType().trim())) continue;
                    // 同类型可能多次上传，取最新一份
                    if (hit == null || String.valueOf(a.getUploadTime()).compareTo(String.valueOf(hit.getUploadTime())) > 0) {
                        hit = a;
                    }
                }
                if (hit == null) continue;
                byte[] bytes = attachmentService.download(hit.getAttachmentId());
                if (bytes == null || bytes.length == 0) continue;
                slots[i] = new ByteArrayMultipartFile(hit.getFileName(), "application/octet-stream", bytes);
            }

            List<String> warnings = new ArrayList<>();
            com.scyy.report.engine.model.perforation.ClusterCurveData d =
                    designAgent.parseCurvesOnly(slots, warnings);

            Map<String, Object> curves = new LinkedHashMap<>();
            curves.put("mseCurve", d.getMseCurve());
            curves.put("gammaCurve", d.getGammaCurve());
            curves.put("totalHydrocarbon", d.getTotalHydrocarbon());
            curves.put("acCurve", d.getAcCurve());
            curves.put("pressureMseCurve", d.getPressureMseCurve());
            curves.put("stressCurve", d.getStressCurve());
            curves.put("ropCurve", d.getRopCurve());
            curves.put("wobCurve", d.getWobCurve());
            curves.put("rpmCurve", d.getRpmCurve());
            curves.put("inclinationCurve", d.getInclinationCurve());
            curves.put("casingCollarDepths", d.getCasingCollarDepths());

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("curves", curves);
            data.put("warnings", warnings);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("补取曲线失败 wbWellId={}", wbWellId, e);
            return ApiResponse.error("补取曲线失败: " + e.getMessage());
        }
    }

    /* ============================================================
     *  元信息
     * ============================================================ */

    @GetMapping("/health")
    @ApiOperation("规格自检")
    public ApiResponse<Map<String, Object>> health() {
        List<String> problems = agentSpec.validate();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", problems.isEmpty());
        data.put("agentCode", PerforationAgentSpec.AGENT_CODE);
        data.put("agentName", agentSpec.agentName());
        data.put("version", agentSpec.version());
        data.put("problems", problems);
        return ApiResponse.success(data);
    }

    @GetMapping("/info")
    @ApiOperation("智能体元信息：名称、版本、输入参数说明")
    public ApiResponse<Map<String, Object>> info() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("agentCode", PerforationAgentSpec.AGENT_CODE);
        data.put("agentName", agentSpec.agentName());
        data.put("version", agentSpec.version());
        data.put("description", agentSpec.description());
        data.put("inputs", agentSpec.inputs());
        data.put("params", agentSpec.params());
        data.put("outputs", agentSpec.outputs());
        data.put("templates", agentSpec.templateNames());
        return ApiResponse.success(data);
    }

    @GetMapping("/templates")
    @ApiOperation("射孔方式模板列表")
    public ApiResponse<List<Map<String, Object>>> templates() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String name : agentSpec.templateNames()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.putAll(agentSpec.templateRules(name));
            list.add(item);
        }
        return ApiResponse.success(list);
    }

    /* ============================================================
     *  文件上传（临时存储，返回 ID 供后续调用）
     * ============================================================ */

    /**
     * 上传地质设计文档，临时存储，返回 sourceDocId。
     *
     * <p>当前为简化实现：直接返回文件名 hash，实际生产环境应写入临时存储。
     */
    @PostMapping("/upload-source")
    @ApiOperation("上传地质设计文档")
    public ApiResponse<Map<String, Object>> uploadSource(@RequestParam("file") MultipartFile file) {
        try {
            if (file.isEmpty()) {
                return ApiResponse.error("文件为空");
            }
            String docId = "source_" + System.currentTimeMillis();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("sourceDocId", docId);
            data.put("fileName", file.getOriginalFilename());
            data.put("size", file.getSize());
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("上传地质设计文档失败", e);
            return ApiResponse.error("上传失败: " + e.getMessage());
        }
    }

    /**
     * 上传多个辅助曲线文件，返回 curveFileIds 数组。
     */
    @PostMapping("/upload-curves")
    @ApiOperation("上传辅助曲线文件")
    public ApiResponse<Map<String, Object>> uploadCurves(@RequestParam("files") MultipartFile[] files) {
        try {
            if (files == null || files.length == 0) {
                return ApiResponse.error("文件为空");
            }
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < files.length; i++) {
                ids.add("curve_" + i + "_" + System.currentTimeMillis());
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("curveFileIds", ids);
            data.put("count", files.length);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("上传辅助曲线文件失败", e);
            return ApiResponse.error("上传失败: " + e.getMessage());
        }
    }

    /* ============================================================
     *  生成
     * ============================================================ */

    @PostMapping("/generate")
    @ApiOperation("一次性生成射孔方案")
    public ApiResponse<PerforationOptimizeResult> generate(
            @RequestParam(value = "sourceDoc", required = false) MultipartFile sourceDoc,
            @RequestParam(value = "mseFile", required = false) MultipartFile mseFile,
            @RequestParam(value = "casingCollarFile", required = false) MultipartFile casingCollarFile,
            @RequestParam(value = "totalHydrocarbonFile", required = false) MultipartFile totalHydrocarbonFile,
            @RequestParam(value = "gammaFile", required = false) MultipartFile gammaFile,
            @RequestParam(value = "perforationMethod", defaultValue = "全程固井") String perforationMethod,
            @RequestParam(value = "avoidDistance", defaultValue = "2.0") Double avoidDistance,
            @RequestParam(value = "mseThreshold", defaultValue = "10") Double mseThreshold,
            @RequestParam(value = "maxShift", defaultValue = "5") Double maxShift,
            @RequestParam(value = "wellName", required = false) String wellName) {

        MultipartFile[] curveFiles = {mseFile, casingCollarFile, totalHydrocarbonFile, gammaFile};
        try {
            PerforationOptimizeResult result = designAgent.generate(
                    sourceDoc, curveFiles, perforationMethod,
                    avoidDistance, mseThreshold, maxShift, null, wellName);
            return ApiResponse.success(result);
        } catch (Exception e) {
            log.error("射孔方案生成失败", e);
            return ApiResponse.error("射孔方案生成失败: " + e.getMessage());
        }
    }

    /**
     * 流式生成（SSE）。
     *
     * <p>事件类型：
     * <ul>
     *   <li>{@code event: curve}  — 曲线解析 / 计算进度</li>
     *   <li>{@code event: result} — 最终完整结果</li>
     *   <li>{@code event: error}  — 失败</li>
     * </ul>
     */
    @PostMapping(value = "/generate/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ApiOperation("流式生成射孔方案（SSE）")
    public ResponseBodyEmitter generateStream(
            @RequestParam(value = "sourceDoc", required = false) MultipartFile sourceDoc,
            @RequestParam(value = "mseFile", required = false) MultipartFile mseFile,
            @RequestParam(value = "casingCollarFile", required = false) MultipartFile casingCollarFile,
            @RequestParam(value = "totalHydrocarbonFile", required = false) MultipartFile totalHydrocarbonFile,
            @RequestParam(value = "gammaFile", required = false) MultipartFile gammaFile,
            @RequestParam(value = "perforationMethod", defaultValue = "全程固井") String perforationMethod,
            @RequestParam(value = "avoidDistance", defaultValue = "2.0") Double avoidDistance,
            @RequestParam(value = "mseThreshold", defaultValue = "10") Double mseThreshold,
            @RequestParam(value = "maxShift", defaultValue = "5") Double maxShift,
            @RequestParam(value = "wellName", required = false) String wellName) {

        final ResponseBodyEmitter emitter = new ResponseBodyEmitter(300000L);
        final String method = perforationMethod;
        final MultipartFile[] curveFiles = {mseFile, casingCollarFile, totalHydrocarbonFile, gammaFile};

        // 预读文件到内存（避免后台线程中 MultipartFile 被清理）
        // sourceDoc 为可选：无上传时用空数组兜底，Agent 内部会自动用模拟数据生成示例
        final byte[] sourceBytes;
        if (sourceDoc == null || sourceDoc.isEmpty()) {
            sourceBytes = new byte[0];
        } else {
            try (InputStream in = sourceDoc.getInputStream()) {
                sourceBytes = readAll(in);
            } catch (Exception e) {
                emitter.completeWithError(e);
                return emitter;
            }
        }
        final byte[][] curveBytes = new byte[4][];
        for (int i = 0; i < curveFiles.length; i++) {
            if (curveFiles[i] != null && !curveFiles[i].isEmpty()) {
                try (InputStream in = curveFiles[i].getInputStream()) {
                    curveBytes[i] = readAll(in);
                } catch (Exception e) {
                    curveBytes[i] = null;
                }
            }
        }

        log.info("射孔方案流式生成开始: method={}", method);
        Thread t = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            try {
                sendEvent(emitter, "init", mapOf(
                        "agentCode", PerforationAgentSpec.AGENT_CODE,
                        "agentName", agentSpec.agentName(),
                        "version", agentSpec.version(),
                        "perforationMethod", method));

                // 进度回调：前端按 desc 显示「正在解析 MSE…」之类的文案
                PerforationDesignAgent.ProgressCallback progress = (event, payload) -> {
                    if (payload != null) payload.put("elapsedMs", System.currentTimeMillis() - t0);
                    sendEvent(emitter, event, payload);
                };

                // 把字节数组转回 MultipartFile 的简化包装（sourceDoc 为 null 时用空包装）
                MultipartFile sourceWrapper = new ByteArrayMultipartFile(
                        sourceDoc != null ? sourceDoc.getOriginalFilename() : "no-source",
                        sourceDoc != null ? sourceDoc.getContentType() : "application/octet-stream",
                        sourceBytes);
                MultipartFile[] curveWrappers = new MultipartFile[4];
                for (int i = 0; i < 4; i++) {
                    if (curveBytes[i] != null) {
                        curveWrappers[i] = new ByteArrayMultipartFile(curveFiles[i].getOriginalFilename(),
                                curveFiles[i].getContentType(), curveBytes[i]);
                    }
                }

                PerforationOptimizeResult result = designAgent.generate(
                        sourceWrapper, curveWrappers, method,
                        avoidDistance, mseThreshold, maxShift, progress, wellName);

                // 把簇列表按段号分组，转为前端期望的 segments 格式
                List<Map<String, Object>> segments = buildSegments(result.getClusters());
                Map<String, Object> resultData = new LinkedHashMap<>();
                resultData.put("segments", segments);
                resultData.put("adjustSummary", result.getAdjustSummary());
                resultData.put("packerSummary", result.getPackerSummary());
                resultData.put("warnings", result.getWarnings());

                // 两张表一起下发，前端生成完即可显示「分段射孔方案计算 + 煤岩破碎指数」
                // 与 /tables/save 的请求体字段完全对齐，保存时直接原样回传即可
                resultData.put("segPlan", buildSegPlanTable(segments));
                /*
                 * crushIdx 的「簇（段）间距」是簇级值，源头是 buildSegments 算出的
                 * clusterSpacingList（那里才有跨段滚动的「上一簇顶深」）。
                 * 这里按 (段号 → 列表) 建个索引传过去，避免 crushIdx 另算一遍
                 * 而出现「两张表同一个值不一样」。
                 */
                resultData.put("crushIdx",
                        buildCrushIdxTable(result.getClusters(), method, spacingIndex(segments), agentSpec));
                // 曲线数据供前端图渲染
                if (result.getCurves() != null) {
                    Map<String, Object> curves = new LinkedHashMap<>();
                    curves.put("mseCurve", result.getCurves().getMseCurve());
                    curves.put("gammaCurve", result.getCurves().getGammaCurve());
                    curves.put("acCurve", result.getCurves().getAcCurve());
                    curves.put("casingCollarDepths", result.getCurves().getCasingCollarDepths());
                    // 钻井参数曲线：与 MSE 同源于「机械比能数据表」的其他列。
                    // 前端「（3）煤岩破碎指数图」的 6 道曲线靠这几个键取值。
                    curves.put("pressureMseCurve", result.getCurves().getPressureMseCurve());
                    curves.put("stressCurve", result.getCurves().getStressCurve());
                    curves.put("ropCurve", result.getCurves().getRopCurve());
                    curves.put("wobCurve", result.getCurves().getWobCurve());
                    curves.put("rpmCurve", result.getCurves().getRpmCurve());
                    curves.put("inclinationCurve", result.getCurves().getInclinationCurve());
                    curves.put("totalHydrocarbon", result.getCurves().getTotalHydrocarbon());
                    resultData.put("curves", curves);
                }
                sendEvent(emitter, "result", resultData);
                emitter.complete();
                log.info("射孔方案流式生成完成: 簇={}, 耗时={}ms",
                        result.getClusters() != null ? result.getClusters().size() : 0,
                        System.currentTimeMillis() - t0);
            // ⚠️ 必须捕获 Throwable 而不是 Exception：
            // 依赖缺失（NoClassDefFoundError）、栈溢出（StackOverflowError）等 Error
            // 一旦逃出本线程，emitter 永远不会 complete，前端就永久卡在「生成中…」，
            // 连错误提示都没有。实测踩过：poi 3.16 配 poi-scratchpad 3.17 解析 .doc 时
            // NoClassDefFoundError: FileMagic，页面转圈到天荒地老。
            } catch (Throwable e) {
                log.error("射孔方案流式生成失败", e);
                sendEvent(emitter, "error", mapOf("message",
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                try {
                    emitter.complete();
                } catch (Throwable ignore) {
                }
            }
        }, "perforation-agent-sse");
        t.setDaemon(true);
        t.start();
        return emitter;
    }

    /* ============================================================
     *  SSE 工具
     * ============================================================ */

    private static void sendEvent(ResponseBodyEmitter emitter, String event, Map<String, Object> data) {
        try {
            String json = com.alibaba.fastjson.JSON.toJSONString(data);
            emitter.send("event: " + event + "\ndata: " + json + "\n\n", MediaType.TEXT_PLAIN);
        } catch (Exception e) {
            log.debug("SSE 发送失败（{}）: {}", event, e.getMessage());
        }
    }

    /**
     * 将簇列表按段号分组，转换为前端期望的段级 segments 格式。
     *
     * <p>字段：段号 / 起始深度 / 结束深度 / 射孔长度（= Σ 各簇厚度）/ 簇数 / 簇间距 /
     * 段间距 / 套管接箍 / 调整原因 / 备注。
     * 注意「射孔长度」是<b>段级纯射孔厚度</b>，不等于「结束深度 − 起始深度」。
     */
    private static List<Map<String, Object>> buildSegments(List<OptimizedCluster> clusters) {
        List<Map<String, Object>> segments = new ArrayList<>();
        if (clusters == null || clusters.isEmpty()) return segments;

        // 按段号分组
        Map<Integer, List<OptimizedCluster>> byStage = new LinkedHashMap<>();
        for (OptimizedCluster c : clusters) {
            byStage.computeIfAbsent(c.getStageNo(), k -> new ArrayList<>()).add(c);
        }
        /*
         * ① 段序 + 段内簇序：整表按顶深<b>严格递减</b>（2026-11-16 第三次修订）。
         *
         * 业务原话：「顶深-底深为从大到小排列」。
         * 用户第三次确认（关键）：这里的「从大到小」是<b>整表每一行</b>都递减，
         * 不只是段间递减 —— <b>段内也要深簇在前、浅簇在后</b>。
         *
         * 🔴 与第二次修订的差别（务必对齐，别再改回去）：
         *   第 2 版：段间降序，段内按簇号「浅 → 深」→ 每个多簇段内都会出现
         *          一次顶深小回弹（例：2103 → 2126 → 2023 → 2048…），
         *          整表顶深<b>不是</b>单调递减。用户看表时认为「没排对」。
         *   第 3 版：段内也改成「深 → 浅」→ 段 1 变 2126 → 2103，
         *          整表 18 行顶深一路递减，符合「从大到小」的字面要求。
         *
         * 连带影响（都已同步改）：
         *   - 段顶（topMD）不再是「第 1 簇顶深」，而是<b>本段 min(顶深)</b>；
         *     段底（bottomMD）仍是 max(簇底深)。改成由 min/max 求，
         *     不再依赖列表顺序 —— 否则段内翻转后 startDepth/endDepth 会颠倒。
         *   - 簇间距的「上一簇」变成<b>相邻更深</b>的那个簇。间距物理含义是
         *     「两簇之间的空白」，用 |A顶 − B底| 表达；段内翻转后仍取绝对值，
         *     数值不变（见下方 rolling 循环）。
         *   - buildCrushIdxTable 的段内排序键从「簇号升序」改成「顶深降序」，
         *     与这里保持同源。
         *
         * 分段列仍保留<b>原段号</b>（用户第二次确认：不重编）。
         */
        for (List<OptimizedCluster> list : byStage.values()) {
            /*
             * 段内按顶深<b>降序</b>（深 → 浅）。
             *
             * 注意：簇号（clusterNo）随后按这个顺序编成全表连续 1..N，
             * 因此「簇号小的 = 更深的」，与第 2 版方向相反。这是刻意的
             * —— 用户要的是「顶深从大到小」，行序优先于簇号方向。
             */
            list.sort(Comparator.comparingDouble(OptimizedCluster::getOptimizedMD).reversed());
        }
        List<Map.Entry<Integer, List<OptimizedCluster>>> orderedStages = new ArrayList<>(byStage.entrySet());
        /*
         * 段间排序：按「段顶深」降序（深 → 浅）。
         *
         * ⚠️ 段顶深必须用 min(顶深) 求，不能取 list.get(0)：
         *   第 3 版起段内已按「深 → 浅」排，get(0) 是<b>最深</b>簇，
         *   不是段顶。若还取 get(0)，段序会被按「段底」排，
         *   段 1（2103~2127）的 key 变成 2126，与其他段的相对顺序可能错乱。
         */
        orderedStages.sort((a, b) -> {
            double topA = stageTopOf(a.getValue());
            double topB = stageTopOf(b.getValue());
            int cmp = Double.compare(topB, topA);          // 降序：深 → 浅
            return cmp != 0 ? cmp : Integer.compare(a.getKey(), b.getKey());   // 同深时按段号稳定
        });
        /*
         * ② 簇号：全表连续 1..N（2026-11-16 业务口径）。
         *
         * 业务原话：「分段射孔方案的分簇值是从 1 开始向后排，连续的数字」。
         *
         * 🔴 从「段内每段 1..N 重置」改为「跨段连续」，必须同步改的地方：
         *   - 段内下标不能再写 clusterNo - 1（见 spacingOf 的新实现）：
         *     段 2 的首簇在全表是第 3 簇，减 1 得 2 → 越界返回 null →
         *     「簇（段）间距」整列静默变「/」。
         *   - 本方法内取「段内第 i 簇」一律用 c.getClusterNo() - c.getClusterNoBase()，
         *     clusterNoBase 已在本段首簇处记好（下面 setClusterNoBase 处）。
         *   - 排序键 (stageNo, clusterNo) 在 buildCrushIdxTable 里必须换成
         *     先按段顶深降序再按簇号，否则段号不再是行序依据。
         *   - PackerPositionCalculator 里「多簇段第 1 簇拿更深接箍」的奇偶判断，
         *     也必须换成段内序号（原来直接用 clusterNo % 2，跨段连续后某段簇数为
         *     奇数时会错位）。
         */
        int seqClusterNo = 0;
        for (Map.Entry<Integer, List<OptimizedCluster>> entry : orderedStages) {
            int base = seqClusterNo + 1;      // 本段首簇的全表簇号
            for (OptimizedCluster c : entry.getValue()) {
                c.setClusterNo(++seqClusterNo);
                c.setClusterNoBase(base);     // spacingOf 用它换算段内下标
            }
        }

        int idx = 0;
        double prevEndDepth = 0;
        /*
         * 上一簇的顶深 / 底深（跨段滚动），用于「簇（段）间距」。
         * null 表示还没有上一簇 → 全表第 1 行填「/」。
         *
         * ⚠️ 顶深和底深都要带：间距 = min(两簇顶) − max(两簇底)，
         *   只带顶深在过去（段内浅→深）恰好够用，段内翻转后单看顶深
         *   无法判断「两簇在深度轴上是否重叠」，必须两个边界都拿到。
         */
        Double prevClusterTopMD = null;
        Double prevClusterBottomMD = null;
        for (Map.Entry<Integer, List<OptimizedCluster>> entry : orderedStages) {
            List<OptimizedCluster> segClusters = entry.getValue();
            if (segClusters.isEmpty()) continue;
            idx++;

            // 段顶 = **全段最浅**簇的顶深（数值最小）。
            // 第 3 版起段内按「深 → 浅」排，第 1 个元素是最深簇，不能再取 get(0)。
            // 用 min 求，与列表方向解耦 —— 将来顺序再变也不会颠倒。
            double topMD = Double.POSITIVE_INFINITY;
            for (OptimizedCluster c : segClusters) {
                if (c.getOptimizedMD() < topMD) topMD = c.getOptimizedMD();
            }
            if (topMD == Double.POSITIVE_INFINITY) topMD = 0;
            // 段底 = **全段最深**的那个簇底深（数值最大）。
            // 不能只取 get(size-1).getClusterBottomMD()：厚度异常（0 或负数）时
            // 该值可能小于前面某簇的底，取 max 才恒成立。
            double bottomMD = Double.NEGATIVE_INFINITY;
            for (OptimizedCluster c : segClusters) {
                double b = c.getClusterBottomMD() > 0
                        ? c.getClusterBottomMD()
                        : c.getOptimizedMD() + c.getThickness();
                if (b > bottomMD) bottomMD = b;
            }
            if (bottomMD < topMD) bottomMD = topMD;   // 兜底：段底永不浅于段顶

            /*
             * 段级「厚度（m）」= Σ 本段各簇厚度（纯射孔厚度，不含簇间空白）。
             *
             * 口径（2026-11-15 二次修订，业务最新原话）：
             *   「厚度：当前段如果只有1簇 → 该簇厚 2；如果是2簇 → 每簇厚 1」
             *   即段级厚度 = 1×2 + ... 单簇段 2、两簇段 2、一般恒等于 2。
             *
             * 这个值直接落库 PERF_LENGTH，前端 collapseSegPlanByStage() 必须同口径。
             * 前端表 1 是「一簇一行」，该列显示的是<b>簇级</b>厚度（1 或 2），
             * 由 crushIdx[].thickness 逐行给出；这里给的是段级合计。
             *
             * ⚠️ 曾经按「max顶深 − min底深」（射孔井段跨度）实现 —— 业务随后明确
             *   跨度不是厚度，段 1 跨 192m 但射开的只有 2m。跨度那个量已改名为
             *   「簇（段）间距」的派生用途，见下方 clusterSpacing。
             */
            double perforationLength = 0;
            // 单簇段厚 2、多簇段每簇 1（与 ClusterStructureGenerator.thicknessOfStage 同口径）
            double clusterThickness = segClusters.size() <= 1 ? 2.0 : 1.0;
            for (OptimizedCluster c : segClusters) {
                double th = c.getThickness();
                if (th <= 0) th = clusterThickness;
                perforationLength += th;
            }
            if (perforationLength < 0) perforationLength = 0;   // 兜底

            /*
             * 簇（段）间距（m）= <b>上一簇的顶深 − 本簇的底深</b>（逐簇，不是逐段）。
             *
             * 口径（2026-11-15 第三次修订，业务最新原话）：
             *   「簇（段）间距（m）：第一段第1簇 填写 /，后面的等于上一簇的顶深 − 本簇的底深」
             *
             * 🔴 与前两版的差别（这是第三次改，务必对齐）：
             *   第 1 版：相邻簇顶深差均值（段级一个值）
             *   第 2 版：|上一段顶深 − 本段底深|（段级一个值，同段各簇相同）
             *   第 3 版：<b>|上一簇顶深 − 本簇底深|</b> —— 按「一簇一行」逐行滚动，
             *           段内第 2 簇也参与计算，不再同段同值。
             *
             * 例（段 1 两簇，源表从深到浅）：
             *   簇1 顶 3011 底 3012 → 全表第 1 行，填「/」
             *   簇2 顶 2820 底 2821 → |簇1顶 3011 − 簇2底 2821| = 190
             *
             * ⚠️ 遍历方向是源表原始顺序（通常深 → 浅），字面相减会是负数，
             *   这里取绝对值，与工程上「间距为正」的惯例一致。
             */
            Double clusterSpacing;

            /*
             * 逐簇的「簇（段）间距」—— 业务要求逐行填，所以这里必须一簇一个值。
             *
             * 口径（2026-11-15 第三次修订，2026-11-16 段内翻转后语义不变）：
             *   「第一段第1簇 填写 /，后面的等于上一簇的顶深 − 本簇的底深」
             *
             * 🔴 段内翻转后「上一簇」的含义（重要，别再踩）：
             *   第 1~2 版段内是「浅 → 深」，第 1 个元素最浅，「上一簇」= 前一个
             *   元素（更<b>浅</b>）。第 3 版段内翻成「深 → 浅」后，前一个元素变
             *   更<b>深</b>，「上一簇」的字面含义被翻掉了。
             *
             *   但物理量本身没变：间距 = 相邻两簇之间的<b>空白长度</b>，
             *   即 |一簇顶深 − 另一簇底深|。所以这里不再用「前一个元素」，
             *   而是显式取两者中的 min(顶) 与 max(底)，与列表方向完全解耦：
             *
             *       spacing = min(簇A顶, 簇B顶) − max(簇A底, 簇B底)   （取绝对值）
             *
             *   这样做的好处：段内无论升序降序，算出来的值<b>完全一致</b>，
             *   不会因为再调一次排序方向就让整列数字跳动（这是第 1 版踩过的坑）。
             *
             * 全表第 1 行（最深的第 1 簇）→ null → 前端/导出渲染「/」。
             */
            List<Object> clusterSpacingList = new ArrayList<>();
            // 上一簇（相邻、更深方向）的「顶深/底深」，跨段延续
            Double rollingPrevTop = prevClusterTopMD;   // 上一簇的顶深
            Double rollingPrevBottom = prevClusterBottomMD;   // 上一簇的底深
            for (OptimizedCluster c : segClusters) {
                Double v;
                double thisTop = c.getOptimizedMD();
                double thisBottom = c.getClusterBottomMD() > 0
                        ? c.getClusterBottomMD()
                        : c.getOptimizedMD() + c.getThickness();
                if (rollingPrevTop == null || rollingPrevBottom == null) {
                    v = null;   // 全表第 1 簇
                } else {
                    double upper = Math.min(rollingPrevTop, thisTop);
                    double lower = Math.max(rollingPrevBottom, thisBottom);
                    v = Math.round(Math.abs(upper - lower) * 10) / 10.0;
                }
                clusterSpacingList.add(v);
                rollingPrevTop = thisTop;
                rollingPrevBottom = thisBottom;
            }

            // 段级字段沿用「本段第 1 簇」的间距（落库 SEG_PLAN 只有一个字段，
            // 与表 1 首行显示保持一致，避免「页面 190 / 库里另一个数」）
            clusterSpacing = clusterSpacingList.isEmpty()
                    ? null
                    : (Double) clusterSpacingList.get(0);

            /*
             * 本段「最后一行」那个簇的顶深/底深，供下一段首行算「上一簇」。
             *
             * 第 3 版段内已按「深 → 浅」排，所以本段最后一个元素就是本段
             * <b>最浅</b>的簇，也正是整表行序里下一段首行的「上一行」。
             * 这里必须用列表末元素（而不是 min/max），因为它代表的是
             * 「行序上相邻」的那一簇，而不只是几何上最深/最浅的那一簇。
             */
            OptimizedCluster lastInRowOrder = segClusters.get(segClusters.size() - 1);
            prevClusterTopMD = lastInRowOrder.getOptimizedMD();
            prevClusterBottomMD = lastInRowOrder.getClusterBottomMD() > 0
                    ? lastInRowOrder.getClusterBottomMD()
                    : lastInRowOrder.getOptimizedMD() + lastInRowOrder.getThickness();

            /*
             * 段间距 = 本段顶深与上一段底深的实际距离。
             *
             * ⚠️ 段是按压裂点表原始顺序（通常深 → 浅）遍历的：
             * 处理第 2 段时 prevEndDepth 是**更深**那一段的底，
             * 所以 (topMD - prevEndDepth) 必为负，取绝对值即两段间的空白段长。
             *
             * ⚠️ 与「簇（段）间距」区分（2026-11-15 第三次修订后两者口径已分家）：
             *   簇（段）间距 = |上一簇顶深 − 本簇底深|（**簇级**，表 1 那一列用的）
             *   段间距     = |本段顶深 − 上一段底深|（**段级**，旧口径，字段保留兼容）
             * 前者逐簇滚动、段内各簇不同；后者一段一个值。数值一般不等。
             */
            double stageSpacing = prevEndDepth > 0 ? (topMD - prevEndDepth) : 0;
            if (stageSpacing < 0) stageSpacing = -stageSpacing;
            prevEndDepth = bottomMD;

            // 调整标记（整段有一簇调整即为该段调整）
            boolean mseAdjusted = segClusters.stream().anyMatch(OptimizedCluster::isMseAdjusted);
            boolean packerAdjusted = segClusters.stream().anyMatch(OptimizedCluster::isPackerAdjusted);

            // 备注：汇总所有簇的调整原因
            String remark = segClusters.stream()
                    .map(OptimizedCluster::getAdjustReason)
                    .filter(r -> r != null && !r.isEmpty())
                    .reduce((a, b) -> a + "; " + b)
                    .orElse("");

            Map<String, Object> seg = new LinkedHashMap<>();
            seg.put("segmentNo", entry.getKey());
            seg.put("startDepth", Math.round(topMD * 10) / 10.0);
            seg.put("endDepth", Math.round(bottomMD * 10) / 10.0);
            seg.put("perforationLength", Math.round(perforationLength * 10) / 10.0);
            seg.put("clusters", segClusters.size());
            // 第一段第 1 簇为 null → 前端显示「/」、导出打「/」，不要写成 0
            seg.put("clusterSpacing", clusterSpacing == null ? null : Math.round(clusterSpacing * 10) / 10.0);
            // 逐簇间距，供前端表 1「一簇一行」把值铺到每个簇行上
            seg.put("clusterSpacingList", clusterSpacingList);
            seg.put("stageSpacing", Math.round(Math.abs(stageSpacing) * 10) / 10.0);
            /*
             * 套管接箍位置（段级）。
             *
             * 取该段**首簇**（行序第一行，第 3 版段内翻转后 = 本段最深簇）的接箍值：
             * 接箍是段级属性（一段几簇共用同一对夹持接箍），取哪个簇理论上是同值，
             * 选首簇只是为了让「段级值」与「表 1 首行显示的值」严格一致 ——
             * 遇到个别簇被避让推开时，页面看到的第一行与落库值不会打架。
             * 与 packerPosition 的口径保持一致。
             *
             * ⚠️ 这里曾经完全没有这个键 —— 于是 COMM_WB_POR_ROW.CASING_COLLAR
             * 写入 NULL、前端表 1 那一列恒空、导出打「/」，一路静默无报错。
             * 表结构、DTO、前端可编辑列、导出列早就齐了，唯独生成端没给值。
             */
            seg.put("casingCollar", round1OrNull(segClusters.get(0).getCasingCollar()));
            seg.put("mseAdjusted", mseAdjusted);
            seg.put("packerAdjusted", packerAdjusted);
            seg.put("remark", remark);
            segments.add(seg);
        }
        return segments;
    }

    /**
     * 段顶深 = 本段<b>最浅</b>簇的顶深（数值最小）。
     *
     * <p>为什么单独抽出来：段内簇序在 2026-11-16 第三次修订时翻成了「深 → 浅」，
     * 于是 {@code list.get(0)} 变成<b>最深</b>簇，不能再当段顶用。
     * 段序比较和段级 startDepth 都必须用这个函数取值，两处同源才不会错位。
     *
     * @param list 同一段的簇列表（顺序不限）
     * @return 段顶深；列表为空时返回 0（调用方保证非空）
     */
    private static double stageTopOf(List<OptimizedCluster> list) {
        if (list == null || list.isEmpty()) return 0d;
        double top = Double.POSITIVE_INFINITY;
        for (OptimizedCluster c : list) {
            if (c.getOptimizedMD() < top) top = c.getOptimizedMD();
        }
        return top == Double.POSITIVE_INFINITY ? 0d : top;
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    /**
     * 组装「分段射孔方案计算」表（按段）。
     *
     * <p>字段名与 {@code PerforationTableSaveRequest.SegPlanRow} 完全一致，
     * 前端保存时把这段对象原样回传即可，不需要二次映射。
     */
    private static List<Map<String, Object>> buildSegPlanTable(List<Map<String, Object>> segments) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (segments == null || segments.isEmpty()) return rows;
        int no = 0;
        for (Map<String, Object> s : segments) {
            no++;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("stageNo", s.get("segmentNo"));
            r.put("startDepth", s.get("startDepth"));
            r.put("endDepth", s.get("endDepth"));
            r.put("perforationLength", s.get("perforationLength"));
            r.put("clusters", s.get("clusters"));
            r.put("clusterSpacing", s.get("clusterSpacing"));
            /*
             * 逐簇间距（一簇一行用的那个）。
             *
             * 「簇（段）间距」在业务上是<b>逐行</b>填的：第一段第 1 簇「/」，
             * 之后每行 = |上一段顶深 − 本段底深|。同一段内各簇同值，但
             * 第一段第 1 簇与同段第 2 簇不同（前者「/」）。
             * 所以段级单一值 clusterSpacing 不足以表达整列，这里把数组一起下发。
             */
            r.put("clusterSpacingList", s.get("clusterSpacingList"));
            r.put("stageSpacing", s.get("stageSpacing"));
            // 套管接箍位置：段级下发，前端表格「套管接箍位置」列直接绑这个键。
            // 与 PerforationTableSaveRequest.SegPlanRow.casingCollar 同名，
            // 前端保存时原样回传即可落库到 COMM_WB_POR_ROW.CASING_COLLAR。
            r.put("casingCollar", s.get("casingCollar"));
            r.put("mseAdjusted", s.get("mseAdjusted"));
            r.put("packerAdjusted", s.get("packerAdjusted"));
            r.put("remark", s.get("remark"));
            rows.add(r);
        }
        return rows;
    }

    /**
     * 把 buildSegments 产出的 segments 建成「段号 → clusterSpacingList」索引。
     *
     * <p>只搬运不重算：簇（段）间距是逐簇滚动算的（依赖跨段的「上一簇顶深」），
     * 在 crushIdx 侧再算一遍极易算出不同结果，导致两张表同一个值不一致。
     */
    private static Map<Integer, List<Object>> spacingIndex(List<Map<String, Object>> segments) {
        Map<Integer, List<Object>> idx = new LinkedHashMap<>();
        if (segments == null) return idx;
        for (Map<String, Object> s : segments) {
            Object no = s.get("segmentNo");
            Object list = s.get("clusterSpacingList");
            if (no instanceof Number && list instanceof List) {
                @SuppressWarnings("unchecked")
                List<Object> l = (List<Object>) list;
                idx.put(((Number) no).intValue(), l);
            }
        }
        return idx;
    }

    /**
     * 取某一簇的「簇（段）间距」：按簇号在所属段的列表里定位。
     *
     * <p>🔴 2026-11-16 起簇号改为<b>全表连续 1..N</b>（不再每段重置），
     * 所以段内下标不能再写 {@code clusterNo - 1}：
     * 段 2 的首簇在全表是第 3 簇，减 1 得 2 → 该段只有 2 簇时正好越界，
     * 返回 null → 「簇（段）间距」整列静默变成「/」，一路零报错。
     *
     * <p>正确算法：下标 = 本簇全表簇号 − 本段首簇全表簇号。
     * 段内簇号连续，所以这个差值恰好落回 [0, size)。
     *
     * <p>取不到时返回 null（前端渲染「/」），不回落到段级值
     * ——那会把逐簇口径悄悄压成段级。
     */
    private static Object spacingOf(Map<Integer, List<Object>> idx, OptimizedCluster c) {
        if (idx == null) return null;
        List<Object> list = idx.get(c.getStageNo());
        if (list == null) return null;
        // clusterNoBase 由 buildSegments 记录「本段首簇的全表簇号」
        int base = clusterNoBase(c);
        int i = c.getClusterNo() - base;
        return (i >= 0 && i < list.size()) ? list.get(i) : null;
    }

    /**
     * 段首簇的「全表簇号基准」。
     *
     * <p>buildSegments 重编簇号时，每段首簇拿到 fromNo，随后逐个 ++。
     * 把 fromNo 记在簇对象的 clusterNoBase 上（见 OptimizedCluster），
     * spacingOf 才能把「全表连续簇号」换算成「段内 0 基下标」。
     *
     * <p>兜底：若上游没写 clusterNoBase（单测里直接构造的簇），
     * 退化为「从 1 开始」的旧语义，至少段 1 是对的。
     */
    private static int clusterNoBase(OptimizedCluster c) {
        int base = c.getClusterNoBase();
        return base > 0 ? base : 1;
    }

    /**
     * 组装「煤岩破碎指数」表（按簇）。
     *
     * <p>破碎指数口径：沿用第 6 点需求 = MSE 值（用户已确认）。这里显式写入
     * {@code crushIndex}，而不是让前端 / 导出层去推断，后续若引入独立算法
     * 只需改这一处。
     */
    private static List<Map<String, Object>> buildCrushIdxTable(List<OptimizedCluster> clusters, String method,
                                                               Map<Integer, List<Object>> stageSpacingMap,
                                                               PerforationAgentSpec spec) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (clusters == null || clusters.isEmpty()) return rows;

        /*
         * 输出前排序（2026-11-16 第三次修订 —— <b>整表严格递减</b>）。
         *
         * 整表行序口径（业务三次确认）：
         *   段：按<b>段顶深降序</b>（深 → 浅，数值大在前）
         *   段内：按<b>顶深降序</b>（深 → 浅）
         *
         * → 合起来就是「整表每一行 topMD 都不增加」，即用户说的
         *   「顶深-底深为从大到小排列」。
         *
         * 🔴 与第二次修订的差别：
         *   第 2 版段内按<b>簇号升序</b>（浅 → 深）→ 每个多簇段内会出现一次
         *   顶深回弹（2103 → 2126 → 2023…），整表不单调。用户判定「没排对」。
         *   第 3 版段内改成顶深降序 → 段 1 变 2126 → 2103，整表单调递减。
         *
         * 🔴 为什么排序键不能再用 (段顶深降序, 簇号升序)：
         *   簇号现在的编号方向是「深 → 浅」（buildSegments 按新顺序编 1..N），
         *   簇号升序恰好也是深 → 浅，两者在<b>当前</b>编号下一致。
         *   但依赖编号方向太脆弱（再改一次编号就错），所以这里直接用
         *   <b>顶深降序</b>做主键，段顶深降序只用来分块。
         *
         * 段顶深用「该段最浅簇的顶深」= 本段簇的 min(optimizedMD)，
         * 与 buildSegments 里 stageTopOf 完全同源，保证两处段序一致。
         */
        Map<Integer, Double> stageTop = new java.util.HashMap<>();
        for (OptimizedCluster c : clusters) {
            stageTop.merge(c.getStageNo(), c.getOptimizedMD(), Math::min);
        }
        List<OptimizedCluster> sorted = new ArrayList<>(clusters);
        sorted.sort(Comparator
                .comparingDouble((OptimizedCluster c) -> stageTop.getOrDefault(c.getStageNo(), 0d)).reversed()
                .thenComparing(Comparator.comparingDouble(OptimizedCluster::getOptimizedMD).reversed())
                // 顶深相同（极少数同深井）时按簇号升序稳定，避免每跑一次行序抖动
                .thenComparingInt(OptimizedCluster::getClusterNo));

        for (OptimizedCluster c : sorted) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("stageNo", c.getStageNo());
            r.put("clusterNo", c.getClusterNo());
            r.put("topMD", round1(c.getOptimizedMD()));
            r.put("bottomMD", round1(c.getClusterBottomMD()));
            /*
             * 垂深（TVD）：簇级字段，表 1「垂深(m)」列与导出/保存都读这个键。
             *
             * ⚠️ 这里必须显式下发，否则整条链路会「静默丢列」：
             *   生成 → 前端拿不到 tvd（列全空）→ 保存时把 null 带给后端
             *        → COMM_WB_POR_ROW.TVD 写入 NULL → 导出同样空。
             *   由于每一步都不报错，只在最终表格里表现为「垂深列空着」，
             *   排查时容易误判成「地质设计没解析出 TVD」，实际上游
             *   （PerforationDesignAgent.mapDetailStageTable → clusterTvds）
             *   一直是有值的。round2 而非 round1：TVD 量级 1300+，
             *   工程上给到 0.01m 精度，与地质设计表里的位数一致。
             *
             * 注意 TVD 与 MD 是两回事：MSE 优选只搬 MD，TVD 保持设计值不动
             * （见 OptimizedCluster.tvd 的注释），所以这里直接取不接受优化偏移。
             */
            r.put("tvd", round2(c.getTvd()));
            /*
             * 厚度（m）—— <b>簇级</b>，等于底深 − 顶深（单簇段 2、多簇段每簇 1）。
             *
             * 表 1「厚度（m）」列虽然也是一簇一行，但它读的是本字段（簇级 1/2m），
             * 不是段级 perforationLength。段级那个值是「Σ 各簇厚度」（≈恒 2），
             * 用于落库 PERF_LENGTH —— 两者段级/簇级语义不同，别互相替代。
             */
            r.put("thickness", round1(c.getThickness()));
            /*
             * 簇（段）间距（**簇级**）—— 逐簇从所属段的 clusterSpacingList 里按簇号取。
             *
             * 口径（2026-11-15 第三次修订）：|上一簇顶深 − 本簇底深|，逐行滚动。
             * 同段各簇值不同，所以不能铺段级 clusterSpacing。
             * 全表第 1 簇为 null → 前端/导出渲染「/」。
             *
             * 该值由 buildSegments 统一算（它持有跨段滚动的「上一簇顶深」），
             * 这里只做「按 (段号, 簇号) 取」的搬运。
             */
            r.put("clusterSpacing", spacingOf(stageSpacingMap, c));
            r.put("mseValue", round2(c.getMseValue()));
            // 口径：等于 MSE 值
            r.put("crushIndex", round2(c.getMseValue()));
            /*
             * 封隔器位置（簇级）。
             *
             * 🔴 必须用 round1OrNull —— 2026-11-15 第三次修订后「第一段封隔器留空」，
             *   getPackerPosition() 在第一段是 null。round1(null) 会在自动拆箱时抛 NPE，
             *   而抛出点在 SSE 后台线程里，前端只看到「生成失败」，零线索。
             */
            r.put("packerPosition", round1OrNull(c.getPackerPosition()));
            /*
             * 套管接箍位置（簇级）。
             *
             * 前端表 1 的取值是「段级优先、簇级回落」（见 PerforationAgentPage
             * .segPlanRows 里的 pick(s.casingCollar, c.casingCollar, '')）。
             * 段级那条已经够用，但簇级也下发一份，原因是：
             *   - 只做了分段方案、没跑段级聚合的路径下，段级会是 null，簇级还能兜住；
             *   - 用户手动删掉某段的段级值后，这一列不会整段变空。
             * 两个夹持接箍也一并给出，供页面 tooltip / 报告脚注说明「夹在哪两根之间」。
             */
            r.put("casingCollar", round1OrNull(c.getCasingCollar()));
            r.put("collarTopOfPacker", round1OrNull(c.getCollarTopOfPacker()));
            r.put("collarBottomOfPacker", round1OrNull(c.getCollarBottomOfPacker()));
            /*
             * 射孔方式 —— 按「模板 + 段号」二元取值（2026-11-16 业务口径）。
             *
             * 🔴 这里曾经写的是 r.put("perforationType", method)，即把模板名
             *   （全程固井 / 半程固井 / 滑套压裂）直接当值下发。前端渲染出来
             *   14 行「射孔方式」全是「全程固井」，业务看到的就是这个错。
             *
             * 正确口径：
             *   全程固井：第 1 段「油管传输」，其余段「电缆输送」
             *   滑套压裂：第 1 段「滑套开启后压裂」，其余段「电缆输送」
             *   半程固井：全部段「电缆输送」
             *
             * 规则本体在 spec（perforation-agent-spec.json 的 templates 里
             * perforationTypeFirst / perforationTypeOthers），这里只按段号取。
             * 段号用<b>原段号</b>（stageNo），不是行序 —— 用户要求分段列保留原段号，
             * 「第 1 段」业务指的就是原始段号 1。
             *
             * spec 为 null 时（单测直接调本方法）退回模板名，至少不为空。
             */
            String pType = spec != null
                    ? spec.perforationTypeOf(method, c.getStageNo())
                    : method;
            r.put("perforationType", pType);
            r.put("perforationDirection", "");
            r.put("totalHydrocarbon", round2(c.getTotalHydrocarbon()));
            r.put("gammaValue", round2(c.getGammaValue()));
            r.put("remark", c.getAdjustReason() == null ? "" : c.getAdjustReason());
            rows.add(r);
        }
        return rows;
    }

    private static Double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    /**
     * 保留 1 位小数的可空版本。
     *
     * <p>接箍位置这类「可能压根没有数据」的字段必须走这个：
     * 直接 {@code round1(null)} 会在自动拆箱时抛 NPE，
     * 而 NPE 抛出点在 SSE 线程里，前端只会看到「生成失败」。
     */
    private static Double round1OrNull(Double v) {
        return v == null ? null : Math.round(v * 10) / 10.0;
    }

    private static Double round2(Double v) {
        return v == null ? null : Math.round(v * 100) / 100.0;
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /**
     * 基于字节数组的 MultipartFile 简化实现（仅用于 SSE 后台线程）。
     */
    private static class ByteArrayMultipartFile implements MultipartFile {
        private final String name;
        private final String contentType;
        private final byte[] bytes;

        ByteArrayMultipartFile(String name, String contentType, byte[] bytes) {
            this.name = name;
            this.contentType = contentType;
            this.bytes = bytes;
        }

        @Override public String getName() { return name; }
        @Override public String getOriginalFilename() { return name; }
        @Override public String getContentType() { return contentType; }
        @Override public boolean isEmpty() { return bytes == null || bytes.length == 0; }
        @Override public long getSize() { return bytes == null ? 0 : bytes.length; }
        @Override public byte[] getBytes() { return bytes; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
        @Override public void transferTo(java.io.File dest) throws java.io.IOException {
            java.nio.file.Files.write(dest.toPath(), bytes);
        }
    }
}
