package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.*;
import com.scyy.report.engine.service.WellService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 报告管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/v1/reports")
@Api(tags = "报告管理")
public class ReportController {

    private final WellService wellService;

    public ReportController(WellService wellService) {
        this.wellService = wellService;
    }

    /**
     * 获取报告列表
     */
    @GetMapping
    @ApiOperation("获取报告列表")
    public ApiResponse<PageResponse<Report>> listReports(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") Integer page,
            @RequestParam(defaultValue = "20") Integer size) {

        List<Report> reports = new ArrayList<>();
        return ApiResponse.success(PageResponse.of(reports, 0L, page, size));
    }

    /**
     * 获取报告详情
     */
    @GetMapping("/{id}")
    @ApiOperation("获取报告详情")
    public ApiResponse<Report> getReport(@PathVariable Long id) {
        Report report = new Report();
        report.setId(id);
        report.setName("马平5井压裂工程设计文档");
        report.setStatus("COMPLETED");
        return ApiResponse.success(report);
    }

    /**
     * 创建报告
     */
    @PostMapping
    @ApiOperation("创建报告")
    public ApiResponse<Report> createReport(@RequestBody Report report) {
        report.setId(System.currentTimeMillis());
        report.setCreateTime(new Date());
        return ApiResponse.success(report);
    }

    /**
     * 更新报告
     */
    @PutMapping("/{id}")
    @ApiOperation("更新报告")
    public ApiResponse<Report> updateReport(@PathVariable Long id, @RequestBody Report report) {
        report.setId(id);
        report.setUpdateTime(new Date());
        return ApiResponse.success(report);
    }

    /**
     * 删除报告
     */
    @DeleteMapping("/{id}")
    @ApiOperation("删除报告")
    public ApiResponse<Void> deleteReport(@PathVariable Long id) {
        return ApiResponse.success();
    }

    /**
     * 复制报告
     */
    @PostMapping("/{id}/duplicate")
    @ApiOperation("复制报告")
    public ApiResponse<Report> duplicateReport(@PathVariable Long id) {
        Report newReport = new Report();
        newReport.setId(System.currentTimeMillis());
        newReport.setName("复制报告");
        return ApiResponse.success(newReport);
    }

    /**
     * 执行报告生成
     */
    @PostMapping("/{id}/execute")
    @ApiOperation("执行报告生成")
    public ApiResponse<Map<String, Object>> executeReport(@PathVariable Long id) {
        Map<String, Object> result = new HashMap<>();
        result.put("sessionId", UUID.randomUUID().toString());
        result.put("status", "RUNNING");
        return ApiResponse.success(result);
    }

    /**
     * 导出报告
     */
    @GetMapping("/{id}/export")
    @ApiOperation("导出报告")
    public ApiResponse<Map<String, String>> exportReport(
            @PathVariable Long id,
            @RequestParam(defaultValue = "DOCX") String format) {
        Map<String, String> result = new HashMap<>();
        result.put("downloadUrl", "/v1/reports/" + id + "/download?format=" + format);
        return ApiResponse.success(result);
    }

    /**
     * 开始文档生成流程
     */
    @PostMapping("/generate/{wellId}")
    @ApiOperation("开始文档生成")
    public ApiResponse<Map<String, Object>> startGeneration(@PathVariable String wellId) {
        log.info("开始为井 {} 生成文档", wellId);

        // 更新井状态
        wellService.updateWellStatus(wellId, "生成中");

        Map<String, Object> result = new HashMap<>();
        result.put("wellId", wellId);
        result.put("status", "STARTED");
        result.put("message", "文档生成已启动");
        result.put("sessionId", UUID.randomUUID().toString());

        return ApiResponse.success(result);
    }

    /**
     * 完成文档生成
     */
    @PostMapping("/complete/{wellId}")
    @ApiOperation("完成文档生成")
    public ApiResponse<Map<String, Object>> completeGeneration(
            @PathVariable String wellId,
            @RequestBody(required = false) Map<String, Object> data) {
        log.info("井 {} 文档生成完成", wellId);

        // 更新井状态
        wellService.updateWellStatus(wellId, "已完成");

        Map<String, Object> result = new HashMap<>();
        result.put("wellId", wellId);
        result.put("status", "COMPLETED");
        result.put("reportId", System.currentTimeMillis());
        result.put("message", "文档生成成功");

        return ApiResponse.success(result);
    }

    /**
     * 获取生成状态
     */
    @GetMapping("/status/{wellId}")
    @ApiOperation("获取生成状态")
    public ApiResponse<Map<String, Object>> getGenerationStatus(@PathVariable String wellId) {
        Well well = wellService.getWellById(wellId);
        Map<String, Object> result = new HashMap<>();
        result.put("wellId", wellId);
        result.put("status", well != null ? well.getStatus() : "未知");
        return ApiResponse.success(result);
    }
}
