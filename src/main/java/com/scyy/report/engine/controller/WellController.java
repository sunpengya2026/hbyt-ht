package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.Well;
import com.scyy.report.engine.service.WellMasterService;
import com.scyy.report.engine.service.WellService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 井管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/v1/wells")
@Api(tags = "井管理")
public class WellController {

    @Autowired
    private WellService wellService;

    @Autowired
    private WellMasterService wellMasterService;

    /**
     * 获取井列表（分页）
     */
    @GetMapping
    @ApiOperation("获取井列表（分页）")
    public ApiResponse<Map<String, Object>> listWells(
            @ApiParam(value = "搜索关键字", required = false)
            @RequestParam(required = false) String keyword,
            @ApiParam(value = "页码", example = "1")
            @RequestParam(defaultValue = "1") int page,
            @ApiParam(value = "每页条数", example = "20")
            @RequestParam(defaultValue = "20") int pageSize) {
        log.info("获取井列表，keyword: {}, page: {}, pageSize: {}", keyword, page, pageSize);
        Map<String, Object> result = wellService.getWellList(keyword, page, pageSize);
        return ApiResponse.success(result);
    }

    /**
     * 获取所有井列表（不分页，用于下拉选择等）
     */
    @GetMapping("/all")
    @ApiOperation("获取所有井列表（不分页）")
    public ApiResponse<List<Well>> listAllWells(
            @ApiParam(value = "搜索关键字", required = false)
            @RequestParam(required = false) String keyword) {
        log.info("获取所有井列表，keyword: {}", keyword);
        List<Well> wells;
        if (keyword != null && !keyword.trim().isEmpty()) {
            wells = wellService.searchWells(keyword);
        } else {
            wells = wellService.listWells();
        }
        return ApiResponse.success(wells);
    }

    /**
     * 获取井详情
     */
    @GetMapping("/{wellId}")
    @ApiOperation("获取井详情")
    public ApiResponse<Well> getWell(@PathVariable String wellId) {
        log.info("获取井详情，wellId: {}", wellId);
        Well well = wellService.getWellById(wellId);
        if (well == null) {
            return ApiResponse.error("井不存在");
        }
        return ApiResponse.success(well);
    }

    /**
     * 搜索井
     */
    @GetMapping("/search")
    @ApiOperation("搜索井")
    public ApiResponse<List<Well>> searchWells(
            @ApiParam(value = "搜索关键字", required = true)
            @RequestParam String keyword) {
        log.info("搜索井，keyword: {}", keyword);
        List<Well> wells = wellService.searchWells(keyword);
        return ApiResponse.success(wells);
    }

    /**
     * 井号联想（主数据 CD_WELL）。
     *
     * <p>工作台「建井号」时输入井名 → 自动到 CD_WELL 查匹配的井号供选择，
     * 避免手工录错井号。返回项同时带井型/井别/区块，选中后可直接回填表单。
     */
    @GetMapping("/suggest")
    @ApiOperation("井号联想（CD_WELL 主数据）")
    public ApiResponse<List<Map<String, Object>>> suggest(
            @ApiParam(value = "井名关键字", required = true) @RequestParam String keyword,
            @ApiParam(value = "返回条数上限", example = "20")
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.success(wellMasterService.suggest(keyword, limit));
    }

    /**
     * 按井号精确查主数据（建井号时回填井型/井别/区块）
     */
    @GetMapping("/master")
    @ApiOperation("按井号精确查 CD_WELL 主数据")
    public ApiResponse<Map<String, Object>> master(
            @ApiParam(value = "井号（汉字井名或规范井号）", required = true) @RequestParam String wellName) {
        Map<String, Object> hit = wellMasterService.findExact(wellName);
        if (hit == null) return ApiResponse.error("井库中未找到该井号");
        return ApiResponse.success(hit);
    }
}
