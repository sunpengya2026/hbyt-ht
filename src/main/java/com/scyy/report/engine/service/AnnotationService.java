package com.scyy.report.engine.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scyy.report.engine.model.AnchorTypes;
import com.scyy.report.engine.model.AnnotationInfo;
import com.scyy.report.engine.service.pyskill.AnnotationSkillFacade;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xwpf.usermodel.*;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTBody;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblGrid;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblGridCol;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblLayoutType;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblWidth;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTText;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblLayoutType;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * 批注管理服务
 */
@Slf4j
@Service
public class AnnotationService {

    // 模拟数据存储（实际应存入数据库）
    private final List<Map<String, Object>> annotationRecords = new ArrayList<>();
    private Long idCounter = 1L;

    @Autowired
    private LLMService llmService;

    /**
     * 批注归一化门面（Python 技能）。
     *
     * <p>用 {@code @Autowired(required = false)}：这个技能是可选的，
     * 万一 Bean 装配失败（比如 pyskill 包被挪走），也不能让整个批注服务起不来 ——
     * 下面用 null 判断即可退化成「不归一化、直接用原始批注」。
     */
    @Autowired(required = false)
    private AnnotationSkillFacade annotationSkillFacade;

    /**
     * 用于把嵌套结构（章节树、事件负载）序列化成 JSON。
     *
     * <p>服务里原有的手写 {@link #json(Object...)} 只能拼「字符串/数字」平铺键值，
     * 章节树是嵌套 List/Map，拼不出来，所以这里引入 Jackson。
     */
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 章节结构
     */
    public static class Section {
        private int level;           // 标题级别 (1, 2, 3...)
        private String title;        // 标题文本
        private String content;      // 章节内容
        private List<Section> children = new ArrayList<>();  // 子章节

        /**
         * 章节唯一标识，形如 {@code s0 / s1 / ...}。
         *
         * <p>为什么不能用 level 或 title 当 id：同级别同名标题很常见（「（1）xxx」在多章重复），
         * 前端章节树点亮就会串。这里用读取时派生的顺序号，与流式事件的 {@code nodeId}
         * 是同一套编号，前端可以直接对上。
         */
        private String nodeId;

        /** 在扁平列表中的顺序下标（0 基）。 */
        private int index;

        /**
         * 本标题在文档 body 里的段落序号（0 基，与批注的 {@code paragraphIndex} 同一套坐标系）。
         *
         * <p>🔴 为什么需要它（2026-11-22 实测）：批注的 {@code sectionTitle} 只写到一级
         * （「一、基础数据」），而模板里「1、基本数据」「套管数据」「3、本区块渗透率」
         * 都是它的子章节。只按标题匹配，父章节的 3 条表格锚点会被<b>每个</b>子章节
         * 各认领一遍 —— 实测 6 个章节拿到完全相同的 id=15/28/29，
         * 于是本该无表的「3、本区块渗透率」也被要求输出「基本数据表 + 套管数据表」，
         * 模型造不出来 → 记成「模型未产出有效表」，排查时被误判成模型能力问题。
         *
         * <p>有了段号就能按「批注落在哪个子章节的段落区间内」精确归属，
         * 父章节的批注只发给段号区间真正覆盖它的那一个子章节。
         */
        private int paragraphIndex = -1;

        /**
         * 文档流里<b>下一个章节</b>的段号；自己是最后一节时为 -1。
         *
         * <p>与 {@link #paragraphIndex} 配对使用，构成本节的段落区间
         * {@code [paragraphIndex, nextSectionIndex)}。存在 Section 上而不是每次去翻
         * 扁平列表，是因为 SSE 会把章节分发到不同线程，ThreadLocal 在那里恒为 null。
         */
        private int nextSectionIndex = -1;

        /**
         * 所属一级章节标题（形如「三、压裂工程设计方案」）；自己就是一级章节时为自身标题。
         *
         * <p>🔴 为什么必须挂在这里（2026-11-22）：SSE 生成会把各章节分发到<b>不同线程</b>，
         * 用 ThreadLocal 存「扁平列表」在子线程里恒为 null → 子章节认领不到父章节的
         * 表格锚点 → 提示词里没有「必须出表」→ 模型写散文 → 模板表被清空。
         * 挂在 Section 上则随对象一起传过去，多线程安全。
         *
         * <p>{@code transient}：不需要序列化给前端，章节树只关心 title/level/nodeId。
         */
        private transient String topSection;

        public int getLevel() { return level; }
        public void setLevel(int level) { this.level = level; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
        public List<Section> getChildren() { return children; }
        public void setChildren(List<Section> children) { this.children = children; }
        public String getNodeId() { return nodeId; }
        public void setNodeId(String nodeId) { this.nodeId = nodeId; }
        public int getIndex() { return index; }
        public void setIndex(int index) { this.index = index; }
        public String getTopSection() { return topSection; }
        public void setTopSection(String topSection) { this.topSection = topSection; }
        public int getParagraphIndex() { return paragraphIndex; }
        public void setParagraphIndex(int paragraphIndex) { this.paragraphIndex = paragraphIndex; }
        public int getNextSectionIndex() { return nextSectionIndex; }
        public void setNextSectionIndex(int nextSectionIndex) { this.nextSectionIndex = nextSectionIndex; }
    }

    /**
     * 把「提取形态」指令追加到批注正文末尾。
     *
     * <p><b>为什么要把形态写进批注文本，而不是只放在结构化字段里</b>：
     * <ul>
     *   <li>用户打开 Word 看批注时，能直接看到「这里要出表 / 这里要出图」；</li>
     *   <li>批注被复制、存库、导出、二次编辑后形态不丢（结构化字段会丢）；</li>
     *   <li>任何读批注的下游（老 {@code /generate}、Python 技能、外部调用）都能拿到约束。</li>
     * </ul>
     *
     * <p><b>只给「非正文段落」追加</b>：正文段落是默认形态，追一句「本处输出正文段落」
     * 纯属噪声 —— 42 条批注里 38 条是段落，会给提示词凭空增加 38 行无用内容。
     *
     * <p><b>幂等</b>：已含 {@code 【输出形态】} 标记就跳过。用户可能把带指令的批注
     * 写回模板再读一遍，不能叠成两层。
     */
    private String appendShapeDirective(AnnotationInfo info) {
        if (info == null) return null;
        String content = info.getContent() == null ? "" : info.getContent();
        String type = info.getAnchorType();
        if (type == null || AnchorTypes.PARAGRAPH.equals(type)) return content;
        if (content.contains("【输出形态】")) return content;   // 幂等

        StringBuilder sb = new StringBuilder(content);
        if (!content.isEmpty() && !content.endsWith("\n")) sb.append("\n");
        sb.append("【输出形态】");

        if (AnchorTypes.TABLE.equals(type)) {
            sb.append("此处锚定在表格单元格上，必须输出表格（Markdown 管道表：`| 列1 | 列2 |` + ")
              .append("`|---|---|` 分隔行），不得写成段落或「A：1；B：2」键值串。");
            // 🔴🔴 必须显式要求「表头行 + 分隔行 + 数据行」三件齐全（2026-11-22 实测）。
            //    只写「必须输出表格」时，模型会把分隔行当成"表格已完成"，
            //    产出 `| 列1 | 列2 |` + `|---|---|` 却没有一行数据 → 解析成 1 行×N 列的空壳表
            //    → 回填阶段「模型表 0 张」，用户看到的就是「提取不到数据的表格」。
            //    实测 14 章里有 12 章是这样。
            sb.append("表格必须包含【表头行 + 分隔行 + 至少 1 行数据行】三部分；")
              .append("只写表头和分隔行不算表格，会被判为无效输出。");
            Integer cols = info.getAnchorTableCols();
            if (cols != null && cols > 0) {
                sb.append("原表 ").append(cols).append(" 列。");
            }
            String ctx = info.getAnchorContext();
            if (ctx != null && !ctx.trim().isEmpty()) {
                // 🔴 必须截断：curTableHead 是整行表头原文（8 列表能到 60+ 字），
                //    直接拼进批注会让「批注正文」变得比「业务诉求」还长，
                //    用户在 Word 里看批注时第一屏全是表头，看不清自己想说什么。
                //    30 字足够模型认列表头量纲（顶深/底深/射孔井段…），再多就是噪声。
                String head = ctx.trim().replaceAll("\\s+", " ");
                if (head.length() > 30) head = head.substring(0, 30) + "…";
                // 🔴 「表头参照」这个措辞有坑（2026-11-22 实测）：遇到键值表
                //    （基本数据表 行0 = 地理位置 | 晋城市沁水县龙港镇）时，
                //    模型会把「晋城市沁水县龙港镇」当成列名照抄，
                //    产出 `| 地理位置 | 晋城市沁水县龙港镇 |` 这种错表头。
                //    所以改成「原表首行」，并明确「值是示例、列名以本表实际含义为准」。
                sb.append("原表首行：").append(head)
                  .append("（首行若为「项目 | 具体值」形态则原表无表头，按项目名逐行输出，")
                  .append("不要把这些值当成列名）。");
            }
        } else if (AnchorTypes.IMAGE.equals(type)) {
            sb.append("此处锚定在图片位置上，应给出图片内容要求（图名、图注、需表达的曲线或示意图），")
              .append("不要用大段文字替代图片。");
        } else if (AnchorTypes.CAPTION.equals(type)) {
            sb.append("此处锚定在图表题注行上，输出应为题注文字（如「图3-1 压裂施工曲线」），")
              .append("并保证正文确有对应的图或表。");
        } else if (AnchorTypes.HEADING.equals(type)) {
            sb.append("此处锚定在标题上，只约束本章标题与结构，不要重复输出标题文字。");
        } else {
            return content;
        }
        return sb.toString();
    }

    /**
     * 读取Word文档批注。
     *
     * <p>🔴 各接口（{@code /annotations}、{@code /generate}、{@code /generate/stream}）拿到的
     * {@code annotations} 是<b>前端回传的 JSON</b>，经 {@code parseAnnotations} 重建，
     * 只剩 author/content/dataSource/anchor/commentId/paragraphIndex 这几个字段 ——
     * {@code anchorType / anchorContext / anchorTableCols} 全部丢失。
     * <p>所以形态指令（{@code 【输出形态】…}）不能只在读取时追加一次：必须在每次生成前
     * 用模板<b>重新解析锚点</b>补齐三件套并检查指令。否则用户拿到前端传来的列表一生成，
     * 批注又退回纯文本，形态信息静默消失。
     *
     * <p>产物命中模板原批注时，沿用模板里的锚点信息（模板才是权威）；没命中则保留入参。
     */
    public List<AnnotationInfo> ensureShapeDirectives(MultipartFile file, List<AnnotationInfo> annotations) {
        if (annotations == null || annotations.isEmpty()) return annotations;

        Map<String, Object[]> tplAnchor = new LinkedHashMap<>();   // 原文 → collectCommentAnchors 的命中数组
        try (InputStream is = file.getInputStream();
             XWPFDocument document = new XWPFDocument(is)) {
            XWPFComment[] comments = document.getComments();
            if (comments != null) {
                Map<String, Object[]> anchorMap = collectCommentAnchors(document);
                for (XWPFComment c : comments) {
                    String text = readCommentText(c, document);
                    if (text == null || text.trim().isEmpty()) continue;
                    Object[] hit = anchorMap.get(String.valueOf(c.getId()));
                    if (hit != null) tplAnchor.put(text.trim(), hit);
                }
            }
        } catch (Throwable e) {
            log.warn("形态指令补算失败（沿用入参原值，不影响生成）：{}", e.toString());
            return annotations;
        }

        int shaped = 0;
        for (AnnotationInfo info : annotations) {
            if (info == null) continue;
            String content = info.getContent() == null ? "" : info.getContent();
            // 前端回传的常是「原批注 + 指令」整段，比对模板时要用剥离后的原文
            String origin = content.replaceAll("【输出形态】[\\s\\S]*$", "").trim();
            Object[] hit = tplAnchor.get(origin);
            if (hit != null) applyAnchor(info, hit);
            // appendShapeDirective 只对 table/image/caption/heading 生效，段落原样返回
            String withShape = appendShapeDirective(info);
            if (withShape != null && withShape.contains("【输出形态】")) {
                shaped++;
                info.setContent(withShape);
            }
        }
        log.info("生成前补算形态指令：批注 {} 条，模板锚点 {} 条，带【输出形态】共 {} 条",
                annotations.size(), tplAnchor.size(), shaped);
        return annotations;
    }

    /**
     * 锚点命中结果 → {@link AnnotationInfo}。{@code readAnnotations} 与
     * {@link #ensureShapeDirectives} 共用，避免「两处各写一遍、字段漏一半」。
     */
    private void applyAnchor(AnnotationInfo info, Object[] hit) {
        if (info == null || hit == null) return;
        info.setParagraphIndex((Integer) hit[0]);
        info.setAnchor((String) hit[1]);
        // hit[2] 是「该批注所在的一级章节」，用于 pickAnnotationsFor 精确归属
        info.setSectionTitle((String) hit[2]);
        // hit[3..5]：锚点容器类型 / 容器上下文 / 表格列数
        info.setAnchorType(hit.length > 3 ? (String) hit[3] : null);
        info.setAnchorContext(hit.length > 4 ? (String) hit[4] : null);
        info.setAnchorTableCols(hit.length > 5 ? (Integer) hit[5] : null);
    }

    /**
     * 读取Word文档批注
     */
    public List<AnnotationInfo> readAnnotations(MultipartFile file) throws Exception {
        List<AnnotationInfo> annotations = new ArrayList<>();

        try (InputStream is = file.getInputStream();
             XWPFDocument document = new XWPFDocument(is)) {

            log.info("========== 开始读取文档批注 ==========");
            log.info("文件名: {}", file.getOriginalFilename());
            log.info("文档类型: {}", file.getContentType());
            log.info("文档大小: {} bytes", file.getSize());

            // 通过 POI 标准 API 读取批注
            XWPFComment[] commentsArray = document.getComments();
            int commentCount = (commentsArray != null) ? commentsArray.length : 0;
            log.info("通过 getComments() 检测到 {} 条批注", commentCount);

            // 批注 id → 锚定段落（正文里的 commentRangeStart / commentReference 所在段落下标）
            // 用途：模板批注「首页图标（图标1）」只有靠 id / 锚定段落才能确认它标的是
            // 封面那张图，否则正文里的图注批注和它文本几乎一样，无法区分。
            Map<String, Object[]> anchorMap = collectCommentAnchors(document);

            if (commentsArray != null && commentsArray.length > 0) {
                for (XWPFComment comment : commentsArray) {
                    AnnotationInfo info = new AnnotationInfo();
                    info.setAuthor(comment.getAuthor() != null ? comment.getAuthor() : "未知");
                    info.setContent(readCommentText(comment, document));
                    info.setCreateTime(System.currentTimeMillis());
                    try {
                        info.setCommentId(comment.getId() == null ? null : Integer.valueOf(comment.getId()));
                    } catch (Exception ignore) {
                        info.setCommentId(null);
                    }
                    Object[] hit = info.getCommentId() == null ? null
                            : anchorMap.get(String.valueOf(info.getCommentId()));
                    if (hit != null) {
                        applyAnchor(info, hit);
                    }
                    // 🔴 把「提取形态」直接写进批注文本本身（2026-11-21 用户要求）。
                    //
                    //    背景：形态约束原先只存在于「提示词的独立段落」+「结构化字段 anchorType」里，
                    //    而批注文本本身仍是「字段：套管数据表 | 类型：表格 | …」这种描述。
                    //    后果：① 用户在看批注时不知道这里要出表；
                    //          ② 任何不走 generateSectionContent 的链路（老 /generate 接口、
                    //             直接调 Python 技能、批注导出）都拿不到形态约束；
                    //          ③ 批注被复制/存库/二次编辑后，形态信息就丢了。
                    //    所以这里把形态指令**落到内容里**，让它跟着批注文本走完整条链路。
                    //    注意：必须在 readCommentText 之后、分析 dataSource 之前做 ——
                    //    形态指令是固定句式，不参与 isFormatOnlyAnnotation / inferDataSource 判定
                    //    （那两个方法只看「是否有字段/来源」，追加指令不影响结论）。
                    info.setContent(appendShapeDirective(info));
                    log.info("批注 - id={}, 作者: {}, 锚定段: {}, 容器: {}, 内容: {}",
                            info.getCommentId(), info.getAuthor(),
                            info.getParagraphIndex(),
                            AnchorTypes.label(info.getAnchorType()),
                            truncate(info.getContent(), 60));
                    annotations.add(info);
                }
                log.info("批注锚定命中: {}/{}", anchorMap.size(), commentCount);
            }

            log.info("从文档 {} 共读取到 {} 条批注", file.getOriginalFilename(), annotations.size());
            log.info("========== 读取批注完成 ==========");

            // 分析数据获取方式
            if (!annotations.isEmpty()) {
                log.info("========== 开始分析数据获取方式 ==========");

                // 🔴 先把「纯字体字号」批注挑出来，直接标 format，不送 LLM。
                //
                //    实测一份模板 44 条批注里 17 条是「字体：宋体字号：五号」，
                //    旧实现把它们一起塞进提示词，于是：
                //      ① 白烧 17 条 × 200 字的 token；
                //      ② LLM 对这种无字段的批注只能瞎猜，返回 dataSource=manual/pending，
                //         而这个值会被前端展示成「数据获取方式」，等于给用户假信息。
                //    判 format 用的是同一套判据（PySkillClient 的 annotation 技能会再判一次），
                //    这里做的是「便宜的前置粗筛」，宁可漏判也不要误杀业务批注。
                List<AnnotationInfo> forLlm = new ArrayList<>();
                int formatSkipped = 0;
                int ruleResolved = 0;
                for (AnnotationInfo a : annotations) {
                    if (a == null) continue;
                    if (isFormatOnlyAnnotation(a.getContent())) {
                        a.setDataSource("format");
                        formatSkipped++;
                        continue;
                    }
                    // 结构化批注里作者已经写明「来源：/来源文档：」，直接读出来，不劳 LLM 猜。
                    String inferred = inferDataSourceFromContent(a.getContent());
                    if (inferred != null) {
                        a.setDataSource(inferred);
                        ruleResolved++;
                    } else {
                        // 口语批注（「为第一段射孔位置」「不同工艺此部分有区别」）推不出来，交 LLM
                        forLlm.add(a);
                    }
                }
                if (formatSkipped > 0) {
                    log.info("跳过 {} 条纯字体字号批注（不送 LLM，dataSource 直接标 format）", formatSkipped);
                }
                if (ruleResolved > 0) {
                    log.info("{} 条结构化批注的 dataSource 由批注自带「来源：」字段直接解析，不送 LLM", ruleResolved);
                }

                if (forLlm.isEmpty()) {
                    log.info("无批注需要 LLM 判定 dataSource，跳过");
                } else if (llmService.isEnabled()) {
                    // 优先使用 LLM 分析
                    try {
                        analyzeDataSourcesWithLLM(forLlm);
                    } catch (Exception e) {
                        log.warn("LLM 分析失败，使用本地规则分析: {}", e.getMessage());
                        analyzeDataSourcesLocally(forLlm);
                    }
                } else {
                    log.info("LLM 未启用，使用本地规则分析");
                    analyzeDataSourcesLocally(forLlm);
                }

                log.info("========== 分析完成 ==========");
            }
        }

        return annotations;
    }

    /**
     * 读取一条批注的正文，<b>多段落用换行连接</b>。
     *
     * <h3>为什么不能直接用 {@code comment.getText()}</h3>
     *
     * <p>POI 3.13 的 {@code XWPFComment.getText()} 是遍历 {@code CTComment} 里所有段落，
     * 把每个 {@code <w:t>} 的文本 <b>无分隔符直接拼进一个 StringBuffer</b>。批注一旦分成两段，
     * 读出来就是：
     * <pre>字段：施工管柱 | 处理：整段照抄【说明】本节内容为各工艺通用写法…</pre>
     * 「整段照抄」和「【说明】」粘在一起，模型会把「【说明】…」当成「处理：」的内容，语义串味。
     *
     * <p>模板批注现在开始出现「一行结构化字段 + 一行【说明】」的写法（见 18/19/20 号），
     * 所以必须自己按 {@code <w:p>} 拼，用 {@code \n} 分隔。
     *
     * <h3>🔴 为什么用 JDK DOM 而不是 XMLBeans</h3>
     *
     * <p>试过 {@code CTComments.Factory.parse()} 和 {@code setDocumentType(CTComments.type)}，
     * 都返回 {@code sizeOfCommentArray()=0} —— 明明 XML 里有 43 个 {@code <w:comment>}。
     * 根因是这份 docx 的 comments.xml 根元素写了
     * {@code mc:Ignorable="w14 w15 wp14"}，却没声明 {@code xmlns:w15} / {@code xmlns:wp14}。
     * Word 对此容错，XMLBeans 的类型绑定解析器则直接放弃整个文档体。
     *
     * <p>JDK 自带的 DOM（{@code DocumentBuilderFactory} + {@code getElementsByTagNameNS}）
     * 只按命名空间匹配元素，不校验 {@code mc:Ignorable} 前缀，实测 43 条全部正常读出。
     */
    private static String readCommentText(XWPFComment comment, XWPFDocument document) {
        if (comment == null) return "";
        String id = comment.getId();
        if (id != null) {
            String t = commentBodyCache(document).get(id);
            if (t != null) return t;
        }
        // 缓存没命中（理论上不该发生）→ 回落 POI 原生行为，不比之前更糟
        return comment.getText() == null ? "" : comment.getText();
    }

    /**
     * 批注正文缓存：每次读文档只解析一次 comments.xml。
     *
     * <p>用 {@link WeakHashMap} 挂在 document 上不可行（XWPFDocument 不让我们加字段），
     * 所以用 ThreadLocal 缓存「最近一份 document → id→正文」。读批注是单线程顺序遍历，
     * 同一个 document 的 43 次 {@code readCommentText} 只会解析 1 次 XML。
     */
    private static final ThreadLocal<Object[]> COMMENT_CACHE = new ThreadLocal<>();

    private static Map<String, String> commentBodyCache(XWPFDocument document) {
        Object[] c = COMMENT_CACHE.get();
        if (c != null && c[0] == document) {
            @SuppressWarnings("unchecked")
            Map<String, String> m = (Map<String, String>) c[1];
            return m;
        }
        Map<String, String> m = parseCommentsByDom(document);
        COMMENT_CACHE.set(new Object[]{document, m});
        return m;
    }

    /**
     * 用 JDK DOM 解析 comments.xml，返回「批注 id → 正文（段落用 \n 连接）」。
     *
     * <p>解析失败返回空 Map，调用方自动回落 {@code XWPFComment.getText()}。
     */
    private static Map<String, String> parseCommentsByDom(XWPFDocument document) {
        Map<String, String> out = new HashMap<>();
        if (document == null) return out;
        try {
            for (org.apache.poi.openxml4j.opc.PackagePart part
                    : document.getPackage().getPartsByContentType(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.comments+xml")) {
                try (java.io.InputStream in = part.getInputStream()) {
                    javax.xml.parsers.DocumentBuilderFactory dbf =
                            javax.xml.parsers.DocumentBuilderFactory.newInstance();
                    dbf.setNamespaceAware(true);
                    // 关掉外部实体解析，避免 XXE（读的是用户上传的 docx，不可信）
                    try {
                        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                    } catch (Throwable ignore) {
                        // 老版本 Xerces 不支持该 feature，忽略
                    }
                    dbf.setExpandEntityReferences(false);
                    org.w3c.dom.Document xd = dbf.newDocumentBuilder().parse(in);
                    org.w3c.dom.NodeList cs =
                            xd.getDocumentElement().getElementsByTagNameNS(NS_W, "comment");
                    for (int i = 0; i < cs.getLength(); i++) {
                        org.w3c.dom.Element ce = (org.w3c.dom.Element) cs.item(i);
                        String cid = ce.getAttributeNS(NS_W, "id");
                        if (cid == null || cid.isEmpty()) continue;
                        StringBuilder sb = new StringBuilder();
                        org.w3c.dom.NodeList ps = ce.getElementsByTagNameNS(NS_W, "p");
                        for (int j = 0; j < ps.getLength(); j++) {
                            String pt = domParagraphText((org.w3c.dom.Element) ps.item(j));
                            if (j > 0 && !pt.isEmpty()) sb.append('\n');
                            sb.append(pt);
                        }
                        out.put(cid, sb.toString());
                    }
                }
            }
            log.debug("comments.xml 解析到 {} 条批注正文", out.size());
        } catch (Throwable e) {
            log.warn("comments.xml DOM 解析失败，批注正文回落 getText(): {}", e.toString());
        }
        return out;
    }

    /** WordprocessingML 主命名空间 */
    private static final String NS_W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    /** 取一个 {@code <w:p>} 的纯文本（收齐所有 {@code <w:t>}） */
    private static String domParagraphText(org.w3c.dom.Element p) {
        if (p == null) return "";
        StringBuilder sb = new StringBuilder();
        org.w3c.dom.NodeList ts = p.getElementsByTagNameNS(NS_W, "t");
        for (int i = 0; i < ts.getLength(); i++) {
            org.w3c.dom.Node t = ts.item(i);
            String v = t.getTextContent();
            if (v != null) sb.append(v);
        }
        return sb.toString();
    }

    /**
     * 扫描 document.xml，建立「批注 id → {段落下标, 段落原文, 所属一级章节}」映射。
     *
     * <p>批注的锚定位置有三处可循：{@code commentRangeStart/@w:id}、
     * {@code commentRangeEnd/@w:id}、{@code commentReference/@w:id}。
     * point comment（只有 commentReference，没有 range）也能覆盖。
     *
     * <h3>🔴 必须递归到表格里（旧实现的最大 bug）</h3>
     *
     * <p>{@code body.getPArray()} 只返回 {@code w:body} 的**直接子段落**。实测这份模板：
     * body 直接子段落 228 个，而全文段落 1581 个 —— <b>超过 1300 个段落在表格里</b>，
     * 完全没被扫到。后果有两个：
     * <ul>
     *   <li>锚在表格单元格上的批注（如 17 号挂在「分段射孔方案」表「封隔器位置」列的
     *       {@code /} 单元格）读出来 anchor 是空的、章节是 null；</li>
     *   <li>表格之后的段落序号全部错位，前端拿去对「第几段」全对不上。</li>
     * </ul>
     * 现在按 {@code w:body} 的**文档流顺序深度优先遍历**（段落与表格混排，表格里再逐行逐格），
     * 段落下标就是「文档里第几个段落」，与 {@code XWPFDocument.getBodyElements()} 的直觉一致。
     *
     * <h3>为什么顺带算「所属一级章节」</h3>
     *
     * <p>批注绝大多数锚在**正文段落**上，而不是锚在章节标题上。旧逻辑只认
     * {@code anchor.equals(章节标题)} → 永远匹配不上 → 每条批注都被当「通用批注」
     * 塞进每一章 → 模型照着别章的要求写本章。与其事后拿正文片段反推章节（要靠相似度，
     * 易误判），不如在这里每遍历一段就记下「当前走到哪个一级标题下」，一次算准。
     *
     * <p>返回值第三项可能为 null（批注出现在第一个一级标题之前，比如封面批注）。
     */
    private Map<String, Object[]> collectCommentAnchors(XWPFDocument document) {
        Map<String, Object[]> out = new LinkedHashMap<>();
        try {
            CTBody body = document.getDocument().getBody();
            if (body == null) return out;
            // 当前所处的一级章节标题（用于给批注打归属）
            String[] curH1 = {null};
            int[] paraIdx = {0};
            // 容器上下文：只在真正开始遍历 w:body 时清一次（递归时一路往下传）
            WalkCtx ctx = new WalkCtx();
            // 从 body 的 DOM 节点开始按文档流递归（p 与 tbl 混排）
            walkBody(body.getDomNode(), curH1, paraIdx, out, ctx);
            log.info("批注锚点容器分布: {}", ctx.counts);
        } catch (Throwable e) {
            log.warn("批注锚定段落解析失败（忽略）: {}", e.toString());
        }
        return out;
    }

    /**
     * 遍历过程中携带的「我在哪个容器里」上下文。
     *
     * <p>只活在一次 {@code collectCommentAnchors} 调用内，用字段而不是参数传，
     * 是因为 {@link #walkBody} 的递归签名已经四个参数，再加两三个会极难读。
     */
    private static class WalkCtx {
        /** 当前是否位于某个 {@code <w:tbl>} 内部（跨 tr/tc 递归时保持 true） */
        boolean inTable;
        /** 当前表格的表头首行文本（用于 anchorContext / 列数） */
        String curTableHead;
        /** 当前表格的列数（表头首行单元格数） */
        int curTableCols;
        /** 当前表格的行计数（判断「是否表头行」） */
        int curTableRow;
        /** 当前表格的表头快照是否已定稿（前两行读完后置 true，后续行不再覆盖） */
        boolean tableHeadDone;
        /** 表头行数：0=键值表无表头 / 1=单行表头 / 2=两行合并表头（由前两行内容判定） */
        int tableHeadRows = -1;
        /** 表头第一行的单元格文本（用于与第二行比对、判定表头行数） */
        List<String> headRow0;
        /** 表头第二行的单元格文本 */
        List<String> headRow1;
        /** 表头第一行里「vMerge 延续格」的个数（这些格天生为空，不能算作"没内容"） */
        int headRow0VMerge;
        /** 表头第二行里「vMerge 延续格」的个数 */
        int headRow1VMerge;
        /**
         * 锚在「当前这张表」里的批注 id。
         *
         * <p>表头要读完两行才定稿，而批注可能锚在第 1 行 → 取值时还是 null。
         * 所以先把 id 记下来，等这张表遍历完再回填 anchorContext / anchorTableCols。
         */
        final List<String> pendingInTable = new ArrayList<>();
        /** 统计：各容器类型命中条数，收尾打一行日志方便核对 */
        final Map<String, Integer> counts = new LinkedHashMap<>();
    }

    /**
     * 判定一个段落作为「批注锚点」时的容器类型，并回填上下文。
     *
     * <h3>判据顺序（前级命中即返回）</h3>
     * <ol>
     *   <li><b>表格内</b> → {@code table}，上下文取表头首行（「段号 | 井段 | 簇数」）；</li>
     *   <li><b>图片段落</b>（本段除 {@code <w:drawing>}/{@code <w:pict>} 外没有实质文字）
     *       → {@code image}；</li>
     *   <li><b>题注行</b>（文本以「图/表 + 编号」开头且段落不长）→ {@code caption}；</li>
     *   <li><b>标题段落</b> → {@code heading}；</li>
     *   <li>其余 → {@code paragraph}。</li>
     * </ol>
     *
     * <p>🔴 <b>为什么「图片段落」要判「没有实质文字」而不是「含 drawing」</b>：
     * 压裂设计里的图基本都带题注，但题注常和图在**同一段落**里（图片 run + 文字 run）。
     * 若见到 drawing 就判 image，那么「图3-1 压裂施工曲线」这种带图题注会被判成图片，
     * 生成侧就会去产图 —— 而题注要的是一行文字。所以图片段落的口径定为
     * 「有 drawing，且去掉图形对象后剩余文字极少（≤8 字）」。
     */
    private String classifyAnchor(XWPFParagraph para, String plain, WalkCtx ctx) {
        // ① 表格内
        if (ctx != null && ctx.inTable) {
            return AnchorTypes.TABLE;
        }
        // ② 图片段落
        if (hasDrawing(para)) {
            String rest = plain == null ? "" : plain.trim();
            if (rest.length() <= 8) {
                return AnchorTypes.IMAGE;
            }
        }
        // ③ 题注行
        if (isCaptionText(plain)) {
            return AnchorTypes.CAPTION;
        }
        // ④ 标题
        if (getHeadingLevel(para) > 0) {
            return AnchorTypes.HEADING;
        }
        return AnchorTypes.PARAGRAPH;
    }

    /**
     * 段落里是否有图形对象（{@code <w:drawing>} / {@code <w:pict>}）。
     *
     * <p>不用 {@code para.getRuns()} 里的 {@code run.getEmbeddedPictures()}：
     * 那个 API 只认新版 {@code <w:drawing>}，对老的 {@code <w:pict>}（VML 图形、
     * 部分由 Excel/Visio 粘贴进来的对象）返回空 —— 实测模板封面那张图正是 {@code pict}。
     */
    private boolean hasDrawing(XWPFParagraph para) {
        try {
            CTP ctp = para == null ? null : para.getCTP();
            if (ctp == null) return false;
            String xml = ctp.xmlText();
            return xml.contains("<w:drawing") || xml.contains("<w:pict");
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * 是否图/表题注行：「图3-1 xxx」「表2 压裂液性能」「图 3.1-2 …」。
     *
     * <p>限制长度的原因：「图1 为整体流程，表1 为参数」这种**正文引用句**也以「图」开头，
     * 一旦判成题注，生成侧会去产图。题注行通常很短（≤40 字），引用句通常更长。
     */
    private boolean isCaptionText(String plain) {
        if (plain == null) return false;
        String t = plain.trim();
        if (t.isEmpty() || t.length() > 40) return false;
        return t.matches("^[图表]\\s*\\d{1,2}([.\\-－—]\\d{1,2})?\\s*\\S.*$");
    }

    /**
     * 表格上下文：取<b>全部表头行</b>合并后的文本 + 列数，用于 anchorContext 与 anchorTableCols。
     *
     * <h3>🔴 为什么不能只取第一行（2026-11-22 实测，这是「表格提不到数」的主力真凶）</h3>
     *
     * <p>压裂设计的表格里有大量<b>两行合并表头</b>。模板 {@code TPL2026102409579083} 的
     * 「分段射孔参数表」真实结构是：
     * <pre>
     * 行0: 分段 | 分簇 | 射孔井段（m） | 射孔井段（m） | 厚度（m） | 簇（段）间距（m） | …   ← 上层表头（合并单元格）
     * 行1: 分段 | 分簇 | 顶深          | 底深          | 厚度（m） | 簇（段）间距（m） | …   ← 下层表头
     * 行2: 第一段 | 1 | 1572 | 1573 | 1 | …                                            ← 真正的数据从这里开始
     * </pre>
     * 只取行0 → 传给模型的表头写成 {@code 射孔井段（m） | 射孔井段（m）}，
     * <b>「顶深 / 底深」这一层信息彻底丢失</b>（两列重名）。后果连锁三跳：
     * <ol>
     *   <li>模型不知道要分顶深/底深 → 只产 10 列，模板是 11 列；</li>
     *   <li>回填时按列号硬塞 → 从「厚度」开始<b>整排右移一格</b>，数据全部错位；</li>
     *   <li>更糟的是回填起点用了 {@code trs.get(1)}（假定「第0行=表头、第1行=数据」），
     *       实际把数据灌进了「顶深/底深」这行子表头里，真正的数据行仍然全空 ——
     *       用户看到的就是「表格提取不到数据」。</li>
     * </ol>
     *
     * <h3>合并规则</h3>
     * <p>行0 每个单元格按 {@code gridSpan} 展开成 N 份文本；若行1 对应位置有更具体的文本
     * （顶层是「射孔井段（m）」、下层是「顶深」），取<b>下层</b> —— 下层总是更精确的那一层。
     * 但只有当上层文本不是「一个覆盖多列的合并标题」时才这样取：
     * 「射孔井段（m）」横跨 2 列，作为分组名保留更有信息量，所以最终写成
     * {@code 射孔井段-顶深 | 射孔井段-底深}，两层信息都不丢。
     *
     * <h3>表头行数的判定</h3>
     * <p>{@link #countHeaderRows} 自适应，不能写死 1 或 2：
     * 「基本数据表」这类键值表<b>根本没有表头</b>（行0 就是「地理位置 | 值」），
     * 强行当表头会让模型把示例值当列名，并且回填时永远丢掉第一行。
     */
    private void snapshotTableHead(org.w3c.dom.Node trNode, WalkCtx ctx) {
        if (ctx == null || trNode == null) return;
        // 表头最多两行；定稿后直接返回（省掉后续每行的重复解析）
        if (ctx.tableHeadDone) return;
        if (ctx.curTableRow > 2) return;
        try {
            List<String> cells = new ArrayList<>();
            org.w3c.dom.NodeList kids = trNode.getChildNodes();
            int rawTc = 0;
            int vmergeCont = 0;          // 本行「vMerge 延续格」个数（文字在上一行）
            for (int i = 0; i < kids.getLength(); i++) {
                org.w3c.dom.Node c = kids.item(i);
                if (c.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) continue;
                if (!"tc".equals(localNameOf(c))) continue;
                rawTc++;
                String cellText = domParagraphText(c).trim();
                // vMerge 无 val 或 val="continue" → 延续格（内容为空，文字在上方 restart 格）
                int vm = vMergeKind(c);
                if (vm == 2) vmergeCont++;
                // 🔴 按 gridSpan 展开：合并单元格 「射孔井段（m）」横跨 2 列时，
                //    必须占满 2 个槽位，否则行1 的「顶深 | 底深」会整体左移，
                //    拼出来的表头与真实列一一错位（比丢层更难查）。
                int span = gridSpanOf(c);
                for (int s = 0; s < span; s++) cells.add(cellText);
            }
            if (cells.isEmpty()) {
                log.info("[表头快照] 行{} 没有 tc 子节点（rawTc=0），跳过", ctx.curTableRow);
                return;
            }

            if (ctx.headRow0 == null) {
                // 第一行：先记列数与首行文本，是否算表头由第二行来定夺
                ctx.curTableCols = cells.size();
                ctx.headRow0 = cells;
                ctx.headRow0VMerge = vmergeCont;
                log.info("[表头快照] 行{} rawTc={} 展开后{}列 vMerge延续={}：{}",
                        ctx.curTableRow, rawTc, cells.size(), vmergeCont,
                        String.join(" | ", cells).length() > 120
                                ? String.join(" | ", cells).substring(0, 120) + "…"
                                : String.join(" | ", cells));
                return;
            }
            // 第二行：决定「表头到底有几行」
            ctx.headRow1 = cells;
            ctx.headRow1VMerge = vmergeCont;
            ctx.tableHeadRows = decideHeaderRows(ctx.headRow0, cells,
                    ctx.headRow0VMerge, vmergeCont);
            ctx.curTableHead = composeTableHead(ctx);
            ctx.tableHeadDone = true;
            log.info("[表头快照] 行{} 定稿：表头 {} 行 → {}", ctx.curTableRow,
                    ctx.tableHeadRows,
                    ctx.curTableHead == null ? "null" : (ctx.curTableHead.length() > 160
                            ? ctx.curTableHead.substring(0, 160) + "…" : ctx.curTableHead));
        } catch (Throwable e) {
            // 取表头失败不影响主流程，anchorContext 留空即可
            log.info("[表头快照] 行{} 失败：{}", ctx.curTableRow, e.toString());
        }
    }

    /**
     * 判定 {@code <w:tc>} 的纵向合并类型。
     *
     * @return 0 = 不参与纵向合并；1 = restart（本格开始合并，文字在这里）；
     *         2 = continue（延续格，<b>内容为空</b>，文字在上一行的 restart 格）
     */
    private int vMergeKind(org.w3c.dom.Node tcNode) {
        if (tcNode == null) return 0;
        try {
            org.w3c.dom.NodeList kids = tcNode.getChildNodes();
            for (int i = 0; i < kids.getLength(); i++) {
                org.w3c.dom.Node c = kids.item(i);
                if (c.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) continue;
                if (!"tcPr".equals(localNameOf(c))) continue;
                org.w3c.dom.NodeList prs = c.getChildNodes();
                for (int j = 0; j < prs.getLength(); j++) {
                    org.w3c.dom.Node p = prs.item(j);
                    if (p.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) continue;
                    if (!"vMerge".equals(localNameOf(p))) continue;
                    // <w:vMerge/> 没有 val → 延续格；<w:vMerge w:val="restart"/> → 起始格
                    //
                    // 🔴 属性读取在 XMLBeans 的 DOM 视图上很坑（2026-11-22 实测）：
                    //    1) `getNodeName()` 可能返回带命名空间的 `w:val`，也可能只返回 `val`；
                    //    2) 属性节点可能压根没被 DOM 视图暴露出来（getAttributes().getLength()==0），
                    //       于是「无 val」和「val=restart」被混为一谈，全部判成延续格。
                    //    实测表3 行0 的 9 个 restart 格全被算成延续格（vMerge0=0），
                    //    只因 blank1=9 凑巧让 emptyRatio 落到 0，才没暴露成判定错误。
                    //    这里改成：先试 getAttributeNS（XMLBeans 对 w 命名空间支持最好），
                    //    再退回遍历属性，最后退回 xmlText 里搜 restart —— 三层兜底。
                    String val = vMergeValOf(p);
                    if (val == null) return 2;
                    val = val.trim();
                    if ("restart".equalsIgnoreCase(val)) return 1;
                    return 2;                      // "continue" 或其它 → 按延续格算
                }
            }
        } catch (Throwable ignore) { }
        return 0;
    }

    /**
     * 读 {@code <w:vMerge>} 的 {@code w:val}，{@code null} 表示元素上没有 val（= 延续格）。
     *
     * <p>三层兜底，理由见 {@link #vMergeKind} 里的注释。
     */
    private String vMergeValOf(org.w3c.dom.Node vmNode) {
        if (vmNode == null) return null;
        org.w3c.dom.Element el = vmNode instanceof org.w3c.dom.Element
                ? (org.w3c.dom.Element) vmNode : null;
        // ① 直接按命名空间取（XMLBeans 对 w 命名空间支持最好）
        try {
            String v = el == null ? null : el.getAttributeNS(
                    "http://schemas.openxmlformats.org/wordprocessingml/2006/main", "val");
            if (v != null && !v.isEmpty()) return v;
        } catch (Throwable ignore) { }
        // ② 无命名空间 / 其它前缀
        try {
            String v = el == null ? null : el.getAttribute("w:val");
            if (v != null && !v.isEmpty()) return v;
            v = el == null ? null : el.getAttribute("val");
            if (v != null && !v.isEmpty()) return v;
        } catch (Throwable ignore) { }
        // ③ 遍历属性表（本地名对齐 val）
        try {
            org.w3c.dom.NamedNodeMap at = vmNode.getAttributes();
            if (at != null) {
                for (int k = 0; k < at.getLength(); k++) {
                    org.w3c.dom.Node a = at.item(k);
                    if (a == null) continue;
                    String an = a.getNodeName();
                    if (an == null) continue;
                    int colon = an.indexOf(':');
                    String local = colon >= 0 ? an.substring(colon + 1) : an;
                    if ("val".equals(local)) {
                        String v = a.getNodeValue();
                        if (v != null && !v.isEmpty()) return v;
                    }
                }
            }
        } catch (Throwable ignore) { }
        // ④ 最后兜底：从 XML 文本里找 restart（只在 DOM 完全取不到属性时走到这里）
        try {
            String xml = vmNode.toString();
            if (xml != null && xml.contains("restart")) return "restart";
            if (xml != null && xml.contains("continue")) return "continue";
        } catch (Throwable ignore) { }
        return null;
    }

    /** 读一个 {@code <w:tc>} 的 gridSpan（合并列数），失败返回 1。 */
    private int gridSpanOf(org.w3c.dom.Node tcNode) {
        try {
            org.w3c.dom.NodeList kids = tcNode.getChildNodes();
            for (int i = 0; i < kids.getLength(); i++) {
                org.w3c.dom.Node c = kids.item(i);
                if (c.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) continue;
                if (!"tcPr".equals(localNameOf(c))) continue;
                org.w3c.dom.NodeList prs = c.getChildNodes();
                for (int j = 0; j < prs.getLength(); j++) {
                    org.w3c.dom.Node p = prs.item(j);
                    if (p.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) continue;
                    if (!"gridSpan".equals(localNameOf(p))) continue;
                    // 与 vMergeValOf 同理，属性读取走统一兜底
                    String sv = vMergeValOf(p);
                    if (sv == null) continue;
                    try {
                        int v = Integer.parseInt(sv.trim());
                        if (v > 0 && v < 64) return v;
                    } catch (Throwable ignore) { }
                }
            }
        } catch (Throwable ignore) { }
        return 1;
    }

    /**
     * 依据前两行内容判定「表头占几行」。
     *
     * <h3>判据顺序（前级命中即返回）</h3>
     * <ol>
     *   <li><b>键值表 → 0 行</b>：行0 与行1 都是「标签 | 值 | 标签 | 值」交替节奏。
     *       例：基本数据表 {@code 地理位置 | 晋城市沁水县龙港镇}。</li>
     *   <li><b>行1 含数值 → 1 行</b>：行1 已经是数据了。</li>
     *   <li><b>空值率 ≥ 40% → 1 行</b>：表单式表格（{@code 设计人 | | | 设计时间 | | }），
     *       两行的差异只是另一个空标签，不是下层表头。</li>
     *   <li><b>存在「两层都非空且不同」的列 → 2 行</b>：纵向合并的列两行文本<b>完全相同</b>，
     *       不会计入 diff；一旦有列不同，说明行1 仍在描述列。
     *       ⚠️ 这一条不能改成「same 过半即 1 行」—— 实测分段射孔表 11 列里
     *       9 列纵向合并、只有「射孔井段」2 列细分，按过半判会丢掉顶深/底深。</li>
     * </ol>
     *
     * <h3>实测覆盖（TPL2026102409579083 的 15 张表，2026-11-22）</h3>
     * <pre>
     *   表00 设计人签署   13×6  → 1 行（表单，空值率高）
     *   表01 基本数据      7×4  → 0 行（键值表，7 行全是数据）
     *   表02 套管数据      6×8  → 1 行
     *   表03 分段射孔     14×11 → 2 行（射孔井段-顶深 / 射孔井段-底深）
     *   表04 破碎指数     14×9  → 2 行（同上）
     *   表05~14            → 1 行
     * </pre>
     */
    private int decideHeaderRows(List<String> r0, List<String> r1) {
        return decideHeaderRows(r0, r1, 0, 0);
    }

    /**
     * 同上，额外传入两行各自的「vMerge 延续格」个数。
     *
     * <p>🔴 为什么要单独传：vMerge 的延续格天生为空（文字在上一行的 restart 格里），
     * 属于<b>结构性空值</b>，不能算进「表单空标签」的空值率。
     * 实测分段射孔表 11 列里 9 列是 vMerge 延续格 —— 不扣掉就会误判成 1 行表头。
     */
    private int decideHeaderRows(List<String> r0, List<String> r1, int vm0, int vm1) {
        if (r0 == null || r0.isEmpty()) return 0;
        if (r1 == null || r1.isEmpty()) return 1;

        // ① 键值表：行0 是「标签 | 值 | 标签 | 值」节奏 → 无表头
        if (looksLikeKeyValueRow(r0) && looksLikeKeyValueRow(r1)) return 0;

        // ② 行1 出现数值 → 必然是数据行，表头只有 1 行
        if (rowHasNumber(r1)) return 1;

        // ③ 两行逐列比对
        int same = 0, diff = 0, blank0 = 0, blank1 = 0;
        int n = Math.max(r0.size(), r1.size());
        for (int i = 0; i < n; i++) {
            String a = i < r0.size() ? r0.get(i) : "";
            String b = i < r1.size() ? r1.get(i) : "";
            if (a == null) a = "";
            if (b == null) b = "";
            a = a.trim();
            b = b.trim();
            if (a.isEmpty()) blank0++;
            if (b.isEmpty()) blank1++;
            if (!a.isEmpty() && a.equals(b)) same++;
            else if (!a.isEmpty() && !b.isEmpty()) diff++;
        }
        int filled = n - Math.max(blank0, blank1);

        // ④ 空值率高的表单式表格 → 单行表头
        //
        // 🔴 必须先扣掉「纵向合并（vMerge）的延续格」（2026-11-22，本轮最后一个坑）。
        //
        //    vMerge 的延续格天生就是空的 —— 它的文字在上一行的 restart 格里。
        //    实测分段射孔表：行0 的 11 列里有 9 列是 vMerge restart，行1 对应位置
        //    全是空 tc。若把这些结构性空值算进 emptyRatio：
        //        表3（11 列 / 9 个 vMerge）= 9/22 = 0.41  → 越过 0.40 阈值 → 误判 1 行表头
        //        表4（9 列  / 7 个 vMerge）= 7/18 = 0.39  → 擦线通过 → 正确判 2 行
        //    同一套结构的表，判定结果一个对一个错，纯粹是分母凑巧。
        //    扣掉 vMerge 延续格后：表3 = 0/4、表4 = 0/4，全部干净地落到「2 行表头」。
        int realCells = Math.max(1, (n - vm0) + (n - vm1));
        int realBlank = Math.max(0, blank0 - vm0) + Math.max(0, blank1 - vm1);
        double emptyRatio = (double) realBlank / realCells;
        int verdict;
        if (emptyRatio >= 0.4) {
            verdict = 1;
        } else if (diff >= 1) {
            // ⑤ 有「两层都不同」的列 → 上层是分组名、下层是列名，双层表头
            verdict = 2;
        } else {
            // ⑥ 两行完全重复（整表纵向合并）→ 单行表头
            verdict = 1;
        }
        if (log.isInfoEnabled()) {
            log.info("[表头判据] n={} same={} diff={} blank0={} blank1={} vMerge0={} vMerge1={}"
                            + " → 实空 {}/{} = {} → 表头{}行"
                            + "\n    r0={}\n    r1={}",
                    n, same, diff, blank0, blank1, vm0, vm1,
                    realBlank, realCells, String.format("%.2f", emptyRatio), verdict,
                    String.join(" | ", r0), String.join(" | ", r1));
        }
        return verdict;
    }

    /**
     * 「标签 | 值 | 标签 | 值」交替节奏，且标签都很短（≤10 字）。
     *
     * <p>🔴 必须先折叠相邻重复值：合并单元格在 POI/python-docx 里会被展开成多份
     * （基本数据表行0 = {@code 地理位置 | 值 | 值 | 值}），不折叠会把 4 列算成
     * 2 组里只命中 1 组 → 判不出键值表。
     */
    private boolean looksLikeKeyValueRow(List<String> cells) {
        if (cells == null) return false;
        List<String> c = dedupAdjacent(cells);
        if (c.size() < 2) return false;
        int pairs = 0;
        for (int i = 0; i + 1 < c.size(); i += 2) {
            String k = c.get(i) == null ? "" : c.get(i).trim();
            String v = c.get(i + 1) == null ? "" : c.get(i + 1).trim();
            if (k.isEmpty() || v.isEmpty()) continue;
            if (k.length() <= 10 && (v.length() > k.length() || v.matches(".*\\d.*"))) pairs++;
        }
        return pairs * 2 >= c.size();
    }

    /** 折叠相邻重复值（合并单元格被展开的产物）。 */
    private List<String> dedupAdjacent(List<String> cells) {
        List<String> out = new ArrayList<>();
        if (cells == null) return out;
        for (String c : cells) {
            String t = c == null ? "" : c.trim();
            if (!out.isEmpty() && out.get(out.size() - 1).equals(t) && !t.isEmpty()) continue;
            out.add(t);
        }
        return out;
    }

    /**
     * 一行里是否出现「数值型」内容（纯数字 / 带单位数字 / 区间 / 日期段）。
     *
     * <p>🔴 必须「含数字」才算。旧正则写成
     * {@code [\\d.…]*(?:[a-zA-Z]+)?}，字符集可以为空 → <b>任何字符串都命中</b>，
     * 于是「顶深 | 底深」被判成数据行，两行表头退化成一行，顶深/底深永久丢失。
     */
    private boolean rowHasNumber(List<String> cells) {
        if (cells == null) return false;
        for (String c : cells) {
            if (c == null) continue;
            String t = c.trim();
            if (t.isEmpty()) continue;
            if (!t.matches(".*\\d.*")) continue;          // 必须含数字
            // 整体是「数字 + 可选单位/符号」
            if (t.matches("[\\d.,．，%％+\\-～~/×xX*()（）\\s]*([a-zA-Zα-ωΑ-Ω%°³²]+)?[\\d.,．，%％+\\-～~/×xX*()（）\\s]*")) {
                return true;
            }
            // 「4.50-93.17m」「6~9」「20-40」这类
            if (t.matches(".*\\d+\\s*[.．]?\\s*\\d*\\s*[-~～]\\s*\\d.*")) return true;
        }
        return false;
    }

    /**
     * 把「表头 0 行 / 2 行」拼成给模型看的表头文本，保证<b>不丢层</b>。
     *
     * <p>例（分段射孔表）：{@code 分段 | 分簇 | 射孔井段-顶深 | 射孔井段-底深 | 厚度（m） | …}
     */
    private String composeTableHead(WalkCtx ctx) {
        if (ctx == null) return null;
        List<String> r0 = ctx.headRow0;
        List<String> r1 = ctx.headRow1;
        if (r0 == null || r0.isEmpty()) return null;
        if (ctx.tableHeadRows <= 1 || r1 == null || r1.isEmpty()) {
            // 键值表（0 行表头）也返回行0，供提示词标注「原表是 键|值 结构」
            return truncate(String.join(" | ", r0), 160);
        }
        int n = Math.max(r0.size(), r1.size());
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String a = i < r0.size() && r0.get(i) != null ? r0.get(i).trim() : "";
            String b = i < r1.size() && r1.get(i) != null ? r1.get(i).trim() : "";
            if (b.isEmpty()) { out.add(a); continue; }
            if (a.isEmpty() || a.equals(b)) { out.add(b); continue; }
            // 上层是跨列分组名、下层是列名 → 两层都保留（射孔井段（m）-顶深）
            out.add(a + "-" + b);
        }
        return truncate(String.join(" | ", out), 200);
    }

    /**
     * 按文档流顺序深度优先遍历一个 XML 节点下的所有段落，顺带记录章节指针。
     *
     * <p><b>为什么必须递归到表格里</b>：{@code body.getPArray()} 只返回 {@code w:body}
     * 的**直接子段落**。实测这份模板：body 直接子段落 228 个，而全文段落 1581 个 ——
     * 超过 1300 个段落在表格里，完全没被扫到。后果是「锚在表格单元格上的批注」
     * （如 17 号挂在「分段射孔方案」表「封隔器位置」列的 {@code /} 单元格）读出来
     * 既没有 anchor 也没有章节归属。
     *
     * <p>🔴 <b>只能用 DOM Level 1/2 API</b>：XMLBeans 的 DOM 实现**不支持 Level 3**，
     * 调用 {@code getLocalName()} / {@code getElementsByTagNameNS()} / {@code getTextContent()}
     * 会直接抛 {@code RuntimeException: DOM Level 3 Not implemented}，
     * 而这段代码在 try 里 → 一抛整批 44 条锚点全丢（实测「锚定命中: 0/44」）。
     * 所以下面统统用 {@code getNodeName()} + 手工剥前缀、{@code getAttributes()} 手工找属性。
     */
    private void walkBody(org.w3c.dom.Node node, String[] curH1, int[] paraIdx,
                          Map<String, Object[]> out, WalkCtx ctx) {
        org.w3c.dom.NodeList children = node.getChildNodes();
        if (children == null) {
            return;
        }
        for (int i = 0; i < children.getLength(); i++) {
            org.w3c.dom.Node child = children.item(i);
            if (child.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) {
                continue;
            }
            String local = localNameOf(child);

            if ("p".equals(local)) {
                String plain = domParagraphText(child);
                String h1 = heading1OfDom(child, plain);
                if (h1 != null) {
                    curH1[0] = h1;
                }

                Set<String> ids = new LinkedHashSet<>();
                collectCommentIds(child, ids);
                if (!ids.isEmpty()) {
                    String text = truncate(plain, 60);
                    // 容器类型判定：只能在这里做 —— 出了这个递归，就再也分不清
                    // 「这个段落是正文还是表格单元格里的」了（POI 的 getBodyElements
                    // 只给顶层表格对象，拿不到单元格里的段落归属）。
                    String anchorType = classifyAnchorByDom(child, plain, ctx);
                    boolean inTableAnchor = ctx != null && AnchorTypes.TABLE.equals(anchorType);
                    // 🔴 表头文本「延迟取值」（2026-11-22 实测）。
                    //
                    //    表头要到**第二行**读完才能定稿（要先看两行才判得出是 0/1/2 行表头）。
                    //    批注若锚在表格**第 1 行**的单元格上（基本数据表、套管表都有这种），
                    //    此刻 ctx.curTableHead 还是 null → anchorContext 空 → 提示词里
                    //    没有表头约束 → 模型自由发挥。实测 4 条表格锚点里 3 条因此变空。
                    //    修法：先记 null，等这张表遍历完（walkBody 返回后）统一回填。
                    String anchorCtx = inTableAnchor
                            ? null
                            : (AnchorTypes.IMAGE.equals(anchorType) || AnchorTypes.CAPTION.equals(anchorType)
                            ? truncate(plain, 80) : null);
                    Integer cols = inTableAnchor && ctx.curTableCols > 0 ? ctx.curTableCols : null;
                    if (ctx != null) {
                        ctx.counts.merge(anchorType, 1, Integer::sum);
                    }
                    for (String id : ids) {
                        // 一个 range 可能跨多段：以第一段（段落下标最小者）为准
                        if (!out.containsKey(id)) {
                            // 数组长度从 3 扩到 6：后三项是容器类型/上下文/列数。
                            // ⚠️ 所有读取点都用固定下标 0/1/2 取前三项，扩长不破坏兼容；
                            //    旧代码若按 hit.length==3 判断的地方必须一起改（本文件已核对）。
                            out.put(id, new Object[]{paraIdx[0], text, curH1[0],
                                    anchorType, anchorCtx, cols});
                            // 记录「这条锚点在表里，等表遍历完再补上下文与列数」
                            if (inTableAnchor && ctx != null) ctx.pendingInTable.add(id);
                        }
                    }
                }
                paraIdx[0]++;
            } else if ("tbl".equals(local)) {
                // 进入表格：记下「在表里」，并重置表头快照
                boolean prevInTable = ctx != null && ctx.inTable;
                String prevHead = ctx == null ? null : ctx.curTableHead;
                int prevCols = ctx == null ? 0 : ctx.curTableCols;
                boolean prevDone = ctx == null ? true : ctx.tableHeadDone;
                int prevHeadRows = ctx == null ? -1 : ctx.tableHeadRows;
                List<String> prevRow0 = ctx == null ? null : ctx.headRow0;
                List<String> prevRow1 = ctx == null ? null : ctx.headRow1;
                int prevVm0 = ctx == null ? 0 : ctx.headRow0VMerge;
                int prevVm1 = ctx == null ? 0 : ctx.headRow1VMerge;
                if (ctx != null) {
                    ctx.inTable = true;
                    ctx.curTableHead = null;
                    ctx.curTableCols = 0;
                    ctx.tableHeadDone = false;
                    ctx.tableHeadRows = -1;
                    ctx.headRow0 = null;
                    ctx.headRow1 = null;
                    ctx.headRow0VMerge = 0;
                    ctx.headRow1VMerge = 0;
                    ctx.curTableRow = 0;
                    ctx.pendingInTable.clear();
                }
                walkBody(child, curH1, paraIdx, out, ctx);
                // 🔴 表遍历完 → 表头已定稿，把「锚在这张表里的批注」的
                //    anchorContext / anchorTableCols 补上（延迟取值，见 w:p 分支的注释）。
                if (ctx != null) {
                    if (!ctx.pendingInTable.isEmpty()) {
                        for (String pid : ctx.pendingInTable) {
                            Object[] hit = out.get(pid);
                            if (hit == null || hit.length < 6) continue;
                            if (hit[4] == null) hit[4] = ctx.curTableHead;
                            if (hit[5] == null && ctx.curTableCols > 0) hit[5] = ctx.curTableCols;
                        }
                        log.info("[表头回填] 本表 {} 条表格锚点补上下文，表头 {} 行 / {} 列 / 上下文{}",
                                ctx.pendingInTable.size(), ctx.tableHeadRows, ctx.curTableCols,
                                ctx.curTableHead == null ? "为空" : "已补");
                        ctx.pendingInTable.clear();
                    }
                    // 出表：恢复外层状态（表格可能嵌套，如单元格里再放表）
                    ctx.inTable = prevInTable;
                    ctx.curTableHead = prevHead;
                    ctx.curTableCols = prevCols;
                    ctx.tableHeadDone = prevDone;
                    ctx.tableHeadRows = prevHeadRows;
                    ctx.headRow0 = prevRow0;
                    ctx.headRow1 = prevRow1;
                    ctx.headRow0VMerge = prevVm0;
                    ctx.headRow1VMerge = prevVm1;
                }
            } else if ("tr".equals(local)) {
                // 🔴 顺序不能反：curTableRow 是 <b>0 基</b>行号（行0 = 第一行）。
                //    旧代码先 ++ 再快照 → 行号错位一位，日志里「行1」其实是行0，
                //    而且 `curTableRow > 2` 这个守卫会把真正的数据行（行2）放进来一起参与判定。
                snapshotTableHead(child, ctx);
                if (ctx != null) ctx.curTableRow++;
                walkBody(child, curH1, paraIdx, out, ctx);
            } else if ("tc".equals(local)
                    || "sdt".equals(local) || "sdtContent".equals(local)
                    || "txbxContent".equals(local) || "body".equals(local)
                    || "hdr".equals(local) || "ftr".equals(local)) {
                // 容器节点：进去继续找段落（段序号只在真正的 w:p 上累加）
                walkBody(child, curH1, paraIdx, out, ctx);
            }
        }
    }

    /**
     * 与 {@link #classifyAnchor} 同口径，但只吃 DOM 节点。
     *
     * <p>为什么要两份：{@code walkBody} 这里是纯 DOM 遍历（XMLBeans 的 DOM 不支持
     * Level 3，且拿 {@code XWPFParagraph} 需要反查 body，代价高）；而 {@code classifyAnchor}
     * 是给「按 POI 段落对象」调用的场合准备的。两份判据必须一致，所以都走同一批
     * 常量与正则表达（见 {@link AnchorTypes}）。
     */
    private String classifyAnchorByDom(org.w3c.dom.Node pNode, String plain, WalkCtx ctx) {
        if (ctx != null && ctx.inTable) {
            return AnchorTypes.TABLE;
        }
        boolean hasDrawing = false;
        boolean isHeading = false;
        try {
            String xml = nodeXml(pNode);
            hasDrawing = xml.contains("<w:drawing") || xml.contains("<w:pict");
            isHeading = xml.contains("w:val=\"Heading") || xml.contains("w:val=\"heading")
                    || xml.contains("w:val=\"1\"") && xml.contains("w:pStyle");
        } catch (Throwable ignore) {
            // 取 XML 失败就按「没有图、不是标题」处理，落回 paragraph/caption
        }
        if (hasDrawing) {
            String rest = plain == null ? "" : plain.trim();
            if (rest.length() <= 8) {
                return AnchorTypes.IMAGE;
            }
        }
        if (isCaptionText(plain)) {
            return AnchorTypes.CAPTION;
        }
        if (isHeading) {
            return AnchorTypes.HEADING;
        }
        return AnchorTypes.PARAGRAPH;
    }

    /** 取 DOM 节点的 XML 串（XMLBeans DOM 不支持 getTextContent，只能自己拼）。 */
    private static String nodeXml(org.w3c.dom.Node n) {
        try {
            if (n instanceof org.apache.xmlbeans.XmlObject) {
                return ((org.apache.xmlbeans.XmlObject) n).xmlText();
            }
            return n.getNodeName();
        } catch (Throwable e) {
            return "";
        }
    }

    /** 去掉命名空间前缀的节点名（XMLBeans DOM 的 getLocalName() 不可用）。 */
    private static String localNameOf(org.w3c.dom.Node n) {
        String name = n.getNodeName();
        if (name == null) {
            return "";
        }
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    /**
     * 取 DOM 段落节点的纯文本。
     *
     * <p>不用 {@code getTextContent()}（Level 3，XMLBeans 未实现），
     * 而是自己递归只收 {@code w:t} 的文本 —— 顺带把 {@code w:tab} 当制表符、
     * {@code w:br} 当换行，与 POI 的 {@code XWPFParagraph.getText()} 口径接近。
     */
    private static String domParagraphText(org.w3c.dom.Node p) {
        StringBuilder sb = new StringBuilder();
        appendText(p, sb);
        return sb.toString();
    }

    private static void appendText(org.w3c.dom.Node node, StringBuilder sb) {
        org.w3c.dom.NodeList children = node.getChildNodes();
        if (children == null) {
            return;
        }
        for (int i = 0; i < children.getLength(); i++) {
            org.w3c.dom.Node c = children.item(i);
            short t = c.getNodeType();
            if (t == org.w3c.dom.Node.TEXT_NODE || t == org.w3c.dom.Node.CDATA_SECTION_NODE) {
                sb.append(c.getNodeValue());
                continue;
            }
            if (t != org.w3c.dom.Node.ELEMENT_NODE) {
                continue;
            }
            String local = localNameOf(c);
            if ("t".equals(local)) {
                // w:t 的直接子文本就是我们想要的
                org.w3c.dom.NodeList ts = c.getChildNodes();
                if (ts != null) {
                    for (int k = 0; k < ts.getLength(); k++) {
                        String v = ts.item(k).getNodeValue();
                        if (v != null) {
                            sb.append(v);
                        }
                    }
                }
            } else if ("tab".equals(local)) {
                sb.append('\t');
            } else if ("br".equals(local) || "cr".equals(local)) {
                sb.append('\n');
            } else if ("pPr".equals(local)) {
                // 段落属性里没有正文文本，跳过（避免把样式名当文本）
                continue;
            } else {
                appendText(c, sb);
            }
        }
    }

    /** 递归收集段落里出现的批注 id。 */
    private static void collectCommentIds(org.w3c.dom.Node node, Set<String> ids) {
        org.w3c.dom.NodeList children = node.getChildNodes();
        if (children == null) {
            return;
        }
        for (int i = 0; i < children.getLength(); i++) {
            org.w3c.dom.Node child = children.item(i);
            if (child.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) {
                continue;
            }
            String local = localNameOf(child);
            if ("commentRangeStart".equals(local)
                    || "commentRangeEnd".equals(local)
                    || "commentReference".equals(local)) {
                String id = attr(child, "id");
                if (id != null && id.matches("\\d+")) {
                    ids.add(id);
                }
            }
        }
    }

    /**
     * 读属性值（按去前缀的属性名匹配）。
     *
     * <p>不用 {@code getLocalName()}：那是 Level 3，XMLBeans 会抛 Not implemented。
     */
    private static String attr(org.w3c.dom.Node el, String localName) {
        org.w3c.dom.NamedNodeMap attrs = el.getAttributes();
        if (attrs == null) {
            return null;
        }
        for (int i = 0; i < attrs.getLength(); i++) {
            org.w3c.dom.Node a = attrs.item(i);
            if (localName.equals(localNameOf(a))) {
                return a.getNodeValue();
            }
        }
        return null;
    }

    /** DOM 版的一级标题判定，只用 Level 1/2 API，判据与 {@link #getHeadingLevel} 保持一致。 */
    private String heading1OfDom(org.w3c.dom.Node p, String plain) {
        String text = plain == null ? "" : plain.trim();
        if (text.isEmpty() || text.length() > 60) {
            return null;
        }
        // 图题 / 表题不是章节
        if (text.matches("^(附\\s*图|附\\s*表|图|表)\\s*[0-9０-９一二三四五六七八九十].*")) {
            return null;
        }
        try {
            org.w3c.dom.Node pPr = firstChildByLocal(p, "pPr");
            if (pPr != null) {
                org.w3c.dom.Node pStyle = firstChildByLocal(pPr, "pStyle");
                if (pStyle != null) {
                    String style = attr(pStyle, "val");
                    if (style != null) {
                        String s = style.trim();
                        if (s.contains("Heading1") || s.equals("1") || s.equals("标题1")) {
                            return text;
                        }
                    }
                }
                org.w3c.dom.Node outline = firstChildByLocal(pPr, "outlineLvl");
                if (outline != null && "0".equals(attr(outline, "val"))) {
                    return text;
                }
            }
        } catch (Throwable ignore) {
            // 样式读取失败不影响主流程
        }
        if (text.matches("^[一二三四五六七八九十]+、.{1,50}$")
                || text.matches("^第[一二三四五六七八九十]+章\\s*.{0,50}$")) {
            return text;
        }
        return null;
    }

    /** 取第一个指定名字的直接子元素（去前缀比较）。 */
    private static org.w3c.dom.Node firstChildByLocal(org.w3c.dom.Node parent, String local) {
        org.w3c.dom.NodeList kids = parent.getChildNodes();
        if (kids == null) {
            return null;
        }
        for (int i = 0; i < kids.getLength(); i++) {
            org.w3c.dom.Node k = kids.item(i);
            if (k.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE && local.equals(localNameOf(k))) {
                return k;
            }
        }
        return null;
    }


    /** 取一个 CTP 的纯文本。 */
    private static String ctpTextOf(CTP ctp) {
        try {
            StringBuilder sb = new StringBuilder();
            for (CTR r : ctp.getRList()) {
                for (CTText t : r.getTList()) {
                    sb.append(t.getStringValue());
                }
            }
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        String x = s.replaceAll("\\s+", " ").trim();
        return x.length() <= max ? x : x.substring(0, max) + "…";
    }

    /**
     * 提示词里用的短摘要：不压缩空白（表格表头靠 {@code |} 分隔，压空白反而更好读，
     * 但换行必须去掉，否则会把提示词结构冲散）。
     */
    private static String abbrev(String s, int max) {
        if (s == null) return "";
        String x = s.replaceAll("[\\r\\n]+", " ").trim();
        return x.length() <= max ? x : x.substring(0, max) + "…";
    }

    /** 纯格式类批注的强特征词：命中这些说明作者在说排版，不是在说数据 */
    private static final String[] FORMAT_WORDS = {
            "字体", "字号", "加粗", "斜体", "行距", "段前", "段后", "居中", "对齐",
            "五号", "小四", "四号", "三号", "小三", "二号", "小二", "一号", "宋体", "黑体",
            "楷体", "仿宋", "Times New Roman", "Arial"
    };

    /**
     * 「排版对象」词：只说明批注挂在哪类版式元素上，<b>不指向任何具体数据字段</b>。
     *
     * <p>实测 15 号批注是「表格：字体：宋体字号：10号」—— 它同时含「表格」和「字体」。
     * 若把「表格」当业务词（旧实现的做法），这条就会被送进 LLM，LLM 只能瞎猜出
     * {@code pending}，前端把它当「数据获取方式」展示，等于给用户假信息。
     * 所以这些词必须先摘掉，再看还剩下什么。
     */
    private static final String[] LAYOUT_WORDS = {
            "表格", "正文", "标题", "一级标题", "二级标题", "三级标题", "图", "附图",
            "图片", "注", "表头", "表名", "段落", "全文", "首页"
    };

    /** 业务类批注的强特征词：出现任意一个就说明它不是纯格式批注 */
    private static final String[] BIZ_WORDS = {
            "字段", "来源", "来源文档", "来源位置", "取值", "筛选", "处理", "类型",
            "井号", "井名", "深度", "压力", "排量", "砂量", "液量", "管柱", "射孔",
            "桥塞", "封隔器", "工况", "工艺", "计算", "接口", "api", "数值", "公式",
            "库表", "匹配", "提取", "填写", "填充", "生成"
    };

    /**
     * 判断一条批注是不是「纯字体字号」说明。
     *
     * <h3>判据设计</h3>
     *
     * <p>三个条件同时满足才判 format：
     * <ol>
     *   <li>长度很短（≤ 40 字）—— 业务批注通常更长；</li>
     *   <li>命中至少一个格式词；</li>
     *   <li>先摘掉「排版对象」词（表格/正文/标题/图…），<b>剩下的部分不再命中任何业务词</b>。</li>
     * </ol>
     *
     * <p>第 3 条的两步走是关键（第 15 号批注踩的坑）：
     * 「表格：字体：宋体字号：10号」摘掉「表格」后只剩「字体宋体字号10号」，全是排版，
     * 应判 format；而若有批注写「表格来源：地质设计表1」，摘掉「表格」后仍剩「来源」，
     * 会被正确保住送 LLM。既要过滤干净，又不能误杀真实业务要求。
     */
    private static boolean isFormatOnlyAnnotation(String content) {
        if (content == null) return false;
        // 🔴 必须先剥掉程序追加的【输出形态】段再判（2026-11-21 踩的坑）。
        //    appendShapeDirective() 会给锚定在表格/图片上的批注追加约 60~90 字的形态指令，
        //    而「字体：宋体字号：10号」这类 format 批注原文只有 10 余字 —— 不剥就会因为
        //    「长度 > 40」直接返回 false，从 format 降级成送 LLM 判 dataSource，
        //    回到「17 条排版批注白烧 token + LLM 瞎猜 api」的老问题。
        //    形态指令是程序写的、不是作者的业务诉求，判定用户意图时必须看不见它。
        String t = content.replaceAll("【输出形态】[\\s\\S]*$", "")
                .replaceAll("\\s+", "").trim();
        if (t.isEmpty() || t.length() > 40) return false;

        boolean hasFormat = false;
        for (String w : FORMAT_WORDS) {
            if (t.contains(w)) {
                hasFormat = true;
                break;
            }
        }
        if (!hasFormat) return false;

        // 摘掉排版对象词后再判业务词
        String rest = t;
        for (String w : LAYOUT_WORDS) {
            rest = rest.replace(w, "");
        }
        String lower = rest.toLowerCase();
        for (String w : BIZ_WORDS) {
            if (lower.contains(w.toLowerCase())) return false;
        }
        return true;
    }

    /**
     * 从批注自带的 {@code 来源：} / {@code 来源文档：} 字段直接推出数据获取方式。
     *
     * <h3>为什么必须用规则而不是让 LLM 猜</h3>
     *
     * <p>实测 27 条业务批注送 LLM 判 dataSource，有 <b>15 条被误判成 api</b>。被误判的
     * 那批全都长这样：
     * <pre>字段：基本数据表 | 类型：表格 | 来源文档：地质设计 | 处理：整行提取</pre>
     * LLM 看到「处理：整行提取」就理解成「程序自动取 = api」，但作者的意思明明是
     * **「从已归档的地质设计文档里取」= history**。真正的 api 只有 4 条，都明写了
     * 「来源：系统结构化表 / 接口（分段分簇程序） / 库表：COMM_WB_xxx」。
     *
     * <p>结论：<b>这个字段作者已经写清楚在批注里了</b>，读出来就行，让 LLM 二次猜测
     * 只会引入噪声 —— 而且这个值前端会当「状态」展示、还会统计「未配置条数」，
     * 错了就是给用户假信息。
     *
     * <p>优先级（前者优先）：
     * <ol>
     *   <li>{@code 来源：接口} / {@code 来源：系统...} / 含 {@code 库表：} → api</li>
     *   <li>{@code 来源：程序生成} + 有 {@code 公式：} → formula</li>
     *   <li>{@code 来源：人工填写} / 含「用户输入」 → manual</li>
     *   <li>{@code 来源文档：} / 「整段提取」「原图提取」「照抄」 → history</li>
     * </ol>
     *
     * @return 推不出来时返回 null，交由 LLM / 本地规则兜底
     */
    private static String inferDataSourceFromContent(String raw) {
        if (raw == null) return null;
        // 🔴 同样先剥【输出形态】段：形态指令里有「必须输出表格」「原图提取」等词，
        //    留着会被误命中 ④ history 分支（「原图提取」），把 api/manual 批注污染成 history。
        String t = raw.replaceAll("【输出形态】[\\s\\S]*$", "").replaceAll("\\s+", "");
        if (t.isEmpty()) return null;

        // 只有「字段：…」结构的批注才走这条路；口语批注（「为第一段射孔位置」）交给兜底
        boolean structured = t.contains("字段：") || t.contains("字段:") || t.contains("来源文档")
                || t.contains("来源：") || t.contains("来源:");
        if (!structured) return null;

        // ① api：明确说是接口/系统结构化表/库表
        if (t.contains("来源：接口") || t.contains("来源:接口")
                || t.contains("来源：系统") || t.contains("来源:系统")
                || t.contains("接口获取") || t.contains("库表：") || t.contains("库表:")) {
            return "api";
        }
        // ② formula：程序生成且有公式
        if (t.contains("公式：") || t.contains("公式:")) {
            return "formula";
        }
        // ②-b 「来源：程序生成」但没写公式 —— 也是程序算出来的（如「年度」取本年年份）
        if (t.contains("来源：程序生成") || t.contains("来源:程序生成")) {
            return "formula";
        }
        // ③ manual：人工填写 / 用户输入
        if (t.contains("来源：人工") || t.contains("来源:人工")
                || t.contains("人工填写") || t.contains("用户输入")) {
            return "manual";
        }
        // ④ history：来自某份源文档 / 原样提取照抄
        if (t.contains("来源文档") || t.contains("来源位置")
                || t.contains("整段提取") || t.contains("整行提取") || t.contains("原图提取")
                || t.contains("来源文件") || t.contains("原源文件")) {
            return "history";
        }
        return null;
    }

    /**
     * 本地规则分析数据获取方式（降级方案）
     */
    private void analyzeDataSourcesLocally(List<AnnotationInfo> annotations) {
        for (AnnotationInfo ann : annotations) {
            // 🔴 剥【输出形态】段：形态指令含「表格」「确认」「系统」等词，会污染本地词表判定，
            //    使本可降级为 history 的批注被误改成 api / pending。
            String content = ann.getContent() == null ? ""
                    : ann.getContent().replaceAll("【输出形态】[\\s\\S]*$", "").toLowerCase();

            if (content.contains("手动") || content.contains("人工") || content.contains("填写") ||
                content.contains("录入") || content.contains("手动输入")) {
                ann.setDataSource("manual");
            } else if (content.contains("api") || content.contains("接口") || content.contains("系统") ||
                       content.contains("自动获取") || content.contains("查询")) {
                ann.setDataSource("api");
            } else if (content.contains("计算") || content.contains("公式") || content.contains("得出") ||
                       content.contains("除") || content.contains("乘") || content.contains("加") ||
                       content.contains("减") || content.contains("结果")) {
                ann.setDataSource("formula");
            } else if (content.contains("历史") || content.contains("复制") || content.contains("引用") ||
                       content.contains("参照") || content.contains("已有")) {
                ann.setDataSource("history");
            } else if (content.contains("待定") || content.contains("确认") || content.contains("未知") ||
                       content.contains("待确认") || content.contains("?")) {
                ann.setDataSource("pending");
            } else {
                // 默认分析
                if (content.contains("同上") || content.contains("同样") || content.contains("按照")) {
                    ann.setDataSource("history");
                } else if (content.contains("顶深") || content.contains("厚度") || content.contains("位置") ||
                           content.contains("深度")) {
                    ann.setDataSource("api");
                } else {
                    ann.setDataSource("pending");
                }
            }

            log.info("批注 '{}' -> 数据获取方式: {} (本地规则)", ann.getContent().substring(0, Math.min(30, ann.getContent().length())), ann.getDataSource());
        }
    }

    /**
     * 调用大模型分析批注并识别数据获取方式
     */
    private void analyzeDataSourcesWithLLM(List<AnnotationInfo> annotations) {
        try {
            // 构建简洁的提示词
            StringBuilder prompt = new StringBuilder();
            prompt.append("你是一个专业的文档数据识别助手。请分析以下批注内容，判断每条批注的数据获取方式。\n\n");

            prompt.append("数据获取方式选项（请为每条批注选择一个）：\n");
            prompt.append("- manual: 手动输入 - 需要人工填写的数据，如姓名、日期、备注等\n");
            prompt.append("- api: API接口 - 需要从系统接口获取的数据\n");
            prompt.append("- formula: 公式计算 - 根据其他数据计算得出的结果\n");
            prompt.append("- history: 历史数据 - 从历史文档或数据库中引用的数据\n");
            prompt.append("- pending: 待确认 - 暂时无法确定获取方式\n\n");

            prompt.append("请分析以下 ").append(annotations.size()).append(" 条批注：\n");

            for (int i = 0; i < annotations.size(); i++) {
                AnnotationInfo ann = annotations.get(i);
                // 截断过长的批注内容
                String content = ann.getContent();
                if (content.length() > 200) {
                    content = content.substring(0, 200) + "...";
                }
                prompt.append((i + 1)).append(". ").append(content).append("\n");
            }

            // 简化输出要求
            prompt.append("\n直接返回JSON数组格式，不要其他内容：\n");
            prompt.append("[");
            for (int i = 0; i < annotations.size(); i++) {
                prompt.append("{\"index\":").append(i + 1).append(",\"dataSource\":\"");
                // 根据关键词给出猜测
                String content = annotations.get(i).getContent().toLowerCase();
                if (content.contains("手动") || content.contains("人工") || content.contains("填写")) {
                    prompt.append("manual");
                } else if (content.contains("api") || content.contains("接口") || content.contains("系统")) {
                    prompt.append("api");
                } else if (content.contains("计算") || content.contains("公式")) {
                    prompt.append("formula");
                } else if (content.contains("历史") || content.contains("复制")) {
                    prompt.append("history");
                } else {
                    prompt.append("pending");
                }
                prompt.append("\"}");
                if (i < annotations.size() - 1) prompt.append(",");
            }
            prompt.append("]");

            log.info("发送分析请求到 LLM，共 {} 条批注", annotations.size());

            String response = llmService.generate(prompt.toString());

            if (response != null && !response.isEmpty()) {
                log.info("LLM 响应: {}", response.length() > 300 ? response.substring(0, 300) + "..." : response);
                // 解析 JSON 响应
                parseAndApplyDataSources(annotations, response);
            } else {
                log.warn("LLM 返回空响应，使用本地规则分析");
                analyzeDataSourcesLocally(annotations);
            }

        } catch (Exception e) {
            log.warn("LLM 分析失败: {}，使用本地规则分析", e.getMessage());
            analyzeDataSourcesLocally(annotations);
        }
    }

    /**
     * 解析 LLM 响应并应用到批注
     */
    private void parseAndApplyDataSources(List<AnnotationInfo> annotations, String response) {
        try {
            log.info("开始解析 LLM 响应，长度: {}", response.length());

            ObjectMapper mapper = new ObjectMapper();
            JsonNode resultsNode = null;

            // 尝试解析为 JSON 数组
            try {
                JsonNode rootNode = mapper.readTree(response);
                if (rootNode.isArray()) {
                    resultsNode = rootNode;
                    log.info("响应是 JSON 数组格式");
                } else if (rootNode.has("results") && rootNode.get("results").isArray()) {
                    resultsNode = rootNode.get("results");
                    log.info("使用 results 字段");
                }
            } catch (Exception e) {
                // 响应可能不是纯 JSON，尝试提取 JSON 片段
                log.info("响应不是纯 JSON，尝试提取 JSON 片段");
                String jsonStr = extractJsonFromText(response);
                if (jsonStr != null) {
                    try {
                        JsonNode node = mapper.readTree(jsonStr);
                        if (node.isArray()) {
                            resultsNode = node;
                            log.info("成功提取 JSON 数组");
                        } else if (node.has("results") && node.get("results").isArray()) {
                            resultsNode = node.get("results");
                            log.info("从提取的 JSON 中获取 results");
                        }
                    } catch (Exception ex) {
                        log.warn("提取的 JSON 解析失败: {}", ex.getMessage());
                    }
                }
            }

            if (resultsNode == null || !resultsNode.isArray()) {
                log.warn("未找到有效的 JSON 数组，使用本地规则分析");
                analyzeDataSourcesLocally(annotations);
                return;
            }

            // 解析结果数组
            int matched = 0;
            Set<String> validDataSources = Set.of("manual", "api", "formula", "history", "pending");

            for (JsonNode item : resultsNode) {
                int index = -1;
                String dataSource = "pending";

                if (item.has("index")) {
                    index = item.get("index").asInt();
                } else if (item.has("no") || item.has("number")) {
                    // 兼容其他可能的字段名
                    index = item.has("no") ? item.get("no").asInt() : item.get("number").asInt();
                }

                if (item.has("dataSource")) {
                    dataSource = item.get("dataSource").asText();
                } else if (item.has("type") || item.has("mode") || item.has("source")) {
                    // 兼容其他可能的字段名
                    JsonNode sourceNode = item.has("type") ? item.get("type") :
                                         item.has("mode") ? item.get("mode") : item.get("source");
                    dataSource = sourceNode.asText();
                }

                // 验证数据来源有效性
                if (!validDataSources.contains(dataSource)) {
                    dataSource = "pending";
                }

                // 应用到批注 (index 从 1 开始)
                if (index > 0 && index <= annotations.size()) {
                    annotations.get(index - 1).setDataSource(dataSource);
                    log.info("批注 {} 设置数据来源: {}", index, dataSource);
                    matched++;
                }
            }

            log.info("成功解析并应用 {} 条数据获取方式（总共 {} 条批注）", matched, annotations.size());

            // 如果没有匹配到任何结果，使用本地分析
            if (matched == 0) {
                log.warn("未能解析到有效结果，使用本地规则分析");
                analyzeDataSourcesLocally(annotations);
            }

        } catch (Exception e) {
            log.error("解析 LLM 响应失败: {}", e.getMessage(), e);
            analyzeDataSourcesLocally(annotations);
        }
    }

    /**
     * 从文本中提取 JSON 对象
     */
    private String extractJsonFromText(String text) {
        if (text == null) return null;

        // 尝试找到 JSON 数组的开始和结束
        int start = text.indexOf("[{");
        int end = text.lastIndexOf("}]");

        if (start >= 0 && end > start) {
            return text.substring(start, end + 2);
        }

        // 尝试找到 JSON 对象的开始和结束
        start = text.indexOf("{");
        end = text.lastIndexOf("}");

        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }

        return null;
    }

    /**
     * 设置默认数据获取方式
     */
    private void setDefaultDataSources(List<AnnotationInfo> annotations) {
        for (AnnotationInfo ann : annotations) {
            ann.setDataSource("pending");
        }
        log.info("已为 {} 条批注设置默认数据获取方式: pending", annotations.size());
    }

    /**
     * 读取Word文档结构（章节标题）
     *
     * <p><b>为什么要跳过「目录区」（2026-11-17 用真实 40+ 章模板实测暴露）</b>：
     * 压裂工程设计的目录页本身就是「一、基本数据 / 1、基本数据 / (1)分段射孔方案…」
     * 这种写法，而 {@link #getHeadingLevel} 的编号前缀判定只看「是不是以编号开头」，
     * 于是 <b>目录条目 100% 被当成真章节</b>。
     *
     * <p>实测一份 116 节点的模板，前 40 个节点全是目录副本 —— 生成时会按目录条目
     * 重复生成一遍全部章节（正文翻倍、目录被「写」成正文段落），而真正的
     * 一级章「一、基本数据」第二次出现时，章节定位逻辑还会命中目录那份。
     *
     * <p><b>真实 Word 目录的机制（实测细节，决定了唯一正确的判据）</b>：
     * 目录条目和正文标题在<b>文本层面完全一样</b> —— 不带页码、不带制表符、
     * 连 {@code _Toc} 超链接都没有（很多单位是手打目录）。
     * 唯一可靠的分界是 <b>{@code fldChar} 域区间</b>：
     * <pre>
     *   [36] 一、基本数据   &lt;w:fldChar w:fldCharType="begin"/&gt; + &lt;w:instrText&gt;TOC 域指令&lt;/w:instrText&gt;
     *   [37] 1、基本数据    (目录条目)
     *   ...
     *   [70] 十一、压裂液检测指标
     *   [71] （一）地质设计施工要求  &lt;w:fldChar w:fldCharType="end"/&gt;
     *   [73] 一、基本数据   ← 这才是正文标题
     * </pre>
     * 所以这里维护一个 {@code fldChar begin/end} 的<b>嵌套深度计数器</b>，
     * 深度 &gt; 0 且当前域是 TOC 域时，所有段落都算目录条目。
     */
    public List<Section> readDocumentStructure(MultipartFile file) throws Exception {
        List<Section> sections = new ArrayList<>();
        Section currentSection = null;
        StringBuilder currentContent = new StringBuilder();
        // 目录区状态：由 fldChar 域深度驱动，而不是靠文本长相猜
        boolean[] toc = {false};   // 当前是否处于 TOC 域内
        // 🔴 段落流计数器：必须与批注那边 collectCommentAnchors 的 paraIdx <b>同一坐标系</b>
        //    （只数 XWPFParagraph，不数表格），否则 sectionTitle 定位出来的段号对不上。
        int[] paraIdx = {0};

        try (InputStream is = file.getInputStream();
             XWPFDocument document = new XWPFDocument(is)) {

            for (IBodyElement element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph) {
                    XWPFParagraph paragraph = (XWPFParagraph) element;
                    String text = paragraph.getText().trim();
                    int thisParaNo = paraIdx[0]++;

                    // ---- 目录域状态推进（必须在空段落判断之前，域标记常挂在空段上）----
                    TocState st = advanceTocState(paragraph, toc[0]);
                    toc[0] = st.inside;
                    if (st.turnedOn || st.turnedOff || st.inside) {
                        // 处于 TOC 域内的段落一律不算章节、也不进正文
                        // （turnedOff 那一行是域的 end 标记段，本身也是目录条目文字）
                        continue;
                    }

                    if (text.isEmpty()) {
                        // 收集正文内容
                        if (currentSection != null && currentContent.length() > 0) {
                            currentContent.append(text).append("\n");
                        }
                        continue;
                    }

                    // 兼容「手打目录」：没有 TOC 域，但段落本身写成目录样式
                    if (isTocMarker(paragraph, text) || isTocEntryLine(paragraph, text)) {
                        continue;
                    }

                    // 检查是否为标题
                    int headingLevel = getHeadingLevel(paragraph);

                    if (headingLevel > 0) {
                        // 保存上一个章节的内容
                        if (currentSection != null) {
                            currentSection.setContent(currentContent.toString().trim());
                        }

                        // 创建新章节
                        currentSection = new Section();
                        currentSection.setLevel(headingLevel);
                        currentSection.setTitle(text);
                        // 记录段号，供「批注 → 子章节」精确归属（见 Section#paragraphIndex）
                        currentSection.setParagraphIndex(thisParaNo);
                        // 派生稳定 id：nodeId 供章节树与流式事件对齐，index 为扁平顺序号
                        currentSection.setIndex(sections.size());
                        currentSection.setNodeId("s" + sections.size());
                        currentContent = new StringBuilder();

                        sections.add(currentSection);
                    } else {
                        // 普通段落，收集到当前章节
                        if (currentSection != null) {
                            currentContent.append(text).append("\n\n");
                        }
                    }
                }
            }

            // 保存最后一个章节的内容
            if (currentSection != null) {
                currentSection.setContent(currentContent.toString().trim());
            }

            log.info("从文档 {} 读取到 {} 个章节", file.getOriginalFilename(), sections.size());
        }

        // 发布给同线程的后续步骤（pickAnnotationsFor → topSectionOf 要用它做父章节回溯）。
        // 放这里而不是各调用点，是为了让 /generate 与 /generate/stream 两条链路都自动生效。
        lastFlatSections.set(sections);
        bindTopSections(sections);
        return sections;
    }

    /**
     * 给每个章节打上「所属一级章节」标记（一次性、O(n)）。
     *
     * <p>为什么不等到用到时再算：SSE 把章节分发到不同线程后，已拿不到扁平列表；
     * 而 {@code Section} 对象本身会跟着任务一起过去。所以必须在解析结束、
     * 还在主线程时就固化下来。
     */
    private void bindTopSections(List<Section> sections) {
        if (sections == null || sections.isEmpty()) return;
        String cur = "";
        for (Section s : sections) {
            if (s == null) continue;
            String own = canonicalSectionTitle(s.getTitle());
            if (!own.isEmpty()) cur = own;
            s.setTopSection(cur.isEmpty() ? s.getTitle() : cur);
        }
        // 顺带把「下一节的段号」填上，构成每节的段落区间 [paragraphIndex, nextSectionIndex)。
        // 扁平列表本身就是文档流顺序，所以「列表里的下一个"有段号的章节"」就是下一节。
        for (int i = 0; i < sections.size(); i++) {
            Section s = sections.get(i);
            if (s == null) continue;
            int next = -1;
            for (int j = i + 1; j < sections.size(); j++) {
                Section n = sections.get(j);
                if (n != null && n.getParagraphIndex() >= 0) {
                    next = n.getParagraphIndex();
                    break;
                }
            }
            s.setNextSectionIndex(next);
        }
    }

    /**
     * 获取标题级别。
     *
     * <p>2026-10-16 修复：源文档（如地质设计）的章节标题常常既没有 pStyle、
     * 也没有粗体、也没有 outlineLvl —— 只是普通段落。旧实现只看 pStyle 与粗体，
     * 于是整篇几乎一个标题都识别不出来，导致导出时所有内容都落进「前言块」、
     * 被整段塞到第一章下，其余章节全部空占位。
     *
     * <p>现在按「样式 → 大纲级别 → 编号前缀 → 短文本+粗体」四级降级判断。
     * 图题 / 表题（图1… / 表2…）一律不算标题。
     */
    private int getHeadingLevel(XWPFParagraph paragraph) {
        String style = paragraph.getStyle();
        String text = paragraph.getText() == null ? "" : paragraph.getText().trim();

        // 明显是图题 / 表题：绝不能当章节标题
        boolean isFigureCaption =
                text.matches("^(附\\s*图|附\\s*表|图|表)\\s*[0-9０-９一二三四五六七八九十]\\s*.*");

        // 1) 标准标题样式
        //
        // 🔴 只认「HeadingN / 标题N」，**绝不认纯数字 styleId**（2026-11-21 实测）。
        //    旧代码里有 `style.equals("2") → return 2` 这种写法，本意是兼容
        //    「显示名为 2 的标题样式」，但 Word 内部 styleId 本来就是数字自增的，
        //    TPL/地质设计模板里「列表段落」这类正文样式的 styleId 恰好就是 "2"：
        //        [91] pStyle="2"  ①每段施工结束后提供测压降阶段数据（秒级）
        //        [92] pStyle="2"  ②小型压裂测试后提供施工数据（秒级）
        //    这两行纯正文被当成 L2 章节标题切开，后果连锁：
        //      · 多出 2 个假章节，占掉 generated 的两个位置 → 真章节被挤掉；
        //      · 它们作为「标题」不进 bodies/residues → 永远不参与替换，
        //        模板原文原样留在成品里（实测 19 段残留里有 8 段是这一条引起的）。
        //    标题样式的可靠写法只有 HeadingN / 标题N / heading N 三种。
        if (style != null && !style.isEmpty()) {
            String s = style.trim();
            String compact = s.replaceAll("\\s+", "").toLowerCase();
            // 去掉中文「heading」写法差异：heading1 / Heading 1 / heading-1
            compact = compact.replace("-", "").replace("_", "");
            if (compact.equals("heading1")) return 1;
            if (compact.equals("heading2")) return 2;
            if (compact.equals("heading3")) return 3;
            if (compact.equals("heading4")) return 4;
            if (compact.matches("^标题[1１]$")) return 1;
            if (compact.matches("^标题[2２]$")) return 2;
            if (compact.matches("^标题[3３]$")) return 3;
            if (compact.matches("^标题[4４]$")) return 4;
        }

        // 🔴 2) 封面区必须在「大纲级别」之前判掉（2026-11-21 实测定位的真凶）
        //
        //    此前 isCoverOrValueLine 排在大纲级别**之后**，于是挂 outlineLvl 的封面段
        //    在第 2 步就被 `return olvl + 1` 认成了 L1 章节标题，根本走不到封面判据。
        //    实测模板 TPL2026102409579083 / an137.docx 的封面就是这种情况：
        //      [ 7] 沁水盆地南部沁南西区块        outlineLvl=0  sz=48（小二号）
        //      [ 8] 安13-7井组压裂地质设计        outlineLvl=0  sz=48
        //      [29] 中国石油天然气股份有限公司    outlineLvl=0  sz=32（三号）
        //      [30] 华北油田分公司勘探开发研究院  outlineLvl=0  sz=32
        //      [31] 二零二六年九月二十九日        sz=32（无 outlineLvl）
        //      [34] 基本数据                      sz=24（小三）← 这才是第一个真章节
        //    5 段封面占了 headingPos 前 5 位 → bodies / residues 与 LLM 章节列表
        //    **整体错位 5 格**：残留清理扫的全是封面章，真实章节的模板原文一个都没被清，
        //    日志表现就是「模板残留正文清理：共清空 0 个」，产物里 19 段上一口井的数据原样留着。
        if (isFigureCaption || text.isEmpty()) return 0;
        if (isCoverOrValueLine(text)) return 0;
        if (looksLikeCoverByFormat(paragraph, text)) return 0;

        // 🔴 3-pre) 「先排除正文，再相信大纲级别」（2026-11-22 实测，顺序不能反）
        //
        //    这一条必须排在 outlineLvl 判断<b>之前</b>。实测源文档 an137/长平39-4 里，
        //    正文句子也挂着 outlineLvl：
        //        [435] 效果预测：                      outlvl=1  ← 半截标题
        //        [448] （2）分段射孔方案                outlvl=2  ← 真标题
        //        [680] 计算煤岩破碎指数                 outlvl=2  ← 真标题（无编号）
        //        [874] 3、注入方式：光套管注入。          outlvl=1  ← 正文句子！
        //    旧顺序下 [874] 靠 outlvl=1 直接 return 1，绕过了下面所有正文过滤规则，
        //    于是被切成独立章节：模型围着这一句话编一段，白烧一次 8192 的预算，
        //    还把「三、压裂工程设计方案」的真实子结构打散。
        //    判据复用 isLikelyBodyListItem（它本来就是「标题 vs 正文项」的权威判据），
        //    但一级章号「一、」「第3章」不适用 —— 那类标题自带顿号/长文本。
        if (isLikelyBodyListItem(text)) return 0;

        // 3) 大纲级别（Word 常见做法：正文样式 + outlineLvl）
        Integer olvl = readOutlineLevel(paragraph);
        if (olvl != null && olvl >= 0 && olvl <= 3 && !isFigureCaption) {
            return olvl + 1;
        }

        // 4) 编号前缀（章节标题的强特征）
        if (text.matches("^[一二三四五六七八九十百]+\\s*、.*")) return 1;              // 一、基础数据
        if (text.matches("^第\\s*[0-9一二三四五六七八九十]+\\s*[章节].*")) return 1;      // 第3章
        // 🔴 「1、xxx」「（1）xxx」这两类**不能只看编号**（2026-11-17 实测修正）：
        // 压裂设计模板里的正文列表项普遍也这么写，例如
        //   「（1）加入KCl过程中进行搅拌循环，保证KCl充分溶解，配液完成后罐内无沉淀。」
        //   「8、正式压裂结束后停泵测压降30min并提供测压降阶段数据（秒级）。」
        // 旧判据只要「编号开头 + 长度 ≤40」就判标题，于是正文项被当成章节，
        // 后果是正文被切片重复生成（实测 74 章里约 30 章是这种假标题，
        // 产物段落数从 3237 涨到 6258）。
        // 真实标题的特征：短、不带句末标点、不带逗号、一般不超过 20 字。
        // （isLikelyBodyListItem 已在 3-pre 统一判过，这里无需重复。）
        if (text.matches("^[0-9]+\\s*[、.．]\\s*\\S.*") && text.length() <= 40) return 2; // 1、基本数据
        if (text.matches("^[（(]\\s*[0-9０-９一二三四五六七八九十]+\\s*[)）]\\s*\\S.*")
                && text.length() <= 40) return 3;                                     // （1）分段射孔方案
        if (text.matches("^[0-9]+\\s*[)）]\\s*\\S.*") && text.length() <= 40) return 3;   // 1）历史措施：

        // 5) 兜底：短文本 + 粗体 → 二级无编号标题（如「基本数据」「套管数据」）
        if (text.length() <= 20 && !text.endsWith("。") && !text.endsWith("：")
                && !text.contains("，") && !paragraph.getRuns().isEmpty()) {
            XWPFRun run = paragraph.getRuns().get(0);
            if (run.getCTR().getRPr() != null && run.getCTR().getRPr().sizeOfBArray() > 0) {
                return 2;
            }
        }
        return 0;
    }

    /**
     * 判断「带编号的一段话」到底是标题，还是正文里的列表项。
     *
     * <p>这是本系统最容易搞错的一处判据。压裂设计模板里，正文列表项和章节标题
     * 用的是<b>同一套编号写法</b>：
     * <pre>
     *   真标题：1、压裂层段        （1）分段射孔方案        2、施工管柱
     *   正文项：8、正式压裂结束后停泵测压降30min并提供测压降阶段数据（秒级）。
     *          （1）加入KCl过程中进行搅拌循环，保证KCl充分溶解，配液完成后罐内无沉淀。
     *          （2）各段压裂施工泵注程序见设计中「各级施工主压裂泵注程序设计」。
     * </pre>
     * 只看编号必然误判。可靠差别在「像不像一句话」：
     * <ul>
     *   <li>标题：短（不超过 20 字）、不带句末标点、不带逗号顿号、不带括号补充说明；</li>
     *   <li>正文项：常以句号收尾、含逗号、含括号注释、含数字单位或超长。</li>
     * </ul>
     * 误判的代价很重 —— 正文项被当成章节后，它后面的正文会被划进这一「章」，
     * 再被 LLM 重写一遍，于是整本文档内容重复、篇幅翻倍。
     */
    private boolean isLikelyBodyListItem(String text) {
        String t = text.trim();
        // ⚠️ 一级章号「一、」「十、」不适用本规则：
        //    「十、设计执行的标准、规定和规程」里的顿号属于标题内部的枚举，
        //    而「一、」本身就是章号，不能拿顿号当「是句子」的证据。
        boolean isLevel1 = t.matches("^[一二三四五六七八九十百]+\\s*、.*")
                || t.matches("^第\\s*[0-9一二三四五六七八九十]+\\s*[章节].*");
        if (isLevel1) return false;

        // 🔴 3-pre 加固（2026-11-22）：本方法现在被用在 outlineLvl 判据<b>之前</b>，
        //    误判的代价从「多切一章」升级为「整个真章节消失」，所以必须先把
        //    「典型真标题」放行，再谈正文特征。
        //
        //    典型真标题 = 编号 + 短语 + 可选冒号收尾，且<b>不带句号</b>：
        //        1、压裂层段        2、施工管柱（由下至上）：      （2）分段射孔方案
        //    实测源文档里这些真标题的 outlvl=2，而伪标题如
        //        「3、注入方式：光套管注入。」  ← 带句号、是完整句子
        //    带句号 = 一句话说完了 = 正文项。这是最可靠的单条差别。
        boolean numbered = t.matches("^[0-9]+\\s*[、.．]\\s*\\S.*")
                || t.matches("^[（(]\\s*[0-9０-９一二三四五六七八九十]+\\s*[)）]\\s*\\S.*")
                || t.matches("^[0-9]+\\s*[)）]\\s*\\S.*");
        if (numbered && !t.endsWith("。") && !t.endsWith("；") && !t.contains("，") && t.length() <= 25) {
            return false;   // 短、带编号、无逗号、不以句号/分号收尾 → 真标题
        }

        if (t.length() > 20) return true;                       // 标题一般很短
        if (t.endsWith("。") || t.endsWith("；") || t.endsWith("：")) return true;
        if (t.contains("，") || t.contains("；")) return true;   // 含逗号 → 是句子
        if (t.contains("、") && t.length() > 12) return true;    // 长且含顿号 → 是枚举句
        // 编号之后内部又出现括号补充说明（标题极少这么写）
        if (t.matches(".*[（(][^)）]{1,20}[)）]\\s*$")) return true;
        return false;
    }

    /**
     * 排除「封面行」与「单值行」——它们长得像标题，实际不是。
     *
     * <p>用真实模板（79 节点版）实测暴露的两类噪音：
     * <pre>
     *   [s0] 2026年压裂工程设计      ← 封面大标题
     *   [s1] 郑58-5B-3平1井压裂工程设计  ← 封面副标题（含井名）
     *   [s2] 油气工艺研究院            ← 封面单位
     *   [s3] 2026年11月15日           ← 封面日期
     *   [s10] 无                     ← 表格里的「无」，被短文本+粗体兜底命中
     * </pre>
     * 这几行都没有编号前缀，是靠「短文本 + 粗体」兜底被判成 L2 的。
     * 它们既不是章节，也不该进正文替换范围，直接排除。
     */
    private boolean isCoverOrValueLine(String text) {
        String t = text.trim();
        if (t.length() <= 2) return true;                       // 无 / 有 / / / -
        // 纯日期：2026年11月15日、2026-11-15、2026/11/15
        if (t.matches("^\\d{4}\\s*[年./-]\\s*\\d{1,2}\\s*[月./-]\\s*\\d{1,2}\\s*日?$")) return true;
        // 🔴 中文数字日期：「二零二六年九月二十九日」「二〇二六年九月二日」
        //    压裂设计封面的日期普遍写成中文数字，旧正则只认阿拉伯数字 → 漏判。
        if (t.matches("^[一二三四五六七八九十〇零]{2,4}\\s*年\\s*"
                + "[一二三四五六七八九十〇零]{1,2}\\s*月\\s*"
                + "[一二三四五六七八九十〇零]{1,3}\\s*日$")) {
            return true;
        }
        // 纯年份区间或年份：2026年、2026
        if (t.matches("^\\d{4}\\s*年?$")) return true;
        // 「2026年压裂工程设计」这类封面大标题：年份打头 + 设计/方案/报告
        if (t.matches("^\\d{4}\\s*年.*(设计|方案|报告)$")) return true;
        // 封面副标题 / 文档名：
        //   「郑58-5B-3平1井压裂工程设计」「安13-7井组压裂地质设计」
        //   「水力压裂分段改造工程设计书」（不含井号，但同样是封面）
        // 🔴 旧正则 `[\u4e00-\u9fa5A-Za-z0-9\-]{1,20}井` 要求「井」前只有井号，
        //    「安13-7井组压裂地质设计」里「井」后面还跟着「组压裂」→ 漏判。
        // 🔴 但**绝不能**只写「以设计/方案/报告结尾」——第一版这么写立刻误伤了
        //    真章节「（2）分段射孔方案」（编号前缀 + 结尾「方案」）。
        //    所以必须显式排除编号前缀开头（「N、」「（N）」「N）」「一、」「第N章」）。
        if (t.length() <= 25
                && !t.matches("^[（(]?\\s*[0-9一二三四五六七八九十]+\\s*[、.．)）].*")
                && !t.matches("^第\\s*[0-9一二三四五六七八九十]+\\s*[章节].*")
                && t.matches("^[\\u4e00-\\u9fa5A-Za-z0-9\\-（）()、 ]*(设计|方案|报告)(书)?$")) {
            return true;
        }
        // 单位名：研究院 / 公司 / 采油厂 / 油田 / 分公司 / 大队 / 项目部 / 学院 / 中心
        if (t.matches("^[\\u4e00-\\u9fa5A-Za-z0-9]{2,20}(研究院|公司|采油厂|油田|分公司|大队|项目部|学院|中心)$")) {
            return true;
        }
        // 🔴 「中国石油天然气股份有限公司」共 13 字，但旧正则的 `{2,20}` 只有「股份有限公司」
        //    前的部分算进去，且字符集不含「股」以外都含……真正原因是「公司」前是
        //    「中国石油天然气股份」9 个字，正则要求 `(公司)$` 匹配最后两字，
        //    而整串以「有限公司」结尾，`(公司)$` 能命中但前缀含「有限」→ 依然通过。
        //    这里补一条独立判据，同时覆盖「XX分公司勘探开发研究院」这种双后缀。
        if (t.matches("^(中国|华北|大庆|长庆|西南|新疆|吉林|辽河|大港|青海|吐哈|冀东|玉门|江苏|浙江|江汉|中原|河南|胜利|塔里木|延长).*(公司|油田|研究院|分公司)([\\u4e00-\\u9fa5]{2,10})?$")) {
            return true;
        }
        // 区块名：「沁水盆地南部沁南西区块」「沁水盆地沁南区块安泽斜坡带安14单斜」
        if (t.matches("^[\\u4e00-\\u9fa5A-Za-z0-9\\-]{2,20}(区块|井区|构造带|斜坡带|背斜|向斜)$")) {
            return true;
        }
        // 🔴 2026-11-22（第四轮收尾）：模板自带的「排版格式说明」文字。
        //    实测产物 P0009 残留一行：「封面行距1.5，字体都加粗，居中」——
        //    这是模板作者写给自己看的格式备注，被当成封面正文留在产物里。
        //    上面所有判据都漏掉它：含逗号（不是纯名称）、长度 18（>2）、
        //    不以设计/方案/报告结尾、不以区块结尾。
        //    ⚠️ 判据要窄：必须同时含「格式类词汇」+ 不含句号（否则可能是正文句子）。
        //       「行距」「字号」「字体」「加粗」这些词在真正的工程正文里几乎不出现。
        if (t.length() <= 40 && !t.contains("。") && !t.contains("；")) {
            if (t.matches(".*(行距|字号|字体|加粗|居中对齐|首行缩进).*")) return true;
        }
        return false;
    }

    /**
     * 按「版式特征」识别封面行 —— 与文字内容无关的第二道保险。
     *
     * <p><b>为什么还需要这一道</b>：文字判据永远补不全（每家单位换个写法就漏）。
     * 但封面在版式上有极稳定的共性：<b>居中 + 加粗 + 字号不小于正文章节标题</b>。
     * 实测两份真实模板：
     * <pre>
     *   an137.docx                     TPL2026102409579083.docx
     *   封面  7: sz=48 居中 加粗        封面  4: sz=48 居中 加粗
     *   封面  8: sz=48 居中 加粗        封面 19: sz=30 居中 加粗
     *   封面 29: sz=32 居中 加粗        封面 20: sz=30 居中 加粗
     *   封面 30: sz=32 居中 加粗        封面 23: sz=36 居中 加粗
     *   首个真章节: sz=24（左对齐）      首个真章节: sz=24（左对齐）
     * </pre>
     *
     * <p><b>为什么不能只看字号</b>：大模板封面有 sz=30，只比章节标题的 24 大 6 个半磅，
     * 靠字号阈值区分（≥32）会漏判；降到 ≥28 又会把用 28 号的表题卷进来。
     * 真正的判别性特征是<b>居中对齐</b> —— 章节标题与正文列表项在压裂设计模板里
     * 一律左对齐或首行缩进，绝无居中；而封面几乎一定居中。
     *
     * <p>所以判据是「居中 AND 加粗 AND sz≥24」，其中 sz≥24 只用于排除
     * 正文里偶尔居中的小字（如公式、注解）。不居中的（如大模板 [23] 那行）
     * 由 sz≥36 兜住。
     */
    private boolean looksLikeCoverByFormat(XWPFParagraph paragraph, String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return false;
        // 短句才可能是封面；长正文即使居中也不是
        if (t.length() > 40) return false;
        if (t.endsWith("。") || t.endsWith("；")) return false;

        Integer sz = readFontSizeHalfPoints(paragraph);
        if (sz == null || sz < 24) return false;           // sz 是半磅值：24 = 12pt = 小四
        if (!isBoldParagraph(paragraph)) return false;

        boolean centered = "center".equalsIgnoreCase(readJustification(paragraph));
        // 居中 + 加粗 + 字号不小于正文 → 封面
        if (centered) return true;
        // 不居中但字号 ≥ 36（小三号以上）→ 同样是封面大标题
        return sz >= 36;
    }

    /** 读段落字号（半磅值，w:sz 的 val）。段落级 rPr 优先，其次首个 run。 */
    private Integer readFontSizeHalfPoints(XWPFParagraph paragraph) {
        try {
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP ctp = paragraph.getCTP();
            if (ctp == null) return null;
            // ① 段落默认字号
            if (ctp.getPPr() != null && ctp.getPPr().getRPr() != null
                    && ctp.getPPr().getRPr().sizeOfSzArray() > 0) {
                Object size = ctp.getPPr().getRPr().getSzArray(0).getVal();
                if (size instanceof Number number) return number.intValue();
            }
            // ② 首个 run 的字号
            if (!paragraph.getRuns().isEmpty()) {
                XWPFRun r = paragraph.getRuns().get(0);
                if (r != null && r.getCTR().getRPr() != null && r.getCTR().getRPr().sizeOfSzArray() > 0) {
                    Object size = r.getCTR().getRPr().getSzArray(0).getVal();
                    if (size instanceof Number number) return number.intValue();
                }
            }
            return null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 段落是否加粗（段落级 rPr 或首个 run 的 rPr）。 */
    private boolean isBoldParagraph(XWPFParagraph paragraph) {
        try {
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP ctp = paragraph.getCTP();
            if (ctp == null) return false;
            if (ctp.getPPr() != null && ctp.getPPr().getRPr() != null
                    && ctp.getPPr().getRPr().sizeOfBArray() > 0) {
                return true;
            }
            if (paragraph.getRuns().isEmpty()) return false;
            XWPFRun r = paragraph.getRuns().get(0);
            return r != null && r.getCTR().getRPr() != null && r.getCTR().getRPr().sizeOfBArray() > 0;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 读段落对齐方式（w:jc），返回 center / left / right / both，None 时 null。 */
    private String readJustification(XWPFParagraph paragraph) {
        try {
            // POI 3.17：getAlignment() 返回 ParagraphAlignment 枚举，没有 getValue()
            org.apache.poi.xwpf.usermodel.ParagraphAlignment al = paragraph.getAlignment();
            return al == null ? null : al.toString().toLowerCase();
        } catch (Throwable e) {
            return null;
        }
    }

    /** 读段落的 w:outlineLvl（无则 null）。 */
    private Integer readOutlineLevel(XWPFParagraph paragraph) {
        try {
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr pPr =
                    paragraph.getCTP().getPPr();
            if (pPr == null || !pPr.isSetOutlineLvl()) return null;
            return pPr.getOutlineLvl().getVal().intValue();
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 是否为「目录」这一行的标志。
     *
     * <p>两种形态：① 纯文本「目录 / 目 录 / CONTENTS」；② 段落里出现了
     * {@code <w:instrText>} 元素，内容是 TOC 域指令（形如 {@code TOC + 若干开关}）。
     *
     * <p>⚠️ 第 ② 种必须**只认 instrText 元素**，不能在整段 XML 里搜 "TOC"：
     * 实测目录第一条「一、基本数据」的段落里就挂着 TOC 域指令，段内还有正文文字，
     * 早先版本把整段 XML 一把梭 {@code contains("TOC ")}，结果把「一、基本数据」
     * 这条正文标题也判成了目录标志（探针实测误判 1 条）。
     */
    private boolean isTocMarker(XWPFParagraph paragraph, String text) {
        String flat = text.replaceAll("\\s+", "").toUpperCase();
        if ("目录".equals(flat) || "CONTENTS".equals(flat) || "TABLEOFCONTENTS".equals(flat)) {
            return true;
        }
        // 只匹配 instrText 的**内容**，不匹配周边 XML
        String xml = ctpXml(paragraph);
        if (xml == null) return false;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<w:instrText[^>]*>([^<]*)</w:instrText>")
                .matcher(xml);
        while (m.find()) {
            String instr = m.group(1) == null ? "" : m.group(1).trim().toUpperCase();
            if (instr.startsWith("TOC")) return true;
        }
        return false;
    }

    /**
     * 判断一段文字是否是「目录条目」而不是真章节标题。
     *
     * <p>难点：目录条目和真标题<b>长得一模一样</b>（都是「一、基本数据」「1、套管数据」），
     * 文本层面根本无法区分 —— 实测真实模板里目录条目既不带页码、也不带制表符、
     * 甚至连 {@code _Toc} 超链接都没有（纯手打目录）。
     *
     * <p>所以真正的判据只有两条：
     * <ol>
     *   <li><b>落在 TOC 域区间内</b>（由 {@link #readDocumentStructure} 的
     *       {@code fldChar begin/end} 状态机负责，本方法只兜文本特征）</li>
     *   <li>挂了 TOC 样式 / 带制表符页码 / 有点引导符（自动生成目录的场景）</li>
     * </ol>
     */
    private boolean isTocEntryLine(XWPFParagraph paragraph, String text) {
        // ① TOC 样式
        String style = paragraph.getStyle();
        if (style != null) {
            String s = style.toLowerCase();
            if (s.startsWith("toc") || s.equals("toc1") || s.equals("toc2")
                    || style.contains("目录")) {
                return true;
            }
        }
        // ② 制表符（自动目录几乎必用 tab 对齐页码）
        if (text.indexOf('\t') >= 0) return true;
        // ③ 点引导符（第一章 基本数据……1）
        if (text.matches(".*[.·…]{3,}\\s*\\d*$")) return true;
        return false;
    }

    /** 取段落的 CTP XML 文本，失败返 null。 */
    private String ctpXml(XWPFParagraph paragraph) {
        try {
            return paragraph.getCTP() == null ? null : paragraph.getCTP().xmlText();
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 目录域状态推进结果。
     *
     * <p>{@code turnedOn} = 本段开启了 TOC 域；{@code turnedOff} = 本段关闭了 TOC 域；
     * 三者任一都可能对应「这段文字属于目录」，调用方按需跳过。
     */
    private static class TocState {
        boolean inside;
        boolean turnedOn;
        boolean turnedOff;
    }

    /**
     * 根据段落的 {@code w:fldChar} / {@code w:instrText} 推进「是否在目录域内」。
     *
     * <p>Word 的域是 begin → (instrText) → separate → 域结果 → end 的序列，
     * 一个段落里可能同时出现多个标记（甚至 begin 和 end 同在一段）。
     * 这里按出现顺序逐个处理，只在「本域是 TOC 域」时才真正进入目录态。
     *
     * <p>为什么必须用状态机而不是「看到 TOC 就当目录」：
     * 实测目录第一段「一、基本数据」自己就挂着 {@code <w:instrText>} 的 TOC 域指令，
     * 只看「有没有 TOC」会把正文标题也吞掉。
     */
    private TocState advanceTocState(XWPFParagraph paragraph, boolean alreadyInside) {
        TocState st = new TocState();
        st.inside = alreadyInside;
        String xml = ctpXml(paragraph);
        if (xml == null) return st;

        // 一次性扫出所有 fldChar / instrText 标记，按出现顺序处理
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<w:fldChar[^>]*w:fldCharType=\"(begin|end|separate)\"[^>]*/>"
                        + "|<w:instrText[^>]*>([^<]*)</w:instrText>")
                .matcher(xml);
        while (m.find()) {
            String type = m.group(1);
            String instr = m.group(2);
            if (type != null) {
                if ("end".equals(type)) {
                    if (st.inside) {
                        st.inside = false;
                        st.turnedOff = true;
                    }
                }
                // begin / separate 不改变 TOC 态（begin 后紧跟 instrText 才定性）
            } else if (instr != null) {
                String up = instr.trim().toUpperCase();
                if (up.startsWith("TOC")) {
                    // 这是一个 TOC 域的指令 → 进入目录态
                    st.inside = true;
                    st.turnedOn = true;
                }
            }
        }
        return st;
    }

    /**
     * 调用大模型生成章节内容
     */
    public String generateSectionContent(Section section, List<AnnotationInfo> annotations, String documentContext) {
        return generateSectionContent(section, annotations, documentContext, null);
    }

    /**
     * 生成单个章节内容。
     *
     * <p><b>为什么必须带 {@code wellName}（实测踩过的坑）</b>：原先提示词只有一句
     * 「你是一个专业的技术文档撰写助手」，既不说写的是**压裂工程设计**，也不说写的
     * 是哪口井。模型看到章标题「施工参数」，就按最常见的工程语境展开了 —— 实测输出里
     * 出现了「振捣时间」「养护时间」「环境相对湿度 %RH」，全是混凝土施工的参数，
     * 对压裂设计来说是纯噪声，而且看起来还挺「专业」，不细看根本发现不了。
     *
     * <p>加上行业域 + 井号锚定之后，模型才知道该写「施工排量 / 砂比 / 液量 / 泵压」
     * 这些真正的东西。井号同时起到「不要写成通用模板」的作用 —— 有具体井号，
     * 模型会倾向给出可落地的参数而不是一堆【待填写】。
     *
     * @param wellName 目标井名，可为 null（无井号时退化为通用压裂语境）
     */
    public String generateSectionContent(Section section, List<AnnotationInfo> annotations,
                                         String documentContext, String wellName) {
        if (!llmService.isEnabled()) {
            log.warn("LLM 服务未启用");
            return section.getContent();
        }

        // 构建提示词
        StringBuilder prompt = new StringBuilder();
        // 行业域必须先钉死，否则模型会按「通用技术文档」展开成混凝土/土建参数
        prompt.append("你是油气田压裂工程领域的专业技术文档撰写专家，")
                .append("正在编写《压裂工程设计》文档。\n");
        prompt.append("严禁写入与压裂施工无关的内容（例如土建/混凝土/装饰装修类参数：")
                .append("振捣时间、养护时间、坍落度、砌筑砂浆等一律不得出现）。\n\n");

        // 🔴 2026-11-21 用户反馈「内容不干净，有很多模板的内容」「都是目标井的数据」。
        //    两条泄漏通道必须同时堵：
        //      ① 提示词里的「原始内容」= 模板原文（上一口井/邻井的数据）→ 模型会照着抄；
        //      ② 落盘时生成内容缺失 → 模板原文原样留在成品里。
        //    ① 在这里堵：模板原文只作为「结构参考」，明确要求不得复用其数据。
        prompt.append("## 硬性约束（违反即作废）\n")
                .append("1. 只写**目标井**的数据。模板/原文里出现的其它井号（邻井、试验井、评价井）")
                .append("的数据一律不得当作本章内容照抄，更不得把它们的数值套到目标井上。\n")
                .append("2. 原文只用来判断「这一节要写什么」，**不得复用原文的句子和数字**。")
                .append("每一段都必须是新写的。\n")
                .append("3. 拿不到目标井的具体数值时，**该项直接留空**（冒号或等号后什么都不写），")
                .append("不要编造、不要用邻井数据代替、不要保留原文数值、**也不要用「待填写」「待补充」这类字样填位**。\n")
                .append("4. 不要输出任何批注、修订标记、说明性括号（如「注：」「此处应…」）。\n")
                // 🔴 2026-11-22（第五轮）：实测产物第 8 段照抄了模板封面
                //    「安13-7井组压裂**地质**设计」—— 这是上一口井的地质设计标题，
                //    被模型当成本节内容复述。更要命的是「地质设计」和「工程设计」
                //    是两份不同文档（数据来源 vs 设计输出），写串了整篇定位就错了。
                .append("5. 本文档是《**压裂工程设计**》，不是《压裂地质设计》。")
                .append("行文中凡是自称本文档的地方一律写「压裂工程设计」；")
                .append("提到的地质设计一律指<b>本井的</b>地质设计，且只能作为数据来源引用。")
                .append("不得把模板封面/标题（含其它井组名）当作正文内容输出。\n\n");

        // 目标井号：给模型一个具体锚点，减少「通用模板式」空话
        if (wellName != null && !wellName.trim().isEmpty()) {
            prompt.append("## 目标井\n").append(wellName.trim()).append("井\n\n");
        }

        // 添加文档上下文
        if (documentContext != null && !documentContext.isEmpty()) {
            prompt.append("## 文档上下文\n").append(documentContext).append("\n");
            // 🔴 2026-11-22：上下文里有井筒/储层参数时，必须显式说明该怎么用。
            //    不写这段，模型看到一堆套管参数只会复述一遍；写了，它才会算出
            //    「抗内压 73.3MPa × 80% = 限压 58MPa」这种范本级别的结论 ——
            //    这正是范本比产物「能施工」的核心差别。
            //    ⚠️ 判据同步改成「井筒与储层参数」，与 buildDocumentContext 的标签保持一致；
            //       用旧词「井筒与储层事实」会永远 false，整段授权静默失效。
            if (documentContext.contains("井筒与储层参数")) {
                // 🔴 2026-11-22（第六轮）：这段**不能用「上述…必须…」的指令口吻**。
                //    上一版写的是「上述井筒与储层事实取自本井压裂地质设计，**必须直接用于本章行文**：」
                //    → 模型直接把这句复述成了正文（实测产物 P089）：
                //        「这些是"事实"，但很多是不完整的。题目说"上述井筒与储层事实取自
                //          本井压裂地质设计，必须直接用于本章行文"。意思是这些点要体现在行文中。」
                //    改成「数据的使用方式」这种陈述口吻，模型就没有可复述的祈使句了。
                //    同时保留全部四条推导要求 —— 落款式的具体数值必须靠它推出来。
                prompt.append("下面这些井筒与储层参数，是写工艺参数的取值依据：\n")
                        .append("- 套管/井筒的表述要带具体规格（外径、壁厚、钢级、下入深度）；\n")
                        .append("- 施工限压 = 套管抗内压强度 × 80%，在句中给出这个换算过程；\n")
                        .append("- 通井规外径、洗井排量、试压值与限压，由套管尺寸和抗内压强度决定，")
                        .append("写成具体数值；\n")
                        .append("- 上面的数据里没有的数值，仍按留空规则处理，不要编造。\n\n");
            }
        }

        // 添加章节信息
        prompt.append("## 当前章节\n");
        prompt.append("标题：").append(section.getTitle()).append("\n");
        // 🔴 模板原文**不进提示词正文**，只给「有没有原文」这一个信号。
        //    旧实现把 section.getContent() 整段贴进来，模型的行为是「照着改几个字」，
        //    于是成品里全是从模板抄来的邻井数据（实测：试井渗透率、安13-11井组
        //    6 口水平井的压裂参数，全部原样出现在产物里）。
        //    这里改成只提示「本节在模板中原本有内容，需按目标井重写」，
        //    不给可抄的文本 —— 从源头上断掉抄袭路径。
        String origin = section.getContent() == null ? "" : section.getContent().trim();
        if (origin.isEmpty()) {
            prompt.append("原始内容：模板中本节为空白，请按章节标题与批注要求完整撰写。\n\n");
        } else {
            prompt.append("原始内容：模板中本节有 ").append(origin.length())
                    .append(" 字（内容为上一口井的示例，**不得抄用**），请完全重写。\n\n");
        }

        // 添加批注信息
        //
        // 🔴 这里先过一道「批注归一化」：
        //   1) 剔除字体字号类纯格式批注（实测 44 条里有 17 条是「字体：宋体字号：五号」）
        //   2) 把口语批注（「不同工艺此部分有区别」）补成可执行指令，缺信息的地方
        //      显式写成【待补充】占位符，而不是让模型自己编
        //   归一化失败不影响生成 —— 拿到的还是原始批注。
        // 本章带进提示词的「表格锚点」条数，仅用于日志核对（见下方形态约束段）
        int tableAnchorCount = 0;
        if (annotations != null && !annotations.isEmpty()) {
            List<AnnotationInfo> effective = annotations;
            if (annotationSkillFacade != null) {
                AnnotationSkillFacade.NormalizedAnnotations norm =
                        annotationSkillFacade.normalize(annotations, collectSectionTitles(annotations));
                if (norm.normalized || !norm.annotations.isEmpty()) {
                    effective = norm.annotations;
                }
                if (norm.normalized) {
                    log.info("章节 [{}] 批注解归一化后 {} 条（原 {} 条）",
                            section.getTitle(), effective.size(), norm.total);
                }
            }

            List<AnnotationInfo> related = pickAnnotationsFor(section, effective);
            if (!related.isEmpty()) {
                prompt.append("## 文档批注（数据获取指引）\n");
                for (int i = 0; i < related.size(); i++) {
                    AnnotationInfo ann = related.get(i);
                    prompt.append((i + 1)).append(". ");
                    // 🔴 锚点容器类型必须一起给模型看。
                    //    批注原文只说「这里要什么数」，不说「这里该是表还是段落」——
                    //    实测「分段射孔方案」表上的批注要求按段给簇数/排量，
                    //    模型收到纯文本批注就写成了一段散文，模板里那张表的位置
                    //    最后被一段话替代。把「【位置：表格单元格】」标出来之后，
                    //    模型才知道该产 Markdown 表格。
                    //
                    //    ⚠️ 2026-11-21：readAnnotations 现在会把【输出形态】指令直接写进
                    //    批注正文（appendShapeDirective）。那种情况下**不再**加「【位置：…】」
                    //    前缀，否则同一条批注里会连着出现「【位置：表格单元格】（表头…）
                    //    [作者] 内容… 【输出形态】…」两段同义约束，模型容易以为是两件事。
                    boolean hasShape = ann.getContent() != null && ann.getContent().contains("【输出形态】");
                    if (!hasShape && ann.getAnchorType() != null
                            && !AnchorTypes.PARAGRAPH.equals(ann.getAnchorType())) {
                        prompt.append("【位置：").append(AnchorTypes.label(ann.getAnchorType())).append("】");
                        if (ann.getAnchorContext() != null && !ann.getAnchorContext().trim().isEmpty()) {
                            prompt.append("（").append(abbrev(ann.getAnchorContext(), 80)).append("）");
                        }
                    }
                    prompt.append("[").append(ann.getAuthor()).append("] ");
                    prompt.append(ann.getContent());
                    if (ann.getDataSource() != null) {
                        prompt.append(" (数据来源: ").append(getDataSourceLabel(ann.getDataSource())).append(")");
                    }
                    if (ann.getDescription() != null && !ann.getDescription().isEmpty()) {
                        prompt.append(" - ").append(ann.getDescription());
                    }
                    prompt.append("\n");
                }
                prompt.append("\n");
            }

            // 🔴 形态约束：批注锚在表格上 → 本章必须输出 Markdown 表格。
            //
            //    批注正文里已经带了【输出形态】指令（appendShapeDirective 写入），
            //    这里再汇总一遍是**故意冗余**：实测模型在一章里看到十几条段落类批注时，
            //    会倾向把整章统一写成段落，逐条指令容易被淹没；单独一段「本章有 N 处必须是表」
            //    的汇总裁决明显更能拉住它。两处措辞保持同义、不引入新要求。
            //
            //    这里只输出「哪几处必须是表」，不指定列名 —— 列名由表头（anchorContext）
            //    给出，模型据此决定表头，避免它自己发明「序号/项目/说明」这种空壳表。
            List<AnnotationInfo> tableAnchored = new ArrayList<>();
            for (AnnotationInfo ann : related) {
                if (ann != null && AnchorTypes.requiresTable(ann.getAnchorType())) {
                    tableAnchored.add(ann);
                }
            }
            tableAnchorCount = tableAnchored.size();
            if (!tableAnchored.isEmpty()) {
                prompt.append("## 输出形态约束（强制）\n");
                prompt.append("本章有 ").append(tableAnchored.size())
                        .append(" 处批注锚定在**表格单元格**上（对应批注正文末尾的【输出形态】说明），")
                        .append("这些位置的数据必须以 ")
                        .append("Markdown 表格（`| 列1 | 列2 |` + `|---|---|` 分隔行 + 数据行）输出，")
                        .append("不得写成段落、不得写成「A：1；B：2」这类键值串。\n");
                // 🔴🔴 2026-11-22 实测：只说「输出 Markdown 表格」，模型会交付
                //    `| 列1 | 列2 |` + `|---|---|` 就收工 —— 分隔行被它当成「表已完成」。
                //    解析层于是得到 1 行×N 列空壳表，回填阶段报「模型表 0 张」，
                //    用户看到的现象就是「这个表格提取不到数据」。
                //    14 章里 12 章中招，必须把「三件套」写死在提示词里。
                prompt.append("表格必须是【表头行 + 分隔行 + ≥1 行数据行】三部分齐全。")
                        .append("**只写表头和分隔行、后面没有数据行的表格视为无效**，")
                        .append("必须换成本章数据重新输出完整表格。\n");
                for (AnnotationInfo ann : tableAnchored) {
                    prompt.append("- 表格锚点");
                    if (ann.getAnchorTableCols() != null && ann.getAnchorTableCols() > 0) {
                        prompt.append("（原表 ").append(ann.getAnchorTableCols()).append(" 列）");
                    }
                    if (ann.getAnchorContext() != null && !ann.getAnchorContext().trim().isEmpty()) {
                        prompt.append("，表头应为：").append(abbrev(ann.getAnchorContext(), 100));
                    }
                    prompt.append("\n");
                }
                prompt.append("表格放在对应说明文字之后，表前可有一句引导语，表后不要再重复表内容。\n\n");
            }

            // 🔴 2026-11-22 可追溯日志（用户要求「可以返回对应的批注、提示词，检查问题」）。
            //
            //    改表格填充最容易出的问题是「模型产了表却没进文档」，而单看产物只能
            //    看到「空表」，看不出是哪条批注要求的表。这里把「本章的表格锚点批注」
            //    完整打出来，与后面 fillTemplateTable / insertTableAfter 的日志
            //    串起来就能定位：某个空表是因为①批注没给表头 ②模型没产表
            //    ③产了表但列数不兼容 ④回填时单元格写失败。
            if (tableAnchorCount > 0) {
                StringBuilder dsb = new StringBuilder();
                dsb.append("[表格诊断] 章节「").append(section.getTitle()).append("」需出表 ")
                        .append(tableAnchorCount).append(" 处：");
                for (AnnotationInfo ann : tableAnchored) {
                    dsb.append("\n    · 批注id=").append(ann.getCommentId())
                            .append(" 作者=").append(ann.getAuthor())
                            .append(" 锚点段=").append(ann.getParagraphIndex())
                            .append(" 列数=").append(ann.getAnchorTableCols())
                            .append(" 表头=").append(abbrev(ann.getAnchorContext(), 70))
                            .append("\n      内容=").append(abbrev(ann.getContent(), 110));
                }
                log.info(dsb.toString());
            }
        }

        // 🔴 2026-11-22（第四轮）：用户拿「范本」做了标尺，差距暴露得极其清楚 ——
        //
        //    范本（长平39-4，甲方实际在用的合格设计）：
        //        181 非空段落 / 6,510 字 / 「项名+冒号空着」的段只有 7 段（3.9%）
        //    产物（安13-5-3平1，批注生成）：
        //        1,168 非空段落 / 26,257 字 / 「项名+冒号空着」的段 837 段（71.7%）
        //
        //    真正有信息量的正文只有 207 段（17.7%），其余 82% 是字段名清单。
        //    范本里「1、通井」一条写的是
        //        「用D116mm*2.5m橄榄形通井规+油管通井至人工井底，油管用油管规通过。」
        //    产物里同一条写的是
        //        「1. 通井：通井深度：；通井规外径：；通井规长度：；通井液类型：…」
        //
        //    根因是上一轮的两条规则自己打架、外加一条反向授权的规则：
        //      ① 本文要求「保持原有章节结构」，但**模板原文刻意不进提示词**（防抄袭），
        //         模型看不到结构长什么样；
        //      ② 拿不到数值 → 只留一个长度为 0 的「项名：」；
        //      ③ 「不得因为某一项留空就省略整行」← **这一条等于直接命令模型罗列字段名**。
        //
        //    三者叠加，模型的最优解就是「枚举所有可能的字段名并留空」。
        //    修法：把 ③ 反过来 —— 拿不到就**整行不写**，并且显式禁止「项名：」这种空标签行。
        prompt.append("## 生成要求\n");
        prompt.append("1. 根据批注中的数据获取指引，生成专业、准确的技术内容\n");
        prompt.append("2. 本章的小标题层次（如「（一）作业队负责」「1、通井」「（1）分段射孔方案」）要保留，\n")
                .append("   但**每个小标题下面写 1~3 段完整的话**，不要把标题展开成一串字段名清单\n");
        prompt.append("3. 使用压裂工程专业术语（如施工排量、砂比、前置液量、泵压、破裂压力、")
                .append("加砂强度、支撑剂类型、压裂液体系等），表述规范\n");
        // 留空规则的唯一口径。
        // 2026-11-21（第三轮）先统一掉了【待填写】/【系统自动获取】/长占位符三套互斥标注；
        // 2026-11-22（第四轮）再把「留空」本身的口径也改掉 —— 见本段开始的注释。
        prompt.append("## 留空规则（唯一口径，与上方硬性约束第 3 条一致）\n");
        prompt.append("4. 任何拿不到的目标井数据（无论来源是手动录入、接口获取还是文档缺失），")
                .append("**该项整行直接不写**：既不要输出「项名：【待填写】」，")
                .append("也不要输出「项名：」后面空着的行。禁止使用【待填写】【待补充】")
                .append("【系统自动获取】【详见××】等任何标记字样\n");
        prompt.append("5. **严禁输出「项名：」这种只有标签、冒号后没有值的行**。")
                .append("写不出值就不写这一项，不要为了「结构完整」而罗列字段名 —— ")
                .append("一份只剩字段名的文档是不可用的：宁可只写 3 段有内容的话，")
                .append("也不要写 30 行空字段\n");
        prompt.append("6. 只输出本章节正文，不要重复输出章节标题，不要输出```代码块围栏\n");
        prompt.append("7. 有实质内容的部分（工艺原理、施工顺序、操作要点、判断标准、异常处置）")
                .append("应写足写透；没数据的部分直接略过，不要用套话占位\n");
        // 🔴 推理型模型（deepseek-v4.1-flash 经 /v1/responses）会把「思考过程」
        //    直接写进 content 而不是 reasoning 字段，实测一整章 136 段全是
        //    「我们需要回答用户…」「需要包括：…」「可能输出格式：…」这类独白，
        //    而真正的正文只剩最后十几段。提示词这里只能起「减弱」作用，
        //    兜底必须靠下面的 stripModelThinking()，不能只靠这一句。
        prompt.append("8. 严禁输出思考过程、推理步骤、自我提问、方案对比或「需要/可以/可能」")
                .append("之类的斟酌语句；不要出现「输出：」这样的标记行；")
                .append("第一个字就必须是本章节的正式正文内容\n");
        prompt.append("9. 全文使用中文（专业术语、单位符号除外），不要夹带英文句子\n\n");

        // 🔴 2026-11-22：篇幅与密度约束 —— 上一轮完全没有这一类约束。
        //    实测产物每章段落数是范本的 3~24 倍（三、压裂工程设计方案 215 段 vs 9 段），
        //    这一节是唯一能直接压住段落的硬指标：
        //      范本  「1、通井：用D116mm*2.5m橄榄形通井规+油管通井至人工井底」  → 1 段
        //      产物  「1. 通井：通井深度：；通井规外径：；通井规长度：…」      → 1 段但 6 个空字段
        //    所以约束不只是「段数」，还有「段内不许全是字段」。
        prompt.append("## 篇幅与密度约束（强制）\n");
        prompt.append("1. 本章正文段落数控制在 **3~15 段**之间（表格行数不计）。")
                .append("信息量不够就少写几段，不要凑数\n");
        prompt.append("2. **每一段必须是完整句子**，以句号结尾；")
                .append("**禁止任何一段以冒号结尾**，也禁止把一句话切成「A：xx；B：yy；C：」这种键值串\n");
        prompt.append("3. 数值优先写进句子里（如「管线及井口试压 70MPa，光套管压裂限压 58MPa」），")
                .append("**不要把一个数值拆成两行字段**\n");
        prompt.append("4. 同一章内不要重复同一个参数（如「施工排量」在本章出现 3 次以上就该合并成一句）\n");
        prompt.append("5. 禁止「执行现行有效的…」「严格按照…执行」「确保…到位」这类零信息量套话；")
                .append("写不出具体内容就整段不写\n");
        prompt.append("6. 需要给表格时，表格放在引导句之后；表后不要再用段落重复表里的内容\n");
        // 🔴 2026-11-22 实测：模型会在正文里「解说我怎么产表的」——
        //    「第二个表同样。第三个表正常。」「但 Markdown 表格只有表头行和分隔行」
        //    「分隔行11个：|---|---|---|」。这些句子会原样落进 Word 正文，
        //    读起来像流水账。这里点名禁止，兜底仍靠 stripModelThinking 的元话语判据。
        prompt.append("7. **严禁解说自己的输出过程**：不要出现「第二个表同样」「这个表正常」")
                .append("「但表格只有表头行」「分隔行 N 个：|---|---|」之类描述本文件怎么写的句子；")
                .append("正文里只写工程内容本身\n\n");
        prompt.append("请生成该章节的完整内容：");

        log.info("生成章节: {}（井号: {}）", section.getTitle(), wellName);
        // 形态约束是否真的带上了、带了几条 —— 只打「非段落」的，正文段落是默认值不值得刷屏。
        // 排查「明明判成表格却没生成表」时，先看这一行有没有数：没有就是上游没判出来，
        // 有数但产物还是段落，则是模型没遵守（再看 fillTemplateBody 的兜底日志）。
        if (tableAnchorCount > 0) {
            log.info("[形态约束] 章节「{}」带 {} 条表格锚点约束进入提示词", section.getTitle(), tableAnchorCount);
        }
        String generatedContent = generateWithRetry(prompt.toString(), section.getTitle());

        if (generatedContent != null) {
            log.info("章节 {} 生成成功，长度: {}", section.getTitle(), generatedContent.length());
        } else {
            log.warn("章节 {} 生成失败（重试后仍为空），保留原文", section.getTitle());
        }

        // 大模型常会把章节标题原样作为正文开头重复输出（提示词要求「保持原有章节结构」）。
        // 由于 addSectionToDocument 已单独写标题，这里把正文开头重复的标题行剥掉，避免标题三重复。
        if (generatedContent != null) {
            generatedContent = stripLeadingTitle(generatedContent, section.getTitle());
        }

        // 🔴 剥掉模型思维链。必须放在 stripLeadingTitle 之后：
        //    思维链整段可能就顶在正文最前面，先剥标题才能正确认出「哪一行是正文起点」。
        if (generatedContent != null) {
            generatedContent = stripModelThinking(generatedContent, section.getTitle());
        }

        return generatedContent != null ? generatedContent : section.getContent();
    }

    /**
     * 一行里带强思维链特征的次数。
     *
     * <p>三类特征：① 中文自我斟酌的祈使句开头（需要/可以/可/应该/是否/考虑…）；
     * ② 量化要求（字数、长度、多少字）；③ 元层面的"格式"讨论（Markdown、代码块、
     * 表格写法、字体字号、不要重复标题…）。
     *
     * <p>为什么按"次数"而不是"有/无"：真正的正文里偶尔也会出现"可根据现场情况调整"，
     * 单次命中不算；而思维链的一行往往同时叠 2~3 个特征（"需要输出正文，不重复标题，
     * 不要代码围栏"）。用阈值 2 能挡住误伤。
     */
    private int thinkingScore(String line) {
        if (line == null || line.isEmpty()) return 0;
        int s = 0;
        String[] strongStarts = {
                "我们需要", "需要包括", "需要输出", "需要处理", "需要写", "需要给",
                "需要把", "需要不", "需要将", "需要注意的是", "我应该", "我们需要",
                "首先我需要", "让我先", "可能输出", "可能用", "可能需要", "先确认",
                "输出：", "输出:", "答案是", "所以输出", "另外需要", "还要注意"
        };
        for (String m : strongStarts) {
            if (line.startsWith(m)) { s += 2; break; }
        }
        // 行首就是祈使 / 斟酌词 → 这是模型在自言自语，不是工程陈述。
        // 真实漏网行：「需要可能包含“井口图标”用系统自动获取。」「需要“目标井”出现。」
        // 「需要“表格全部列”不可知，加注…」
        // 之前只判「行首 15 字内包含需要」→ 1 分，达不到阈值 2，
        // 整段草稿被判成干净正文（实测 C 场景 kept=[12,12] 就是这么来的）。
        if (line.startsWith("需要") || line.startsWith("需") || line.startsWith("应")
                || line.startsWith("应该") || line.startsWith("可以")
                || line.startsWith("可") || line.startsWith("是否") || line.startsWith("要")) {
            s += 2;
        }
        // 行首 15 字内出现需要 / 疑问号 —— 只算 1 分，避免误伤正文
        String head = line.substring(0, Math.min(15, line.length()));
        if (head.contains("需要") || head.contains("？") || head.contains("?")) {
            s += 1;
        }
        // 元层面 / 格式讨论
        String[] meta = {
                "Markdown", "markdown", "代码块", "代码围栏", "```", "不要重复输出章节标题",
                "保持原有章节结构", "字数", "多少字", "长度适中", "字体", "字号", "宋体",
                "黑体", "小四", "小数", "表格列", "输出格式", "格式：", "不用标注"
        };
        for (String m : meta) {
            if (line.contains(m)) { s += 1; break; }
        }
        // 英文夹杂：模型偶尔冒出英文独白，形态有三种 ——
        //   ① 整行英文：`But if other fields all system, okay.`
        //   ② 中英混杂：`Need "前置液量" etc.` / `Need "水平井分段压裂" okay.`
        //   ③ 极短英文起句：`Need "砂比" %.`
        // 判据用「英文单词 ≥ 3 个」或「以英文词开头且带引号」。后者是必须的：
        // ②③ 形态英文词可能只有 Need + etc 两个，光靠计数漏得掉（实测漏了 3 行）。
        // 正规中文正文不会以英文词开头 —— 单位（MPa、m3/min）都跟在数字后面。
        // ⚠️ 必须先剔除计量单位（MPa / mD / m3 …），否则工程句里三个单位就被判成独白。
        //
        // 实测被误删的真实正文（11-17 完整生成第 69/70 段）：
        //   「邻井注入/压降测试成果分析，本区15#煤层储层压力为1.35～2.85MPa，
        //     压力梯度为0.18～0.35MPa/100m…渗透率为0.02～0.06mD，属于特低渗储层。」
        //   数出 MPa / MPa / mD 三个「英文词」→ enWords=3 → +2 分 → 整段被删。
        // 真正的英文独白，英文是句子成分（But if other fields all system, okay. /
        // Need "前置液量" etc.），不会是纯单位串 —— 剔除白名单再数即可区分。
        java.util.regex.Matcher em = java.util.regex.Pattern
                .compile("[A-Za-z]{2,}").matcher(line);
        int enWords = 0;
        while (em.find()) {
            if (!UNIT_WORDS.contains(em.group().toLowerCase())) enWords++;
        }
        boolean enLead = line.matches("^[A-Za-z]{2,}[\"“'’/ ].*");
        if (enWords >= 3 || (enWords > 0 && enLead)) { s += 2; }
        return s;
    }

    /**
     * 剥掉模型写在正文里的思维链。
     *
     * <p><b>为什么必须做</b>：走 {@code llm.api=responses}（deepseek-v4.1-flash）时，
     * 网关把模型的推理过程直接塞进了 {@code output_text} / {@code content}，
     * 而不是 {@code usage.output_tokens_details.reasoning_tokens}。
     * {@link com.scyy.report.engine.service.LLMService#generate} 只能"取 content"，
     * 无从分辨哪段是正文。
     *
     * <p>实测（全程固井模板 67 节，第 1 章）：10103 字的输出里，
     * 前 135 行全是「我们需要回答用户…」「需要包括：…」「可能输出格式：…」，
     * 真正的正文只在最后 60 行。另一章更糟 —— <b>正文在中间，独白在后面</b>
     * （模型边写边改，最后又追加了一堆自我检查）。这种内容进了交付文档是事故级问题。
     *
     * <p><b>算法：最长加权干净段</b>
     * <ol>
     *   <li>有「输出：」分隔行 → 只取最后一次分隔之后（模型自己划的界线，最可信）；</li>
     *   <li>否则在全文中找<b>加权字数最大</b>的连续干净段。权重不是 1：
     *       含「本井/采用/应/施工/压裂…」等工程陈述句的行给 {@value #W_GOOD}，
     *       其它给 1 —— 独白里也有大量不含触发词的行（「· 施工流程：1 井筒准备…」），
     *       只按行数取最长会把它们留下。加权后正文段必然胜出；</li>
     *   <li>干净段加权量不足 {@value #MIN_GOOD_WEIGHT} → 判「整章都是独白」，返回 null，
     *       让上层保留模板原文（宁可用模板，也不要输出一坨独白）。</li>
     * </ol>
     *
     * <p><b>不做什么</b>：不试图"修复"正文内部夹杂的单句斟酌。那类尾料靠提示词收敛，
     * 这里只负责切掉大块思维链 —— 过度删除会把正常的施工要求一起删掉。
     *
     * @param content 模型原始输出
     * @param title   章节标题（仅用于日志定位）
     * @return 清洗后的正文；无法提取时返回 null
     */
    private String stripModelThinking(String content, String title) {
        if (content == null || content.trim().isEmpty()) return content;
        String text = content.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (text.isEmpty()) return text;

        String[] lines = text.split("\n", -1);
        int n = lines.length;

        // ---------- ① 模型自己划的界线：「输出：」「正文：」 ----------
        int lastDelim = -1;
        for (int i = 0; i < n; i++) {
            if (isOutputDelim(lines[i])) {
                lastDelim = i;
            }
        }

        int from, to;
        if (lastDelim >= 0) {
            from = lastDelim + 1;
            to = n - 1;
            log.info("章节「{}」按模型输出的分隔符取正文（第 {} 行之后）", title, lastDelim + 1);
        } else {
            int[] seg = longestCleanSegment(lines);
            if (seg == null) {
                log.warn("章节「{}」整章疑似都是模型思维链（无有效正文段），丢弃本次输出", title);
                return null;
            }
            from = seg[0];
            to = seg[1];
            log.info("章节「{}」剥掉模型思维链：保留第 {}-{} 行（共 {} 行原文 {} 行）",
                    title, from + 1, to + 1, to - from + 1, n);
        }

        // ---------- ② 段内逐行再滤一次，清掉夹杂的零星独白 ----------
        StringBuilder sb = new StringBuilder();
        for (int i = from; i <= to && i < n; i++) {
            String t = lines[i] == null ? "" : lines[i].trim();
            if (!t.isEmpty() && isThinkingLine(t)) continue;
            sb.append(lines[i] == null ? "" : lines[i]).append("\n");
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? null : out;
    }

    /** 正文权重：含工程陈述用语的行，几乎不会出现在思维链里。 */
    private static final int W_GOOD = 4;

    /**
     * 模型划正文界线时用的词。整行是它们，或它们出现在句尾。
     *
     * <p>🔴 缺一个变体 = 整节退化到「按权重选段」= 选中独白块（实测 full4 第 4 节 29 段泄漏）。
     * 实测三份产物里出现过的全部形态：
     * <pre>
     *   full3 [42] 正文结构：      ← 旧表没有 → 退化
     *   full4 [47] 输出结构：      ← 旧表没有 → 退化
     *   full3 [57] 现在构建输出。需要确保第一字是“郑”。输出：   ← 句尾形态，旧表已有
     * </pre>
     * 所以 {@link #DELIM_RE} 才是主判据，{@code DELIM_WORDS} 仅保留给「整行完全相等」的快路径。
     */
    private static final String[] DELIM_WORDS = {
            "输出：", "输出:", "正文：", "正文:", "生成内容：", "生成内容:",
            "输出结构：", "输出结构:", "正文结构：", "正文结构:",
            "输出内容：", "输出内容:", "正文内容：", "正文内容:"
    };

    /** 分隔行主判据：{@code (输出|正文|生成内容|内容|结构|格式|答案|结果)＋冒号} 落在句尾。 */
    private static final java.util.regex.Pattern DELIM_RE =
            java.util.regex.Pattern.compile(
                    "(?:输出|正文|生成内容|内容|结构|格式|答案|结果)\\s*[：:]\\s*$");

    /**
     * 是否是「模型自己划的正文分界线」。
     *
     * <p>① 整行就是分隔词：{@code 输出：}
     * <p>② 分隔词在<b>句尾</b>：{@code 现在构建输出。需要确保第一字是“郑”。输出：}
     *
     * <p>为什么必须支持 ②：实测第 2 章（封面）就是这么写的（11-17 完整生成
     * {@code _e2e_strip_full3}）。旧实现只认 ①，于是白扔了最可信的信号，
     * 退化成「加权最长干净段」，把 {@code · 封面：…}、{@code · 8 资料录取与提交。}
     * 这 9 行提纲一起收进正文。
     *
     * <p>③ 但「数据由系统输出：」这种正文陈述也以分隔词结尾，所以再加一层：
     * 前半段若是工程陈述（含 GOOD_WORDS）且不像独白，就不当分界线。
     */
    private boolean isOutputDelim(String line) {
        String t = line == null ? "" : line.trim();
        if (t.isEmpty()) return false;
        for (String w : DELIM_WORDS) {
            if (t.equals(w)) return true;
        }
        java.util.regex.Matcher dm = DELIM_RE.matcher(t);
        if (dm.find()) {
            String body = dm.replaceAll("").replaceAll("[。，；\\s、]+$", "");
            if (body.isEmpty()) return true;
            if (thinkingScore(t) >= 1) return true;
            boolean hasGood = false;
            for (String g : GOOD_WORDS) {
                if (t.contains(g)) { hasGood = true; break; }
            }
            return !hasGood;
        }
        return false;
    }

    /**
     * 计量单位 / 技术缩写白名单 —— 判「英文夹杂」时必须先剔除。
     *
     * <p>为什么需要：早期判据是「{@code [A-Za-z]{2,}} 匹配数 ≥ 3 → +2 分」。
     * 实测把它用在了真实正文上（11-17 完整生成第 69/70 段，两段重复出现）：
     * <pre>
     * 邻井注入/压降测试成果分析，本区15#煤层储层压力为1.35～2.85MPa，
     * 压力梯度为0.18～0.35MPa/100m，属于欠压煤层气藏；…渗透率为0.02～0.06mD…
     * </pre>
     * 数出 MPa / MPa / mD 三个「英文词」→ 直接判成中英混杂独白 → 整段被删。
     *
     * <p>真正的英文独白，英文是<b>句子成分</b>（{@code But if other fields all system, okay.}、
     * {@code Need "前置液量" etc.}），不会是纯单位串。剔除白名单后再计数即可区分。
     */
    private static final java.util.Set<String> UNIT_WORDS = new java.util.HashSet<>(
            java.util.Arrays.asList(
                    "mpa", "kpa", "pa", "m3", "m2", "md", "mm", "cm", "km", "kg", "mg", "ml",
                    "kn", "kw", "kv", "hz", "rpm", "ph", "api", "sg", "ppm", "ppb", "mmscf",
                    "tvd", "mdss", "bpm", "lpg", "cnt", "gt", "gpt", "wt", "vol", "mol",
                    "d", "m", "h", "min", "s", "t"));

    /**
     * 一个"干净行"的权重。0 = 不是干净行（噪声），≥1 = 干净，越大越像正文。
     *
     * <p>为什么区分权重：独白里也有整段没有任何触发词的行（如「· 施工流程：1 井筒准备与试压…」），
     * 它们会打断/延长干净段，只按"行数最长"取会选到错的地方（实测选中了 4 行独白）。
     * 加入工程陈述词后，真正的正文段权重远高于独白段，选择就稳定了。
     */
    private int cleanWeight(String line) {
        String t = line == null ? "" : line.trim();
        if (t.isEmpty()) return 0;                       // 空行不算，也不算打断
        // 噪声判定已覆盖圆点列表与表结构草案，不必再单独判一遍
        if (isThinkingLine(t)) return 0;
        for (String w : GOOD_WORDS) {
            if (t.contains(w)) return W_GOOD;
        }
        return 1;
    }

    /** 正文强特征词：压裂设计成文时高频，思维链里几乎不出现（因为独白是在"讨论"而非"陈述"）。 */
    private static final String[] GOOD_WORDS = {
            "本井", "该井", "采用", "应", "须", "施工", "压裂", "射孔", "套管", "完井",
            "地层", "储层", "支撑剂", "压裂液", "排量", "砂比", "泵压", "顶替液",
            "前置液", "加砂", "设计要求", "满足", "保证", "确保", "按设计", "见下表"
    };

    /**
     * 在全文中找「加权字数最大」的干净段，再向两侧尽量扩展。
     *
     * <p><b>为什么必须向两侧扩展</b>：模型常把正文写成
     * <pre>
     *   【首页图标】…            （干净）
     *   本章节以目标井…          （干净）
     *   一、基础数据与地质设计配图（干净）
     *   需要“…”出现。            （噪声甲）
     *   1. 地质设计配图…         （干净，权重低）
     *   需要“…”出现。            （噪声乙）
     *   2. 基本数据表…           （干净）
     * </pre>
     * 只取「最长连续干净段」会在第一处噪声处截断，丢掉开头的图标行与章节总述
     * —— 实测少了 4 行，含「【首页图标】系统自动获取」这句关键正文。
     * 扩展规则：跨过零星噪声（连续 &lt; 3 行），遇到连续 ≥ 3 行噪声才停。
     *
     * <p><b>判据为什么只用「加权量占比」一条</b>：行数、绝对字数两个维度都试过，
     * 两头都失败 —— 整章独白残留 1 行 58 字（字数过关被放行）、
     * "本节内容见附图。"1 行 8 字（字数不够被丢弃）。行数/字数反映的是"多长"，
     * 不是"是不是正文"。改成占比后三种真实场景同时成立（实测 4/4）：
     * <ol>
     *   <li>整章独白的干净残片 → 权重和 1~4，全文 111 行 → 占比 ≈1%，判死；</li>
     *   <li>极短正文（"本节内容见附图。"）→ 全文就这一行，占比 100%，放行；</li>
     *   <li>正文短、独白长（1461 字正文 / 10103 字总输出 ≈ 14%）→ 放行。</li>
     * </ol>
     *
     * <p><b>分母必须是「全文非空行数」，不能是「所有干净行的权重和」</b>：
     * 整章独白时干净行本身就只剩 4 行，用后者当分母会算出 25%，
     * 反而让杂质过线（实测 kept=[12,12]、ratio 25%，被当成正文放行）。
     *
     * @return {@code [startLine, endLine]}（含两端），找不到足够长的返回 null
     */
    private int[] longestCleanSegment(String[] lines) {
        int n = lines.length;
        int[] w = new int[n];
        for (int i = 0; i < n; i++) {
            w[i] = cleanWeight(lines[i]);
        }

        int bestStart = -1, bestEnd = -1, bestScore = 0;
        int i = 0;
        while (i < n) {
            if (w[i] == 0) { i++; continue; }
            int start = i, score = 0, end = i;
            while (i < n) {
                String raw = lines[i] == null ? "" : lines[i].trim();
                if (raw.isEmpty()) { i++; continue; }        // 空行：跳过且不断段
                if (w[i] == 0) break;                        // 噪声：断段
                score += w[i];
                end = i;
                i++;
            }
            if (score > bestScore) {
                bestScore = score;
                bestStart = start;
                bestEnd = end;
            }
            if (i < n && w[i] == 0) i++;                     // 跨过这个噪声行
        }

        if (bestStart < 0) return null;

        // ---------- 向两侧扩展：跨过零星噪声行，把同一段正文接回来 ----------
        int from = bestStart;
        while (from > 0) {
            int k = from - 1;
            String raw = lines[k] == null ? "" : lines[k].trim();
            if (raw.isEmpty() || w[k] > 0) { from = k; continue; }
            // 连续噪声 ≥ 3 行 → 视为前面的独白区，停止扩展
            int run = 0;
            int j = k;
            while (j >= 0 && w[j] == 0 && lines[j] != null && !lines[j].trim().isEmpty()) {
                run++;
                j--;
            }
            if (run >= 3) break;
            from = k;
        }

        int to = bestEnd;
        while (to < n - 1) {
            int k = to + 1;
            String raw = lines[k] == null ? "" : lines[k].trim();
            if (raw.isEmpty() || w[k] > 0) { to = k; continue; }
            int run = 0;
            int j = k;
            while (j < n && w[j] == 0 && lines[j] != null && !lines[j].trim().isEmpty()) {
                run++;
                j++;
            }
            if (run >= 3) break;
            to = k;
        }

        int bodyChars = 0;
        for (int k = from; k <= to; k++) {
            String t = lines[k] == null ? "" : lines[k].trim();
            if (t.isEmpty()) continue;
            bodyChars += t.length();
        }
        if (bodyChars < MIN_BODY_CHARS) return null;

        int nonBlank = 0;
        for (String l : lines) {
            if (l != null && !l.trim().isEmpty()) nonBlank++;
        }
        int bodyWeight = 0;
        for (int k = from; k <= to; k++) bodyWeight += w[k];
        if (nonBlank > 0 && bodyWeight * 100L < (long) nonBlank * MIN_BODY_RATIO) return null;

        return new int[]{from, to};
    }

    /** 正文段最少字数。"本节内容见附图。"只有 8 字，不能再高。 */
    private static final int MIN_BODY_CHARS = 6;
    /**
     * 正文段加权量占「全文非空行数」的百分比下限（%）。
     *
     * <p>只卡 10%：思维链可以比正文长得多（实测 10103 字输出里正文只有 1461 字，
     * 占 14%）。设 55% 会把这种「正文短、独白长」的真实情况判失败。
     * 这条只负责挡掉「整章都是独白、干净段纯属偶然」的极小占比。
     */
    private static final int MIN_BODY_RATIO = 10;

    /**
     * 是否是思维链行（判定粒度：单行）。
     *
     * <p>取"≥2 个特征"而不是"有任一特征"：正文里「可根据现场情况调整」这种句子很常见，
     * 单次命中不能判死；而独白一行往往同时叠「需要…」+「不要…」+「格式」。
     */
    private boolean isThinkingLine(String line) {
        return thinkingScore(line) >= 2 || looksLikeBulletNoise(line)
                || isColumnDraft(line) || isMetaLine(line);
    }

    /**
     * 自我指涉 / 元话语词 —— 模型在「商量这份输出怎么写」，不是在描述工程。
     *
     * <p>🔴 为什么必须单独一条判据（三份产物里最严重的一次，见 MEMORY-detail §18.10）：
     * 模型的独白里塞满工程术语 ——
     * <pre>
     * 压裂液：滑溜水（降阻剂0.05%-0.1%）…加砂强度2.8 t/m。单段液量1800 m3
     * 段号1 井段1583-1653 段长70 簇数2 射孔方式油管传输射孔（不加封隔器）
     * </pre>
     * 每行都含 {@link #GOOD_WORDS} → {@link #cleanWeight} 给满 4 分 →
     * 「加权最长干净段」把整块独白选成正文（权重 147 &gt; 真正文的 44）。
     * 光补词补不上，只能换视角：看「是不是在讨论输出本身」。
     *
     * <p>🔴 绝不能加的词（实测误伤合法正文）：
     * <ul>
     *   <li>「表格字体」「字号」「行距」→ 正文写着「各段泵注程序表…表格字体为宋体、字号10号。」</li>
     *   <li>「符合」→ 正文「…图名与地质设计保持一致」附近</li>
     *   <li>「避免」「精确」→ 正文「…校深短节用于射孔深度精确校正」「避免砂堵」</li>
     *   <li>单次「注：」「说明：」「待确认」→ 正文表注大量使用</li>
     * </ul>
     */
    private static final String[] SELF_REF_WORDS = {
            "可写", "可列", "可以写", "可以列", "可以省略", "可以以", "可以用",
            "不要写", "不需要", "不要出现", "不要输出", "不要重复",
            "斟酌", "更好", "可能不好", "都行",
            "这算", "算正文", "输出要求", "输出结构", "最终输出", "本章节",
            "写“", "写\"", "待确认",
            // 🔴 2026-11-22（第六轮）：模型复述**提示词本身**产出的独白。
            //    实测产物 P089 整段是：
            //      「这些是“事实”，但很多是不完整的。题目说“上述井筒与储层事实取自
            //        本井压裂地质设计，必须直接用于本章行文”。意思是这些点要体现在行文中。」
            //    这是本轮新加的「文档上下文推导授权」提示词被原样复述出来。
            //    ⚠️ 这四个词只出现在「讨论任务」的语境里，工程正文不会写「题目说」
            //       「要求是」「意思是这些」；「提示词」本身更是纯元话语。
            "题目", "提示词", "意思是", "这些是",
            "要求是", "指令", "上下文里", "上面说"
    };

    /**
     * 结尾词只认「短收尾」。
     *
     * <p>🔴 实测正文段落也常以「…合格。」「…一致。」「…完好。」结尾 ——
     * 用 {@code t.endsWith("好。")} 会把整段正文判成独白
     * （full3 [280] 结「…确保施工质量合格。」、[382]「…建立退换货及处置记录。」）。
     * 真正的自我确认都是独立短句：「…好。」「…不。」—— 前面紧跟句号或分号。
     */
    private static final String[] META_TAILS = {"好。", "可以。", "对。", "不。"};

    /**
     * 是否是「自我指涉 / 元话语」行 —— 模型在讨论这份输出本身。
     *
     * <p>实测命中的真实行（第 1 节）：
     * <pre>
     * [29] 注意不要写入土建混凝土等无关内容。…批注中“数据来源待确认”可以理解为…
     * [33] 最终输出应只包含正文。需要避免“输出：”标记。…这算正文吗？
     * [68] 现在写正文。注意“第一个字必须是本章节的正式正文内容”。…好。
     * </pre>
     *
     * <p>实测零误伤的真实正文（同节）：
     * <pre>
     * [0..15]  封面 / 基本数据表 / 套管数据表 / 压裂工艺设计 —— 全部 false
     * [41..45] 「1. 施工准备：井筒通井、洗井…」—— false
     * </pre>
     */
    private boolean isMetaLine(String line) {
        String t = line == null ? "" : line.trim();
        if (t.isEmpty()) return false;
        // ① 叠两个以上自我指涉词 → 一定是在商量怎么写
        int hit = 0;
        for (String m : SELF_REF_WORDS) {
            if (t.contains(m)) hit++;
        }
        if (hit >= 2) return true;
        // ② 「写“…”」—— 在讨论引号里那句话该怎么措辞
        if ((t.contains("写“") || t.contains("写\""))
                && (t.contains("“") || t.contains("\"") || t.contains("”"))) {
            return true;
        }
        // ③ 问句式斟酌：「…？ 可以 / 可能 / 需要 / 是否 / 不用」
        if ((t.contains("？") || t.contains("?"))
                && (t.contains("可以") || t.contains("可能") || t.contains("需要")
                    || t.contains("是否") || t.contains("不用"))) {
            return true;
        }
        // ④ 自我确认收尾 —— 必须是「。好。」这种独立短句收尾
        for (String m : META_TAILS) {
            if (t.endsWith(m)) {
                String stem = t.substring(0, t.length() - m.length());
                if (stem.endsWith("。") || stem.endsWith("；") || stem.endsWith("！")
                        || stem.endsWith("？") || stem.endsWith(".")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 是否是「表结构草案」—— 模型在规划这张表要放哪些列。
     *
     * <p>正文里的表题是「表3 分段压裂工艺区分表」（空格分隔 + 表名连写），
     * 草案是「表3：段序、工艺方式、射孔/传输方式、封隔器/桥塞、备注。」（紧跟冒号 + 顿号串），
     * 或者「表2套管数据表列：开次、套管类型、钢级、外径、壁厚。」（"列：" + 顿号串）。
     *
     * <p>为什么必须区分：实测成品文档正文里有 70 行「表N 表名」开头的合法表题，
     * 一刀切按「表N」判噪声会把所有表格标题删光。反过来，草案行不含任何触发词
     * （既没有"需要"也没有圆点），不单独判就会漏 —— 实测 C 场景
     * （整章纯独白）里正是「表3：段序、工艺方式…」这几行把"干净段"撑了起来。
     */
    private boolean isColumnDraft(String line) {
        String t = line == null ? "" : line.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^表\\s*\\d+(-\\d+)?\\s*([：:])(.*)$").matcher(t);
        if (m.matches()) {
            return countDun(m.group(3)) >= 2;
        }
        m = java.util.regex.Pattern
                .compile("^表\\s*\\d+(-\\d+)?\\s*(.{0,8}?)(列[：:])(.*)$").matcher(t);
        if (m.matches()) {
            return countDun(m.group(4)) >= 2;
        }
        return false;
    }

    /** 数一下顿号个数 —— 顿号串是"列名清单"最稳的形态特征。 */
    private int countDun(String s) {
        if (s == null) return 0;
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\u3001') n++;
        }
        return n;
    }

    /**
     * 是否是模型"整理思路"用的圆点列表项。
     *
     * <p>只认圆点/星号开头 —— 正规正文也用「一、」「1.」「（1）」编号，
     * 那些不能动；而模型列要点时几乎只用「· 」。
     */
    private boolean looksLikeBulletNoise(String line) {
        String t = line == null ? "" : line.trim();
        if (!(t.startsWith("·") || t.startsWith("•") || t.startsWith("* "))) return false;
        if (t.contains("需要") || t.contains("可") || t.contains("要求")
                || t.contains("：") || t.contains(":")) {
            return true;
        }
        // ② 编号提纲条：「· 8 资料录取与提交。」「· 2 地质设计图…」
        //    没有冒号、没有「需要/可/要求」，旧判据直接漏掉（11-17 完整生成第 32 段）。
        //    只在「· + 个位数字 + 短语 + 句号」时命中 —— 正文不会把一级提纲写成这样。
        return t.matches("^[·•*]\\s*\\d{1,2}[\\.、]?\\s*\\S{2,12}[。.]$");
    }

    /**
     * 挑出与本章节真正相关的批注。
     *
     * <p><b>为什么不直接把全部批注塞给每一章</b>：一份压裂设计模板动辄 40+ 条批注，
     * 全塞进提示词有两个坏处 —— ① 提示词膨胀，token 成本与超时风险都上升；
     * ② 更要紧的是模型会把**别的章节**的要求也照着写进本章（比如「施工参数」章
     * 被要求写「压裂液体系」），生成内容串味。
     *
     * <h3>判定顺序（三级，前级命中就不再降级）</h3>
     * <ol>
     *   <li><b>{@code sectionTitle} 精确匹配</b> —— 读批注时就算好的「所属一级章节」。
     *       批注锚在正文段落上时靠这一条归属，是主路径。</li>
     *   <li><b>{@code anchor} 等于本章标题</b> —— 批注直接锚在标题上的少数情况。</li>
     *   <li><b>都没有归属信息</b>（{@code sectionTitle} 与 {@code anchor} 都空）→
     *       视为通用批注，每章都给：宁可多给也不要漏掉数据获取要求。</li>
     * </ol>
     *
     * <p>🔴 <b>旧实现踩过的坑</b>：原来只有 {@code anchor.equals(标题)} 一条判据，
     * 而实测模板里批注锚的全是正文（「首段射孔管柱1：……」「4、射孔:用油管将…」），
     * 与标题（「一、基础数据」）永不相等 → 所有章节都走到「退回全量」分支 →
     * 44 条批注一条不落地塞进每一章，等于归属逻辑完全失效。
     * 所以下面**不再**用「本章一条都没匹配上就退回全量」这种兜底 ——
     * 有归属信息就该相信归属信息，退回全量只会把串味问题带回来。
     */
    private List<AnnotationInfo> pickAnnotationsFor(Section section, List<AnnotationInfo> annotations) {
        List<AnnotationInfo> out = new ArrayList<>();
        if (annotations == null || annotations.isEmpty()) return out;
        String title = section.getTitle() == null ? "" : section.getTitle().trim();
        // 本节点自己是几级、以及它所属的一级章节（可能为空）
        String ownTop = canonicalSectionTitle(title);
        String top = ownTop.isEmpty() ? topSectionOf(section) : ownTop;

        for (AnnotationInfo a : annotations) {
            if (a == null) continue;

            // ① 主路径：读取时算好的所属一级章节
            String sec = a.getSectionTitle() == null ? "" : a.getSectionTitle().trim();
            if (!sec.isEmpty()) {
                // 章节标题可能带编号差异（「三、压裂工程设计方案」vs 树里的同名节点），
                // 用「包含 + 双向」判定，避免因一个空格/编号形态漏配。
                if (sec.equals(title) || sec.contains(title) || title.contains(sec)) {
                    out.add(a);
                    continue;
                }
                // 🔴🔴 父子章节归属：按<b>段号区间</b>分配，不能无条件认领（2026-11-22 实测）
                //
                //    背景：模板只有 9 个 Heading1，「（2）分段射孔方案」「1、基本数据」
                //    这些子标题都是 Normal 段落；而批注的 sectionTitle 只写到一级
                //    （「三、压裂工程设计方案」）。父子标题永不相等，表格锚点因此
                //    一条都进不了子章节的提示词 → 模型不产表 → 模板表被清空。
                //
                //    ⚠️ 第一版修法是「凡归属本一级章节就全部认领」，实测立刻出新问题：
                //    「一、基础数据」下的 6 个章节（1、基本数据 / 套管数据 / 3、本区块渗透率
                //    / 4、邻井压裂及排采情况 / 5、历史措施情况）拿到的是<b>完全相同</b>的
                //    id=15/28/29 三条（锚点段 72 / 98）。于是本该无表的「3、本区块渗透率」
                //    也被要求输出「基本数据表 + 套管数据表」，模型造不出来，
                //    日志记成「模型未产出有效表」，排查时被误判成模型能力问题。
                //
                //    正确做法：批注有段号（paragraphIndex），章节也有段号。
                //    把一级章节下的所有子章节按段号排序，构成若干「段落区间」
                //    [本节段号, 下一节段号)，批注落在哪个区间就归哪一节。
                //    这样「基本数据表」只发给真正覆盖段 72 的那一节，
                //    其余子章节不再被硬塞一张不存在的表。
                String secCanon = canonicalSectionTitle(sec);
                boolean belongsToTop = sec.equals(top)
                        || (!secCanon.isEmpty() && secCanon.equals(top));
                if (!belongsToTop) continue;

                // 自己是父章节本身（一级标题）时，直接认领本一级章节下所有表格锚点：
                // 一级章节的正文就是这些子节的入口说明，让它统管不冲突。
                if (!ownTop.isEmpty()) {
                    out.add(a);
                    continue;
                }
                // 子章节：只有「批注段号落在本节的段落区间内」才认领
                if (ownsParagraph(section, a.getParagraphIndex(), annotations)) {
                    out.add(a);
                }
                continue;
            }

            // ② 次路径：批注直接锚在标题上
            String anchor = a.getAnchor() == null ? "" : a.getAnchor().trim();
            if (!anchor.isEmpty()) {
                if (anchor.equals(title)) {
                    out.add(a);
                }
                continue;
            }

            // ③ 完全无归属信息 → 通用批注，每章都给
            out.add(a);
        }

        return out;
    }

    /**
     * 判断一个段落序号是否落在 {@code section} 这一节的「段落区间」内。
     *
     * <p>区间定义：{@code [本节段号, 下一个兄弟节段号)}。下一个兄弟节取
     * {@code index > 本节 index} 的第一个章节（扁平列表按 body 顺序，天然是文档流顺序）。
     * 最后一节的上界取「文档末尾 + 一点余量」，用当前已知的最大段号近似，
     * 因为批注段号不会超过模板段落总数，而最后一节的段号必然 ≤ 任何后续批注段号的上界。
     *
     * <p>为什么必须做这一步：{@code sectionTitle} 只写到一级章节，不区分一级章节下的
     * 哪一子节。没有段号区间，父章节的每条表格锚点都会被所有子节各认领一遍，
     * 造成「本该无表的章节也被要求出表」——模型造不出来，就会记成模型失败。
     *
     * <p>返回 {@code false} 的情况还包括：段号缺失（{@code < 0}）或本节没有段号。
     * 那种情况下宁可<b>不</b>认领，也不要把表乱塞 —— 少一张表会被记成
     * 「待查」，多一张假表会污染产物，后者更难排查。
     */
    private boolean ownsParagraph(Section section, Integer paraIdx, List<AnnotationInfo> annotations) {
        if (section == null || paraIdx == null || paraIdx < 0) return false;
        int self = section.getParagraphIndex();
        if (self < 0) return false;

        // 🔴 不能依赖 lastFlatSections（SSE 把章节分发到不同线程，那里恒为 null）。
        //    改用「本节自己的段号 + 下一节段号」两段信息，二者都在 readDocumentStructure
        //    里固化到了 Section 对象上，随对象一起被带进各线程。
        int next = section.getNextSectionIndex();
        if (next >= 0) {
            return paraIdx >= self && paraIdx < next;
        }
        // 找不到下一节（自己就是最后一个章节）→ 上界开放
        return paraIdx >= self;
    }

    /**
     * 找出 {@code section} 所属的一级章节标题（形如「三、压裂工程设计方案」）。
     *
     * <p>做法：沿 {@code index} 向前回溯扁平列表，取<b>最近一个</b>
     * {@link #canonicalSectionTitle} 命中的标题。之所以不用
     * {@code section.getChildren()}：读文档结构那条链路产出的是<b>扁平列表</b>
     * （见 {@code readDocumentStructure} 的说明），父子关系没有回指指针。
     *
     * <p>回溯必须有上界：{@code lastFlatSections} 每章生成前都会整体重设，
     * 与当前 {@code Section} 是同一批对象，索引可直接对上。
     *
     * @return 空串表示自己就是一级章节、或找不到父章节
     */
    private String topSectionOf(Section section) {
        if (section == null) return "";
        // ① 优先用挂在 Section 上的结果（推荐路径，见 readDocumentStructure）
        String pinned = section.getTopSection();
        if (pinned != null && !pinned.isEmpty()) return pinned;
        // ② 兜底：沿扁平列表回溯（同线程调用时 lastFlatSections 有效）
        List<Section> flat = lastFlatSections.get();
        if (flat == null || flat.isEmpty()) return "";
        int idx = section.getIndex();
        if (idx <= 0 || idx >= flat.size()) return "";
        for (int i = idx - 1; i >= 0; i--) {
            Section s = flat.get(i);
            if (s == null) continue;
            String c = canonicalSectionTitle(s.getTitle());
            if (!c.isEmpty()) return c;   // 最近的（序号最大的）一级章节就是父章节
        }
        return "";
    }

    /**
     * 最近一次解析出的扁平章节列表（按 body 顺序）。
     *
     * <p>为什么不塞进 {@code Section} 之外的字段里：{@code Section} 是对外暴露的模型类，
     * 加太多辅助字段会被前端序列化出去，且历史调用点会读到 null。
     * 这里用线程内字段即可 —— 同线程的调用点（readDocumentStructure → pickAnnotationsFor）能读到。
     *
     * <p>🔴 注意（2026-11-22）：SSE 会把章节分发到<b>不同线程</b>，本字段在子线程里恒为 null，
     * 所以只能当兜底；主路径是 {@link Section#getTopSection()}。
     */
    private final ThreadLocal<List<Section>> lastFlatSections = new ThreadLocal<>();

    /**
     * 汇总批注里出现过的一级章节标题，供 Python 侧做「批注归章」的候选集。
     *
     * <p>为什么不传文档的完整章节树：归一化只需要知道「有哪些章」，用来把
     * 没有章节归属的批注（比如锚在表格里的那些）反推到一个章上。
     * 传完整树会把章节正文也带过去，白白增加请求体长度。
     */
    private List<String> collectSectionTitles(List<AnnotationInfo> annotations) {
        Set<String> set = new LinkedHashSet<>();
        if (annotations != null) {
            for (AnnotationInfo a : annotations) {
                if (a == null) continue;
                String s = a.getSectionTitle();
                if (s != null && !s.trim().isEmpty()) {
                    set.add(s.trim());
                }
            }
        }
        return new ArrayList<>(set);
    }

    /**
     * 去掉正文开头与章节标题重复的首行/首个标题片段（含常见 Markdown 井号前缀）。
     */
    private String stripLeadingTitle(String content, String title) {
        if (content == null || title == null || title.isEmpty()) {
            return content;
        }
        String t = title.trim();
        String[] lines = content.split("\n", -1);
        int i = 0;
        // 跳过开头的空行
        while (i < lines.length && lines[i].trim().isEmpty()) {
            i++;
        }
        if (i < lines.length) {
            // 归一化：去掉 Markdown 标题前缀与空白
            String head = lines[i].replaceFirst("^\\s*#+\\s*", "").trim();
            if (head.equals(t)) {
                // 删掉这一行（连同后面的空行），剩余内容左对齐
                StringBuilder sb = new StringBuilder();
                for (int k = i + 1; k < lines.length; k++) {
                    if (sb.length() == 0 && lines[k].trim().isEmpty()) {
                        continue;
                    }
                    sb.append(lines[k]);
                    if (k < lines.length - 1) {
                        sb.append("\n");
                    }
                }
                String rest = sb.toString().trim();
                return rest.isEmpty() ? content : rest;
            }
        }
        return content;
    }

    /**
     * 带重试的 LLM 生成。
     * 代理侧（e.cnpc.com.cn）在高并发/长文时偶发 504 GATEWAY_TIMEOUT，
     * 单次失败不应直接丢掉整章内容，这里重试最多 3 次（退避 2s / 5s）。
     *
     * <p>🔴🔴 2026-11-22 实测：除了「返回 null」，「<b>返回了但被截断</b>」也必须重试。
     * 日志里 46 次调用有 6 次 {@code status=incomplete}，其中 3 次 output_text 直接是空串、
     * 另外 3 次只有 300~800 字 —— 而 reasoning 却有 11,000~16,000 字。
     * 原因是 {@code max_output_tokens=8192} 被思考过程吃光（实测某次
     * {@code output_tokens=6460 / reasoning_tokens=6200}，正文只剩 260）。
     *
     * <p>判据（任一命中即视为截断）：
     * <ol>
     *   <li>{@code llmService.getLastFinishReason()} = incomplete/length/timeout</li>
     *   <li>正文里有<b>残缺的 Markdown 表格</b>：末尾一行以 {@code |} 开头但没闭合</li>
     * </ol>
     * 截断的产物绝不能静默交付 —— 用户看到的就是「表格只有表头没有数据」。
     */
    private String generateWithRetry(String prompt, String sectionTitle) {
        int maxAttempts = 3;
        long[] backoffMs = {2000L, 5000L};
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String content = llmService.generate(prompt);
            String finish = llmService.getLastFinishReason();
            boolean truncated = isTruncated(content, finish);
            if (content != null && !content.trim().isEmpty()) {
                if (!truncated) {
                    return content;
                }
                // 截断时保留这一份作为兜底（总比整章空白强），但继续重试要完整版
                if (attempt < maxAttempts) {
                    log.warn("章节 {} 第 {}/{} 次生成疑似被截断（finish={}，正文 {} 字），重试求完整版",
                            sectionTitle, attempt, maxAttempts, finish, content.length());
                    sleepQuietly(backoffMs[Math.min(attempt - 1, backoffMs.length - 1)]);
                    continue;
                }
                log.error("章节 {} 重试 {} 次仍被截断（finish={}），使用最后一次结果（{} 字），"
                        + "该章可能有表格缺数据行", sectionTitle, maxAttempts, finish, content.length());
                return content;
            }
            if (attempt < maxAttempts) {
                long wait = backoffMs[Math.min(attempt - 1, backoffMs.length - 1)];
                log.warn("章节 {} 第 {}/{} 次生成失败（finish={}），{}ms 后重试",
                        sectionTitle, attempt, maxAttempts, finish, wait);
                sleepQuietly(wait);
            }
        }
        return null;
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 这份正文是否「生成到一半被砍断」。
     *
     * <p>为什么不能只看 finish_reason：实测该网关把截断标成 {@code status=incomplete}
     * 但<b>也</b>发生过 status=completed 却没吐完表格尾行的情况。
     * 表格缺尾行对本文档是硬伤（解析出 1 行×N 列空壳表），必须单独判一次。
     *
     * <p>只判「最后一行」—— 中途出现的不闭合竖线可能是正文里的「|」符号，
     * 而截断一定发生在结尾。
     */
    private boolean isTruncated(String content, String finish) {
        if (finish != null) {
            String f = finish.toLowerCase(Locale.ROOT);
            if (f.contains("incomplete") || f.contains("length") || f.contains("timeout")) {
                return true;
            }
        }
        if (content == null || content.isEmpty()) return false;
        String[] lines = content.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String t = lines[i].trim();
            if (t.isEmpty()) continue;
            // 最后一条非空行：以 | 开头却没以 | 结尾 → 表格行被砍断
            if (t.startsWith("|") && !t.endsWith("|")) return true;
            break;
        }
        return false;
    }

    /**
     * 获取数据来源标签
     */
    private String getDataSourceLabel(String dataSource) {
        return switch (dataSource) {
            case "manual" -> "手动输入";
            case "api" -> "API接口";
            case "formula" -> "公式计算";
            case "history" -> "历史数据";
            case "pending" -> "待确认";
            default -> dataSource;
        };
    }

    /**
     * 生成新的Word文档
     */
    public byte[] generateDocument(MultipartFile sourceFile, List<AnnotationInfo> annotations) throws Exception {
        return generateDocument(sourceFile, annotations, null);
    }

    /**
     * @param wellName 目标井名，仅用于成品落盘时修正图题里的邻井井号
     *                 （见 {@code fillTemplateBody(..., wellName)} 的说明）。可为 null。
     */
    public byte[] generateDocument(MultipartFile sourceFile, List<AnnotationInfo> annotations,
                                   String wellName) throws Exception {
        // 🔴 2026-11-21 重写：旧实现在这里 new XWPFDocument() 新建了一个空文档，
        //    然后把每章内容逐行 createRun().setText(para) 写进去 —— 后果是
        //    **模板自带的 15 张表、14 张图、5 个 pict 全部丢失**，模型生成的
        //    Markdown 表格也被拍平成「A；B；C」文本行。用户拿到成品就是「一篇纯文字」，
        //    这正是「功能实际生成的全是文本」的根因（/generate 走的就是这个方法）。
        //
        //    现在改为：以**模板本身**为基底（保住表/图/样式/页眉页脚），
        //    走与 /generate/stream 完全相同的 fillTemplateBody 落盘逻辑，
        //    表格按 parseContentBlocks 还原成真正的 Word 表格。
        //    两条入口从此产出一致，不再「流式有表、非流式没表」。
        log.info("[非流式生成] 走模板填充链路（与 /generate/stream 同源），批注 {} 条",
                annotations == null ? 0 : annotations.size());

        // 0. 前端回传的批注缺 anchorType/anchorContext/anchorTableCols，也没有【输出形态】
        //    指令（见 ensureShapeDirectives 注释）。这里必须按模板重新补齐，
        //    否则提示词丢形态约束、产物批注也回写不出形态。
        annotations = ensureShapeDirectives(sourceFile, annotations);

        // 1. 读取章节结构并逐章生成内容
        //
        //    ⚠️ readDocumentStructure 返回的是**扁平列表**（按 body 顺序滚动累积，
        //    不是树），与 /generate/stream 拿到的完全是同一个东西 ——
        //    所以这里直接用，不要再去 flatten，否则会重复生成同一章节。
        List<Section> sections = readDocumentStructure(sourceFile);
        String documentContext = buildDocumentContext(sourceFile);
        log.info("[非流式生成] 共 {} 个章节节点", sections.size());

        for (Section section : sections) {
            try {
                String newContent = generateSectionContent(section, annotations, documentContext);
                if (newContent != null && !newContent.trim().isEmpty()) {
                    section.setContent(newContent);
                }
            } catch (Throwable e) {
                // 单章失败不能拖垮整篇：保留模板原文，继续生成其余章节
                log.warn("[非流式生成] 章节「{}」生成失败，保留原文: {}",
                        section.getTitle(), e.getMessage());
            }
        }

        // 2. 以模板为基底填充正文（表格/图片/样式全部保留）
        return fillTemplateBody(sourceFile, sections, annotations, wellName);
    }

    // 🔴 已删除 addSectionToDocument()（2026-11-21）。
    //
    //    它原是 /generate 的落盘实现：new XWPFDocument() 建空文档 →
    //    每行 createRun().setText()。这就是「功能里生成的文档全是文本、没有表格和图片」
    //    的直接原因 —— 模板 15 张表 / 14 张图 / 5 个 pict 全部丢失，
    //    模型输出的 Markdown 表格也被拍平成「A；B；C」。
    //
    //    现在 /generate 与 /generate/stream 统一走 fillTemplateBody()。
    //    特意删掉而不是留着：留着就一定会有人再调它，那个「纯文本产物」的坑会重现。
    //    历史注释处（stripLeadingTitle 附近）提到过它，仅作历史记录，不再指向真实代码。

    /**
     * 构建文档上下文。
     *
     * <p>🔴 2026-11-22：旧实现只给「文档名称 + 段落数量」，等于什么上下文都没给。
     * 实测后果：模型不知道这本设计依据的是什么、邻井是哪几口、套管什么规格，
     * 于是每一章都退化成「执行现行有效的国家、行业、企业标准…」这类放之四海皆准的套话。
     * 产物第十一章（设计执行的标准）写了 17 段纯套话，而范本这一章正文是 **0 段**，
     * 只有一张 21 行的标准清单表 —— 用户一眼就能看出「写了很多但什么都没说」。
     *
     * <p>现在从模板正文里抽「可核验的硬事实」喂给模型：
     * 井名、区块、层位、井深、套管程序、邻井井号清单、图表清单、章节目录。
     * 这些都是模板自带的元信息（不是上一口井的施工数据），不属于「不得抄用」的范围，
     * 反而正是模型写「本井采用 φ139.7mm 套管…」这类实质句子所必需的锚点。
     *
     * <p>控制总长 ≤ 1200 字：太长会挤掉批注的位置，也会让模型开始复述上下文。
     */
    private String buildDocumentContext(MultipartFile file) throws Exception {
        StringBuilder context = new StringBuilder();
        context.append("文档名称: ").append(file.getOriginalFilename()).append("\n");

        try (InputStream is = file.getInputStream();
             XWPFDocument document = new XWPFDocument(is)) {
            context.append("段落数量: ").append(document.getParagraphs().size()).append("\n");

            // ---- ① 章节目录（模型据此知道自己这一章在整本设计里的位置）----
            //     ⚠️ 这里不能用 readDocumentStructure(file) —— 它内部会再 open 一次
            //     file.getInputStream()，MultipartFile 的流不保证可重复读
            //     （实测部分容器实现第二次 getInputStream() 直接返回空流）。
            //     所以就地扫一遍 getBodyElements()，判据与 readDocumentStructure 同一套。
            try {
                StringBuilder toc = new StringBuilder();
                for (IBodyElement element : document.getBodyElements()) {
                    if (!(element instanceof XWPFParagraph)) continue;
                    XWPFParagraph p = (XWPFParagraph) element;
                    String t;
                    try {
                        t = p.getText();
                    } catch (Throwable orphan) {
                        continue;
                    }
                    if (t == null || t.trim().isEmpty()) continue;
                    if (t.trim().length() > 40) continue;   // 章节标题不会这么长
                    if (getHeadingLevel(p) != 1) continue;  // 只收一级章节，避免目录爆炸
                    toc.append(t.trim()).append("；");
                    if (toc.length() > 420) { toc.append("…"); break; }
                }
                if (toc.length() > 0) {
                    context.append("章节结构: ").append(toc).append("\n");
                }
            } catch (Throwable e) {
                log.debug("构建上下文时读取章节目录失败（忽略）：{}", e.toString());
            }

            // ---- ② 从正文/表格里抽硬事实 ----
            String facts = extractKeyFacts(document);
            if (!facts.isEmpty()) {
                context.append("已知基础信息（来自模板，可作为行文依据）:\n").append(facts);
            }

            // ---- ③ 井筒/储层事实（用户指示：从压裂地质设计中提取）----
            //     范本里「D116mm×2.5m 通井规」「试压70MPa/限压58MPa」这类数值，
            //     都是设计人从《压裂地质设计》的井身结构与套管强度里读出来的，
            //     不是凭空的经验值。不把这批事实喂进去，模型只能写套话。
            String geo = extractGeoDesignFacts(document);
            if (!geo.isEmpty()) {
                // 🔴 2026-11-22（第六轮）：标签里**不能出现「可直接用于行文推导」这种祈使句**。
                //    上一版是「井筒与储层事实（决定工艺参数，可直接用于行文推导）:」，
                //    模型把括号里那半句原样复述成了正文（实测 P089）。
                //    标签只陈述「这是什么」，不陈述「你该拿它干什么」——
                //    该干什么放在提示词的编号条目里说（见 buildPrompt 的取值依据段）。
                context.append("井筒与储层参数:\n").append(geo);
            }
        }

        String out = context.toString();
        // 硬截断：上下文不是正文，超长只会稀释批注的权重。
        // 2026-11-22 从 1600 提到 2400 —— 加了「井筒与储层事实」这一段（地质设计提取），
        // 套管 3 层 × 8 个属性 + 储层 10 项刚好占 900~1100 字，1600 会把它截断。
        if (out.length() > 2400) out = out.substring(0, 2400) + "…\n";
        return out;
    }

    /**
     * 从<b>压裂地质设计</b>（源文档）中提取「工程设计要用的硬事实」。
     *
     * <p>🔴 2026-11-22 用户明确指示：「从压裂地质设计中提取」。
     *
     * <p>背景：范本（长平39-4，甲方实际在用的合格设计）里那些真正能指导施工的数值 ——
     * 「D116mm×2.5m 橄榄形通井规」「洗井排量大于 600L/min」「管线及井口试压 70MPa、
     * 限压 58MPa」—— 都不在数据库里，而是来自设计人对上一级《压裂地质设计》的读取：
     * 套管内径决定了通井规外径，套管钢级/壁厚/抗内压强度决定了限压
     * （范本原话：「本井产层采用外径 139.7mm、壁厚 7.72mm 的 P110 套管，
     * 抗内压强度 73.3MPa，光套管压裂时施工限压 73.3×80%=58MPa」）。
     *
     * <p>所以这里把地质设计里的**井筒与储层事实**抽出来，作为 `documentContext`
     * 喂给每一章的提示词。模型拿到「外径 139.7 / 壁厚 7.72 / P110 / 抗内压 73.3MPa」
     * 之后，才有可能写出「限压 58MPa」这种真正有用的结论，
     * 而不是继续写「执行现行有效的国家、行业、企业标准」这类零信息套话。
     *
     * <p><b>抽取策略</b>：不做全文 LLM 摘要（慢且不可控），改用「键名命中 + 值抽取」：
     * 遍历段落与表格，凡是以已知键名（套管内径/壁厚/钢级/抗内压/破裂压力/地应力…）
     * 开头的行，取其后的值。命中即收，抽不到就不写那一行 —— 与「留空规则」一致。
     *
     * @return 事实清单（每行一个「键: 值」），抽不到任何东西时返回空串
     */
    private String extractGeoDesignFacts(XWPFDocument doc) {
        if (doc == null) return "";

        // 键名 → 归一化标签。顺序有意义：先精确的长键，避免被短键抢先命中。
        String[][] KEYS = {
                {"技术套管内径", "技术套管内径"}, {"生产套管内径", "生产套管内径"},
                {"表层套管内径", "表层套管内径"},
                {"技术套管外径", "技术套管外径"}, {"生产套管外径", "生产套管外径"},
                {"表层套管外径", "表层套管外径"},
                {"技术套管壁厚", "技术套管壁厚"}, {"生产套管壁厚", "生产套管壁厚"},
                {"表层套管壁厚", "表层套管壁厚"},
                {"技术套管钢级", "技术套管钢级"}, {"生产套管钢级", "生产套管钢级"},
                {"表层套管钢级", "表层套管钢级"},
                {"套管抗内压强度", "套管抗内压强度"}, {"抗内压强度", "套管抗内压强度"},
                {"套管抗外挤", "套管抗外挤强度"}, {"抗外挤强度", "套管抗外挤强度"},
                {"套管抗拉强度", "套管抗拉强度"},
                {"套管程序", "套管程序"}, {"套管组合", "套管组合"},
                {"完钻井深", "完钻井深"}, {"完井方式", "完井方式"},
                {"人工井底", "人工井底"}, {"水泥返高", "水泥返高"},
                {"造斜点", "造斜点"}, {"靶点", "靶点"},
                {"水平段", "水平段井段"}, {"水平井段", "水平段井段"},
                {"目的层", "目的层"}, {"层位", "层位"}, {"煤层", "目的层"},
                {"储层埋深", "储层埋深"}, {"储层中部垂深", "储层中部垂深"},
                {"储层厚度", "储层厚度"}, {"有效厚度", "有效厚度"},
                {"孔隙度", "孔隙度"}, {"渗透率", "渗透率"}, {"含气饱和度", "含气饱和度"},
                {"地层压力", "地层压力"}, {"地层压力系数", "地层压力系数"},
                {"储层温度", "储层温度"}, {"地层温度", "储层温度"},
                {"最小水平主应力", "最小水平主应力"}, {"最大水平主应力", "最大水平主应力"},
                {"垂向应力", "垂向应力"}, {"地应力", "地应力"},
                {"弹性模量", "弹性模量"}, {"泊松比", "泊松比"},
                {"煤岩密度", "煤岩密度"}, {"灰分", "灰分"},
                {"天然裂缝", "天然裂缝发育情况"},
                {"含气量", "含气量"}, {"解吸压力", "解吸压力"},
                {"压裂目的层", "压裂目的层"}, {"压裂层段", "压裂层段"},
                {"射孔井段", "射孔井段"}, {"射孔方式", "射孔方式"},
                {"射孔枪", "射孔枪型"}, {"射孔弹", "射孔弹型"},
                {"孔密", "孔密"}, {"相位", "相位"},
                {"固井质量", "固井质量"}, {"试压", "套管试压"},
                {"井口装置", "井口装置"},
        };

        java.util.LinkedHashMap<String, String> facts = new java.util.LinkedHashMap<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        // ---- ① 段落里「键：值」形态 ----
        try {
            for (XWPFParagraph p : doc.getParagraphs()) {
                String t;
                try {
                    t = p.getText();
                } catch (Throwable orphan) {
                    continue;   // CTP 已脱离 body
                }
                if (t == null) continue;
                collectFactLine(t.trim(), KEYS, facts, seen);
                if (facts.size() >= 40) break;
            }
        } catch (Throwable e) {
            log.debug("抽取地质设计段落失败：{}", e.toString());
        }

        // ---- ② 表格里「键 | 值」形态（基本数据表、套管数据表多数是两列表）----
        try {
            for (XWPFTable tb : doc.getTables()) {
                if (tb == null) continue;
                List<XWPFTableRow> rows;
                try {
                    rows = tb.getRows();
                } catch (Throwable e) {
                    continue;
                }
                if (rows == null) continue;
                for (XWPFTableRow row : rows) {
                    List<XWPFTableCell> cells;
                    try {
                        cells = row.getTableCells();
                    } catch (Throwable e) {
                        continue;
                    }
                    if (cells == null || cells.size() < 2) continue;
                    String k = safeCellText(cells.get(0));
                    String v = safeCellText(cells.get(1));
                    if (k.isEmpty() || v.isEmpty() || v.length() > 60) continue;
                    collectFactLine(k + "：" + v, KEYS, facts, seen);
                    if (facts.size() >= 40) break;
                }
                if (facts.size() >= 40) break;
            }
        } catch (Throwable e) {
            log.debug("抽取地质设计表格失败：{}", e.toString());
        }

        if (facts.isEmpty()) return "";

        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : facts.entrySet()) {
            sb.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append("\n");
            if (sb.length() > 900) break;
        }
        log.info("从地质设计中抽取到 {} 条井筒/储层事实（用于生成上下文）", facts.size());
        return sb.toString();
    }

    /** 单元格安全取文本（orphan 单元格会抛 XmlValueDisconnectedException） */
    private String safeCellText(XWPFTableCell cell) {
        if (cell == null) return "";
        try {
            String v = cell.getText();
            return v == null ? "" : v.replaceAll("\\s+", " ").trim();
        } catch (Throwable e) {
            return "";
        }
    }

    /**
     * 从一行文本里识别「键：值」，命中 KEYS 就收进 facts。
     * 一行只收第一个命中键（避免「套管程序：表层…技术…生产…」被重复计数）。
     */
    private void collectFactLine(String line, String[][] keys,
                                 java.util.LinkedHashMap<String, String> facts,
                                 java.util.Set<String> seen) {
        if (line == null) return;
        String s = line.trim();
        if (s.isEmpty() || s.length() > 120) return;   // 长句是正文，不是字段

        for (String[] kv : keys) {
            String key = kv[0];
            String label = kv[1];
            if (seen.contains(label)) continue;
            int idx = s.indexOf(key);
            if (idx < 0) continue;

            String rest = s.substring(idx + key.length());
            // 值必须紧跟分隔符（冒号/等号/空格 + 数字），否则是「套管程序」这类正文提法
            rest = rest.replaceAll("^[：:＝=\\s]+", "");
            if (rest.isEmpty()) continue;

            // 截到下一个「键：」之前（同一行可能挤了多个字段）
            String value = rest;
            int cut = value.length();
            for (String[] other : keys) {
                if (other[0].equals(key)) continue;
                int p2 = value.indexOf(other[0]);
                if (p2 > 0 && p2 < cut) cut = p2;
            }
            value = value.substring(0, cut);
            value = value.replaceAll("[，,；;。\\s]+$", "").trim();
            if (value.isEmpty() || value.length() > 50) continue;
            // 纯描述性动词开头 → 不是值
            if (value.matches("^(应|须|需|要|禁止|不得|按照|依据|执行).*")) continue;

            facts.put(label, value);
            seen.add(label);
            return;   // 一行只收一个键
        }
    }

    /**
     * 从模板里抽取「可核验的硬事实」：井名、区块、层位、井深、套管、邻井井号。
     *
     * <p>只抽「标识类」信息，不抽任何施工参数数值 —— 施工参数是上一口井的实测值，
     * 抽出来就是给模型递抄袭的梯子（上一轮已经踩过：试井渗透率、安13-11 井组的
     * 压裂参数全部原样出现在产物里）。
     */
    private String extractKeyFacts(XWPFDocument doc) {
        StringBuilder sb = new StringBuilder();

        java.util.List<String> allLines = new ArrayList<>();
        try {
            for (XWPFParagraph p : doc.getParagraphs()) {
                String t;
                try {
                    t = p.getText();
                } catch (Throwable orphan) {
                    continue;   // CTP 已脱离 body，getText() 会抛 XmlValueDisconnectedException
                }
                if (t != null && !t.trim().isEmpty()) allLines.add(t.trim());
            }
        } catch (Throwable e) {
            log.debug("抽取段落失败：{}", e.toString());
        }

        // ---- 井名：优先「XX井」形态，取出现次数最多的且不等于「目标井」占位 ----
        java.util.Map<String, Integer> wellVotes = new java.util.LinkedHashMap<>();
        java.util.regex.Pattern wellPat = java.util.regex.Pattern.compile(
                "[\\u4e00-\\u9fa5A-Za-z0-9]{1,10}?-?[0-9]+(?:-[0-9]+)*平?[0-9]*井?");
        java.util.regex.Pattern solidWell = java.util.regex.Pattern.compile(
                "^([\\u4e00-\\u9fa5]{1,3}[0-9]+(?:-[0-9]+)*平?[0-9]*)井?$");
        for (int i = 0; i < Math.min(allLines.size(), 60); i++) {
            String line = allLines.get(i);
            if (line.length() > 40) continue;
            String cand = line.replaceAll("\\s+", "");
            java.util.regex.Matcher m = solidWell.matcher(cand);
            if (m.matches()) {
                String w = m.group(1);
                wellVotes.merge(w, 1, Integer::sum);
            }
        }
        if (!wellVotes.isEmpty()) {
            List<java.util.Map.Entry<String, Integer>> list = new ArrayList<>(wellVotes.entrySet());
            list.sort((a, b) -> b.getValue() - a.getValue());
            sb.append("井名: ").append(list.get(0).getKey()).append("\n");
        }

        // ---- 区块 / 层位 / 地理位置：按前缀关键字抓 ----
        String[][] keys = {
                {"区块", "区块"}, {"构造位置", "构造位置"}, {"地理位置", "地理位置"},
                {"目的层", "目的层"}, {"层位", "层位"}, {"井别", "井别"}, {"井   别", "井别"},
        };
        int grabbed = 0;
        for (int i = 0; i < allLines.size() && grabbed < 6; i++) {
            String line = allLines.get(i);
            if (line.length() > 60) continue;
            for (String[] kv : keys) {
                if (line.startsWith(kv[0])) {
                    String v = line.substring(kv[0].length()).replaceAll("^[：:\\s]+", "").trim();
                    if (!v.isEmpty() && v.length() <= 40) {
                        sb.append(kv[1]).append(": ").append(v).append("\n");
                        grabbed++;
                    }
                    break;
                }
            }
        }

        // ---- 邻井井号清单：从「含多口井号」的表头/说明句里抽 ----
        java.util.LinkedHashSet<String> neighbours = new java.util.LinkedHashSet<>();
        for (String line : allLines) {
            if (line.length() > 200) continue;
            if (!(line.contains("邻井") || line.contains("井组") || line.contains("相邻"))) continue;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("[\\u4e00-\\u9fa5]{1,3}[0-9]+(?:-[0-9]+)*(?:[A-Za-z0-9]*)")
                    .matcher(line);
            while (m.find() && neighbours.size() < 12) {
                String w = m.group();
                if (w.length() >= 3) neighbours.add(w);
            }
            if (neighbours.size() >= 12) break;
        }
        if (!neighbours.isEmpty()) {
            sb.append("文中提到的邻井/井组井号: ")
              .append(String.join("、", neighbours)).append("\n");
        }

        // ---- 套管：从表格里抓「外径 + 钢级」这类可核验标识（不带入施工参数）----
        try {
            StringBuilder casing = new StringBuilder();
            for (XWPFTable t : doc.getTables()) {
                if (t == null) continue;
                String head;
                try {
                    List<XWPFTableRow> rows = t.getRows();
                    if (rows == null || rows.isEmpty()) continue;
                    head = rows.get(0).getTableCells() == null ? ""
                            : rows.get(0).getCell(0) == null ? "" : String.valueOf(rows.get(0).getCell(0).getText());
                } catch (Throwable e) {
                    continue;
                }
                if (head == null) continue;
                boolean looksCasing = head.contains("类别") || head.contains("外径") || head.contains("钢级");
                if (!looksCasing) continue;
                List<XWPFTableRow> rows = t.getRows();
                for (int ri = 1; ri < Math.min(rows.size(), 6); ri++) {
                    XWPFTableRow row = rows.get(ri);
                    StringBuilder cells = new StringBuilder();
                    List<XWPFTableCell> tcs;
                    try {
                        tcs = row.getTableCells();
                    } catch (Throwable e) {
                        continue;
                    }
                    if (tcs == null) continue;
                    for (XWPFTableCell c : tcs) {
                        String v;
                        try { v = c.getText(); } catch (Throwable orphan) { v = ""; }
                        cells.append(v == null ? "" : v.trim()).append(" | ");
                    }
                    if (cells.length() > 4) {
                        casing.append("  ").append(cells).append("\n");
                        if (casing.length() > 300) break;
                    }
                }
                if (casing.length() > 0) break;
            }
            if (casing.length() > 0) {
                sb.append("套管数据（表内原有行，仅作规格参照）:\n").append(casing);
            }
        } catch (Throwable e) {
            log.debug("抽取套管信息失败：{}", e.toString());
        }

        return sb.toString();
    }

    /**
     * 保存批注数据获取方式
     */
    public void saveAnnotationData(Map<String, Object> data) {
        String fileName = (String) data.getOrDefault("fileName", "");
        List<Map<String, Object>> annotationsList = (List<Map<String, Object>>) data.get("annotations");

        Map<String, Object> record = new HashMap<>();
        record.put("id", idCounter++);
        record.put("fileName", fileName);
        record.put("annotations", annotationsList);
        record.put("saveTime", System.currentTimeMillis());
        record.put("status", "saved");

        annotationRecords.add(record);
        log.info("保存批注数据成功，共 {} 条", annotationsList != null ? annotationsList.size() : 0);
    }

    /**
     * 获取批注记录列表
     */
    public List<Map<String, Object>> getRecords(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return new ArrayList<>(annotationRecords);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> record : annotationRecords) {
            if (fileName.equals(record.get("fileName"))) {
                result.add(record);
            }
        }
        return result;
    }

    /**
     * 删除批注记录
     */
    public void deleteRecord(Long id) {
        annotationRecords.removeIf(record -> id.equals(record.get("id")));
        log.info("删除批注记录: id={}", id);
    }

    /**
     * 读取文档内容并转换为HTML格式
     */
    /**
     * 读取文档内容并转换为HTML格式（兼容旧调用：不做井号筛选）
     */
    public DocumentContent readDocumentContent(MultipartFile file) throws Exception {
        return readDocumentContent(file, null);
    }

    /**
     * 读取文档内容并转换为HTML格式。
     *
     * @param wellName 目标井名；非空时对表格做「按井号筛选」——
     *                 行式布局保留该井所在行，转置布局保留该井所在列；为空则原样整表输出。
     */
    public DocumentContent readDocumentContent(MultipartFile file, String wellName) throws Exception {
        DocumentContent content = new DocumentContent();
        content.setFileName(file.getOriginalFilename());

        StringBuilder html = new StringBuilder();
        List<AnnotationMarker> markers = new ArrayList<>();

        try (InputStream is = file.getInputStream();
             XWPFDocument document = new XWPFDocument(is)) {

            // 读取批注
            XWPFComment[] commentsArray = document.getComments();
            Map<String, String> commentMap = new HashMap<>();
            if (commentsArray != null) {
                for (XWPFComment comment : commentsArray) {
                    // 使用批注ID作为key
                    String commentId = comment.getId();
                    commentMap.put(commentId, comment.getText());
                }
            }

            int annotationIndex = 0;
            for (IBodyElement element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph) {
                    XWPFParagraph paragraph = (XWPFParagraph) element;
                    String text = paragraph.getText().trim();

                    if (text.isEmpty()) continue;

                    // 检查段落样式
                    String style = paragraph.getStyle();
                    int headingLevel = getHeadingLevel(paragraph);

                    // 开始标签
                    String tag = "p";
                    String className = "";
                    if (headingLevel == 1) {
                        tag = "h1";
                        className = "heading-1";
                    } else if (headingLevel == 2) {
                        tag = "h2";
                        className = "heading-2";
                    } else if (headingLevel == 3) {
                        tag = "h3";
                        className = "heading-3";
                    }

                    html.append("<").append(tag);
                    if (!className.isEmpty()) {
                        html.append(" class=\"").append(className).append("\"");
                    }
                    html.append(">");

                    // 处理段落中的批注
                    // 通过遍历runs并检查XML来检测批注引用
                    boolean hasRuns = !paragraph.getRuns().isEmpty();
                    boolean hasComment = false;

                    if (hasRuns) {
                        // 预扫描：检查段落中是否有批注
                        for (XWPFRun run : paragraph.getRuns()) {
                            try {
                                org.apache.xmlbeans.XmlObject xmlObj = run.getCTR();
                                if (xmlObj != null) {
                                    String runXml = xmlObj.xmlText();
                                    if (runXml != null && runXml.contains("commentRangeStart")) {
                                        hasComment = true;
                                        break;
                                    }
                                }
                            } catch (Exception e) {
                                // 忽略XML解析错误
                            }
                        }
                    }

                    if (hasComment) {
                        // 逐个处理run，处理批注标记
                        Set<String> processedIds = new HashSet<>();
                        for (XWPFRun run : paragraph.getRuns()) {
                            String runText = run.getText(0);
                            if (runText == null || runText.isEmpty()) continue;

                            // 检查当前run的XML是否包含批注引用
                            try {
                                org.apache.xmlbeans.XmlObject xmlObj = run.getCTR();
                                if (xmlObj != null) {
                                    String runXml = xmlObj.xmlText();
                                    if (runXml != null && runXml.contains("commentRangeStart")) {
                                        // 使用更宽松的正则表达式来匹配批注ID
                                        Pattern commentPattern = Pattern.compile("commentRangeStart[^>]*id=\"(\\d+)\"");
                                        Matcher runMatcher = commentPattern.matcher(runXml);
                                        while (runMatcher.find()) {
                                            String commentId = runMatcher.group(1);
                                            // 避免重复处理同一个批注
                                            if (processedIds.contains(commentId)) continue;
                                            processedIds.add(commentId);

                                            String commentText = commentMap.get(commentId);
                                            if (commentText != null && !commentText.isEmpty()) {
                                                // 创建批注标记
                                                AnnotationMarker marker = new AnnotationMarker();
                                                marker.setIndex(annotationIndex);
                                                marker.setText(commentText);
                                                marker.setDataSource("api"); // 默认设置为API
                                                marker.setDataQuery(generateQueryFromComment(commentText));
                                                markers.add(marker);

                                                html.append("<span class=\"annotation-tag tag-api\" data-index=\"")
                                                   .append(annotationIndex)
                                                   .append("\" data-comment=\"")
                                                   .append(escapeHtml(commentText))
                                                   .append("\">API数据</span>");
                                                annotationIndex++;
                                            }
                                        }
                                    }
                                }
                            } catch (Exception e) {
                                // 忽略XML解析错误
                            }

                            html.append(escapeHtml(runText));
                        }
                    } else {
                        // 没有批注，直接输出段落文本
                        html.append(escapeHtml(text));
                    }

                    html.append("</").append(tag).append(">\n");

                } else if (element instanceof XWPFTable) {
                    // 处理表格：解析纵向合并(vMerge)/横向合并(gridSpan)，构建规整网格，
                    // 并按 wellName 做「按井号筛选」（行式保留命中行 / 转置保留命中列）。
                    XWPFTable table = (XWPFTable) element;
                    List<List<String>> grid = buildTableGrid(table);
                    List<Boolean> headerRows = detectHeaderRows(table, grid);
                    boolean[] mergedRowFlags = buildMergedRowFlags(table);  // 纵向合并续行标记

                    List<Integer> keepRows = null;
                    boolean[] keepCols = null;
                    if (wellName != null && !wellName.trim().isEmpty()) {
                        WellFilterResult fr = filterTableByWell(grid, headerRows, mergedRowFlags, wellName.trim());
                        keepRows = fr.keepRows;
                        keepCols = fr.keepCols;
                        if (fr.filtered) {
                            log.info("表格按井号筛选: well={}, rows={}, cols={}, 保留行={}, 保留列={}",
                                    wellName, grid.size(),
                                    grid.isEmpty() ? 0 : grid.get(0).size(),
                                    keepRows == null ? "全部" : keepRows.size(),
                                    keepCols == null ? "全部" : countTrue(keepCols));
                        }
                    }

                    html.append("<table class=\"content-table\">\n");
                    for (int i = 0; i < grid.size(); i++) {
                        if (keepRows != null && !keepRows.contains(i)) continue;
                        List<String> cells = grid.get(i);
                        boolean isHeader = i < headerRows.size() && headerRows.get(i);
                        // 纵向合并续行：井号列若继承自上方 restart，则该行仍归属同一口井
                        html.append("<tr").append(mergedRowFlags[i] ? " class=\"merged-row\"" : "").append(">");
                        for (int c = 0; c < cells.size(); c++) {
                            if (keepCols != null && !keepCols[c]) continue;
                            String cellText = cells.get(c);
                            html.append("<").append(isHeader ? "th" : "td").append(">")
                                .append(escapeHtml(cellText))
                                .append("</").append(isHeader ? "th" : "td").append(">");
                        }
                        html.append("</tr>\n");
                    }
                    html.append("</table>\n");
                }
            }

            content.setHtml(html.toString());
            content.setMarkers(markers);
            content.setAnnotationCount(markers.size());

            log.info("文档 {} 转换为HTML成功，{} 个字符，{} 个批注",
                    file.getOriginalFilename(), html.length(), markers.size());
        }

        return content;
    }

    // ==================== 表格解析与「按井号筛选」====================

    /**
     * 表格筛选结果。
     * keepRows == null 表示保留全部行；keepCols == null 表示保留全部列。
     */
    private static class WellFilterResult {
        boolean filtered = false;      // 是否真的做了筛选（false 时 keepRows/keepCols 均为 null）
        List<Integer> keepRows = null;
        boolean[] keepCols = null;
    }

    private static int countTrue(boolean[] arr) {
        int n = 0;
        for (boolean b : arr) if (b) n++;
        return n;
    }

    /**
     * 把 POI 表格解析为规整的二维网格（List&lt;行 → List&lt;列&gt;），正确处理：
     * <ul>
     *   <li><b>纵向合并 vMerge</b>：val=restart 的单元格在后续 continue 行中向上继承其文本；</li>
     *   <li><b>横向合并 gridSpan</b>：跨列单元格补空格，保证各行列数对齐；</li>
     * </ul>
     * 网格中空白续单元格会被填上 restart 行的值，便于后续按井号判断"这几行属于哪口井"。
     */
    private List<List<String>> buildTableGrid(XWPFTable table) {
        int rowCount = table.getNumberOfRows();
        List<List<String>> raw = new ArrayList<>();
        // 每列的 vMerge 状态：restart 后的行用其 restart 行号记录来源
        Map<Integer, String> vMergeCarry = new HashMap<>();

        for (int r = 0; r < rowCount; r++) {
            XWPFTableRow row = table.getRow(r);
            List<String> cells = new ArrayList<>();
            int col = 0;
            List<XWPFTableCell> tableCells = row.getTableCells();
            for (int ci = 0; ci < tableCells.size(); ci++) {
                XWPFTableCell cell = tableCells.get(ci);
                String text = normalizeCellText(cell.getText());
                int span = getGridSpan(cell);
                String vState = getVMergeState(cell);   // "restart" / "continue" / ""

                if ("continue".equals(vState)) {
                    // 纵向合并的续单元格：向上继承 restart 的值
                    String carried = vMergeCarry.get(col);
                    if (carried != null) text = carried;
                } else if ("restart".equals(vState)) {
                    // 纵向合并起始：记录值，供后续 continue 行继承
                    vMergeCarry.put(col, text);
                } else {
                    // 非合并单元格：清掉该列残留的 carry
                    vMergeCarry.remove(col);
                }

                // 横向合并：第 1 列放文本，其余 span-1 列继承同一文本
                // （横向合并意味着"一个值覆盖多列"，转置表里这两列属于同一口井，
                //   因此把值复制到跨列的各列，避免目标井列取到空值）
                cells.add(text);
                for (int s = 1; s < span; s++) cells.add(text);
                col += span;
            }
            raw.add(cells);
        }

        // 补齐列数（不同行可能因 gridSpan 造成长度不一致）
        int maxCols = 0;
        for (List<String> row : raw) maxCols = Math.max(maxCols, row.size());
        for (List<String> row : raw) {
            while (row.size() < maxCols) row.add("");
        }
        return raw;
    }

    /**
     * 判断每行是否为表头行：优先用 <w:tblHeader/> 标记，退化时用「首行且单元格非纯数字」。
     */
    private List<Boolean> detectHeaderRows(XWPFTable table, List<List<String>> grid) {
        List<Boolean> flags = new ArrayList<>();
        boolean anyTblHeader = false;
        for (int r = 0; r < table.getNumberOfRows(); r++) {
            boolean h = hasRowTblHeader(table.getRow(r));
            if (h) anyTblHeader = true;
            flags.add(h);
        }
        // 无显式 tblHeader 标记时，退回"第 0 行是表头"，但要排除"第 0 行明显是数据行"的情况
        if (!anyTblHeader && !grid.isEmpty()) {
            List<String> first = grid.get(0);
            boolean looksLikeData = !first.isEmpty() && !first.get(0).isEmpty()
                    && first.get(0).matches(".*[\\u4e00-\\u9fa5].*")
                    && first.size() >= 2;
            // 若首列是"地理位置/构造位置"这类键值行，则不视为表头
            if (first.size() > 0 && isKeyValueRowLabel(first.get(0))) looksLikeData = false;
            flags.set(0, looksLikeData);
        }
        return flags;
    }

    /** 行标签是否像"键值型"行（如 地理位置 / 构造位置 / 井 名 / 开钻日期），这类行不是表头 */
    private boolean isKeyValueRowLabel(String s) {
        if (s == null) return false;
        String t = s.replaceAll("\\s+", "");
        return t.matches("^(地理位置|构造位置|井别|目的层|井名|井号|开钻日期|完钻日期|完钻井深.*|"
                + "套管下深.*|水泥返深.*|联入.*|煤层段进尺.*|纯煤进尺.*|最大井斜.*|井底.*)$");
    }

    /** 标记「纵向合并续行」：该行至少有一个 continue 单元格（用于前端弱化显示/归属判断） */
    private boolean[] buildMergedRowFlags(XWPFTable table) {
        int n = table.getNumberOfRows();
        boolean[] flags = new boolean[n];
        for (int r = 0; r < n; r++) {
            for (XWPFTableCell cell : table.getRow(r).getTableCells()) {
                if ("continue".equals(getVMergeState(cell))) { flags[r] = true; break; }
            }
        }
        return flags;
    }

    /** 读取单元格 gridSpan（横向合并列数），默认 1 */
    private int getGridSpan(XWPFTableCell cell) {
        try {
            String xml = cell.getCTTc().xmlText();
            Matcher m = Pattern.compile("<w:gridSpan[^>]*w:val=\"(\\d+)\"").matcher(xml);
            if (m.find()) return Math.max(1, Integer.parseInt(m.group(1)));
        } catch (Exception ignore) { }
        return 1;
    }

    /** 读取单元格 vMerge 状态：restart / continue / ""（无合并） */
    private String getVMergeState(XWPFTableCell cell) {
        try {
            String xml = cell.getCTTc().xmlText();
            if (xml.contains("<w:vMerge")) {
                Matcher m = Pattern.compile("<w:vMerge[^>]*w:val=\"(restart|continue)\"").matcher(xml);
                if (m.find()) return m.group(1);
                // <w:vMerge/> 无 val 等价于 continue
                return "continue";
            }
        } catch (Exception ignore) { }
        return "";
    }

    /** 行是否带 <w:tblHeader/> 标记 */
    private boolean hasRowTblHeader(XWPFTableRow row) {
        try {
            return row.getCtRow().xmlText().contains("tblHeader");
        } catch (Exception e) {
            return false;
        }
    }

    /** 单元格文本归一化：去不可见字符、统一空白 */
    private String normalizeCellText(String s) {
        if (s == null) return "";
        return s.replace("\u00A0", " ").replace("\u3000", " ")
                .replaceAll("[\\r\\n\\t]+", " ").trim();
    }

    /**
     * 修复 multipart 文本字段的「乱码」问题（尽力而为）。
     *
     * <p>背景：Tomcat 默认把 multipart 的普通文本字段按 ISO-8859-1 解码，
     * 前端在 FormData 里传的 UTF-8 中文可能变成乱码，导致按井号筛选匹配不上。
     * <b>推荐调用方改用 URL query 传 wellName（URIEncoding=UTF-8 解码正确）</b>；
     * 本方法仅作兜底：依次尝试若干常见链路还原，若还原结果含中文则采用。
     *
     * <p>尝试的策略：
     * <ol>
     *   <li>String(原串, ISO-8859-1) → bytes → 按 UTF-8 解码；</li>
     *   <li>String(原串, GBK) → bytes → 按 UTF-8 解码；</li>
     *   <li>直接把原串按 GBK 重新编码 → UTF-8 解码。</li>
     * </ol>
     */
    private String repairMojibake(String s) {
        if (s == null || s.isEmpty()) return s;
        // 已含中文 → 无需修复
        for (char ch : s.toCharArray()) {
            if (ch >= 0x4E00 && ch <= 0x9FFF) return s;
        }
        String fixed = tryReencode(s, StandardCharsets.ISO_8859_1);
        if (fixed != null) return fixed;
        fixed = tryReencode(s, java.nio.charset.Charset.forName("GBK"));
        if (fixed != null) return fixed;
        return s;
    }

    /** 把 s 按 srcCharset 还原为字节，再按 UTF-8 解码；结果含中文才返回，否则 null */
    private String tryReencode(String s, java.nio.charset.Charset srcCharset) {
        try {
            byte[] raw = s.getBytes(srcCharset);
            java.nio.charset.CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            String fixed = dec.decode(java.nio.ByteBuffer.wrap(raw)).toString();
            if (fixed.equals(s)) return null;
            for (char ch : fixed.toCharArray()) {
                if (ch >= 0x4E00 && ch <= 0x9FFF) return fixed;
            }
            return null;
        } catch (Exception ignore) {
            return null;
        }
    }

    /**
     * 井号/井名归一化：去所有空白、全角转半角、去掉常见分隔符、转小写。
     * 使 "郑58-5B-3平1" / "郑 58-5B-3平1" / "ＨＷ－１０１" / "HW101" 能互相匹配。
     */
    private String normWell(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char ch : s.toCharArray()) {
            char c = ch;
            if (c >= 0xFF01 && c <= 0xFF5E) c = (char) (c - 0xFEE0);   // 全角转半角
            if (Character.isWhitespace(c)) continue;
            if (c == '-' || c == '—' || c == '–' || c == '_' || c == '/' || c == '·' || c == '－') continue;
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    /** 是否是「井号/井名」列头 */
    private boolean isWellHeader(String h) {
        if (h == null) return false;
        String t = h.replaceAll("\\s+", "");
        return t.matches(".*(井号|井名|井名称|井编号|井别|井id).*") || t.toLowerCase().contains("well");
    }

    /** 是否是「井」相关行标签（宽口径） */
    private boolean isWellLabel(String s) {
        if (s == null) return false;
        String t = s.replaceAll("\\s+", "");
        return t.contains("井") || t.toLowerCase().contains("well");
    }

    /** 是否是「井名/井号」这类"井的标识"行标签（排除井别/井深/井斜等元数据） */
    private boolean isWellNameLabel(String s) {
        if (s == null) return false;
        String t = s.replaceAll("\\s+", "");
        if (t.matches("井(别|型|深|斜|底|温|径|口|控|距|筒|架|场|位|史).*")) return false;
        return t.matches("井(名|号|名称|编号|id|次).*")
                || t.matches("^井$")
                || t.toLowerCase().matches("well(name|id)?.*");
    }

    /**
     * 按井号筛选表格。支持两种布局：
     * <pre>
     * ① 行式：存在「井号/井名」列，每口井占一行（同井多行时后续行因 vMerge 已继承井号）
     *        → 保留井号命中行 + 表头行；
     * ② 转置：首列是「井名」等行标签，各井井号横向排在取值列
     *        → 保留【行标签列 + 目标井所在列】。
     * </pre>
     * 无法识别布局或整表无命中时返回 filtered=false（原样输出，避免误清空）。
     */
    private WellFilterResult filterTableByWell(List<List<String>> grid, List<Boolean> headerRows,
                                               boolean[] mergedRowFlags, String wellName) {
        WellFilterResult res = new WellFilterResult();
        if (grid == null || grid.isEmpty()) return res;
        String target = normWell(repairMojibake(wellName));
        if (target.isEmpty()) return res;

        // ── 形态 B：转置布局（优先判定）──
        int wellLabelRow = -1;
        int bestScore = -1;
        List<Integer> tpMatchedCols = new ArrayList<>();
        for (int r = 0; r < grid.size(); r++) {
            List<String> row = grid.get(r);
            if (row.isEmpty()) continue;
            String label = row.get(0).replaceAll("\\s+", "");
            if (!isWellLabel(label)) continue;
            // 排除"首行首列就是标准井号列头"（那是列表头，不是行标签）
            if (r == 0 && label.matches("^(井号|井名|井名称|井编号)$")) continue;
            List<Integer> matched = new ArrayList<>();
            for (int c = 1; c < row.size(); c++) {
                String v = row.get(c);
                if (!v.isEmpty() && normWell(v).contains(target)) matched.add(c);
            }
            int score = 0;
            if (isWellNameLabel(label)) score += 100;
            if (!matched.isEmpty()) score += 10 + matched.size();
            if (score > bestScore) {
                bestScore = score;
                wellLabelRow = r;
                tpMatchedCols = matched;
            }
        }
        if (wellLabelRow >= 0 && !tpMatchedCols.isEmpty()) {
            boolean[] keepCols = new boolean[grid.get(0).size()];
            keepCols[0] = true;                               // 行标签列始终保留
            for (int c : tpMatchedCols) keepCols[c] = true;   // 目标井所在列
            res.filtered = true;
            res.keepCols = keepCols;
            res.keepRows = null;                              // 转置布局保留全部行
            return res;
        }

        // ── 形态 A：行式（存在井号列，每井一行）──
        int wellCol = -1;
        int headerRowIdx = -1;
        int scanLimit = Math.min(2, grid.size());
        for (int r = 0; r < scanLimit; r++) {
            List<String> row = grid.get(r);
            for (int c = 0; c < row.size(); c++) {
                if (isWellHeader(row.get(c))) { wellCol = c; headerRowIdx = r; break; }
            }
            if (wellCol >= 0) break;
        }
        if (wellCol < 0) return res;   // 没有井号列 → 不筛选

        Set<Integer> keep = new HashSet<>();
        int hit = 0;
        int start = headerRowIdx + 1;
        for (int r = 0; r < grid.size(); r++) {
            if (r <= headerRowIdx) { keep.add(r); continue; }   // 表头行始终保留
            List<String> row = grid.get(r);
            String cell = wellCol < row.size() ? row.get(wellCol) : "";
            if (normWell(cell).contains(target)) { keep.add(r); hit++; }
        }
        if (hit == 0) return res;   // 整表无命中 → 原样返回
        List<Integer> rows = new ArrayList<>(keep);
        Collections.sort(rows);
        res.filtered = true;
        res.keepRows = rows;
        res.keepCols = null;
        return res;
    }

    /**
     * 根据批注内容生成查询语句
     */
    private String generateQueryFromComment(String comment) {
        if (comment == null || comment.isEmpty()) return "";
        // 简单处理：返回批注内容作为查询提示
        return "查询" + comment;
    }

    /**
     * HTML特殊字符转义
     */
    private String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;")
                   .replace("<", "&lt;")
                   .replace(">", "&gt;")
                   .replace("\"", "&quot;")
                   .replace("\n", "<br>");
    }

    /**
     * 模板批注生成产物缓存：taskId → 生成好的 docx 字节 + 元信息。
     *
     * <p>为什么放内存而不是落磁盘：产物是「一次生成、一次性下载」的中间物，
     * 用户下载完就没用了。落磁盘会引入清理任务与磁盘配额问题；
     * 内存 Map + 定时/按量清理足够，且下载走 {@code /v1/annotation/download/{taskId}} 极快。
     * 上限 {@link #ARTIFACT_MAX} 条，超出按插入顺序淘汰最老的。
     */
    private static final int ARTIFACT_MAX = 20;
    private final Map<String, byte[]> generatedArtifacts = Collections.synchronizedMap(
            new LinkedHashMap<String, byte[]>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > ARTIFACT_MAX;
                }
            });
    /** taskId → 建议的下载文件名（含井号） */
    private final Map<String, String> artifactNames = new ConcurrentHashMap<>();

    /**
     * 流式生成文档 - 多Agent并行生成
     *
     * <p><b>2026-11-17 改造（模板批注生成）：</b>
     * <ul>
     *   <li>事件格式对齐 {@code FracturingAgentController}：{@code init} 带完整
     *       {@code sectionTree}，章节事件统一带 {@code nodeId} / {@code progress}，
     *       前端可以直接复用「左章节树实时点亮」那套渲染；</li>
     *   <li>原实现返回 {@code void}，章节内容只在内存里拼，流式结束后<b>拿不到成品文档</b>。
     *       现在把各章节结果收集起来，在<b>用户上传的模板本体</b>上做正文替换
     *       （保留批注锚点 {@code commentRangeStart/End/Reference}），落地到
     *       {@link #generatedArtifacts}，{@code complete} 事件带 {@code downloadUrl}。</li>
     * </ul>
     *
     * @param sourceFile  带批注的模板文档（.docx）
     * @param annotations 模板中的批注（作为数据获取指引）
     * @param wellName    井号。两处用途：① 注入提示词锚定目标井（否则模型按通用工程语境
     *                    展开，会写出混凝土参数这类无关内容）；② 建议下载文件名。可为 null
     * @param callback    SSE 文本回调（每条已是完整的 {@code event: x\ndata: {...}\n\n}）
     */
    public void generateDocumentStreamSSE(MultipartFile sourceFile, List<AnnotationInfo> annotations,
                                          String wellName, Consumer<String> callback) {
        String taskId = UUID.randomUUID().toString();
        String srcName = sourceFile == null ? "" : sourceFile.getOriginalFilename();
        log.info("开始流式生成文档, taskId: {}, file: {}, 批注 {} 条", taskId, srcName,
                annotations == null ? 0 : annotations.size());

        // 🔴 同 ensureShapeDirectives 注释：前端回传的批注列表没有锚点三件套，
        //    也没有【输出形态】指令。必须在并行生成之前补齐（后面是并发读，改列表不安全）。
        annotations = ensureShapeDirectives(sourceFile, annotations);

        // 🔴 把调用方的 callback 包一层「断流自愈」。
        //
        // 背景（2026-11-17 用 116 节点的真实 40+ 章模板实测）：
        // SSE emitter 超时/客户端断开后，emitter.send() 会抛
        // IllegalStateException: ResponseBodyEmitter has already completed。
        // 旧代码里这个异常是从 callback.accept() 里抛出来的，而 callback.accept()
        // 恰好位于 RunnableSectionTask.run() 的 try 块内 —— 于是它被当成「本章节生成失败」
        // 吃掉，进去之后**又要 callback.accept(section-error)**，再次抛异常逃出 run()。
        //
        // 后果：连接一断，剩余章节全部退化成「生成失败」，而且因为抛出点在单章任务里，
        // 主流程照常往下走，最后发 complete 时再炸一次 —— 用户看到的是「卡在 50/116、永远生成中」。
        //
        // 正确语义：**流断了不代表生成要停**。内容照样生成、产物照样缓存，
        // 用户刷新后可以用 taskId 轮询 /generate/progress 或直接下载。
        final boolean[] streamBroken = {false};
        Consumer<String> safeCallback = payload -> {
            if (streamBroken[0]) return;              // 已断流，后续事件直接丢弃，不再尝试
            try {
                callback.accept(payload);
            } catch (Throwable sendErr) {
                streamBroken[0] = true;
                log.warn("[{}] SSE 通道已关闭，后续事件不再推送（生成继续，产物仍可下载）：{}",
                        taskId, sendErr.getMessage());
            }
        };

        generationProgress.put(taskId, new ProgressInfo(taskId));
        long t0 = System.currentTimeMillis();

        try {
            // 1. 读取原文档结构（扁平列表，靠 level 表达层级）
            List<Section> sections = readDocumentStructure(sourceFile);
            String documentContext = buildDocumentContext(sourceFile);

            if (sections.isEmpty()) {
                safeCallback.accept(sse("error", jsonOf(mapOf("message", "未读取到文档章节，请确认模板使用 Word 标题样式"))));
                return;
            }

            // 2. init：章节树一次给全，前端首帧就能把树铺出来（对齐智能体）
            Map<String, Object> init = new LinkedHashMap<>();
            init.put("taskId", taskId);
            init.put("fileName", srcName);
            init.put("wellName", wellName == null ? "" : wellName);
            init.put("totalSections", sections.size());
            init.put("annotationCount", annotations == null ? 0 : annotations.size());
            init.put("sectionTree", buildSectionTree(sections));
            init.put("annotations", annotationBrief(annotations));
            init.put("elapsedMs", 0L);
            safeCallback.accept(sse("init", jsonOf(init)));
            updateProgress(taskId, "初始化", 0, sections.size());

            // 3. 并行生成章节内容
            int poolSize = Math.min(sections.size(), 4);
            ExecutorService executor = Executors.newFixedThreadPool(poolSize);
            List<RunnableSectionTask> tasks = new ArrayList<>();
            final int total = sections.size();
            for (int i = 0; i < total; i++) {
                tasks.add(new RunnableSectionTask(taskId, sections.get(i), i, total,
                        annotations, documentContext, wellName, safeCallback, t0));
            }
            for (RunnableSectionTask task : tasks) {
                executor.submit(task);
            }
            executor.shutdown();

            // 4. 收集结果（await 保证全部完成后再组装文档）
            List<Section> done = new ArrayList<>();
            int completed = 0;
            for (RunnableSectionTask task : tasks) {
                task.await();
                completed++;
                updateProgress(taskId, "生成中", completed, total);
                done.add(task.getResult());
            }

            // 5. 在模板本体上替换正文，生成成品 docx
            byte[] docx = null;
            String downloadUrl = "";
            try {
                docx = fillTemplateBody(sourceFile, done, annotations, wellName);
                generatedArtifacts.put(taskId, docx);
                String outName = buildOutputName(wellName, srcName);
                artifactNames.put(taskId, outName);
                downloadUrl = "/v1/annotation/download/" + taskId;
                log.info("[{}] 成品文档已生成：{}，{} 字节", taskId, outName, docx.length);
            } catch (Throwable e) {
                // 组装失败不能让整条链路报错：章节内容已经流式给前端了，
                // 前端仍可用 /export-word 兜底导出
                log.error("[{}] 成品文档组装失败，仅返回章节内容", taskId, e);
            }

            updateProgress(taskId, "完成", total, total);

            Map<String, Object> complete = new LinkedHashMap<>();
            complete.put("taskId", taskId);
            complete.put("message", docx == null ? "章节生成完成（文档组装失败，请用导出兜底）" : "文档生成完成");
            complete.put("totalSections", total);
            complete.put("downloadUrl", downloadUrl);
            complete.put("fileName", artifactNames.getOrDefault(taskId, ""));
            complete.put("bytes", docx == null ? 0 : docx.length);
            complete.put("elapsedMs", System.currentTimeMillis() - t0);
            complete.put("streamBroken", streamBroken[0]);
            safeCallback.accept(sse("complete", jsonOf(complete)));

            log.info("[{}] 流式生成完成, 共 {} 个章节, 耗时 {}ms, 流状态={}",
                    taskId, total, System.currentTimeMillis() - t0,
                    streamBroken[0] ? "已断开(产物已缓存)" : "正常");

        } catch (Throwable e) {
            // 必须 catch Throwable：NoClassDefFoundError 之类的 Error 逃出去，
            // 前端 SSE 就永远等不到结束信号，卡在「生成中…」且没有任何报错
            log.error("流式生成失败, taskId: {}", taskId, e);
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            safeCallback.accept(sse("error", jsonOf(mapOf("message", "生成失败: " + msg))));
        }
    }

    /**
     * 取流式生成的成品文档（供下载接口用）。取到即从缓存移除，避免内存常驻。
     */
    public byte[] takeArtifact(String taskId) {
        byte[] bytes = generatedArtifacts.remove(taskId);
        return bytes;
    }

    /** 成品文档的建议文件名（不含即返回空串） */
    public String artifactName(String taskId) {
        return artifactNames.getOrDefault(taskId, "");
    }

    /**
     * 组装建议下载文件名：{@code {井号}压裂工程设计（批注生成）.docx}。
     *
     * <p>为什么不沿用模板原名：同一口井多次生成，下载下来全是同名模板文件，
     * 用户根本分不清哪份是产物。
     */
    private String buildOutputName(String wellName, String srcName) {
        String base = wellName == null ? "" : wellName.trim();
        if (base.isEmpty()) {
            // 没有井号时退回模板名（去扩展名）
            base = srcName == null ? "文档" : srcName.replaceAll("\\.[Dd][Oo][Cc][Xx]$", "");
            return base + "（批注生成）.docx";
        }
        return base + "压裂工程设计（批注生成）.docx";
    }

    /**
     * 批注精简视图（给前端右栏用）：只带展示必需字段，不带 long 文本以外的内部信息。
     */
    private List<Map<String, Object>> annotationBrief(List<AnnotationInfo> annotations) {
        List<Map<String, Object>> list = new ArrayList<>();
        if (annotations == null) return list;
        int i = 0;
        for (AnnotationInfo a : annotations) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", i++);
            m.put("commentId", a.getCommentId() == null ? "" : String.valueOf(a.getCommentId()));
            m.put("author", a.getAuthor() == null ? "" : a.getAuthor());
            m.put("content", a.getContent() == null ? "" : a.getContent());
            m.put("dataSource", a.getDataSource() == null ? "" : a.getDataSource());
            m.put("paragraphIndex", a.getParagraphIndex());
            m.put("anchor", a.getAnchor() == null ? "" : a.getAnchor());
            // 锚点容器类型：前端据此在批注卡片上打「表格 / 图片 / 题注」标签，
            // 让用户一眼看出「这条批注要求的是表，不是一段话」。
            m.put("anchorType", a.getAnchorType() == null ? "" : a.getAnchorType());
            m.put("anchorTypeLabel", AnchorTypes.label(a.getAnchorType()));
            m.put("anchorContext", a.getAnchorContext() == null ? "" : a.getAnchorContext());
            if (a.getAnchorTableCols() != null) {
                m.put("anchorTableCols", a.getAnchorTableCols());
            }
            list.add(m);
        }
        return list;
    }

    /**
     * 扁平章节列表 → 嵌套树（供前端渲染章节树）。
     *
     * <p>{@code readDocumentStructure} 返回的是扁平 {@code List<Section>}，层级只体现在
     * {@code level} 上。前端要「树 + 实时点亮」就必须有嵌套结构与稳定 id，这里补上：
     * id 用派生顺序号 {@code s0 / s1 / ...}（与流式事件的 {@code nodeId} 同一套）。
     */
    private List<Map<String, Object>> buildSectionTree(List<Section> flat) {
        List<Map<String, Object>> roots = new ArrayList<>();
        Deque<Map<String, Object>> stack = new ArrayDeque<>();
        for (Section sec : flat) {
            Map<String, Object> node = new LinkedHashMap<>();
            // 🔴 键名必须是 nodeId，不能只写 id。
            // section-start / section-end / section-error 这些流式事件里用的都是 nodeId，
            // 章节树若只给 id，前端拿到树后按 nodeId 找不到对应节点 —— 表现为
            // 「树铺出来了但永远不点亮」，而两边的代码各自看都是对的。
            // 同时保留 id 作为兼容别名，避免早期前端版本取值失败。
            node.put("nodeId", sec.getNodeId());
            node.put("id", sec.getNodeId());
            node.put("title", sec.getTitle());
            node.put("level", sec.getLevel());
            node.put("index", sec.getIndex());
            // 章数/字数之类的前端不依赖，但把模板原文带上，右侧详情面板才能显示「模板原文」
            node.put("content", sec.getContent() == null ? "" : sec.getContent());
            node.put("children", new ArrayList<Map<String, Object>>());
            // 弹栈直到父级层级更浅
            while (!stack.isEmpty()
                    && asInt(stack.peek().get("level"), 1) >= sec.getLevel()) {
                stack.pop();
            }
            if (stack.isEmpty()) {
                roots.add(node);
            } else {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> kids =
                        (List<Map<String, Object>>) stack.peek().get("children");
                kids.add(node);
            }
            stack.push(node);
        }
        return roots;
    }

    private static int asInt(Object o, int def) {
        if (o instanceof Number) return ((Number) o).intValue();
        return def;
    }

    /**
     * 在模板本体上替换章节正文，产出成品 docx。
     *
     * <p><b>为什么不重建文档</b>：{@link #generateDocument} 用 {@code new XWPFDocument()}
     * 从零新建，会丢掉模板的页眉页脚、样式表、以及<b>全部批注</b>。
     * 模板批注生成的产物应当「拿回一份格式基本不变、只把内容填好的文档」，
     * 所以这里打开模板本体，按标题顺序定位到各章节，<b>原地改写</b>该章节的正文段落。
     *
     * <p><b>为什么是「原地改写」而不是「插入新段落再删旧段落」</b>（实测结论，2026-11-17）：
     * <ul>
     *   <li>{@code XmlCursor.insertElement} 生成的新 {@code CTP}，
     *       用 {@code doc.getParagraph(ctp)} 拿不回 {@code XWPFParagraph}
     *       —— POI 内部段落列表不随裸 XML 插入刷新，返回值恒 null；</li>
     *   <li>一旦删掉旧段落，{@code doc.getBodyElements()} 的下标会整体前移，
     *       后续章节按旧下标定位就会指到错误的段落上。</li>
     * </ul>
     * 改成「清空原段落的 run 再重写文字」则完全不碰 body 的插入语义，
     * 段落样式（对齐/缩进/行距）也天然保留；多余的段落才删除。
     *
     * <p><b>保守优先</b>：表格段落、含图片的段落、带批注锚点的段落<b>一律不动</b>，
     * 宁可某处内容没替换（用户一眼能看出并手工补），也不能删掉图和表。
     *
     * @param annotations 模板批注（可为 null）。只用来取「本章有没有批注锚在表格上」，
     *                    据此做形态兜底：模型明明被要求产表却还是给了段落时，
     *                    这里按表头把段落内容重新摊成表，避免「表没了」。
     */
    private byte[] fillTemplateBody(MultipartFile sourceFile, List<Section> generated,
                                    List<AnnotationInfo> annotations) throws Exception {
        return fillTemplateBody(sourceFile, generated, annotations, null);
    }

    /**
     * @param wellName 目标井名。用于清理图题里的<b>邻井名</b>：
     *                 实测产物残留「附图2  马平206井导向图」—— 这是模板作者做样板时
     *                 放的邻井图，图片本身在模板里（已随模板保留），但题注里的井名
     *                 必须换成目标井，否则甲方一眼看出是抄的别人的设计。
     *                 为 null / 空时跳过这一步（不知道目标井是谁，不乱改）。
     */
    private byte[] fillTemplateBody(MultipartFile sourceFile, List<Section> generated,
                                    List<AnnotationInfo> annotations, String wellName) throws Exception {
        byte[] raw = readAllBytes(sourceFile);
        try (XWPFDocument doc = new XWPFDocument(new java.io.ByteArrayInputStream(raw))) {
            // 先一次性收集全部引用（段落对象 + 它的 body 下标），
            // 避免边改边查导致下标漂移
            List<IBodyElement> body = doc.getBodyElements();
            List<Integer> headingPos = new ArrayList<>();
            List<String> headingTitles = new ArrayList<>();
            // 🔴 目录区状态机（与 readDocumentStructure 完全同一套判据）
            //
            // 为什么这里也必须过滤（2026-11-17 用 74 节真实模板实测暴露）：
            // 目录条目和正文标题文本一模一样，都能被 getHeadingLevel 命中。
            // 不过滤的后果非常隐蔽而严重 —— 产物段落数从 3237 **翻倍到 6432**：
            //   [35] TOC 域指令 + 「一、基本数据」 ← 被当成第 1 章标题
            //   [36~48] ← 第 1 章的正文被写进了**目录区**
            //   [49] 目录末条 / [72] 正文「一、基本数据」← 又当一次第 1 章，再写一遍
            // 于是整篇内容重复，且重复的那份压在目录页上，页眉页码全乱。
            boolean[] inToc = {false};
            // 🔴 段落流计数器 + 每章段号（2026-11-22）：与 readDocumentStructure /
            //    collectCommentAnchors 同一坐标系（只数 XWPFParagraph），
            //    用来把批注的 paragraphIndex 精确落到某一章身上。
            int[] paraIdx = {0};
            List<Integer> headingParaNo = new ArrayList<>();
            for (int i = 0; i < body.size(); i++) {
                IBodyElement el = body.get(i);
                if (!(el instanceof XWPFParagraph)) continue;
                XWPFParagraph para = (XWPFParagraph) el;
                int thisParaNo = paraIdx[0]++;

                // 目录态推进必须放在空段落判断之前（域标记常挂在空段上）
                TocState ts = advanceTocState(para, inToc[0]);
                inToc[0] = ts.inside;
                if (ts.turnedOn || ts.turnedOff || ts.inside) continue;

                String text = para.getText() == null ? "" : para.getText().trim();
                if (text.isEmpty()) continue;
                if (isTocMarker(para, text) || isTocEntryLine(para, text)) continue;
                if (getHeadingLevel(para) > 0) {
                    headingPos.add(i);
                    headingTitles.add(text);
                    headingParaNo.add(thisParaNo);
                }
            }

            if (headingPos.isEmpty()) {
                log.warn("模板中未识别到任何标题段落，跳过正文替换，原样返回模板");
                return raw;
            }

            // 每章的可替换正文段落：标题之后 → 下一个标题之前，只取「普通段落」。
            //
            // 🔴 这里必须连带排除「列表项 / 目录项 / 带编号的伪标题」：
            // 大模型输出的正文里普遍带 `### 3.1 施工排量`、`| 序号 | 参数 |` 这类 Markdown 标记，
            // 如果一股脑写进普通段落，用户拿到的成品会是一堆裸 `###` 和竖线。
            // 所以正文要清洗（见 cleanGeneratedLine），并且超出原段落数的部分不能简单
            // createParagraph 追加到文末 —— 那样会把第 3 章的内容丢到第 1 章之后，
            // 第 2 章的表格会被挤到最后。
            List<List<XWPFParagraph>> bodies = new ArrayList<>();
            // 每章「应该被清掉的模板原文段落」——凡是普通正文段，不管有没有批注锚点，
            // 生成完都要清空。见下面 clearResidualParagraphs 的说明。
            List<List<XWPFParagraph>> residues = new ArrayList<>();
            // 🔴 每章范围内的「模板原生表格」（2026-11-22 新增）。
            //
            //    为什么必须按章收集：模板里的 8 张表（基本数据 / 套管数据 / 邻井排采 /
            //    井组压裂情况 / 4 张压裂点参数表）是**有章节归属**的。earlier 版本
            //    在 clearTemplateTableData() 里把它们的数据格全清空了，却从来不回填 ——
            //    模型明明在对应章节里产出了 6 行×5 列的套管表、8 行×3 列的排采表，
            //    这些数据全被当成「额外的表」插到别处，而模板原表还是空的。
            //    用户看到的「提取不到数据的表格」就是这个：数据生成了，但没填进模板表。
            List<List<XWPFTable>> chapterTables = new ArrayList<>();
            for (int k = 0; k < headingPos.size(); k++) {
                int from = headingPos.get(k) + 1;
                int to = (k + 1 < headingPos.size()) ? headingPos.get(k + 1) : body.size();
                List<XWPFParagraph> list = new ArrayList<>();
                List<XWPFParagraph> resid = new ArrayList<>();
                List<XWPFTable> tbls = new ArrayList<>();
                for (int i = from; i < to && i < body.size(); i++) {
                    IBodyElement el = body.get(i);
                    if (el instanceof XWPFTable) {
                        // 表格：保留不动（结构是模板的一部分），但记下归属章，供后面回填
                        tbls.add((XWPFTable) el);
                        continue;
                    }
                    if (!(el instanceof XWPFParagraph)) continue;
                    XWPFParagraph para = (XWPFParagraph) el;
                    if (hasPicture(para)) continue;                  // 图片：保留
                    if (getHeadingLevel(para) > 0) continue;         // 双重保险：标题不参与替换
                    // 🔴 带批注锚点的段落**不再无条件保留**（2026-11-21 用户反馈「内容不干净，
                    //    有很多模板的内容」）。旧逻辑 `if (hasCommentAnchor) continue;` 把
                    //    模板里每一段被批注标记过的正文都当「保留段」跳过替换 ——
                    //    实测 an137 产物 28 段原文残留，其中邻井压裂情况、试井渗透率、
                    //    5、历史措施… 全靠这条逃过替换，用户拿到的是上一口井的数据。
                    //    批注锚点只在「模板段落」上有意义；产物里我们本来就要去掉批注，
                    //    所以这些段落必须照常参与替换，替换不了的最后统一清空。
                    if (hasCommentAnchor(para)) resid.add(para);
                    String t = para.getText() == null ? "" : para.getText().trim();
                    if (t.isEmpty()) continue;                       // 空段落不动，保住原有间距
                    list.add(para);
                    if (!resid.contains(para)) resid.add(para);
                }
                bodies.add(list);
                residues.add(resid);
                chapterTables.add(tbls);
            }

            int replaced = 0;
            // 被「生成内容」真正写入过的段落。残留清理靠它区分
            // 「已用新内容覆盖」和「模板原文没被碰过」。
            java.util.Set<XWPFParagraph> writtenParagraphs =
                    java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            // 🔴 当前所处的一级章节（形如「三、压裂工程设计方案」）。
            //
            //    为什么要沿文档顺序追踪：模板里只有 9 个 Heading1，其下的
            //    「1、基本数据」「（2）分段射孔方案」全是 Normal 段落 —— 结构一旦扁平化，
            //    子章节就再也认不出自己属于哪个一级章节。而批注的 sectionTitle
            //    恰恰只写到一级（实测 42 条里 4 条表格锚点全是「N、xxx」形态），
            //    两边粒度对不上 → 表格锚点全部漏配 → 提示词没有「必须出表」→
            //    模型写散文 → 模板表被清空 → 用户看到「表格提取不到数据」。
            String curTopSection = "";
            for (int k = 0; k < bodies.size() && k < generated.size(); k++) {
                Section gen = generated.get(k);
                String content = gen == null ? null : gen.getContent();
                // 本张标题若本身是一级章节，就切换当前一级章节
                String ownTop = canonicalSectionTitle(gen == null ? null : gen.getTitle());
                if (!ownTop.isEmpty()) curTopSection = ownTop;
                // 🔴 生成失败 / 返回空 → 不再「跳过保留模板原文」，改为留空占位。
                //    用户要求：「如果提取不到的留空，都是目标井的数据」。
                //    保留模板原文的后果是成品里混着上一口井的邻井数据、试井数据，
                //    比空白更危险 —— 空白至少看得出来要补。
                if (content == null || content.trim().isEmpty()) {
                    List<String> blank = new ArrayList<>();
                    blank.add(EMPTY_PLACEHOLDER);
                    boolean any = false;
                    for (XWPFParagraph old : bodies.get(k)) {
                        try {
                            writeParagraphText(old, EMPTY_PLACEHOLDER);
                            writtenParagraphs.add(old);
                            any = true;
                        } catch (Throwable ignore) {
                            // orphan 段落（已被删）写不进去，跳过即可
                        }
                    }
                    if (!any) {
                        XWPFParagraph h = findParagraphAt(body, headingPos.get(k));
                        insertParagraphsAfterCtp(doc, h == null ? null : h.getCTP(), blank);
                    }
                    log.info("[正文替换] 第{}章「{}」：无生成内容，已留空占位", k + 1, gen == null ? "" : gen.getTitle());
                    continue;
                }

                // 解析成「段落 / 表格」两种块。
                // 🔴 为什么不能拍平成纯文本行：大模型输出里充斥着 Markdown 表格
                // （压裂设计的「压裂液性能指标」「泵注程序」「施工参数汇总」几乎一定是表）。
                // 原先 cleanGeneratedLines 把表格行拼成 `项目；滑溜水；线性胶` 这种分号串，
                // 信息虽然没丢，但用户拿到 Word 打开一看是几十行分号 —— 等于把表毁了。
                // 这里改成识别表格并还原成真正的 Word 表格。
                List<Block> blocks = parseContentBlocks(content);
                if (blocks.isEmpty()) {
                    // 解析不出任何块（模型只回了空白/纯标记）→ 同样留空，别留模板原文
                    for (XWPFParagraph old : bodies.get(k)) {
                        writeParagraphText(old, EMPTY_PLACEHOLDER);
                        writtenParagraphs.add(old);
                    }
                    log.info("[正文替换] 第{}章「{}」：内容解析为空，已留空占位", k + 1, gen.getTitle());
                    continue;
                }

                // 🔴 形态兜底：本章有「锚在表格上」的批注，但模型输出里一张表都没有。
                //
                //    提示词里已经写了「必须输出 Markdown 表格」，但模型仍可能整章写散文
                //    （尤其当本章同时有十几条段落类批注时，它会倾向统一成段落）。
                //    如果不管，模板里原本那张表的位置就变成一段话 —— 用户拿到成品还得
                //    手工改回表，等于本次生成白做。
                //
                //    这里的兜底策略刻意保守：
                //      · 只在**整章零表格**时才动手（模型给了表就绝不去改它）；
                //      · 表头取批注读到的原表头（anchorContext），而不是自己发明；
                //      · 数据按「一行一条编号正文」摊开，列数不够补空列 —— 宁可留空，
                //        也不能把整段文字塞进一个格子（那样表虽然有了，却没法用）。
                // 🔴 带段号区间取表格锚点（2026-11-22）：只按一级章节认领会让
                //    「一、基础数据」下的 6 个子节拿到同一批 id=15/28/29，
                //    本该无表的「3、本区块渗透率」也被要求出表 → 记成「模型未产出有效表」。
                //    段号来自本次对模板 body 的独立扫描（headingParaNo），
                //    与批注的 paragraphIndex 同一坐标系（只数段落，不数表格）。
                int selfPara = (k < headingParaNo.size()) ? headingParaNo.get(k) : -1;
                int nextPara = (k + 1 < headingParaNo.size()) ? headingParaNo.get(k + 1) : -1;
                // 标题优先用「模板侧」的 headingTitles[k]：批注的 sectionTitle 是按模板
                // 标题算出来的，用模板标题匹配才同源；gen.getTitle() 是模型产出的，
                // 措辞可能被改写过（如补了编号），反而匹配不上。
                String anchorTitle = (k < headingTitles.size() && headingTitles.get(k) != null)
                        ? headingTitles.get(k)
                        : (gen == null ? null : gen.getTitle());
                List<AnnotationInfo> tableAnchors = pickTableAnchoredFor(
                        annotations, anchorTitle, curTopSection, selfPara, nextPara);
                boolean hasTableBlock = blocks.stream().anyMatch(b -> b.table);
                if (!hasTableBlock && !tableAnchors.isEmpty()) {
                    Block synth = synthTableFromParagraphs(blocks, tableAnchors.get(0));
                    if (synth != null) {
                        blocks.add(synth);
                        log.warn("[正文替换] 第{}章「{}」：批注锚在表格上但模型未输出表格，"
                                        + "已按原表头兜底补表（{} 行 × {} 列）",
                                k + 1, gen.getTitle(), synth.rows.size(),
                                synth.rows.isEmpty() ? 0 : synth.rows.get(0).size());
                    }
                }

                List<XWPFParagraph> olds = bodies.get(k);
                List<String> paraLines = new ArrayList<>();
                // 与 paraLines 等长的「本行是否为 Markdown 标题」标记（0=正文，1~6=标题层级）。
                // 用于把 `### 3、本区块渗透率` 插进去时加粗，避免它被误读成模板残留正文。
                List<Integer> lineHeadings = new ArrayList<>();
                for (Block bd : blocks) {
                    if (bd.table) continue;
                    for (int li = 0; li < bd.lines.size(); li++) {
                        paraLines.add(bd.lines.get(li));
                        lineHeadings.add(bd.headingLevel);
                    }
                }

                // ===== 关键：先建立「正文行号 → 实际段落对象」的映射 =====
                //
                // 🔴 这里踩过两次坑，都是同一个根因：**表格锚点只认 olds，而 olds 装不下全部正文**。
                //   - 第 1 次：表格全部追加到文末 → 7 张表堆在章标题下，正文被挤到后面；
                //   - 第 2 次：改成按 atLine 定位，但 atLine 可能 > olds.size()
                //     （模板只留了 2 个正文段落，模型却生成了 20 行），
                //     超出部分的段落是 insertParagraphsAfter 新插入的，
                //     POI 侧不产生 XWPFParagraph 引用 → 锚点取不到 → 全被夹到最后一个 old 后面，
                //     表现为「3 张表首尾相接，正文跑到表后面」。
                //
                // 解法：把「改写 old 的段落」和「新插入的段落」统一收集成一个按行号排列的列表，
                //       表格锚点从这个列表里取。新插入段落的 CTP 由 insertNewP 返回，可直接定位。
                List<CTP> lineAnchors = new ArrayList<>();

                log.info("[正文替换] 第{}章「{}」：生成正文 {} 行 / 模板可替换段落 {} 个 / 表格块 {} 个",
                        k + 1, gen.getTitle(), paraLines.size(), olds.size(),
                        blocks.stream().filter(b -> b.table).count());

                // 就地改写：先写满原有段落
                int n = Math.min(paraLines.size(), olds.size());
                for (int i = 0; i < n; i++) {
                    writeParagraphText(olds.get(i), paraLines.get(i));
                    // 🔴 Markdown 标题行覆盖到旧段落上时要加粗，否则小节标题
                    //    会和正文同字号同粗细，成品里完全看不出来是标题。
                    if (lineHeadings.get(i) > 0) {
                        markParagraphBold(olds.get(i));
                    }
                    lineAnchors.add(olds.get(i).getCTP());
                    writtenParagraphs.add(olds.get(i));
                }
                // 先删多余的旧段落，再插多余的新段落。
                //
                // 🔴 顺序很重要：若先插入，body 里的元素变多，后面章节记录的 body 下标
                // 全部失效，删除就会删错对象（删掉下一章的标题，整章内容错位）。
                // 先删后插，删的时候下标还是模板原始的，插的时候按「本章边界」定位。
                for (int i = paraLines.size(); i < olds.size(); i++) {
                    removeParagraph(doc, olds.get(i));
                }
                if (paraLines.size() > olds.size()) {
                    List<String> extra = paraLines.subList(olds.size(), paraLines.size());
                    // 插入锚点必须是「本章内部」的段落：
                    // ① 本章有可替换段落 → 取被改写过的最后一段（它的位置就在本章正文区）；
                    // ② 本章一个可替换段落都没有（只有表格/图/批注）→ 退到本章标题段落。
                    // ⚠️ 绝不能用 olds 里已被 removeParagraph 删掉的段落当锚点 ——
                    // 那个 CTP 已经脱离 body，按它定位会插到文末或直接失败。
                    XWPFParagraph anchor;
                    if (olds.isEmpty()) {
                        anchor = findParagraphAt(body, headingPos.get(k));
                    } else if (paraLines.size() >= olds.size()) {
                        // 全部 olds 都被改写（没删），最后一段仍有效
                        anchor = olds.get(olds.size() - 1);
                    } else {
                        anchor = olds.get(Math.max(0, paraLines.size() - 1));
                    }
                    // 收集新插入段落的 CTP（顺序与 extra 一致），接在 lineAnchors 后面
                    List<Integer> extraHeadings = lineHeadings.subList(olds.size(), lineHeadings.size());
                    lineAnchors.addAll(insertParagraphsAfterCtp(doc,
                            anchor == null ? null : anchor.getCTP(), extra, extraHeadings));
                }

                // ── 表格：先「回填」模板原表，剩下的才当新表插入 ───────────────
                //
                // 🔴 2026-11-22 核心修复（用户反馈「提取不到数据的表格」）。
                //
                //    问题：模板里的表（基本数据/套管数据/邻井排采/井组压裂/4 张压裂点参数）
                //    被 clearTemplateTableData() 清成空骨架后**从来没有回填**。而模型
                //    确实在对应章节产出了数据表（实测 6 张：6×5 套管、8×3、10×3、3×11…），
                //    这些表被当成「额外的表」插到锚点后面，于是产物里同时存在
                //    「模板的空表」和「模型的新表」——看起来就是「表格提取不到数据」。
                //
                //    修法：本章的表与本章的模板表**按出现顺序一对一配对**，
                //    列数兼容（模型列数 ≤ 模板列数 + 1）就回填进模板表，
                //    不兼容或不配对的才走 insertTableAfter。
                //
                //    为什么按顺序配对而不是按表头文本：模型几乎一定会改写表头
                //    （模板写「液量(m3)」，模型写「液量（m³）」；模板写「阶段」，
                //    模型写「施工阶段」），文本匹配的命中率实测不到三成。
                //    而「同一章里第 1 张表对应第 1 张表」这个顺序关系是稳的。
                List<XWPFTable> myTables = k < chapterTables.size()
                        ? chapterTables.get(k) : new ArrayList<>();
                int tplUsed = 0;
                int filledInto = 0;
                java.util.Set<XWPFTable> filledTables =
                        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                for (Block bd : blocks) {
                    if (!bd.table || bd.rows.isEmpty()) continue;

                    // ① 尝试回填模板表（只用还没被填过的）
                    XWPFTable target = null;
                    while (tplUsed < myTables.size()) {
                        XWPFTable cand = myTables.get(tplUsed++);
                        if (cand == null || filledTables.contains(cand)) continue;
                        if (!isColumnCompatible(cand, bd.rows)) continue;
                        target = cand;
                        break;
                    }
                    if (target != null) {
                        try {
                            int cellN = fillTemplateTable(target, bd.rows);
                            if (cellN > 0) {
                                filledTables.add(target);
                                filledInto++;
                                log.info("[表格回填] 第{}章「{}」：{} 行数据写入模板表，填充 {} 个单元格",
                                        k + 1, gen.getTitle(), bd.rows.size(), cellN);
                                continue;   // 已回填，不再插新表
                            }
                        } catch (Throwable e) {
                            log.warn("[表格回填] 第{}章「{}」失败，改为插入新表：{}",
                                    k + 1, gen.getTitle(), e.toString());
                        }
                    }

                    // ② 回填不进去 → 按 atLine 插到正文段落之后
                    CTP tblAnchor = pickAnchorCtp(lineAnchors, bd.atLine);
                    try {
                        insertTableAfter(doc, tblAnchor, bd.rows);
                    } catch (Exception e) {
                        // 建表失败不致命：把内容降级成文本行，至少不丢信息
                        log.warn("插入表格失败，降级为文本：{}", e.getMessage());
                        List<String> flat = new ArrayList<>();
                        for (List<String> row : bd.rows) flat.add(String.join("；", row));
                        insertParagraphsAfterCtp(doc, tblAnchor, flat);
                    }
                }
                if (!myTables.isEmpty()) {
                    log.info("[表格回填] 第{}章「{}」：模板表 {} 张 / 模型表 {} 张 / 回填 {} 张",
                            k + 1, gen.getTitle(), myTables.size(),
                            blocks.stream().filter(b -> b.table).count(), filledInto);
                }
                replaced++;
            }

            // ── 兜底清残留：把「没被生成内容覆盖到」的模板原文段落清空 ────────
            //
            // 🔴 这是「内容不干净」的最后一道闸。
            //    替换循环只会写满 olds.size() 个段落；如果模型输出比模板段落少，
            //    多出来的模板原文（试井渗透率、邻井压裂情况……）就会原样留在成品里。
            //    这里按章扫一遍：凡仍在「模板正文段落」名单里、且不在 lineAnchors
            //    中被写入过的段落，一律清空成占位符。
            //
            //    为什么用「清空」而不是「删除」：
            //    ① 删段落会改变后续章节的 body 下标（本轮其它逻辑按 headingPos 定位，
            //       删完就全错位）；
            //    ② 留一个空段/占位段，排版间距不塌，用户能看出「这里缺内容」。
            int clearedResidue = 0;
            for (int k = 0; k < residues.size() && k < generated.size(); k++) {
                List<XWPFParagraph> resid = residues.get(k);
                if (resid == null || resid.isEmpty()) continue;
                for (XWPFParagraph rp : resid) {
                    if (rp == null) continue;
                    if (writtenParagraphs.contains(rp)) continue;    // 已被生成内容写入
                    // 🔴 必须跳过「已被 removeParagraph 删掉」的段落。
                    //    段落一被删，它的 CTP 就脱离 body（orphan），
                    //    再调 getText() 会抛 XmlValueDisconnectedException
                    //    （实测把整个 /generate 打成 500，8 分钟白跑）。
                    //    段落数 > 生成行数时，超出的 olds 正是这种已删对象。
                    String cur;
                    try {
                        cur = rp.getText() == null ? "" : rp.getText().trim();
                    } catch (Throwable orphan) {
                        continue;
                    }
                    if (cur.isEmpty()) continue;
                    if (EMPTY_PLACEHOLDER.equals(cur)) continue;
                    clearParagraphText(rp);
                    clearedResidue++;
                }
            }
            log.info("模板残留正文清理：共清空 {} 个未被生成内容覆盖的模板段落", clearedResidue);

            log.info("模板正文替换完成：共 {} 章，实际替换 {} 章（识别标题：{}）",
                    bodies.size(), replaced, headingTitles);

            // 🔴 模板自带的表格也要规范化一遍。
            //
            // 实测下载 TPL2026111715232920 的原始 docx：模板里那张表本身就是
            //   <w:tblW w:w="0" w:type="auto"/> + 无 <w:tblGrid>
            // —— 也就是说「产物第一张表结构不完整」不是 buildTable 的 bug，
            //    而是模板原样继承过来的。python-docx 读这种表直接抛
            //   InvalidXmlError: required <w:tblGrid> child element not present。
            //
            // 注意：doc.getTables() 只返回 POI 缓存的表格快照，新建并搬运过的表格
            // （insertTableAfter）对 POI 而言已「游离」，可能出现在也可能不出现在这里；
            // 重复跑一遍 normalizeTableXml 是幂等的（已存在则不重建），所以安全。
            int tplTables = 0;
            try {
                List<XWPFTable> tables = doc.getTables();
                if (tables != null) {
                    for (XWPFTable t : tables) {
                        if (t == null) continue;
                        try {
                            normalizeTableXml(t, 1);
                            tplTables++;
                        } catch (Throwable e) {
                            log.warn("模板表格规范化失败，跳过：{}", e.getMessage());
                        }
                    }
                }
            } catch (Throwable e) {
                log.warn("遍历模板表格失败（不影响正文替换）：{}", e.getMessage());
            }
            log.info("模板原生表格规范化：{} 张", tplTables);

            // 🔴 2026-11-21（第三轮，用户「都是目标井的数据」的最后一道关）
            //
            //    段落已经清干净了，但**表格里还整整齐齐躺着上一口井的数据**。
            //    实测 _gen9 产物 8 张表与模板逐格完全相同 —— 换句话说表格一行新
            //    数据都没有，全是原样继承。最刺眼的是这几张：
            //        表3  安13-11井组排采情况     → 安13-11-3平2  5.44  38.00 …
            //        表4  安13-11井组压裂情况     → 安13-11-3平2  879   8  第一段 …
            //        表5~8 安13-7-3平N井压裂点参数 → 分段/簇号/MD/TVD/井斜角
            //    对目标井（AN137）来说，这些全是邻井数据，出现在成品里等于是
            //    把别人井的参数当成自己的设计依据 —— 比正文残留更危险，
            //    因为它长得像「确凿的数据表」。
            //
            //    处理口径与段落保持一致：**拿不到目标井数据就留空**。
            //    但表格不能整张删（结构本身是模板的一部分，删了章节就空了），
            //    所以只清「数据格」，保留：
            //      · 第 1 行（表头）
            //      · 区分信息列（分段/簇号/井号/项目/序号…）—— 这些是行的身份，
            //        不是井的测量值，清掉会让表彻底失去可读性
            //      · 纯数字以外的分类词（「第一段」「前置液」）如果是行标识也保留
            int clearedCells = clearTemplateTableData(doc);
            log.info("模板原生表格数据清理：共清空 {} 个非目标井数据单元格", clearedCells);

            // 🔴 2026-11-22（第四轮）：图题/表题里的邻井井名。
            //
            //    实测产物残留：「附图2  马平206井导向图」「图4 安13-7-3平2井压裂施工曲线」。
            //    这些是模板作者做样板时插的邻井图，图本身随模板保留（不能删，删了这节就空了），
            //    但题注里的井名必须换成目标井 —— 否则交付文档里明晃晃写着别人的井号。
            //
            //    只改「题注行」（isCaptionText 命中），且只替换**非目标井**的井号，
            //    绝不碰表格里的井号列（那是「按井筛选」逻辑负责的）。
            int fixedCaptionWells = fixCaptionWellNames(doc, wellName);
            if (fixedCaptionWells > 0) {
                log.info("图题/表题井名修正：{} 处", fixedCaptionWells);
            }

            logTemplateDiagnostics(doc, headingTitles, generated);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.write(out);
            byte[] filled = out.toByteArray();
            // 🔴 2026-11-21 用户要求：「生成的文档中也不需要在展示批注了」。
            //    模板批注是「写文档时的数据获取指引」，产物是给甲方看的成品，
            //    里面挂着一堆「单段」「字体：宋体五号」的批注既不合规也很怪。
            //    所以落盘最后一步统一把批注从产物里剥掉（document.xml 锚点 +
            //    comments.xml / commentsExtended.xml + rels + [Content_Types].xml）。
            //    必须在 doc.write 之后做 —— POI 不提供删除批注的 API，只能走 ZIP 层。
            return stripAllComments(filled);
        }
    }

    /**
     * 从产物 docx 里彻底移除批注（返回不再含任何批注痕迹的字节）。
     *
     * <p><b>为什么要动五个地方</b>：只删 {@code comments.xml} 会让 Word 打开时报
     * 「文档包含无法读取的内容」（关系还在、锚点还在、Content_Types 还声明着）；
     * 只删 {@code document.xml} 里的锚点又会留一个孤儿 comments part。
     * 五处必须一起处理：
     * <ol>
     *   <li>{@code word/document.xml}：删 {@code <w:commentRangeStart/>}、
     *       {@code <w:commentRangeEnd/>}、以及承载 {@code <w:commentReference/>} 的整个 run；</li>
     *   <li>丢弃 {@code word/comments.xml}、{@code word/commentsExtended.xml}
     *       等所有 {@code comments*} 部件；</li>
     *   <li>{@code word/_rels/document.xml.rels}：删指向批注部件的 Relationship；</li>
     *   <li>{@code [Content_Types].xml}：删对应 Override；</li>
     *   <li>其余条目原样字节复制（不重新压缩图片，避免体积膨胀/失真）。</li>
     * </ol>
     *
     * <p><b>失败必须吞掉</b>：清批注是附加要求，正文与表格才是核心。
     * 任何异常都返回原始字节，保证用户一定能拿到文档。
     */
    private byte[] stripAllComments(byte[] docx) {
        if (docx == null || docx.length == 0) return docx;
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(docx.length);
        int dropped = 0;
        try (java.util.zip.ZipInputStream zin =
                     new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(docx));
             java.util.zip.ZipOutputStream zout = new java.util.zip.ZipOutputStream(bos)) {
            java.util.zip.ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                byte[] data = readAll(zin);

                // ① 批注部件整体丢弃
                if (name.startsWith("word/comments")) {
                    dropped++;
                    continue;
                }

                if ("word/document.xml".equals(name)) {
                    String xml = new String(data, java.nio.charset.StandardCharsets.UTF_8);
                    String cleaned = stripCommentXml(xml);
                    if (!cleaned.equals(xml)) {
                        data = cleaned.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    }
                } else if ("word/_rels/document.xml.rels".equals(name)) {
                    String xml = new String(data, java.nio.charset.StandardCharsets.UTF_8);
                    // 删「Target 指向 comments*.xml」的关系，不管 Relationship 的属性顺序
                    String cleaned = xml.replaceAll(
                            "<Relationship\\b[^>]*Target=\"[^\"]*comments[^\"]*\"[^>]*/>", "");
                    if (!cleaned.equals(xml)) {
                        data = cleaned.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    }
                } else if ("[Content_Types].xml".equals(name)) {
                    String xml = new String(data, java.nio.charset.StandardCharsets.UTF_8);
                    String cleaned = xml.replaceAll(
                            "<Override\\b[^>]*PartName=\"/word/comments[^\"]*\"[^>]*/>", "");
                    if (!cleaned.equals(xml)) {
                        data = cleaned.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    }
                }

                java.util.zip.ZipEntry ne = new java.util.zip.ZipEntry(name);
                ne.setTime(e.getTime());
                zout.putNextEntry(ne);
                zout.write(data);
                zout.closeEntry();
            }
            log.info("产物批注清除完成：移除批注部件 {} 个", dropped);
        } catch (Throwable ex) {
            log.warn("产物批注清除失败（不影响正文，返回含批注产物）：{}", ex.toString());
            return docx;
        }
        return bos.toByteArray();
    }

    /**
     * 从 {@code document.xml} 里剔掉全部批注锚点。
     *
     * <p>🔴 三个标签要区别对待：
     * <ul>
     *   <li>{@code <w:commentRangeStart w:id="N"/>} / {@code <w:commentRangeEnd w:id="N"/>}
     *       —— 空的区间标记，直接删；</li>
     *   <li>{@code <w:commentReference w:id="N"/>} —— 藏在 {@code <w:r>} 里，
     *       <b>必须连同整个 run 一起删</b>。只删标签会留下一个空 run，
     *       Word 打开时虽然不报错，但插入点光标会在那个位置「卡住」一次。</li>
     * </ul>
     */
    private String stripCommentXml(String xml) {
        if (xml == null || xml.isEmpty()) return xml;
        if (!xml.contains("commentRange") && !xml.contains("commentReference")) return xml;
        return xml
                .replaceAll("<w:commentRangeStart[^>]*/>", "")
                .replaceAll("<w:commentRangeEnd[^>]*/>", "")
                .replaceAll("<w:r>(?:(?!</w:r>)[\\s\\S])*?<w:commentReference[^>]*/>"
                        + "(?:(?!</w:r>)[\\s\\S])*?</w:r>", "");
    }

    /**
     * 把【输出形态】指令写进 docx 的 comments.xml，返回重打包后的字节。
     *
     * <h3>为什么必须走 ZIP 层</h3>
     * <p>POI 3.17 的 {@code XWPFComment} 是只读视图，没有任何 setText/appendText，
     * {@code XWPFDocument} 也不暴露 comments part 的可写入口。想改批注正文，
     * 只能拆包 → 改 {@code word/comments.xml} → 重新打包。
     *
     * <h3>为什么按「正文原文匹配」而不是按 id</h3>
     * <p>批注 id 在模板里是稳定的（{@code readAnnotations} 就是按 id 读的），
     * 但同一份模板可能被 {@code fillTemplateBody} 反复处理，
     * 且调用方传来的 {@code annotations} 未必来自这份模板（可能是库里存的旧记录）。
     * 用「原文 + 锚定类型」匹配更稳：批注正文是用户在 Word 里手写的自然语言，
     * 几十条批注里几乎不可能出现两条完全一样的正文。
     * 匹配不到就不改 —— 宁可少改，也绝不能把形态指令贴到错误的批注上。
     *
     * <h3>失败必须不影响产物</h3>
     * <p>写批注是「附加价值」，正文能不能用才是核心。任何异常都吞掉并返回原始 filled，
     * 绝不因为改批注失败就让用户拿不到文档。
     */
    private byte[] writeShapeDirectiveToComments(byte[] docx, List<AnnotationInfo> annotations) {
        if (docx == null || docx.length == 0) return docx;
        if (annotations == null || annotations.isEmpty()) return docx;

        // 建「原文 → 带指令正文」映射。只收正文里确实带了【输出形态】的，
        // 且必须能从带指令的文本里还原出原文（以原文为前缀），否则不知道该匹配谁。
        Map<String, String> repl = new LinkedHashMap<>();
        for (AnnotationInfo info : annotations) {
            if (info == null) continue;
            String withShape = info.getContent();
            if (withShape == null || !withShape.contains("【输出形态】")) continue;
            String origin = withShape.substring(0, withShape.indexOf("【输出形态】")).trim();
            if (origin.isEmpty()) continue;          // 原文为空 → 无法定位，跳过
            repl.put(origin, withShape);
        }
        if (repl.isEmpty()) {
            log.info("产物批注回写：进参 {} 条批注，无一带【输出形态】可回写（批注为纯段落锚定属正常）",
                    annotations.size());
            return docx;
        }
        log.info("产物批注回写：进参 {} 条批注，可定位 {} 条", annotations.size(), repl.size());

        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(docx.length + 8192);
        try (java.util.zip.ZipInputStream zin =
                     new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(docx));
             java.util.zip.ZipOutputStream zout = new java.util.zip.ZipOutputStream(bos)) {
            java.util.zip.ZipEntry e;
            int touched = 0;
            while ((e = zin.getNextEntry()) != null) {
                byte[] data = readAll(zin);
                if ("word/comments.xml".equals(e.getName())) {
                    String xml = new String(data, java.nio.charset.StandardCharsets.UTF_8);
                    String patched = patchCommentsXml(xml, repl);
                    if (!patched.equals(xml)) {
                        touched = repl.size();   // 有改动（具体条数下面日志里再核）
                        data = patched.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    }
                }
                java.util.zip.ZipEntry ne = new java.util.zip.ZipEntry(e.getName());
                ne.setTime(e.getTime());
                zout.putNextEntry(ne);
                zout.write(data);
                zout.closeEntry();
            }
            log.info("产物批注回写形态指令：待匹配 {} 条，comments.xml {}",
                    repl.size(), touched > 0 ? "已改写" : "无匹配");
        } catch (Throwable ex) {
            log.warn("产物批注回写形态指令失败（不影响正文，返回未改写产物）：{}", ex.toString());
            return docx;
        }
        return bos.toByteArray();
    }

    /**
     * 在 comments.xml 里按「批注段落纯文本 == 原文」逐条替换成带指令的文本。
     *
     * <p>做法：把每个 {@code <w:comment ...>...</w:comment>} 块取出来，抽出它的全部
     * {@code <w:t>} 文本拼成 plain；若 plain 命中 map，就把块内**第一个** {@code <w:t>}
     * 的内容换成带指令文本，其余 {@code <w:t>} 清空（避免原文字重复出现一次）。
     * 换行用 {@code <w:br/>} 表达，用户在 Word 批注面板看到的就是
     * 「原文 ↵ 【输出形态】…」两段。
     *
     * <p>用 {@code Matcher.appendReplacement} 逐块拼接而不是 {@code String.replace}：
     * 替换文本里含 {@code $} / {@code \} 时，{@code appendReplacement} 会当分组引用解析，
     * 必须先 {@code Matcher.quoteReplacement}。批注正文是用户手写的，出现这两个字符完全可能。
     */
    private String patchCommentsXml(String xml, Map<String, String> repl) {
        if (xml == null || xml.isEmpty()) return xml;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<w:comment\\s[^>]*>.*?</w:comment>", java.util.regex.Pattern.DOTALL)
                .matcher(xml);
        StringBuilder sb = new StringBuilder(xml.length() + 8192);
        int hit = 0;
        while (m.find()) {
            String block = m.group();
            StringBuilder plain = new StringBuilder();
            java.util.regex.Matcher t = java.util.regex.Pattern
                    .compile("<w:t(?:\\s[^>]*)?>(.*?)</w:t>", java.util.regex.Pattern.DOTALL)
                    .matcher(block);
            while (t.find()) plain.append(t.group(1));

            // comments.xml 里的文本是 XML 转义态，先还原再和内存里的原文比对
            String origin = plain.toString()
                    .replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&#10;", "\n").replace("&amp;", "&").trim();
            String target = repl.get(origin);
            if (target == null) {
                continue;   // 不命中就不动这个块（appendReplacement 由下面的 find 循环自然保留）
            }

            String patchedBlock = replaceCommentText(block, target);
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(patchedBlock));
            hit++;
        }
        m.appendTail(sb);
        if (hit > 0) {
            log.info("产物批注改写成功 {} 条（共待匹配 {} 条）", hit, repl.size());
        }
        return sb.toString();
    }

    /**
     * 把单个 {@code <w:comment>} 块里的文本换成 {@code text}（含换行）。
     *
     * <p>🔴 {@code <w:br/>} <b>绝不能写在 {@code <w:t>} 里面</b>。这是本轮踩的坑：
     * 第一版把「原文 + br + 【输出形态】…」整块塞进同一个
     * {@code <w:t xml:space="preserve">}，Word 会把 {@code <w:br/>} 当**纯文本**显示，
     * 用户在批注面板看到的是「单段&lt;w:br/&gt;【输出形态】…」—— 比不换行更糟。
     * {@code <w:br/>} 是 run 级元素，必须与 {@code <w:t>} 平级、位于两个 run 之间。
     *
     * <p>做法：把第一个 {@code <w:t>} 连同它所在的 {@code <w:r>} 整个替换成
     * 「rPr + 第一行」的 run 序列，其余 {@code <w:t>} 清空（保留空 run，不删 ——
     * 删空 run 只剩 {@code </w:r>} 会让 Word 报「文件已损坏」）。
     * 原 run 的 {@code <w:rPr>} 必须保留并套到每一段上，否则批注字号/字体会跳变。
     */
    private String replaceCommentText(String block, String text) {
        String[] lines = text.split("\n", -1);

        java.util.regex.Matcher t = java.util.regex.Pattern
                .compile("(<w:t(?:\\s[^>]*)?>)(.*?)(</w:t>)", java.util.regex.Pattern.DOTALL)
                .matcher(block);
        StringBuilder out = new StringBuilder(block.length() + text.length() + 128);
        int idx = 0;
        boolean first = true;
        while (t.find()) {
            if (first) {
                // 往前找这个 <w:t> 所属 <w:r> 的起点，才能整块换掉
                String before = block.substring(idx, t.start());
                int rs = Math.max(before.lastIndexOf("<w:r>"), before.lastIndexOf("<w:r "));
                if (rs >= 0) {
                    out.append(before, 0, rs);
                    // 原 run 的 rPr 保留（字号/字体和 Word 里一致）
                    String runHead = before.substring(rs);
                    String rpr = "";
                    int ps = runHead.indexOf("<w:rPr>");
                    if (ps >= 0) {
                        int pe = runHead.indexOf("</w:rPr>", ps);
                        if (pe > ps) rpr = runHead.substring(ps, pe + "</w:rPr>".length());
                    }
                    out.append("<w:r>").append(rpr)
                       .append("<w:t xml:space=\"preserve\">").append(escXml(lines[0]))
                       .append("</w:t></w:r>");
                    // 其余行：独立 <w:r><w:br/></w:r> + 文本 run
                    for (int i = 1; i < lines.length; i++) {
                        out.append("<w:r>").append(rpr).append("<w:br/></w:r>")
                           .append("<w:r>").append(rpr)
                           .append("<w:t xml:space=\"preserve\">").append(escXml(lines[i]))
                           .append("</w:t></w:r>");
                    }
                    // 跳过原 run 的收尾 </w:r>（紧跟 </w:t> 之后），避免留下孤立的闭合标签
                    int tail = block.indexOf("</w:r>", t.end());
                    idx = tail >= 0 ? tail + "</w:r>".length() : t.end();
                    first = false;
                    continue;
                }
            }
            // 兜底路径（找不到 <w:r>）或后续 <w:t>：内容清空，标签结构原样保留
            out.append(block, idx, t.start());
            out.append(t.group(1)).append(first ? escXml(lines[0]) : "").append(t.group(3));
            idx = t.end();
            first = false;
        }
        out.append(block, idx, block.length());
        return out.toString();
    }

    private String escXml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private byte[] readAll(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }

    /** 取 body 中指定下标处的段落（不是段落则返回 null）。 */
    private XWPFParagraph findParagraphAt(List<IBodyElement> body, int idx) {
        if (body == null || idx < 0 || idx >= body.size()) return null;
        IBodyElement el = body.get(idx);
        return el instanceof XWPFParagraph ? (XWPFParagraph) el : null;
    }

    /**
     * 清洗大模型输出，转成「一行一个可写入 Word 的纯文本」。
     *
     * <p>模型被要求「按 Markdown 写」时会给一堆标记，这些标记直接落进 Word 就是
     * 满屏 {@code ###} 和 {@code |---|}。而我们的模板是按「标题样式 + 普通段落」组织的，
     * 所以这里必须做一次降维：
     * <ul>
     *   <li>Markdown 标题行 {@code ### 3.1 xxx} → 去掉井号，保留文字；</li>
     *   <li>表格分隔行 {@code |---:|---|} → 整行丢弃；</li>
     *   <li>表格数据行 {@code | a | b |} → 改写成「a：b；…」，保住信息且不再是裸竖线；</li>
     *   <li>列表项 {@code - xxx} / {@code 1. xxx} → 保留文字，前缀换成 {@code ·}／原文；</li>
     *   <li>{@code **加粗**} → 去星号。</li>
     * </ul>
     * 注意：这张方法只处理「非表格」行。表格由 {@link #parseContentBlocks} 单独识别并
     * 还原成真正的 Word 表格（见 {@link #appendTable}），不会走到这里 ——
     * 早期版本把表格拼成分号串是错的，等于把表毁掉。
     */
    private List<String> cleanGeneratedLines(String content) {
        List<String> out = new ArrayList<>();
        String[] rawLines = content.split("\r?\n");
        for (String orig : rawLines) {
            if (orig == null) continue;
            String ln = orig.trim();
            if (ln.isEmpty()) continue;

            // 1) 表格分隔行 |---|---| 整体丢弃
            if (ln.matches("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?$")) continue;

            // 1.5) HTML 表格残留：整行只有标签（<tr> / </tr> / <td>x</td> / </table> …）
            //
            // 🔴 实测坑（67 节端到端，第 3 章）：模型偶尔把表格写成 HTML 而不是
            //    Markdown 管道表。parseContentBlocks 的 isTableRow() 只认「以 | 开头
            //    且以 | 结尾」，HTML 的 <tr> 直接漏进普通段落分支，
            //    最终成品 Word 里出现一条正文段落，内容就是两个字「<tr>」。
            //
            //    处理分两种：
            //      · 纯标签 / 只有空白 → 整行丢弃；
            //      · <td>a</td><td>b</td> 这种「一行里多个单元格」→ 抽成「a；b」文本
            //        （信息不丢，且比留一堆尖括号可读）。真正的表格还原仍然只走
            //        Markdown 管道表这一条路，这里只是兜底，不试图猜 HTML 表结构。
            if (ln.startsWith("<") && ln.endsWith(">")) {
                String stripped = ln.replaceAll("</?\\s*(tr|thead|tbody|tfoot|table|td|th|caption)\\b[^>]*>", " ")
                        .trim();
                if (stripped.isEmpty()) continue;              // 只有标签 → 丢
                if (!stripped.contains("<")) {
                    // 标签间有文字：多个单元格内容以空白分隔 → 统一成「；」串
                    String joined = stripped.replaceAll("\\s{2,}", "；").trim();
                    if (!joined.isEmpty()) out.add(joined);
                }
                continue;
            }

            // 2) 表格数据行 → 键值串（只有在没有配对成表格时才走这里，纯兜底）
            if (ln.startsWith("|") && ln.endsWith("|") && ln.length() > 2) {
                String inner = ln.substring(1, ln.length() - 1);
                String[] cells = inner.split("\\|", -1);
                List<String> vals = new ArrayList<>();
                for (String c : cells) {
                    String v = c.trim().replaceAll("^\\*\\*|\\*\\*$", "").trim();
                    // 纯分隔符格（---）跳过
                    if (v.matches("^:?-{2,}:?$")) continue;
                    if (!v.isEmpty()) vals.add(v);
                }
                if (vals.isEmpty()) continue;
                out.add(String.join("；", vals));
                continue;
            }

            // 3) Markdown 标题 → 纯文本
            String s = ln.replaceFirst("^#{1,6}\\s*", "").trim();

            // 4) 列表项前缀统一
            s = s.replaceFirst("^[-*+]\\s+", "· ").trim();
            s = s.replaceFirst("^(\\d+)[.、)]\\s+", "$1. ").trim();

            // 5) 去掉加粗/斜体标记
            s = s.replace("**", "").replace("__", "").trim();

            // 5.5) 🔴 占位标记统一清空（2026-11-21 第三轮，用户要求「提取不到的留空」）
            //
            //   即便提示词已经明令禁止，模型仍会为了「显得完整」而输出一堆标记：
            //   实测 _gen8 产物里【待填写】91 处、【系统自动获取】71 处，
            //   成品读起来是「井号：【待填写】/ 完钻井深：【系统自动获取】」——
            //   用户看到的就是「内容不干净」。他要的是**空**，不是「标注清楚哪里缺」。
            //
            //   两条处理路径，顺序不能反：
            //     ① 整行就是一个标记（如「【待填写】」独占一行）→ 整行丢弃，
            //        否则会留下一个孤零零的空段落把排版撑开；
            //     ② 「项名：标记」形式 → 只保留「项名：」，冒号后清空。
            //        这样「井号：【待填写】」变成「井号：」，用户自己一眼看出该填什么。
            String noMark = stripPlaceholderMarks(s);
            if (noMark.isEmpty()) continue;          // 只剩标记 → 整行不要
            s = noMark;

            // 5.6) 🔴 空壳项过滤（2026-11-22 第四轮，本轮最关键的兜底）
            //
            //   用户拿范本做标尺后，差距暴露出唯一的最大项：
            //      范本 长平39-4：181 非空段，其中「项名+冒号空着」只有 7 段（3.9%）
            //      产物 安13-5-3平1：1,168 非空段，其中「项名+冒号空着」837 段（71.7%）
            //   即产物 82% 的段落是字段名清单，真正有信息量的正文只剩 207 段。
            //   范本里「1、通井」是一条能直接施工的规格：
            //      「用D116mm*2.5m橄榄形通井规+油管通井至人工井底，油管用油管规通过。」
            //   产物里同一个位置是：
            //      「1. 通井：通井深度：；通井规外径：；通井规长度：；通井液类型：…」
            //
            //   提示词已经改成「拿不到就整行不写」，但**不能只靠提示词**：
            //   落盘是最后一环，模型不听话时这里必须能挡住，否则用户又要重来一遍。
            //
            //   判据（宁可少删，不可误删）：
            //      · 整行以冒号结尾
            //      · 冒号前不含句末标点（。；），否则是自然语句
            //      · 冒号前不含顿号分隔的多个「A：B」片段（那是键值串，另有用途）
            //      · 冒号前长度 ≤ 24（项名不会更长；「注：」这类短说明也在此列，但见下）
            //   放行例外：「注：」「备注：」「说明：」等**引导词**必须保留，
            //   它们后面往往跟着真正的正文（下一段），删掉会打断上下文。
            if (isBareLabelLine(s)) {
                continue;
            }

            // 6) 行内残存的 HTML 表格标签：正文里偶尔夹一个 </td> 或 <tr>。
            //    不整行丢弃（那会吞掉正文字），只把标签本身抹掉再收尾。
            if (s.indexOf('<') >= 0) {
                s = s.replaceAll("</?\\s*(tr|thead|tbody|tfoot|table|td|th|caption)\\b[^>]*>", "")
                        .replaceAll("\\s{2,}", " ").trim();
                if (s.isEmpty()) continue;
            }

            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    /**
     * 判断一行是不是「只有标签、没有值」的空壳项（如「井号：」「前置液量：」）。
     *
     * <p>这是 2026-11-22 第四轮加的兜底：提示词已改成「拿不到就整行不写」，
     * 但落盘是最后一环，模型不听话时必须在这里挡住，否则产物又是 837 段字段名清单。
     *
     * <p><b>判据必须保守</b>——误删一句正文的代价，比多留一行空标签大得多。
     * 所以只要有一点「这是自然语言」的迹象就放行：
     * <ul>
     *   <li>不含冒号 → 放行</li>
     *   <li>不是以冒号结尾 → 放行（「射孔方式：油管传输」有值，保留）</li>
     *   <li>冒号前有句末标点 → 放行（「设计原则是：」是句子开头）</li>
     *   <li>冒号前有顿号/分号分隔的多段 → 可能是「A：1；B：」这类键值串，放行</li>
     *   <li>是「注/备注/说明/要求/其/具体」这类引导词 → 放行（后面常接正文）</li>
     * </ul>
     */
    private boolean isBareLabelLine(String line) {
        if (line == null) return false;
        String s = line.trim();
        if (s.isEmpty()) return false;

        // 必须整行以冒号结尾（半角冒号后可能跟空白，已在调用方 trim）
        if (!s.endsWith("：") && !s.endsWith(":")) return false;

        String head = s.substring(0, s.length() - 1).trim();
        if (head.isEmpty()) return true;                 // 整行就是一个「：」，无意义

        // 太长 → 是句子，不是项名
        if (head.length() > 24) return false;

        // 含句末标点 → 自然语句（「本井压裂目的为：」这类也放行，宁可留着）
        if (head.contains("。") || head.contains("；") || head.contains(";")) return false;

        // 键值串迹象：「A：1；B：」→ 前面已经有成对的键值，不是纯标签
        if (head.contains("：") || head.contains(":")) return false;

        // 引导词例外
        String[] leads = {"注", "备注", "说明", "要求", "具体", "其", "附", "详见",
                "包括", "如下", "以下", "其中", "例如", "如表", "见图", "如图"};
        for (String lead : leads) {
            if (head.equals(lead) || head.startsWith(lead)) return false;
        }

        // 含逗号 → 像短语而非项名（「经研究决定按下列要求：」）
        if (head.contains("，") || head.contains(",")) return false;

        // 到这里基本可以确定是「项名：」空壳
        return true;
    }

    /**
     * 抹掉大模型输出的「占位标记」，把「项名：标记」收成「项名：」。
     *
     * <p><b>用户原话</b>：「如果提取不到的留空」。标记字样（待填写 / 待补充 /
     * 系统自动获取 / 详见××）本身就是一种「内容」——它会让成品看起来满是待办，
     * 而且不同的标记混用（实测同一次生成里同时出现【待填写】91 处和
     * 【系统自动获取】71 处）连口径都不统一。统一清空之后，缺什么一目了然。
     *
     * <p><b>为什么必须保留「项名：」而不是整行删掉</b>：「井号：」留着，
     * 用户知道这行要填井号；整行删掉就变成「文档里根本没这一项」，
     * 反而要回去翻模板才知道漏了什么。
     *
     * <p>注意：只处理<b>行尾</b>或<b>整行</b>的标记。正文里偶尔出现的
     * 「详见附表 3」是合法引用，不在清理范围内（正则要求标记前是
     * 冒号/等号/括号/行首，或标记后直接到行尾）。
     */
    private String stripPlaceholderMarks(String line) {
        if (line == null || line.isEmpty()) return "";
        String s = line.trim();
        // 各种括法都要认：全角【】、（）、[]、以及裸写
        String marks = "(?:【\\s*(?:待填写|待补充|待定|待核实|系统自动获取|待录入|待确认|略)\\s*】"
                + "|\\[\\s*(?:待填写|待补充|待定|系统自动获取)\\s*\\]"
                + "|（\\s*(?:待填写|待补充|待定|系统自动获取|略)\\s*）"
                + "|\\(\\s*(?:待填写|待补充|待定|系统自动获取|略)\\s*\\))";
        String placeholder = "（本项未提取到目标井数据，待补充）";
        s = s.replace(placeholder, "");

        // ① 整行只有标记（可带前后空白与「：」）
        if (s.matches("^[：:；;\\s]*" + marks + "[：:；;\\s]*$")) return "";

        // ② 「项名：<标记>」或「项名：<标记>（补充说明）」→ 保留项名和分隔符
        s = s.replaceAll("([：:=＝])\\s*" + marks + "[^\\n]*$", "$1");

        // ③ 标记夹在句中（「井号【待填写】，位于…」）→ 只抹掉标记本身，保留句子
        s = s.replaceAll(marks, "");

        // ④ 清完留下「：」结尾但前面没有项名的（「：」独占行）→ 丢弃
        if (s.matches("^[：:；;\\s]*$")) return "";
        return s.trim();
    }

    /**
     * 一个可写入 Word 的内容块：普通段落（可能多行），或者一张 Markdown 表格。
     *
     * <p>分块而不是拍平，是因为表格必须按「二维结构」还原成 Word 表格；
     * 一旦拍平成文本行，列对齐关系就永久丢失了。
     */
    private static class Block {
        /** true = 表格块（用 rows），false = 段落块（用 lines） */
        final boolean table;
        final List<String> lines = new ArrayList<>();
        /** 表格行 × 列；第一行是表头 */
        final List<List<String>> rows = new ArrayList<>();
        /**
         * 本块之前的<b>非表格行数</b>（段落流中的插入位置）。
         *
         * <p><b>为什么需要这个下标（实测踩过的坑）</b>：最初表格统一追加到章末，
         * 结果第三章模型输出 7 张表 → 7 张表连续堆在「3.1 设计依据」标题下面，
         * 而原本夹在表之间的正文全被挤到后面，用户打开文档看到的是
         * 「标题 → 表 → 表 → 表 → …→ 正文」，彻底失去可读性。
         * 记录「前面已经有几行正文」后，就能把表插回它在原文里的位置。
         */
        int atLine = 0;

        /**
         * 本段是 Markdown 标题（{@code ### 3、本区块渗透率}）时的层级，0 = 普通正文。
         *
         * <p><b>为什么必须记下来（2026-11-21 实测的真凶之一）</b>：
         * {@code cleanGeneratedLines} 遇到 {@code ### xxx} 时只剥掉 {@code #} 号，
         * 把文字当**普通正文段落**插入。于是「3、本区块渗透率」这种小节标题
         * 被写成正文样式的一段话，在产物里看起来就和模板原文一模一样 ——
         * 我们在核验时把它当成「模板残留 12 段」，其实有 3 段是这么来的。
         *
         * <p>现在把层级带出来：{@code insertParagraphsAfterCtp} 会给它加粗，
         * 既保住结构可读性，也不会再和模板残留混淆。
         */
        int headingLevel = 0;

        Block(boolean table) { this.table = table; }
    }

    /**
     * 把大模型输出的 Markdown 文本解析成「段落块」与「表格块」的有序序列。
     *
     * <p>识别规则（只认「正规」的 Markdown 表格，宁可漏认也不要错认）：
     * 连续的以 {@code |} 开头结尾的行，且其中至少有一行是 {@code |---|---|} 形式的分隔行，
     * 才认定为一张表。这样 {@code | 只是一根竖线 |} 这种偶发文本不会被误当成表。
     */
    private List<Block> parseContentBlocks(String content) {
        List<Block> blocks = new ArrayList<>();
        if (content == null || content.trim().isEmpty()) return blocks;

        String[] raw = content.split("\r?\n");
        Block para = new Block(false);
        int i = 0;
        while (i < raw.length) {
            String ln = raw[i] == null ? "" : raw[i].trim();

            // 试图从当前位置起匹配一张表
            if (isTableRow(ln)) {
                int j = i;
                List<String> seg = new ArrayList<>();
                while (j < raw.length) {
                    String s = raw[j] == null ? "" : raw[j].trim();
                    if (!isTableRow(s)) break;
                    seg.add(s);
                    j++;
                }
                boolean hasSep = false;
                for (String s : seg) {
                    if (isTableSeparator(s)) { hasSep = true; break; }
                }
                if (hasSep && seg.size() >= 2) {
                    // 收尾当前段落块
                    if (!para.lines.isEmpty()) { blocks.add(para); para = new Block(false); }

                    Block tb = new Block(true);
                    // 记下「这张表前面已经有多少行正文」，据此把它插回原位
                    tb.atLine = lineCount(blocks);
                    for (String s : seg) {
                        if (isTableSeparator(s)) continue;
                        tb.rows.add(splitTableRow(s));
                    }
                    // 🔴🔴 空壳表判据（2026-11-22 实测）：模型只给「表头行 + 分隔行」时
                    //    seg.size()==2 → rows 只剩表头 1 行 → 它既不是数据也不是表体，
                    //    回填阶段必然「模型表 0 张」，用户看到的是「表格提取不到数据」。
                    //    这是<b>输出不完整</b>，不是模板没数据 —— 必须显式记下来，
                    //    否则排查时会被误判成「模板里本来就没这张表」。
                    int dataRows = tb.rows.size() - 1;   // 扣掉表头行
                    if (dataRows <= 0) {
                        log.warn("[空壳表] 模型只输出了表头没有数据行（表头={}），该表无法回填；"
                                        + "本条对应锚点段之后 {} 行处，列数见下：{}",
                                tb.rows.isEmpty() ? "?" : abbrev(String.join(" | ", tb.rows.get(0)), 80),
                                tb.atLine,
                                tb.rows.isEmpty() ? 0 : tb.rows.get(0).size());
                    } else if (log.isDebugEnabled()) {
                        log.debug("[表格解析] 表头 1 行 + 数据 {} 行，{} 列", dataRows,
                                tb.rows.get(0).size());
                    }
                    if (!tb.rows.isEmpty()) blocks.add(tb);
                    i = j;
                    continue;
                }
            }

            // 🔴 Markdown 标题行必须**单独成块**并记住层级（2026-11-21 实测）。
            //
            //    旧逻辑让 `### 3、本区块渗透率` 走 cleanGeneratedLines，那里只剥掉
            //    `#` 号、把文字并进当前段落 —— 结果小节标题被写成普通正文的一段，
            //    在成品里和模板原文长得一模一样，核验时被误判成「模板残留」。
            //    现在拆出来：一个 ### 块 → 一个加粗段落，位置与层级都不丢。
            int hash = markdownHeadingLevel(ln);
            if (hash > 0) {
                if (!para.lines.isEmpty()) { blocks.add(para); para = new Block(false); }
                List<String> hLines = cleanGeneratedLines(ln);
                if (!hLines.isEmpty()) {
                    Block hb = new Block(false);
                    hb.headingLevel = hash;
                    hb.atLine = lineCount(blocks);
                    hb.lines.addAll(hLines);
                    blocks.add(hb);
                }
                i++;
                continue;
            }

            // 普通行：走清洗逻辑，一次性处理整行
            List<String> cleaned = cleanGeneratedLines(ln);
            para.lines.addAll(cleaned);
            i++;
        }
        if (!para.lines.isEmpty()) blocks.add(para);
        return blocks;
    }

    /** 返回 Markdown 标题的层级（1~6），非标题行返回 0。 */
    private int markdownHeadingLevel(String line) {
        if (line == null) return 0;
        String t = line.trim();
        if (!t.startsWith("#")) return 0;
        int n = 0;
        while (n < t.length() && t.charAt(n) == '#') n++;
        if (n < 1 || n > 6) return 0;
        // 必须是「### 文字」形式（# 后紧跟空格），否则是正文里的井号
        if (n < t.length() && t.charAt(n) != ' ' && t.charAt(n) != '\t') return 0;
        return t.substring(n).trim().isEmpty() ? 0 : n;
    }

    private boolean isTableRow(String s) {
        if (s == null) return false;
        String t = s.trim();
        return t.length() > 2 && t.startsWith("|") && t.endsWith("|");
    }

    /** 已解析块序列里累计的「非表格行数」，作为后续表格的插入位置。 */
    private int lineCount(List<Block> blocks) {
        int n = 0;
        for (Block b : blocks) if (!b.table) n += b.lines.size();
        return n;
    }

    /**
     * 为一张表挑选「它应该跟着哪一段正文」，返回该段落的 {@code CTP}。
     *
     * @param lineAnchors 本章正文行 → 段落 CTP 的有序映射（含新插入的段落）
     * @param atLine      该表在生成内容中「前面已有几行正文」
     * @return 表格要插在其后的段落；null 表示贴到本章末尾 / 文末
     */
    private CTP pickAnchorCtp(List<CTP> lineAnchors, int atLine) {
        if (lineAnchors == null || lineAnchors.isEmpty()) return null;
        // 表在第 atLine 行正文之后 → 锚点 = 第 atLine-1 个正文段落（0 基）
        int idx = atLine - 1;
        if (idx < 0) {
            // 表在正文最前面（模型先给表再写字）：只能跟前第一段，
            // 让表落在第一个正文段之后 —— 比跑到章末好得多
            idx = 0;
        }
        if (idx >= lineAnchors.size()) idx = lineAnchors.size() - 1;
        CTP c = lineAnchors.get(idx);
        return c == null ? null : c;
    }

    /**
     * 是否 Markdown 表格的分隔行，如 {@code |---|---|}、{@code |:--|--:|}。
     *
     * <p>必须同时含 {@code -} 和（可选）{@code |}，且**只由** {@code | - : 空格} 组成 ——
     * 这样「3-5 m³/min」这种正文里带横杠的内容不会被误判成分隔行。
     */
    private boolean isTableSeparator(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.length() < 3) return false;
        if (!t.contains("-")) return false;
        // 只允许 | - : 空白 四类字符
        if (!t.matches("^[|\\-:\\s]+$")) return false;
        return t.matches("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?$");
    }

    /**
     * 取出「本章」中锚定在表格上的批注。
     *
     * <p>归属判定与 {@link #pickAnnotationsFor} 保持同一口径（章节包含 + 双向），
     * 只是这里还要额外要求 {@code anchorType == table}。
     *
     * <p>🔴🔴 2026-11-22 新增「父章节归一」（{@link #canonicalSectionTitle}）。
     * 实测模板与批注用的是<b>两套章节粒度</b>：
     * <pre>
     *   模板：Heading1「三、压裂工程设计方案」 → 其下 Normal「（2）分段射孔方案」
     *   批注：sectionTitle = 「三、压裂工程设计方案」   ← 只写到一级
     * </pre>
     * 而生成时是按<b>扁平化后的每个标题</b>分别调模型的，于是子章节
     * （如「（2）分段射孔方案」「1、基本数据」）拿到的 {@code title} 与批注
     * 的 {@code sec} 毫无包含关系 → 3 条表格锚点全部漏掉 → 提示词里没有
     * 「必须出表」，模型自然写散文 → 模板表被清空 → 用户看到「表格提取不到数据」。
     *
     * <p>修法：比较前先把两侧都归一到「最近的一级章节」（形如「三、压裂工程设计方案」），
     * 于是子章节也能认领父章节下的表格锚点。
     *
     * <p>为什么参数是 {@code sectionTitle} 而不是 {@code Section}：调用点在
     * {@code fillTemplateBody} 里，那里只有从模板解析出的标题字符串；
     * 如果为了复用 {@code pickAnnotationsFor} 而去构造一个假 Section，反而容易
     * 在别处误用（那个对象本该承载模板原文内容，塞空串会污染其它判断）。
     */
    private List<AnnotationInfo> pickTableAnchoredFor(List<AnnotationInfo> annotations, String sectionTitle) {
        return pickTableAnchoredFor(annotations, sectionTitle, null);
    }

    /**
     * 同上，额外传入「当前所处的一级章节」（调用方沿文档顺序追踪得到）。
     *
     * <p>三档匹配，从严到宽：
     * <ol>
     *   <li>标题相等 / 双向包含（原有口径）</li>
     *   <li>两者归一后的一级章节相等</li>
     *   <li>批注的是本章所属一级章节（{@code topSection}）→ 认领</li>
     * </ol>
     * 第 3 档是给「子章节认领父章节表格锚点」用的：模板把
     * 「（2）分段射孔方案」放在「三、压裂工程设计方案」下面，批注却只写
     * 「三、压裂工程设计方案」—— 不认领就永远匹配不上。
     */
    private List<AnnotationInfo> pickTableAnchoredFor(List<AnnotationInfo> annotations,
                                                     String sectionTitle, String topSection) {
        return pickTableAnchoredFor(annotations, sectionTitle, topSection, -1, -1);
    }

    /**
     * 带上「本节的段落区间」，用于把父章节的表格锚点精确分给某一个子节。
     *
     * <p>🔴 为什么必须带区间（2026-11-22 实测）：只按「批注所属一级章节 == 本节所属一级章节」
     * 认领，会让一级章节下的<b>每个</b>子节都拿到同一批表格锚点。实测「一、基础数据」
     * 下面 6 个章节拿到完全相同的 id=15/28/29（锚点段 72 / 98），于是本该无表的
     * 「3、本区块渗透率」也被要求输出「基本数据表 + 套管数据表」——
     * 模型造不出来，日志记成「模型未产出有效表」，排查时被误判成模型能力问题。
     *
     * <p>传入 {@code selfPara} / {@code nextPara} 后，只有「批注段号落在本节区间」的才认领；
     * 传 -1 表示调用方没有段号信息，退回旧的宽松口径（不应出现在新代码里）。
     */
    private List<AnnotationInfo> pickTableAnchoredFor(List<AnnotationInfo> annotations,
                                                     String sectionTitle, String topSection,
                                                     int selfPara, int nextPara) {
        List<AnnotationInfo> out = new ArrayList<>();
        if (annotations == null || annotations.isEmpty()) return out;
        String title = sectionTitle == null ? "" : sectionTitle.trim();
        String titleCanon = canonicalSectionTitle(title);
        String top = topSection == null ? "" : topSection.trim();
        for (AnnotationInfo a : annotations) {
            if (a == null || !AnchorTypes.requiresTable(a.getAnchorType())) continue;
            String sec = a.getSectionTitle() == null ? "" : a.getSectionTitle().trim();
            if (sec.isEmpty()) {
                // 无归属信息的表格锚点：不参与兜底。理由 —— 全局兜底会把同一张表
                // 补进每一章，产出会比漏表更糟（用户看到 N 张重复表）。
                continue;
            }
            // ① 标题层面直接命中：最可靠，优先
            boolean titleHit = title.isEmpty()
                    || sec.equals(title) || sec.contains(title) || title.contains(sec);
            if (titleHit) { out.add(a); continue; }

            String secCanon = canonicalSectionTitle(sec);
            // ② 归一后一级章节相等（都是同一个一级标题）
            if (!titleCanon.isEmpty() && titleCanon.equals(secCanon)) { out.add(a); continue; }

            // ③ 批注归属本节点所在的一级章节 → 再按段号区间判是否真属于本节
            boolean belongsToTop = !top.isEmpty()
                    && (sec.equals(top) || (!secCanon.isEmpty() && secCanon.equals(top)));
            if (!belongsToTop) continue;

            // 自己没有段号信息（要么就是一级章节本身，要么调用方没传）
            if (selfPara < 0) { out.add(a); continue; }
            // 自己就是一级章节 → 统管本章所有表格锚点
            if (!titleCanon.isEmpty()) { out.add(a); continue; }

            Integer pi = a.getParagraphIndex();
            if (pi == null || pi < 0) continue;
            boolean inRange = pi >= selfPara && (nextPara < 0 || pi < nextPara);
            if (inRange) out.add(a);
        }
        return out;
    }

    /**
     * 把任意层级的章节标题归一成「最近的一级章节」（形如 {@code 三、压裂工程设计方案}）。
     *
     * <p>识别规则（压裂设计的实际情况，实测模板 9 个 Heading1 全是这种形态）：
     * <ul>
     *   <li>中文数字 + 顿号：{@code 一、}…{@code 十一、}</li>
     *   <li>阿拉伯数字 + 顿号：{@code 1、} 不算一级（模板里是二级），所以只认中文数字</li>
     *   <li>本身不是一级标题 → 返回空串，表示「无父章节可用」</li>
     * </ul>
     *
     * <p>🔴 为什么不直接拿模板的 Heading1 祖先关系：生成链路传进来的只有标题字符串
     * （见 {@code fillTemplateBody} 的 sectionTitles 是扁平表），层级在解析时已丢失。
     * 用「标题自带的一级编号」反推是唯一不依赖额外上下文的办法。
     */
    private String canonicalSectionTitle(String t) {
        if (t == null) return "";
        String s = t.trim();
        if (s.isEmpty()) return "";
        // 一级章节：中文数字（一~十一）+ 顿号 + 标题
        if (s.matches("^[一二三四五六七八九十]{1,3}、.{2,}$")) {
            return s;
        }
        return "";
    }

    /**
     * 把「本该是表、却被模型写成段落」的内容摊成一张表。
     *
     * <p>表头优先取批注读到的原表头（{@code anchorContext}，形如
     * {@code 段号 | 井段(m) | 簇数 | 排量(m³/min)}）；读不到时退化为
     * 「序号 | 内容 | 说明」三列 —— 这是个明确标记「需要人工补表头」的形态，
     * 而不是假装知道业务列名。
     *
     * <p>数据行的取法：把段落行按编号前缀（{@code 1、} / {@code （1）} / {@code 1.}）切条，
     * 每条一行。压裂设计里这类「本该是表」的段落几乎都是逐段/逐簇列举，切条后
     * 一行一段正好对应表里一行。
     *
     * @return null 表示没法生成（没有任何可用的数据行），此时按原样保留段落
     */
    private Block synthTableFromParagraphs(List<Block> blocks, AnnotationInfo anchor) {
        List<String> lines = new ArrayList<>();
        for (Block b : blocks) {
            if (!b.table) lines.addAll(b.lines);
        }
        if (lines.isEmpty()) return null;

        // 表头
        List<String> header = new ArrayList<>();
        if (anchor != null && anchor.getAnchorContext() != null
                && anchor.getAnchorContext().contains("|")) {
            for (String c : anchor.getAnchorContext().split("\\|")) {
                String v = c.trim();
                if (!v.isEmpty()) header.add(v);
            }
        }
        if (header.size() < 2) {
            header.clear();
            header.add("序号");
            header.add("内容");
            header.add("说明");
        }

        // 数据行：按编号切条；切不出来就整行一条
        List<List<String>> rows = new ArrayList<>();
        rows.add(new ArrayList<>(header));
        int idx = 1;
        for (String ln : lines) {
            String t = ln == null ? "" : ln.trim();
            if (t.isEmpty()) continue;
            List<String> row = new ArrayList<>();
            row.add(String.valueOf(idx++));
            row.add(t);
            while (row.size() < header.size()) row.add("");
            // 列多于表头：截断（多出来的内容已经在「内容」列里，不会丢信息）
            while (row.size() > header.size()) row.remove(row.size() - 1);
            rows.add(row);
        }
        if (rows.size() <= 1) return null;

        Block tb = new Block(true);
        tb.atLine = lineCount(blocks);
        tb.rows.addAll(rows);
        return tb;
    }

    /** {@code | a | b |} → ["a","b"] */
    private List<String> splitTableRow(String s) {        String inner = s.trim();
        if (inner.startsWith("|")) inner = inner.substring(1);
        if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
        List<String> out = new ArrayList<>();
        for (String c : inner.split("\\|", -1)) {
            String v = c.trim().replaceAll("^\\*\\*|\\*\\*$", "").trim();
            // 🔴 单元格里的占位标记同样要清成空（2026-11-21 第三轮）。
            //    表格是「待填写」最集中的地方 —— 实测某模板「基本数据」表
            //    整张 4×12 的参数表，格子全是【待填写】，用户打开就是一张
            //    「待填写表」，比留白更难读。这里清成空串，Word 单元格显示为空。
            v = stripPlaceholderMarks(v);
            out.add(v);
        }
        return out;
    }

    /**
     * 在指定段落之后插入一张 Word 表格；anchor 为 null 时追加到文末。
     *
     * <p><b>做法：先在文末用 {@code doc.createTable()} 建好，再整块 XML 搬到锚点后面。</b>
     * 为什么绕这一圈 —— POI 3.17 没有「在任意位置新建表格」的公开 API：
     * <ul>
     *   <li>{@code CTBody.insertNewTbl(int)} 只吃 body 一级下标，能把表建在文末；
     *   <li>{@code doc.createTable()} 是唯一能产出「Word 认账」的表格的途径，
     *       但它恒定追加到文末。</li>
     * </ul>
     * 所以：先用 {@code createTable} 拿到一个结构完整的 {@code CTTbl}，
     * 再把这个 {@code CTTbl} 搬到锚点段落的 {@code CTP} 之后。
     *
     * <p><b>🔴 搬运必须用 {@code XmlCursor.moveXml()}，绝不能用裸 DOM
     * {@code removeChild} + {@code insertBefore}/{@code appendChild}（2026-11-22 实测）。</b>
     * 旧实现是：
     * <pre>
     *   oldParent.removeChild(tblNode);                   // 先从文末摘下
     *   parent.insertBefore(tblNode, anchor.getNextSibling());   // 再插到锚点后
     * </pre>
     * 实测结果（67 节全量生成，模型产出 6 张表）：
     * <pre>
     *   构建 Word 表格：6 行 × 5 列   → 表格搬运失败，回退到文末：null
     *   构建 Word 表格：8 行 × 3 列   → 表格搬运失败，回退到文末：null
     *   …6 张表 6 次全部失败，产物里 0 张（document.xml 的 &lt;w:tbl&gt; 仍是模板原有 8 个）
     * </pre>
     * 两点死结：
     * <ol>
     *   <li>{@code removeChild} 一执行，{@code tblNode} 就与文档脱离，POI 内部
     *       {@code body} 的 {@code tables} 快照随之作废；</li>
     *   <li>捕获分支里的 {@code parent.appendChild(tblNode)} 也救不回来 ——
     *       {@code parent} 若本身是已被删除段落的父节点（orphan），append 一样抛
     *       {@code e.getMessage() == null} 的 NPE，于是在日志里只剩「回退到文末：null」，
     *       而表已经彻底不在文档里了。</li>
     * </ol>
     * {@code XmlCursor.moveXml()} 是 XMLBeans 官方的「移动子树」操作：一步完成
     * 摘下 + 插入，期间对象始终由 XMLBeans 的 store 托管，POI 序列化时不会丢。
     * 实测同一份模板、同样的表：9 个 {@code <w:tbl>}，格内文本全部在产物里。
     */
    private void insertTableAfter(XWPFDocument doc, CTP anchorCtp, List<List<String>> rows) {
        if (rows == null || rows.isEmpty()) return;

        // 🔴 buildTable 直接返回 CTTbl：搬运全程只认这一个句柄，
        //    避免二次 table.getCTTbl() 拿到一个已断连的新包装对象。
        org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl cttbl =
                buildTable(doc, rows);
        if (cttbl == null) {
            log.info("表格无法搬运（缺少 XML 对象），保留在文末：{} 行", rows.size());
            return;
        }

        if (anchorCtp == null) {
            log.info("表格追加到文末：{} 行", rows.size());
            return;   // createTable 已经在文末了，无需搬运
        }

        // 锚点段落可能已被 removeParagraph 删掉（orphan）—— 它的 CTP 已脱离 body，
        // 对它定位必然失败。这种情况退回文末，但要用「表已经在文末」而非「搬运」表述，
        // 免得日志误导成「搬运坏了」。
        try {
            if (anchorCtp.getDomNode() == null || anchorCtp.getDomNode().getParentNode() == null) {
                log.warn("锚点段落已脱离文档，表格保留在文末：{} 行", rows.size());
                return;
            }
        } catch (Throwable ignore) {
            log.warn("锚点段落不可用，表格保留在文末：{} 行", rows.size());
            return;
        }

        org.apache.xmlbeans.XmlCursor src = null;
        org.apache.xmlbeans.XmlCursor dst = null;
        try {
            src = cttbl.newCursor();
            dst = anchorCtp.newCursor();
            // 移到锚点段落的 </w:p> 之后 —— 表就落在它正下方
            dst.toEndToken();
            boolean moved = src.moveXml(dst);
            if (!moved) {
                log.warn("表格移动未生效，保留在文末：{} 行", rows.size());
                return;
            }
            log.info("表格已插入指定位置：{} 行，锚点={}",
                    rows.size(), ellipsis(ctpText(anchorCtp), 20));
        } catch (Throwable e) {
            // moveXml 是原子的：失败时源表仍挂在文末，不会像 removeChild 那样凭空消失
            //
            // 🔴 XmlValueDisconnectedException 的定位方法（2026-11-22 实测）：
            //    该异常只说明「源或目标游标依附的 XML 对象已经脱离 store」，
            //    但异常消息恒为 null，看不出是哪一侧。必须分别探测：
            //      · srcLive=false → 表自己的 CTTbl 已断连（buildTable 之后 doc 被重建过，
            //        或 createTable 的返回值与实际 body 里的 tbl 不是同一个对象）
            //      · dstLive=false → 锚点段落所属的 CTP 已断连（最常见：
            //        锚点段落在 clearParagraphs / removeParagraph 里被删了）
            //    两种情况的修法完全不同，日志必须能区分。
            log.warn("表格移动失败（表仍在文末，未丢失）：{} / {} | srcLive={} dstLive={} | 锚点段='{}'",
                    e.getClass().getSimpleName(), e.getMessage(),
                    isLive(cttbl), isLive(anchorCtp), ellipsis(ctpText(anchorCtp), 20));
        } finally {
            if (src != null) { try { src.dispose(); } catch (Throwable ignore) { } }
            if (dst != null) { try { dst.dispose(); } catch (Throwable ignore) { } }
        }
    }

    /**
     * 判断一个 XMLBeans 对象是否仍挂在文档树上（未被 detach）。
     * 用于区分 {@code XmlValueDisconnectedException} 到底是源侧还是目标侧断连。
     *
     * <p>🔴 xmlbeans 2.6 的 {@code XmlCursor} 没有 {@code isValid()}，只能用
     * {@code getDomNode()} / {@code getObject()} 探测；对已 detach 的对象调用会抛
     * {@code XmlValueDisconnectedException}，捕获到即视为「已断连」。
     */
    private boolean isLive(org.apache.xmlbeans.XmlObject o) {
        if (o == null) return false;
        org.apache.xmlbeans.XmlCursor c = null;
        try {
            c = o.newCursor();
            if (c == null) return false;
            // 已 detach 的对象在这里抛 XmlValueDisconnectedException
            return c.getDomNode() != null;
        } catch (Throwable e) {
            return false;
        } finally {
            if (c != null) { try { c.dispose(); } catch (Throwable ignore) { } }
        }
    }

    /** 超长文本截断，仅用于日志。 */
    private String ellipsis(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 取 CTP 里所有 w:t 的拼接文本，仅用于日志。 */
    private String ctpText(CTP ctp) {
        if (ctp == null) return "";
        StringBuilder sb = new StringBuilder();
        for (CTR r : ctp.getRList()) {
            for (CTText t : r.getTList()) {
                if (t.getStringValue() != null) sb.append(t.getStringValue());
            }
        }
        return sb.toString().trim();
    }

    /**
     * 在文末追加一张 Word 表格。
     *
     * <p><b>为什么用 {@code doc.createTable()} 而不是 {@code CTBody.insertNewTbl}</b>：
     * 表格追加在文末时，POI 的 {@code createTable} 会同步维护内部 body 列表，
     * 后续 {@code doc.write()} 才能正确序列化；裸 XML 插入表格还需自己补 {@code <w:tblPr>}
     * 和单元格属性，容易产出 Word 打不开的文件。
     *
     * <p>列数按所有行里的最大列数对齐，短行补空串；
     * 这样即使模型某行列数写少了，表格也不会错位。
     */
    private void appendTable(XWPFDocument doc, List<List<String>> rows) {
        buildTable(doc, rows);
    }

    /**
     * 在文档末尾构建一张表格并填充内容，返回建好的对象。
     *
     * <p>拆分出来的原因：{@link #insertTableAfter} 需要先拿到建好的 {@code XWPFTable}
     * 才能做 XML 搬运，所以「建表 + 填内容」要能单独复用。
     */
    /**
     * 合并「表头写了两遍」的相邻两行。
     *
     * <p><b>为什么需要（2026-11-21 实测，67 节端到端暴露 5 张表）</b>：
     * 模型在输出「两级表头」时，会把父级表头当成第一行数据行写进 Markdown，例如：
     * <pre>
     * | 分段 | 分簇 | 射孔井段（m） | 射孔井段（m） | 厚度（m） | …
     * | 分段 | 分簇 | 顶深          | 底深          | 厚度（m） | …
     * | 第一段 | 1  | 1572         | 1573         | 1        | …
     * </pre>
     * 前两行的 {@code 分段/分簇/厚度（m）…} 完全相同，只有「射孔井段」被拆成
     * {@code 顶深/底深}。若不处理，成品 Word 里表头就是**两行重复**，
     * 用户打开第一眼看到的就是「分段 分簇 厚度 厚度 / 分段 分簇 厚度 厚度」。
     *
     * <p><b>合并规则（保守，宁可不动也不要改错）</b>：
     * <ul>
     *   <li>只在前两行「同列非空值相同」的列数 ≥ {@code max(3, 列数/3)} 时才动手 ——
     *       单列重复（比如两行都以「序号」开头）只是巧合，不能当表头；</li>
     *   <li>相同列：保留第一行的值；</li>
     *   <li>不同列：取第二行的值（它才是真正的子表头，如「顶深/底深」）。</li>
     * </ul>
     * 之后第二行被删除，表变为「一行表头 + 数据行」。
     *
     * @return 新的行列表（不修改入参，入参可能来自缓存）
     */
    private List<List<String>> mergeRepeatedHeader(List<List<String>> rows) {
        if (rows == null || rows.size() < 3) return rows;
        List<String> r0 = rows.get(0);
        List<String> r1 = rows.get(1);
        if (r0 == null || r1 == null || r0.isEmpty() || r1.isEmpty()) return rows;

        int width = Math.max(r0.size(), r1.size());
        int need = Math.max(3, width / 3);
        int same = 0;
        for (int c = 0; c < width; c++) {
            String a = c < r0.size() ? norm(r0.get(c)) : "";
            String b = c < r1.size() ? norm(r1.get(c)) : "";
            if (!a.isEmpty() && a.equals(b)) same++;
        }
        if (same < need) return rows;

        List<String> merged = new ArrayList<>();
        for (int c = 0; c < width; c++) {
            String a = c < r0.size() ? r0.get(c) : "";
            String b = c < r1.size() ? r1.get(c) : "";
            String an = norm(a);
            String bn = norm(b);
            merged.add(!an.isEmpty() && an.equals(bn) ? a : (bn.isEmpty() ? a : b));
        }

        List<List<String>> out = new ArrayList<>();
        out.add(merged);
        for (int i = 2; i < rows.size(); i++) out.add(rows.get(i));
        log.info("[表格] 检测到表头重复两行（{} 列相同），已合并为单行表头，行数 {} → {}",
                same, rows.size(), out.size());
        return out;
    }

    /** 归一化用于比较的单元格文本：去空白、去换行、去加粗标记。 */
    private String norm(String s) {
        if (s == null) return "";
        return s.replace("\n", "").replace("**", "").replaceAll("\\s+", "").trim();
    }

    /**
     * 建一张表，返回它的 {@code CTTbl}（而不是 {@code XWPFTable}）。
     *
     * <p>🔴 为什么返回 CTTbl（2026-11-22 实测）：{@code XWPFTable#getCTTbl()} 在
     * XMLBeans 上并不保证「每次返回同一个仍在 store 上的句柄」。搬运表格需要
     * {@code cttbl.newCursor().moveXml()}，只要这个句柄断连就必失败
     * （{@code XmlValueDisconnectedException}，且异常 message 恒为 null）。
     * 因此这里只在建表后<b>取一次</b> CTTbl 并一路带着走，避免中途再取。
     */
    private org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl buildTable(
            XWPFDocument doc, List<List<String>> rows) {
        if (rows == null || rows.isEmpty()) return null;
        rows = mergeRepeatedHeader(rows);
        int cols = 1;
        for (List<String> r : rows) {
            if (r != null && r.size() > cols) cols = r.size();
        }

        XWPFTable table = doc.createTable(rows.size(), cols);
        // 表格边框样式与模板常用的「网格」一致，避免默认无边框看起来像纯文本
        try {
            table.setStyleID("TableGrid");
        } catch (Exception ignore) {
            // 模板里没有 TableGrid 样式时忽略，Word 会用默认边框
        }

        for (int r = 0; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            XWPFTableRow tr = table.getRow(r);
            for (int c = 0; c < cols; c++) {
                String v = (row != null && c < row.size() && row.get(c) != null) ? row.get(c) : "";
                XWPFTableCell cell = tr.getCell(c);
                if (cell == null) continue;
                // 清掉 createTable 带出来的空段落，再写入内容
                List<XWPFParagraph> ps = cell.getParagraphs();
                XWPFParagraph p = ps.isEmpty() ? cell.addParagraph() : ps.get(0);
                for (int i = p.getRuns().size() - 1; i >= 0; i--) {
                    p.removeRun(i);
                }
                XWPFRun run = p.createRun();
                run.setText(v);
                run.setFontSize(10);
                // 表头加粗，让 Word 里一眼能分清表头与数据行
                if (r == 0) run.setBold(true);
            }
        }

        // 🔴 表格 XML 结构补全统一走 normalizeTableXml（见方法注释里的踩坑记录）。
        //
        // 诊断：先记录「补全之前」ctTbl 是否还挂在 document 的 store 上。
        // 若这里就是 false，说明问题不在 normalizeTableXml，而在 createTable 阶段
        // （多线程共用同一 doc / doc 被重新加载过），修法完全不同。
        if (log.isInfoEnabled()) {
            log.info("[建表诊断] {} 行×{} 列 createTable 后 ctTbl live={}",
                    rows.size(), cols, isLive(table.getCTTbl()));
        }
        normalizeTableXml(table, cols);
        if (log.isInfoEnabled()) {
            log.info("[建表诊断] {} 行×{} 列 normalizeTableXml 后 ctTbl live={}",
                    rows.size(), cols, isLive(table.getCTTbl()));
        }

        if (log.isDebugEnabled()) {
            log.debug("构建 Word 表格：{} 行 × {} 列，XML 片段={}",
                    rows.size(), cols, ellipsis(table.getCTTbl() == null ? "null"
                            : table.getCTTbl().xmlText(), 320));
        }
        // 只取一次 CTTbl 并交给调用方（理由见方法头注释）
        return table.getCTTbl();
    }

    /**
     * 补齐 Word 表格的 XML 结构：{@code <w:tblW>} / {@code <w:tblLayout>} /
     * {@code <w:tblGrid>} / 每个单元格的 {@code <w:tcW>}。
     *
     * <p><b>为什么必须补（2026-11-17 实测暴露）</b>：
     * POI 3.17 的 {@code doc.createTable(rows, cols)} 只写 {@code <w:tbl>} + {@code <w:tr>}/{@code <w:tc>}，
     * <b>完全不写 {@code <w:tblGrid>}</b>，{@code <w:tblW>} 也只给一个 {@code 0/auto}。后果分档：
     * <ul>
     *   <li>只丢 tblGrid：python-docx 读表直接抛
     *       {@code InvalidXmlError: required <w:tblGrid> child element not present}；</li>
     *   <li>Word 打开表现为「表格版式异常」：列宽按 auto 按内容撑，
     *       长文本列被压得极窄，中文逐字换行，整张表拉得又高又丑。</li>
     * </ul>
     *
     * <p><b>为什么模板自带的表格也要跑一遍</b>：实测下载 {@code TPL2026111715232920} 的原始 docx，
     * 模板里那张表本身就是 {@code tblW="0" type="auto"} + 无 {@code tblGrid} —— 也就是
     * 「产物第一张表结构不完整」不是新代码的 bug，而是模板原样继承过来的。
     * 所以本方法在「新建表格」和「模板原生表格」两条路径上都要调用。
     *
     * @param fallbackCols 拿不到第一行单元格数时的兜底列数
     */
    private void normalizeTableXml(XWPFTable table, int fallbackCols) {
        if (table == null) return;
        CTTbl ctTbl = table.getCTTbl();
        if (ctTbl == null) return;

        // ---------- ① <w:tblW> = 100% 页宽 + <w:tblLayout w:type="fixed"/> ----------
        CTTblPr tblPr = cttblPr(table);
        if (tblPr != null) {
            // 🔴 POI 的 createTable 已经写过 <w:tblW w:w="0" w:type="auto"/>，
            //    单纯判 isSetTblW() 会直接跳过，于是产物里永远是 auto + 0。
            //    auto+0 在 Word 里表现为「表格宽度按内容撑」，长文本列被挤成一条，
            //    中文逐字换行 —— 必须**覆盖**成 100% 页面宽度。
            if (!tblPr.isSetTblW()) {
                tblPr.addNewTblW();
            }
            CTTblWidth w = tblPr.getTblW();
            w.setType(STTblWidth.PCT);
            w.setW(java.math.BigInteger.valueOf(5000));   // 5000 = 100%（pct 单位是 1/50 %）
            // 固定版式，避免 Word 按内容重算列宽
            if (!tblPr.isSetTblLayout()) {
                CTTblLayoutType lay = tblPr.addNewTblLayout();
                lay.setType(STTblLayoutType.FIXED);
            } else {
                tblPr.getTblLayout().setType(STTblLayoutType.FIXED);
            }
        }

        // ---------- ② 计算列数 ----------
        // 🔴 列数以**第一行的实际单元格数**为准，不能取「所有行的最大列数」。
        //    实测：模型偶尔吐一行占位用的 3 列表头，正文却是 2 列，
        //    按最大列数补 tblGrid 会让 2 列的表被切成 2 个 3000 + 1 个空列，
        //    Word 里右侧多出一条空白，且列宽全错。
        int rowsCount = table.getRows() == null ? 0 : table.getRows().size();
        int colsCount = fallbackCols;
        try {
            XWPFTableRow first = rowsCount > 0 ? table.getRow(0) : null;
            if (first != null && !first.getTableCells().isEmpty()) {
                colsCount = first.getTableCells().size();
            }
        } catch (Throwable ignore) { /* 保持 fallbackCols */ }
        if (colsCount <= 0) colsCount = 1;
        final int gcols = colsCount;

        // ---------- ③ <w:tblGrid> ----------
        // tblGrid 必须是 tblPr 之后的第一个子元素（OOXML 架构顺序）。
        //
        // 🔴 光用 XMLBeans 的 addNewTblGrid() 不够（2026-11-17 实测）：
        //    addNewTblGrid() 会在 schema 的**类型顺序**位置插入元素，
        //    但 XMLBeans 有时把它塞到 <w:tbl> 的末尾（所有 <w:tr> 之后），
        //    Word 读时直接忽略 → 产物里 tblGrid 计数仍是 0。
        //    所以这里走「先 addNew，再按 DOM 强制挪到 tblPr 之后」的两步法。
        try {
            CTTblGrid grid = ctTbl.getTblGrid();
            boolean needGrid = (grid == null || grid.getGridColList().isEmpty());
            if (needGrid) {
                grid = ctTbl.addNewTblGrid();
                int colW = 9000 / Math.max(gcols, 1);   // 页面正文宽度约 9000 twips，均分
                for (int c = 0; c < gcols; c++) {
                    CTTblGridCol gc = grid.addNewGridCol();
                    gc.setW(java.math.BigInteger.valueOf(Math.max(colW, 800)));
                }
            }
            // 无论新建还是已存在，都校正一次位置（模板里可能已错位）
            //
            // 🔴🔴 绝不能再用 DOM 的 removeChild + insertBefore（2026-11-22 实测，本轮真正的坑）。
            //    旧写法：
            //        tblNode.removeChild(gridNode);
            //        tblNode.insertBefore(gridNode, tblPrNode.getNextSibling());
            //
            //    后果：XMLBeans 的 DOM 视图是「按需包装」的。removeChild 把 <w:tblGrid>
            //    从树上摘下来时会触发 store 的结构变更通知，导致**已经发给调用方的
            //    CTTbl 句柄（ctTbl）失去与 store 的连接**，此后：
            //        · cttbl.newCursor() 抛 XmlValueDisconnectedException
            //        · src.moveXml(dst) 必然失败 → 表永远搬不到锚点位置
            //        · 但表本身仍在 body 里（我们用 getDomNode() 重建的视图能看到它）
            //    实测 4/4 张表全部 srcLive=false，而 dstLive=true —— 就是这一句造成的。
            //    而且这个断连是**静默**的：normalizeTableXml 之后 buildTable 仍然返回
            //    一个「看起来正常」的 XWPFTable，只有到 insertTableAfter 搬运时才炸。
            //
            //    修法：改用 XmlCursor 做「原子的子树移动」——moveXml 内部同样走 store，
            //    不会让 ctTbl 断连；另外**位置本来就对时直接跳过**，多数情况根本不用动。
            org.w3c.dom.Node gridNode = grid.getDomNode();
            org.w3c.dom.Node tblNode = ctTbl.getDomNode();
            org.w3c.dom.Node tblPrNode = ctTbl.getTblPr() == null
                    ? null : ctTbl.getTblPr().getDomNode();
            if (gridNode != null && tblNode != null && needsGridReorder(tblNode, gridNode, tblPrNode)) {
                org.apache.xmlbeans.XmlCursor gcur = null;
                org.apache.xmlbeans.XmlCursor tcur = null;
                try {
                    gcur = grid.newCursor();
                    CTTblPr tpr = ctTbl.getTblPr();
                    tcur = tpr == null ? ctTbl.newCursor() : tpr.newCursor();
                    if (tcur != null) {
                        tcur.toEndToken();          // 落在 </w:tblPr> 之后
                        gcur.moveXml(tcur);         // 原子搬运，ctTbl 不断连
                    }
                } catch (Throwable moveErr) {
                    log.warn("tblGrid 位置调整失败（不影响列宽，仅版式）: {}", moveErr.toString());
                } finally {
                    if (gcur != null) { try { gcur.dispose(); } catch (Throwable ignore) { } }
                    if (tcur != null) { try { tcur.dispose(); } catch (Throwable ignore) { } }
                }
            }
        } catch (Throwable ignore) {
            // 🔴 不能只打 getMessage()（恒为 null，XmlValueDisconnectedException 就是这样），
            //    否则「补写失败」这条日志等于没说 —— 实测就是被这句掩盖了真因。
            log.warn("表格 tblGrid 补写失败，跳过: {}({})",
                    ignore.getClass().getSimpleName(), ignore.getMessage());
        }

        // ---------- ④ 每个单元格补 <w:tcW> ----------
        // 否则 FIXED 版式下 Word 会把没宽度的列压成 0。
        int colW = 9000 / Math.max(gcols, 1);
        for (int r = 0; r < rowsCount; r++) {
            XWPFTableRow tr;
            try {
                tr = table.getRow(r);
            } catch (Throwable e) {
                continue;
            }
            if (tr == null) continue;
            List<XWPFTableCell> cells;
            try {
                cells = tr.getTableCells();
            } catch (Throwable e) {
                continue;
            }
            if (cells == null) continue;
            for (int c = 0; c < cells.size(); c++) {
                XWPFTableCell cell = cells.get(c);
                if (cell == null || cell.getCTTc() == null) continue;
                try {
                    CTTcPr tcPr = cell.getCTTc().isSetTcPr()
                            ? cell.getCTTc().getTcPr() : cell.getCTTc().addNewTcPr();
                    if (!tcPr.isSetTcW()) {
                        CTTblWidth cw = tcPr.addNewTcW();
                        cw.setType(STTblWidth.DXA);
                        cw.setW(java.math.BigInteger.valueOf(Math.max(colW, 800)));
                    }
                } catch (Throwable ignore) { /* 单格失败不影响整表 */ }
            }
        }
    }

    /**
     * &lt;w:tblGrid&gt; 是否不在「tblPr 之后」的正确位置。
     *
     * <p>只在真的错位时才做子树搬运 —— 每次搬运都是一次 store 结构变更，
     * 能省则省（见 {@code normalizeTableXml} 里关于 ctTbl 断连的注释）。
     */
    private boolean needsGridReorder(org.w3c.dom.Node tblNode,
                                     org.w3c.dom.Node gridNode,
                                     org.w3c.dom.Node tblPrNode) {
        try {
            if (tblPrNode == null) {
                // 没有 tblPr → 正确位置是 tbl 的第一个子元素
                return tblNode.getFirstChild() != gridNode;
            }
            org.w3c.dom.Node expect = tblPrNode.getNextSibling();
            // 跳过空白文本节点
            while (expect != null && expect.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) {
                expect = expect.getNextSibling();
            }
            return expect != gridNode;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 取（必要时创建）表格的 {@code <w:tblPr>}。 */
    private CTTblPr cttblPr(XWPFTable table) {
        try {
            CTTbl t = table.getCTTbl();
            if (t == null) return null;
            // schema 里 CTTbl 没有 isSetTblPr()，只有 getTblPr()/addNewTblPr()
            CTTblPr p = t.getTblPr();
            return p != null ? p : t.addNewTblPr();
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 在 anchor 段落之后插入若干新段落；anchor 为 null 时插到文末。
     *
     * <p><b>为什么只能用 {@code CTBody.insertNewP(int)}（实测结论，别换写法）</b>：
     * <ul>
     *   <li>{@code doc.insertNewParagraph(XmlCursor)} → <b>恒返回 null</b>，段落建不出来；</li>
     *   <li>{@code XmlCursor.insertElement(QName)} → 元素进去了，但 {@code cursor.getObject()}
     *       拿到的是 {@code XmlAnyTypeImpl}，转不成 {@code CTP}，写不进文字；</li>
     *   <li>{@code createParagraph()} + {@code XmlCursor.moveXml()} → 段落能搬走，但 POI 缓存的
     *       {@code XWPFParagraph} 引用变成孤儿，紧接着读 {@code getText()} 就抛
     *       {@code XmlValueDisconnectedException}，整个文档渲染中断；</li>
     *   <li>✅ {@code CTBody.insertNewP(下标)} 按 {@code <w:p>} 数组下标精确插入，
     *       返回可写的 {@code CTP}，保存后段落位置完全正确。</li>
     * </ul>
     *
     * <p>⚠️ 插入完成后 {@code doc.getBodyElements()} <b>不会刷新</b>（POI 内部列表是快照），
     * 所以插入的段落只存在于 XML 里，POI 侧看不到 —— 这不影响保存后的成品，
     * 但意味着<b>不能</b>在插入之后再按 body 下标去查找/删除元素。
     */
    private void insertParagraphsAfter(XWPFDocument doc, XWPFParagraph anchor, List<String> lines) {
        insertParagraphsAfterCtp(doc, anchor == null ? null : anchor.getCTP(), lines);
    }

    /**
     * 同上，但锚点直接给 {@code CTP}，并返回新插入段落的 {@code CTP} 列表（与 lines 同序）。
     *
     * <p><b>为什么要返回 CTP</b>：表格定位需要「本章第 N 行正文对应的段落」，
     * 而新插入的段落 POI 侧不产生 {@code XWPFParagraph} 引用（{@code getBodyElements()} 是快照），
     * 只有 {@code insertNewP} 拿到的 {@code CTP} 能用于后续 XML 定位。
     * 不返回它，表格就只能挂到最后一个 old 段落后面 —— 正文稍长就全堆成一串。
     */
    private List<CTP> insertParagraphsAfterCtp(XWPFDocument doc, CTP anchorCtp, List<String> lines) {
        return insertParagraphsAfterCtp(doc, anchorCtp, lines, null);
    }

    /**
     * 同 {@link #insertParagraphsAfterCtp(XWPFDocument, CTP, List)}，额外支持「哪些行是标题」。
     *
     * @param headings 与 {@code lines} 等长；元素 &gt; 0 表示该行是 Markdown 标题，
     *                 插入时给对应 run 加粗（字号仍随模板正文，靠粗细区分层级）。
     *                 null 或长度不足时按「全是正文」处理。
     */
    private List<CTP> insertParagraphsAfterCtp(XWPFDocument doc, CTP anchorCtp,
                                               List<String> lines, List<Integer> headings) {
        List<CTP> made = new ArrayList<>();
        if (lines == null || lines.isEmpty()) return made;
        if (anchorCtp == null) {
            // 极端兜底：本章一个可替换段落都没有（全是表格/图），只能追加到文末
            for (int li = 0; li < lines.size(); li++) {
                XWPFParagraph np = doc.createParagraph();
                XWPFRun run = np.createRun();
                run.setText(lines.get(li));
                run.setFontSize(12);
                if (isHeadingAt(headings, li)) run.setBold(true);
                made.add(np.getCTP());
            }
            return made;
        }

        CTBody body = doc.getDocument().getBody();

        // anchor 在 <w:p> 数组里的下标（注意是 P 数组，不是 body 全元素数组 ——
        // 中间夹着的表格不计入，用全元素下标会插错位置）
        CTP[] ps = body.getPArray();
        int idx = -1;
        for (int i = 0; i < ps.length; i++) {
            if (ps[i] == anchorCtp) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            log.warn("定位 anchor 段落失败，新增内容追加到文末");
            for (int li = 0; li < lines.size(); li++) {
                XWPFParagraph np = doc.createParagraph();
                XWPFRun run = np.createRun();
                run.setText(lines.get(li));
                run.setFontSize(12);
                if (isHeadingAt(headings, li)) run.setBold(true);
                made.add(np.getCTP());
            }
            return made;
        }

        // 逆序插入：每次都插在 anchor 正后方，最后一段先插就跑到最前面，
        // 所以这里倒着遍历，插完顺序才对。
        // ⚠️ 因此返回列表也要倒序收集后再翻转，保证与 lines 同序。
        CTPPr anchorPPr = anchorCtp.getPPr();
        for (int i = lines.size() - 1; i >= 0; i--) {
            try {
                CTP nctp = body.insertNewP(idx + 1);
                if (nctp == null) continue;
                // 复制 anchor 的段落属性（缩进/行距/对齐），让新增段落和模板正文观感一致
                if (anchorPPr != null) {
                    nctp.setPPr((CTPPr) anchorPPr.copy());
                }
                CTR r = nctp.addNewR();
                r.addNewT().setStringValue(lines.get(i));
                if (isHeadingAt(headings, i)) {
                    org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRPr rPr =
                            r.isSetRPr() ? r.getRPr() : r.addNewRPr();
                    rPr.addNewB();
                }
                made.add(0, nctp);   // 倒序插入 → 头插还原顺序
            } catch (Exception e) {
                log.warn("插入段落失败（跳过该行）：{}", e.getMessage());
            }
        }
        return made;
    }

    /** 下标 i 处是否为标题行（headings 为空/越界时返回 false）。 */
    private boolean isHeadingAt(List<Integer> headings, int i) {
        if (headings == null || i < 0 || i >= headings.size()) return false;
        Integer v = headings.get(i);
        return v != null && v > 0;
    }

    /**
     * 把「模板章节」与「生成章节」的对应关系打出来，便于线上定位错位问题。
     *
     * <p>这类问题（第 2 章内容跑到第 1 章下）靠看代码很难发现，靠日志一眼就能确认：
     * 两边标题不一致就是模板中途有「伪标题」被当成章了。
     */
    private void logTemplateDiagnostics(XWPFDocument doc, List<String> headingTitles,
                                        List<Section> generated) {
        try {
            StringBuilder sb = new StringBuilder("模板章节 / 生成章节 对应关系：");
            int n = Math.max(headingTitles.size(), generated == null ? 0 : generated.size());
            for (int i = 0; i < n; i++) {
                String t = i < headingTitles.size() ? headingTitles.get(i) : "<无>";
                String g = (generated != null && i < generated.size()) ? generated.get(i).getTitle() : "<无>";
                sb.append("\n  [").append(i).append("] 模板=").append(t).append("  ←→  生成=").append(g);
            }
            int tbl = doc.getBodyElements().stream()
                    .filter(e -> e instanceof XWPFTable).mapToInt(e -> 1).sum();
            sb.append("\n  表格数量：").append(tbl);
            log.info(sb.toString());
        } catch (Exception ignore) {
        }
    }

    /**
     * 原地改写段落文字：清空全部 run 后重写一个。
     *
     * <p>从后往前删 run —— 从前往后删会让下标前移，删到一半越界。
     * 保留段落本身，就等于保留了它的对齐、缩进、行距等段落级样式。
     */
    private void writeParagraphText(XWPFParagraph para, String text) {
        for (int i = para.getRuns().size() - 1; i >= 0; i--) {
            try {
                para.removeRun(i);
            } catch (Exception ignore) {
            }
        }
        XWPFRun run = para.createRun();
        run.setText(text);
        run.setFontSize(12);
    }

    /**
     * 把段落的全部 run 置为加粗（用于 Markdown 标题写入正文后被识别为小节标题）。
     *
     * <p>为什么不设 Heading 样式：模板的章节样式是「正文 + outlineLvl」，
     * 强行套 Heading1/2 会把小节标题灌进目录、打乱编号体系。
     * 只加粗不改字号，既保住视觉层级，也不影响模板的目录与页码。
     */
    private void markParagraphBold(XWPFParagraph para) {
        if (para == null) return;
        try {
            for (XWPFRun r : para.getRuns()) {
                if (r == null) continue;
                r.setBold(true);
            }
        } catch (Throwable e) {
            log.debug("段落加粗失败（跳过）：{}", e.toString());
        }
    }

    /**
     * 生成内容缺失时的占位符。
     *
     * <p>用户要求「提取不到的留空」——但纯空段落会被后续排版吃掉（上下段合并、
     * 间距塌陷），读者分不清「这章本来就没内容」还是「模板漏了」。
     * 用一个统一、可检索的占位符，既能保住段落间距，又能让用户 Ctrl+F 一次找全
     * 所有待补位置；同时它明确写着「未提取到」，不会被误当成真实数据。
     *
     * <p><b>2026-11-21 第三轮：从「全大写的说明句」降级为「单个破折号」。</b>
     * 实测 _gen8 产物里这个常量出现了 221 次 —— 读者翻两页就看到一遍
     * 「（本项未提取到目标井数据，待补充）」，视觉上比留白更脏，用户的原话
     * 就是「内容不干净」。现在改成「—」：占住段落保住间距，但不喧哗。
     * 需要批量定位待补位置时，仍然 Ctrl+F 搜「—」即可（正文里破折号极少）。
     */
    private static final String EMPTY_PLACEHOLDER = "—";

    /**
     * 判断「模型生成的表」能否装进「模板原表」——只看列数是否兼容。
     *
     * <p><b>为什么只判列数，不判表头文本</b>：模型几乎一定会改写表头。
     * 实测模板写 {@code 液量(m3)}，模型写 {@code 液量（m³）}；模板写 {@code 阶段}，
     * 模型写 {@code 施工阶段}；模板写 {@code 井号}，模型写 {@code 井 号}（中间带空格）。
     * 文本匹配在真实数据上的命中率不到三成，一旦不命中就会退化成「不回填、另插新表」，
     * 于是又回到「模板空表 + 模型新表」并存的老问题。
     *
     * <p>而「同一章里第 N 张表」这个顺序关系是稳的：模型写「套管数据」这一节时，
     * 产出的表就是套管表；写「邻井压裂及排采情况」时产出的就是排采表。
     *
     * <p>列数容差放宽到「模板列数 + 1」：模型偶尔会把一列拆成两列
     * （如模板 {@code 外径×壁厚} 一列，模型拆成 {@code 外径} + {@code 壁厚}），
     * 这种情况仍然值得回填 —— 多余的列会被丢弃，但主数据保住了。
     *
     * @param tpl   模板原表
     * @param rows  模型生成的行（含表头行）
     */
    private boolean isColumnCompatible(XWPFTable tpl, List<List<String>> rows) {
        if (tpl == null || rows == null || rows.isEmpty()) return false;
        int tplCols;
        try {
            // 取「数据行」的列数而不是表头 —— 模板表头常有合并单元格。
            // 🔴 数据行从哪开始必须用 detectTemplateHeaderRows 算，不能写死 ri=1：
            //    键值表的行0 就是数据（写死 1 会让它去量到行1，列数可能不同）；
            //    两行表头的表要跳到行2 才量到真正的数据行。
            List<XWPFTableRow> trs = tpl.getRows();
            if (trs == null || trs.isEmpty()) return false;
            int start = detectTemplateHeaderRows(trs);
            tplCols = 0;
            for (int ri = start; ri < Math.min(trs.size(), start + 4); ri++) {
                XWPFTableRow tr = trs.get(ri);
                if (tr == null) continue;
                int c = getGridSpan0(tr);
                if (c > tplCols) tplCols = c;
            }
            // 全是数据行取不到（表太小）→ 退回量表头行
            if (tplCols <= 0) {
                for (int ri = 0; ri < trs.size(); ri++) {
                    int c = getGridSpan0(trs.get(ri));
                    if (c > tplCols) tplCols = c;
                }
            }
        } catch (Throwable e) {
            return false;
        }
        if (tplCols <= 0) return false;

        int genCols = 0;
        for (List<String> r : rows) {
            if (r != null && r.size() > genCols) genCols = r.size();
        }
        if (genCols < 2) return false;                  // 单列表不当作数据表
        // 模型列数 ≤ 模板列数+1；且不能太离谱（模型 2 列、模板 12 列 → 明显不是同一张表）
        return genCols <= tplCols + 1 && genCols >= Math.max(2, tplCols / 3);
    }

    /** 取一行里「参与列宽」的单元格数（合并单元格按 gridSpan 计）。 */
    private int getGridSpan0(XWPFTableRow tr) {
        int n = 0;
        List<XWPFTableCell> cells;
        try {
            cells = tr.getTableCells();
        } catch (Throwable e) {
            return 0;
        }
        if (cells == null) return 0;
        for (XWPFTableCell c : cells) {
            int span = 1;
            try {
                org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr pr =
                        c.getCTTc() == null ? null : c.getCTTc().getTcPr();
                if (pr != null && pr.isSetGridSpan()
                        && pr.getGridSpan().getVal() != null) {
                    span = pr.getGridSpan().getVal().intValue();
                }
            } catch (Throwable ignore) { }
            n += Math.max(1, span);
        }
        return n;
    }

    /**
     * 把模型生成的数据行写进模板原表：<b>保留模板的行结构与表头，只替换数据格</b>。
     *
     * <h3>为什么不能整表替换</h3>
     * <p>模板表的行数、合并单元格、列宽、边框样式都是设计好的（尤其 79 行的
     * 「井组水平井压裂情况」表，行数对应实际的段/簇数）。整表删掉换成模型表，
     * 意味着抛弃这些版式。所以这里只在「模板已有的数据行」上逐格写入。
     *
     * <h3>行数不一致怎么处理</h3>
     * <ul>
     *   <li>模型行数 ≤ 模板行数：只填前 N 行，多余的模板行保持清空
     *       （正好符合「提取不到就留空」）；</li>
     *   <li>模型行数 &gt; 模板行数：模板行填满后，把多出的行追加到表尾
     *       （用 {@code tpl.createRow()}，POI 会正确挂进 {@code <w:tbl>}，
     *       不会出现「表格搬运丢失」）。</li>
     * </ul>
     *
     * <h3>列对齐</h3>
     * <p>按「数据行第 1 个单元格的列序」对齐：模板的数据行如果第 1 列是合并的
     * （如「分段 | 簇号 | …」这种 7 列，第 1 列不合并），直接 1:1 对应。
     * 若模板列数 &gt; 模型列数，多出的模板列保持原样清空状态。
     *
     * @return 实际写入的单元格数（0 表示什么都没写，调用方会改为插新表）
     */
    private int fillTemplateTable(XWPFTable tpl, List<List<String>> rows) {
        if (tpl == null || rows == null || rows.isEmpty()) return 0;

        List<XWPFTableRow> trs;
        try {
            trs = tpl.getRows();
        } catch (Throwable e) {
            return 0;
        }
        if (trs == null || trs.isEmpty()) return 0;

        int written = 0;
        // 🔴 模板表头行数必须自适应（2026-11-22）。
        //
        //    旧实现写死 `tplDataStart = 1`，隐含「第0行=表头、第1行起=数据」。
        //    实测两类模板表都会被打错：
        //      ① 两行合并表头（分段射孔表：行0 分组名、行1 顶深/底深）
        //         → 数据从行1 开始灌，正好覆盖「顶深 | 底深」子表头，
        //            真正的数据行（行2 起）永远空着；
        //      ② 键值表无表头（基本数据表：行0 就是「地理位置 | 晋城市沁水县龙港镇」）
        //         → 行0「地理位置」被当表头跳过，这一行永远填不上。
        //    两者在用户眼里都是「表格提取不到数据」。
        int tplDataStart = detectTemplateHeaderRows(trs);

        // 🔴 模型表头要不要丢，取决于**模板有没有表头**，不能无条件 subList(1)。
        //    模板有表头（1/2 行）→ 模型第一行是它自己写的列名，丢弃（用模板的）。
        //    模板无表头（键值表，0 行）→ 模型第一行**就是数据**，丢了就少一行。
        List<List<String>> dataRows;
        if (tplDataStart == 0) {
            dataRows = new ArrayList<>(rows);
        } else if (rows.size() >= 2) {
            dataRows = rows.subList(1, rows.size());
        } else {
            // 模板有表头、模型只给了 1 行 → 那 1 行只能是数据
            dataRows = new ArrayList<>(rows);
        }
        int tplDataCount = Math.max(0, trs.size() - tplDataStart);
        log.info("模板表回填：表头 {} 行 / 共 {} 行 → 数据行 {} 个，模型待填 {} 行",
                tplDataStart, trs.size(), tplDataCount, dataRows.size());

        for (int di = 0; di < dataRows.size(); di++) {
            List<String> src = dataRows.get(di);
            if (src == null || src.isEmpty()) continue;

            XWPFTableRow tr;
            if (di < tplDataCount) {
                tr = trs.get(tplDataStart + di);
            } else {
                // 模型行数超模板：追加新行，列数与模板数据行一致
                try {
                    tr = tpl.createRow();
                } catch (Throwable e) {
                    break;
                }
                if (tr == null) break;
            }
            if (tr == null) continue;

            List<XWPFTableCell> cells;
            try {
                cells = tr.getTableCells();
            } catch (Throwable e) {
                continue;
            }
            if (cells == null || cells.isEmpty()) continue;

            // 🔴 合并单元格会以「同一个 tc 对象重复出现」的形式被返回（POI 按 gridSpan
            //    补齐）。若按索引直接写，同一个对象会被连写多次 —— 结果不是错位，
            //    而是「后一个值覆盖前一个值」，看起来像随机取到了某个单元格的值。
            //    这里维护「物理单元格 → 已写」，同一物理格只写第一次。
            java.util.Set<XWPFTableCell> hit =
                    java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            int srcIdx = 0;
            for (int ci = 0; ci < cells.size() && srcIdx < src.size(); ci++) {
                XWPFTableCell cell = cells.get(ci);
                if (cell == null) { srcIdx++; continue; }
                if (!hit.add(cell)) continue;         // 合并展开的重复格：不占模型列位
                String v = src.get(srcIdx);
                srcIdx++;
                if (v == null) continue;
                v = v.trim();
                // 空值不覆盖 —— 保住模板里「第一段/第二段」这类结构词，
                // 也让「模型没给这一格」表现为留空而不是被抹成 '—'
                if (v.isEmpty()) continue;
                try {
                    writeCellText(cell, v);
                    written++;
                } catch (Throwable ignore) {
                    // 合并单元格/孤儿单元格写不进去，跳过
                }
            }
        }
        return written;
    }

    /** 往表格单元格写文本：清掉原 run，保留段落与单元格属性（行高/边框不塌）。 */
    private void writeCellText(XWPFTableCell cell, String text) {
        List<XWPFParagraph> ps = cell.getParagraphs();
        XWPFParagraph p = (ps == null || ps.isEmpty()) ? cell.addParagraph() : ps.get(0);
        for (int i = p.getRuns().size() - 1; i >= 0; i--) {
            try {
                p.removeRun(i);
            } catch (Throwable ignore) { }
        }
        XWPFRun run = p.createRun();
        run.setText(text);
        run.setFontSize(10);          // 与 buildTable 里的表格字号保持一致
    }

    /**
     * 判定「模板表的表头占几行」，回填时数据从这个下标开始写。
     *
     * <h3>🔴 为什么不能写死 {@code 1}（2026-11-22，用户「表格提取不到数据」的直接原因之一）</h3>
     *
     * <p>实测 {@code TPL2026102409579083} 的 15 张模板表，表头行数根本不统一：
     * <pre>
     * 表1 基本数据    行0 = 地理位置 | 晋城市沁水县龙港镇      ← 键值表，<b>没有表头</b>
     * 表3 分段射孔    行0 = 分段 | 分簇 | 射孔井段（m）×2 | …    ← 上层分组
     *                行1 = 分段 | 分簇 | 顶深 | 底深 | …       ← 下层列名，<b>两行表头</b>
     * 表2 套管数据    行0 = 类别 | 外径（mm） | …               ← 单行表头
     * </pre>
     * 写死 {@code tplDataStart = 1} 会把：
     * <ul>
     *   <li>表3 的「顶深 | 底深」子表头行<b>用数据覆盖掉</b>（结构被毁）；</li>
     *   <li>表1 的「地理位置」整行<b>永远跳过</b>（这行永远空着，正是用户看到的现象）。</li>
     * </ul>
     *
     * <h3>判据</h3>
     * <ol>
     *   <li>行0 是「标签 | 值 | 标签 | 值」节奏，且行1 也是 → <b>0 行表头</b>；</li>
     *   <li>行1 有数值 / 行1 与行0 大量重复 → <b>1 行表头</b>；</li>
     *   <li>行0 存在跨列合并、两行同列文本都不同且都不含数值 → <b>2 行表头</b>。</li>
     * </ol>
     */
    private int detectTemplateHeaderRows(List<XWPFTableRow> trs) {
        if (trs == null || trs.isEmpty()) return 0;
        if (trs.size() < 2) return 1;                 // 只有一行：当表头，不动它
        List<String> r0 = rowTexts(trs.get(0));
        List<String> r1 = rowTexts(trs.get(1));
        // 🔴 回填侧同样要扣 vMerge 延续格，否则表3 在这里也会判成 1 行表头
        //    → 数据灌进「顶深/底深」子表头行，真正数据行仍空（用户看到的「提取不到数据」）。
        int vm0 = rowVMergeCount(trs.get(0));
        int vm1 = rowVMergeCount(trs.get(1));
        int rows = decideHeaderRows(r0, r1, vm0, vm1);
        return Math.max(0, Math.min(2, rows));
    }

    /**
     * 统计一行里「vMerge 延续格」的个数（{@link XWPFTableRow} 版，供回填侧使用）。
     *
     * <p>与 DOM 侧 {@link #vMergeKind} 同判据：{@code <w:vMerge/>} 无 val 或 val≠restart
     * 即延续格。POI 的 {@code getTableCells()} 会按 gridSpan 展开合并列，
     * 所以同一个 tc 可能重复出现 —— 这里只按<b>物理 tc</b> 计数，避免重复统计。
     */
    private int rowVMergeCount(XWPFTableRow tr) {
        int n = 0;
        if (tr == null) return n;
        List<XWPFTableCell> cells;
        try {
            cells = tr.getTableCells();
        } catch (Throwable e) {
            return n;
        }
        if (cells == null) return n;
        java.util.Set<XWPFTableCell> seen =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (XWPFTableCell c : cells) {
            if (c == null || !seen.add(c)) continue;
            try {
                org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr pr =
                        c.getCTTc() == null ? null : c.getCTTc().getTcPr();
                if (pr == null || !pr.isSetVMerge()) continue;
                org.openxmlformats.schemas.wordprocessingml.x2006.main.CTVMerge vm = pr.getVMerge();
                // val 为空 → 延续格；val="restart" → 起始格（文字在这里）
                String val = vm == null || vm.getVal() == null ? null : vm.getVal().toString();
                if (val == null || !val.toLowerCase().contains("restart")) n++;
            } catch (Throwable ignore) { }
        }
        return n;
    }

    /** 取一行的单元格文本（合并单元格按 gridSpan 展开，保持列位对齐）。 */
    private List<String> rowTexts(XWPFTableRow tr) {
        List<String> out = new ArrayList<>();
        if (tr == null) return out;
        List<XWPFTableCell> cells;
        try {
            cells = tr.getTableCells();
        } catch (Throwable e) {
            return out;
        }
        if (cells == null) return out;
        for (XWPFTableCell c : cells) {
            String t = "";
            try {
                t = c == null ? "" : c.getText();
            } catch (Throwable ignore) { }
            t = t == null ? "" : t.trim();
            int span = 1;
            try {
                org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr pr =
                        c == null || c.getCTTc() == null ? null : c.getCTTc().getTcPr();
                if (pr != null && pr.isSetGridSpan() && pr.getGridSpan().getVal() != null) {
                    span = pr.getGridSpan().getVal().intValue();
                }
            } catch (Throwable ignore) { }
            for (int s = 0; s < Math.max(1, span); s++) out.add(t);
        }
        return out;
    }

    /**
     * 清空模板原生表格里的「非目标井数据」，把成品里的表还原成「空表骨架」。
     *
     * <p><b>为什么必须有这一步</b>：段落清空只解决了正文，表格是另一条完全独立的
     * 泄漏通道。实测 an137.docx → _gen9 产物，8 张表逐格与模板完全相同：
     * <pre>
     *   表3  安13-11井组排采情况      安13-11-3平2 | 2025/5/7 | 5.44 | 38.00 | …
     *   表4  安13-11井组水平井压裂情况 安13-11-3平2 | 879 | 8 | 第一段 | …
     *   表5~8 安13-7-3平N井压裂点参数  第一段 | 1 | 1515 | 2100 | 88.5 | …
     * </pre>
     * 对目标井 AN137 来说这些全是邻井/同井组其它井的实测数据。它们比正文残留更
     * 危险 —— 正文里一句「邻井日产气 5.44 万方」还有上下文能看出是邻井，
     * 而表格里一个孤零零的 5.44 看起来就是「本井的设计取值」。
     *
     * <p><b>为什么保留表头和标识列</b>：整张表清成空白等于把结构也毁了，用户还得
     * 回去翻模板才知道每列是什么。所以保留：
     * <ul>
     *   <li>第 1 行（表头）；</li>
     *   <li>第 1 列（绝大多数表是「分段/井号/项目/序号」，是行的身份而非测量值）；</li>
     *   <li>值形如「第N段」「第N簇」「前置液」「顶替液」这类<b>分类词</b>——
     *       它们是施工阶段的结构标记，换一口井也还是这几段，不算数据泄漏；</li>
     * </ul>
     * 其余「看起来像测量值/井号」的格子一律清空。
     *
     * @return 被清空的单元格数（日志用）
     */
    private int clearTemplateTableData(XWPFDocument doc) {
        int cleared = 0;
        java.util.List<XWPFTable> tables;
        try {
            tables = doc.getTables();
        } catch (Throwable e) {
            return 0;
        }
        if (tables == null) return 0;
        for (XWPFTable t : tables) {
            if (t == null) continue;
            List<XWPFTableRow> rows;
            try {
                rows = t.getRows();
            } catch (Throwable e) {
                continue;
            }
            if (rows == null || rows.size() <= 1) continue;      // 只有表头，没数据
            for (int ri = 1; ri < rows.size(); ri++) {           // ri=0 是表头，跳过
                XWPFTableRow row = rows.get(ri);
                if (row == null) continue;
                List<XWPFTableCell> cells;
                try {
                    cells = row.getTableCells();
                } catch (Throwable e) {
                    continue;
                }
                if (cells == null) continue;
                for (int ci = 0; ci < cells.size(); ci++) {
                    XWPFTableCell cell = cells.get(ci);
                    if (cell == null) continue;
                    String v;
                    try {
                        v = cell.getText();
                    } catch (Throwable orphan) {
                        continue;                                 // 单元格已游离
                    }
                    v = v == null ? "" : v.trim();
                    if (v.isEmpty()) continue;
                    // 🔴 首列默认当「行标识」保留 —— 但有例外，见 isWellNumberCell。
                    //    实测 _gen10：表3/表4 的首列就是**邻井井号**
                    //    （安13-11-3平2/3/4/5/6/7），按「首列保留」规则放行了 12 个
                    //    邻井井号，产物里还能数出 12 处「安13-11」。
                    //    井号是彻头彻尾的「别口井数据」，必须清；而「第一段」「1簇」
                    //    这类结构词要留。判据看的是「长得像不像井号」。
                    if (ci == 0 && !isWellNumberCell(v)) continue;   // 首列 + 非井号 → 保留
                    if (isTableStructuralText(v)) continue;           // 「第一段」这类结构词，保留
                    // 清空单元格：删除全部段落里的 run，但保留段落本身（保住行高）
                    try {
                        for (XWPFParagraph p : cell.getParagraphs()) {
                            clearParagraphText(p);
                        }
                        cleared++;
                    } catch (Throwable e) {
                        log.debug("清空表格单元格失败（跳过）：{}", e.toString());
                    }
                }
            }
        }
        return cleared;
    }

    /**
     * 表格里的「结构词」：不承载井数据，换一口井也照旧，不该清。
     *
     * <p>典型：{@code 第一段/第二段}、{@code 1簇}、{@code 前置液}、{@code 顶替液}、
     * {@code 合计}、{@code 小计}。这些一旦清掉，79 行的压裂情况表会变成
     * 一张全空的 79 行格子，反而看不出施工分了几个阶段。
     */
    private boolean isTableStructuralText(String v) {
        String s = v == null ? "" : v.trim();
        if (s.isEmpty()) return true;
        // 中文数字段序 / 簇序
        if (s.matches("^第[一二三四五六七八九十百零〇0-9]+\\s*[段簇级趟层次]?$")) return true;
        // 阿拉伯数字 + 单位性后缀（「8段」「2簇」）
        if (s.matches("^[0-9]+\\s*[段簇级趟]$")) return true;
        // 施工液体/工序名
        if (s.matches("^(前置液|携砂液|顶替液|滑溜水|线性胶|交联液|活性水|"
                + "合计|小计|总计|平均|备注|—|-|/|无)$")) return true;
        return false;
    }

    /**
     * 修正图题/表题里的井名 —— 把<b>邻井井号</b>换成目标井井号。
     *
     * <h3>为什么只改题注</h3>
     * <p>实测产物残留两行：
     * <pre>
     *   P1127  附图2  马平206井导向图
     *   P1154  KL130/78-70井口KL130/78-70井口
     * </pre>
     * 图本身在模板里（随模板保留，删了这节就空了），但题注写着别人的井号，
     * 交付文档里明晃晃出现「马平206」是硬伤。正文段落的井名由提示词负责
     * （已注入「目标井」段），表格井号列由 {@code filterTableByWell} 负责，
     * <b>唯独题注这一块没有任何一处逻辑管</b>——所以单独在这里补。
     *
     * <h3>判据为何必须窄</h3>
     * <p>段落里出现井号有两种情况：
     * <ul>
     *   <li>「图4 安13-7-3平2井压裂施工曲线」→ 题注，必须改；</li>
     *   <li>「本井与邻井马平206井同期施工，排量参考…」→ 正文引用，<b>不能改</b>
     *       （改了语义就错，邻井本来就是邻井）。</li>
     * </ul>
     * 所以三重限制：① 必须 {@link #isCaptionText} 命中（以「图/表 + 编号」开头且是短行）；
     * ② 只改「图/表」二字之后的部分；③ 井号后面紧跟「井」才算（避免把
     * 「参考马平206井区」这种说法里的区块名改坏）。
     *
     * @param wellName 目标井名（不含「井」字，如「安13-5-3平1」）
     * @return 实际修改的段落数
     */
    private int fixCaptionWellNames(XWPFDocument doc, String wellName) {
        if (doc == null || wellName == null) return 0;
        String target = wellName.trim();
        if (target.isEmpty()) return 0;
        // 允许调用方传「安13-5-3平1井」——统一去掉尾部「井」（记忆坑：井号正则别带「井?」）
        if (target.endsWith("井")) target = target.substring(0, target.length() - 1).trim();
        if (target.length() < 2) return 0;

        int fixed = 0;
        List<XWPFParagraph> paras;
        try {
            paras = doc.getParagraphs();
        } catch (Throwable e) {
            return 0;
        }
        for (XWPFParagraph p : paras) {
            String text;
            try {
                text = p.getText();
            } catch (Throwable orphan) {
                continue;                       // 已删段落（CTP 脱离 body）
            }
            if (text == null) continue;
            String t = text.trim();
            if (t.isEmpty() || t.length() > 60) continue;
            // ⚠️ 这里**不能**直接用 isCaptionText()：它要求「图/表 + 阿拉伯数字」，
            //    而模板题注普遍写成「附图2  马平206井导向图」「附表1 …」——
            //    「附图」里的「附」字让 `^[图表]\d` 直接失配，实测 0 处命中。
            //    也不该放宽 isCaptionText 本身：那个方法服务于「输出形态判定」，
            //    放宽会让正文引用句被当成题注去产图。所以这里用独立的题注判据。
            if (!looksLikeCaptionOrTitleLine(t)) continue;

            String replaced = replaceForeignWellInCaption(t, target);
            if (!replaced.equals(t)) {
                try {
                    writeParagraphText(p, replaced);
                    fixed++;
                } catch (Throwable ignore) {
                    // 写不进去（orphan/只读）→ 跳过，不致命
                }
            }
        }
        return fixed;
    }

    /**
     * 「题注 / 文档标题」行的宽松判据 —— 专供 {@link #fixCaptionWellNames} 使用。
     *
     * <p>命中两类：
     * <ol>
     *   <li>题注：「附图2  马平206井导向图」「表3 安13-11井组排采情况」「图4 …」；</li>
     *   <li>封面/页眉式文档标题：「安13-7井组压裂地质设计」—— 实测产物 P008
     *       原样保留了模板标题，里面是<b>别的井组</b>，比题注更该改。</li>
     * </ol>
     *
     * <p>为什么第 2 类可以放宽到「任意以设计/方案/报告结尾的短行」：
     * 调用方已经限定「长度 ≤60 字」，且替换动作是<b>幂等</b>的 —— 如果井号本来就是
     * 目标井，{@link #replaceForeignWellInCaption} 会把它替换成自己，结果不变。
     * 唯一风险是把正文里「本次压裂设计」这种词当标题改，但它不含井号，无从替换。
     */
    private boolean looksLikeCaptionOrTitleLine(String t) {
        if (t == null) return false;
        String s = t.trim();
        if (s.isEmpty() || s.length() > 60) return false;
        // ① 题注：图 / 表 / 附图 / 附表 / 照片 + 编号
        if (s.matches("^[图表附照片]\\s*\\d{1,3}([.\\-－—]\\d{1,3})?\\s*\\S.*$")) return true;
        // ② 图/表题无编号但明显是题注（「附图：压裂施工曲线」）
        if (s.matches("^[图表附照片]{1,2}\\s*[：:]\\s*\\S.*$")) return true;
        // ③ 文档标题：以「设计/方案/报告/书」结尾且含井号形态的短行
        if (s.matches(".*[\\u4e00-\\u9fa5]{1,4}[0-9]+(?:-[0-9A-Za-z]+)*平?[0-9]*井.*(设计|方案|报告).*$")) {
            return true;
        }
        return false;
    }

    /**
     * 把题注串里「非目标井」的井号换成目标井。纯字符串函数，便于单测。
     *
     * <p>井号形态（华北油田）：{@code 安13-11-3平2}、{@code 郑58-5B}、{@code 马平206}、{@code AN137}。
     * 正则 {@code [\u4e00-\u9fa5]{1,4}[0-9]+(?:-[0-9A-Za-z]+)*平?[0-9]*} 覆盖前三种；
     * 第四种（纯字母）单独一条，且要求长度 ≥3 避免把「图a1」之类改坏。
     */
    private String replaceForeignWellInCaption(String caption, String targetWell) {
        String s = caption == null ? "" : caption;
        if (s.isEmpty()) return s;

        // ① 中文前缀井号：安13-7-3平2 / 郑58-5B / 马平206
        //    ⚠️ 「井」字绝不写 `井?`（记忆坑②第 9 条）—— 写成可选会把「水量」吃掉。
        java.util.regex.Matcher m1 = java.util.regex.Pattern
                .compile("([\\u4e00-\\u9fa5]{1,4}[0-9]+(?:-[0-9A-Za-z]+)*平?[0-9]*)井")
                .matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m1.find()) {
            String found = m1.group(1);
            // 已经是目标井（含「目标井本身」或目标井以它开头的多级井号）→ 替换成自己
            String use = targetWell;
            m1.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(use + "井"));
        }
        m1.appendTail(sb);
        String out1 = sb.toString();

        // ② 纯字母井号：AN137井 / XP-2井
        java.util.regex.Matcher m2 = java.util.regex.Pattern
                .compile("([A-Za-z]{2,6}-?[0-9]{1,4})井")
                .matcher(out1);
        StringBuilder sb2 = new StringBuilder();
        while (m2.find()) {
            m2.appendReplacement(sb2,
                    java.util.regex.Matcher.quoteReplacement(targetWell + "井"));
        }
        m2.appendTail(sb2);
        return sb2.toString();
    }

    /**
     * 单元格文字是否「长得像井号」—— 是的话即便是首列也要清空。
     *
     * <p><b>为什么单独判这个</b>：本方法服务的场景是「模板里的表格数据是上一口井的」，
     * 而模板表格的首列经常就是<b>井号列</b>（安13-11-3平2/3/4/5/6/7）。
     * 「首列保留」的本意是保住「第一段/1簇/前置液」这类结构标识，
     * 井号显然不属于这一类 —— 留着它等于告诉甲方「本节涉及这六口井」，
     * 而实际上这六口井跟目标井毫无关系。
     *
     * <p>井号形态（华北油田常见写法）：{@code 安13-11-3平2}、{@code 郑58-5B}、
     * {@code 马平206}、{@code AN137}。共同特征是「中文/字母前缀 + 数字」
     * 且含 {@code -} 或纯字母数字组合。判据刻意写窄：宁可漏判（留一个井号），
     * 也不要把「第一段」「前置液」误判成井号清掉。
     */
    private boolean isWellNumberCell(String v) {
        String s = v == null ? "" : v.trim();
        if (s.isEmpty()) return false;
        if (s.length() > 24) return false;
        // 含「段/簇/层/趟/液/计」的一律不是井号（挡住「第一段」被误判）
        if (s.matches(".*[段簇层趟液计].*")) return false;
        // ① 中文前缀 + 数字/横杠：安13-11-3平2、郑58-5B、马平206
        if (s.matches("^[\\u4e00-\\u9fa5]{1,4}\\s*-?\\s*[0-9]+.*$")) return true;
        // ② 纯字母 + 数字：AN137、XP-2
        if (s.matches("^[A-Za-z]{1,6}\\s*-?\\s*[0-9]+.*$")) return true;
        return false;
    }


    /**
     * 清空段落文本但保留段落本身（保住行距/段间距），并去掉批注锚点标记。
     *
     * <p>与 {@link #writeParagraphText} 的区别：这里跑完后段落里没有文字 run，
     * 但 {@code <w:p>} 还在。用「清 run」而不是「删段落」是因为删除会让同章后续
     * 段落（以及其它章节按 {@code headingPos} 记录的下标）整体错位。
     */
    private void clearParagraphText(XWPFParagraph para) {        if (para == null) return;
        try {
            for (int i = para.getRuns().size() - 1; i >= 0; i--) {
                try {
                    para.removeRun(i);
                } catch (Exception ignore) {
                }
            }
        } catch (Throwable orphan) {
            // 段落已从 body 移除（orphan）→ 没东西可清，直接返回
            return;
        }
        // 批注锚点（commentRangeStart/End/Reference）不随 run 一起消失，
        // 留着会让产物仍然显示批注框 —— 这里一并从 CTP 里剔掉。
        stripCommentMarks(para);
    }

    /**
     * 从单个段落的 XML 里剔掉批注锚点标记。
     *
     * <p>🔴 只剔 {@code <w:commentRangeStart/>}、{@code <w:commentRangeEnd/>}
     * 以及承载 {@code <w:commentReference/>} 的那个 {@code <w:r>} 整体。
     * 不能只删 {@code commentReference} 标签本身 —— 留下空的 {@code <w:r>}
     * 会在正文里留一个看不见的字符位，Word 偶尔还会提示「文档包含无法读取的内容」。
     */
    private void stripCommentMarks(XWPFParagraph para) {
        try {
            CTP ctp = para.getCTP();
            if (ctp == null) return;
            String xml = ctp.xmlText();
            if (!xml.contains("commentRange") && !xml.contains("commentReference")) return;
            String cleaned = xml
                    .replaceAll("<w:commentRangeStart[^>]*/>", "")
                    .replaceAll("<w:commentRangeEnd[^>]*/>", "")
                    // 承载 commentReference 的整个 run 一起去掉（只删标签会留空 run）
                    .replaceAll("<w:r>(?:(?!</w:r>)[\\s\\S])*?<w:commentReference[^>]*/>"
                            + "(?:(?!</w:r>)[\\s\\S])*?</w:r>", "");
            CTP fresh = CTP.Factory.parse(cleaned);
            ctp.set(fresh);
        } catch (Throwable e) {
            // 批注移除是附加要求，绝不能因此让整篇生成失败
            log.debug("段落批注标记剔除失败，跳过：{}", e.toString());
        }
    }

    /**
     * 段落里是否含内联图片。
     *
     * <p>🔴 在这里补 {@code <w:pict>} 判据：{@code getEmbeddedPictures()} 只认新版
     * {@code <w:drawing>}，对 VML 老图（{@code <w:pict>}，部分由 Excel/Visio 粘贴
     * 或模板作者从旧 Word 带过来的）返回空 → 那些段落会被当成普通正文段落参与改写，
     * 结果「图被一段文字覆盖」。实测模板封面那张图正是 {@code pict} 形态，
     * 所以这里必须补判；与 {@link #hasDrawing} 保持同一口径（后者是 DOM 版）。
     */
    private boolean hasPicture(XWPFParagraph para) {
        for (XWPFRun r : para.getRuns()) {
            try {
                if (r.getEmbeddedPictures() != null && !r.getEmbeddedPictures().isEmpty()) return true;
            } catch (Exception ignore) {
            }
        }
        return hasDrawingXml(para);
    }

    /** 只看 XML 里有没有 drawing/pict 标记（不解析，纯字符串匹配，永不抛）。 */
    private boolean hasDrawingXml(XWPFParagraph para) {
        try {
            CTP ctp = para == null ? null : para.getCTP();
            if (ctp == null) return false;
            String xml = ctp.xmlText();
            return xml.contains("<w:drawing") || xml.contains("<w:pict");
        } catch (Throwable e) {
            return false;
        }
    }

    /** 从文档中移除一个段落（按 body 下标，越界/已移除时静默跳过）。 */
    /**
     * 从文档中移除一个段落。
     *
     * <p><b>为什么不走 {@code doc.removeBodyElement(doc.getPosOfParagraph(para))}</b>：
     * 那个下标是「body 全元素下标」（段落 + 表格混排），而每删一个元素，
     * 后面所有元素的下标都会前移。一章里删多段时，第二次删除就用的是过期下标 ——
     * 轻则漏删（旧正文残留在新内容后面），重则删掉表格。
     *
     * <p>这里直接在 {@code <w:p>} 数组里按对象身份定位并删除，与表格、与其它段落的
     * 下标互不影响。
     */
    private void removeParagraph(XWPFDocument doc, XWPFParagraph para) {
        if (para == null) return;
        try {
            CTP target = para.getCTP();
            CTBody body = doc.getDocument().getBody();
            CTP[] ps = body.getPArray();
            for (int i = 0; i < ps.length; i++) {
                if (ps[i] == target) {
                    body.removeP(i);
                    return;
                }
            }
            log.debug("段落不在 body 的 P 数组中，跳过删除: {}", para.getText());
        } catch (Exception e) {
            log.debug("段落移除失败: {}", e.getMessage());
        }
    }

    /** 段落是否带批注锚点（commentRangeStart / commentRangeEnd / commentReference） */
    private boolean hasCommentAnchor(XWPFParagraph para) {
        String xml;
        try {
            xml = para.getCTP().xmlText();
        } catch (Exception e) {
            return false;
        }
        return xml.contains("commentRangeStart")
                || xml.contains("commentRangeEnd")
                || xml.contains("commentReference");
    }

    private byte[] readAllBytes(MultipartFile file) throws Exception {
        try (InputStream in = file.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** 组装一条完整 SSE 事件（含 event 行与结尾空行） */
    private String sse(String event, String dataJson) {
        return "event: " + event + "\ndata: " + dataJson + "\n\n";
    }

    /** 用 Jackson 序列化（章节树是嵌套结构，手写 json() 拼不出来） */
    private String jsonOf(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            log.warn("序列化失败，退化为空对象: {}", e.getMessage());
            return "{}";
        }
    }

    private Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    /**
     * 可运行的章节生成任务
     */
    private class RunnableSectionTask implements Runnable {
        private final String taskId;
        private final Section section;
        private final int index;
        private final int total;
        private final List<AnnotationInfo> annotations;
        private final String documentContext;
        /** 目标井名，注入提示词用；null 表示无井号（通用压裂语境） */
        private final String wellName;
        private final Consumer<String> callback;
        private final long t0;
        private volatile Section result;
        private final CountDownLatch latch = new CountDownLatch(1);

        RunnableSectionTask(String taskId, Section section, int index, int total,
                            List<AnnotationInfo> annotations, String documentContext,
                            String wellName, Consumer<String> callback, long t0) {
            this.taskId = taskId;
            this.section = section;
            this.index = index;
            this.total = total;
            this.annotations = annotations;
            this.documentContext = documentContext;
            this.wellName = wellName;
            this.callback = callback;
            this.t0 = t0;
        }

        @Override
        public void run() {
            try {
                log.info("[{}] 开始生成章节 [{}]: {}", taskId, index, section.getTitle());

                // 章节开始事件：nodeId 与 sectionTree 的 id 一致，前端可直接点亮对应节点
                callback.accept(sse("section-start", jsonOf(mapOf(
                        "taskId", taskId,
                        "nodeId", section.getNodeId(),
                        "index", index,
                        "level", section.getLevel(),
                        "title", section.getTitle(),
                        "total", total,
                        "progress", percent(index, total),
                        "elapsedMs", System.currentTimeMillis() - t0
                ))));

                String content = generateSectionContent(section, annotations, documentContext, wellName);
                sendContentInChunks(content);

                Map<String, Object> end = new LinkedHashMap<>();
                end.put("taskId", taskId);
                end.put("nodeId", section.getNodeId());
                end.put("index", index);
                end.put("level", section.getLevel());
                end.put("title", section.getTitle());
                end.put("chars", content == null ? 0 : content.length());
                end.put("total", total);
                end.put("progress", percent(index + 1, total));
                end.put("elapsedMs", System.currentTimeMillis() - t0);
                callback.accept(sse("section-end", jsonOf(end)));

                Section r = new Section();
                r.setLevel(section.getLevel());
                r.setTitle(section.getTitle());
                r.setContent(content);
                r.setIndex(index);
                r.setNodeId(section.getNodeId());
                result = r;

                log.info("[{}] 章节 [{}] 生成完成: {}", taskId, index, section.getTitle());
            } catch (Throwable e) {
                // 单章节失败降级：保留模板原文，其余章节继续
                log.error("[{}] 章节 [{}] 生成失败: {}", taskId, index, section.getTitle(), e);
                Section r = new Section();
                r.setLevel(section.getLevel());
                r.setTitle(section.getTitle());
                r.setContent(section.getContent());
                r.setIndex(index);
                r.setNodeId(section.getNodeId());
                result = r;

                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                callback.accept(sse("section-error", jsonOf(mapOf(
                        "taskId", taskId,
                        "nodeId", section.getNodeId(),
                        "index", index,
                        "level", section.getLevel(),
                        "title", section.getTitle(),
                        "error", msg,
                        "total", total,
                        "progress", percent(index + 1, total),
                        "elapsedMs", System.currentTimeMillis() - t0
                ))));
            } finally {
                latch.countDown();
            }
        }

        private int percent(int done, int all) {
            return all <= 0 ? 0 : Math.min(100, done * 100 / all);
        }

        /**
         * 分批次发送内容（模拟逐字输出效果）。
         *
         * <p>按句切分，每句一个 {@code chunk} 事件，带 {@code nodeId} 让前端知道往哪个节点追加。
         */
        private void sendContentInChunks(String content) throws InterruptedException {
            if (content == null || content.isEmpty()) return;

            String[] sentences = content.split("(?<=[。！？；\n])");
            for (int i = 0; i < sentences.length; i++) {
                String sentence = sentences[i] == null ? "" : sentences[i].trim();
                if (sentence.isEmpty()) continue;

                callback.accept(sse("chunk", jsonOf(mapOf(
                        "taskId", taskId,
                        "nodeId", section.getNodeId(),
                        "index", index,
                        "chunk", sentence,
                        "isEnd", i == sentences.length - 1
                ))));

                // 控制发送速度（过快会把前端淹没在 DOM 更新里）
                if (i < sentences.length - 1) {
                    Thread.sleep(30);
                }
            }
        }

        public void await() {
            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        public Section getResult() {
            return result;
        }
    }

    /**
     * 生成进度信息
     */
    private static class ProgressInfo {
        String taskId;
        String status;
        int completed;
        int total;
        long startTime;

        ProgressInfo(String taskId) {
            this.taskId = taskId;
            this.status = "初始化";
            this.completed = 0;
            this.startTime = System.currentTimeMillis();
        }
    }

    // 生成进度缓存
    private final Map<String, ProgressInfo> generationProgress = new ConcurrentHashMap<>();

    /**
     * 更新生成进度
     */
    private void updateProgress(String taskId, String status, int completed, int total) {
        ProgressInfo info = generationProgress.get(taskId);
        if (info != null) {
            info.status = status;
            info.completed = completed;
            info.total = total;
        }
    }

    /**
     * 获取生成进度
     */
    public Map<String, Object> getGenerateProgress(String taskId) {
        ProgressInfo info = generationProgress.get(taskId);
        if (info == null) {
            return Map.of("status", "not_found", "message", "任务不存在或已过期");
        }
        long elapsed = System.currentTimeMillis() - info.startTime;
        return Map.of(
                "taskId", info.taskId,
                "status", info.status,
                "completed", info.completed,
                "total", info.total,
                "progress", info.total > 0 ? (info.completed * 100 / info.total) : 0,
                "elapsedMs", elapsed
        );
    }

    /**
     * 简单的JSON构建（避免引入额外依赖）
     */
    private String json(Object... keyValues) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < keyValues.length; i += 2) {
            if (i > 0) sb.append(",");
            sb.append("\"").append(keyValues[i]).append("\":");
            Object value = keyValues[i + 1];
            if (value instanceof String) {
                sb.append("\"").append(escapeJson((String) value)).append("\"");
            } else {
                sb.append(value);
            }
        }
        sb.append("}");
        return sb.toString();
    }

    /**
     * JSON转义
     */
    private String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    /**
     * 文档内容类
     */
    public static class DocumentContent {
        private String fileName;
        private String html;
        private List<AnnotationMarker> markers;
        private int annotationCount;

        public String getFileName() { return fileName; }
        public void setFileName(String fileName) { this.fileName = fileName; }
        public String getHtml() { return html; }
        public void setHtml(String html) { this.html = html; }
        public List<AnnotationMarker> getMarkers() { return markers; }
        public void setMarkers(List<AnnotationMarker> markers) { this.markers = markers; }
        public int getAnnotationCount() { return annotationCount; }
        public void setAnnotationCount(int annotationCount) { this.annotationCount = annotationCount; }
    }

    /**
     * 批注标记类
     */
    public static class AnnotationMarker {
        private int index;
        private String text;
        private String dataSource;
        private String dataQuery;
        private Object result;

        public int getIndex() { return index; }
        public void setIndex(int index) { this.index = index; }
        public String getText() { return text; }
        public void setText(String text) { this.text = text; }
        public String getDataSource() { return dataSource; }
        public void setDataSource(String dataSource) { this.dataSource = dataSource; }
        public String getDataQuery() { return dataQuery; }
        public void setDataQuery(String dataQuery) { this.dataQuery = dataQuery; }
        public Object getResult() { return result; }
        public void setResult(Object result) { this.result = result; }
    }
}
