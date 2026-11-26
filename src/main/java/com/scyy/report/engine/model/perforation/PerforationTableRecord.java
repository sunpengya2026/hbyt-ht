package com.scyy.report.engine.model.perforation;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 射孔方案表读取结果。
 *
 * <p>两张表各自带一个「表头 + 明细」结构，前端拿到后可直接渲染两个 el-table。
 */
@Data
public class PerforationTableRecord {

    /** 表头 ID */
    private String tableId;

    /** 工作台井号 ID */
    private String wbWellId;

    /** 井号名称 */
    private String wellName;

    /** 表类型：SEG_PLAN / CRUSH_IDX */
    private String tableType;

    /** 表类型中文名 */
    private String tableTypeName;

    /** 版本号 */
    private Integer versionNo;

    /** 是否当前版本 */
    private String isCurrent;

    /** 射孔方式 */
    private String perforationMethod;

    /** 避让距离参数 */
    private Double avoidDistance;

    /** MSE 阈值参数 */
    private Double mseThreshold;

    /** 最大移动距离参数 */
    private Double maxShift;

    /** 调整计数（MSE 优化） */
    private Integer adjustMseCnt;

    /** 调整计数（避让） */
    private Integer adjustPackerCnt;

    /** 明细行数 */
    private Integer rowCount;

    /**
     * 「（3）煤岩破碎指数图」上传的图片文档 ID（2026-11-14 起改为用户上传）。
     *
     * <p>为空表示该版本没有上传过图片，前端回退到系统自动绘制的多道曲线图。
     * 与 {@link PerforationTableSaveRequest#getCrushChartDocId()} 同义。
     */
    private String crushChartDocId;

    /** 上传图片的原始文件名 */
    private String crushChartFileName;

    /** 备注 */
    private String remark;

    /** 创建人 */
    private String createUser;

    /** 创建时间（yyyy-MM-dd HH:mm:ss） */
    private String createDate;

    /** 修改时间（yyyy-MM-dd HH:mm:ss） */
    private String updateDate;

    /** 分段射孔方案计算明细 */
    private List<PerforationTableSaveRequest.SegPlanRow> segPlan = new ArrayList<>();

    /** 煤岩破碎指数明细 */
    private List<PerforationTableSaveRequest.CrushIdxRow> crushIdx = new ArrayList<>();
}
