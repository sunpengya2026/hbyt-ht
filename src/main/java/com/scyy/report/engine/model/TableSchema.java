package com.scyy.report.engine.model;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 数据库表结构信息
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@ApiModel(description = "数据库表结构信息")
public class TableSchema {

    @ApiModelProperty(value = "表名称")
    private String tableName;

    @ApiModelProperty(value = "表注释/说明")
    private String tableComment;

    @ApiModelProperty(value = "字段列表")
    private List<ColumnInfo> columns;

    @ApiModelProperty(value = "主键字段")
    private List<String> primaryKeys;

    /**
     * 字段信息
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColumnInfo {

        @ApiModelProperty(value = "字段名称")
        private String columnName;

        @ApiModelProperty(value = "字段类型")
        private String dataType;

        @ApiModelProperty(value = "字段注释/说明")
        private String columnComment;

        @ApiModelProperty(value = "是否可为空")
        private Boolean nullable;

        @ApiModelProperty(value = "默认值")
        private String defaultValue;

        @ApiModelProperty(value = "是否为主键")
        private Boolean isPrimaryKey;
    }
}
