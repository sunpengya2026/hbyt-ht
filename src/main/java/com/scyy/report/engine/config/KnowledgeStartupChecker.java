package com.scyy.report.engine.config;

import com.scyy.report.engine.service.OmniRagClient;
import com.scyy.report.engine.service.RagFlowService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 知识库启动自检 —— 应用启动完成后打印一次连接情况。
 *
 * <p><b>设计原则</b>
 * <ol>
 *   <li><b>绝不阻断启动</b>：整个 run() 包 try/catch(Throwable)。
 *       线上曾经出现过知识库不可达的情况，如果此时让异常冒出去，
 *       整个服务起不来，等于把一个「功能降级」放大成「全站不可用」。</li>
 *   <li><b>一次说清楚</b>：把「配置 → 连通性 → Key → 授权 → 工作台目标库」
 *       五步串起来打印，哪一步断了直接指出来。</li>
 *   <li><b>结论先行</b>：日志第一行就是 ✅/❌，不用翻上下文。</li>
 * </ol>
 *
 * <p>开关：{@code knowledge.startup-check.enabled}（默认 true）。
 * 重试次数：{@code knowledge.startup-check.retries}（默认 1，即首次 + 1 次重试）。
 * 网络抖动很常见，一次失败不足以判定服务不可用。
 */
@Slf4j
@Component
@Order(100)
public class KnowledgeStartupChecker implements ApplicationRunner {

    @Autowired
    private OmniRagClient omniRagClient;

    /**
     * RagFlow 服务。provider=ragflow 时用它做真实探活。
     * 用 @Autowired(required=false)：单测/裁剪场景下可能没有这个 bean，
     * 缺了也只是少一段日志，不能因此让启动失败。
     */
    @Autowired(required = false)
    private RagFlowService ragFlowService;

    /** 当前生效的 knowledge provider，用于判断是否该做 OmniRAG 自检 */
    @Value("${knowledge.provider:omnirag}")
    private String provider;

    @Value("${knowledge.startup-check.enabled:true}")
    private boolean checkEnabled;

    @Value("${knowledge.startup-check.retries:1}")
    private int retries;

    @Value("${omnirag.base-url:}")
    private String omniRagBaseUrl;

    @Value("${ragflow.base-url:}")
    private String ragFlowBaseUrl;

    @Override
    public void run(ApplicationArguments args) {
        if (!checkEnabled) {
            log.info("[知识库自检] 已关闭（knowledge.startup-check.enabled=false），跳过");
            return;
        }
        try {
            String p = provider == null ? "" : provider.trim();
            log.info("");
            log.info("════════════════════════════════════════════════════════════");
            log.info("[知识库自检] provider = {}", p.isEmpty() ? "(未配置)" : p);

            if ("omnirag".equalsIgnoreCase(p)) {
                checkOmniRag();
            } else if ("ragflow".equalsIgnoreCase(p)) {
                if (ragFlowService == null) {
                    log.warn("[知识库自检] ⚠ RagFlowService 未装配，跳过探活");
                    printFooter();
                } else {
                    checkRagFlow();
                }
            } else {
                log.warn("[知识库自检] ⚠ 未知 provider「{}」，仅支持 omnirag / ragflow", p);
                log.info("════════════════════════════════════════════════════════════");
            }
        } catch (Throwable t) {
            // ⚠️ 必须 catch Throwable：自检本身绝不能影响启动
            log.error("[知识库自检] 自检过程异常（不影响启动）: {}", t.toString());
        }
    }

    /* ============================================================
     *  OmniRAG 自检
     * ============================================================ */

