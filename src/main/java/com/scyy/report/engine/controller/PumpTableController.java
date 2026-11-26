package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.pump.PumpTableRecord;
import com.scyy.report.engine.service.pump.PumpTableExcelService;
import com.scyy.report.engine.service.pump.PumpTableService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 泵注程序结构化表的保存 / 读取控制器。
 *
 * <p>接口一览：
 * <ul>
 *   <li>{@code POST   /v1/agent/pump/tables/save}       保存一版（全部段，一次事务）</li>
 *   <li>{@code GET    /v1/agent/pump/tables/current}    查当前版本（进页面自动回填）</li>
 *   <li>{@code GET    /v1/agent/pump/tables/export.xlsx} 导出当前版本（一段一 sheet）</li>
 *   <li>{@code GET    /v1/agent/pump/tables/history}    查保存历史</li>
 *   <li>{@code GET    /v1/agent/pump/tables/{id}}       查单个版本的完整内容</li>
 *   <li>{@code DELETE /v1/agent/pump/tables/{id}}       逻辑删除</li>
 * </ul>
 *
 * <p>与射孔表的差异：泵注表「引用段不存明细」，保存进来的引用段会被强制清空 rows，
 * 报告渲染时按引用关系合并成一句话（详见 {@link PumpTableService}）。
 */
@Slf4j
@RestController
@RequestMapping("/v1/agent/pump/tables")
@Api(tags = "泵注程序表")
public class PumpTableController {

    @Autowired
    private PumpTableService pumpTableService;

    @Autowired
    private PumpTableExcelService pumpTableExcelService;

    @PostMapping("/save")
    @ApiOperation("保存泵注程序（全部段）")
    public ApiResponse<PumpTableRecord> save(@RequestBody PumpTableRecord req) {
        try {
            return ApiResponse.success(pumpTableService.save(req));
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("保存泵注程序表失败", e);
            return ApiResponse.error(friendly(e, "保存失败"));
        }
    }

    @GetMapping("/current")
    @ApiOperation("查询某井当前版本的泵注程序")
    public ApiResponse<PumpTableRecord> current(
            @ApiParam(value = "工作台井号 ID", required = true)
            @RequestParam("wbWellId") String wbWellId) {
        try {
            // 没有保存过时返回 data = null（不是 404），前端据此判断「该走公式派生」
            return ApiResponse.success(pumpTableService.loadCurrent(wbWellId));
        } catch (Exception e) {
            log.error("查询泵注程序表失败", e);
            return ApiResponse.error(friendly(e, "查询失败"));
        }
    }

    @GetMapping("/export.xlsx")
    @ApiOperation("导出某井当前版本的泵注程序（一段一个工作表）")
    public ResponseEntity<byte[]> export(
            @ApiParam(value = "工作台井号 ID", required = true)
            @RequestParam("wbWellId") String wbWellId,
            @ApiParam("井名（仅用于文件名与标题行）")
            @RequestParam(value = "wellName", required = false) String wellName) {
        try {
            PumpTableRecord current = pumpTableService.loadCurrent(wbWellId);
            if (current == null) {
                // 没有保存过：返回可读的中文提示，别让浏览器下到一个打不开的 0 字节 xlsx
                return plain("本井还没有保存过泵注程序，请先进入泵注程序功能页填写或上传后再下载");
            }
            String bare = bareWellName(wellName, current.getWellName());
            byte[] bytes = pumpTableExcelService.export(current, bare);
            String fileName = bare + "井-施工泵注程序.xlsx";
            String encoded = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20");

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded);
            // 标明数据取自哪一版，避免「下载的和页面上看的不是同一版」时无从排查
            headers.set("X-Pump-Table-Id", current.getTableId() == null ? "" : current.getTableId());
            headers.set("X-Pump-Version", String.valueOf(current.getVersionNo()));
            return ResponseEntity.ok().headers(headers).body(bytes);
        } catch (Exception e) {
            log.error("导出泵注程序失败，wbWellId={}", wbWellId, e);
            return plain("导出失败：" + friendly(e, "请稍后重试"));
        }
    }

    /**
     * 取裸井名（末尾不带「井」字）。
     *
     * <p>优先用前端传的（页面上显示的那个），其次用库里存的（保存时记下的井名）。
     * 两者都不可用（空 / 形如 {@code W_xxx} 的内部 ID）时返回「本井」，
     * 避免导出文件名里出现内部 ID。
     */
    private static String bareWellName(String fromReq, String fromDb) {
        String n = pickName(fromReq);
        if (n.isEmpty()) {
            n = pickName(fromDb);
        }
        return n.isEmpty() ? "本井" : n;
    }

    private static String pickName(String v) {
        String s = v == null ? "" : v.trim();
        if (s.isEmpty()) {
            return "";
        }
        // 真实井名一定含中文；纯 ASCII 的按内部 ID 处理
        boolean hasCn = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > 0x4E00 && c < 0x9FFF) {
                hasCn = true;
                break;
            }
        }
        if (!hasCn) {
            return "";
        }
        return s.endsWith("井") ? s.substring(0, s.length() - 1) : s;
    }

    /** 纯文本错误响应（浏览器直接显示，而不是下载坏文件） */
    private static ResponseEntity<byte[]> plain(String msg) {
        return ResponseEntity.badRequest()
                .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                .body(msg.getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/history")
    @ApiOperation("查询某井的保存历史（仅表头）")
    public ApiResponse<List<PumpTableRecord>> history(
            @ApiParam(value = "工作台井号 ID", required = true)
            @RequestParam("wbWellId") String wbWellId) {
        try {
            return ApiResponse.success(pumpTableService.listHistory(wbWellId));
        } catch (Exception e) {
            log.error("查询泵注程序表历史失败", e);
            return ApiResponse.error(friendly(e, "查询失败"));
        }
    }

    @GetMapping("/{tableId}")
    @ApiOperation("查询单个版本的完整内容（含明细）")
    public ApiResponse<PumpTableRecord> detail(@PathVariable String tableId) {
        try {
            return ApiResponse.success(pumpTableService.loadById(tableId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("查询泵注程序表详情失败", e);
            return ApiResponse.error(friendly(e, "查询失败"));
        }
    }

    @DeleteMapping("/{tableId}")
    @ApiOperation("逻辑删除一次保存")
    public ApiResponse<Void> delete(@PathVariable String tableId,
                                    @RequestParam(value = "userId", required = false) String userId) {
        try {
            pumpTableService.delete(tableId, userId);
            return ApiResponse.success();
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("删除泵注程序表失败", e);
            return ApiResponse.error(friendly(e, "删除失败"));
        }
    }

    /** 把底层 SQL 异常翻成人话（表没建时最常见，DDL 未执行） */
    private String friendly(Exception e, String dft) {
        String msg = e.getMessage();
        if (msg == null) return dft;
        String low = msg.toLowerCase();
        if (low.contains("invalid object") || low.contains("不存在") || low.contains("does not exist")) {
            return dft + "：泵注表尚未创建，请先执行 COMM_WB_PUMP_TABLE / COMM_WB_PUMP_ROW 的建表脚本";
        }
        return dft + "：" + msg;
    }
}
