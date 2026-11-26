package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.service.AnnotationService;
import com.scyy.report.engine.service.FracturingDesignAgent;
import com.scyy.report.engine.service.KnowledgeQaService;
import com.scyy.report.engine.service.LLMService;
import com.scyy.report.engine.service.RagFlowService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RagFlow 知识库 控制器。
 *
 * <p>把 RagFlow 的「压裂知识库」接进工作台：文件上传 → 文档列表 → 在线预览 →
 * 直接以库里的文件为源做压裂设计文档生成。
 *
 * <p>接口一览：
 * <ul>
 *   <li>{@code GET    /v1/ragflow/datasets}                        知识库列表</li>
 *   <li>{@code GET    /v1/ragflow/workbench/dataset}                工作台默认知识库（压裂知识库）</li>
 *   <li>{@code GET    /v1/ragflow/datasets/{ds}/documents}          文档列表</li>
 *   <li>{@code POST   /v1/ragflow/datasets/{ds}/documents}          上传文档</li>
 *   <li>{@code GET    /v1/ragflow/datasets/{ds}/documents/{doc}}    下载原始文件</li>
 *   <li>{@code GET    /v1/ragflow/datasets/{ds}/documents/{doc}/preview}  在线预览（转 HTML）</li>
 *   <li>{@code POST   /v1/ragflow/datasets/{ds}/documents/{doc}/generate} 用库内文件生成压裂设计</li>
 *   <li>{@code DELETE /v1/ragflow/datasets/{ds}/documents}          删除文档</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/v1/ragflow")
@Api(tags = "RagFlow 知识库")
public class RagFlowController {

    @Autowired
    private RagFlowService ragFlowService;

    @Autowired
    private AnnotationService annotationService;

    @Autowired
    private FracturingDesignAgent designAgent;

    @Autowired
    private KnowledgeQaService knowledgeQaService;

    @Autowired
    private LLMService llmService;

    /* ============================================================
     *  知识库
     * ============================================================ */

