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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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

    @PostMapping("/query")
    @ApiOperation("自然语言查询（仅支持 dryRun）")
    public ResponseEntity<ApiResponse<NaturalLanguageQueryResponse>> queryByNaturalLanguage(
            @Valid @RequestBody NaturalLanguageQueryRequest request) {
        if (!Boolean.TRUE.equals(request.getDryRun())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error(403, "数据库查询执行已关闭，请使用 SQL 生成模式"));
        }
        return ResponseEntity.ok(generateSql(request));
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

    @PostMapping("/sql/execute")
    @ApiOperation("直接执行 SQL（已停用）")
    public ResponseEntity<ApiResponse<Void>> executeSql() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error(403, "原始 SQL 执行已停用"));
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
