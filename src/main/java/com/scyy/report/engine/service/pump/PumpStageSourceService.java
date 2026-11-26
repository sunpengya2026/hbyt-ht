package com.scyy.report.engine.service.pump;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scyy.report.engine.model.WbWellDoc;
import com.scyy.report.engine.service.AgentFieldExtractor;
import com.scyy.report.engine.service.DocCenterService;
import com.scyy.report.engine.service.SourceDocumentOutlineService;
import com.scyy.report.engine.service.WellDocumentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「地质设计压裂点参数表有几段」查询服务 —— 泵注程序页的<b>段数唯一来源</b>。
 *
 * <h3>为什么要单独一个服务</h3>
 *
 * <p>泵注程序页原先的段数只认「分段射孔方案」（{@code COMM_WB_POR_ROW} 的 {@code SEG_PLAN}）。
 * 但射孔方案是<b>下游产物</b>，页面上没保存过就一段都取不到，退化成 1 段；
 * 而业务口径是「地质设计里压裂点参数表写了几段，就该生成几段泵注程序」——
 * 地层有几个改造段是地质设计定死的，不该被「有没有做过射孔方案」左右。
 *
 * <h3>为什么不复用 {@code bundle.table("fractureStageTable")}</h3>
 *
 * <p>🔴 {@code AgentFieldExtractor.fillSmartCalculate} 对 {@code fractureStageTable} 有
 * <b>SEG_PLAN 优先</b>分支（行 713 附近）：只要该井保存过射孔方案，这个字段就直接返回
 * 射孔方案的结构化表，根本不会去读源文档。拿它算段数会绕回「射孔方案段数」，
 * 与本次需求恰好相反。所以这里<b>绕开 bundle</b>，直接定位源文档里的表。
 *
 * <h3>与报告抽取保持一致</h3>
 *
 * <p>表格定位、按井号筛选、防串井（表题写着邻井但表体没有井号列可筛）三件事，
 * 全部复用 {@link AgentFieldExtractor} 的同一套实现，不另写一份：
 * <ul>
 *   <li>{@code pickTable(outline, loc, wellName)} —— 表题 hint → 表头特征打分</li>
 *   <li>{@code filterTable(...)} —— 表头有井号列就按井筛行</li>
 *   <li>{@code findColumn(headers, "分段")} —— 「|」分隔多候选</li>
 * </ul>
 * 这样「报告里写的段数」和「泵注程序生成的段数」永远相等，不会出现
 * 「报告说 9 段、泵注只给 2 段」这种自相矛盾。
 *
 * <p>⚠️ 刻意用<b>不带 fieldKey 的 pickTable 重载</b>：带 fieldKey 的版本会走
 * {@code pickTableByLlm}，而大模型一次调用实测 ~99~105 秒。段数只是页面初始化要的一个数字，
 * 不能把首屏拖成两分钟。定位失败就如实返回 0 + 原因，让前端回落射孔方案。
 */
@Service
public class PumpStageSourceService {

    private static final Logger log = LoggerFactory.getLogger(PumpStageSourceService.class);

    private static final String[] TABLE_HINTS = {
            "分段射孔方案", "分段射孔", "压裂点参数表", "压裂点"
    };

    private static final String[] HEADER_HINTS = {
            "分段", "分簇", "射孔井段", "序号", "MD", "TVD", "井斜角", "簇号"
    };

    /**
     * 定位提示与 {@code fracturing-agent-spec.json} 里 {@code fractureStageTable} 字段
     * 的 {@code locate} 节点保持同步。
     *
     * <p>为什么不直接读 spec 里的那个字段：spec 的字段还带着
     * {@code source: SOURCE_SMART_CALCULATE}，走它就会命中上面说的 SEG_PLAN 优先分支。
     * 这里只借用它的 {@code locate} 配置（表题提示 + 表头特征），定位规则完全一致。
     *
     * <p>⚠️ 必须声明在上面两个常量<b>之后</b>：静态字段按书写顺序初始化，
     * 放到前面时 {@link #buildLocate()} 里读到的还是 {@code null}，
     * 一启动就 NPE（实测：启动直接退出，栈里指向 {@code Arrays.asList}）。
     */
    private static final JsonNode LOCATE = buildLocate();

