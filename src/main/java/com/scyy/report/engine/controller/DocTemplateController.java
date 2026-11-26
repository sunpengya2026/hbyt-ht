package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.DocTemplate;
import com.scyy.report.engine.service.DocCenterService;
import com.scyy.report.engine.service.DocTemplateService;
import com.scyy.report.engine.service.WellDocumentService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文档格式模板控制器。
 *
 * <p>为「导出 Word」提供文档骨架（章节结构 / 字体规范 / 封面字段 / 页面设置 / 页眉页脚）。
 *
 * <p><b>射孔方式模板</b>：全程固井 / 半程固井 / 滑套压裂 三种射孔方式各对应一份模板。
 * 模板文件本体存放在文档中心（拿到 FILE_ID），元信息落在 {@code COMM_DOC_TEMPLATE}。
 * 智能生成压裂设计文档时，按射孔方式查本表取模板。
 *
 * <p>注意：模板表 {@code COMM_DOC_TEMPLATE} 尚未建表或尚未执行 ALTER 时，服务层会降级，
 * 所以本接口不会 500。
 */
@Slf4j
@RestController
@RequestMapping("/v1/doc-template")
@Api(tags = "文档格式模板")
public class DocTemplateController {

    @Autowired
    private DocTemplateService docTemplateService;

    @Autowired
    private DocCenterService docCenterService;

    @Autowired
    private WellDocumentService wellDocumentService;

    @GetMapping("/list")
    @ApiOperation("列出全部可用文档模板（含内置默认模板）")
    public ApiResponse<List<DocTemplate>> list() {
        List<DocTemplate> list = docTemplateService.listTemplates();
        log.info("列出文档模板，共 {} 条", list == null ? 0 : list.size());
        return ApiResponse.success(list);
    }

    @GetMapping("/default")
    @ApiOperation("取默认文档模板")
    public ApiResponse<DocTemplate> getDefault() {
        return ApiResponse.success(docTemplateService.getDefaultTemplate());
    }

    /* ==================================================================
     * 模板批注生成：模板入库复用（2026-11-17 新增）
     *
     * 与射孔模板共用 COMM_DOC_TEMPLATE，靠 TEMPLATE_CODE 前缀 ANNO- 区分。
     * 这几个端点只操作 ANNO- 前缀的记录，不会碰到射孔模板。
     * ================================================================== */

    /**
     * 列出批注模板（只含 {@code ANNO-} 前缀）。
     *
     * <p>前端「从模板库选」用这个；<b>不要</b>复用 {@code /list}，
     * 那个会把射孔模板和内置模板全返回，用户会选错。
     */
    @GetMapping("/annotation/list")
    @ApiOperation("列出批注模板")
    public ApiResponse<List<DocTemplate>> listAnnotationTemplates() {
        List<DocTemplate> list = docTemplateService.listAnnotationTemplates();
        log.info("列出批注模板，共 {} 条", list == null ? 0 : list.size());
        return ApiResponse.success(list);
    }

    /**
     * 列出「平台内置压裂设计模板」—— 模板管理里那 3 份整本压裂工程设计
     * （全程固井 / 半程固井 / 滑套压裂）。
     *
     * <p>给批注生成页的「平台模板」来源用：用户不必先上传，
     * 直接选一份内置模板就能走「解析 → 逐章节批注生成 → 下载 docx」。
     *
     * <p>与 {@code /annotation/list} 互为补集，不会互相串：
     * 本接口要求 {@code PERFORATION_METHOD 非空}，批注模板接口要求 {@code IS NULL}。
     */
    @GetMapping("/fracturing/preset/list")
    @ApiOperation("列出平台内置压裂设计模板（全程固井 / 半程固井 / 滑套压裂）")
    public ApiResponse<List<DocTemplate>> listPresetFracturingTemplates() {
        List<DocTemplate> list = docTemplateService.listPresetFracturingTemplates();
        log.info("列出平台压裂模板，共 {} 条", list == null ? 0 : list.size());
        return ApiResponse.success(list);
    }

