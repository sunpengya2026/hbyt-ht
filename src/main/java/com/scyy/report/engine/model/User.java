package com.scyy.report.engine.model;

import lombok.Data;
import java.util.Date;
import java.util.List;

/**
 * 用户实体
 */
@Data
public class User {

    private Long id;

    /**
     * 用户名
     */
    private String username;

    /**
     * 密码（加密存储）
     */
    private String password;

    /**
     * 姓名
     */
    private String name;

    /**
     * 邮箱
     */
    private String email;

    /**
     * 手机号
     */
    private String phone;

    /**
     * 角色: admin, user
     */
    private String role;

    /**
     * 头像 URL
     */
    private String avatar;

    /**
     * 状态: active, disabled
     */
    private String status;

    /**
     * 部门
     */
    private String department;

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

    /**
     * 最后登录时间
     */
    private Date lastLoginTime;
}
