package com.scyy.report.engine.service.pump;

import com.scyy.report.engine.service.SourceDocumentOutlineService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 泵注程序「按段预览」服务。
 *
 * <p><b>定位</b>：把本井<b>工程设计文档</b>第六章「施工泵注程序」整章抽出来，
 * 按源文档里每张表为一个「段」返回，供工作台直接预览，并可按段导出 Excel（一段一个 sheet）。
 *
 * <p><b>为什么不复用 {@code AgentFieldExtractor.fillPumpProgram}</b>：
 * 那个方法的产物是「渲染进正文的一张 TableValue」（带合并、带兜底公式合成），
 * 而这里要的是「原样表结构 + 每段独立」，两者口径不同：
 * <ul>
 *   <li>预览/导出要<b>原样</b>：源文档 7 列的表就 7 列，12 列的就 12 列，不能拉齐</li>
 *   <li>要能<b>按段分文件/分 sheet</b>：每张源表一个 sheet</li>
 *   <li>不做兜底合成：没有表就诚实报「文档里没有泵注程序」，不凭空编数</li>
 * </ul>
 *
 * <p><b>识别口径与 AgentFieldExtractor.pickPumpProgramTables 严格一致</b>
 * （同一份文档两处口径不同会出现「预览有 4 段、生成只有 1 段」的自相矛盾）：
 * <ol>
 *   <li>表头含「序号 + 阶段」，且（净液量 / 砂比 / 排量 / 阶段时间）至少一个</li>
 *   <li>或表前 4 段正文含「泵注程序」</li>
 *   <li>排除压裂参数表（表头含 水平段长度 / 压裂段数 / 总砂量）</li>
 * </ol>
 */
@Slf4j
@Service
public class PumpProgramPreviewService {

    @Autowired
    private SourceDocumentOutlineService outlineService;

    /**
     * 从 docx 字节流抽出「施工泵注程序」全部段表。
     *
     * @param in       docx 输入流
     * @param fileName 源文件名（仅用于回填到结果，便于前端提示数据来源）
     */
    public PreviewResult parse(InputStream in, String fileName) throws Exception {
        SourceDocumentOutlineService.Outline outline = outlineService.parse(in, false);
        List<SourceDocumentOutlineService.Block> tables = pickPumpTables(outline);

        PreviewResult result = new PreviewResult();
        result.sourceFileName = fileName;
        result.tableCount = tables.size();

        int seq = 0;
        for (SourceDocumentOutlineService.Block t : tables) {
            List<List<String>> grid = t.gridRows.isEmpty() ? t.allRows : t.gridRows;
            if (grid.isEmpty()) continue;

            List<String> head = new ArrayList<>(grid.get(0));
            List<List<String>> body = new ArrayList<>(grid.subList(1, grid.size()));
            // 丢弃单位行（两行表头的第二行）——与生成链路同一判据
            if (!body.isEmpty() && isUnitOrPlaceholderRow(body.get(0))) {
                body.remove(0);
            }

            // 按自己表头列数对齐（不跨表拉齐）：源文档 7 列 / 12 列各自保持
            int w = head.size();
            List<List<String>> rows = new ArrayList<>();
            for (List<String> r : body) {
                List<String> fixed = new ArrayList<>(r);
                while (fixed.size() < w) fixed.add("");
                if (fixed.size() > w) fixed = new ArrayList<>(fixed.subList(0, w));
                // 整行全空的行丢掉：源文档表格末尾常有一行空占位
                if (isBlankRow(fixed)) continue;
                rows.add(fixed);
            }

            seq++;
            StageTable st = new StageTable();
            st.seq = seq;
            st.headers = head;
            st.rows = rows;

            /*
             * ⚠️ 段标题与桥塞位置**不在表格里**，而在表前的正文段落：
             *      第一段（桥塞位置2100m）泵注程序
             *      （本段合计液量 2533.5 m³…，泵注程序按公式自动生成，可编辑）
             * 表的 text 是「表头首行拼接」，用它解析段号只能得到列名，
             * 桥塞位置更是无处可取（实测 11 段全部 plugDepth=null）。
             * 所以必须回到段落里找。
             */
            String caption = findCaptionBefore(outline, t, seq);
            st.caption = caption;
            st.title = caption.isEmpty() ? cleanTitle(t.text) : caption;
            st.stageNo = extractStageNo(st.title, seq);
            st.plugDepth = extractPlugDepth(caption);
            if (st.plugDepth == null) {
                // 段落里没有就再看表内正文（有些文档把桥塞位置写在表体备注里）
                st.plugDepth = extractPlugDepth(gridText(grid));
            }
            st.sheetName = buildSheetName(st, seq);
            result.stages.add(st);
        }

        if (result.stages.isEmpty()) {
            result.message = "该文档第六章未找到「施工泵注程序」表格（识别口径：表头含 序号+阶段，"
                    + "且含净液量/砂比/排量/阶段时间 之一）。请确认文档含泵注表且未被转成图片。";
        } else {
            int total = result.stages.stream().mapToInt(s -> s.rows.size()).sum();
            result.message = "共识别 " + result.stages.size() + " 段泵注表，合计 " + total + " 行明细";
        }
        return result;
    }

