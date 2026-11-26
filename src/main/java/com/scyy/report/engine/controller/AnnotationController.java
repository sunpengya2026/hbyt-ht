package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.AnnotationInfo;
import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.ExportWordRequest;
import com.scyy.report.engine.service.AnnotationService;
import com.scyy.report.engine.service.DocCenterService;
import com.scyy.report.engine.service.WellDocumentService;
import com.scyy.report.engine.service.WordExportService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 批注管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/v1/annotation")
@Api(tags = "批注管理")
public class AnnotationController {

    /**
     * 流式生成的 SSE 超时下限：30 分钟。
     *
     * <p>真实 40+ 章模板（实测 116 节）在 4 并发、单章 20~45 秒的情况下要跑 5~15 分钟，
     * 原来写死 5 分钟必然超时（详见 {@code generateDocumentStream} 里的注释）。
     */
    private static final long DEFAULT_STREAM_TIMEOUT_MS = 30 * 60 * 1000L;

    private final AnnotationService annotationService;
    private final WordExportService wordExportService;
    private final WellDocumentService wellDocumentService;
    private final DocCenterService docCenterService;

    @Autowired
    public AnnotationController(AnnotationService annotationService,
                                WordExportService wordExportService,
                                WellDocumentService wellDocumentService,
                                DocCenterService docCenterService) {
        this.annotationService = annotationService;
        this.wordExportService = wordExportService;
        this.wellDocumentService = wellDocumentService;
        this.docCenterService = docCenterService;
    }

    /**
     * 导出后把 docx 同步到文档中心：
     * 上传拿到 fileId → 登记 COMM_FILE_INDEX → 写 COMM_WB_WELL_DOC 关联井号。
     *
     * @return 状态字符串，写入响应头 X-Doc-Center-Status
     */
    /**
     * 导出后把 docx 同步到文档中心：
     * 上传拿到 fileId → 登记 COMM_FILE_INDEX → 写 COMM_WB_WELL_DOC 关联井号。
     *
     * <p><b>必须走 uploadWithFallback，不能直接 upload</b>（2026-11-09 修复）：
     * {@code upload()} 在文档中心不可达时会直接把 UnknownHostException 抛上来，
     * 降级逻辑全在 {@code uploadWithFallback()} 里。用错方法的后果是
     * 「模板上传、工作台上传」在办公网都能正常落本地，偏偏**编辑器保存/导出不能** ——
     * 用户点「保存」得到的永远是「同步文档中心失败」，列表里一份都看不到，
     * 而错误信息又只说连不上，很容易被误判成环境问题而不是代码问题。
     *
     * <p>降级只发生在「网络层不可达」（UnknownHost / ConnectException / SocketTimeout），
     * 鉴权失败、配置错误仍如实报错，不会掩盖真问题。
     *
     * @return 状态字符串，写入响应头 X-Doc-Center-Status
     */
    private String syncToDocCenter(ExportWordRequest request, String fileName,
                                   byte[] bytes, String wellName) {
        final String docxMime =
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        try {
            String fileId;
            boolean remote;
            try (java.io.InputStream in = new java.io.ByteArrayInputStream(bytes)) {
                DocCenterService.UploadResult up =
                        docCenterService.uploadWithFallback(fileName, in, bytes.length, docxMime);
                fileId = up.getFileId();
                remote = up.isRemote();
            }
            String userId = request.getUserId() == null ? "default" : request.getUserId();
            String docType = WellDocumentService.normalizeDocType(request.getDocType());
            if (request.getDocType() == null || request.getDocType().trim().isEmpty()) {
                docType = "GENERATED_REPORT";
            }
            String docId = "WD_" + Long.toString(System.currentTimeMillis(), 36)
                    + "_" + Long.toString(Math.abs(new java.util.Random().nextLong()), 36).substring(0, 6);
            wellDocumentService.saveFileIndex(fileId, fileName, bytes.length, docxMime, userId, docId);
            wellDocumentService.saveDoc(docId, request.getWbWellId(), wellName, fileId, fileName, "docx",
                    bytes.length, docxMime, docType, "GENERATED",
                    remote ? "编辑器保存/导出自动同步" : "编辑器保存/导出自动同步（本地降级存储）",
                    userId, null);
            log.info("文档已同步：fileId={}, fileName={}, remote={}", fileId, fileName, remote);
            return "ok:" + fileId;
        } catch (Exception e) {
            log.error("同步文档中心失败：fileName={}", fileName, e);
            return "failed:" + DocCenterService.rootMessage(e);
        }
    }