    private void checkOmniRag() {
        log.info("[知识库自检] 目标地址 = {}", blankTo(omniRagBaseUrl, "(未配置)"));

        OmniRagClient.StartupCheck r;
        try {
            r = omniRagClient.startupCheck(Math.max(0, retries));
        } catch (Throwable t) {
            log.error("[知识库自检] ❌ 自检调用失败（不影响启动）: {}", t.toString());
            printFooter();
            return;
        }

        if (r == null) {
            log.error("[知识库自检] ❌ 自检返回 null（不影响启动）");
            printFooter();
            return;
        }

        if (r.failed) {
            log.error("[知识库自检] ❌ 不可用 —— 阶段：{}，耗时 {} ms", r.stage, r.costMs);
            log.error("[知识库自检] ❌ 原因：{}", r.message);
            log.error("[知识库自检]    知识库相关功能（问答 / 文档浏览 / 上传解析）将不可用，");
            log.error("[知识库自检]    但其余功能不受影响，服务已正常启动。");
            printFooter();
            return;
        }

        // 全部通过
        log.info("[知识库自检] ✅ 连接正常，耗时 {} ms", r.costMs);
        log.info("[知识库自检]    服务     : {} (version={})",
                blankTo(r.serviceName, "?"), blankTo(r.serviceVersion, "?"));
        log.info("[知识库自检]    账号     : {}", blankTo(r.accountName, "?"));
        log.info("[知识库自检]    API Key  : 有效");
        log.info("[知识库自检]    已授权库 : {} 个", r.kbCount);

        List<String> names = r.kbNames;
        if (names != null && !names.isEmpty()) {
            int show = Math.min(names.size(), 10);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < show; i++) {
                if (i > 0) sb.append(" / ");
                sb.append(names.get(i));
            }
            if (names.size() > show) {
                sb.append(" … 等 ").append(names.size()).append(" 个");
            }
            log.info("[知识库自检]    库列表   : {}", sb);
        }

        // ⚠️ 关键分支：Key 有效但零授权。这是最容易被误判的一种失败 ——
        //    /knowledge-bases 返回 HTTP 200 + items:[]，既不报错也不超时，
        //    对上只表现为「知识库里什么都没有」，实际是后台少了 grant。
        if (r.kbCount == 0) {
            log.error("[知识库自检] ❌ 账号未被授权任何知识库（resource_grants={} 条）", r.grantCount);
            log.error("[知识库自检]    /api/v1/knowledge-bases 返回 items:[] —— 这是 HTTP 200，");
            log.error("[知识库自检]    不报错也不超时，极易误判成「知识库是空的」，实际是没授权。");
            log.error("[知识库自检]    修复：OmniRAG 后台把知识库授权给服务账号「{}」",
                    blankTo(r.accountName, "?"));
            log.error("[知识库自检]          或调 POST /api/admin/service-accounts/<id>/grants");
            log.error("[知识库自检]    目标工作台库 id：{}",
                    blankTo(r.workbenchKbId, "(omnirag.workbench-kb-id 未配置)"));
            printFooter();
            return;
        }

