package com.scyy.report.engine.service.perforation;

import com.scyy.report.engine.model.perforation.OptimizedCluster;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 封隔器位置计算器。
 *
 * <p>规则（对应业务口径第 4 步）：
 * <ol>
 *   <li>初始位置 = {@code ceil(簇顶深 + 20)}（封隔器坐在簇顶以上 20m）；</li>
 *   <li>在套管接箍数据里取能**夹住**该初始位置的上、下两个接箍 ——
 *       上接箍是「md 比初始位置小的里面最深的那个」，下接箍是「md 比初始位置大的里面最浅的那个」。
 *       这两个接箍就是本段「套管接箍位置」的来源；</li>
 *   <li>初始位置与这两个接箍比较，距离必须 ≥ avoidDistance（默认 2m）；
 *       不满足就沿**夹持区间内**调整，每步 1m（与顶深/底深保持同一取整步长）；</li>
 *   <li>输出位置一律取整数。</li>
 * </ol>
 *
 * <p>为什么只往区间内调、不无限外推：一旦封隔器被推过下接箍，它就不在原来那两根
 * 套管之间了，「套管接箍位置」这一列立刻失去意义（写的是夹住 A 点的两根，
 * 封隔器却跑到 B 点去了）。所以优先向上（数值变小，靠近簇顶一侧）寻找满足点，
 * 上行不行再向下找但仍需 < 下接箍；整段实在挤不下时保持初值并如实标注。
 *
 * <p>⚠️ 单侧缺失（套管数据没覆盖到）时按业务确认的口径处理：
 * <b>缺失侧留空，只用存在的一侧做避让</b>，不报错、不用簇顶/簇底兜底。
 *
 * <p><b>「套管接箍位置」列的取值口径（2026-11-15 业务确认）</b>：
 * 夹住封隔器初始位置的那两个相邻接箍，<b>数值大的（更深）给第 1 簇，
 * 数值小的（更浅）给第 2 簇</b>。业务原话：<i>「大的数是第1簇，小的数是第2簇」</i>。
 * <ul>
 *   <li>为什么不再「取离封隔器更近的那个」：段内每簇都拿到同一个值，
 *       这一列看起来像是段级属性，实际业务要的是「两根接箍分别对应两簇的座封点」；</li>
 *   <li>单簇段只有一个簇，此时仍取离封隔器较近的那一个（免得单簇段凭空指到更远的一根）；</li>
 *   <li><b>一支接箍都没有时，回落为该簇顶深</b> —— 业务原话：「第一段的第一簇
 *       没有分割器位置的使用顶深」。早期实现直接返 null，前端显示「/」，
 *       用户只能手填，等于这一列在无套管数据时完全失效。</li>
 * </ul>
 */
@Slf4j
@Service
public class PackerPositionCalculator {

    /** 封隔器与簇顶深的基准间距（m） */
    private static final double PACKER_OFFSET_M = 20.0;

    /** 位置调整步长（m）：与顶深/底深一致，保证最终都是整数 */
    private static final double STEP_M = 1.0;

    /** 在夹持区间内最多尝试的步数，防止接箍数据异常时死循环 */
    private static final int MAX_STEPS = 60;

    /**
     * 计算封隔器位置。
     *
     * @param clusterTopMD       簇顶深(m)
     * @param casingCollarDepths 套管接箍下深列表（乱序也可）
     * @param avoidDistance      与接箍的最小距离(m)
     * @return 封隔器计算结果（位置 + 夹持接箍 + 是否调整 + 原因）
     */
    public PackerResult calculatePackerPosition(double clusterTopMD,
                                                List<Double> casingCollarDepths,
                                                double avoidDistance) {
        return calculatePackerPosition(clusterTopMD, casingCollarDepths, avoidDistance, 1, 1);
    }

