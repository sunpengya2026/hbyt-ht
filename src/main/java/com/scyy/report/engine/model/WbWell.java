package com.scyy.report.engine.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.util.Date;

/**
 * 工作台「对象树」- 井号节点。
 *
 * 对应库表 COMM_WB_WELL。
 * WELL_ID 为空表示该井号尚未关联井库（comm_base_well_info）记录。
 */
@Data
public class WbWell {

    /** 井号主键（工作台内唯一） */
    private String wbWellId;

    /** 所属文件夹 id，空 = 根节点下 */
    private String folderId;

    /** 井号（显示名） */
    private String wellName;

    /** 关联井库 WELL_ID，空 = 未关联 */
    private String wellId;

    /** 区块（展示名，关联 COMM_CODING_SORT_DETAIL 显示用） */
    private String wellBlock;

    /** 区块编码 ID，关联 COMM_CODING_SORT_DETAIL.CODING_CODE_ID */
    private String wellBlockCodeId;

    /** 射孔方式：全程固井 / 半程固井 / 滑套压裂 */
    private String perforationMethod;

    /** 井型 */
    private String wellType;

    /** 状态：待生成 / 生成中 / 已完成 */
    private String wellStatus;

    /* ------------------------------------------------------------------
     * 生成状态（非 COMM_WB_WELL 的列，由列表接口按 COMM_WB_WELL_DOC 实时填充）
     *
     * 为什么不用 WELL_STATUS：那一列是建井时写死的「待生成」，之后没有任何地方更新它，
     * 生成成功也不会变。列表里要看的是「这口井现在到底有没有生成结果、到第几版」，
     * 只能从文档表算。用法见 WorkbenchTreeService#fillGeneratedInfo。
     * ------------------------------------------------------------------ */

    /** 是否已生成过工程设计（至少存在一条 DOC_SOURCE='GENERATED' 的记录） */
    private boolean generated = false;

    /** 最新生成版本的展示版本号，三段式，如 1.0.2；未生成时为 null */
    private String latestVersion;

    /** 最新生成版本的文件名 */
    private String latestFileName;

    /** 最新生成版本的完成时间，yyyy-MM-dd HH:mm:ss */
    private String latestGeneratedAt;

    /** 该井生成过多少个版本（含历史版本） */
    private Integer versionCount;

    /* ------------------------------------------------------------------
     * 压裂地质设计（同样由列表接口按 COMM_WB_WELL_DOC 实时填充）
     *
     * 与上面的「生成状态」是两回事：地质设计是**原始输入资料**（用户上传的 docx），
     * 系统生成的工程设计是**输出成果**。两者各自独立计数，不能混用同一个字段。
     * ------------------------------------------------------------------ */

    /** 是否已有压裂地质设计文档（DOC_TYPE='GEOLOGICAL_DESIGN' 且未删除） */
    private boolean hasGeological = false;

    /** 最新一份地质设计的文档 ID，列表/树上的「查看/下载」按它取文件 */
    private String geologicalDocId;

    /** 最新一份地质设计的文件名，用于 tooltip 与「已有 vX」提示 */
    private String geologicalFileName;

    /** 最新一份地质设计的上传时间，yyyy-MM-dd HH:mm:ss */
    private String geologicalUploadedAt;

    /** 该井地质设计共几份（含历史版本） */
    private Integer geologicalCount;

    /** 来源：井库匹配 / 手工创建 */
    private String wellSource;

    /** 同级排序号 */
    private Integer sortNo;

    /** 所属用户 */
    private String userId;

    /** 备注 */
    private String remark;

    /** 是否有效：0=有效 1=逻辑删除 */
    private String bsflag;

    /** 创建时井号已存在（仅返回用，不写库） */
    private boolean existed = false;

    private String createUser;

    private String updateUser;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private Date createDate;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private Date updateDate;
}