    private final WellDocumentService documentService;
    private final SourceDocumentOutlineService outlineService;
    private final AgentFieldExtractor fieldExtractor;
    private final DocCenterService docCenterService;

    public PumpStageSourceService(WellDocumentService documentService,
                                  SourceDocumentOutlineService outlineService,
                                  AgentFieldExtractor fieldExtractor,
                                  DocCenterService docCenterService) {
        this.documentService = documentService;
        this.outlineService = outlineService;
        this.fieldExtractor = fieldExtractor;
        this.docCenterService = docCenterService;
    }

    /** 解析结果 */
    public static class StageSourceResult {
        /** 压裂点参数表按「分段」列去重后的段数；0 = 没取到（前端据此回落射孔方案） */
        public int stageCount;
        /** 各段段名，按表内出现顺序，如「第1段」…「第9段」 */
        public List<String> stages = new ArrayList<>();
        /**
         * 后端按 wbWellId 查到的井名。
         * <p>前端从路由拿到的井名可能是空的（从工作台跳过来时不一定带 query），
         * 这里回传一次，让页面标题不至于显示「井号：-」。
         */
        public String wellName = "";
        /** 用的哪份地质设计文档（文件名），给界面标签展示 */
        public String sourceDoc = "";
        public String sourceDocId = "";
        public String sourceDocVersion = "";
        /** 定位到的表题，如「表5 安13-7-3平3井压裂点参数表」 */
        public String tableTitle = "";
        /** 说明：成功时是「表X 按分段列去重 9 段」，失败时是原因 */
        public String message = "";
        /** 是否来自开发期本地缓存（文档中心不可达时的降级） */
        public boolean fromLocalCache;
    }

    /**
     * 按井取「地质设计里压裂点参数表的段数」。
     *
     * @param wbWellId 工作台井 id
     * @param wellName 井名，**必须传**：靠它按井号筛行、并防「表题是邻井」的串井
     */
    public StageSourceResult resolveStageCount(String wbWellId, String wellName) {
        StageSourceResult result = new StageSourceResult();

        if (isBlank(wbWellId)) {
            result.message = "未传 wbWellId";
            return result;
        }
        if (isBlank(wellName)) {
            // 没有井名就筛不了行。同组地质设计里平1/平2/平3 的表结构一模一样，
            // 拿错一张就是整份泵注程序用错井的段数与深度 —— 宁可返回 0。
            result.message = "未传井名，无法在多井表里定位本井";
            return result;
        }

        WbWellDoc doc = documentService.findLatestGeological(wbWellId);
        if (doc == null) {
            result.message = "该井还没有上传压裂地质设计";
            return result;
        }
        result.sourceDoc = nvl(doc.getFileName());
        result.sourceDocId = nvl(doc.getDocId());
        result.sourceDocVersion = doc.getVersionNo() == null ? "" : String.valueOf(doc.getVersionNo());

        byte[] bytes;
        try {
            DocCenterService.DownloadedFile file = documentService.download(doc.getDocId());
            bytes = file == null ? null : file.getContent();
        } catch (RuntimeException e) {
            // 🔴 文档中心不通（本机常见：zt.prd.hbyt.petrochina 解析不了）时，
            // download() 内部只认它自己的能力，拿不到本机副本 ——
            // 本机副本的降级逻辑原先只写在 PumpProgramPreviewController 里，
            // service 层调 download() 根本走不到，所以本机必然是「下载失败」。
            // 这里补一次本地副本兜底，与预览端点的 localFallback 完全同口径。
            DocCenterService.DownloadedFile local = localFallback(doc, e);
            if (local != null) {
                bytes = local.getContent();
                result.fromLocalCache = true;
            } else {
                // 不抛给前端：段数取不到只是「默认值退让」，不该让整个泵注页报错打不开。
                log.warn("取地质设计文档失败 wbWellId={}, docId={}, msg={}",
                        wbWellId, doc.getDocId(), e.getMessage());
                result.message = "地质设计文档下载失败：" + rootMessage(e);
                return result;
            }
        }
        if (bytes == null || bytes.length == 0) {
            result.message = "地质设计文档内容为空";
            return result;
        }

        String fileName = nvl(doc.getFileName()).toLowerCase();
        if (fileName.endsWith(".doc")) {
            // .doc 旧格式 XWPF 直接抛 NotOfficeXmlFileException，提前给明确原因
            result.message = "地质设计是 .doc 旧格式，请另存为 .docx 后重新上传";
            return result;
        }

        SourceDocumentOutlineService.Outline outline;
        try {
            outline = outlineService.parse(new ByteArrayInputStream(bytes), false);
        } catch (Exception e) {
            log.warn("解析地质设计失败 wbWellId={}, msg={}", wbWellId, e.getMessage());
            result.message = "地质设计解析失败：" + e.getMessage();
            return result;
        }

        return countStages(outline, wellName, result);
    }

