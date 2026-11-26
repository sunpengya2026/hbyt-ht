package com.scyy.report.engine.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.sql.Timestamp;

/**
 * 工作台附件。
 * 对应库表 COMM_WB_ATTACHMENT。
 */
@Data
public class WorkbenchAttachment {

    /** 附件主键 */
    private String attachmentId;

    /** 关联工作台井号 */
    private String wbWellId;

    /** 附件类型：MSE / CASING_COLLAR / TOTAL_HC / GAMMA / OTHER */
    private String attachmentType;

    /** 原始文件名 */
    private String fileName;

    /** 文件大小（bytes） */
    private Long fileSize;

    /** 存储路径（相对或绝对路径） */
    private String filePath;

    /** 上传时间 */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private Timestamp uploadTime;

    /** 是否有效：0=有效 1=逻辑删除 */
    private String bsflag;

    private String createUser;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private Timestamp createDate;

    private String updateUser;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private Timestamp updateDate;

    /** 备注 */
    private String remark;
}