    /**
     * 上传批注模板：文件先传文档中心拿 fileId，再落 {@code COMM_DOC_TEMPLATE}。
     *
     * <p>与射孔模板上传的区别：<b>不去重</b>，每次上传都新增一条
     * （同一口井组可能有多个版式的批注模板需要共存）。
     */
    @PostMapping("/annotation/upload")
    @ApiOperation("上传批注模板（文件存文档中心，元信息落库）")
    public ApiResponse<Map<String, Object>> uploadAnnotationTemplate(
            @RequestParam(value = "templateName", required = false) String templateName,
            @RequestParam(value = "remark", required = false) String remark,
            @RequestParam(value = "nodeCount", required = false) Integer nodeCount,
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam("file") MultipartFile file) {
        try {
            if (file == null || file.isEmpty()) {
                return ApiResponse.error("请选择要上传的模板文件");
            }
            String fileName = file.getOriginalFilename() == null
                    ? "template.docx" : file.getOriginalFilename();
            if (!fileName.toLowerCase().endsWith(".docx")) {
                return ApiResponse.error("批注模板只支持 .docx 格式（.doc 请先用 Word 另存为 .docx）");
            }
            String contentType = file.getContentType();
            if (contentType == null || contentType.startsWith("application/octet-stream")) {
                contentType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            }

            // 1) 传文档中心（不可达时按既有策略处理：生产硬拦截，本机可降级）
            DocCenterService.UploadResult up;
            try (InputStream in = file.getInputStream()) {
                up = docCenterService.uploadWithFallback(fileName, in, file.getSize(), contentType);
            } catch (Exception e) {
                log.error("批注模板上传失败：fileName={}", fileName, e);
                return ApiResponse.error("上传失败：" + DocCenterService.rootMessage(e));
            }
            String fileId = up.getFileId();

            // 2) 登记平台文件索引（失败不阻断模板落库）
            try {
                wellDocumentService.saveFileIndex(fileId, fileName, file.getSize(), contentType,
                        userId == null ? "default" : userId);
            } catch (Exception e) {
                log.warn("登记文件索引失败（不阻断模板落库）：fileId={}, {}", fileId, e.getMessage());
            }

            // 3) 落模板表
            DocTemplate t = docTemplateService.saveAnnotationTemplate(
                    fixEncoded(templateName), fileId, fileName, file.getSize(),
                    nodeCount, fixEncoded(remark), userId);
            log.info("批注模板上传完成：fileId={}, remote={}, templateId={}",
                    fileId, up.isRemote(), t == null ? null : t.getTemplateId());

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("template", t);
            result.put("storage", up.isRemote() ? "DOC_CENTER" : "LOCAL_FALLBACK");
            result.put("storageHint", up.isRemote()
                    ? "文件已归档到文档中心"
                    : "文档中心当前不可达，文件已暂存本地，联网后可重新上传覆盖");
            return ApiResponse.success(result);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("上传批注模板失败", e);
            return ApiResponse.error("上传失败：" + e.getMessage());
        }
    }

    /* ============================================================
     *  射孔方式模板
     * ============================================================ */

