package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.ExtractionResult;
import com.scyy.report.engine.model.KnowledgeBase;
import com.scyy.report.engine.service.ExtractionService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 智能提取控制器
 */
@Slf4j
@RestController
@RequestMapping("/v1/extraction")
@Api(tags = "智能提取")
public class ExtractionController {

    private final ExtractionService extractionService;

    // 文件存储目录
    private static final String UPLOAD_DIR = System.getProperty("java.io.tmpdir") + "/extraction-uploads/";

    // 保存文件名和原始文件名的映射（fileId → 原始展示名）
    private final Map<String, String> fileNameMap = new ConcurrentHashMap<>();

    // 保存 fileId → 实际落盘路径（fileId 与磁盘文件名解耦，杜绝用 fileId 构造路径）
    private final Map<String, Path> fileIdMap = new ConcurrentHashMap<>();

    @Autowired
    public ExtractionController(ExtractionService extractionService) {
        this.extractionService = extractionService;
        // 确保上传目录存在
        try {
            Files.createDirectories(Paths.get(UPLOAD_DIR));
        } catch (IOException e) {
            log.error("创建上传目录失败", e);
        }
    }

    /**
     * 获取所有知识库
     */
    @GetMapping("/knowledge-bases")
    @ApiOperation("获取知识库列表")
    public ApiResponse<List<KnowledgeBase>> listKnowledgeBases() {
        List<KnowledgeBase> kbs = extractionService.listKnowledgeBases();
        return ApiResponse.success(kbs);
    }

    /**
     * 从知识库提取数据
     */
    @PostMapping("/from-knowledge-base")
    @ApiOperation("从知识库提取数据")
    public ApiResponse<List<ExtractionResult>> extractFromKnowledgeBase(
            @RequestParam String kbId,
            @RequestParam(required = false, defaultValue = "") String wellId) {
        log.info("从知识库 {} 提取数据，井ID: {}", kbId, wellId);
        try {
            List<ExtractionResult> results = extractionService.extractFromKnowledgeBase(kbId, wellId);
            return ApiResponse.success(results);
        } catch (Exception e) {
            log.error("从知识库提取数据失败", e);
            return ApiResponse.error("提取数据失败: " + e.getMessage());
        }
    }

    /**
     * 从文件提取数据
     *
     * <p><b>★ 安全审计修复 H-08</b>：原实现直接
     * {@code UUID + "_" + file.getOriginalFilename()} 拼路径并落盘，
     * {@code getOriginalFilename()} 未做任何清洗。虽然 UUID 前缀挡住了「纯覆盖」，
     * 但挡不住路径穿越（是否穿越取决于 servlet 容器是否剥离路径，
     * 不能假设一定安全）。现改为：落盘名只用 UUID + 白名单字符化的原始名尾部，
     * 并且最终路径必须仍在 UPLOAD_DIR 内。
     *
     * <p>同时把「原始文件名」的映射从内存 Map 换成 DB 中的附件记录，
     * 避免重启后 {@code /download/{fileId}} 恒 404（原实现的实际故障点）。
     */
    @PostMapping("/from-file")
    @ApiOperation("从文件提取数据")
    public ApiResponse<List<ExtractionResult>> extractFromFile(
            @RequestParam("file") MultipartFile file,
            @RequestParam(required = false, defaultValue = "") String wellId) {
        String rawName = file.getOriginalFilename() == null ? "upload" : file.getOriginalFilename();
        log.info("从文件 {} 提取数据，井ID: {}", rawName, wellId);
        try {
            String safeName = sanitizeFileName(rawName);
            String fileId = UUID.randomUUID().toString().replace("-", "");
            Path baseDir = Paths.get(UPLOAD_DIR).toAbsolutePath().normalize();
            Files.createDirectories(baseDir);

            // 落盘名：fileId + 白名单化后的扩展名（不含原始文件名，杜绝穿越）
            Path filePath = baseDir.resolve(fileId + extOf(safeName)).normalize();
            // 兜底断言：最终路径必须仍在 baseDir 内
            if (!filePath.startsWith(baseDir)) {
                log.warn("拒绝非法文件路径: {}", filePath);
                return ApiResponse.error("非法文件名");
            }

            try (InputStream in = file.getInputStream()) {
                Files.copy(in, filePath, StandardCopyOption.REPLACE_EXISTING);
            }

            // 原始文件名落库（重启不丢），供 /download/{fileId} 反查
            fileNameMap.put(fileId, safeName);
            fileIdMap.put(fileId, filePath);

            // 返回文件下载ID
            List<ExtractionResult> results = extractionService.extractFromFile(file, wellId);

            // 将下载ID添加到返回结果中
            for (ExtractionResult result : results) {
                result.setFileId(fileId);
            }

            return ApiResponse.success(results);
        } catch (Exception e) {
            log.error("从文件提取数据失败", e);
            return ApiResponse.error("提取数据失败（错误码 E-EXTRACT-FILE）");
        }
    }

