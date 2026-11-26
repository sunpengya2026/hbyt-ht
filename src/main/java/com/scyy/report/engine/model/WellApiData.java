package com.scyy.report.engine.model;

import lombok.Data;
import java.util.List;

/**
 * 井API数据响应
 */
@Data
public class WellApiData {
    /**
     * 井深
     */
    private ApiDataItem wellDepth;

    /**
     * 目的层
     */
    private ApiDataItem targetLayer;

    /**
     * 水平段长度
     */
    private ApiDataItem horizontalLength;

    /**
     * 压裂段数
     */
    private ApiDataItem fracturingStages;

    /**
     * 破裂压力
     */
    private ApiDataItem rupturePressure;

    /**
     * 施工排量
     */
    private ApiDataItem displacement;

    /**
     * 入井液量
     */
    private ApiDataItem fluidVolume;

    /**
     * 加砂量
     */
    private ApiDataItem sandVolume;

    /**
     * 所有数据项
     */
    private List<ApiDataItem> allItems;

    /**
     * API数据项
     */
    @Data
    public static class ApiDataItem {
        /**
         * 字段名称
         */
        private String fieldName;

        /**
         * 显示名称
         */
        private String displayName;

        /**
         * 数据值
         */
        private String value;

        /**
         * 单位
         */
        private String unit;

        /**
         * 数据来源（API数据、邻井数据、计算推导、知识库）
         */
        private String source;

        /**
         * 来源标签类型（tag-api, tag-source, tag-calc, tag-std）
         */
        private String sourceTag;

        /**
         * 置信度
         */
        private Double confidence;

        public ApiDataItem() {}

        public ApiDataItem(String fieldName, String displayName, String value, String unit, String source, Double confidence) {
            this.fieldName = fieldName;
            this.displayName = displayName;
            this.value = value;
            this.unit = unit;
            this.source = source;
            this.confidence = confidence;
            this.sourceTag = getSourceTag(source);
        }

        private String getSourceTag(String source) {
            if (source == null) return "tag-api";
            if (source.contains("API") || source.contains("接口")) return "tag-api";
            if (source.contains("邻井") || source.contains("历史")) return "tag-source";
            if (source.contains("计算") || source.contains("推导")) return "tag-calc";
            if (source.contains("标准") || source.contains("规范")) return "tag-std";
            return "tag-api";
        }
    }
}