    /** 表头是否含「子阶段」列（压前测试表的特征，正式段表没有） */
    private static boolean headHasSubStage(SourceDocumentOutlineService.Block t) {
        List<List<String>> grid = t.gridRows.isEmpty() ? t.allRows : t.gridRows;
        if (grid.isEmpty()) return false;
        for (String c : grid.get(0)) {
            if (c != null && norm(c).contains(norm("子阶段"))) return true;
        }
        return false;
    }

    /**
     * 取表格上方最近的一段「段标题」正文。
     *
     * <p>源文档形态：{@code 第一段（桥塞位置2100m）泵注程序}。
     * 往上最远找 6 个块就停——再往上会跨到别的段甚至上一章，
     * 把「第五段」的桥塞位置安到「第四段」头上比留空更危险。
     *
     * @return 找到的标题文本，没有返回空串
     */
    private String findCaptionBefore(SourceDocumentOutlineService.Outline outline,
                                     SourceDocumentOutlineService.Block table, int seq) {
        List<SourceDocumentOutlineService.Block> all = outline.blocks;
        int idx = all.indexOf(table);
        if (idx < 0) return "";
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("第\\s*[0-9一二三四五六七八九十]{1,3}\\s*段");
        for (int k = idx - 1; k >= 0 && k >= idx - 6; k--) {
            SourceDocumentOutlineService.Block b = all.get(k);
            if (b.type != SourceDocumentOutlineService.BlockType.PARAGRAPH) continue;
            String tx = b.text == null ? "" : b.text.trim();
            if (tx.isEmpty()) continue;
            // 命中段标题才算；带上「泵注程序」或「桥塞位置」更稳
            if (p.matcher(tx).find() && (tx.contains("泵注程序") || tx.contains("桥塞"))) {
                return cleanTitle(tx);
            }
        }
        return "";
    }

    /** 把整张表拼成一段文本，仅在段落里找不到桥塞位置时兜底使用 */
    private String gridText(List<List<String>> grid) {
        StringBuilder sb = new StringBuilder();
        for (List<String> row : grid) {
            for (String c : row) {
                if (c != null && !c.trim().isEmpty()) sb.append(c.trim()).append(' ');
            }
        }
        return sb.toString();
    }

    /* ============================================================
     *  表定位（口径与 AgentFieldExtractor 保持一致）
     * ============================================================ */

    /** 定位「施工泵注程序」相关全部表格，按文档顺序返回 */
    public List<SourceDocumentOutlineService.Block> pickPumpTables(
            SourceDocumentOutlineService.Outline outline) {
        List<SourceDocumentOutlineService.Block> hits = new ArrayList<>();
        List<SourceDocumentOutlineService.Block> all = outline.tables();
        for (int i = 0; i < all.size(); i++) {
            SourceDocumentOutlineService.Block t = all.get(i);
            String head = norm(t.text);

            // 排除汇总型「压裂参数表」：有这些列说明是参数表，不是泵注明细
            if (head.contains(norm("水平段长度")) || head.contains(norm("压裂段数"))
                    || head.contains(norm("总砂量"))) {
                continue;
            }

            boolean structural = head.contains(norm("序号")) && head.contains(norm("阶段"))
                    && (head.contains(norm("净液量")) || head.contains(norm("砂比"))
                        || head.contains(norm("排量")) || head.contains(norm("阶段时间")));

            boolean byCaption = false;
            if (!structural) {
                // 表前若干段正文里出现「泵注程序」也算（表头可能被合并单元格吃掉）
                int from = Math.max(0, i - 4);
                for (int k = i - 1; k >= from && k >= 0; k--) {
                    SourceDocumentOutlineService.Block b = all.get(k);
                    if (b.type == SourceDocumentOutlineService.BlockType.PARAGRAPH
                            && norm(b.text).contains(norm("泵注程序"))) {
                        byCaption = true;
                        break;
                    }
                }
            }
            if (!structural && !byCaption) continue;

            /*
             * 排除「压前测试泵注程序」。
             *
             * ⚠️ 实测（长平39-4）：紧跟在「六、施工泵注程序」标题下的第一张表
             * 是 7 列的压前测试表（表头 序号|阶段|子阶段|净液量|套管排量|阶段时间|压裂液，
             * 内容 阶梯升排量 / 阶段1..），它靠 byCaption 规则必然被收进来，
             * 于是 10 个正式段变成 11 段，且第一段和真正的「第一段」段号重复、
             * sheet 名也撞成同一个 —— 用户导出后根本分不清哪张是正式泵注。
             *
             * 判据用「表头有 子阶段 列」+「上方没有段标题」两条同时成立：
             * 正式段表的表头是 序号|阶段|净液量|砂浓度|砂比|… 没有子阶段列；
             * 万一某份文档正式表也带子阶段列，只要它上面有「第N段…泵注程序」标题就不排除。
             */
            if (headHasSubStage(t) && findCaptionBefore(outline, t, 0).isEmpty()) {
                continue;
            }
            hits.add(t);
        }
        return hits;
    }