    /**
     * 计算封隔器位置（带簇定位信息，用于「套管接箍位置」列的簇级取值）。
     *
     * @param clusterTopMD       簇顶深(m)
     * @param casingCollarDepths 套管接箍下深列表（乱序也可）
     * @param avoidDistance      与接箍的最小距离(m)
     * @param clusterNo          簇号（1 起）：决定取夹持对里的大值还是小值
     * @param clusterCount       本段总簇数：用于区分单簇段/多簇段
     * @return 封隔器计算结果
     */
    public PackerResult calculatePackerPosition(double clusterTopMD,
                                                List<Double> casingCollarDepths,
                                                double avoidDistance,
                                                int clusterNo,
                                                int clusterCount) {
        return calculatePackerPosition(clusterTopMD, casingCollarDepths, avoidDistance,
                clusterNo, clusterCount, idxInStageOf(clusterNo, clusterCount));
    }

    /**
     * 计算封隔器位置（带簇定位信息，<b>段内序号由调用方直接给出</b>）。
     *
     * <p>{@link #calculateAll} 用这个重载 —— 它已经掌握了「哪个簇在本段排第几」，
     * 不需要（也不能）再反推一次。
     *
     * @param clusterTopMD       簇顶深(m)
     * @param casingCollarDepths 套管接箍下深列表（乱序也可）
     * @param avoidDistance      与接箍的最小距离(m)
     * @param clusterNo          簇号（仅用于日志/追溯，不参与奇偶判断）
     * @param clusterCount       本段总簇数：用于区分单簇段/多簇段
     * @param idxInStage         段内 1 基序号（第 1 簇 = 本段最深簇）
     * @return 封隔器计算结果
     */
    public PackerResult calculatePackerPosition(double clusterTopMD,
                                                List<Double> casingCollarDepths,
                                                double avoidDistance,
                                                int clusterNo,
                                                int clusterCount,
                                                int idxInStage) {
        // 初始位置取整：需求第 5 步要求封隔器位置也是整数
        double initial = Math.round(clusterTopMD + PACKER_OFFSET_M);
        double packer = initial;
        boolean adjusted = false;
        String reason = "";

        CollarBracket bracket = findBracket(initial, casingCollarDepths);

        if (!bracket.isEmpty() && avoidDistance > 0) {
            // 先把「跨越接箍」的情况拉回来：初始位置若正好压在接箍上或贴着接箍，
            // 要么往上、要么往下，选夹持区间内可行的那一侧。
            if (bracket.conflicts(packer, avoidDistance)) {
                double up = bracket.solveUp(packer, avoidDistance);
                double down = bracket.solveDown(packer, avoidDistance);
                Double target = pickBetter(up, down, packer, initial);
                if (target != null) {
                    packer = target;
                    adjusted = true;
                    reason = "避让套管接箍（" + bracket.describe() + "），" + fmt(initial) + " → " + fmt(packer) + "m";
                } else {
                    // 夹持区间内塞不下，直接报告，不把封隔器推到区间外
                    reason = "夹持区间 " + bracket.describe() + " 内无满足 " + fmt(avoidDistance) + "m 的位置，保持初值";
                }
            }
        }

        Double collar = pickCollarForCluster(bracket, packer, clusterTopMD, clusterNo, clusterCount,
                idxInStage);

        return new PackerResult(packer, adjusted, reason,
                bracket.upper, bracket.lower, collar);
    }

    /**
     * 把「传入的 clusterNo」换算成「段内 1 基序号」。
     *
     * <p>⚠️ 只供<b>外部直接调用</b> {@code calculatePackerPosition(top, collars, avoid, clusterNo, count)}
     * 这条旧签名使用 —— 那条路径上的 {@code clusterNo} 是全表簇号，需要反推。
     *
     * <p>🔴 2026-11-16 修复的缺陷：{@link #calculateAll} 传进来的
     * {@code idxInStage.getOrDefault(c, 1)} <b>已经是段内 1 基序号</b>，
     * 若再走一次这个换算就会二次减基、整体错位：
     * <pre>
     *   段内第 3 簇 → 实参 3 → base=1 → idx=2 → 偶数 → 拿 lower（应拿 upper）
     * </pre>
     * 这个缺陷此前被「真实链路里 clusterNo 尚未赋值、传入 0 →
     * {@code (0-1)%n = -1} → idx=-1 → 负数取模不等于 0 → 拿 upper」
     * 这个<b>方向碰巧正确</b>的结果掩盖了，只有段内 ≥3 簇时才会显形。
     * 现在 {@code calculateAll} 走带 {@code idxInStage} 的重载，不再经过换算。
     */
    private int idxInStageOf(int clusterNo, int clusterCount) {
        int n = Math.max(clusterCount, 1);
        // 全表簇号 → 段内 1 基序号。clusterNo 尚未赋值（<=0）时按 1 处理，
        // 避免负数取模（Java 的 % 对负数返回负值，-1 % 2 == -1）。
        int no = Math.max(clusterNo, 1);
        return ((no - 1) % n) + 1;
    }

