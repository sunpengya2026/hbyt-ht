package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.perforation.PerforationTableRecord;
import com.scyy.report.engine.model.perforation.PerforationTableSaveRequest;
import com.scyy.report.engine.service.perforation.PerforationTableExportService;
import com.scyy.report.engine.service.perforation.PerforationTableService;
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

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 分段射孔方案两张表的保存 / 读取 / 下载控制器。
 *
 * <p>接口一览：
 * <ul>
 *   <li>{@code POST   /v1/agent/perforation/tables/save}     保存两张表（一次事务）</li>
 *   <li>{@code GET    /v1/agent/perforation/tables/current}  查当前版本（进页面自动回填）</li>
 *   <li>{@code GET    /v1/agent/perforation/tables/history}  查保存历史</li>
 *   <li>{@code GET    /v1/agent/perforation/tables/{id}}     查单个保存的完整内容</li>
 *   <li>{@code DELETE /v1/agent/perforation/tables/{id}}     逻辑删除</li>
 *   <li>{@code GET    /v1/agent/perforation/tables/{id}/download?format=xlsx|docx|csv&scope=all|segPlan|crushIdx} 下载</li>
 * </ul>
 *
 * <p>存储约定：结构化表为主存储，xlsx / docx / csv 均在下载时按需从结构化数据渲染。
 */
@Slf4j
@RestController
@RequestMapping("/v1/agent/perforation/tables")
@Api(tags = "分段射孔方案表")
public class PerforationTableController {

    @Autowired
    private PerforationTableService tableService;

    @Autowired
    private PerforationTableExportService exportService;

    /* ============================================================
     *  保存 / 查询
     * ============================================================ */

    @PostMapping("/save")
    @ApiOperation("保存分段射孔方案计算表与煤岩破碎指数表")
    public ApiResponse<List<PerforationTableRecord>> save(@RequestBody PerforationTableSaveRequest req) {
        try {
            List<PerforationTableRecord> saved = tableService.save(req);
            return ApiResponse.success(saved);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("保存射孔方案表失败", e);
            return ApiResponse.error(friendly(e, "保存失败"));
        }
    }

    @GetMapping("/current")
    @ApiOperation("查询某井当前版本的两张表")
    public ApiResponse<List<PerforationTableRecord>> current(
            @ApiParam(value = "工作台井号 ID", required = true)
            @RequestParam("wbWellId") String wbWellId) {
        try {
            return ApiResponse.success(tableService.loadCurrent(wbWellId));
        } catch (Exception e) {
            log.error("查询当前射孔方案表失败", e);
            return ApiResponse.error(friendly(e, "查询失败"));
        }
    }

    @GetMapping("/history")
    @ApiOperation("查询某井的保存历史（仅表头）")
    public ApiResponse<List<PerforationTableRecord>> history(
            @ApiParam(value = "工作台井号 ID", required = true)
            @RequestParam("wbWellId") String wbWellId) {
        try {
            return ApiResponse.success(tableService.listHistory(wbWellId));
        } catch (Exception e) {
            log.error("查询射孔方案表历史失败", e);
            return ApiResponse.error(friendly(e, "查询失败"));
        }
    }