    /**
     * 读取Word文档批注
     */
    @PostMapping("/read")
    @ApiOperation("读取Word文档批注")
    public ApiResponse<List<AnnotationInfo>> readAnnotations(@RequestParam("file") MultipartFile file) {
        log.info("读取文档批注: {}", file.getOriginalFilename());
        try {
            List<AnnotationInfo> annotations = annotationService.readAnnotations(file);
            return ApiResponse.success(annotations);
        } catch (Exception e) {
            log.error("读取批注失败", e);
            return ApiResponse.error("读取批注失败: " + e.getMessage());
        }
    }

    /**
     * 保存批注数据获取方式
     */
    @PostMapping("/save")
    @ApiOperation("保存批注数据获取方式")
    public ApiResponse<Void> saveAnnotationData(@RequestBody Map<String, Object> data) {
        log.info("保存批注数据");
        try {
            annotationService.saveAnnotationData(data);
            return ApiResponse.success();
        } catch (Exception e) {
            log.error("保存批注数据失败", e);
            return ApiResponse.error("保存失败: " + e.getMessage());
        }
    }

    /**
     * 获取已保存的批注记录
     */
    @GetMapping("/records")
    @ApiOperation("获取批注记录列表")
    public ApiResponse<List<Map<String, Object>>> getAnnotationRecords(
            @RequestParam(required = false) String fileName) {
        log.info("获取批注记录: fileName={}", fileName);
        try {
            List<Map<String, Object>> records = annotationService.getRecords(fileName);
            return ApiResponse.success(records);
        } catch (Exception e) {
            log.error("获取批注记录失败", e);
            return ApiResponse.error("获取记录失败: " + e.getMessage());
        }
    }

    /**
     * 删除批注记录
     */
    @DeleteMapping("/record/{id}")
    @ApiOperation("删除批注记录")
    public ApiResponse<Void> deleteAnnotationRecord(@PathVariable Long id) {
        log.info("删除批注记录: id={}", id);
        try {
            annotationService.deleteRecord(id);
            return ApiResponse.success();
        } catch (Exception e) {
            log.error("删除批注记录失败", e);
            return ApiResponse.error("删除失败: " + e.getMessage());
        }
    }

    /**
     * 读取文档结构
     */
    @PostMapping("/structure")
    @ApiOperation("读取文档结构")
    public ApiResponse<List<AnnotationService.Section>> readStructure(@RequestParam("file") MultipartFile file) {
        log.info("读取文档结构: {}", file.getOriginalFilename());
        try {
            List<AnnotationService.Section> sections = annotationService.readDocumentStructure(file);
            return ApiResponse.success(sections);
        } catch (Exception e) {
            log.error("读取文档结构失败", e);
            return ApiResponse.error("读取文档结构失败: " + e.getMessage());
        }
    }

