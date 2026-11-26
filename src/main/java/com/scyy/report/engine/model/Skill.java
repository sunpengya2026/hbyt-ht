package com.scyy.report.engine.model;

import lombok.Data;
import java.util.Date;
import java.util.List;

/**
 * 技能包实体
 * 技能包 = 公用动态节点模板，可复用
 */
@Data
public class Skill {

    private Long id;

    /**
     * 技能包名称
     */
    private String name;

    /**
     * 技能包描述
     */
    private String description;

    /**
     * 分类
     */
    private String category;

    /**
     * 所有者ID
     */
    private Long ownerId;

    /**
     * 是否公开（超管创建的都是公开的）
     */
    private Boolean isPublic;

    /**
     * 使用次数
     */
    private Integer usageCount;

    /**
     * 配置 JSON（结构同 ReportNode）
     */
    private String configJson;

    /**
     * 标签
     */
    private List<String> tags;

    /**
     * 创建时间
     */
    private Date createTime;

    /**
     * 更新时间
     */
    private Date updateTime;
}