    /* ============================================================
     *  段号 / 桥塞位置 / sheet 名解析
     * ============================================================ */

    /**
     * 从表标题里抠出段号。
     *
     * <p>源文档标题形态实测：{@code 第一段（桥塞位置2890m）}、{@code 第十六段}、
     * {@code 五、施工泵注程序}（空壳表，无段号）。中文数字要先转阿拉伯数，
     * 否则 {@code 第十六段} 会被正则吃成 {@code 十}。
     */
    static Integer extractStageNo(String title, int fallbackSeq) {
        if (title == null || title.isEmpty()) return fallbackSeq;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*([0-9]{1,3}|[一二三四五六七八九十]{1,3})\\s*段")
                .matcher(title);
        if (m.find()) {
            String g = m.group(1);
            if (g.matches("[0-9]+")) return Integer.parseInt(g);
            int cn = cnToInt(g);
            if (cn > 0) return cn;
        }
        return fallbackSeq;
    }

    /** 从表标题/表体里抠桥塞位置（米）。源文档写法：桥塞位置2890m / 桥塞位置 2890 m */
    static Double extractPlugDepth(String text) {
        if (text == null || text.isEmpty()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("桥塞位置\\s*[:：]?\\s*([0-9]+(?:\\.[0-9]+)?)\\s*m?")
                .matcher(text);
        if (m.find()) {
            try {
                return Double.parseDouble(m.group(1));
            } catch (NumberFormatException ignore) {
                return null;
            }
        }
        return null;
    }

    /**
     * 中文数字（≤99）转 int；不认识的返回 -1。
     *
     * <p>⚠️ 单字「十」必须单独处理：它<b>不在</b> {@code 零一二三四五六七八九} 里，
     * 只看单字表会返回 -1，于是「第十段」解析失败、回落到位次序，
     * 表现为「第 11 张表的段号显示成 11，而标题明明写着第十段」——
     * 不报错、只错一个数，最容易漏掉。
     */
    static int cnToInt(String cn) {
        if (cn == null || cn.isEmpty()) return -1;
        String digits = "零一二三四五六七八九";
        if (cn.length() == 1) {
            if ("十".equals(cn)) return 10;
            int d = digits.indexOf(cn.charAt(0));
            return d >= 0 ? d : -1;
        }
        // 处理 十X / X十 / X十X
        int tenIdx = cn.indexOf('十');
        if (tenIdx < 0) return -1;
        int tens = tenIdx == 0 ? 1 : digits.indexOf(cn.charAt(0));
        int ones = tenIdx == cn.length() - 1 ? 0 : digits.indexOf(cn.charAt(tenIdx + 1));
        if (tens < 0 || ones < 0) return -1;
        return tens * 10 + ones;
    }

    /**
     * sheet 名。
     *
     * <p>Excel 硬限制：≤31 字符、不能含 {@code : \ / ? * [ ]}，
     * 且<b>整本工作簿内不得重名</b>——重名会让 POI 抛
     * {@code IllegalArgumentException: The workbook already contains a sheet named ...}，
     * 整份导出失败。所以统一加「第N段-」前缀保证唯一。
     */
    static String buildSheetName(StageTable st, int seq) {
        StringBuilder sb = new StringBuilder();
        sb.append("第").append(st.stageNo == null ? seq : st.stageNo).append("段");
        if (st.plugDepth != null) {
            sb.append("-").append(formatDepth(st.plugDepth));
        }
        String name = sb.toString().replaceAll("[:\\\\/?*\\[\\]]", "-");
        return name.length() > 31 ? name.substring(0, 31) : name;
    }

    private static String formatDepth(double d) {
        return d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    /**
     * 表标题清洗。
     *
     * <p>表 text 是「表头首行拼接」（如「序号 阶段 净液量 套管排量…」），
     * 段落标题则是正常中文句子。两者都走这里，
     * 截断放宽到 80 字——「第一段（桥塞位置2100m）泵注程序」这类标题
     * 一旦被截在括号中间，桥塞位置就解析不出来了。
     */
    static String cleanTitle(String text) {
        if (text == null) return "";
        String t = text.replaceAll("\\s+", " ").trim();
        return t.length() <= 80 ? t : t.substring(0, 80) + "…";
    }

    private static boolean isBlankRow(List<String> row) {
        for (String c : row) {
            if (c != null && !c.trim().isEmpty()) return false;
        }
        return true;
    }

    /**
     * 单位行 / 占位行判定，与 {@code AgentFieldExtractor.isUnitOrPlaceholderRow} 同一口径。
     *
     * <p>特征：非空单元格里括号开头的占多数，且没有任何纯数字；
     * 真实数据行一定含纯数字，两者可区分。不能用「非空 ≤2」判，
     * 表 12 的单位行有 8 个非空格，会被漏判导致整表右移。
     */
    static boolean isUnitOrPlaceholderRow(List<String> row) {
        if (row == null || row.isEmpty()) return false;
        int nonEmpty = 0;
        int unitLike = 0;
        boolean hasPlainNumber = false;
        for (String c : row) {
            String s = c == null ? "" : c.trim();
            if (s.isEmpty()) continue;
            nonEmpty++;
            if (s.startsWith("(") || s.startsWith("（")) {
                unitLike++;
            } else if (s.matches("[0-9]+(?:\\.[0-9]+)?")) {
                hasPlainNumber = true;
            }
        }
        if (nonEmpty == 0) return true;
        if (hasPlainNumber) return false;
        return unitLike > 0 && unitLike * 2 >= nonEmpty;
    }

    /** 归一化：去空白 + 全角括号转半角，用于 contains 比较 */
    private static String norm(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s+", "")
                .replace('（', '(').replace('）', ')')
                .replace('：', ':');
    }

    /* ============================================================
     *  数据模型
     * ============================================================ */

    /** 整章预览结果 */
    public static class PreviewResult {
        /** 数据来源的文件名（前端提示「读自哪份文档」） */
        public String sourceFileName;
        /** 命中表的数量（未过滤空表的原始张数） */
        public int tableCount;
        /** 解析提示：成功时是统计摘要，失败时说明为什么没找到 */
        public String message;
        /**
         * 内容是否取自本机副本。
         *
         * <p>文档中心不可达时会退回 {@code ./tmp/doc-center-store}（仅开发环境），
         * 这时必须在界面上标出来：否则用户会把「本机某次缓存下来的旧文档」
         * 当成线上最新生成结果，据此判断「泵注程序写错了」。
         */
        public boolean fromLocalCache;
        public List<StageTable> stages = new ArrayList<>();

        public String getSourceFileName() { return sourceFileName; }
        public int getTableCount() { return tableCount; }
        public String getMessage() { return message; }
        public boolean isFromLocalCache() { return fromLocalCache; }
        public List<StageTable> getStages() { return stages; }
    }

    /** 一个段 = 源文档里一张泵注表 */
    public static class StageTable {
        /** 位次序号（1 起），与段号可能不同（文档可能只贴了第1、5、16、17段） */
        public int seq;
        /** 表标题原文（截断 60 字） */
        public String title;
        /** 表前正文里的段标题原文（如「第一段（桥塞位置2100m）泵注程序」），没找到为空串 */
        public String caption;
        /** 段号（从标题解析，解析不到则用位次） */
        public Integer stageNo;
        /** 桥塞位置（m），解析不到为 null */
        public Double plugDepth;
        /** 导出 Excel 时的 sheet 名（已做重名与非法字符处理） */
        public String sheetName;
        public List<String> headers = new ArrayList<>();
        public List<List<String>> rows = new ArrayList<>();

        public int getSeq() { return seq; }
        public String getTitle() { return title; }
        public String getCaption() { return caption; }
        public Integer getStageNo() { return stageNo; }
        public Double getPlugDepth() { return plugDepth; }
        public String getSheetName() { return sheetName; }
        public List<String> getHeaders() { return headers; }
        public List<List<String>> getRows() { return rows; }
        public int getRowCount() { return rows.size(); }
        public int getColCount() { return headers.size(); }
    }
}