    /**
     * 只给 wbWellId 的入口 —— 井名由后端按井号从库里查。
     *
     * <p>🔴 为什么不让前端传井名：井名是中文，走 URL query 要过
     * {@code FracturingAgentController#fixEncoded} 那一层二次编码兜底
     * （qiankun 主应用会把中文参数再编码一次），一旦漏兜就是「井名变成了 %E5%AE%89…」，
     * 按井号筛行直接零命中、且报错信息看起来像「源文档缺本井」，排查方向全错。
     * 井名库里本来就有，让后端查一次既省掉编码问题，也保证「筛行用的井名」
     * 和「工作台列表上显示的井名」是同一个来源。
     */
    public StageSourceResult resolveStageCountByWell(String wbWellId) {
        String wellName = queryWellName(wbWellId);
        StageSourceResult r = resolveStageCount(wbWellId, wellName);
        // 无论成败都把查到的井名回传，前端用它补标题
        r.wellName = nvl(wellName);
        if (r.stageCount <= 0 && isBlank(wellName)) {
            r.message = "库里查不到该井的井名（wbWellId=" + wbWellId + "）";
        }
        return r;
    }

    /** 按 wbWellId 取井名；查不到返回空串 */
    public String queryWellName(String wbWellId) {
        if (isBlank(wbWellId)) return "";
        try {
            return documentService.queryWellName(wbWellId);
        } catch (Exception e) {
            log.warn("查井名失败 wbWellId={}, msg={}", wbWellId, e.getMessage());
            return "";
        }
    }