    /**
     * 「套管接箍位置」列该给这一簇填哪个接箍。
     *
     * <p>业务口径（2026-11-15 确认）：
     * <ul>
     *   <li>夹住封隔器的两个相邻接箍里，<b>数值大的（更深）归第 1 簇，
     *       数值小的（更浅）归第 2 簇</b>；</li>
     *   <li>单簇段（本段只有 1 簇）没有「第 1 / 第 2」之分，取离封隔器较近的那个；</li>
     *   <li>只有一支接箍时，多簇段两簇都拿这一支（总比留空有用）；
     *       单簇段同样直接用它；</li>
     *   <li><b>一支都没有 → 回落为该簇顶深</b>（业务原话：「第一段的第一簇没有
     *       分割器位置的使用顶深」）。不返回 null，否则前端只能显示「/」，
     *       这一列在无套管数据时彻底失效。</li>
     * </ul>
     *
     * @param idxInStage 段内 1 基序号（第 1 簇 = 本段最深簇），<b>调用方必须直接给对</b>
     */
    private Double pickCollarForCluster(CollarBracket bracket, double packer, double clusterTopMD,
                                        int clusterNo, int clusterCount, int idxInStage) {
        Double upper = bracket.upper;   // 更浅（数值小）
        Double lower = bracket.lower;   // 更深（数值大）

        // 一支接箍都没有 → 用簇顶深兜底（业务明确要求）
        if (upper == null && lower == null) {
            return clusterTopMD;
        }
        // 只有一支 → 两簇共用这一支
        if (upper == null) return lower;
        if (lower == null) return upper;

        // 单簇段：没有第1/第2簇的说法，取离封隔器近的那支
        if (clusterCount <= 1) {
            return (packer - upper) <= (lower - packer) ? upper : lower;
        }
        // 多簇段：数值大的（更深 = lower）给第 1 簇，数值小的（更浅 = upper）给第 2 簇；
        // 第 3 簇及以后（业务上「每段要么一簇要么两簇」，理论上不会出现）按奇偶交替，
        // 避免出现 null 而不是硬写死第 1 簇的值。
        //
        // 🔴 2026-11-16：clusterNo 已改为「全表连续 1..N」（不再每段从 1 开始），
        //   直接用 clusterNo % 2 会整体偏移 —— 段 2 首簇在全表是第 3 簇（奇数），
        //   看起来还是「奇数拿 lower」，但若某段簇数是奇数（如 3 簇），
        //   段 3 首簇全表号就是偶数，拿到 upper，与业务「每段第 1 簇都拿 lower」冲突。
        //   所以必须用「段内 1 基序号」判奇偶 —— 该序号由调用方直接给出
        //   （见 2026-11-16 修复的二次减基缺陷）。
        return (idxInStage % 2 == 1) ? lower : upper;
    }

