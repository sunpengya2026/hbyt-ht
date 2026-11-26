package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.WellApiData;
import com.scyy.report.engine.model.WellApiData.ApiDataItem;
import com.scyy.report.engine.service.ApiDataExtractService;
import com.scyy.report.engine.service.WellService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * API数据提取控制器
 */
@Slf4j
@RestController
@RequestMapping("/v1/wells")
@Api(tags = "API数据提取")
public class ApiDataController {

    private final ApiDataExtractService apiDataExtractService;
    private final WellService wellService;

    public ApiDataController(ApiDataExtractService apiDataExtractService, WellService wellService) {
        this.apiDataExtractService = apiDataExtractService;
        this.wellService = wellService;
    }

    /**
     * 提取井的API数据
     */
    @GetMapping("/{wellId}/api-data")
    @ApiOperation("提取井的API数据")
    public ApiResponse<WellApiData> extractApiData(@PathVariable String wellId) {
        log.info("提取井 {} 的API数据", wellId);
        try {
            WellApiData apiData = apiDataExtractService.extractWellApiData(wellId);
            return ApiResponse.success(apiData);
        } catch (Exception e) {
            log.error("提取API数据失败", e);
            return ApiResponse.error("提取API数据失败: " + e.getMessage());
        }
    }

    /**
     * 获取邻井数据
     */
    @GetMapping("/{wellId}/neighbor-data")
    @ApiOperation("获取邻井数据")
    public ApiResponse<List<ApiDataItem>> getNeighborData(@PathVariable String wellId) {
        log.info("获取井 {} 的邻井数据", wellId);
        try {
            List<ApiDataItem> neighborData = apiDataExtractService.getNeighborWellData(wellId);
            return ApiResponse.success(neighborData);
        } catch (Exception e) {
            log.error("获取邻井数据失败", e);
            return ApiResponse.error("获取邻井数据失败: " + e.getMessage());
        }
    }

    /**
     * 获取技术标准
     */
    @GetMapping("/{wellId}/standards")
    @ApiOperation("获取技术标准")
    public ApiResponse<List<ApiDataItem>> getStandards(@PathVariable String wellId) {
        log.info("获取井 {} 的技术标准", wellId);
        try {
            List<ApiDataItem> standards = apiDataExtractService.getTechnicalStandards(wellId);
            return ApiResponse.success(standards);
        } catch (Exception e) {
            log.error("获取技术标准失败", e);
            return ApiResponse.error("获取技术标准失败: " + e.getMessage());
        }
    }

    /**
     * 获取所有数据（API + 邻井 + 标准）
     */
    @GetMapping("/{wellId}/all-data")
    @ApiOperation("获取井的所有数据")
    public ApiResponse<Map<String, Object>> getAllData(@PathVariable String wellId) {
        log.info("获取井 {} 的所有数据", wellId);
        try {
            Map<String, Object> allData = new HashMap<>();
            allData.put("apiData", apiDataExtractService.extractWellApiData(wellId));
            allData.put("neighborData", apiDataExtractService.getNeighborWellData(wellId));
            allData.put("standards", apiDataExtractService.getTechnicalStandards(wellId));
            return ApiResponse.success(allData);
        } catch (Exception e) {
            log.error("获取所有数据失败", e);
            return ApiResponse.error("获取数据失败: " + e.getMessage());
        }
    }
}