    /** 从已解析的大纲里数段数（拆出来便于单测直接喂 outline） */
    StageSourceResult countStages(SourceDocumentOutlineService.Outline outline,
                                  String wellName, StageSourceResult result) {
        SourceDocumentOutlineService.Block picked = fieldExtractor.pickTable(outline, LOCATE, wellName);
        if (picked == null) {
            result.message = "地质设计里没找到本井的压裂点参数表（表题/表头都不匹配）";
            return result;
        }
        // 表题优先取表格上方那段正文（docx 里「表5 安13-7-3平3井压裂点参数表」是独立段落，
        // 不在表格单元格内）。pickTable 返回的 text 在没有表题时会退成表头，
        // 直接拿它当「表题」展示会变成「分段 | 簇号 | MD(m)…」，用户看不出这是哪张表。
        String caption = captionOf(outline, picked);
        result.tableTitle = shorten(isBlank(caption) ? picked.text : caption, 60);

        // 表头有井号列（同组多井共用一张表）→ 按井筛行；没有 → 整表就是本井
        // 🔴 先自己判「到底有没有井号列」再决定要不要 filterTable：
        //    filterTable 内部用 findColumn(headers, "井号|井名|井")，其中单字候选「井」
        //    会 contains 命中「井斜角(°)」—— 实测把井斜角当成井号列，
        //    筛出一堆 93.47 / 92.95，然后报「表中没有本井」，整表被误判成邻井表。
        //    压裂点参数表本来就没有井号列（每口井单独一张表），所以这里必须严格。
        int wellCol = findWellColumnStrict(picked.headers);
        if (wellCol < 0 && captionNamesOtherWell(caption, wellName)) {
            // 无井号列可筛时，表题是唯一的防串井依据 —— 这条必须在整表带出之前拦
            result.message = "表题「" + shorten(caption, 40) + "」指向的不是本井「" + wellName + "」";
            log.warn("压裂点表表题串井 wellName={}, caption={}", wellName, caption);
            return result;
        }
        AgentFieldExtractor.TableValue filtered = wellCol < 0 ? null
                : fieldExtractor.filterTable(picked, picked.headers.get(wellCol), wellName, false);

        List<List<String>> rows;
        List<String> headers;
        if (filtered != null && filtered.wellMissReason != null) {
            // 源表确实是按井分行的表，但这口井不在里面 → 绝不用邻井数据顶替
            result.message = filtered.wellMissReason;
            log.warn("压裂点表不含本井 wellName={}, reason={}", wellName, filtered.wellMissReason);
            return result;
        } else if (filtered != null) {
            rows = filtered.rows;
            headers = filtered.headers;
        } else {
            // 无井号列：表题串井已在上面拦过，这里整表带出
            headers = picked.headers;
            rows = picked.rows == null || picked.rows.isEmpty()
                    ? stripHeader(picked.allRows, picked.headers)
                    : picked.rows;
        }

        int segCol = fieldExtractor.findColumn(headers, "分段|阶段|压裂段");
        if (segCol < 0) {
            // 没有分段列时不能瞎猜行数：一张表里一段可能占多行（每簇一行），
            // 直接按行数当段数会把 9 段数成 16 段。
            result.message = "压裂点参数表里没找到「分段」列（表头：" + headers + "）";
            return result;
        }

        // 去重取段名。空单元格沿用上一行的段名 —— Excel 合并单元格导出成 docx 后，
        // 后续行常常是空的（实测「第1段」只在首行出现，第二簇那行分段列是空白）。
        Map<String, Boolean> stages = new LinkedHashMap<>();
        String last = "";
        for (List<String> row : rows) {
            String s = segCol < row.size() && row.get(segCol) != null ? row.get(segCol).trim() : "";
            if (!s.isEmpty()) last = s;
            if (!s.isEmpty() || !last.isEmpty()) {
                stages.putIfAbsent(s.isEmpty() ? last : s, Boolean.TRUE);
            }
        }
        if (stages.isEmpty()) {
            result.message = "压裂点参数表「" + shorten(picked.text, 30) + "」里没有有效的分段值";
            return result;
        }

        result.stages = new ArrayList<>(stages.keySet());
        result.stageCount = result.stages.size();
        result.message = "「" + shorten(result.tableTitle, 40) + "」按分段列去重 " + result.stageCount + " 段";
        log.info("泵注段数取自地质设计 wellName={}, doc={}, stages={}",
                wellName, result.sourceDoc, result.stageCount);
        return result;
    }

