package com.scyy.report.engine.controller;

import com.scyy.report.engine.config.DocCenterProperties;
import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.WbWellDoc;
import com.scyy.report.engine.service.DocCenterService;
import com.scyy.report.engine.service.WellDocumentService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作台「井文档」控制器：上传 / 下载 / 预览 / 列表 / 删除。
 *
 * <pre>
 * POST   /v1/workbench/well/{wbWellId}/doc/upload   上传并关联井号
 * POST   /v1/workbench/well/doc/upload              上传（无井号，仅按井名归档）
 * GET    /v1/workbench/well/{wbWellId}/doc          文档列表
 * GET    /v1/workbench/well/doc/{docId}/download    下载
 * GET    /v1/workbench/well/doc/{docId}/preview     预览（返回原始字节流）
 * DELETE /v1/workbench/well/doc/{docId}             逻辑删除
 * GET    /v1/workbench/well/doc/types               文档类型字典
 * GET    /v1/workbench/well/doc/status              文档中心连通性自检
 * GET    /v1/workbench/well/doc/local/list          本机调试：列出本地降级存储的文件
 * GET    /v1/workbench/well/doc/local/download      本机调试：按原始文件名取本地文件
 * </pre>
 *
 * <p><b>中文参数约定</b>：multipart 的文本字段会被 Tomcat 按 ISO-8859-1 解码，
 * 因此 {@code wellName} / {@code remark} 支持从 query 读取，前端优先走 query。
 *
 * <p>跨域：{@code exposedHeaders} 必须显式声明 —— 默认 CORS 只放行简单响应头，
 * 浏览器侧读不到自定义头 {@code X-File-Name}（中文文件名）。
 */
@Slf4j
@RestController
@RequestMapping("/v1/workbench/well")
@Api(tags = "工作台井文档")
public class WellDocumentController {

    @Autowired
    private WellDocumentService documentService;

    @Autowired
    private DocCenterService docCenterService;

    @Autowired
    private DocCenterProperties docCenterProperties;

    /* ============================================================
     *  上传
     * ============================================================ */

    @PostMapping("/{wbWellId}/doc/upload")
    @ApiOperation("上传文档并关联到井号")
    public ApiResponse<WbWellDoc> uploadForWell(
            @PathVariable String wbWellId,
            @ApiParam("文件") @RequestParam("file") MultipartFile file,
            @ApiParam("文档类型编码") @RequestParam(required = false) String docType,
            @ApiParam("井号名称（建议走 query，避免中文乱码）") @RequestParam(required = false) String wellName,
            @ApiParam("备注") @RequestParam(required = false) String remark,
            @ApiParam("上传人") @RequestParam(required = false) String userId) {
        try {
            WbWellDoc doc = documentService.upload(wbWellId, wellName, docType, remark, userId, file);
            return ApiResponse.success(doc);
        } catch (Exception e) {
            log.error("上传文档失败，wbWellId={}", wbWellId, e);
            return ApiResponse.error(e.getMessage());
        }
    }

    @PostMapping("/doc/upload")
    @ApiOperation("上传文档（不关联井号，仅按井名归档）")
    public ApiResponse<WbWellDoc> upload(
            @ApiParam("文件") @RequestParam("file") MultipartFile file,
            @ApiParam("文档类型编码") @RequestParam(required = false) String docType,
            @ApiParam("井号名称") @RequestParam(required = false) String wellName,
            @ApiParam("备注") @RequestParam(required = false) String remark,
            @ApiParam("上传人") @RequestParam(required = false) String userId) {
        try {
            WbWellDoc doc = documentService.upload(null, wellName, docType, remark, userId, file);
            return ApiResponse.success(doc);
        } catch (Exception e) {
            log.error("上传文档失败", e);
            return ApiResponse.error(e.getMessage());
        }
    }

