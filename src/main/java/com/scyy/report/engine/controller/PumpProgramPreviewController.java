package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.service.DocCenterService;
import com.scyy.report.engine.service.WellDocumentService;
import com.scyy.report.engine.service.pump.PumpProgramExcelService;
import com.scyy.report.engine.service.pump.PumpProgramPreviewService;
import com.scyy.report.engine.service.pump.PumpStageSourceService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 泵注程序「按段预览 / 导出」控制器。
 *
 * <pre>
 * GET /v1/agent/pump/preview      预览本井工程设计文档第六章（按段）
 * GET /v1/agent/pump/export.xlsx  导出为 Excel（一段一个 sheet）
 * </pre>
 *
 * <p><b>数据来源</b>：本井已生成的<b>工程设计文档</b>（{@code DOC_TYPE='GENERATED_REPORT'
 * AND DOC_SOURCE='GENERATED'} 的最新版），不是附件、不是用户上传的泵注结果表——
 * 单井工作台已去掉该模块的上传入口，泵注内容统一从生成文档里读，
 * 避免「同一口井有两份互不一致的泵注程序」。
 *
 * <p><b>为什么参数是 wbWellId 而不是 docId</b>：工作台拿到的就是井号 ID，
 * 由后端自己找最新生成文档，前端不必先查一次文档列表；
 * 需要指定历史版本时再传可选的 {@code docId} 覆盖。
 */
@Slf4j
@RestController
@RequestMapping("/v1/agent/pump")
@Api(tags = "泵注程序预览与导出")
public class PumpProgramPreviewController {

    @Autowired
    private WellDocumentService documentService;

    @Autowired
    private PumpProgramPreviewService previewService;

    @Autowired
    private PumpProgramExcelService excelService;

    /** 段数来源：地质设计压裂点参数表 */
    @Autowired
    private PumpStageSourceService stageSourceService;

    /** 仅用于「文档中心不可达」时读本机副本（开发环境降级），业务读取一律走 documentService */
    @Autowired
    private DocCenterService docCenterService;

    @GetMapping("/preview")
    @ApiOperation("预览本井工程设计文档「施工泵注程序」全章（按段）")
    public ApiResponse<PumpProgramPreviewService.PreviewResult> preview(
            @ApiParam(value = "工作台井号 ID", required = true)
            @RequestParam("wbWellId") String wbWellId,
            @ApiParam("指定文档 ID（不传则取本井最新生成版本）")
            @RequestParam(value = "docId", required = false) String docId) {
        try {
            Resolved resolved = resolve(wbWellId, docId);
            if (resolved.error != null) {
                // 没生成过文档不是异常，是正常状态：前端据此显示「先去生成工程设计」
                return ApiResponse.error(resolved.error);
            }
            PumpProgramPreviewService.PreviewResult result = previewService.parse(
                    new ByteArrayInputStream(resolved.content), resolved.fileName);
            // 明确标注数据来自本机副本：否则用户会以为线上文档内容就是这样
            result.fromLocalCache = resolved.fromLocalCache;
            log.info("泵注预览：wbWellId={}，文档={}，本地副本={}，识别段数={}，{}",
                    wbWellId, resolved.fileName, resolved.fromLocalCache,
                    result.getStages().size(), result.getMessage());
            return ApiResponse.success(result);
        } catch (Exception e) {
            log.error("预览泵注程序失败，wbWellId={}", wbWellId, e);
            return ApiResponse.error("读取泵注程序失败：" + rootMessage(e));
        }
    }