        if (r.workbenchKbAuthorized) {
            log.info("[知识库自检]    工作台库 : ✅ 已在授权范围内");
        } else {
            log.warn("[知识库自检]    工作台库 : ⚠ 未在授权列表里（omnirag.workbench-kb-id）");
            log.warn("[知识库自检]               需在 OmniRAG 后台给调用方账号授权该知识库，");
            log.warn("[知识库自检]               否则工作台问答会报 RESOURCE_FORBIDDEN");
        }
        printFooter();
    }

    /* ============================================================
     *  RagFlow 自检（真实发起请求，2026-11-15 由「只校验配置」改为探活）
     *
     *  为什么改：provider 已切到 ragflow 作为生产通路，原来只打印 base-url
     *  等于没有任何连接日志 —— 线上连不通时启动日志一切正常，问题要到
     *  用户点问答时才暴露。现在做三件事，全部只读、全部 try-catch 兜住：
     *    1. listDatasets()        证明 地址连通 + API Key 有效
     *    2. resolveWorkbenchDatasetId()  证明工作台库能解析到
     *    3. countDocuments()      证明该库有真实文档（=0 或切块为 0 要告警）
     *  超时由 RestTemplate 的 connect/socket timeout 控制，不会拖死启动。
     * ============================================================ */

    private void checkRagFlow() {
        log.info("[知识库自检] 目标地址 = {}", blankTo(ragFlowBaseUrl, "(未配置)"));
        if (blankTo(ragFlowBaseUrl, "").isEmpty()) {
            log.error("[知识库自检] ❌ ragflow.base-url 未配置，跳过探活");
            printFooter();
            return;
        }

        long t0 = System.currentTimeMillis();

        // ① 列数据集：同时验证「网络通」+「Key 有效」
        List<RagFlowService.RagDataset> dsList;
        try {
            dsList = ragFlowService.listDatasets();
        } catch (Throwable t) {
            long cost = System.currentTimeMillis() - t0;
            log.error("[知识库自检] ❌ 不可用 —— 阶段：listDatasets，耗时 {} ms", cost);
            log.error("[知识库自检] ❌ 原因：{}", t.toString());
            log.error("[知识库自检]    知识库相关功能（问答 / 文档浏览）将不可用，");
            log.error("[知识库自检]    但其余功能（文档 / 泵注 / 射孔）不受影响，服务已正常启动。");
            printFooter();
            return;
        }

        long cost = System.currentTimeMillis() - t0;
        if (dsList == null) {
            log.error("[知识库自检] ❌ listDatasets 返回 null（不影响启动）");
            printFooter();
            return;
        }

        log.info("[知识库自检] ✅ 连接正常，耗时 {} ms", cost);
        log.info("[知识库自检]    API Key  : 有效");
        log.info("[知识库自检]    可见库   : {} 个", dsList.size());

        if (dsList.isEmpty()) {
            log.warn("[知识库自检] ⚠ Key 有效但一个库都看不到 —— 通常意味着该 Key");
            log.warn("[知识库自检]   所属租户下没有数据集，或数据集未共享给该租户。");
            printFooter();
            return;
        }

        // ② 工作台库能解析到吗
        String wbId = null;
        try {
            wbId = ragFlowService.resolveWorkbenchDatasetId();
        } catch (Throwable t) {
            log.warn("[知识库自检] ⚠ 解析工作台库 id 失败：{}", t.toString());
        }
        RagFlowService.RagDataset wb = null;
        for (RagFlowService.RagDataset d : dsList) {
            if (d != null && d.getId() != null && d.getId().equals(wbId)) { wb = d; break; }
        }

        if (wb == null) {
            log.warn("[知识库自检]    工作台库 : ⚠ 未匹配到 id={}（检查 ragflow.workbench-dataset-id）",
                    blankTo(wbId, "(空)"));
        } else {
            log.info("[知识库自检]    工作台库 : {}（id={}）", wb.getName(), wb.getId());
            // ③ 有没有真实文档
            int docCount = -1;
            try {
                docCount = ragFlowService.countDocuments(wb.getId());
            } catch (Throwable t) {
                log.warn("[知识库自检]    ⚠ 统计文档数失败：{}", t.toString());
            }
            if (docCount == 0) {
                log.warn("[知识库自检]    ⚠ 该库文档数为 0，问答必然空结果。");
                log.warn("[知识库自检]      若控制台里明明有文档，说明文档「从未解析」（run=UNSTART），");
                log.warn("[知识库自检]      需在控制台点解析；解析报 Fail to bind embedding model");
                log.warn("[知识库自检]      则是该库的默认模型连不通，需管理员改默认模型。");
            } else if (docCount > 0) {
                log.info("[知识库自检]    文档数   : {} 份", docCount);
            }
        }

        // 顺带把其余可见库打出来，方便确认 dataset-ids 配得对不对
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (RagFlowService.RagDataset d : dsList) {
            if (d == null) continue;
            if (shown++ > 0) sb.append(" / ");
            sb.append(d.getName()).append("(").append(d.getId()).append(")");
            if (shown >= 6) { sb.append(" ..."); break; }
        }
        if (shown > 0) {
            log.info("[知识库自检]    库列表   : {}", sb);
        }

        printFooter();
    }

    /* ============================================================
     *  工具
     * ============================================================ */

    private void printFooter() {
        log.info("[知识库自检] 排错入口：GET /v1/ragflow/datasets（接口真实结果）");
        log.info("[知识库自检] 注意：不要用 GET /v1/ragflow/qa/health 判断，它可能假阳性");
        log.info("════════════════════════════════════════════════════════════");
        log.info("");
    }

    private static String blankTo(String v, String def) {
        return (v == null || v.trim().isEmpty()) ? def : v.trim();
    }
}
