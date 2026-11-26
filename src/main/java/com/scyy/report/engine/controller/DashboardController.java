package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.service.DashboardService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 首页驾驶舱。
 *
 * <p>看板是首屏，宁可少给数据也不能慢或挂：所有子块在 Service 里都做了异常兜底，
 * 单块失败时返回带 {@code error} 的空结构，接口整体仍 200。
 *
 * <p>接口一览：
 * <ul>
 *   <li>{@code GET /v1/dashboard/overview}  四块数据一次取全</li>
 *   <li>{@code GET /v1/dashboard/health}    探活，用于前端降级判断</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/v1/dashboard")
@Api(tags = "首页驾驶舱")
public class DashboardController {

    @Autowired
    private DashboardService dashboardService;

    /** 驾驶舱总览：工作台井 / 文档进度 / 知识库 / 压裂日动态 */
    @GetMapping("/overview")
    @ApiOperation("驾驶舱总览数据")
    public ApiResponse<Map<String, Object>> overview() {
        try {
            return ApiResponse.success(dashboardService.overview());
        } catch (Exception e) {
            log.error("驾驶舱总览失败", e);
            return ApiResponse.error(1, "驾驶舱数据加载失败：" + e.getMessage());
        }
    }

    /** 探活：前端自动刷新前先确认接口可达，避免连续报错弹窗 */
    @GetMapping("/health")
    @ApiOperation("驾驶舱接口健康检查")
    public ApiResponse<Map<String, Object>> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "UP");
        m.put("time", new java.util.Date());
        return ApiResponse.success(m);
    }
}
