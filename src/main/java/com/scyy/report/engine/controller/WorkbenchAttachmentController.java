package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.WorkbenchAttachment;
import com.scyy.report.engine.service.WorkbenchAttachmentService;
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

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 工作台附件管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/v1/workbench/attachments")
@Api(tags = "工作台附件管理")
public class WorkbenchAttachmentController {

    @Autowired
    private WorkbenchAttachmentService attachmentService;

    /**
     * 上传附件
     */
    @PostMapping
    @ApiOperation("上传附件")
    public ApiResponse<WorkbenchAttachment> upload(
            @ApiParam(value = "附件文件", required = true)
            @RequestParam("file") MultipartFile file,
            @ApiParam(value = "工作台井号 ID", required = true)
            @RequestParam("wbWellId") String wbWellId,
            @ApiParam(value = "附件类型：MSE / CASING_COLLAR / TOTAL_HC / GAMMA / OTHER")
            @RequestParam(value = "attachmentType", required = false) String attachmentType,
            @ApiParam(value = "用户 ID")
            @RequestParam(value = "userId", required = false) String userId) {
        log.info("上传附件: wbWellId={}, type={}, name={}", wbWellId, attachmentType, file.getOriginalFilename());
        try {
            WorkbenchAttachment result = attachmentService.upload(file, wbWellId, attachmentType, userId);
            return ApiResponse.success(result);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("上传附件失败", e);
            return ApiResponse.error("上传附件失败: " + e.getMessage());
        }
    }

    /**
     * 获取井号下附件列表
     */
    @GetMapping("/{wbWellId}")
    @ApiOperation("获取井号下附件列表")
    public ApiResponse<List<WorkbenchAttachment>> listByWell(
            @ApiParam(value = "工作台井号 ID", required = true)
            @PathVariable String wbWellId) {
        List<WorkbenchAttachment> list = attachmentService.listByWell(wbWellId);
        return ApiResponse.success(list);
    }

    /**
     * 删除附件
     */
    @DeleteMapping("/{attachmentId}")
    @ApiOperation("删除附件")
    public ApiResponse<Void> delete(
            @ApiParam(value = "附件 ID", required = true)
            @PathVariable String attachmentId) {
        try {
            attachmentService.delete(attachmentId);
            return ApiResponse.success();
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("删除附件失败", e);
            return ApiResponse.error("删除附件失败: " + e.getMessage());
        }
    }

    /**
     * 下载附件。
     *
     * <p><b>2026-11-17 修正：不再返回空体 500。</b>
     * 旧实现对任何异常都 {@code ResponseEntity.status(500).build()}，
     * 响应体 0 字节 —— 线上附件因容器重建丢失时，用户只看到一个空白错误，
     * 既不知道是「文件没了」还是「网络故障」，也无从反馈。
     * 现在把真实原因带回前端：
     * <ul>
     *   <li>附件不存在/已删除 → 404 + 文案</li>
     *   <li>文件已丢失（需重新上传）→ 404 + 明确提示</li>
     *   <li>其它（文档中心故障等）→ 503 + 原因</li>
     * </ul>
     */
    @GetMapping("/{attachmentId}/download")
    @ApiOperation("下载附件")
    public ResponseEntity<byte[]> download(
            @ApiParam(value = "附件 ID", required = true)
            @PathVariable String attachmentId) {
        try {
            byte[] bytes = attachmentService.download(attachmentId);
            String fileName = attachmentService.getFileName(attachmentId);
            ContentDisposition disposition = ContentDisposition.attachment()
                    .filename(fileName, StandardCharsets.UTF_8)
                    .build();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(bytes);
        } catch (IllegalArgumentException e) {
            return errorBody(404, e.getMessage());
        } catch (RuntimeException e) {
            log.error("下载附件失败: attachmentId={}", attachmentId, e);
            String msg = e.getMessage() == null ? "附件下载失败" : e.getMessage();
            // 「文件已丢失」属数据问题，给 404 让前端提示重新上传；其余按服务不可用 503
            int status = msg.contains("已丢失") ? 404 : 503;
            return errorBody(status, msg);
        } catch (Exception e) {
            log.error("下载附件失败: attachmentId={}", attachmentId, e);
            return errorBody(500, "附件下载失败：" + e.getMessage());
        }
    }

    /** 统一错误响应：带上 UTF-8 纯文本原因，前端可直接展示给用户 */
    private static ResponseEntity<byte[]> errorBody(int status, String message) {
        String msg = message == null || message.trim().isEmpty() ? "附件下载失败" : message;
        return ResponseEntity.status(status)
                .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                .body(msg.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 按类型获取最新附件
     */
    @GetMapping("/{wbWellId}/{attachmentType}")
    @ApiOperation("按类型获取最新附件")
    public ApiResponse<WorkbenchAttachment> findByType(
            @ApiParam(value = "工作台井号 ID", required = true)
            @PathVariable String wbWellId,
            @ApiParam(value = "附件类型", required = true)
            @PathVariable String attachmentType) {
        WorkbenchAttachment att = attachmentService.findByType(wbWellId, attachmentType);
        return ApiResponse.success(att);
    }
}
