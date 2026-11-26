package com.scyy.report.engine.model.perforation;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 分段射孔优化所需的全部曲线与套管数据容器。
 *
 * <p>所有数据在内存中维护，不持久化中间结果。由 {@link com.scyy.report.engine.service.perforation.CurveDataParser}
 * 从上传的 xlsx/docx 文件中解析生成。
 */
@Data
public class ClusterCurveData {

    /** 机械比能（MSE）曲线：MD → MSE(MPa·m^(1/2)) */
    private List<CurvePoint> mseCurve = new ArrayList<>();

    /** 全烃值曲线：MD → 全烃含量(%) */
    private List<CurvePoint> totalHydrocarbon = new ArrayList<>();

    /** 自然伽马曲线：MD → GR(API) */
    private List<CurvePoint> gammaCurve = new ArrayList<>();

    /** 夹层时差曲线：MD → AC(μs/m) */
    private List<CurvePoint> acCurve = new ArrayList<>();

    /*
     * ============================================================
     *  钻井参数曲线（来自「机械比能数据表」同名文件）
     * ============================================================
     *
     * 这 6 条曲线在同一份 xlsx 里是不同的列，不用单独上传文件：
     *   井深 / 钻压 / 钻速 / 转速 / 井斜 / 入口流量 / 入口密度 / 地层应力 / MSE / pressure_mse
     *
     * ⚠️ MSE 与 pressure_mse 是**两条不同的曲线**，不要混为一谈：
     *   MSE          —— 机械比能，量级 0.5~36（本井实测）
     *   pressure_mse —— 压力型 MSE，量级 20~41
     * 早期版本只认 MSE，把 pressure_mse 丢了。
     *
     * 注意：钻压 / 转速 / 地层应力 在部分井的整份文件里是**恒定值**
     * （如本井钻压恒 40、转速恒 30、地层应力恒 19），画出来是一条水平线，
     * 这不是数据缺失，前端要在提示文案里区分「恒值」与「无数据」。
     */

    /** pressure_mse 曲线：MD → pressure_mse */
    private List<CurvePoint> pressureMseCurve = new ArrayList<>();

    /** 地层应力曲线：MD → 地层应力(MPa) */
    private List<CurvePoint> stressCurve = new ArrayList<>();

    /** 钻速曲线：MD → ROP(m/h) */
    private List<CurvePoint> ropCurve = new ArrayList<>();

    /** 钻压曲线：MD → WOB(kN) */
    private List<CurvePoint> wobCurve = new ArrayList<>();

    /** 转速曲线：MD → RPM(r/min) */
    private List<CurvePoint> rpmCurve = new ArrayList<>();

    /** 井斜曲线：MD → 井斜(°)；仅作参考，默认不画 */
    private List<CurvePoint> inclinationCurve = new ArrayList<>();

    /**
     * 套管接箍明细（含下深/顶深/单根长度），按 md 升序。
     *
     * <p>这是接箍数据的**权威来源**：簇顶深、簇底深、封隔器位置的避让与夹持
     * 全部走 {@link #collarDepths()} 取「下深」，不要各自去读别的集合。
     */
    private List<CasingCollar> casingCollars = new ArrayList<>();

    /**
     * 套管接箍深度列表，单位：m；由单列纯数字识别得到。
     *
     * <p>⚠️ 这是 {@link #casingCollars} 的**派生视图**，仅供「只关心深度」的
     * 老代码与前端画曲线使用（接口里 {@code curves.casingCollarDepths} 一直下发它）。
     * 需要「上下夹持」这类带邻接关系的计算时必须用 {@link #casingCollars}，
     * 因为这里只有裸深度，分不清哪根在上哪根在下（虽然深度值本身可比大小，
     * 但缺失了「是否为人为录入的连续套管」这一层校验）。
     *
     * <p>由 {@link #collarDepths()} 从 {@code casingCollars} 派生，
     * 写入请统一走 {@link #addCollar(CasingCollar)}。
     */
    private List<Double> casingCollarDepths = new ArrayList<>();

    /**
     * 追加一个接箍，同时维护 {@link #casingCollarDepths} 这个派生列表。
     *
     * @param collar 接箍
     */
    public void addCollar(CasingCollar collar) {
        if (collar == null) return;
        casingCollars.add(collar);
        casingCollarDepths.add(collar.getMd());
    }

    /**
     * 追加一个只有下深的接箍（最常用：套管接箍数据表只取「下深」一列）。
     *
     * @param md 接箍下深(m)
     */
    public void addCollar(double md) {
        addCollar(CasingCollar.of(md));
    }

