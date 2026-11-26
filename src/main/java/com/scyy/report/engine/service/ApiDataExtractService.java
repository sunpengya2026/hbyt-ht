package com.scyy.report.engine.service;

import com.scyy.report.engine.model.Well;
import com.scyy.report.engine.model.WellApiData;
import com.scyy.report.engine.model.WellApiData.ApiDataItem;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * API数据提取服务
 * 模拟从各种API获取井相关数据
 */
@Slf4j
@Service
public class ApiDataExtractService {

    private final WellService wellService;

    public ApiDataExtractService(WellService wellService) {
        this.wellService = wellService;
    }

    /** 井深：为空时返回 0.0，避免 String.format 抛 NPE */
    private static double safeDouble(Double v) {
        return v == null ? 0.0d : v;
    }

    /** 压裂段数：为空时返回 0，供数值运算使用 */
    private static int safeInt(Integer v) {
        return v == null ? 0 : v;
    }

    /**
     * 从API提取井数据
     *
     * @param wellId 井ID
     * @return API数据
     */
    public WellApiData extractWellApiData(String wellId) {
        log.info("开始提取井 {} 的API数据", wellId);

        Well well = wellService.getWellById(wellId);
        if (well == null) {
            log.warn("井 {} 不存在", wellId);
            return new WellApiData();
        }

        WellApiData apiData = new WellApiData();

        // 井深 - 测井API
        apiData.setWellDepth(new ApiDataItem(
                "wellDepth", "井深",
                String.format("%.2f", safeDouble(well.getDepth())), "m",
                "测井API", 0.99
        ));

        // 目的层 - 地质API
        apiData.setTargetLayer(new ApiDataItem(
                "targetLayer", "目的层",
                well.getTargetLayer() == null ? "—" : well.getTargetLayer(), "",
                "地质API", 0.98
        ));

        // 水平段长度 - 工程API
        apiData.setHorizontalLength(new ApiDataItem(
                "horizontalLength", "水平段长度",
                String.valueOf((int) safeDouble(well.getHorizontalLength())), "m",
                "工程API", 0.95
        ));

        // 压裂段数 - 设计API
        apiData.setFracturingStages(new ApiDataItem(
                "fracturingStages", "压裂段数",
                String.valueOf(safeInt(well.getFracturingStages())), "段",
                "设计API", 0.97
        ));

        // 破裂压力 - 测试API (模拟)
        apiData.setRupturePressure(new ApiDataItem(
                "rupturePressure", "破裂压力",
                "52", "MPa",
                "测试API", 0.92
        ));

        // 施工排量 - 施工API (模拟)
        apiData.setDisplacement(new ApiDataItem(
                "displacement", "施工排量",
                "14", "m³/min",
                "施工API", 0.90
        ));

        // 入井液量 - 设计API (模拟)
        int fluidVolume = safeInt(well.getFracturingStages()) * 330; // 每段约330m³
        apiData.setFluidVolume(new ApiDataItem(
                "fluidVolume", "入井液量",
                String.valueOf(fluidVolume), "m³",
                "设计API", 0.88
        ));

        // 加砂量 - 设计API (模拟)
        int sandVolume = safeInt(well.getFracturingStages()) * 66; // 每段约66m³
        apiData.setSandVolume(new ApiDataItem(
                "sandVolume", "加砂量",
                String.valueOf(sandVolume), "m³",
                "设计API", 0.85
        ));

        // 汇总所有数据项
        List<ApiDataItem> allItems = new ArrayList<>();
        allItems.add(apiData.getWellDepth());
        allItems.add(apiData.getTargetLayer());
        allItems.add(apiData.getHorizontalLength());
        allItems.add(apiData.getFracturingStages());
        allItems.add(apiData.getRupturePressure());
        allItems.add(apiData.getDisplacement());
        allItems.add(apiData.getFluidVolume());
        allItems.add(apiData.getSandVolume());
        apiData.setAllItems(allItems);

        log.info("井 {} 的API数据提取完成，共 {} 项", wellId, allItems.size());
        return apiData;
    }

    /**
     * 获取邻井数据
     *
     * @param wellId 井ID
     * @return 邻井数据列表
     */
    public List<ApiDataItem> getNeighborWellData(String wellId) {
        log.info("获取井 {} 的邻井数据", wellId);
        List<ApiDataItem> neighborData = new ArrayList<>();

        // 模拟邻井数据
        neighborData.add(new ApiDataItem(
                "neighborWellName", "邻井名",
                "马平4井", "",
                "邻井数据", 0.95
        ));

        neighborData.add(new ApiDataItem(
                "neighborVerticalDepth", "着陆点垂深",
                "1421.76", "m",
                "邻井数据", 0.92
        ));

        neighborData.add(new ApiDataItem(
                "coalInterval", "煤层段进尺",
                "821", "m",
                "邻井数据", 0.90
        ));

        neighborData.add(new ApiDataItem(
                "pureCoalInterval", "纯煤进尺",
                "821", "m",
                "邻井数据", 0.90
        ));

        return neighborData;
    }

    /**
     * 获取技术标准数据
     *
     * @param wellId 井ID
     * @return 技术标准数据列表
     */
    public List<ApiDataItem> getTechnicalStandards(String wellId) {
        log.info("获取井 {} 的技术标准", wellId);
        List<ApiDataItem> standards = new ArrayList<>();

        standards.add(new ApiDataItem(
                "fluidType", "压裂液类型",
                "滑溜水+冻胶混合体系", "",
                "技术标准", 0.98
        ));

        standards.add(new ApiDataItem(
                "displacementRange", "施工排量范围",
                "12-16", "m³/min",
                "技术标准", 0.95
        ));

        standards.add(new ApiDataItem(
                "proppantType", "支撑剂类型",
                "40-70目陶粒", "",
                "技术标准", 0.92
        ));

        standards.add(new ApiDataItem(
                "cementingMethod", "固井方式",
                "全程固井压裂", "",
                "技术标准", 0.90
        ));

        return standards;
    }
}
