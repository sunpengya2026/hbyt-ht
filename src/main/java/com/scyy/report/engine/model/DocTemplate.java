package com.scyy.report.engine.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.util.Date;

/**
 * 文档格式模板实体，对应表 {@code COMM_DOC_TEMPLATE}（达梦 DM8）。
 *
 * <p>一套模板定义一个文档类型的完整版式：章节骨架、字体规范、封面字段、页面设置、页眉页脚。
 * 导出 Word 时后端按 {@link #templateCode} 取模板，用模板骨架组装文档，
 * 编辑器内容再按章节 key 回填 —— 这就是「章节/字体作为固定内容」的落地点。
 *
 * <p>三个 JSON 字段（{@code sectionsJson / fontsJson / coverJson}）与 {@code pageJson}
 * 在库中是 CLOB/TEXT，在 Java 侧以字符串承载，由 {@code WordExportService} 解析。
 */
@Data
public class DocTemplate {

    /** 模板ID（主键，业务主键） */
    private String templateId;

    /** 模板编码（业务唯一键，如 FRACTURING-1） */
    private String templateCode;

    /** 模板名称 */
    private String templateName;

    /** 文档类型：FRACTURING-压裂 / GEOLOGICAL-地质 / REVERSE-逆向 */
    private String docType;

    /** 章节骨架 JSON：[{key,no,title,level,order,boilerplate}] */
    private String sectionsJson;

    /** 字体规范 JSON：{body:{eastAsia,ascii,size},heading1:{...},...} */
    private String fontsJson;

    /** 封面字段 JSON */
    private String coverJson;

    /** 页面设置 JSON：{width,height,marginTop,...} */
    private String pageJson;

    /** 页眉文字（可空；支持 {#wellName} 占位） */
    private String headerText;

    /** 页脚文字（可空；支持 {#page} {#pages} 占位） */
    private String footerText;

    /** 是否生成目录：1-是，0-否 */
    private String tocEnabled;

    /** 目录收录层级深度（1~3） */
    private Integer tocDepth;

    /** 排序号 */
    private Integer sortNo;

    /** 是否默认模板：1-是，0-否 */
    private String isDefault;

    /** 归属用户ID */
    private String userId;

    /** 备注 */
    private String remark;

    /** 行状态：0-有效，1-逻辑删除 */
    private String bsflag;

    /** 创建者 */
    private String createUser;

    /** 修改者 */
    private String updateUser;

    /** 创建时间 */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private Date createDate;

    /** 修改时间 */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private Date updateDate;

    /* ============================================================
     *  射孔方式模板扩展字段（COMM_DOC_TEMPLATE 新增列）
     * ============================================================ */

    /**
     * 射孔方式：{@code 全程固井} / {@code 半程固井} / {@code 滑套压裂}。
     *
     * <p>非射孔方式模板（如普通压裂设计模板）此字段为空。
     * 智能生成压裂设计文档时按射孔方式查本表取对应模板。
     */
    private String perforationMethod;

    /** 文档中心文件 ID（{@code COMM_FILE_INDEX.FILE_ID}） */
    private String fileId;

    /** 文档中心模板文件名（含扩展名） */
    private String fileName;

    /** 模板文件字节数 */
    private Long fileSize;

    /** 业务状态：1-启用，0-停用 */
    private String status;

    /** 使用次数 */
    private Integer useCount;

    /** 章节节点数（由 sectionsJson 解析得出，不落库，仅列表展示用） */
    private Integer nodeCount;
}