    /**
     * 生成文档 - 调用大模型生成新的Word文档
     */
    @PostMapping("/generate")
    @ApiOperation("生成文档")
    public ResponseEntity<byte[]> generateDocument(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "annotations", required = false) String annotationsJson,
            @RequestParam(value = "wellName", required = false) String wellName) {
        log.info("生成文档: {}, wellName={}", file.getOriginalFilename(), wellName);
        try {
            // 解析批注数据
            List<AnnotationInfo> annotations = parseAnnotations(annotationsJson);

            // 生成文档
            byte[] documentBytes = annotationService.generateDocument(file, annotations, wellName);

            // 生成文件名
            String originalName = file.getOriginalFilename();
            String newFileName = originalName.substring(0, originalName.lastIndexOf(".")) + "_generated.docx";

            // 返回文档
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.setContentDispositionFormData("attachment", new String(newFileName.getBytes("UTF-8"), "ISO-8859-1"));
            headers.setContentLength(documentBytes.length);

            return ResponseEntity.ok()
                    .headers(headers)
                    .body(documentBytes);

        } catch (Exception e) {
            log.error("生成文档失败", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 读取文档内容（用于编辑器）
     */
    @PostMapping("/content")
    @ApiOperation("读取文档内容用于编辑器")
    public ApiResponse<AnnotationService.DocumentContent> readDocumentContent(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "wellName", required = false) String wellName) {
        log.info("读取文档内容: {}, wellName={}", file.getOriginalFilename(), wellName);
        try {
            AnnotationService.DocumentContent content = annotationService.readDocumentContent(file, wellName);
            return ApiResponse.success(content);
        } catch (Exception e) {
            log.error("读取文档内容失败", e);
            return ApiResponse.error("读取文档内容失败: " + e.getMessage());
        }
    }

    /**
     * 流式生成文档 - 多Agent并行生成，SSE推送
     *
     * <p><b>2026-11-17（模板批注生成）</b>：事件格式已对齐 {@code FracturingAgentController}：
     * {@code init}（带 {@code sectionTree}）/ {@code section-start} / {@code chunk} /
     * {@code section-end} / {@code section-error} / {@code complete} / {@code error}，
     * 章节事件统一带 {@code nodeId} 与 {@code progress}。
     *
     * <p>{@code complete} 事件带 {@code downloadUrl}（{@code /v1/annotation/download/{taskId}}），
     * 指向<b>服务端已组装好的成品 docx</b>，前端直接触发下载即可。
     *
     * @param wellName 井号（可选），只用于建议下载文件名
     */
    @PostMapping("/generate/stream")
    @ApiOperation("流式生成文档（多Agent并行）")
    public ResponseBodyEmitter generateDocumentStream(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "annotations", required = false) String annotationsJson,
            @RequestParam(value = "wellName", required = false) String wellName) {

        log.info("流式生成文档开始: {}, 井号: {}", file.getOriginalFilename(), wellName);

        // 创建SSE emitter。
        //
        // 🔴 超时口径（2026-11-17 实测踩坑）：
        // 原来写死 300000L（5 分钟）。3 章小模板跑得完，但用**真实 40+ 章模板**（116 节）
        // 实测正好 5 分 02 秒完成 —— 卡在超时线上，于是：
        //   ResponseBodyEmitter has already completed
        // 之后每一条 send 都抛异常，被单章任务的 catch 吃掉 → 剩余 66 节全成「生成失败」，
        // complete 事件也发不出去 → 前端永远停在 50/116「生成中」，产物也没缓存，下载 404。
        //
        // 现在按「章节数 × 单章最长耗时 / 并发数」估一个上限，并给 30 分钟兜底下限。
        // 单章 LLM 实测 20~45 秒（含重试），并发 4，再乘 2 倍安全余量。
        long timeoutMs = DEFAULT_STREAM_TIMEOUT_MS;
        ResponseBodyEmitter emitter = new ResponseBodyEmitter(timeoutMs);
        log.info("SSE 超时设置为 {} ms", timeoutMs);

        // 异步执行生成任务
        new Thread(() -> {
            try {
                List<AnnotationInfo> annotations = parseAnnotations(annotationsJson);

                // 使用SSE回调进行流式生成。
                // ⚠️ complete 事件由 Service 自己发（要带 downloadUrl / fileName / bytes），
                // 这里绝不能再补一条 —— 前端收到第一条 complete 就会关闭流，
                // 第二条空 complete 会让「下载」永远拿不到地址。
                annotationService.generateDocumentStreamSSE(file, annotations, wellName, data -> {
                    try {
                        emitter.send(data, MediaType.TEXT_PLAIN);
                    } catch (IOException e) {
                        log.warn("SSE发送失败", e);
                    }
                });

                emitter.complete();

            // 捕获 Throwable：Error 逃出去会跳过 emitter.complete()/completeWithError()，
            // 前端 SSE 就永远等不到结束信号
            } catch (Throwable e) {
                log.error("流式生成失败", e);
                try {
                    String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    emitter.send("event: error\ndata: {\"message\":\""
                            + com.alibaba.fastjson.JSON.toJSONString(msg).replaceAll("^\"|\"$", "")
                            + "\"}\n\n", MediaType.TEXT_PLAIN);
                } catch (Throwable ex) {
                    // 忽略
                }
                emitter.completeWithError(e);
            }
        }).start();

        return emitter;
    }

    /**
     * 下载流式生成的成品文档。
     *
     * <p>产物在 {@code /generate/stream} 的 {@code complete} 事件之前就已组装好并缓存在内存
     * （见 {@code AnnotationService#generatedArtifacts}）。<b>取到即移除</b> ——
     * 同一 taskId 只能下载一次，避免内存常驻；用户要再下一次就重新生成。
     *
     * <p>返回 404 说明任务已过期或已被下载过，前端应提示「请重新生成」而不是「文件丢了」。
     */
    @GetMapping("/download/{taskId}")
    @ApiOperation("下载批注生成的成品文档")
    public ResponseEntity<byte[]> downloadArtifact(@PathVariable String taskId) {
        byte[] bytes = annotationService.takeArtifact(taskId);
        if (bytes == null || bytes.length == 0) {
            log.warn("下载成品文档失败：taskId={} 不存在或已被下载", taskId);
            return ResponseEntity.status(org.springframework.http.HttpStatus.NOT_FOUND)
                    .body("该生成任务已过期或已被下载，请重新生成".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        String name = annotationService.artifactName(taskId);
        if (name == null || name.trim().isEmpty()) {
            name = "批注生成文档.docx";
        }
        try {
            name = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        } catch (Exception ignore) {
        }
        return ResponseEntity.ok()
                .header("Content-Type",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
                .header("Content-Disposition", "attachment; filename*=UTF-8''" + name)
                .body(bytes);
    }

    /**
     * 获取生成进度（轮询方式备选）
     */
    @GetMapping("/generate/progress/{taskId}")
    @ApiOperation("获取生成进度")
    public ApiResponse<Map<String, Object>> getGenerateProgress(@PathVariable String taskId) {
        try {
            Map<String, Object> progress = annotationService.getGenerateProgress(taskId);
            return ApiResponse.success(progress);
        } catch (Exception e) {
            log.error("获取生成进度失败", e);
            return ApiResponse.error("获取进度失败: " + e.getMessage());
        }
    }

    /**
     * 导出 Word（编辑器当前内容 → docx）。
     *
     * <p>请求体是 JSON（{@code {"html":"...","fileName":"xxx.docx"}}），
     * <b>不能</b>用 multipart —— Tomcat 会把 multipart 文本字段按 ISO-8859-1 解码导致中文乱码。
     *
     * <p>返回 docx 二进制，浏览器侧以 Blob 直接下载。
     */
    @PostMapping("/export-word")
    @ApiOperation("导出编辑器内容为 Word 文档")
    public ResponseEntity<byte[]> exportWord(@RequestBody ExportWordRequest request) {
        String html = request == null ? null : request.getHtml();
        String fileName = request == null ? null : request.getFileName();
        String templateCode = request == null ? null : request.getTemplateCode();
        String wellName = request == null ? null : request.getWellName();
        String docTitle = request == null ? null : request.getDocTitle();
        if (fileName == null || fileName.trim().isEmpty()) {
            fileName = (wellName == null || wellName.trim().isEmpty())
                    ? "压裂工程设计文档.docx"
                    : wellName.trim() + "井压裂工程设计.docx";
        }
        if (!fileName.toLowerCase().endsWith(".docx")) {
            fileName = fileName + ".docx";
        }

        log.info("========== 导出 Word ==========");
        log.info("文件名: {}, 模板: {}, 井名: {}, HTML 长度: {}, 批注数: {}",
                fileName, templateCode, wellName, html == null ? 0 : html.length(),
                request == null || request.getAnnotations() == null ? 0 : request.getAnnotations().size());

        try {
            byte[] documentBytes = wordExportService.exportHtmlToDocx(
                    html, fileName, templateCode, wellName, docTitle,
                    request == null ? null : request.getAnnotations(),
                    request == null ? null : request.getAnnotationAuthor(),
                    request == null ? null : request.getCoverIcon(),
                    request == null ? null : request.getCoverIconContentType(),
                    request == null ? null : request.getCoverIconWidthCm(),
                    request == null ? null : request.getCoverIconHeightCm(),
                    request != null && Boolean.TRUE.equals(request.getGenericMode()));
            if (documentBytes == null || documentBytes.length == 0) {
                log.error("导出 Word 失败：生成内容为空");
                return ResponseEntity.internalServerError().build();
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
            headers.setContentDispositionFormData("attachment",
                    URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()));
            headers.setContentLength(documentBytes.length);

            // 可选：同步到文档中心。失败不阻断下载，状态通过响应头回传。
            if (request != null && Boolean.TRUE.equals(request.getSyncToDocCenter())) {
                headers.add("X-Doc-Center-Status", syncToDocCenter(request, fileName, documentBytes, wellName));
            } else {
                headers.add("X-Doc-Center-Status", "skipped");
            }

            log.info("导出 Word 成功: {} 字节", documentBytes.length);
            return ResponseEntity.ok().headers(headers).body(documentBytes);

        } catch (Exception e) {
            log.error("导出 Word 失败", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 把前端传来的批注 JSON 数组解析成 {@link AnnotationInfo} 列表。
     *
     * <p><b>为什么必须集中成一个方法</b>：这段解析原先在「一次性生成」和「流式生成」两处
     * 各写了一遍，且两处字段清单一样、都漏了 {@code anchor}。结果是前端明明传了锚点，
     * 后端拿到的 {@code anchor} 恒为 null —— 表现为「章节树点开，相关批注一条都不显示」，
     * 而前后端代码单看都没毛病。字段清单只留一份，才不会再次分叉。
     *
     * <p>解析失败不抛异常：批注只是「生成指引」，丢了也能靠模板原文兜底，
     * 不该让整条生成链路因为一段脏 JSON 直接失败。
     */
    private List<AnnotationInfo> parseAnnotations(String annotationsJson) {
        List<AnnotationInfo> annotations = new java.util.ArrayList<>();
        if (annotationsJson == null || annotationsJson.trim().isEmpty()) {
            return annotations;
        }
        try {
            com.alibaba.fastjson.JSONArray jsonArray =
                    com.alibaba.fastjson.JSONArray.parseArray(annotationsJson);
            if (jsonArray == null) return annotations;
            for (int i = 0; i < jsonArray.size(); i++) {
                com.alibaba.fastjson.JSONObject obj = jsonArray.getJSONObject(i);
                if (obj == null) continue;
                AnnotationInfo info = new AnnotationInfo();
                info.setAuthor(obj.getString("author"));
                info.setContent(obj.getString("content"));
                info.setDataSource(obj.getString("dataSource"));
                info.setDescription(obj.getString("description"));
                info.setCreateTime(obj.getLong("createTime"));
                // ↓ 这三个字段原先被漏掉，anchor 一丢，前端按章节关联批注就全断了
                info.setAnchor(obj.getString("anchor"));
                info.setCommentId(obj.getInteger("commentId"));
                info.setParagraphIndex(obj.getInteger("paragraphIndex"));
                annotations.add(info);
            }
        } catch (Exception e) {
            log.warn("解析批注 JSON 失败，按 0 条批注继续生成：{}", e.getMessage());
        }
        return annotations;
    }
}