    /**
     * 批量计算并回填到簇列表中。
     *
     * <p><b>封隔器位置口径（2026-11-15 第三次修订，业务最新原话）</b>：
     * <pre>
     *   「封隔器位置（m）：第一段空着，后面每段的封隔器位置值等于每段的最大顶深+20」
     * </pre>
     * 两条关键差异，都和之前不同：
     * <ol>
     *   <li><b>基准从「本簇顶深」改成「本段最大顶深」</b> —— 段内各簇封隔器位置
     *       <b>相同</b>，取该段最深（数值最大）那个簇的顶深 + 20。注意这里的
     *       「最大顶深」就是数值最大的顶深 = 最深的那个簇。</li>
     *   <li><b>第一段留空</b>（不填 0、不填顶深+20），返回 {@code null}。
     *       之前是「顶深 + 20 全段都算」，第一段也会给值。</li>
     * </ol>
     * 段序判定沿用 {@link #calculateAll} 接收列表的自然顺序 —— 上游
     * {@code ClusterStructureGenerator} 按压裂点表原始行序产出，第一段在最前。
     *
     * <p>「套管接箍位置」的取值规则仍依赖「本段几簇」：单簇段取较近的一支，
     * 多簇段按簇号分大值/小值；它按<b>簇级</b>取，不受封隔器段级化影响
     * （避让计算用的仍是本簇顶深 + 20 那个初始位置，保证「避开接箍 2m」语义不变）。
     *
     * @param clusters           簇列表（原地修改）
     * @param casingCollarDepths 接箍下深列表
     * @param avoidDistance      避让距离(m)
     */
    public void calculateAll(List<OptimizedCluster> clusters,
                             List<Double> casingCollarDepths,
                             double avoidDistance) {
        if (clusters == null || clusters.isEmpty()) return;

        // 段号 → 该段簇总数（决定「单簇取较近 / 多簇按簇号分大小值」）
        java.util.Map<Integer, Integer> countByStage = new java.util.HashMap<>();
        // 段号 → 该段「最大顶深」（数值最大的顶深 = 最深那个簇的顶深）
        java.util.Map<Integer, Double> maxTopByStage = new java.util.HashMap<>();
        /*
         * 簇对象 → 段内 1 基序号（2026-11-16 修订）。
         *
         * 簇号已改为「全表连续 1..N」，而「套管接箍位置」的取值规则是
         * 「多簇段里第 1 簇拿更深的接箍、第 2 簇拿更浅的」（每段重新从 1 数）。
         * 直接用全表簇号判奇偶，在「某段簇数为奇数」时会错位。
         *
         * 🔴 这里必须按<b>顶深降序</b>编号，不能按 clusterNo 排序：
         *   本方法由 PerforationDesignAgent 在<b>生成阶段</b>调用，
         *   而 clusterNo 是稍后 buildSegments 才赋值的 —— 此刻还全是默认 0。
         *   按 0 排序等于「保持传入顺序」（上游是深 → 浅，但不保证），
         *   序号与「页面第几行」不对应，接箍取值会随数据源顺序漂移。
         *
         *   业务口径是「第 1 簇拿更深接箍」，而页面行序已定为「顶深从大到小」，
         *   所以「段内第 1 簇」= <b>本段最深</b>的簇。按顶深降序编号即可，
         *   与 clusterNo 是否赋值无关。
         */
        java.util.Map<OptimizedCluster, Integer> idxInStage = new java.util.IdentityHashMap<>();
        java.util.Map<Integer, java.util.List<OptimizedCluster>> groupByStage = new java.util.HashMap<>();
        for (OptimizedCluster c : clusters) {
            countByStage.merge(c.getStageNo(), 1, Integer::sum);
            double top = c.getOptimizedMD();
            Double cur = maxTopByStage.get(c.getStageNo());
            if (cur == null || top > cur) maxTopByStage.put(c.getStageNo(), top);
            groupByStage.computeIfAbsent(c.getStageNo(), k -> new java.util.ArrayList<>()).add(c);
        }
        for (java.util.List<OptimizedCluster> list : groupByStage.values()) {
            // 顶深降序：最深的那一簇 = 段内第 1 簇（与页面行序一致）
            list.sort(java.util.Comparator
                    .comparingDouble(OptimizedCluster::getOptimizedMD).reversed()
                    .thenComparingInt(OptimizedCluster::getClusterNo));
            for (int i = 0; i < list.size(); i++) {
                idxInStage.put(list.get(i), i + 1);      // 段内 1 基
            }
        }

        // 段序：按列表首次出现顺序编号，第 1 个出现的段号即「第一段」
        Integer firstStageNo = clusters.get(0).getStageNo();

        for (OptimizedCluster c : clusters) {
            int stageCount = countByStage.getOrDefault(c.getStageNo(), 1);

            /*
             * 封隔器：段级值 = 本段最大顶深 + 20。
             * 第一段留空（业务明确要求「第一段空着」）。
             *
             * ⚠️ 仍然走 calculatePackerPosition 是为了拿到「避让接箍」后的
             *   最终位置与调整原因 —— 但基准从「本簇顶深」换成「本段最大顶深」。
             */
            if (c.getStageNo() == firstStageNo) {
                c.setPackerPosition(null);          // 第一段空着

                // 接箍仍按簇级算（用本簇顶深定位夹持对），只是不写封隔器位置
                int idx = idxInStage.getOrDefault(c, 1);
                PackerResult rc = calculatePackerPosition(c.getOptimizedMD(), casingCollarDepths,
                        avoidDistance, idx, stageCount, idx);
                c.setCollarTopOfPacker(rc.getUpperCollar());
                c.setCollarBottomOfPacker(rc.getLowerCollar());
                c.setCasingCollar(rc.getCasingCollar());
                continue;
            }

            Double stageMaxTop = maxTopByStage.get(c.getStageNo());
            double baseTop = stageMaxTop != null ? stageMaxTop : c.getOptimizedMD();
            int idx = idxInStage.getOrDefault(c, 1);
            PackerResult r = calculatePackerPosition(baseTop, casingCollarDepths, avoidDistance,
                    idx, stageCount, idx);
            c.setPackerPosition(r.getPosition());
            c.setCollarTopOfPacker(r.getUpperCollar());
            c.setCollarBottomOfPacker(r.getLowerCollar());
            c.setCasingCollar(r.getCasingCollar());
            if (r.isAdjusted()) {
                c.setPackerAdjusted(true);
                c.setAdjustReason(append(c.getAdjustReason(), r.getReason()));
            }
        }
        log.info("封隔器位置计算完成：{} 个簇（接箍 {} 个，第一段 {} 留空）",
                clusters.size(), casingCollarDepths == null ? 0 : casingCollarDepths.size(), firstStageNo);
    }

