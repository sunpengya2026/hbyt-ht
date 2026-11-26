package com.scyy.report.engine.service.pyskill;

import com.fasterxml.jackson.databind.JsonNode;
import com.scyy.report.engine.config.PySkillProperties;
import com.scyy.report.engine.model.AnnotationInfo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 模板批注「归一化」的 Python 门面。
 *
 * <h3>这个技能解决什么问题</h3>
 *
 * <p>模板里的 Word 批注是「数据获取指引」，但它们的书写质量参差不齐。实测一份
 * 全程固井模板的 44 条批注里：
 * <ul>
 *   <li><b>17 条是纯字体字号</b>（「字体：宋体字号：五号」「正文：字体：宋体字号：小四」）——
 *       对模型毫无用处，只会把提示词撑大、把模型注意力带偏；</li>
 *   <li><b>4 条是口语注记</b>（「不同工艺此部分有区别」「为第一段射孔位置」）——
 *       模型读到既不知道「区别是什么」，也不知道「射孔位置该取哪」，只能瞎编或跳过；</li>
 *   <li>23 条是写清楚了的 <code>字段：| 类型：| 来源文档：| 处理：</code> 结构化批注。</li>
 * </ul>
 *
 * <p>所以这里要做的**不是生成内容**，而是三件事：
 * <ol>
 *   <li><b>分类</b>：把每条批注判成 format / spec / vague / instruction；</li>
 *   <li><b>过滤</b>：format 类直接剔除，不进提示词；</li>
 *   <li><b>补壳</b>：vague 类不假装读懂，而是补一个「可执行外壳 + 占位符」，
 *       把缺失信息显式暴露给模型（「请勿自行编造，取不到就写【待补充】」）。</li>
 * </ol>
 *
 * <h3>为什么放 Python 而不是 Java</h3>
 *
 * <p>不是 Java 写不出来，而是这层规则会**频繁调**：词表要加、判据要改、阈值要试。
 * 放在 Python 技能里改完重启 5001 就生效，不用重新打 jar、不用重启主服务；
 * 而且判据本质是「中文文本模式串 + 词表」，Python 写起来更直白。
 *
 * <p><b>关键约束：Python 不改内容来源。</b>技能输出的仍是「这条批注要求什么」，
 * 真正的数据提取仍由 Java 侧从源文档/库表完成 —— 它只把「读不懂的批注」
 * 翻译成「模型能执行的指令」。
 *
 * <h3>降级</h3>
 *
 * <p>Python 不可用 → 原样返回 Java 读到的批注（{@code normalized=false}），
 * 生成链路照常走。批注归一化是「提示词质量增强」，不是「生成必需步骤」。
 */
@Slf4j
@Service
public class AnnotationSkillFacade {

    /** 批注类别常量，与 python-skills/app/skills/annotation_skill.py 保持一致 */
    public static final String KIND_FORMAT = "format";
    public static final String KIND_SPEC = "spec";
    public static final String KIND_VAGUE = "vague";
    public static final String KIND_INSTRUCTION = "instruction";

    @Autowired
    private PySkillClient client;

    @Autowired
    private PySkillProperties props;

    /**
     * 归一化结果。
     */
    public static class NormalizedAnnotations {
        /** 归一化后的批注（format 类已剔除）。Python 失败时是原始批注 */
        public List<AnnotationInfo> annotations = new ArrayList<>();

        /** 是否用了 Python 归一化 */
        public boolean normalized;

        /** 未使用 Python 的原因（成功时为 null） */
        public String fallbackReason;

        /** 统计：原始条数 */
        public int total;

        /** 统计：各分类条数 */
        public int formatCount;
        public int specCount;
        public int vagueCount;
        public int instructionCount;

        /** 被剔除的条数（= formatCount） */
        public int dropped;

        /** 供日志/前端提示的诊断信息 */
        public List<String> warnings = new ArrayList<>();

        /**
         * 因剔除 format 类批注而省下的字符数（只算被扔掉那些的原文长度）。
         *
         * <p>⚠️ 这里刻意只算「扔掉的部分」，不算"net"。
         * 早期实现试图给一个「提示词缩减百分比」，但 vague 类批注补壳后
         * 会从 11 字变成 150 字（要写清「取不到就写【待补充】，不得编造」），
         * 把剔除 17 条字体批注省下的量全抵掉了 → 算出 0% 甚至负值，误导人。
         * 两个绝对值（扔掉多少字 / 补壳加了多少字）比一个百分比诚实得多。
         */
        public int droppedChars;