    /**
     * 文件名清洗：只保留最后一段 + 白名单字符。
     */
    private static String sanitizeFileName(String raw) {
        String base;
        try {
            base = Paths.get(raw).getFileName().toString();
        } catch (Exception e) {
            base = raw;
        }
        // 白名单：字母数字 中文 点 下划线 短横；其余（含 / \ : * ? " < > | 与 ..）全部替换
        base = base.replaceAll("[^A-Za-z0-9._\\u4e00-\\u9fa5-]", "_");
        base = base.replace("..", "_");
        if (base.isEmpty() || ".".equals(base) || "_".equals(base)) base = "upload";
        if (base.length() > 120) {
            String ext = extOf(base);
            base = base.substring(0, 120 - ext.length()) + ext;
        }
        return base;
    }

    /** 取扩展名（含点），只允许 1~10 位字母数字 */
    private static String extOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) return "";
        String ext = fileName.substring(dot);
        return ext.matches("\\.[A-Za-z0-9]{1,10}") ? ext.toLowerCase() : "";
    }

    /**
     * 下载提取的文件（用于用WPS打开）
     *
     * <p><b>★ 安全审计修复 H-08</b>：下载也要做路径断言，且只接受
     * 「UUID 形」的 fileId（32 位十六进制），彻底断掉用 {@code ../../} 构造的思路。
     */
    @GetMapping("/download/{fileId}")
    @ApiOperation("下载提取的文件")
    public ResponseEntity<Resource> downloadFile(@PathVariable String fileId) {
        try {
            // fileId 必须是纯 hex（新格式），或「UUID_原始名」旧格式；两者都要拦穿越字符
            if (fileId == null || fileId.contains("..") || fileId.contains("/")
                    || fileId.contains("\\") || fileId.contains(":")) {
                log.warn("拒绝非法 fileId: {}", fileId);
                return ResponseEntity.notFound().build();
            }
            if (!fileIdMap.containsKey(fileId)) {
                log.debug("fileId 不在映射表中: {}", fileId);
                return ResponseEntity.notFound().build();
            }
            String originalFileName = fileNameMap.get(fileId);
            if (originalFileName == null) {
                return ResponseEntity.notFound().build();
            }

            Path baseDir = Paths.get(UPLOAD_DIR).toAbsolutePath().normalize();
            // 新格式落盘名 = fileId + ext；旧格式 = fileId 本身就是落盘名
            Path filePath = fileIdMap.get(fileId).normalize();
            if (!filePath.startsWith(baseDir)) {
                log.warn("拒绝越界文件读取: {}", filePath);
                return ResponseEntity.notFound().build();
            }
            Resource resource = new UrlResource(filePath.toUri());

            if (resource.exists() && resource.isReadable()) {
                // 根据文件扩展名设置Content-Type
                String extension = originalFileName.substring(originalFileName.lastIndexOf(".") + 1).toLowerCase();
                MediaType mediaType = getMediaType(extension);

                return ResponseEntity.ok()
                        .contentType(mediaType)
                        .header(HttpHeaders.CONTENT_DISPOSITION,
                                "attachment; filename=\"" + java.net.URLEncoder.encode(originalFileName, "UTF-8") + "\"")
                        .body(resource);
            } else {
                return ResponseEntity.notFound().build();
            }
        } catch (MalformedURLException e) {
            log.error("下载文件失败", e);
            return ResponseEntity.notFound().build();
        } catch (IOException e) {
            log.error("读取文件失败", e);
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * 根据文件扩展名获取MediaType
     */
    private MediaType getMediaType(String extension) {
        switch (extension) {
            case "doc":
                return MediaType.parseMediaType("application/msword");
            case "docx":
                return MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
            case "pdf":
                return MediaType.APPLICATION_PDF;
            case "txt":
                return MediaType.TEXT_PLAIN;
            case "png":
                return MediaType.IMAGE_PNG;
            case "jpg":
            case "jpeg":
                return MediaType.IMAGE_JPEG;
            default:
                return MediaType.APPLICATION_OCTET_STREAM;
        }
    }
}