    /**
     * 在接箍列表里找「夹住」目标位置的上、下两个接箍。
     *
     * @param target  目标位置(m)
     * @param collars 接箍下深列表
     * @return 夹持结果，找不到任何接箍时两个字段都是 null
     */
    private CollarBracket findBracket(double target, List<Double> collars) {
        CollarBracket b = new CollarBracket();
        if (collars == null || collars.isEmpty()) return b;
        for (Double c : collars) {
            if (c == null) continue;
            if (c <= target) {
                // 数值更小 = 更浅 → 候选上接箍，取最深的那个（Max）
                if (b.upper == null || c > b.upper) b.upper = c;
            } else {
                // 数值更大 = 更深 → 候选下接箍，取最浅的那个（Min）
                if (b.lower == null || c < b.lower) b.lower = c;
            }
        }
        return b;
    }

    /**
     * 在上行 / 下行两个解里挑更优的。
     *
     * <p>优先「离初始位置最近」的那个，这样封隔器不会无缘无故挪很远；
     * 距离相同时优先向上（数值变小），因为封隔器上移是远离射孔段的方向，更安全。
     */
    private Double pickBetter(double up, double down, double packer, double initial) {
        boolean hasUp = !Double.isNaN(up);
        boolean hasDown = !Double.isNaN(down);
        if (!hasUp && !hasDown) return null;
        if (!hasUp) return down;
        if (!hasDown) return up;
        double du = Math.abs(up - initial);
        double dd = Math.abs(down - initial);
        return du <= dd ? up : down;
    }

    private static String append(String old, String add) {
        if (add == null || add.isEmpty()) return old == null ? "" : old;
        if (old == null || old.isEmpty()) return add;
        return old + "；" + add;
    }

    private static String fmt(double v) {
        return String.format("%.0f", v);
    }

    /**
     * 目标位置被哪两个接箍夹住。
     *
     * <p>深度方向：数值越大越深。{@code upper} 是**比目标浅**的接箍（数值更小），
     * {@code lower} 是**比目标深**的接箍（数值更大）。命名沿用「上/下」的现场说法，
     * 不是数值上的大小。
     */
    @Data
    private static class CollarBracket {
        /** 上接箍下深（比目标浅，数值更小） */
        Double upper;
        /** 下接箍下深（比目标深，数值更大） */
        Double lower;

        boolean isEmpty() {
            return upper == null && lower == null;
        }