        /** 因 vague 类补壳而新增的字符数（补壳后总长 - 原文总长，负值按 0 计） */
        public int enrichedChars;

        /** 判成 format 但被保留下来的条数（理论应为 0，用于监控判据是否失守） */
        public int formatKept;
    }

    /**
     * 归一化一批批注。
     *
     * @param annotations Java 侧读到的原始批注（含字体类噪声）
     * @param sections    一级章节标题列表，用于把批注归到章节（可空）
     * @return 永不为 null
     */
    public NormalizedAnnotations normalize(List<AnnotationInfo> annotations, List<String> sections) {
        NormalizedAnnotations out = new NormalizedAnnotations();
        if (annotations == null || annotations.isEmpty()) {
            out.total = 0;
            return out;
        }
        out.total = annotations.size();

        if (!props.isSkillOn("annotation")) {
            out.annotations = new ArrayList<>(annotations);
            out.fallbackReason = "技能未启用（py-skill.skills.annotation=false）";
            return out;
        }

        Map<String, Object> payload = buildPayload(annotations, sections);
        PySkillClient.SkillResult r = client.call("annotation", payload);
        if (!r.isOk()) {
            out.annotations = new ArrayList<>(annotations);
            out.fallbackReason = r.getError();
            log.debug("批注归一化技能未生效，沿用原始批注：{}", r.getError());
            return out;
        }

        JsonNode data = r.getData();
        JsonNode arr = data.path("annotations");
        if (!arr.isArray()) {
            out.annotations = new ArrayList<>(annotations);
            out.fallbackReason = "Python 返回结构异常（无 annotations 数组）";
            return out;
        }

        // 原批注按 commentId 建索引，用于把 Python 结果还原成 AnnotationInfo
        Map<Integer, AnnotationInfo> byId = new HashMap<>();
        for (AnnotationInfo a : annotations) {
            if (a != null && a.getCommentId() != null) {
                byId.put(a.getCommentId(), a);
            }
        }

        List<AnnotationInfo> result = new ArrayList<>();
        for (JsonNode n : arr) {
            int id = n.path("id").asInt(-1);
            String kind = n.path("kind").asText("");
            boolean keep = n.path("keep").asBoolean(true);

            // 计数（分类统计始终按全量算，即使 keep=false 也要算进 dropped）
            switch (kind) {
                case KIND_FORMAT:
                    out.formatCount++;
                    break;
                case KIND_SPEC:
                    out.specCount++;
                    break;
                case KIND_VAGUE:
                    out.vagueCount++;
                    break;
                default:
                    out.instructionCount++;
                    break;
            }

            if (!keep) {
                out.dropped++;
                String dc = n.path("content").asText("");
                if (dc.isEmpty() && byId.get(id) != null && byId.get(id).getContent() != null) {
                    dc = byId.get(id).getContent();
                }
                out.droppedChars += dc.length();
                continue;
            }

            // 判成 format 却还返回 keep=true，说明 Python 侧判据和 keep 逻辑不一致，
            // 属于契约违约，记下来便于排查（正常应为 0）
            if (KIND_FORMAT.equals(kind)) {
                out.formatKept++;
            }

            // 还原成 AnnotationInfo：优先复用原始对象（保留 author/paragraphIndex/anchor）
            AnnotationInfo base = byId.get(id);
            AnnotationInfo copy = new AnnotationInfo();
            if (base != null) {
                copy.setAuthor(base.getAuthor());
                copy.setDataSource(base.getDataSource());
                copy.setDescription(base.getDescription());
                copy.setCreateTime(base.getCreateTime());
                copy.setParagraphIndex(base.getParagraphIndex());
                copy.setAnchor(base.getAnchor());
                copy.setSectionTitle(base.getSectionTitle());
                // 🔴 锚点容器类型三件套必须原样继承。
                //    Python 侧不认识 Word 结构（它只收文本），所以这三个字段只能由
                //    Java 侧读文档时算出、在归一化过程中透传；一旦这里漏拷贝，
                //    下游拿到的批注 anchorType 全为 null → 「批注锚在表格上就生成表格」
                //    这条约束彻底失效，而且不会报错，只会安静地按段落写。
                copy.setAnchorType(base.getAnchorType());
                copy.setAnchorContext(base.getAnchorContext());
                copy.setAnchorTableCols(base.getAnchorTableCols());
            } else {
                copy.setAuthor("模板");
            }
            copy.setCommentId(id);

            // 归一化后的正文：以 Python 给的 content 为准。
            //
            // ⚠️ 这里刻意用 Python 侧的 content 覆盖原文，而不是「原文 + hint 追加」：
            //    vague 类的 hint 是为了让模型知道「别编」，但把原口语句子一起留着
            //    反而会让模型重新按口语去猜（实测「不同工艺此部分有区别」留在提示词里，
            //    模型会自己补一段「本工艺与其他工艺存在差异……」的空话）。
            //    所以对 vague 类，content 已被 Python 替换成「可执行指令 + 占位符」形态。
            String content = n.path("content").asText(null);
            String finalContent = content != null ? content : (base != null ? base.getContent() : "");
            copy.setContent(finalContent);

            // 补壳增量：只对 vague / instruction 计（format 已被过滤掉，spec 通常原样透传）
            if (KIND_VAGUE.equals(kind) || KIND_INSTRUCTION.equals(kind)) {
                int before = (base != null && base.getContent() != null) ? base.getContent().length() : 0;
                int diff = finalContent.length() - before;
                if (diff > 0) out.enrichedChars += diff;
            }

            // Python 反推出的一级章节（比 Java 侧的段落追踪更精确时以它为补充）
            String sec = n.path("section").asText("");
            if (!sec.isEmpty() && (copy.getSectionTitle() == null || copy.getSectionTitle().isEmpty())) {
                copy.setSectionTitle(sec);
            }

            result.add(copy);
        }

        out.annotations = result;
        out.normalized = true;

        JsonNode ws = data.path("warnings");
        if (ws.isArray()) {
            for (JsonNode w : ws) {
                out.warnings.add(w.asText());
            }
        }

        log.info("[批注归一化] 共 {} 条 → 保留 {} 条｜剔除 format {} 条（省 {} 字）"
                        + "｜vague/instruction 补壳 {} 条（增 {} 字）"
                        + "｜spec={} vague={} instruction={}｜{}ms",
                out.total, out.annotations.size(), out.dropped, out.droppedChars,
                out.vagueCount + out.instructionCount, out.enrichedChars,
                out.specCount, out.vagueCount, out.instructionCount, r.getCostMs());
        if (out.formatKept > 0) {
            log.warn("[批注归一化] 有 {} 条被判成 format 但仍返回 keep=true，检查 Python 侧 keep 逻辑", out.formatKept);
        }
        return out;
    }