    /**
     * 严格判断表头里有没有「井号列」，返回列下标；没有返回 -1。
     *
     * <p>🔴 不能用 {@code findColumn(headers, "井号|井名|井")}：
     * 该实现是 {@code header.contains(candidate)}，而候选里有个单字「井」，
     * 于是「井斜角(°)、井深」这类地质表常见列全都会命中。压裂点参数表的表头实测是
     * 「分段 | 簇号 | MD(m) | TVD(m) | 井斜角(°) | 气测（%） | 伽马」，
     * 一旦被判成「有井号列」，筛出来的就是井斜角数字，本井必然「零命中」，
     * 最后报「表里没有本井」—— 表本身没问题，纯粹是列认错了。
     *
     * <p>这里只认<b>完整语义</b>的井号列名（井号/井名/井别/井位…），
     * 且要求归一化后<b>相等</b>或<b>以它开头且长度接近</b>，避免长表头里的偶然包含。
     */
    private static int findWellColumnStrict(List<String> headers) {
        if (headers == null || headers.isEmpty()) return -1;
        String[] exact = {"井号", "井名", "井位", "井口", "井别", "well", "wellname", "wellid"};
        for (int i = 0; i < headers.size(); i++) {
            String h = AgentFieldExtractor.norm(nvl(headers.get(i)));
            if (h.isEmpty()) continue;
            for (String e : exact) {
                // 允许「井号(井名)」「well name」这类带注解的表头：去掉括号内容后再比
                String bare = h.replaceAll("[（(].*?[)）]", "").replace("/", "");
                if (bare.equals(e) || h.equals(e)) return i;
            }
        }
        return -1;
    }

    /* ------------------------------------------------------------
     *  文档中心不可达时的本机副本降级
     * ------------------------------------------------------------ */

    /**
     * 文档中心网络不可达时，改读开发期落在 {@code tmp/doc-center-store} 的本机副本。
     *
     * <p>🔴 必须<b>先</b>确认是「网络不可达」才降级，不能一看下载失败就用本机副本：
     * 文档中心返回 4xx/5xx、文件被删、权限不足这些情况业务上必须报错，
     * 一旦被本机副本悄悄兜住，线上就会读到一份过期文件而无人察觉
     * （这个坑在 {@code DocCenterService.isUnreachable()} 上已经踩过一次）。
     *
     * <p>找副本的顺序：{@code STORE_PATH}（上传时落盘的原始路径）→ {@code FILE_ID}
     * （文档中心 id 恰好等于本机文件名时）。两个都试是因为不同批次的数据两者不一定一致。
     */
    private DocCenterService.DownloadedFile localFallback(WbWellDoc doc, RuntimeException cause) {
        if (!isUnreachable(cause)) return null;

        // 调用方可能只拿到 docId，这里重新取一次 doc 是为了拿到 fileId
        WbWellDoc full = doc;
        if (full == null || isBlank(full.getFileId())) {
            try {
                full = documentService.get(doc == null ? null : doc.getDocId());
            } catch (Exception e) {
                log.warn("降级取本机副本时查文档记录失败 docId={}, msg={}",
                        doc == null ? null : doc.getDocId(), e.getMessage());
                return null;
            }
        }
        if (full == null) return null;

        String storePath;
        try {
            storePath = documentService.findStorePath(full.getFileId());
        } catch (Exception e) {
            storePath = null;
        }

        for (String fid : new String[]{storePath, full.getFileId()}) {
            if (isBlank(fid)) continue;
            try {
                DocCenterService.DownloadedFile f = docCenterService.downloadLocal(fid.trim());
                if (f != null && f.getContent() != null && f.getContent().length > 0) {
                    log.warn("文档中心不可达，段数改读本机副本：docId={}，fileId={}（仅开发环境）",
                            full.getDocId(), fid);
                    return f;
                }
            } catch (Exception e) {
                log.debug("读本机副本失败 fileId={}, msg={}", fid, e.getMessage());
            }
        }
        return null;
    }

    /** 沿 cause 链判断是否「网络层面根本连不上」（区别于服务端返回错误码） */
    private static boolean isUnreachable(Throwable e) {
        Throwable t = e;
        int guard = 0;
        while (t != null && guard++ < 20) {
            if (t instanceof java.net.UnknownHostException
                    || t instanceof java.net.ConnectException
                    || t instanceof java.net.NoRouteToHostException) {
                return true;
            }
            t = t.getCause() == t ? null : t.getCause();
        }
        return false;
    }

