package com.scyy.report.engine.model;

import lombok.Data;

import java.util.List;

/**
 * 「导出 Word」请求体。
 *
 * <p>编辑器把当前 contenteditable 区域的 innerHTML 原样回传，后端按「文档格式模板」
 * 把内容合并进 11 章骨架，再补上封面 / 目录 / 页眉页脚 / 字体，还原为完整 docx。
 *
 * <p>注意：这里必须是 JSON body，<b>不能</b>用 multipart。
 * Tomcat 会把 multipart 的文本字段按 ISO-8859-1 解码，中文会不可逆乱码。
 */
@Data
public class ExportWordRequest {

    /** 编辑器当前的 HTML 内容 */
    private String html;

    /** 期望的下载文件名（含 .docx 后缀，可不传，后端兜底） */
    private String fileName;

    /** 文档格式模板编码；为空时取库中默认模板（再兜底内置模板 FRACTURING） */
    private String templateCode;

    /**
     * 射孔方式：全程固井 / 半程固井 / 滑套压裂。
     *
     * <p>非空时优先生效：后端按射孔方式从 {@code COMM_DOC_TEMPLATE} 取对应模板，
     * 取不到再回退到 {@link #templateCode} / 默认模板。
     */
    private String perforationMethod;

    /** 井名，用于填充模板占位符 {#wellName}（页眉、封面标题） */
    private String wellName;

    /** 文档标题；为空时用模板 cover.title */
    private String docTitle;

    /**
     * 压前测试（小压测试）泵注程序档位，如「12方」/「15方」。
     *
     * <p>仅在需要后端用 {@link #sourceFile} 重跑智能体时使用（当前只有「封面图标兜底」这一条路径），
     * 保证兜底重跑出来的正文与用户所选档位一致。正常导出走 {@link #html}，不读这个字段。
     */
    private String preTestVariant;

    /**
     * 批注列表。每条批注会作为真正的 Word 批注（comments.xml）写到锚点段落上，
     * 格式与参考文档一致：{@code 字段：<字段名>；来源：<来源说明>}。
     */
    private List<AnnotationItem> annotations;

    /** 批注书写者（Word 批注 author） */
    private String annotationAuthor;

    /**
     * 封面左上角图标（base64，可带 {@code data:image/png;base64,} 前缀）。
     *
     * <p>对应模板封面批注「字段：首页图标（图标1）｜来源：源文件首页左上角图标」。
     * 由前端从源文档 {@code /v1/document-parse/extract-images} 的第 0 张图取回后回传，
     * 后端渲染为封面第一段（左对齐）。不传则封面保持模板原样。
     */
    private String coverIcon;

    /** 封面图标内容类型，如 {@code image/png}；缺省按 PNG 处理。 */
    private String coverIconContentType;

    /** 封面图标宽度（cm），缺省 2.0。 */
    private Double coverIconWidthCm;

    /** 封面图标高度（cm），缺省 2.4。 */
    private Double coverIconHeightCm;

    /**
     * 源地质设计文档（可选）。
     *
     * <p>智能体模式下前端只上传过一次源文档、编辑的是后端返回的正文，导出时若
     * {@code coverIcon} 未传，后端用这个文件重新解析一次，自动取回封面宝石花图标。
     * 不传则封面不渲染图标。
     */
    private org.springframework.web.multipart.MultipartFile sourceFile;

    /**
     * 通用文档模式：不套压裂设计模板的封面、不按压裂骨架重排，正文按 HTML 原样渲染。
     *
     * <p>用于导出<b>非压裂设计类</b>文档（如分析报告、说明文档）。压裂设计专用模板
     * （FRACTURING-1）会把封面硬写成「{#wellName}井压裂工程设计」并追加签批表，
     * 对报告类内容完全不适用。
     */
    private Boolean genericMode;

    /**
     * 导出后同步到文档中心（upload 到文档中心 + 落 COMM_FILE_INDEX + 关联 COMM_WB_WELL_DOC）。
     *
     * <p>即使同步失败也不影响 docx 下载，只在响应头 {@code X-Doc-Center-Status} 中回传状态。
     */
    private Boolean syncToDocCenter;

    /** 同步到文档中心时关联的工作台井号 ID（COMM_WB_WELL.WB_WELL_ID） */
    private String wbWellId;

    /** 同步到文档中心时的文档类型编码，缺省 GENERATED_REPORT */
    private String docType;

    /** 导入人（写入 CREATE_USER） */
    private String userId;

    @Data
    public static class AnnotationItem {
        /** 批注正文（形如「字段：本区块渗透率；来源：…」） */
        private String content;
        /** 锚点文本：批注应挂在包含该文本的段落上（取首个命中） */
        private String anchor;
        /** 章节标题（可选）：用于在指定章节内定位锚点，避免同名段落误锚 */
        private String section;
    }
}