    @GetMapping("/export.xlsx")
    @ApiOperation("导出泵注程序为 Excel（一段一个 sheet）")
    public ResponseEntity<byte[]> export(
            @ApiParam(value = "工作台井号 ID", required = true)
            @RequestParam("wbWellId") String wbWellId,
            @ApiParam("指定文档 ID（不传则取本井最新生成版本）")
            @RequestParam(value = "docId", required = false) String docId,
            @ApiParam("井名（仅用于文件名与表头）")
            @RequestParam(value = "wellName", required = false) String wellName) {
        try {
            Resolved resolved = resolve(wbWellId, docId);
            if (resolved.error != null) {
                // 导出失败要让用户看到原因，返回纯文本而不是 0 字节 xlsx
                // （浏览器下载到打不开的文件比看到报错更难受）
                return ResponseEntity.badRequest()
                        .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                        .body(resolved.error.getBytes(StandardCharsets.UTF_8));
            }
            PumpProgramPreviewService.PreviewResult result = previewService.parse(
                    new ByteArrayInputStream(resolved.content), resolved.fileName);
            /*
             * ⚠️ 两处井名口径不同，不能共用一个变量：
             *   - Excel 表头内部会自己拼「xxx + 井」（见 PumpProgramExcelService 第 93 行），传裸井名；
             *   - 文件名是「base + -施工泵注程序.xlsx」，base 需已带「井」。
             * 早先共用同一个值，导致表头出现「长平39-4井井」。
             */
            String bareName = bareWellName(wellName, wbWellId);
            byte[] bytes = excelService.export(result, "本井".equals(bareName) ? "" : bareName);

            String base = "本井".equals(bareName) ? "本井" : bareName + "井";
            String fileName = base + "-施工泵注程序.xlsx";
            String encoded = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20");

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType
                    .parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded);
            // 告知前端数据实际取自哪份文档，避免「下载到的和预览的不是同一份」时无从排查
            headers.set("X-Source-Doc", URLEncoder.encode(resolved.fileName, "UTF-8"));
            return ResponseEntity.ok().headers(headers).body(bytes);
        } catch (Exception e) {
            log.error("导出泵注程序失败，wbWellId={}", wbWellId, e);
            return ResponseEntity.internalServerError()
                    .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                    .body(("导出失败：" + rootMessage(e)).getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * 找到要读的文档并取出字节。
     *
     * <p>口径：{@code findLatestGenerated} 只认 {@code DOC_SOURCE='GENERATED'}，
     * 不会把用户上传的地质设计误当成工程设计——那两份的「第六章」含义完全不同。
     *
     * <p><b>本机降级</b>：本机解析不了 {@code zt.prd.hbyt.petrochina}，文档中心必然不可达。
     * 此时若 {@code ./tmp/doc-center-store} 里还留着该文件（之前本机上传/mock 过的），
     * 就用本地副本——否则开发环境完全没法验证预览与导出。
     * 只能救「曾经落到本机」的文件，且会在返回结果里标注
     * {@code fromLocalCache=true}，避免被误当成线上真实数据。
     * <b>生产不启用</b>：降级受 {@code doc-center.fallbackOnUnreachable} 控制，
     * 生产的开关是 false（业务要求上传/读取失败要明确报错，不能静默用本地盘）。
     */
    private Resolved resolve(String wbWellId, String docId) {
        Resolved r = new Resolved();
        String id = docId;
        if (id == null || id.trim().isEmpty()) {
            com.scyy.report.engine.model.WbWellDoc latest = documentService.findLatestGenerated(wbWellId);
            if (latest == null) {
                r.error = "本井尚未生成工程设计文档，暂无泵注程序可预览。请先在「智能体」中生成工程设计。";
                return r;
            }
            id = latest.getDocId();
            r.fileName = latest.getFileName();
        }

        DocCenterService.DownloadedFile f = null;
        try {
            f = documentService.download(id);
        } catch (RuntimeException e) {
            // 文档中心取不到：先看本机是否有副本（仅开发环境）
            f = localFallback(id, e);
            if (f == null) {
                r.error = "读取工程设计文档失败：" + rootMessage(e);
                return r;
            }
            r.fromLocalCache = true;
        }
        if (f == null || f.getContent() == null || f.getContent().length == 0) {
            r.error = "文档内容为空或下载失败，无法读取泵注程序";
            return r;
        }
        r.content = f.getContent();
        if (r.fileName == null || r.fileName.trim().isEmpty()) {
            r.fileName = f.getFileName();
        }
        // 只支持 docx：doc（97-2003 二进制）用 XWPF 读会抛 NotOfficeXmlFileException，
        // 提前给出人话，免得用户看到一长串 POI 堆栈
        String lower = r.fileName == null ? "" : r.fileName.toLowerCase();
        if (lower.endsWith(".doc")) {
            r.error = "文档是旧版 .doc 格式（" + r.fileName + "），无法解析泵注表。"
                    + "请重新生成 .docx 版本后再预览。";
            return r;
        }
        return r;
    }

    /**
     * 文档中心不可达时的本机副本兜底。
     *
     * @return 本地有副本则返回；没有（或开关未开）返回 {@code null}
     */
    private DocCenterService.DownloadedFile localFallback(String docId, RuntimeException cause) {
        boolean unreachable = false;
        Throwable t = cause;
        while (t != null) {
            if (t instanceof java.net.UnknownHostException
                    || t instanceof java.net.ConnectException
                    || t instanceof java.net.NoRouteToHostException) {
                unreachable = true;
                break;
            }
            t = t.getCause() == t ? null : t.getCause();
        }
        if (!unreachable) return null;

        // 候选取「业务 fileId」与「索引表 STORE_PATH」两个，与 download 的口径一致
        com.scyy.report.engine.model.WbWellDoc doc = documentService.get(docId);
        if (doc == null) return null;
        String storePath = documentService.findStorePath(doc.getFileId());
        for (String fid : new String[]{storePath, doc.getFileId()}) {
            if (fid == null || fid.trim().isEmpty()) continue;
            DocCenterService.DownloadedFile f = docCenterService.downloadLocal(fid.trim());
            if (f != null && f.getContent() != null && f.getContent().length > 0) {
                log.warn("文档中心不可达，已改用本机副本预览：docId={}，fileId={}（仅开发环境）",
                        docId, fid);
                return f;
            }
        }
        return null;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return (m == null || m.trim().isEmpty()) ? t.getClass().getSimpleName() : m;
    }

    /**
     * 取「裸井名」——末尾不带「井」字（如 {@code 长平39-4}），取不到时返回「本井」。
     *
     * <p>⚠️ 前端 {@code wellName} 来自异步的详情接口，首屏未返回时是空串，若直接回落成
     * {@code wbWellId}，用户下到手的文件会叫「W_mw9dp3lm_1m9qf2井-施工泵注程序.xlsx」。
     * 这类内部 ID 不该出现在交付文件名里，此时统一叫「本井」。</p>
     *
     * <p>判据：空串 / 纯 ASCII 且形如 {@code W_xxx} 的内部 ID / 下划线串，一律视为「没有井名」。</p>
     *
     * <p>为什么返回裸名：表头由 Excel 服务自己补「井」，文件名由本类补「井」，
     * 两者若共用带「井」的值会出现「长平39-4井井」。{@code wbWellId} 仅用于日志定位。</p>
     */
    private static String bareWellName(String wellName, String wbWellId) {
        String n = wellName == null ? "" : wellName.trim();
        if (!n.isEmpty() && !looksLikeId(n)) {
            // 裸井名：去掉末尾可能已有的「井」，由调用方决定补不补
            return n.endsWith("井") ? n.substring(0, n.length() - 1) : n;
        }
        log.debug("导出泵注程序未取到有效井名（wellName='{}', wbWellId='{}'），文件名使用「本井」", wellName, wbWellId);
        return "本井";
    }

    /** 形如 {@code W_mw9dp3lm_1m9qf2} / 纯 hex / 全下划线的内部标识，不是真实井名 */
    private static boolean looksLikeId(String s) {
        if (s.isEmpty()) {
            return true;
        }
        // 真实井名一定含中文（如「长平39-4」）；纯英文数字下划线的按 ID 处理
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > 0x4E00 && c < 0x9FFF) {
                return false;
            }
        }
        return true;
    }

