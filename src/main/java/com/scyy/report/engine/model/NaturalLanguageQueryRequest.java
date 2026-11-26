package com.scyy.report.engine.model;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

import javax.validation.constraints.NotBlank;
import java.util.List;

/**
 * 自然语言数据库查询请求
 */
@Data
@ApiModel(description = "自然语言数据库查询请求")
public class NaturalLanguageQueryRequest {

    @ApiModelProperty(value = "自然语言查询语句", required = true, example = "查询最近一周的压裂井次数据")
    @NotBlank(message = "查询语句不能为空")
    private String query;

    @ApiModelProperty(value = "表名列表，为空则查询所有表", example = "[\"well_info\", \"fracturing_record\"]")
    private List<String> tables;

    @ApiModelProperty(value = "返回结果的最大行数", example = "100")
    private Integer maxRows = 100;

    @ApiModelProperty(value = "是否返回SQL语句本身", example = "false")
    private Boolean returnSql = false;

    @ApiModelProperty(value = "是否仅生成SQL不执行", notes = "为true时只返回SQL，不执行查询", example = "false")
    private Boolean dryRun = false;

    @ApiModelProperty(value = "数据库类型", notes = "可指定查询的数据库类型，不指定则使用主数据库", example = "dm8")
    private String databaseType;

    @ApiModelProperty(value = "数据源ID", notes = "可指定查询特定数据源，不指定则使用主数据库")
    private Long dataSourceId;
}
