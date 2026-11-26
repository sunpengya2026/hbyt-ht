package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.*;
import com.scyy.report.engine.service.DatabaseQueryService;
import com.scyy.report.engine.service.DatabaseSchemaService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.validation.Valid;
import java.util.List;

/**
 * 自然语言数据库查询控制器
 */
@Slf4j
@RestController
@RequestMapping("/v1/db")
@Api(tags = "数据库查询")
@Validated
public class DatabaseQueryController {

    @Autowired
    private DatabaseQueryService queryService;

    @Autowired
    private DatabaseSchemaService schemaService;

    @Autowired
    private com.scyy.report.engine.config.DbQueryProperties dbQueryProperties;

    @Autowired
    private org.springframework.core.env.Environment environment;

    /**
     * 自然语言查询数据库
     */
    @PostMapping("/query")
    @ApiOperation("自然语言查询数据库")
    public ApiResponse<NaturalLanguageQueryResponse> queryByNaturalLanguage(
            @Valid @RequestBody NaturalLanguageQueryRequest request) {
        log.info("收到自然语言查询请求: {}", request.getQuery());

        NaturalLanguageQueryResponse response = queryService.executeQuery(request);

        if ("failed".equals(response.getStatus())) {
            return ApiResponse.error(1, response.getErrorMessage());
        }

        return ApiResponse.success(response);
    }

    /**
     * 仅生成SQL（不执行）
     */
    @PostMapping("/sql/generate")
    @ApiOperation("生成SQL（不执行）")
    public ApiResponse<NaturalLanguageQueryResponse> generateSql(
            @Valid @RequestBody NaturalLanguageQueryRequest request) {
        log.info("收到SQL生成请求: {}", request.getQuery());

        NaturalLanguageQueryResponse response = queryService.generateSqlOnly(request);

        if ("failed".equals(response.getStatus())) {
            return ApiResponse.error(1, response.getErrorMessage());
        }

        return ApiResponse.success(response);
    }

    /**
     * 直接执行SQL
     *
     * <p><b>★ 安全审计修复 H-02</b>：这是全项目最高危的接口 ——
     * 入参 {@code sql} 会被原样交给 JdbcTemplate 执行，唯一的防线是
     * {@link com.scyy.report.engine.service.SqlGuardService} 的黑名单。
     * 黑名单本身可被绕（关键词枚举不全、方言差异），因此对这个接口采取
     * <b>「能力开关 + 生产禁用」双重限制</b>：
     * <ol>
     *   <li>{@code db-query.enable-raw-sql-execute=false}（默认）时直接拒绝；</li>
     *   <li>生产 profile（prod）下一律 403，只能靠运维临时开开关排查问题。</li>
     * </ol>
     */
    @PostMapping("/sql/execute")
    @ApiOperation("直接执行SQL（仅调试用，生产禁用）")
    public ApiResponse<NaturalLanguageQueryResponse> executeSql(
            @ApiParam(value = "SQL语句", required = true)
            @RequestParam String sql,
            @ApiParam(value = "最大返回行数", example = "100")
            @RequestParam(required = false, defaultValue = "100") Integer maxRows) {

        // ★ H-02：能力开关，默认关闭
        if (!dbQueryProperties.isEnableRawSqlExecute()) {
            log.warn("拒绝 SQL 直执行请求：db-query.enable-raw-sql-execute=false");
            return ApiResponse.error(403, "SQL直执行能力已关闭（db-query.enable-raw-sql-execute=false）");
        }
        // ★ H-02：生产环境一律拒绝，无论开关如何
        if (prodProfileActive()) {
            log.warn("拒绝 SQL 直执行请求：当前为生产 profile");
            return ApiResponse.error(403, "生产环境禁止执行原始SQL");
        }

        log.info("收到SQL执行请求, SQL长度: {}", sql == null ? 0 : sql.length());

        NaturalLanguageQueryResponse response = queryService.executeRawSql(sql, maxRows);

        if ("failed".equals(response.getStatus())) {
            return ApiResponse.error(1, response.getErrorMessage());
        }

        return ApiResponse.success(response);
    }

    /** 当前是否处于生产 profile */
    private boolean prodProfileActive() {
        for (String p : environment.getActiveProfiles()) {
            if ("prod".equalsIgnoreCase(p) || "production".equalsIgnoreCase(p)) return true;
        }
        return false;
    }

    /**
     * 获取所有表
     */
    @GetMapping("/tables")
    @ApiOperation("获取所有表")
    public ApiResponse<List<String>> getAllTables() {
        List<String> tables = schemaService.getAllTables();
        return ApiResponse.success(tables);
    }

    /**
     * 获取表结构
     */
    @GetMapping("/tables/{tableName}/schema")
    @ApiOperation("获取表结构")
    public ApiResponse<TableSchema> getTableSchema(
            @ApiParam(value = "表名", required = true)
            @PathVariable String tableName) {
        TableSchema schema = schemaService.getTableSchema(tableName.toUpperCase());
        if (schema == null) {
            return ApiResponse.error(1, "表不存在或获取表结构失败");
        }
        return ApiResponse.success(schema);
    }

    /**
     * 获取数据库Schema上下文
     */
    @GetMapping("/schema/context")
    @ApiOperation("获取Schema上下文")
    public ApiResponse<String> getSchemaContext(
            @ApiParam(value = "表名列表，逗号分隔，为空则获取所有表")
            @RequestParam(required = false) String tables) {
        List<String> tableList = null;
        if (tables != null && !tables.isEmpty()) {
            tableList = List.of(tables.split(","));
        }
        String context = schemaService.generateSchemaContext(tableList);
        return ApiResponse.success(context);
    }

    /**
     * 清除Schema缓存
     */
    @PostMapping("/schema/refresh")
    @ApiOperation("刷新Schema缓存")
    public ApiResponse<Void> refreshSchema() {
        schemaService.clearCache();
        return ApiResponse.success();
    }
}