    @GetMapping("/datasets")
    @ApiOperation("知识库列表")
    public ApiResponse<List<Map<String, Object>>> datasets() {
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            for (RagFlowService.RagDataset d : ragFlowService.listDatasets()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", d.getId());
                m.put("name", d.getName());
                m.put("documentCount", d.getDocumentCount());
                m.put("chunkCount", d.getChunkCount());
                m.put("owner", d.getOwner());
                m.put("createDate", d.getCreateDate());
                m.put("updateDate", d.getUpdateDate());
                out.add(m);
            }
            return ApiResponse.success(out);
        } catch (Exception e) {
            log.error("读取 RagFlow 知识库列表失败", e);
            return ApiResponse.error("读取 RagFlow 知识库列表失败: " + e.getMessage());
        }
    }

    @GetMapping("/workbench/dataset")
    @ApiOperation("工作台默认知识库（压裂知识库）")
    public ApiResponse<Map<String, Object>> workbenchDataset() {
        try {
            String dsId = ragFlowService.resolveWorkbenchDatasetId();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("datasetId", dsId);
            for (RagFlowService.RagDataset d : ragFlowService.listDatasets()) {
                if (dsId.equals(d.getId())) {
                    m.put("name", d.getName());
                    m.put("documentCount", d.getDocumentCount());
                    break;
                }
            }
            return ApiResponse.success(m);
        } catch (Exception e) {
            log.error("解析工作台默认知识库失败", e);
            return ApiResponse.error("解析工作台默认知识库失败: " + e.getMessage());
        }
    }

    /* ============================================================
     *  文档
     * ============================================================ */

    @GetMapping("/datasets/{datasetId}/documents")
    @ApiOperation("知识库文档列表")
    public ApiResponse<Map<String, Object>> documents(
            @ApiParam("知识库 ID") @PathVariable String datasetId,
            @ApiParam("页码") @RequestParam(value = "page", defaultValue = "1") int page,
            @ApiParam("每页条数") @RequestParam(value = "pageSize", defaultValue = "50") int pageSize) {
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            for (RagFlowService.RagDocument d : ragFlowService.listDocuments(datasetId, page, pageSize)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", d.getId());
                m.put("name", d.getName());
                m.put("location", d.getLocation());
                m.put("size", d.getSize());
                m.put("suffix", d.getSuffix());
                m.put("run", d.getRun());
                m.put("chunkCount", d.getChunkCount());
                m.put("createDate", d.getCreateDate());
                m.put("updateDate", d.getUpdateDate());
                m.put("datasetId", d.getDatasetId());
                out.add(m);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("total", ragFlowService.countDocuments(datasetId));
            data.put("page", page);
            data.put("pageSize", pageSize);
            data.put("list", out);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("读取 RagFlow 文档列表失败", e);
            return ApiResponse.error("读取 RagFlow 文档列表失败: " + e.getMessage());
        }
    }

    @PostMapping("/datasets/{datasetId}/documents")
    @ApiOperation("上传文档到知识库")
    public ApiResponse<Map<String, Object>> upload(
            @ApiParam("知识库 ID") @PathVariable String datasetId,
            @ApiParam(value = "文档文件", required = true) @RequestParam("file") MultipartFile file) {
        try {
            log.info("上传到 RagFlow 知识库 {}: {}", datasetId, file.getOriginalFilename());
            List<String> ids = ragFlowService.uploadDocument(datasetId, file);
            // 新文档进来，本地检索缓存必须失效
            knowledgeQaService.evictCache(datasetId);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ids", ids);
            data.put("fileName", file.getOriginalFilename());
            data.put("size", file.getSize());
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("上传到 RagFlow 失败", e);
            return ApiResponse.error("上传到 RagFlow 失败: " + e.getMessage());
        }
    }

    @GetMapping("/datasets/{datasetId}/documents/{documentId}/download")
    @ApiOperation("下载知识库中的原始文件")
    public ResponseEntity<byte[]> download(
            @ApiParam("知识库 ID") @PathVariable String datasetId,
            @ApiParam("文档 ID") @PathVariable String documentId,
            @ApiParam(value = "文件名", required = false) @RequestParam(required = false) String fileName) {
        try {
            byte[] bytes = ragFlowService.downloadDocument(datasetId, documentId, fileName);
            // 文件名优先级：前端传的 > 服务端记录的真实名 > 文档 ID。
            // 不能只用文档 ID —— 那样下下来的文件没有扩展名，用户双击打不开。
            String name = (fileName == null || fileName.trim().isEmpty())
                    ? ragFlowService.getDocumentFileName(datasetId, documentId)
                    : fileName.trim();
            if (name == null || name.trim().isEmpty()) name = documentId;
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(name, StandardCharsets.UTF_8).build());
            headers.setContentLength(bytes.length);
            return ResponseEntity.ok().headers(headers).body(bytes);
        } catch (Exception e) {
            log.error("下载 RagFlow 文档失败", e);
            return ResponseEntity.status(500).build();
        }
    }

    @GetMapping("/datasets/{datasetId}/documents/{documentId}/preview")
    @ApiOperation("在线预览知识库文档（解析为 HTML）")
    public ApiResponse<Map<String, Object>> preview(
            @ApiParam("知识库 ID") @PathVariable String datasetId,
            @ApiParam("文档 ID") @PathVariable String documentId,
            @ApiParam(value = "文件名", required = false) @RequestParam(required = false) String fileName,
            @ApiParam(value = "井号", required = false) @RequestParam(required = false) String wellName) {
        try {
            byte[] bytes = ragFlowService.downloadDocument(datasetId, documentId, fileName);
            // 文件名不能默认当 .docx：库里还有 txt/pdf 等格式，
            // 硬塞给 OOXML 解析器会抛 "not a valid OOXML"，用户只会看到一句看不懂的英文。
            String name = (fileName == null || fileName.trim().isEmpty())
                    ? ragFlowService.getDocumentFileName(datasetId, documentId)
                    : fileName.trim();
            if (name == null || name.trim().isEmpty()) name = documentId + ".docx";

            Map<String, Object> data = new LinkedHashMap<>();
            String lower = name.toLowerCase();
            if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".csv")) {
                // 纯文本没有 OOXML 结构，直接按文本转义成段落，不必走 Word 解析
                data.put("fileName", name);
                data.put("html", plainTextToHtml(bytes));
                data.put("annotationCount", 0);
                return ApiResponse.success(data);
            }

            AnnotationService.DocumentContent content =
                    annotationService.readDocumentContent(new ByteArrayMultipartFile(name, bytes), wellName);

            data.put("fileName", content.getFileName());
            data.put("html", content.getHtml());
            data.put("annotationCount", content.getAnnotationCount());
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("预览 RagFlow 文档失败", e);
            return ApiResponse.error("预览 RagFlow 文档失败: " + e.getMessage());
        }
    }

    /** 纯文本转 HTML：按空行分段，转义后包进 p 标签，前端 v-html 可直接渲染。 */
    private String plainTextToHtml(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        String text;
        try {
            text = new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            text = new String(bytes, StandardCharsets.ISO_8859_1);
        }
        // UTF-8 解码失败时会留下替换字符，说明这文件可能是 GBK，再兜一次
        if (text.indexOf('\uFFFD') >= 0) {
            try {
                text = new String(bytes, "GBK");
            } catch (Exception ignore) {
                // 保持 UTF-8 结果
            }
        }
        text = text.replace("\r\n", "\n").replace("\r", "\n");
        StringBuilder html = new StringBuilder();
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            html.append("<p>").append(escapeHtml(t)).append("</p>");
        }
        return html.toString();
    }

    private String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    @PostMapping("/datasets/{datasetId}/documents/{documentId}/generate")
    @ApiOperation("直接用知识库中的文档生成压裂设计正文 HTML")
    public ApiResponse<Map<String, Object>> generate(
            @ApiParam("知识库 ID") @PathVariable String datasetId,
            @ApiParam("文档 ID") @PathVariable String documentId,
            @ApiParam(value = "文件名", required = false) @RequestParam(required = false) String fileName,
            @ApiParam(value = "井号", required = false) @RequestParam(required = false) String wellName) {
        try {
            byte[] bytes = ragFlowService.downloadDocument(datasetId, documentId, fileName);
            FracturingDesignAgent.AgentResult r;
            try (InputStream in = new ByteArrayInputStream(bytes)) {
                r = designAgent.generate(in, wellName);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("agentCode", r.agentCode);
            data.put("agentName", r.agentName);
            data.put("version", r.version);
            data.put("wellName", r.wellName);
            data.put("wellGroup", r.wellGroup);
            data.put("targetLayer", r.targetLayer);
            data.put("docTitle", r.docTitle);
            data.put("bodyHtml", r.bodyHtml);
            data.put("bodyLength", r.bodyHtml == null ? 0 : r.bodyHtml.length());
            data.put("coverIcon", r.coverIconBase64);
            data.put("coverIconContentType", r.coverIconContentType);
            data.put("coverIconWidthCm", r.coverIconWidthCm);
            data.put("coverIconHeightCm", r.coverIconHeightCm);
            data.put("fieldReport", r.fieldReport);
            data.put("sectionReport", r.sectionReport);
            data.put("warnings", r.warnings);
            data.put("filledFields", r.filledFields);
            data.put("costMs", r.costMs);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("用 RagFlow 文档生成压裂设计失败", e);
            return ApiResponse.error("用 RagFlow 文档生成压裂设计失败: " + e.getMessage());
        }
    }

    @DeleteMapping("/datasets/{datasetId}/documents")
    @ApiOperation("删除知识库文档")
    public ApiResponse<Map<String, Object>> delete(
            @ApiParam("知识库 ID") @PathVariable String datasetId,
            @ApiParam(value = "文档 ID 列表", required = true) @RequestParam("ids") List<String> ids) {
        try {
            int deleted = ragFlowService.deleteDocuments(datasetId, ids);
            // 文档集变了，问答侧本地检索缓存必须失效，否则会答旧内容
            knowledgeQaService.evictCache(datasetId);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("deleted", deleted);
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("删除 RagFlow 文档失败", e);
            return ApiResponse.error("删除 RagFlow 文档失败: " + e.getMessage());
        }
    }

    /* ============================================================
     *  智能问答
     * ============================================================ */

    /**
     * 知识库智能问答（一次问一次答）。
     *
     * <p>请求体 JSON：
     * <pre>
     * {
     *   "datasetId": "39b974aa...",     // 可空，空则用工作台默认知识库
     *   "question":  "胍胶体系加量是多少",
     *   "history":   [{"role":"user","content":"..."},{"role":"assistant","content":"..."}]
     * }
     * </pre>
     *
     * <p>返回：{@code answer} + {@code references}（命中片段，含来源文档名与相似度）。
     */
    @PostMapping("/qa/ask")
    @ApiOperation("知识库智能问答")
    public ApiResponse<Map<String, Object>> ask(@RequestBody Map<String, Object> body) {
        try {
            String datasetId = body == null ? null : str(body.get("datasetId"));
            String question = body == null ? null : str(body.get("question"));
            if (question == null || question.trim().isEmpty()) {
                return ApiResponse.error("问题不能为空");
            }
            List<Map<String, String>> history = new ArrayList<>();
            Object h = body.get("history");
            if (h instanceof List) {
                for (Object o : (List<?>) h) {
                    if (!(o instanceof Map)) continue;
                    Map<?, ?> m = (Map<?, ?>) o;
                    Map<String, String> item = new LinkedHashMap<>();
                    item.put("role", str(m.get("role")));
                    item.put("content", str(m.get("content")));
                    history.add(item);
                }
            }
            return ApiResponse.success(knowledgeQaService.ask(
                    datasetId, question, history, boolVal(body.get("allDatasets"))));
        } catch (Exception e) {
            log.error("知识库问答失败", e);
            return ApiResponse.error("知识库问答失败: " + e.getMessage());
        }
    }

    /**
     * 推荐问题（按知识库真实内容动态生成，替代前端硬编码示例问题）。
     *
     * <p>参数：{@code datasetId}（可空）、{@code allDatasets}（true = 跨全部库）、{@code limit}（默认 4）。
     * 返回：{@code {questions: [...], datasetName, scopeCount}}。
     */
    @GetMapping("/qa/suggestions")
    @ApiOperation("知识库推荐问题（按真实内容生成）")
    public ApiResponse<Map<String, Object>> qaSuggestions(
            @RequestParam(required = false) String datasetId,
            @RequestParam(defaultValue = "false") boolean allDatasets,
            @RequestParam(defaultValue = "4") int limit) {
        Map<String, Object> data = new LinkedHashMap<>();
        try {
            data.put("questions", knowledgeQaService.suggestQuestions(datasetId, allDatasets, limit));
        } catch (Exception e) {
            log.warn("生成推荐问题失败，返回空列表: {}", e.getMessage());
            data.put("questions", java.util.Collections.emptyList());
            data.put("error", e.getMessage());
        }
        return ApiResponse.success(data);
    }

    /** 知识库问答可用性探针（前端据此决定是否显示入口/提示语） */
    @GetMapping("/qa/health")
    @ApiOperation("知识库问答可用性")
    public ApiResponse<Map<String, Object>> qaHealth() {
        Map<String, Object> data = new LinkedHashMap<>();
        boolean ragOk = false;
        String ragMsg = null;
        String dsId = null;
        try {
            dsId = ragFlowService.resolveWorkbenchDatasetId();
            ragOk = true;
        } catch (Exception e) {
            ragMsg = e.getMessage();
        }
        data.put("ragflowReachable", ragOk);
        data.put("ragflowMessage", ragMsg);
        data.put("datasetId", dsId);
        data.put("vectorRetrieval", ragFlowService.isVectorRetrievalEnabled());
        data.put("llmEnabled", llmService.isEnabled());
        data.put("ready", ragOk && llmService.isEnabled());
        return ApiResponse.success(data);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /** 宽松布尔解析：前端可能传 true / "true" / 1 */
    private static boolean boolVal(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean) return (Boolean) o;
        String s = String.valueOf(o).trim();
        return "true".equalsIgnoreCase(s) || "1".equals(s) || "yes".equalsIgnoreCase(s);
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    /**
     * 内存里的 MultipartFile 实现 —— 把从 RagFlow 下载的字节包装成
     * {@link MultipartFile}，好让 {@link AnnotationService#readDocumentContent}
     * 这类只接受 MultipartFile 的既有服务直接复用。
     */
    static class ByteArrayMultipartFile implements MultipartFile {
        private final String name;
        private final byte[] content;

        ByteArrayMultipartFile(String name, byte[] content) {
            this.name = name;
            this.content = content == null ? new byte[0] : content;
        }

        @Override public String getName() { return "file"; }
        @Override public String getOriginalFilename() { return name; }
        @Override public String getContentType() { return "application/octet-stream"; }
        @Override public boolean isEmpty() { return content.length == 0; }
        @Override public long getSize() { return content.length; }
        @Override public byte[] getBytes() { return content; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(content); }

        @Override
        public void transferTo(File dest) throws IOException {
            try (OutputStream out = new FileOutputStream(dest)) {
                out.write(content);
            }
        }
    }
}
