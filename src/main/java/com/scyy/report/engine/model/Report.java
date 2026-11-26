package com.scyy.report.engine.model;

import lombok.Data;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * 报告实体
 */
@Data
public class Report {

    private Long id;

    /**
     * 报告名称
     */
    private String name;

    /**
     * 报告类型
     */
    private String type;

    /**
     * 报告描述
     */
    private String description;

    /**
     * 内容 JSON (ProseMirror 格式)
     */
    private String contentJson;

    /**
     * 报告状态: DRAFT, PUBLISHED
     */
    private String status;

    /**
     * 所有者ID
     */
    private Long ownerId;

    /**
     * 是否公开
     */
    private Boolean isPublic;

    /**
     * 访问密码
     */
    private String password;

    /**
     * 创建时间
     */
    private Date createTime;

    /**
     * 更新时间
     */
    private Date updateTime;

    /**
     * 版本号
     */
    private Integer version;

    /**
     * 标签列表
     */
    private List<String> tags;

    /**
     * 元数据
     */
    private Map<String, Object> metadata;
}
