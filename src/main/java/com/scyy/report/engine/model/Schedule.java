package com.scyy.report.engine.model;

import lombok.Data;
import java.util.Date;

/**
 * 定时任务实体
 */
@Data
public class Schedule {

    private Long id;

    /**
     * 任务名称
     */
    private String name;

    /**
     * 关联的报告ID
     */
    private Long reportId;

    /**
     * 触发类型: once, cron
     */
    private String triggerType;

    /**
     * Cron 表达式
     */
    private String cronExpression;

    /**
     * 一次性执行时间
     */
    private Date onceTime;

    /**
     * 是否启用
     */
    private Boolean enabled;

    /**
     * 所有者ID
     */
    private Long ownerId;

    /**
     * 上次执行时间
     */
    private Date lastRunTime;

    /**
     * 下次执行时间
     */
    private Date nextRunTime;

    /**
     * 执行次数
     */
    private Integer runCount;

    /**
     * 创建时间
     */
    private Date createTime;

    /**
     * 更新时间
     */
    private Date updateTime;

    /**
     * 备注
     */
    private String remark;
}
