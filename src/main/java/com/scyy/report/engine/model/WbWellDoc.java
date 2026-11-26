package com.scyy.report.engine.model;

import lombok.Data;

/**
 * 工作台井文档（COMM_WB_WELL_DOC）。
 *
 * <p>关联：{@code WB_WELL_ID → COMM_WB_WELL.WB_WELL_ID}，
 * {@code FILE_ID → COMM_FILE_INDEX.FILE_ID}。
 */
@Data
public class WbWellDoc {

    /** 文档记录 ID */
    private String docId;

    /** 工作台井号 ID */
    private String wbWellId;

    /** 井号名称（冗余） */
    private String wellName;

    /** 文档中心文件 ID */
    private String fileId;

    /** 文件名 */
    private String fileName;

    /** 扩展名（小写，不含点） */
    private String fileExt;

    /** 文件大小（byte） */
    private Long fileSize;

    /** MIME 类型 */
    private String contentType;

    /** 文档类型编码：GEOLOGICAL_DESIGN / ENGINEERING_DESIGN / DESIGN_TEMPLATE / GENERATED_REPORT / OTHER */
    private String docType;

    /** 来源：MANUAL / GENERATED / MIGRATED */
    private String docSource;

    /**
     * 版本序号（整数，从 1 起）。
     *
     * <p><b>留作排序与 MAX() 取版的依据，不要拿它直接展示给用户</b>：
     * 展示统一用 {@link #versionTag}（三段式 1.0.0 起）。
     * 整数列改成字符串会让 {@code '1.0.10' < '1.0.9'}，排序和取最新版会静默出错。
     */
    private Integer versionNo;

    /**
     * 展示用版本号，三段式 {@code 主.次.修订}，从 {@code 1.0.0} 起。
     *
     * <p>与 {@code versionNo} 一一对应：{@code versionNo = n} → {@code versionTag = "1.0." + (n-1)}。
     * 老数据（该列为 NULL）由数据库脚本按 versionNo 回填，接口层再用
     * {@link com.scyy.report.engine.service.WellDocumentService#tagOf} 做一次兜底推导，
     * 保证脚本没跑之前页面也不会显示成空。
     */
    private String versionTag;

    /**
     * 该版本「生成完成」的时间（{@code yyyy-MM-dd HH:mm:ss}）。
     *
     * <p>与 {@code createDate} 的区别：createDate 是记录写入时间。
     * 只有「系统生成」的来源才写这个字段，手工上传保持为空 ——
     * 列表里的「已生成」状态就是靠它（而非 createDate）判定，
     * 否则上传一份文档也会被标成「已生成」。
     */
    private String generatedAt;

    /** 是否当前版本：1 是，0 否 */
    private String isCurrent;

    /** 文档中心目录编号 */
    private String parentDirCode;

    /** 生成任务 ID */
    private String genTaskId;

    /** 上传状态 */
    private String uploadStatus;

    /** 预览状态 */
    private String previewStatus;

    /** 预览用 PDF 的文件 ID */
    private String previewFileId;

    /** 排序号 */
    private Integer sortNo;

    /** 备注 */
    private String remark;

    /** 创建时间（展示用字符串） */
    private String createDate;

    /** 修改时间（展示用字符串） */
    private String updateDate;

    /** 文档类型中文名（非库表字段，展示用） */
    private String docTypeName;

    /** 是否可预览（非库表字段） */
    private Boolean previewable;

    /**
     * 同井同类型的版本总数（非库表字段，展示用）。
     *
     * <p>列表里给出「已生成 v1.0.2（共 3 版）」，用户才知道还能往回找旧版本。
     * 只显示当前版本号而不说有几版，用户会以为历史上只有这一份。
     */
    private Integer versionCount;
}
