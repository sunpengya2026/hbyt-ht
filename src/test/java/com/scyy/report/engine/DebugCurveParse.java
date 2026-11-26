package com.scyy.report.engine;

import com.scyy.report.engine.model.perforation.ClusterCurveData;
import com.scyy.report.engine.service.perforation.CurveDataParser;

import java.io.FileInputStream;
import java.io.InputStream;

/**
 * 独立验证：真实「机械比能数据表.xlsx」经 CurveDataParser 后各曲线点数。
 * 目的：定位 5 条新曲线 0 点的原因（列映射 / 单元格类型 / 空值）。
 */
public class DebugCurveParse {

    public static void main(String[] args) throws Exception {
        String path = "data/attachments/W_mw3h14pa_bs3ho1/A_mw3jlnbq_7h2pa5_机械比能数据表.xlsx";
        CurveDataParser parser = new CurveDataParser();
        try (InputStream in = new FileInputStream(path)) {
            ClusterCurveData d = parser.parse(in, "机械比能数据表.xlsx");
            System.out.println("MSE          = " + d.getMseCurve().size());
            System.out.println("pressureMse  = " + d.getPressureMseCurve().size());
            System.out.println("stress       = " + d.getStressCurve().size());
            System.out.println("rop          = " + d.getRopCurve().size());
            System.out.println("wob          = " + d.getWobCurve().size());
            System.out.println("rpm          = " + d.getRpmCurve().size());
            System.out.println("inclination  = " + d.getInclinationCurve().size());
            System.out.println("totalHC      = " + d.getTotalHydrocarbon().size());
            System.out.println("gamma        = " + d.getGammaCurve().size());
            System.out.println("ac           = " + d.getAcCurve().size());
            System.out.println("collar       = " + d.getCasingCollarDepths().size());
            if (!d.getPressureMseCurve().isEmpty()) {
                System.out.println("pressureMse 首点 = " + d.getPressureMseCurve().get(0).getMd()
                        + " / " + d.getPressureMseCurve().get(0).getValue());
            }
            if (!d.getWobCurve().isEmpty()) {
                System.out.println("wob 首点 = " + d.getWobCurve().get(0).getMd()
                        + " / " + d.getWobCurve().get(0).getValue());
            }
        }
    }
}