    /**
     * 构造发给 Python 的载荷。
     *
     * <p>只传纯文本，不传段落下标/锚点等 Java 内部结构 —— Python 侧只做
     * 「读这句话是什么意思」的判断，不需要知道它在文档第几段。
     * 但 anchor 要传：vague 类的补壳需要知道「批注挂在哪句话上」
     * （「为首段射孔位置」挂在「4、射孔:…」上才说得通）。
     */
    private Map<String, Object> buildPayload(List<AnnotationInfo> annotations, List<String> sections) {
        List<Map<String, Object>> arr = new ArrayList<>();
        for (AnnotationInfo a : annotations) {
            if (a == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getCommentId() == null ? -1 : a.getCommentId());
            m.put("content", a.getContent() == null ? "" : a.getContent());
            m.put("anchor", a.getAnchor() == null ? "" : a.getAnchor());
            // 锚点容器类型也传过去：Python 侧据此判断「这条批注要的是表还是段落」，
            // 用于把 vague 类补壳时给出正确的形态提示（「这里原是一张表」）。
            if (a.getAnchorType() != null) {
                m.put("anchorType", a.getAnchorType());
            }
            if (a.getAnchorContext() != null && !a.getAnchorContext().isEmpty()) {
                m.put("anchorContext", a.getAnchorContext());
            }
            if (a.getAnchorTableCols() != null) {
                m.put("anchorTableCols", a.getAnchorTableCols());
            }
            if (a.getSectionTitle() != null && !a.getSectionTitle().isEmpty()) {
                m.put("section", a.getSectionTitle());
            }
            arr.add(m);
        }

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("annotations", arr);
        p.put("sections", sections == null ? Collections.emptyList() : sections);
        p.put("dropFormat", true);
        return p;
    }
}