    /** 取最内层异常消息，避免界面上只看到一层「文档中心下载失败」的壳 */
    private static String rootMessage(Throwable e) {
        Throwable t = e;
        int guard = 0;
        while (t.getCause() != null && t.getCause() != t && guard++ < 20) t = t.getCause();
        String m = t.getMessage();
        return isBlank(m) ? t.getClass().getSimpleName() : m;
    }

    /* ------------------------------------------------------------
     *  小工具（与 AgentFieldExtractor 内部私有实现同口径的最小副本）
     * ------------------------------------------------------------ */

    /** 剥掉与表头相同的前置行（allRows 含表头行，直接用会让表头当数据行数进去） */
    private static List<List<String>> stripHeader(List<List<String>> allRows, List<String> headers) {
        List<List<String>> out = new ArrayList<>();
        if (allRows == null) return out;
        boolean first = true;
        for (List<String> row : allRows) {
            if (first && sameAsHeaders(row, headers)) {
                first = false;
                continue;
            }
            first = false;
            out.add(new ArrayList<>(row));
        }
        return out;
    }

    private static boolean sameAsHeaders(List<String> row, List<String> headers) {
        if (row == null || headers == null || headers.isEmpty()) return false;
        if (row.size() < headers.size()) return false;
        for (int i = 0; i < headers.size(); i++) {
            if (!AgentFieldExtractor.norm(nvl(row.get(i))).equals(AgentFieldExtractor.norm(nvl(headers.get(i))))) {
                return false;
            }
        }
        return true;
    }

    /** 取表格前面那一段非空文字（表题）；找不到返回空串 */
    private static String captionOf(SourceDocumentOutlineService.Outline outline,
                                    SourceDocumentOutlineService.Block table) {
        List<SourceDocumentOutlineService.Block> blocks = outline.blocks;
        int idx = blocks.indexOf(table);
        if (idx < 0) return "";
        for (int i = idx - 1; i >= 0 && i >= idx - 4; i--) {
            SourceDocumentOutlineService.Block b = blocks.get(i);
            if (b.type == SourceDocumentOutlineService.BlockType.PARAGRAPH
                    && b.text != null && !b.text.trim().isEmpty()) {
                return b.text.trim();
            }
        }
        return "";
    }

    /**
     * 表题里出现「不是本井」的井号 → 这张表是邻井的。
     *
     * <p>判据：把表题按井号样式（汉字/字母 + 数字 + 可选中缀 + 平/斜 + 数字）切出所有井号，
     * 只要切出过井号、且没有任何一个与目标井名互为包含关系，就判为串井。
     * 切不出井号（如「表3 压裂点参数表」）不算串井 —— 那是通用表题。
     */
    private static boolean captionNamesOtherWell(String caption, String wellName) {
        if (isBlank(caption) || isBlank(wellName)) return false;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([\\u4e00-\\u9fa5A-Za-z]{1,3})-?\\d+(?:-\\d+)?(?:平\\d+|斜\\d+|井)?")
                .matcher(caption);
        String target = AgentFieldExtractor.norm(wellName);
        boolean any = false;
        while (m.find()) {
            String token = AgentFieldExtractor.norm(m.group());
            if (token.isEmpty()) continue;
            any = true;
            if (target.contains(token) || token.contains(target)) return false;
        }
        return any;
    }

    private static JsonNode buildLocate() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("layout", "ROW");
        node.put("tableHints", java.util.Arrays.asList(TABLE_HINTS));
        node.put("headerHints", java.util.Arrays.asList(HEADER_HINTS));
        return new ObjectMapper().valueToTree(node);
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String shorten(String s, int n) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }
}
