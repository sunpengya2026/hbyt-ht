package com.scyy.report.engine.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.util.Date;

/**
 * 工作台「对象树」- 文件夹节点。
 *
 * 对应库表 COMM_WB_FOLDER。
 * PARENT_ID 为空表示位于根节点下（一级文件夹）。
 */
@Data
public class WbFolder {

    /** 文件夹主键 */
    private String folderId;

    /** 父文件夹 id，空 = 根节点下 */
    private String parentId;

    /** 文件夹名称 */
    private String folderName;

    /** 层级路径，如「郑58井组 / 水平井」，用于前端展示 */
    private String folderPath;

    /** 同级排序号 */
    private Integer sortNo;

    /** 所属用户 */
    private String userId;

    /** 备注 */
    private String remark;

    /** 是否有效：0=有效 1=逻辑删除 */
    private String bsflag;

    private String createUser;

    private String updateUser;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private Date createDate;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
    private Date updateDate;
}
