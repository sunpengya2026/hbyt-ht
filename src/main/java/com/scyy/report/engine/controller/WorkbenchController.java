package com.scyy.report.engine.controller;

import com.scyy.report.engine.auth.ApplicationSessions;
import com.scyy.report.engine.auth.ApplicationSessions.Identity;
import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.model.WbFolder;
import com.scyy.report.engine.model.WbWell;
import com.scyy.report.engine.service.WorkbenchTreeService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 工作台「对象树」控制器。
 *
 * 前端 sideBar 的一级菜单「工作台」→ /workbench/index，
 * 左侧对象树（文件夹 / 井号）的所有增改删都走这里。
 */
@Slf4j
@RestController
@RequestMapping("/v1/workbench")
@Api(tags = "工作台对象树")
public class WorkbenchController {

    @Autowired
    private WorkbenchTreeService treeService;

    /* ============================================================
     *  整棵树
     * ============================================================ */

    @GetMapping("/tree")
    @ApiOperation("读取工作台对象树（文件夹 + 井号）")
    public ApiResponse<Map<String, Object>> getTree(
            @RequestAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE) Identity identity) {
        log.info("读取工作台对象树，userId: {}", identity.workbenchUserId());
        return ApiResponse.success(treeService.getTree(identity.workbenchUserId()));
    }

    /* ============================================================
     *  文件夹
     * ============================================================ */

    @PostMapping("/folder")
    @ApiOperation("新建文件夹")
    public ApiResponse<WbFolder> createFolder(@RequestBody Map<String, Object> body,
            @RequestAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE) Identity identity) {
        try {
            String name = str(body.get("folderName"));
            String parentId = str(body.get("parentId"));
            String remark = str(body.get("remark"));
            log.info("新建工作台文件夹，name: {}, parentId: {}", name, parentId);
            WbFolder folder = treeService.createFolder(name, parentId, remark, identity.workbenchUserId());
            return ApiResponse.success(folder);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("新建文件夹失败: {}", e.getMessage(), e);
            return ApiResponse.error(friendlyError(e, "新建文件夹失败"));
        }
    }

    @PutMapping("/folder/{folderId}")
    @ApiOperation("重命名文件夹")
    public ApiResponse<WbFolder> renameFolder(
            @PathVariable String folderId,
            @RequestBody Map<String, Object> body,
            @RequestAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE) Identity identity) {
        try {
            String name = str(body.get("folderName"));
            log.info("重命名工作台文件夹，folderId: {}, name: {}", folderId, name);
            return ApiResponse.success(treeService.renameFolder(folderId, name, identity.workbenchUserId()));
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("重命名文件夹失败: {}", e.getMessage(), e);
            return ApiResponse.error(friendlyError(e, "重命名文件夹失败"));
        }
    }

    @DeleteMapping("/folder/{folderId}")
    @ApiOperation("删除文件夹（子文件夹级联，井号上提到父级）")
    public ApiResponse<Map<String, Object>> deleteFolder(
            @PathVariable String folderId,
            @RequestAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE) Identity identity) {
        try {
            log.info("删除工作台文件夹，folderId: {}", folderId);
            int moved = treeService.deleteFolder(folderId, identity.workbenchUserId());
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("movedWells", moved);
            return ApiResponse.success(data);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("删除文件夹失败: {}", e.getMessage(), e);
            return ApiResponse.error(friendlyError(e, "删除文件夹失败"));
        }
    }

    /* ============================================================
     *  井号
     * ============================================================ */

    @PostMapping("/well")
    @ApiOperation("新建井号")
    public ApiResponse<WbWell> createWell(@RequestBody WbWell body,
            @RequestAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE) Identity identity) {
        try {
            log.info("新建工作台井号，wellName: {}, folderId: {}", body.getWellName(), body.getFolderId());
            return ApiResponse.success(treeService.createWell(body, identity.workbenchUserId()));
        } catch (DuplicateKeyException e) {
            return ApiResponse.error(e.getMessage());
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("新建井号失败: {}", e.getMessage(), e);
            return ApiResponse.error(friendlyError(e, "新建井号失败"));
        }
    }

    @PutMapping("/well/{wbWellId}")
    @ApiOperation("编辑井号")
    public ApiResponse<WbWell> updateWell(
            @PathVariable String wbWellId,
            @RequestBody WbWell body,
            @RequestAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE) Identity identity) {
        try {
            log.info("编辑工作台井号，wbWellId: {}", wbWellId);
            return ApiResponse.success(treeService.updateWell(wbWellId, body, identity.workbenchUserId()));
        } catch (DuplicateKeyException e) {
            return ApiResponse.error(e.getMessage());
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("编辑井号失败: {}", e.getMessage(), e);
            return ApiResponse.error(friendlyError(e, "编辑井号失败"));
        }
    }

    @DeleteMapping("/well/{wbWellId}")
    @ApiOperation("删除井号")
    public ApiResponse<Void> deleteWell(
            @PathVariable String wbWellId,
            @RequestAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE) Identity identity) {
        try {
            log.info("删除工作台井号，wbWellId: {}", wbWellId);
            treeService.deleteWell(wbWellId, identity.workbenchUserId());
            return ApiResponse.success();
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(e.getMessage());
        } catch (Exception e) {
            log.error("删除井号失败: {}", e.getMessage(), e);
            return ApiResponse.error(friendlyError(e, "删除井号失败"));
        }
    }

    /**
     * 单井工作台详情头部用：返回工作台井号 + 已解析的区块名称 + 射孔方式。
     * 前端的井详情接口 /v1/wells/{wellId} 里的 block 是井库原始编码，
     * 区块名称必须关联 COMM_CODING_SORT_DETAIL 才能拿到。
     */
    @GetMapping("/well-detail/{wbWellId}")
    @ApiOperation("获取工作台井号详情（区块名称已解析）")
    public ApiResponse<Object> getWellDetail(
            @PathVariable String wbWellId,
            @RequestAttribute(ApplicationSessions.IDENTITY_ATTRIBUTE) Identity identity) {
        try {
            WbWell well = treeService.getWell(wbWellId, identity.workbenchUserId());
            if (well == null) {
                return ApiResponse.error("井号不存在");
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("wbWellId", well.getWbWellId());
            data.put("wellName", well.getWellName());
            data.put("wellId", well.getWellId());
            data.put("wellBlockCodeId", well.getWellBlockCodeId());
            String blockName = treeService.resolveBlockName(well.getWellBlockCodeId());
            // 关联查不到名称时退回 WELL_BLOCK 文本字段
            data.put("blockName", blockName != null ? blockName : well.getWellBlock());
            data.put("perforationMethod", well.getPerforationMethod());
            data.put("wellType", well.getWellType());
            data.put("wellStatus", well.getWellStatus());
            data.put("createdDate", well.getCreateDate());
            return ApiResponse.success(data);
        } catch (Exception e) {
            log.error("获取工作台井号详情失败: {}", e.getMessage(), e);
            return ApiResponse.error(friendlyError(e, "获取井号详情失败"));
        }
    }

    /* ============================================================
     *  枚举/选项接口
     * ============================================================ */

    @GetMapping("/blocks")
    @ApiOperation("获取区块下拉选项（关联 COMM_CODING_SORT_DETAIL）")
    public ApiResponse<Object> getBlockOptions(
            @ApiParam(value = "搜索关键字") @RequestParam(required = false) String keyword) {
        try {
            return ApiResponse.success(treeService.listBlockOptions(keyword));
        } catch (Exception e) {
            log.error("获取区块选项失败: {}", e.getMessage(), e);
            return ApiResponse.error("获取区块选项失败");
        }
    }

    @GetMapping("/perforation-methods")
    @ApiOperation("获取射孔方式枚举")
    public ApiResponse<Object> getPerforationMethods() {
        return ApiResponse.success(treeService.listPerforationMethods());
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /**
     * 把数据库层异常转成用户可读的提示。
     * 尤其是唯一约束冲突（达梦报 «违反表[...]唯一性约束条件[...]»），
     * 不能把原始 SQL 抛给前端。
     */
    private String friendlyError(Exception e, String fallback) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("唯一性约束") || msg.contains("unique constraint")
                || msg.contains("Duplicate") || msg.contains("UK_COMM_WB")) {
            if (msg.contains("UK_COMM_WB_WELL_NAME")) return "该井号已存在";
            if (msg.contains("FOLDER")) return "同级下已存在同名文件夹";
            return "数据已存在，请勿重复添加";
        }
        if (msg.contains("COMM_WB_")) {
            // 其它库表异常也不外泄 SQL 细节
            return fallback;
        }
        return msg.isEmpty() ? fallback : msg;
    }
}