    /**
     * 本井「段数」默认值 —— 取自<b>压裂地质设计</b>里的压裂点参数表。
     *
     * <p>泵注程序页进页面时先调它定段数，有几段就长几张泵注表。
     *
     * <p>🔴 <b>为什么不复用 {@code /preview}</b>：{@code /preview} 读的是<b>工程设计文档第六章</b>
     * （系统生成的下游产物），而这里要的是<b>地质设计</b>里地质给定的改造段数。
     * 两者在「还没生成工程设计」「工程设计只写了部分段」时完全不同，混用就是拿下游倒推上游。
     *
     * <p>取不到时返回 {@code stageCount=0} 和原因，前端据此回落到射孔方案的段数 ——
     * 用 200 + 业务字段而不是报错，是因为「本井还没传地质设计」是正常状态，不是异常。
     */
    @GetMapping("/stage-count")
    @ApiOperation("按地质设计压裂点参数表取本井段数（泵注程序默认段数）")
    public ApiResponse<PumpStageSourceService.StageSourceResult> stageCount(
            @ApiParam(value = "工作台井号 ID", required = true)
            @RequestParam("wbWellId") String wbWellId) {
        // 井名不从前端传：中文参数经 qiankun 会二次编码，且井名库里就有，后端查一次更稳
        PumpStageSourceService.StageSourceResult r = stageSourceService.resolveStageCountByWell(wbWellId);
        log.info("泵注段数来源：wbWellId={}，井={}，段数={}，文档={}，说明={}",
                wbWellId, stageSourceService.queryWellName(wbWellId), r.stageCount, r.sourceDoc, r.message);
        return ApiResponse.success(r);
    }

    private static class Resolved {
        byte[] content;
        String fileName;
        String error;
        /** 内容取自本机副本（文档中心不可达时的降级），用于在结果里明确标注 */
        boolean fromLocalCache;
    }
}