    @GetMapping("/{tableId}")
    @ApiOperation("查询单个保存的完整内容（含明细）")
    public ApiResponse<PerforationTableRecord> detail(@PathVariable String tableId) {
        try {
            return ApiResponse.success(tableService.loadById(tableId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("查询射孔方案表详情失败", e);
            return ApiResponse.error(friendly(e, "查询失败"));
        }
    }

    @DeleteMapping("/{tableId}")
    @ApiOperation("逻辑删除一次保存")
    public ApiResponse<Void> delete(@PathVariable String tableId,
                                    @RequestParam(value = "userId", required = false) String userId) {
        try {
            tableService.delete(tableId, userId);
            return ApiResponse.success();
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("删除射孔方案表失败", e);
            return ApiResponse.error(friendly(e, "删除失败"));
        }
    }

    /**
     * 把底层 SQL 异常压成一句人话。
     *
     * <p>达梦在表不存在时会把整条 SQL 和 {"无效的表或视图名[XXX]"} 一起抛上来，
     * 直接透给前端会变成几百字的红字堆栈。这里识别最常见的两类：
     * <ul>
     *   <li>表未建 → 提示先执行 DDL 脚本</li>
     *   <li>其它 → 只保留最内层异常信息</li>
     * </ul>
     */
    private String friendly(Exception e, String prefix) {
        String p = (prefix == null || prefix.endsWith("失败")) ? (prefix == null ? "" : prefix) : prefix + "失败";
        String raw = String.valueOf(e.getMessage());
        if (raw.contains("无效的表或视图名")) {
            String table = "COMM_WB_POR_*";
            int b = raw.indexOf("无效的表或视图名");
            int l = raw.indexOf('[', b);
            int r = raw.indexOf(']', l + 1);
            if (l > 0 && r > l) table = raw.substring(l + 1, r);
            return p + "：数据表 " + table
                    + " 尚未创建，请先在 EISC schema 下执行建表脚本 tmp/sql_por_table.sql";
        }
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = root.getMessage();
        if (msg == null || msg.isEmpty()) msg = e.getMessage();
        return p + "：" + msg;
    }

    /* ============================================================
     *  下载
     * ============================================================ */

    /**
     * 下载：xlsx（两个 sheet）/ docx（两张制式表）/ csv（兼容旧行为）。
     *
     * <p>{@code tableId} 传 {@code latest} 时取该井当前版本：
     * 需要同时带上 {@code wbWellId} 参数。
     *
     * <p>{@code scope} 用于「每张表单独导出」：{@code segPlan} 只导分段射孔方案表、
     * {@code crushIdx} 只导煤岩破碎指数表，缺省 {@code all} 两张一起导。
     */
    @GetMapping("/{tableId}/download")
    @ApiOperation("下载表格（xlsx/docx/csv）")
    public ResponseEntity<byte[]> download(
            @PathVariable String tableId,
            @ApiParam(value = "下载格式：xlsx / docx / csv", required = false)
            @RequestParam(value = "format", defaultValue = "xlsx") String format,
            @ApiParam(value = "导出范围：all / segPlan / crushIdx", required = false)
            @RequestParam(value = "scope", defaultValue = "all") String scope,
            @ApiParam(value = "tableId=latest 时必传，用于定位当前版本")
            @RequestParam(value = "wbWellId", required = false) String wbWellId) {
        try {
            PerforationTableRecord rec = "latest".equalsIgnoreCase(tableId)
                    ? loadLatest(wbWellId)
                    : tableService.loadById(tableId);
            if (rec == null) {
                return errorJson(404, "未找到可下载的射孔方案表（tableId=" + tableId + "）");
            }
            // 单表导出需要两张表的数据都在手上（表 1 的段级属性来自 segPlan、簇级来自 crushIdx）
            tableService.fillBothTables(rec);

            String fmt = format == null ? "xlsx" : format.toLowerCase();
            byte[] bytes;
            String ext;
            MediaType mediaType;
            switch (fmt) {
                case "docx":
                    bytes = exportService.exportDocx(rec, scope);
                    ext = "docx";
                    mediaType = MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
                    break;
                case "csv":
                    bytes = exportService.exportCsv(rec, scope);
                    ext = "csv";
                    mediaType = MediaType.parseMediaType("text/csv;charset=UTF-8");
                    break;
                case "xlsx":
                default:
                    bytes = exportService.exportXlsx(rec, scope);
                    ext = "xlsx";
                    mediaType = MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
                    break;
            }

            ContentDisposition disposition = ContentDisposition.attachment()
                    .filename(PerforationTableExportService.fileName(rec, ext, scope), StandardCharsets.UTF_8)
                    .build();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                    .contentType(mediaType)
                    .body(bytes);
        } catch (IllegalArgumentException e) {
            /*
             * 为什么不再返回 badRequest().build()：
             *   空 body 的 400 前端拿不到任何原因。页面用 <a download> 触发下载，
             *   浏览器只会把 400 静默吞掉 —— 用户看到「正在下载…」然后什么都没有，
             *   完全不知道是「该井还没保存过」。必须把原因写进 body 让前端能提示。
             */
            log.warn("下载射孔方案表参数错误: {}", e.getMessage());
            return errorJson(400, e.getMessage());
        } catch (Exception e) {
            log.error("下载射孔方案表失败", e);
            return errorJson(500, friendly(e, "下载失败"));
        }
    }

    /**
     * 下载失败时的错误响应（JSON body，前端可解析后弹提示）。
     *
     * <p>下载成功走二进制流、失败走 JSON —— 靠 response 的 Content-Type 区分，
     * 前端 {@code fetch} 后先看 {@code content-type} 是否包含 json。
     */
    private ResponseEntity<byte[]> errorJson(int status, String message) {
        String body = "{\"code\":" + status
                + ",\"message\":\"" + (message == null ? "下载失败" : message.replace("\\", "\\\\").replace("\"", "\\\""))
                + "\",\"data\":null}";
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 取该井当前版本（合并两张表到一个载体后导出，一张文件里同时含两表）。
     */
    private PerforationTableRecord loadLatest(String wbWellId) {
        if (wbWellId == null || wbWellId.trim().isEmpty()) {
            throw new IllegalArgumentException("tableId=latest 时必须传 wbWellId");
        }
        List<PerforationTableRecord> list = tableService.loadCurrent(wbWellId);
        if (list.isEmpty()) {
            throw new IllegalArgumentException("该井还没有保存过射孔方案表: " + wbWellId);
        }
        // 合成一个载体：段表 + 簇表放一起，导出的 xlsx 会有两个 sheet、docx 会有两张表
        PerforationTableRecord merged = list.get(0);
        for (int i = 1; i < list.size(); i++) {
            PerforationTableRecord other = list.get(i);
            if (PerforationTableService.TYPE_SEG_PLAN.equals(other.getTableType())) {
                merged.setSegPlan(other.getSegPlan());
            } else if (PerforationTableService.TYPE_CRUSH_IDX.equals(other.getTableType())) {
                merged.setCrushIdx(other.getCrushIdx());
            }
        }
        return merged;
    }
}