    @GetMapping("/perforation-methods")
    @ApiOperation("列出支持的射孔方式及其当前模板绑定状态")
    public ApiResponse<List<Map<String, Object>>> perforationMethods() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String m : DocTemplateService.PERFORATION_METHODS) {
            DocTemplate t = docTemplateService.getByPerforationMethod(m);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("method", m);
            item.put("templateId", t == null ? null : t.getTemplateId());
            item.put("templateName", t == null ? null : t.getTemplateName());
            item.put("fileName", t == null ? null : t.getFileName());
            item.put("fileId", t == null ? null : t.getFileId());
            item.put("uploaded", t != null && t.getFileId() != null && !t.getFileId().isEmpty());
            out.add(item);
        }
        return ApiResponse.success(out);
    }

    @GetMapping("/by-method")
    @ApiOperation("按射孔方式取模板（未配置返回 null，调用方可回退默认模板）")
    public ApiResponse<DocTemplate> byMethod(
            @ApiParam(value = "射孔方式：全程固井/半程固井/滑套压裂", required = true)
            @RequestParam("method") String method) {
        return ApiResponse.success(docTemplateService.getByPerforationMethod(method));
    }

    /**
     * 上传射孔方式模板：文件先传文档中心拿 fileId，再落 COMM_DOC_TEMPLATE。
     *
     * <p>同一射孔方式重复上传 = 覆盖更新（复用原 templateId），列表不会出现重复行。
     *
     * @param method      射孔方式（中文）
     * @param templateName 模板名称，可空（默认「<射孔方式>压裂工程设计模板」）
     * @param remark      备注，可空
     * @param file        docx 模板文件
     */
    @PostMapping("/upload")
    @ApiOperation("上传射孔方式模板（文件存文档中心，元信息落库）")
    public ApiResponse<Map<String, Object>> upload(
            @RequestParam("method") String method,
            @RequestParam(value = "templateName", required = false) String templateName,
            @RequestParam(value = "remark", required = false) String remark,
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam("file") MultipartFile file) {
        try {
            if (file == null || file.isEmpty()) {
                return ApiResponse.error("请选择要上传的模板文件");
            }
            String fileName = file.getOriginalFilename() == null
                    ? "template.docx" : file.getOriginalFilename();
            String m = fixEncoded(method);
            String contentType = file.getContentType();
            if (contentType == null || contentType.startsWith("application/octet-stream")) {
                contentType = fileName.toLowerCase().endsWith(".doc")
                        ? "application/msword"
                        : "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            }

            // 1) 传文档中心（不可达时自动降级为本地存储，保证调试可用）
            DocCenterService.UploadResult up;
            try (InputStream in = file.getInputStream()) {
                up = docCenterService.uploadWithFallback(fileName, in, file.getSize(), contentType);
            } catch (Exception e) {
                log.error("射孔模板上传失败：method={}, fileName={}", m, fileName, e);
                return ApiResponse.error("上传失败：" + DocCenterService.rootMessage(e));
            }
            String fileId = up.getFileId();

            // 2) 登记平台文件索引（其它系统按 FILE_ID 可下载）
            try {
                wellDocumentService.saveFileIndex(fileId, fileName, file.getSize(), contentType,
                        userId == null ? "default" : userId);
            } catch (Exception e) {
                log.warn("登记文件索引失败（不阻断模板落库）：fileId={}, {}", fileId, e.getMessage());
            }

            // 3) 落模板表
            DocTemplate t = docTemplateService.savePerforationTemplate(
                    m, fixEncoded(templateName), fileId, fileName, file.getSize(),
                    fixEncoded(remark), userId);
            log.info("射孔方式模板上传完成：method={}, fileId={}, remote={}, templateId={}",
                    m, fileId, up.isRemote(), t == null ? null : t.getTemplateId());

            // 返回体带上存储位置标记：DOC_CENTER=已归档文档中心；LOCAL_FALLBACK=文档中心不可达，本地暂存
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("template", t);
            result.put("storage", up.isRemote() ? "DOC_CENTER" : "LOCAL_FALLBACK");
            result.put("storageHint", up.isRemote()
                    ? "文件已归档到文档中心"
                    : "文档中心当前不可达，文件已暂存本地，联网后可重新上传覆盖");
            return ApiResponse.success(result);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("上传射孔方式模板失败", e);
            return ApiResponse.error("上传失败：" + e.getMessage());
        }
    }

    @PutMapping("/{templateId}")
    @ApiOperation("更新模板元信息（名称/状态/备注/排序）")
    public ApiResponse<Void> update(
            @PathVariable String templateId,
            @RequestBody Map<String, Object> body) {
        try {
            docTemplateService.updateMeta(templateId,
                    str(body.get("templateName")),
                    str(body.get("status")),
                    str(body.get("remark")),
                    body.get("sortNo") == null ? null : Integer.valueOf(String.valueOf(body.get("sortNo"))),
                    str(body.get("userId")));
            return ApiResponse.success(null);
        } catch (Exception e) {
            log.error("更新模板失败 templateId={}", templateId, e);
            return ApiResponse.error("更新失败：" + e.getMessage());
        }
    }

    @DeleteMapping("/{templateId}")
    @ApiOperation("逻辑删除模板")
    public ApiResponse<Void> delete(
            @PathVariable String templateId,
            @RequestParam(value = "userId", required = false) String userId) {
        try {
            docTemplateService.delete(templateId, userId);
            return ApiResponse.success(null);
        } catch (Exception e) {
            log.error("删除模板失败 templateId={}", templateId, e);
            return ApiResponse.error("删除失败：" + e.getMessage());
        }
    }

    /**
     * 下载模板文件（从文档中心回源）。用于模板管理页「下载/预览」。
     */
    @GetMapping("/{templateId}/download")
    @ApiOperation("下载模板文件（文档中心回源）")
    public ResponseEntity<?> download(@PathVariable String templateId) {
        DocTemplate t = docTemplateService.getById(templateId);
        if (t == null || t.getFileId() == null || t.getFileId().isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        try {
            DocCenterService.DownloadedFile f;
            try {
                f = docCenterService.download(t.getFileId());
            } catch (Exception e) {
                // 文档中心不可达 → 回落到本地存储（本地降级上传或之前缓存过的文件）
                if (!DocCenterService.isUnreachable(e)) throw e;
                f = docCenterService.downloadLocal(t.getFileId());
                if (f == null) throw unreachable(t, e, templateId);
                log.warn("文档中心不可达，模板从本地存储回源：templateId={}", templateId);
            }
            String name = t.getFileName() == null ? "template.docx" : t.getFileName();
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.setContentDispositionFormData("attachment",
                    URLEncoder.encode(name, StandardCharsets.UTF_8.name()));
            // X-File-Name 供前端预览时获取原始文件名
            headers.set("X-File-Name", URLEncoder.encode(name, StandardCharsets.UTF_8.name()));
            return ResponseEntity.ok().headers(headers).body(f.getContent());
        } catch (Exception e) {
            log.error("下载模板失败 templateId={}, fileId={}", templateId, t.getFileId(), e);
            return errorEntity(e);
        }
    }

    /**
     * 文档中心不可达且本地无副本时，给出可读的 503 说明。
     * 比裸 500 + 空 body 好排查：前端能直接把原因显示给用户。
     */
    private RuntimeException unreachable(DocTemplate t, Throwable cause, String templateId) {
        return new FileUnavailableException(String.format(
                "模板文件暂不可用：文档中心连接失败，且本地无副本缓存。"
                        + "（模板=%s，文件=%s，原因=%s）",
                t.getTemplateName() == null ? templateId : t.getTemplateName(),
                t.getFileName() == null ? t.getFileId() : t.getFileName(),
                DocCenterService.rootMessage(cause)), cause);
    }

    /** 统一错误响应：503 + JSON，前端可解析出 message */
    private ResponseEntity<ApiResponse<Void>> errorEntity(Exception e) {
        String msg = e.getMessage();
        if (e instanceof FileUnavailableException) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiResponse.error(msg));
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error("模板文件读取失败：" + (msg == null ? e.getClass().getSimpleName() : msg)));
    }

    /** 文件不可用（上游不可达 + 本地无副本），区别于普通内部错误 */
    private static class FileUnavailableException extends RuntimeException {
        FileUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 预览模板文件（从文档中心回源）。返回 docx 二进制流，
     * 前端用 docx-preview 渲染为 HTML。
     */
    @GetMapping("/{templateId}/preview")
    @ApiOperation("预览模板文件（文档中心回源，供前端 docx-preview 渲染）")
    public ResponseEntity<?> preview(@PathVariable String templateId) {
        DocTemplate t = docTemplateService.getById(templateId);
        if (t == null || t.getFileId() == null || t.getFileId().isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        try {
            DocCenterService.DownloadedFile f;
            try {
                f = docCenterService.download(t.getFileId());
            } catch (Exception e) {
                if (!DocCenterService.isUnreachable(e)) throw e;
                f = docCenterService.downloadLocal(t.getFileId());
                if (f == null) throw unreachable(t, e, templateId);
                log.warn("文档中心不可达，模板从本地存储回源：templateId={}", templateId);
            }
            String name = t.getFileName() == null ? "template.docx" : t.getFileName();
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
            headers.setContentDispositionFormData("inline",
                    URLEncoder.encode(name, StandardCharsets.UTF_8.name()));
            // X-File-Name 供前端预览时获取原始文件名
            headers.set("X-File-Name", URLEncoder.encode(name, StandardCharsets.UTF_8.name()));
            return ResponseEntity.ok().headers(headers).body(f.getContent());
        } catch (Exception e) {
            log.error("预览模板失败 templateId={}, fileId={}", templateId, t.getFileId(), e);
            return errorEntity(e);
        }
    }

    @GetMapping("/{templateCode}")
    @ApiOperation("按编码取文档模板，查不到时回退内置模板")
    public ApiResponse<DocTemplate> getByCode(
            @ApiParam(value = "模板编码，例如 FRACTURING", required = true)
            @PathVariable String templateCode) {
        log.info("查询文档模板: {}", templateCode);
        return ApiResponse.success(docTemplateService.getTemplate(templateCode));
    }

    /* ------------------------------------------------------------
     *  辅助
     * ------------------------------------------------------------ */

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /**
     * 修复 multipart 中文乱码：Tomcat 按 ISO-8859-1 解码文本字段，
     * 若已是合法 UTF-8 中文则原样返回。
     */
    private static String fixEncoded(String s) {
        if (s == null || s.isEmpty()) return s;
        if (s.matches(".*[\\u4e00-\\u9fa5].*")) return s;
        try {
            String fixed = new String(s.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            return fixed.matches(".*[\\u4e00-\\u9fa5].*") ? fixed : s;
        } catch (Exception e) {
            return s;
        }
    }
}
