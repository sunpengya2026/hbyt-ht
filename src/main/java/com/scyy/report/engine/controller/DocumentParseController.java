package com.scyy.report.engine.controller;

import com.scyy.report.engine.model.ApiResponse;
import com.scyy.report.engine.service.DocumentImageService;
import com.scyy.report.engine.service.DocumentTableService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 文档解析控制器
 * 提取文档中的图片和表格
 */
@Slf4j
@RestController
@RequestMapping("/v1/document-parse")
@Api(tags = "文档解析")
public class DocumentParseController {

    @Autowired
    private DocumentImageService documentImageService;

    @Autowired
    private DocumentTableService documentTableService;

    /**
     * 提取文档中的所有图片
     *
     * @param file     文档文件
     * @param performOcr 是否执行 OCR 识别
     */
    @PostMapping("/extract-images")
    @ApiOperation("提取文档中的图片")
    public ApiResponse<DocumentImageService.DocumentImageAnalysis> extractImages(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "performOcr", defaultValue = "false") boolean performOcr) {

        log.info("========== 提取文档图片 ==========");
        log.info("文件名: {}", file.getOriginalFilename());
        log.info("执行OCR: {}", performOcr);

        try {
            DocumentImageService.DocumentImageAnalysis result =
                    documentImageService.extractImagesFromDocument(file, performOcr);

            return ApiResponse.success(result);

        } catch (Exception e) {
            log.error("提取图片失败: {}", e.getMessage(), e);
            return ApiResponse.error("提取图片失败: " + e.getMessage());
        }
    }

    /**
     * 提取文档中的所有表格
     */
    @PostMapping("/extract-tables")
    @ApiOperation("提取文档中的表格")
    public ApiResponse<DocumentTableService.TableExtractionResult> extractTables(
            @RequestParam("file") MultipartFile file) {

        log.info("========== 提取文档表格 ==========");
        log.info("文件名: {}", file.getOriginalFilename());

        try {
            DocumentTableService.TableExtractionResult result =
                    documentTableService.extractTablesFromDocument(file);

            return ApiResponse.success(result);

        } catch (Exception e) {
            log.error("提取表格失败: {}", e.getMessage(), e);
            return ApiResponse.error("提取表格失败: " + e.getMessage());
        }
    }

    /**
     * 导出表格为 CSV
     */
    @PostMapping("/export-table-csv")
    @ApiOperation("导出表格为CSV")
    public void exportTableAsCsv(
            @RequestParam("file") MultipartFile file,
            @RequestParam("tableIndex") int tableIndex,
            HttpServletResponse response) throws IOException {

        log.info("========== 导出表格为CSV ==========");

        try {
            DocumentTableService.TableExtractionResult result =
                    documentTableService.extractTablesFromDocument(file);

            if (tableIndex >= 0 && tableIndex < result.getTables().size()) {
                DocumentTableService.TableInfo table = result.getTables().get(tableIndex);
                String csv = documentTableService.tableToCsv(table);

                String fileName = URLEncoder.encode(
                        (table.getTitle() != null ? table.getTitle() : "table_" + tableIndex) + ".csv",
                        StandardCharsets.UTF_8);

                response.setContentType("text/csv;charset=UTF-8");
                response.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
                response.getWriter().write(csv);
            }

        } catch (Exception e) {
            log.error("导出CSV失败: {}", e.getMessage());
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * 导出表格为 Markdown
     */
    @PostMapping("/export-table-md")
    @ApiOperation("导出表格为Markdown")
    public void exportTableAsMarkdown(
            @RequestParam("file") MultipartFile file,
            @RequestParam("tableIndex") int tableIndex,
            HttpServletResponse response) throws IOException {

        log.info("========== 导出表格为Markdown ==========");

        try {
            DocumentTableService.TableExtractionResult result =
                    documentTableService.extractTablesFromDocument(file);

            if (tableIndex >= 0 && tableIndex < result.getTables().size()) {
                DocumentTableService.TableInfo table = result.getTables().get(tableIndex);
                String md = documentTableService.tableToMarkdown(table);

                String fileName = URLEncoder.encode(
                        (table.getTitle() != null ? table.getTitle() : "table_" + tableIndex) + ".md",
                        StandardCharsets.UTF_8);

                response.setContentType("text/markdown;charset=UTF-8");
                response.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
                response.getWriter().write(md);
            }

        } catch (Exception e) {
            log.error("导出Markdown失败: {}", e.getMessage());
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * 导出所有表格为 JSON
     */
    @PostMapping("/export-all-tables-json")
    @ApiOperation("导出所有表格为JSON")
    public void exportAllTablesAsJson(
            @RequestParam("file") MultipartFile file,
            HttpServletResponse response) throws IOException {

        log.info("========== 导出所有表格为JSON ==========");

        try {
            DocumentTableService.TableExtractionResult result =
                    documentTableService.extractTablesFromDocument(file);

            StringBuilder json = new StringBuilder();
            json.append("{\n");
            json.append("  \"documentName\": \"").append(file.getOriginalFilename()).append("\",\n");
            json.append("  \"totalTables\": ").append(result.getTables().size()).append(",\n");
            json.append("  \"tables\": [\n");

            for (int i = 0; i < result.getTables().size(); i++) {
                DocumentTableService.TableInfo table = result.getTables().get(i);
                json.append("    {\n");
                json.append("      \"index\": ").append(table.getIndex()).append(",\n");
                json.append("      \"title\": \"").append(table.getTitle() != null ? table.getTitle() : "").append("\",\n");
                json.append("      \"rowCount\": ").append(table.getRowCount()).append(",\n");
                json.append("      \"colCount\": ").append(table.getColCount()).append(",\n");
                json.append("      \"headers\": [");
                if (table.getHeaders() != null) {
                    for (int j = 0; j < table.getHeaders().size(); j++) {
                        json.append("\"").append(table.getHeaders().get(j)).append("\"");
                        if (j < table.getHeaders().size() - 1) json.append(",");
                    }
                }
                json.append("],\n");
                json.append("      \"data\": ");
                json.append(documentTableService.tableToJson(table));
                json.append("\n    }");
                if (i < result.getTables().size() - 1) json.append(",");
                json.append("\n");
            }

            json.append("  ]\n");
            json.append("}");

            String fileName = URLEncoder.encode(
                    file.getOriginalFilename().replace(".docx", "_tables.json"),
                    StandardCharsets.UTF_8);

            response.setContentType("application/json;charset=UTF-8");
            response.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
            response.getWriter().write(json.toString());

        } catch (Exception e) {
            log.error("导出JSON失败: {}", e.getMessage());
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
    }
}