    /**
     * 上传并直接落为文档中心文件（不建业务关联），供「模板」「生成结果」等临时上传使用。
     *
     * <p><b>为什么用 uploadWithFallback 而不是 upload</b>：{@code upload()} 没有任何降级分支，
     * 内网文档中心域名（{@code zt.prd.hbyt.petrochina}）解析失败时直接抛 UnknownHost，
     * 整个上传就废了。降级逻辑只在 {@code uploadWithFallback()} 里。
     * 2026-11-09 编辑器「保存」踩过一次（AnnotationController 用错方法导致保存永远失败），
     * 这里是同一类坑，一并改掉。
     *
     * <p>返回值多带一个 {@code remote} 标识，前端据此判断是真正传到文档中心还是落到了本地。
     */
    @PostMapping("/doc/upload-raw")
    @ApiOperation("仅上传到文档中心，返回 fileId")
    public ApiResponse<Map<String, Object>> uploadRaw(
            @ApiParam("文件") @RequestParam("file") MultipartFile file) {
        try {
            DocCenterService.UploadResult r;
            try (java.io.InputStream in = file.getInputStream()) {
                r = docCenterService.uploadWithFallback(file.getOriginalFilename(), in,
                        file.getSize(), file.getContentType());
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("fileId", r.getFileId());
            data.put("fileName", file.getOriginalFilename());
            data.put("fileSize", file.getSize());
            // true=已上传到文档中心；false=文档中心不可达，已降级落本地存储
            data.put("remote", r.isRemote());
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("上传文档中心失败", e);
            return ApiResponse.error(e.getMessage());
        }
    }

    /* ============================================================
     *  查询
     * ============================================================ */

    @GetMapping("/{wbWellId}/doc")
    @ApiOperation("查询井号下的文档列表")
    public ApiResponse<List<WbWellDoc>> list(
            @PathVariable String wbWellId,
            @ApiParam("文档类型过滤") @RequestParam(required = false) String docType,
            @ApiParam("文档来源过滤（GENERATED=系统生成成果 / MANUAL=手工上传导出），不传则不过滤")
            @RequestParam(required = false) String docSource,
            @ApiParam("是否只看当前版本，默认 false") @RequestParam(required = false) Boolean onlyCurrent) {
        try {
            return ApiResponse.success(documentService.listByWell(wbWellId, docType, docSource,
                    Boolean.TRUE.equals(onlyCurrent)));
        } catch (Exception e) {
            log.error("查询文档列表失败，wbWellId={}", wbWellId, e);
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/doc/by-name")
    @ApiOperation("按井名查询文档列表（传 wbWellId 时精确按井匹配，避免同名旧井文档串入）")
    public ApiResponse<List<WbWellDoc>> listByWellName(
            @ApiParam("工作台井主键，强烈建议传") @RequestParam(required = false) String wbWellId,
            @RequestParam String wellName) {
        try {
            return ApiResponse.success(documentService.listByWellName(wbWellId, wellName));
        } catch (Exception e) {
            return ApiResponse.error(e.getMessage());
        }
    }

    @GetMapping("/doc/{docId}")
    @ApiOperation("查询单条文档")
    public ApiResponse<WbWellDoc> get(@PathVariable String docId) {
        WbWellDoc doc = documentService.get(docId);
        return doc == null ? ApiResponse.error("文档不存在") : ApiResponse.success(doc);
    }

    @GetMapping("/doc/types")
    @ApiOperation("文档类型字典")
    public ApiResponse<List<Map<String, String>>> types() {
        return ApiResponse.success(documentService.docTypeOptions());
    }

    /* ============================================================
     *  下载 / 预览
     * ============================================================ */

    @GetMapping("/doc/{docId}/download")
    @ApiOperation("下载文档（文档中心不可达时回退到本地存储）")
    public ResponseEntity<Resource> download(@PathVariable String docId) {
        DocCenterService.DownloadedFile f;
        boolean fallback = false;
        Exception cause = null;
        try {
            f = documentService.download(docId);
        } catch (Exception e) {
            cause = e;
            f = loadLocalFallback(docId, e);
            fallback = true;
        }
        if (f == null) {
            return failResponse(docId, "下载", cause);
        }
        // 回退时文件名/类型从库里的文档记录取（本地 .meta 可能缺失）
        String fileName = notBlank(f.getFileName()) ? f.getFileName() : docFileName(docId);
        try {
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()).replace("+", "%20");
            return ResponseEntity.ok()
                    .contentType(resolveMediaType(fileName, f.getContentType()))
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded)
                    .header("X-Data-Source", fallback ? "local-fallback" : "doc-center")
                    .body(new ByteArrayResource(f.getContent()));
        } catch (Exception e) {
            log.error("下载文档失败，docId={}", docId, e);
            return ResponseEntity.status(500).build();
        }
    }

    /**
     * 预览：直接把文件字节流回给前端。
     * pdf / 图片由浏览器原生渲染；docx 由前端 docx-preview 渲染（不依赖 Word/Office 服务）。
     * 响应头带 {@code X-File-Name}，前端解码后可显示中文文件名。
     */
    @GetMapping("/doc/{docId}/preview")
    @ApiOperation("预览文档（返回原始字节流，文档中心不可达时回退到本地存储）")
    public ResponseEntity<Resource> preview(@PathVariable String docId) {
        DocCenterService.DownloadedFile f;
        boolean fallback = false;
        Exception cause = null;
        try {
            f = documentService.download(docId);
        } catch (Exception e) {
            cause = e;
            f = loadLocalFallback(docId, e);
            fallback = true;
        }
        if (f == null) {
            return failResponse(docId, "预览", cause);
        }
        String fileName = notBlank(f.getFileName()) ? f.getFileName() : docFileName(docId);
        try {
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()).replace("+", "%20");
            return ResponseEntity.ok()
                    .contentType(resolveMediaType(fileName, f.getContentType()))
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + encoded)
                    .header("X-File-Name", encoded)
                    .header("X-Data-Source", fallback ? "local-fallback" : "doc-center")
                    .body(new ByteArrayResource(f.getContent()));
        } catch (Exception e) {
            log.error("预览文档失败，docId={}", docId, e);
            return ResponseEntity.status(500).build();
        }
    }

    /* ============================================================
     *  降级：文档中心不可达时从本地存储兜底
     * ============================================================ */

    /**
     * 文档中心不可达（内网未连通 / 网络抖动）时，尝试从 {@code doc-center.localStoreDir}
     * 里取出同一份文件。
     *
     * <p>为什么需要：本地连不上 {@code zt.prd.hbyt.petrochina} 时，之前只能返回
     * 500 空响应体，前端只看到「Request failed with status code 500」，
     * 无法判断是网络问题还是文件不存在，整条「智能体自动提取」流程直接断掉。
     * 现在只要本机还留着这份文件（mock 上传或历史缓存）就照常返回，并在响应头
     * 打上 {@code X-Data-Source: local-fallback} 便于排查。
     *
     * @return 本地找到了就返回文件，找不到返回 {@code null}（调用方走 500 + 可读文案）
     */
    private DocCenterService.DownloadedFile loadLocalFallback(String docId, Exception cause) {
        log.warn("文档中心获取失败，尝试本地兜底，docId={}，原因：{}", docId, cause.getMessage());
        try {
            // 本地缓存目录（doc-center.localStoreDir）里的文件是以 **fileId** 命名的，
            // 而这里入参是文档记录主键 docId（WD_xxx）。直接用 docId 去查永远查不到，
            // 所以先按 fileId 找，再退回 docId（兼容早期直接用 docId 存的文件）。
            DocCenterService.DownloadedFile f = null;
            String fileId = docFileId(docId);
            if (notBlank(fileId)) {
                f = docCenterService.downloadLocal(fileId);
                if (f != null) {
                    log.info("[fallback] 已从本地存储取到文件 docId={} fileId={}，{} 字节",
                            docId, fileId, f.getContent().length);
                }
            }
            if (f == null) {
                f = docCenterService.downloadLocal(docId);
                if (f != null) {
                    log.info("[fallback] 已从本地存储取到文件（按 docId）docId={}，{} 字节",
                            docId, f.getContent().length);
                }
            }
            // 2026-11-14 新增第四层兜底：按**原始文件名**再找一次。
            // 本机调试时最常见的困境是「库里的 fileId 是历史上传时存的（可能是 32 位 hex、
            // 甚至文档中心侧已 404），而本地目录里明明有同名文件，只是 id 对不上」。
            // 只按 id 找就永远找不到 → 用户看到「下载失败」，以为功能坏了。
            // 按名字找到同一份文档即可照常解析，保证本机能把功能跑通。
            if (f == null) {
                String fileName = docFileName(docId);
                if (notBlank(fileName) && !fileName.equals(docId)) {
                    f = docCenterService.downloadLocalByName(fileName);
                    if (f != null) {
                        log.info("[fallback] 已按文件名「{}」从本地存储取到文件 docId={}，{} 字节",
                                fileName, docId, f.getContent().length);
                    }
                }
            }
            if (f == null) {
                log.warn("[fallback] 本地存储中也没有 docId={} fileId={}", docId, fileId);
            }
            return f;
        } catch (Exception e) {
            log.warn("[fallback] 本地兜底失败 docId={}：{}", docId, e.getMessage());
            return null;
        }
    }

    /** 从库里的文档记录取文档中心 fileId（本地缓存文件以它命名） */
    private String docFileId(String docId) {
        try {
            WbWellDoc d = documentService.get(docId);
            if (d != null && notBlank(d.getFileId())) {
                return d.getFileId();
            }
        } catch (Exception ignore) {
            // 查库失败按「无 fileId」处理，走 docId 兜底
        }
        return null;
    }

    /**
     * 兜底失败时的响应：带可读中文提示，并**附上真实原因**。
     *
     * <p><b>2026-11-10 修正</b>：原来无论什么异常都固定输出「文档中心不可达」，
     * 而线上真实原因是「文档中心返回 404 文件不存在」（fileId 取错）。
     * 文案指向网络，把排查方向彻底带偏 —— 现场反复检查网络、反复重新上传都无效。
     * 现在按异常分三类，把 {@link DocCenterService#rootMessage} 一并回给用户：
     * <ul>
     *   <li>网络层不可达 → 提示检查网络</li>
     *   <li>文档中心明确拒绝（404 等）→ 提示重新上传</li>
     *   <li>其它 → 原样给出底层原因，便于直接定位</li>
     * </ul>
     */
    private ResponseEntity<Resource> failResponse(String docId, String action, Exception cause) {
        String reason = cause == null ? null : DocCenterService.rootMessage(cause);
        String hint;
        if (cause != null && DocCenterService.isUnreachable(cause)) {
            hint = "网络不可达。请确认与文档中心的网络连通后重试。";
        } else if (reason != null && (reason.contains("404") || reason.contains("不存在")
                || reason.contains("not exist"))) {
            hint = "文档中心中找不到该文件（存储标识失效），请到「设计文档」中重新上传该文件。";
        } else if (reason != null && (reason.contains("401") || reason.contains("403"))) {
            hint = "文档中心鉴权失败，请联系运维检查客户端凭据。";
        } else {
            hint = "请在「设计文档」中重新上传该文件；若反复失败请联系运维。";
        }
        String msg = "无法" + action + "文档（docId=" + docId + "）。" + hint
                + (reason == null ? "" : "\n原因：" + reason);
        log.warn("{}文档失败，docId={}，原因：{}", action, docId, reason, cause);
        return ResponseEntity.status(500)
                .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                .body(new ByteArrayResource(msg.getBytes(StandardCharsets.UTF_8)));
    }

    /** 从库里的文档记录取原始文件名（兜底时 .meta 可能不存在） */
    private String docFileName(String docId) {
        try {
            WbWellDoc d = documentService.get(docId);
            if (d != null && notBlank(d.getFileName())) {
                return d.getFileName();
            }
        } catch (Exception ignore) {
            // 查库失败不影响下载，退化成 docId
        }
        return docId;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    /* ============================================================
     *  删除
     * ============================================================ */

    @DeleteMapping("/doc/{docId}")
    @ApiOperation("逻辑删除文档（不删文档中心文件）")
    public ApiResponse<Void> delete(@PathVariable String docId,
                                    @RequestParam(required = false) String userId) {
        try {
            documentService.delete(docId, userId);
            return ApiResponse.success();
        } catch (Exception e) {
            log.error("删除文档失败，docId={}", docId, e);
            return ApiResponse.error(e.getMessage());
        }
    }

    /* ============================================================
     *  本地调试：不依赖文档中心也能拿到文件
     * ============================================================ */

    /**
     * 列出本地降级目录里可用的文件。
     *
     * <p><b>用途</b>：本机连不上文档中心（或连得上但 S3 对象存储不通）时，
     * 先调这个看看「手上还有哪些文件能用」，拿到 fileId 或 fileName 后
     * 直接喂给解析/生成链路，不必等网络恢复。
     */
    @GetMapping("/doc/local/list")
    @ApiOperation("列出本地降级存储中的文件（本机调试用）")
    public ApiResponse<Map<String, Object>> listLocal() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("localStoreDir", docCenterProperties.getLocalStoreDir());
        data.put("fallbackOnUnreachable", docCenterProperties.isFallbackOnUnreachable());
        data.put("mock", docCenterProperties.isMock());
        // 2026-11-21：真实生效的存储模式（已被 profile / storage-mode 修正）
        data.put("localMode", docCenterService.isLocalMode());
        data.put("storageMode", docCenterProperties.getStorageMode());
        data.put("files", docCenterService.listLocalFiles());
        return ApiResponse.success(data);
    }

    /**
     * 按<b>原始文件名</b>下载本地存储里的文件（不访问文档中心）。
     *
     * <p><b>为什么不走 {@code /doc/{docId}/download}</b>：那条路要先在业务表里有
     * 一条文档记录、再拿它的 fileId 去本地目录找。本机调试时往往只想
     * 「把这个 docx 丢进解析看看效果」，中间那层数据库记录纯属阻碍。
     * 这里直接用文件名取，取到就能喂给前端。
     *
     * <p>匹配规则见 {@link DocCenterService#downloadLocalByName}：精确 → 忽略大小写 →
     * 片段包含 → 当作 fileId/磁盘文件名。命中多份时不猜，返回 409 让调用方用 fileId 指定。
     */
    @GetMapping("/doc/local/download")
    @ApiOperation("按原始文件名从本地存储取文件（本机调试用）")
    public ResponseEntity<Resource> downloadLocalByName(
            @ApiParam("原始文件名 / 文件名片段 / fileId") @RequestParam("name") String name) {
        DocCenterService.LocalNameHit hit;
        try {
            hit = docCenterService.resolveLocalByName(name);
        } catch (Exception e) {
            log.warn("按名称取本地文件失败，name={}", name, e);
            return ResponseEntity.status(500)
                    .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                    .body(new ByteArrayResource(("读取本地文件失败：" + e.getMessage())
                            .getBytes(StandardCharsets.UTF_8)));
        }
        if (hit == null || !hit.unique || hit.file == null) {
            // 分两种情况给提示：命中多份（要用户选）vs 一份都没有（要用户改关键词）。
            // 混成一句「找不到」会让人以为文件丢了，实际是同名多份。
            List<Map<String, Object>> cands = hit == null ? null : hit.candidates;
            if (cands != null && !cands.isEmpty()) {
                StringBuilder sb = new StringBuilder("「").append(name)
                        .append("」在本地存储中命中 ").append(cands.size())
                        .append(" 份同名文件，无法自动判断用哪一个。请改用 fileId 精确指定：\n");
                for (Map<String, Object> c : cands) {
                    sb.append("  - fileId=").append(c.get("fileId"))
                            .append("  ").append(c.get("fileName"))
                            .append("  ").append(c.getOrDefault("size", "?"))
                            .append("B  ").append(c.getOrDefault("modifiedAt", ""))
                            .append("\n");
                }
                return ResponseEntity.status(409)
                        .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                        .body(new ByteArrayResource(sb.toString().getBytes(StandardCharsets.UTF_8)));
            }
            String msg = "本地存储中找不到「" + name + "」。\n"
                    + "请先调用 /doc/local/list 查看可用文件，或用更短的片段重试。";
            return ResponseEntity.status(404)
                    .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                    .body(new ByteArrayResource(msg.getBytes(StandardCharsets.UTF_8)));
        }
        try {
            String fileName = notBlank(hit.file.getFileName()) ? hit.file.getFileName() : name;
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()).replace("+", "%20");
            return ResponseEntity.ok()
                    .contentType(resolveMediaType(fileName, hit.file.getContentType()))
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded)
                    .header("X-Data-Source", "local-store")
                    .body(new ByteArrayResource(hit.file.getContent()));
        } catch (Exception e) {
            log.error("按名称下载本地文件失败，name={}", name, e);
            return ResponseEntity.status(500).build();
        }
    }

    /* ============================================================
     *  自检
     * ============================================================ */

    @GetMapping("/doc/status")
    @ApiOperation("文档中心连通性自检")
    public ApiResponse<Map<String, Object>> status() {
        Map<String, Object> data = docCenterService.describe();
        data.put("enabled", docCenterProperties.isEnabled());
        // 本地调试关键三项：降级开关是否打开、降级目录在哪、目录里有多少可用文件
        data.put("fallbackOnUnreachable", docCenterProperties.isFallbackOnUnreachable());
        data.put("localStoreDir", docCenterProperties.getLocalStoreDir());
        try {
            data.put("localFileCount", docCenterService.listLocalFiles().size());
        } catch (Exception ignore) {
            data.put("localFileCount", -1);
        }
        data.put("docTypes", documentService.docTypeOptions());
        try {
            // 2026-11-21：改用 isLocalMode()。只判 isMock() 会有个坑 ——
            // 配成 storage-mode=local 时 isMock() 仍是 false，探活会真的去请求
            // 文档中心 token，本机必然失败，界面上报「文档中心不可访问」，
            // 与「当前就是本地模式、根本不需要访问」的事实矛盾。
            if (docCenterService.isLocalMode()) {
                data.put("reachable", true);
                data.put("message", "本地存储模式，文件落本地磁盘 " + docCenterProperties.getLocalStoreDir()
                        + "，未访问文档中心");
            } else {
                docCenterService.getAccessToken();
                data.put("reachable", true);
                data.put("message", "文档中心可访问，token 获取成功");
            }
        } catch (Exception e) {
            data.put("reachable", false);
            data.put("message", "文档中心不可访问：" + e.getMessage());
        }
        return ApiResponse.success(data);
    }

    /* ============================================================
     *  内部方法
     * ============================================================ */

    private MediaType resolveMediaType(String fileName, MediaType fallback) {
        // 扩展名优先：客户端常把 docx 报成 application/octet-stream，
        // 若沿用会让浏览器无法识别（pdf 内嵌预览直接失败）。
        MediaType byExt = mediaTypeOfExt(fileName);
        if (byExt != null) {
            return byExt;
        }
        if (fallback != null && fallback.isConcrete()) {
            return fallback;
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    private MediaType mediaTypeOfExt(String fileName) {
        String ext = "";
        int idx = fileName == null ? -1 : fileName.lastIndexOf('.');
        if (idx >= 0) {
            ext = fileName.substring(idx + 1).toLowerCase();
        }
        switch (ext) {
            case "pdf":
                return MediaType.APPLICATION_PDF;
            case "docx":
                return MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
            case "doc":
                return MediaType.parseMediaType("application/msword");
            case "xlsx":
                return MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            case "png":
                return MediaType.IMAGE_PNG;
            case "jpg":
            case "jpeg":
                return MediaType.IMAGE_JPEG;
            case "gif":
                return MediaType.IMAGE_GIF;
            case "txt":
                return MediaType.TEXT_PLAIN;
            default:
                return null;
        }
    }
}
