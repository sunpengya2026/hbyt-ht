
CREATE TABLE demo
(
    id            varchar(32) NOT NULL COMMENT '编号',
    name          varchar(32) NOT NULL COMMENT '名称',
    creator       varchar(64) DEFAULT '' COMMENT '创建者',
    create_time   datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updater       varchar(64) DEFAULT '' COMMENT '更新者',
    update_time   datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '更新时间',
    deleted bit(1) NOT NULL DEFAULT 0 COMMENT '是否删除',
    PRIMARY KEY (id)
);


