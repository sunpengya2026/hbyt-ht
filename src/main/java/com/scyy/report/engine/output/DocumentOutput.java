package com.scyy.report.engine.output;

import java.io.OutputStream;

/**
 * 文档输出接口
 *
 * 职责：
 * - 将报告内容渲染为目标格式
 * - 支持多种输出格式（Word、PDF、HTML等）
 * - 处理文档样式和格式
 */
public interface DocumentOutput {

    /**
     * 获取输出格式
     *
     * @return 格式类型
     */
    String getFormat();

    /**
     * 渲染文档
     *
     * @param reportData 报告数据
     * @param outputPath 输出路径
     */
    void render(ReportData reportData, String outputPath);

    /**
     * 渲染文档到输出流
     *
     * @param reportData 报告数据
     * @param outputStream 输出流
     */
    void render(ReportData reportData, OutputStream outputStream);

    /**
     * 渲染章节
     *
     * @param sectionData 章节数据
     * @return 渲染后的内容
     */
    String renderSection(SectionData sectionData);

    /**
     * 报告数据
     */
    record ReportData(
        String reportId,
        String title,
        String reportType,
        java.util.Map<String, Object> metadata,
        java.util.List<SectionData> sections,
        java.util.List<AttachmentData> attachments
    ) {}

    /**
     * 章节数据
     */
    record SectionData(
        String sectionId,
        String title,
        int level,
        String content,
        java.util.List<TableData> tables,
        java.util.List<ImageData> images,
        java.util.List<SectionData> children
    ) {}

    /**
     * 表格数据
     */
    record TableData(
        String tableId,
        String title,
        java.util.List<String> headers,
        java.util.List<java.util.List<String>> rows,
        java.util.Map<String, String> styles
    ) {}

    /**
     * 图片数据
     */
    record ImageData(
        String imageId,
        String title,
        String path,
        byte[] data,
        String description
    ) {}

    /**
     * 附件数据
     */
    record AttachmentData(
        String attachmentId,
        String title,
        String type,
        byte[] data
    ) {}
}
