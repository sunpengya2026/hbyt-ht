package com.scyy.report.engine.model;

import lombok.Data;
import java.util.Date;

/**
 * 井实体
 */
@Data
public class Well {
    /**
     * 井ID
     */
    private String wellId;

    /**
     * 井名
     */
    private String wellName;

    /**
     * 井号
     */
    private String wellNumber;

    /**
     * 井型（直井、定向井、水平井）
     */
    private String wellType;

    /**
     * 井型编码
     */
    private String wellTypeCode;

    /**
     * 井别
     */
    private String wellSort;

    /**
     * 井别编码
     */
    private String wellSortCode;

    /**
     * 区块
     */
    private String block;

    /**
     * 区块编码
     */
    private String blockCode;

    /**
     * 井深 (m)
     */
    private Double depth;

    /**
     * 目的层
     */
    private String targetLayer;

    /**
     * 水平段长度 (m)
     */
    private Double horizontalLength;

    /**
     * 压裂段数
     */
    private Integer fracturingStages;

    /**
     * 井状态（待生成、生成中、已完成、已失败）
     */
    private String status;

    /**
     * 创建时间
     */
    private Date createTime;

    /**
     * 更新时间
     */
    private Date updateTime;
}
