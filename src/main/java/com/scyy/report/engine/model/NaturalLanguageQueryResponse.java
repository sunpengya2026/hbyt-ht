package com.scyy.report.engine.model;

import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * 自然语言数据库查询响应
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@ApiModel(description = "自然语言数据库查询响应")
public class NaturalLanguageQueryResponse {

    @ApiModelProperty(value = "生成的SQL语句")
    private String sql;

    @ApiModelProperty(value = "查询结果数据")
    private List<Map<String, Object>> results;

    @ApiModelProperty(value = "结果行数")
    private Integer rowCount;

    @ApiModelProperty(value = "查询耗时(毫秒)")
    private Long queryTimeMs;

    @ApiModelProperty(value = "总耗时(毫秒)，包含LLM调用时间")
    private Long totalTimeMs;

    @ApiModelProperty(value = "查询的表名列表")
    private List<String> queriedTables;

    @ApiModelProperty(value = "执行状态: success, failed, dry_run")
    private String status;

    @ApiModelProperty(value = "错误信息(如果失败)")
    private String errorMessage;

    @ApiModelProperty(value = "自然语言解释")
    private String explanation;
}
