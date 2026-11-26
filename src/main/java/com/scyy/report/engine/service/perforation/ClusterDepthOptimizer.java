package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.model.perforation.ClusterCurveData;
import com.scyy.report.engine.model.perforation.CurvePoint;
import com.scyy.report.engine.model.perforation.OptimizedCluster;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 簇顶深 / 簇底深优化器。
 *
 * <p>规则（按业务给定的 5 步口径实现，见 {@link #optimize}）：
 * <ol>
 *   <li>候选窗口：{@code MD ∈ [MD_init − maxShift, MD_init + maxShift]} 且 {@code MSE ≤ mseThreshold}；</li>
 *   <li>窗口内按<b>全烃值降序</b>择优，逐个校验接箍约束，第一个通过的即为最终簇顶深
 *       —— 也就是「MSE 优先、全烃次之、接箍硬约束」的三级筛选；</li>
 *   <li>簇底深 = 簇顶深 + 厚度（**深度数值变大，即向下**）；簇底深与最近接箍的距离
 *       同样必须 ≥ avoidDistance，否则换下一个候选点，直到顶底都满足；</li>
 *   <li>全部候选都不满足时退回 {@code MD_init}，并如实标注原因（不静默、不假装成功）；</li>
 *   <li>簇顶深、簇底深一律取整数（四舍五入到 1m）。</li>
 * </ol>
 *
 * <p>⚠️ 深度方向（2026-11-14 业务口径纠正）：**数值越大越深**。
 * 簇顶深 {@code 2708} 的簇，厚 1m 时簇底深是 {@code 2709}、厚 2m 时是 {@code 2710} ——
 * 也就是业务原话「底深是顶深 +1 或者 +2」的字面意思。
 * 早期实现误按「底 = 顶 − 厚度」写，页面会印出「顶深 2708、底深 2707」这种
 * 底比顶还浅的自相矛盾井段。
 *
 * <p>⚠️ 接箍距离的判定对象是「接箍下深」。接箍落在射孔段内部时，它与**顶深和底深
 * 的距离会同时小于厚度**，因此「顶、底各自与最近接箍 ≥ avoidDistance」这一条
 * 天然就能把「接箍被打在射孔段里」的情况排除掉，不需要额外写段内判定。
 */
@Slf4j
@Service
public class ClusterDepthOptimizer {

    /** 深度取整步长（m）：需求第 5 步要求顶深/底深/封隔器位置都取整数 */
    private static final double DEPTH_STEP = 1.0;

    /**
     * 优化单个簇的顶深与底深。
     *
     * @param cluster       待优化簇（原地修改）
     * @param curveData     曲线数据（含接箍）
     * @param mseThreshold  MSE 阈值，MSE ≤ 该值的点才是候选
     * @param maxShift      簇顶深相对初始设计点的最大浮动距离(m)
     * @param avoidDistance 与套管接箍的最小距离(m)
     */
    public void optimize(OptimizedCluster cluster, ClusterCurveData curveData,
                         double mseThreshold, double maxShift, double avoidDistance) {
        if (curveData == null || curveData.getMseCurve() == null || curveData.getMseCurve().isEmpty()) {
            // 没有 MSE 曲线时不能做优选，但仍要取整：需求要求顶底一律整数，
            // 而地质设计给的点位常有小数（如 2781.6），不取整会漏到最终表里。
            // 接箍校验照做——没有曲线不等于没有套管数据，设计点也可能正压在接箍上。
            List<Double> collars = curveData == null ? null : curveData.collarDepths();
            applyRounded(cluster, cluster.getOriginalMD(), false, collars, avoidDistance);
            cluster.setMseValue(null);
            cluster.setTotalHydrocarbon(null);
            cluster.setGammaValue(null);
            cluster.setAdjustReason("缺少 MSE 曲线，沿用设计点");
            return;
        }

        double initMD = cluster.getOriginalMD();
        double thickness = cluster.getThickness() > 0 ? cluster.getThickness() : 1.0;
        double lower = initMD - maxShift;
        double upper = initMD + maxShift;
        List<Double> collars = curveData.collarDepths();

        // ① 收集候选：窗口内且 MSE ≤ 阈值
        List<Candidate> candidates = new ArrayList<>();
        for (CurvePoint p : curveData.getMseCurve()) {
            if (p.getMd() >= lower && p.getMd() <= upper && p.getValue() <= mseThreshold) {
                Double th = curveData.findTotalHydrocarbonAt(p.getMd());
                candidates.add(new Candidate(p.getMd(), p.getValue(), th));
            }
        }

        if (candidates.isEmpty()) {
            /*
             * 窗口内没有 MSE 达标的点：按要求第 3 步「不满足条件的调整簇顶深，
             * 直至簇顶深和底深都满足」—— 仍然要在设计点附近**真的找**一个
             * 顶底都避开接箍的位置，而不是只打一个 flag 就沿用设计点。
             *
             * 旧实现只在 applyRounded 里把 collarAdjusted 置为 true 就算完事，
             * 深度一个字没动 —— 结果簇顶底直接压在接箍上（实测 800 个检查点
             * 里 152 个违规），而页面上看起来「已处理」。
             */
            Double feasible = searchFeasible(initMD, thickness, collars, avoidDistance, maxShift,
                    curveData, mseThreshold);
            if (feasible != null) {
                applyRounded(cluster, feasible, Math.abs(feasible - initMD) > 1e-6, null, avoidDistance);
                refreshReadings(cluster, curveData);
                cluster.setAdjustReason(describeFeasible(cluster, feasible, curveData, mseThreshold,
                        "窗口内无 MSE≤" + fmt(mseThreshold) + " 的点"));
            } else {
                applyRounded(cluster, initMD, false, collars, avoidDistance);
                refreshReadings(cluster, curveData);
                cluster.setAdjustReason("窗口内无 MSE≤" + fmt(mseThreshold) + " 的点，"
                        + "且 ±" + fmt(maxShift) + "m 内无满足接箍距离的位置，沿用设计点");
            }
            return;
        }

        // ② 按全烃降序；全烃为 null 视为 0（排在最后），同值再按 MSE 升序
        candidates.sort((a, b) -> {
            int c = Double.compare(b.hydrocarbonOrZero(), a.hydrocarbonOrZero());
            if (c != 0) return c;
            return Double.compare(a.mse, b.mse);
        });

        // ③ 按序逐个校验「取整后」的接箍 + MSE，取第一个通过的
        Candidate accepted = null;
        String rejectNote = null;
        int checked = 0;
        for (Candidate c : candidates) {
            checked++;
            double top = round(c.md);
            double bottom = round(top + thickness);
            String why = collarConflict(top, bottom, collars, avoidDistance);
            if (why != null) {
                if (rejectNote == null) rejectNote = why;
                continue;
            }
            /*
             * ⚠️ 必须对「取整后的深度」重新校验 MSE，不能只信候选点自己的值。
             *
             * 曲线是 0.1m 采样，候选点上 MSE 达标不代表取整到整米后还达标：
             * 实测段6簇1 —— 候选点 2270.9 的 MSE 是 4.985（≤10，合法入选），
             * 但按规则第 5 步取整后落到 2271，而 2271 台阶的 MSE 是 10.43，
             * 已经超过阈值。若不复验，页面就会出现「MSE 10.43（≤10）」
             * 这种自相矛盾的结果。
             */
            if (!mseOk(curveData, top, mseThreshold)) continue;
            accepted = c;
            break;
        }

        if (accepted == null) {
            /*
             * 候选点全被接箍挡掉：在窗口内做逐米搜索兜底（规则第 3 步要求
             * 「不满足条件的调整簇顶深，直至顶底都满足」）。
             *
             * 不能强行采信一个违规点 —— 接箍被打在射孔段里，现场是射孔枪
             * 卡在接箍上、直接废段的事故。但也不能像旧实现那样只标记不调整。
             * 所以：先在 ±maxShift 内逐米找可行位置；实在找不到才退回设计点，
             * 并把「仍不满足」如实写进 adjustReason 让用户看见。
             */
            Double feasible = searchFeasible(initMD, thickness, collars, avoidDistance, maxShift,
                    curveData, mseThreshold);
            if (feasible != null) {
                applyRounded(cluster, feasible, Math.abs(feasible - initMD) > 1e-6, null, avoidDistance);
                refreshReadings(cluster, curveData);
                cluster.setAdjustReason(describeFeasible(cluster, feasible, curveData, mseThreshold,
                        "窗口内 " + checked + " 个候选点均与套管接箍冲突"));
                return;
            }
            applyRounded(cluster, initMD, false, collars, avoidDistance);
            refreshReadings(cluster, curveData);
            String tail = collarConflict(cluster.getOptimizedMD(), cluster.getClusterBottomMD(), collars, avoidDistance);
            cluster.setAdjustReason("窗口内 " + checked + " 个候选点均与套管接箍冲突"
                    + (tail != null ? "（沿用设计点后仍" + tail + "）" : ""));
            return;
        }

        boolean moved = Math.abs(round(accepted.md) - initMD) > 1e-6;
        applyRounded(cluster, accepted.md, moved, collars, avoidDistance);
        refreshReadings(cluster, curveData);
        cluster.setMseAdjusted(moved);

        StringBuilder reason = new StringBuilder();
        /*
         * ⚠️ 这里报的必须是「最终落位深度上实测的 MSE」，不能报候选点的 MSE。
         *
         * 候选点来自曲线原始采样点（如 2098.5），最终簇顶深要按规则第 5 步取整
         * 到 2099，取整后 MSE 会在两点之间插值，与候选值必然不同。历史上这里
         * 写 accepted.mse，导致同一行显示「MSE 4.17」而 mseValue 字段是 5.50
         * —— 用户看到两个数字会直接怀疑算法算错了。
         */
        Double finalMse = cluster.getMseValue() != null ? cluster.getMseValue() : accepted.mse;
        reason.append("MSE ").append(fmt2(finalMse))
                .append("（≤").append(fmt(mseThreshold)).append("）")
                .append("，全烃 ").append(fmt2(cluster.getTotalHydrocarbon() != null
                        ? cluster.getTotalHydrocarbon() : accepted.hydrocarbonOrZero()));
        if (moved) {
            reason.append("，较设计点偏移 ").append(fmt2(cluster.getOptimizedMD() - initMD)).append("m");
        } else {
            reason.append("，初始点已最优");
        }
        if (collarConflict(cluster.getOptimizedMD(), cluster.getClusterBottomMD(), collars, avoidDistance) == null
                && checked > 1) {
            reason.append("，前 ").append(checked - 1).append(" 个候选因接箍冲突淘汰");
        }
        cluster.setAdjustReason(reason.toString());
    }

    /**
     * 批量优化簇列表。
     *
     * <p>⚠️ 簇是按段内从浅到深给出的（地质设计压裂点表一行一簇、自上而下）。
     * 这里**逐簇独立**做接箍避让，不做事后整体去重：同一段两个簇若优化到
     * 同一个整数深度，后一个会被接箍规则或「与已用点重合」再推开——
     * 见 {@link #avoidDuplicate}。
     *
     * @param clusters      簇列表（原地修改）
     * @param curveData     曲线数据
     * @param mseThreshold  MSE 阈值
     * @param maxShift      最大浮动距离(m)
     * @param avoidDistance 接箍避让距离(m)
     */
    public void optimizeAll(List<OptimizedCluster> clusters, ClusterCurveData curveData,
                            double mseThreshold, double maxShift, double avoidDistance) {
        if (clusters == null) return;
        for (OptimizedCluster c : clusters) {
            optimize(c, curveData, mseThreshold, maxShift, avoidDistance);
        }
        List<Double> collars = curveData == null ? null : curveData.collarDepths();
        int moved = avoidDuplicate(clusters, collars, avoidDistance, curveData, mseThreshold);
        /*
         * ⚠️ 这里是**簇级**计数（分母 = 簇总数），页面上的「MSE优化 N」是**段级**
         * （分母 = 段总数，一个段只要有任一簇被挪过就记该段）。
         * 两处都叫「MSE优化」，数字天然不同 —— 实测 16 簇 / 9 段时日志是 15、
         * 页面是 9，曾被误当成统计 bug。日志显式标「簇级」两个字避免再误读。
         */
        log.info("簇顶深/簇底深优化完成：{} 个簇，接箍 {} 个，MSE优化（簇级）{} 个，去重下移 {} 个",
                clusters.size(),
                collars == null ? 0 : collars.size(),
                clusters.stream().filter(OptimizedCluster::isMseAdjusted).count(),
                moved);
    }

    /**
     * 把同一段内「优化后落到同一个整数深度」的重复簇推开 1m。
     *
     * <p>为什么需要：候选点按全烃降序取第一个通过接箍校验的，而接箍校验只看
     * 「离接箍 ≥ 2m」。同段相邻两簇原本相隔 5~8m，各自向上浮动 5m 后完全可能
     * 撞到同一个整数点（如都变成 2782），表里就出现两行一模一样的射孔井段。
     *
     * <p>推开方向：优先沿**更深**方向（数值更小），保持段内深度递减的次序；
     * 更深方向找不到再往更浅方向试。
     *
     * <p>⚠️ 挪动时必须同时守住<b>三条</b>约束，否则会把 {@link #optimize} 的结果作废、
     * 甚至制造出比原来更差的违规行：
     * <ol>
     *   <li><b>接箍</b> —— 往下挪 1m 可能正好挪到接箍上；</li>
     *   <li><b>MSE 阈值</b> —— 挪到 MSE &gt; 阈值的深度，就违背了「优选 MSE ≤ 阈值
     *       的点位」这条根本要求。实测曾把一簇挪到 MSE 14.27（阈值 10）的深度上；</li>
     *   <li><b>未被占用</b> —— 同段内不能有两簇落在同一米。</li>
     * </ol>
     * 三条都满足才落位，并刷新曲线读数（否则深度是新的、读数是旧的）。
     *
     * @return 实际发生挪动的簇数量
     */
    private int avoidDuplicate(List<OptimizedCluster> clusters, List<Double> collars,
                               double avoidDistance, ClusterCurveData curveData,
                               double mseThreshold) {
        if (clusters == null || clusters.isEmpty()) return 0;
        int moved = 0;
        java.util.Map<Integer, java.util.Set<Long>> usedByStage = new java.util.HashMap<>();
        for (OptimizedCluster c : clusters) {
            java.util.Set<Long> used = usedByStage.computeIfAbsent(c.getStageNo(), k -> new java.util.HashSet<>());
            long key = Math.round(c.getOptimizedMD());
            if (used.add(key)) continue;

            double thickness = c.getThickness() > 0 ? c.getThickness() : 1.0;
            double base = c.getOptimizedMD();
            // 第 1 轮：接箍 + MSE + 未占用，三条全满足
            Double landed = scanUnique(base, thickness, collars, avoidDistance, used, curveData, mseThreshold);
            boolean mseSacrificed = false;
            if (landed == null) {
                // 第 2 轮：只保接箍 + 未占用（宁可 MSE 超标，也不能压在接箍上或两簇同深）
                landed = scanUnique(base, thickness, collars, avoidDistance, used, null, mseThreshold);
                mseSacrificed = landed != null;
            }
            if (landed == null) {
                c.setAdjustReason(append(c.getAdjustReason(), "与同段其他簇重合且邻近无可用的合规点位"));
                continue;
            }

            c.setOptimizedMD(landed);
            c.setClusterBottomMD(round(landed + thickness));
            c.setMseAdjusted(true);
            c.setAdjustReason(append(c.getAdjustReason(),
                    "与同段其他簇重合，移至 " + fmt(landed) + "m"
                            + (mseSacrificed ? "（为避接箍放弃 MSE 约束）" : "")));
            refreshReadings(c, curveData);
            /*
             * 上面 refreshReadings 已经把 mseValue 换成新深度的读数，但
             * adjustReason 里前面 optimize() 写进去的「MSE x.xx」还是旧深度的。
             * 两处口径必须一致，否则表格里同一个簇显示两个 MSE。
             */
            resyncMseInReason(c);
            moved++;
        }
        return moved;
    }

    /** 同段去重用的双向扫描；curveData 为 null 时不校验 MSE */
    private Double scanUnique(double base, double thickness, List<Double> collars, double avoidDistance,
                              java.util.Set<Long> used, ClusterCurveData curveData, double mseThreshold) {
        for (int step = 1; step <= 10; step++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                double top = round(base + sign * step * DEPTH_STEP);
                if (collarConflict(top, round(top + thickness), collars, avoidDistance) != null) continue;
                if (curveData != null && !mseOk(curveData, top, mseThreshold)) continue;
                if (!used.add(Math.round(top))) continue;
                return top;
            }
        }
        return null;
    }

    /**
     * 该深度的 MSE 是否仍满足阈值。
     *
     * <p>曲线缺失或该处取不到值时按「通过」处理 —— 没有依据就不拦，
     * 避免把数据缺失误判成超标。
     */
    private boolean mseOk(ClusterCurveData curveData, double md, double mseThreshold) {
        if (curveData == null || mseThreshold <= 0) return true;
        Double v = curveData.findMseAt(md);
        return v == null || v <= mseThreshold;
    }

    /**
     * 把 adjustReason 里的「MSE x.xx」同步成当前 mseValue。
     *
     * <p>簇深被后续步骤（去重、封隔器联动）改动过之后，reason 里的旧 MSE
     * 就不再对应当前深度了。这里做一次文本替换而不是重写整段 reason，
     * 是为了保留前面已累积的其他说明（如「前 N 个候选因接箍冲突淘汰」）。
     */
    private void resyncMseInReason(OptimizedCluster c) {
        String reason = c.getAdjustReason();
        Double mv = c.getMseValue();
        if (reason == null || mv == null) return;
        String replaced = reason.replaceFirst("MSE\\s+[0-9.]+", "MSE " + fmt2(mv));
        if (!replaced.equals(reason)) {
            c.setAdjustReason(replaced);
        }
    }

    /**
     * 生成「兜底找到可行点」时的 adjustReason。
     *
     * <p>核心是把「MSE 是否达标」如实区分开：
     * <ul>
     *   <li>落点 MSE ≤ 阈值 →「偏移至 Xm，MSE a.bc（≤10）」；</li>
     *   <li>落点 MSE &gt; 阈值 →「偏移至 Xm 避接箍，MSE a.bc（&gt;10，为避接箍放弃 MSE 约束）」。
     *       这一句是必须的：searchFeasible 第二轮只保接箍，可能落到超标点，
     *       若不写清楚，页面会出现「MSE 10.43（≤10）」这种自相矛盾的文案。</li>
     * </ul>
     *
     * @param prefix 前置说明（如「窗口内无 MSE≤10 的点」）
     */
    private String describeFeasible(OptimizedCluster cluster, double landed,
                                    ClusterCurveData curveData, double mseThreshold, String prefix) {
        StringBuilder sb = new StringBuilder(prefix);
        sb.append("，偏移至 ").append(fmt(landed)).append("m");
        Double mv = cluster.getMseValue();
        if (mv != null && mseThreshold > 0) {
            if (mv <= mseThreshold) {
                sb.append("，MSE ").append(fmt2(mv)).append("（≤").append(fmt(mseThreshold)).append("）");
            } else {
                sb.append("，MSE ").append(fmt2(mv))
                        .append("（>").append(fmt(mseThreshold))
                        .append("，为避开接箍放弃 MSE 约束）");
            }
        }
        sb.append(" 以避开套管接箍");
        return sb.toString();
    }

    /**
     * 在设计点附近逐米搜索一个「顶底都避开接箍」的可行簇顶深。
     *
     * <p>搜索顺序：以设计点为中心，按 1m 步长<b>交替向两侧</b>扩展
     * （-1, +1, -2, +2 …），越近的优先 —— 这样对设计点的改动最小。
     * 向上（数值变小＝更浅）优先于向下（数值变大＝更深），因为避让接箍时
     * 把射孔段上提更容易同时让顶底都离开接箍，且离上部套管鞋更远也更安全。
     *
     * <p>为什么必须有这个方法：规则第 3 步要求「不满足条件的调整簇顶深，
     * 直至簇顶深和底深都满足条件」。若只把 {@code collarAdjusted} 置 true
     * 而深度不动，簇顶底会直接压在接箍上 —— 页面上却显示「已处理」，
     * 属于最危险的一类静默错误。
     *
     * <p>⚠️ 必须<b>同时</b>校验 MSE 阈值。这个方法被「窗口内没有 MSE≤阈值 的点」
     * 和「候选点全被接箍挡掉」两个分支调用，原先只校验接箍 ——
     * 实测把段6簇1 落到 2271m（MSE 10.43，阈值 10），
     * 页面上还写着「MSE 10.43（≤10）」自相矛盾。规则第 2 步是
     * 「优选 MSE ≤ 阈值的点位」的<b>前置门槛</b>，不是可有可无的加分项。
     * 因此：优先返回同时满足 MSE 与接箍的点；两轮都找不到时，
     * 才退回「只满足接箍」的点，并如实标记，让用户看到为避接箍牺牲了 MSE。
     *
     * @param initMD        设计簇顶深
     * @param thickness     簇厚度（底 − 顶；底深 = 顶深 + 厚度）
     * @param collars       接箍下深列表
     * @param avoidDistance 最小距离；≤0 或接箍为空时视为无约束，直接返回设计点
     * @param maxShift      最大偏移距离
     * @param curveData     曲线数据，用于校验 MSE；为 null 时不校验
     * @param mseThreshold  MSE 阈值
     * @return 可行的簇顶深（整数米）；找不到返回 null
     */
    private Double searchFeasible(double initMD, double thickness, List<Double> collars,
                                  double avoidDistance, double maxShift,
                                  ClusterCurveData curveData, double mseThreshold) {
        double base = round(initMD);
        if (collars == null || collars.isEmpty() || avoidDistance <= 0) {
            return base;
        }
        int maxSteps = (int) Math.max(1, Math.round(maxShift));

        // 第 1 轮：MSE 达标 + 接箍避让，两条都必须满足（严格口径）
        Double strict = scanFeasible(base, thickness, collars, avoidDistance, maxSteps, curveData, mseThreshold);
        if (strict != null) return strict;

        /*
         * 第 2 轮：接箍不可让步，只能牺牲 MSE —— 但要牺牲得最少。
         *
         * ⚠️ 不能简单地把 curveData 置 null 再扫一遍：那样扫描从 base 开始，
         * 而 base 恰恰是设计点，会立刻命中并返回，等于「兜了一圈又回到 MES
         * 最差的原始点」。实测段6簇1 就是这样 —— 严格轮找到 MSE 10.43 的
         * 2271，宽松轮却退回了 MSE 13.90 的 2272，越改越差。
         * 所以这里必须遍历候选，取 MSE 最小者；并列时才按距离设计点近的优先。
         */
        return scanFeasibleByMse(base, thickness, collars, avoidDistance, maxSteps, curveData);
    }

    /**
     * 放宽 MSE 后再扫一遍，按「MSE 最小 → 离设计点最近」挑最优可行点。
     *
     * <p>用于「接箍必须避开，但窗口内没有任何 MSE 达标的点」的兜底场景：
     * 既然不得不超标，就挑超标最少的那个深度。
     */
    private Double scanFeasibleByMse(double base, double thickness, List<Double> collars,
                                     double avoidDistance, int maxSteps, ClusterCurveData curveData) {
        Double best = null;
        double bestMse = Double.MAX_VALUE;
        double bestDist = Double.MAX_VALUE;
        // 含 base 自身在内，覆盖 [-maxSteps, +maxSteps] 全部整数点
        for (int step = 0; step <= maxSteps; step++) {
            int[] signs = step == 0 ? new int[]{0} : new int[]{-1, 1};
            for (int sign : signs) {
                double top = round(base + sign * step * DEPTH_STEP);
                if (collarConflict(top, round(top + thickness), collars, avoidDistance) != null) continue;
                Double mse = curveData == null ? null : curveData.findMseAt(top);
                double m = mse == null ? 0.0 : mse;
                if (m < bestMse - 1e-9 || (Math.abs(m - bestMse) <= 1e-9 && step < bestDist)) {
                    best = top;
                    bestMse = m;
                    bestDist = step;
                }
            }
        }
        return best;
    }

    /**
     * 逐米双向扫描的实体。
     *
     * @param curveData MSS 校验用曲线；为 null 表示本轮不校验 MSE
     */
    private Double scanFeasible(double base, double thickness, List<Double> collars,
                                double avoidDistance, int maxSteps,
                                ClusterCurveData curveData, double mseThreshold) {
        if (collarOk(base, thickness, collars, avoidDistance, curveData, mseThreshold)) {
            return base;
        }
        for (int step = 1; step <= maxSteps; step++) {
            // 先向上（更浅，数值更小 → 负方向）
            double up = base - step * DEPTH_STEP;
            if (collarOk(up, thickness, collars, avoidDistance, curveData, mseThreshold)) {
                return up;
            }
            // 再向下（更深，数值更大 → 正方向）
            double down = base + step * DEPTH_STEP;
            if (collarOk(down, thickness, collars, avoidDistance, curveData, mseThreshold)) {
                return down;
            }
        }
        return null;
    }

    /** 该簇顶深是否同时满足接箍避让与 MSE 阈值（curveData 为 null 时只查接箍） */
    private boolean collarOk(double top, double thickness, List<Double> collars,
                             double avoidDistance, ClusterCurveData curveData, double mseThreshold) {
        if (collarConflict(top, round(top + thickness), collars, avoidDistance) != null) return false;
        return curveData == null || mseOk(curveData, top, mseThreshold);
    }

    /**
     * 校验「簇顶深 + 簇底深」是否都避开接箍。
     *
     * @param top           簇顶深（已取整）
     * @param bottom        簇底深（已取整）
     * @param collars       接箍下深列表
     * @param avoidDistance 最小距离
     * @return null 表示合格；否则返回人类可读的冲突说明
     */
    private String collarConflict(double top, double bottom, List<Double> collars, double avoidDistance) {
        if (collars == null || collars.isEmpty() || avoidDistance <= 0) return null;
        Double nearTop = nearest(collars, top);
        if (nearTop != null && Math.abs(top - nearTop) < avoidDistance) {
            return "簇顶距接箍 " + fmt2(nearTop) + " 仅 " + fmt2(Math.abs(top - nearTop)) + "m";
        }
        Double nearBottom = nearest(collars, bottom);
        if (nearBottom != null && Math.abs(bottom - nearBottom) < avoidDistance) {
            return "簇底距接箍 " + fmt2(nearBottom) + " 仅 " + fmt2(Math.abs(bottom - nearBottom)) + "m";
        }
        return null;
    }

    /**
     * 写回最终顶底深（取整）并刷新曲线读数。
     *
     * @param cluster       目标簇
     * @param rawTop        未取整的簇顶深
     * @param moved         是否发生了相对设计点的移动（只影响备注，不影响数值）
     * @param collars       接箍列表，可为 null（为 null 时不重算接箍标记）
     * @param avoidDistance 接箍避让距离
     */
    private void applyRounded(OptimizedCluster cluster, double rawTop, boolean moved,
                              List<Double> collars, double avoidDistance) {
        double thickness = cluster.getThickness() > 0 ? cluster.getThickness() : 1.0;
        double top = round(rawTop);
        double bottom = round(top + thickness);

        cluster.setOptimizedMD(top);
        cluster.setClusterBottomMD(bottom);
        if (collars != null && !collars.isEmpty() && avoidDistance > 0) {
            String conflict = collarConflict(top, bottom, collars, avoidDistance);
            cluster.setCollarAdjusted(conflict != null);
            if (conflict != null) {
                cluster.setAdjustReason(append(cluster.getAdjustReason(), conflict));
            }
        }
        cluster.setMseAdjusted(cluster.isMseAdjusted() || moved);
    }

    /** 按最终顶深刷新 MSE / 全烃 / 伽马读数（由调用方在曲线数据可用时调用） */
    public void refreshReadings(OptimizedCluster cluster, ClusterCurveData curveData) {
        if (cluster == null || curveData == null) return;
        double top = cluster.getOptimizedMD();
        cluster.setMseValue(curveData.findMseAt(top));
        cluster.setTotalHydrocarbon(curveData.findTotalHydrocarbonAt(top));
        cluster.setGammaValue(curveData.findGammaAt(top));
    }

    /** 取列表中与目标深度最近的那个接箍 */
    private Double nearest(List<Double> collars, double md) {
        Double best = null;
        double bestDist = Double.MAX_VALUE;
        for (Double c : collars) {
            if (c == null) continue;
            double d = Math.abs(c - md);
            if (d < bestDist) {
                bestDist = d;
                best = c;
            }
        }
        return best;
    }

    /** 四舍五入到整数米 */
    private static double round(double v) {
        return Math.round(v / DEPTH_STEP) * DEPTH_STEP;
    }

    private static String append(String old, String add) {
        if (add == null || add.isEmpty()) return old == null ? "" : old;
        if (old == null || old.isEmpty()) return add;
        return old + "；" + add;
    }

    private static String fmt(double v) {
        return String.format("%.0f", v);
    }

    private static String fmt2(double v) {
        return String.format("%.2f", v);
    }

    /** 候选点 */
    private static class Candidate {
        final double md;
        final double mse;
        final Double totalHydrocarbon;

        Candidate(double md, double mse, Double totalHydrocarbon) {
            this.md = md;
            this.mse = mse;
            this.totalHydrocarbon = totalHydrocarbon;
        }

        double hydrocarbonOrZero() {
            return totalHydrocarbon == null ? 0.0 : totalHydrocarbon;
        }
    }
}