        /**
         * 目标位置是否与任一侧接箍冲突。
         *
         * <p>⚠️ 距离必须取<b>绝对值</b>：搜索过程中位置会越过接箍跑到另一侧，
         * 若写成 {@code pos - upper < avoidDistance} 这样的单向比较，
         * 「跑到上接箍上方（更浅）」时差值为负、恒小于阈值 → 永远判冲突，
         * 导致上下两个方向都搜不到解。
         */
        boolean conflicts(double pos, double avoidDistance) {
            if (upper != null && Math.abs(pos - upper) < avoidDistance) return true;
            if (lower != null && Math.abs(pos - lower) < avoidDistance) return true;
            return false;
        }

        /**
         * 向上（数值变小，靠簇顶一侧）搜索满足位置。
         *
         * <p>下界是「上接箍 + avoidDistance」——再往上就贴到上接箍了。
         * 一开始就检查 {@code from} 本身（调用方已在 {@code conflicts} 为真时才进来，
         * 所以第一次必然前进一步）。
         *
         * @return 可行位置；区间内无解返回 NaN
         */
        double solveUp(double from, double avoidDistance) {
            double limit = upper != null ? upper + avoidDistance : from - MAX_STEPS * STEP_M;
            double p = from;
            for (int i = 0; i < MAX_STEPS; i++) {
                p -= STEP_M;
                if (p < limit) return Double.NaN;
                if (!conflicts(p, avoidDistance)) return p;
            }
            return Double.NaN;
        }

        /**
         * 向下（数值变大，靠簇底一侧）搜索满足位置。
         *
         * <p>上界是「下接箍 − avoidDistance」——再往下就越过下接箍了。
         *
         * @return 可行位置；区间内无解返回 NaN
         */
        double solveDown(double from, double avoidDistance) {
            double limit = lower != null ? lower - avoidDistance : from + MAX_STEPS * STEP_M;
            double p = from;
            for (int i = 0; i < MAX_STEPS; i++) {
                p += STEP_M;
                if (p > limit) return Double.NaN;
                if (!conflicts(p, avoidDistance)) return p;
            }
            return Double.NaN;
        }

        String describe() {
            String u = upper == null ? "—" : fmt(upper);
            String l = lower == null ? "—" : fmt(lower);
            return "上 " + u + " / 下 " + l;
        }

        /**
         * 取离目标较近的接箍，缺失侧直接用存在的一侧；两侧都缺返回 null。
         *
         * <p>⚠️ 自 2026-11-15 起「套管接箍位置」列已改用
         * {@link PackerPositionCalculator#pickCollarForCluster} 的簇级口径
         * （第1簇取大值、第2簇取小值、无接箍回落顶深），本方法仅作单簇段
         * 「取较近一支」判断的复用点保留，不要再拿它当整列的取值规则。
         */
        Double displayOf(double packer) {
            if (upper == null) return lower;
            if (lower == null) return upper;
            return (packer - upper) <= (lower - packer) ? upper : lower;
        }
    }

    /**
     * 封隔器计算结果。
     */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PackerResult {
        /** 封隔器位置(m)，整数 */
        private double position;
        /** 是否因避让而调整 */
        private boolean adjusted;
        /** 调整原因 */
        private String reason;
        /** 夹住初始位置的**上**接箍下深（比初始位置浅）；缺失为 null */
        private Double upperCollar;
        /** 夹住初始位置的**下**接箍下深（比初始位置深）；缺失为 null */
        private Double lowerCollar;
        /**
         * 「套管接箍位置」列要显示的值（<b>簇级</b>）。
         *
         * <p>2026-11-15 业务口径：
         * <ul>
         *   <li>多簇段：夹持对里<b>数值大的（更深）给第 1 簇，数值小的（更浅）给第 2 簇</b>；</li>
         *   <li>单簇段：取离封隔器较近的那一支；</li>
         *   <li>只有一支接箍：直接用它；</li>
         *   <li><b>一支都没有：回落为该簇顶深</b>（「没有分割器位置的使用顶深」），不再返回 null。</li>
         * </ul>
         * 由 {@link #pickCollarForCluster} 一次算定，避免下游各自再写一套判断。
         */
        private Double casingCollar;
    }
}