    /**
     * 取全部接箍下深，升序。
     *
     * <p>三种存储形态下都能给出正确的值：
     * <ul>
     *   <li>新代码走 {@link #addCollar} → 两个集合同步，直接用；</li>
     *   <li>老代码只往 {@code casingCollarDepths} 里 add（如
     *       {@code PerforationDesignAgent.parseCurveFiles} 的 merge 分支）→ 用它；</li>
     *   <li>外部直接 setter 覆盖了其中一个 → 取非空的那个。</li>
     * </ul>
     * 这一点很要紧：只要有一条路径漏同步，接箍避让就会静默失效，
     * 而整张表**不会报任何错**，只是那一列空着。
     *
     * @return 升序的下深列表，永不为 null
     */
    public List<Double> collarDepths() {
        List<Double> src = new ArrayList<>();
        if (casingCollarDepths != null) {
            for (Double d : casingCollarDepths) {
                if (d != null) src.add(d);
            }
        }
        if (casingCollars != null) {
            for (CasingCollar c : casingCollars) {
                if (c != null) src.add(c.getMd());
            }
        }
        if (src.isEmpty()) return new ArrayList<>();
        java.util.Collections.sort(src);
        // 去重：两条来源可能有重复（addCollar 会写两边，若有人又手动 add 一次）
        List<Double> out = new ArrayList<>(src.size());
        Double prev = null;
        for (Double d : src) {
            if (prev == null || Math.abs(d - prev) > 1e-6) {
                out.add(d);
                prev = d;
            }
        }
        return out;
    }

    /** 是否有可用的接箍数据 */
    public boolean hasCollars() {
        return !collarDepths().isEmpty();
    }

    /**
     * 按 MD 查找最近的 MSE 值（取最近点）。
     *
     * @param md 目标深度(m)
     * @return 对应 MSE 值，无数据时返回 null
     */
    public Double findMseAt(double md) {
        return findValueAt(mseCurve, md);
    }

    /**
     * 按 MD 查找最近的全烃值。
     *
     * @param md 目标深度(m)
     * @return 对应全烃值(%), 无数据时返回 null
     */
    public Double findTotalHydrocarbonAt(double md) {
        return findValueAt(totalHydrocarbon, md);
    }

    /**
     * 按 MD 查找最近的伽马值。
     *
     * @param md 目标深度(m)
     * @return 对应伽马值(API), 无数据时返回 null
     */
    public Double findGammaAt(double md) {
        return findValueAt(gammaCurve, md);
    }

    /**
     * 按 MD 查找最近的夹层时差值。
     *
     * @param md 目标深度(m)
     * @return 对应 AC 值(μs/m), 无数据时返回 null
     */
    public Double findAcAt(double md) {
        return findValueAt(acCurve, md);
    }

    /**
     * 在有序曲线上查找与目标 MD 最近点的值。
     *
     * @param curve 曲线点列表
     * @param md    目标深度(m)
     * @return 最近点的 value，曲线为空时返回 null
     */
    private static Double findValueAt(List<CurvePoint> curve, double md) {
        if (curve == null || curve.isEmpty()) {
            return null;
        }
        CurvePoint nearest = null;
        double minDist = Double.MAX_VALUE;
        for (CurvePoint p : curve) {
            double dist = Math.abs(p.getMd() - md);
            if (dist < minDist) {
                minDist = dist;
                nearest = p;
            }
        }
        return nearest == null ? null : nearest.getValue();
    }

    /**
     * 获取指定深度区间内的 MSE 点集（含端点），按 MD 升序。
     */
    public List<CurvePoint> mseInRange(double mdMin, double mdMax) {
        return pointsInRange(mseCurve, mdMin, mdMax);
    }

    /**
     * 获取指定深度区间内的全烃点集（含端点），按 MD 升序。
     */
    public List<CurvePoint> totalHydrocarbonInRange(double mdMin, double mdMax) {
        return pointsInRange(totalHydrocarbon, mdMin, mdMax);
    }

    private static List<CurvePoint> pointsInRange(List<CurvePoint> curve, double mdMin, double mdMax) {
        List<CurvePoint> out = new ArrayList<>();
        if (curve == null) {
            return out;
        }
        double lo = Math.min(mdMin, mdMax);
        double hi = Math.max(mdMin, mdMax);
        for (CurvePoint p : curve) {
            if (p.getMd() >= lo && p.getMd() <= hi) {
                out.add(p);
            }
        }
        out.sort((a, b) -> Double.compare(a.getMd(), b.getMd()));
        return out;
    }
}
