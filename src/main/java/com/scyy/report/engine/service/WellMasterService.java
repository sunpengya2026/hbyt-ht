package com.scyy.report.engine.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 井库（主数据 CD_WELL）井号联想服务。
 *
 * <p>工作台「建井号」时输入井名，前端调用这里做模糊匹配并给出下拉候选，
 * 避免手工录错井号；选中候选后一并回填井型 / 井别 / <b>区块</b>。
 *
 * <p><b>表结构要点</b>（CD_WELL，共 50 列，已实测）：
 * <ul>
 *   <li>{@code WELL_ID} 主键，如 {@code HB00014912}</li>
 *   <li>{@code WELL_COMMON_NAME} 通用井名（汉字井名），如 {@code 郑58-5B-3平2} —— <b>给用户看的</b></li>
 *   <li>{@code WELL_LEGAL_NAME} 规范井号，多为拼音大写，如 {@code ZHENG58-5B-3PING2}</li>
 *   <li>{@code WELL_TYPE} / {@code WELL_PURPOSE} 存的是字典 VALUE_ID（形如 {@code ATSVZB100003525}），
 *       中文名在 {@code CD_ATTRIBUTE_SPECS_VALUE.NAME}</li>
 *   <li>{@code STRUCTURE_POS} 构造位置长文本，约 17%（4521/26714）含「XX断块」，<b>只能做兜底</b></li>
 * </ul>
 *
 * <p><b>🔴 CD_WELL 没有任何区块编码字段</b>（2026-11-15 实测澄清）：
 * <ul>
 *   <li>{@code FIELD_UNIT_ID} —— <b>该列根本不存在</b>。旧版 BASE_SELECT 写
 *       {@code LEFT JOIN CD_GEO_UNIT g ON g.PROJECT_ID = w.FIELD_UNIT_ID}，
 *       因列不存在整条 SQL 报错，被 catch 后静默返回空 → 表现为「区块永远填不上」</li>
 *   <li>{@code PROJECT_ID} → {@code CD_GEO_UNIT.PROJECT_NAME} 得到的是「马必合作」这类
 *       项目 / 合作区块，<b>不是断块级</b>，对不上字典</li>
 *   <li>{@code GROUP_UNIT_ID} 实测<b>全部为空</b>，关联不出任何名称</li>
 * </ul>
 *
 * <p><b>因此区块采用「井名前缀匹配区块字典」方案</b>：
 * {@code COMM_CODING_SORT_DETAIL} 的区块名天然就是「井名前缀 + 断块/区块」形式，
 * 如 {@code 京273} → {@code 京27断块}、{@code 高30-100X} → {@code 高30断块}、
 * {@code 兴华6区块} / {@code 临华701X区块}。实测 3/3 精确唯一命中。
 *
 * <p>注意：{@code BSFLAG} 在不同表类型不同（{@code CD_WELL.BSFLAG} 是 INT、
 * {@code COMM_CODING_SORT_DETAIL.BSFLAG} 是 VARCHAR），<b>不要跨表套用同一个字面量</b>。
 */
@Slf4j
@Service
public class WellMasterService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 区块字典过滤条件 —— <b>必须与 {@code WorkbenchTreeService.listBlockOptions}
     * 完全一致</b>，否则下拉里选中的区块与自动回填的编码会落到两套口径。
     *
     * <p>实测：这三个条件筛出 368 条，与再加 {@code CODING_SORT_ID='0300100011'}
     * 的结果完全相同（{@code OIL_FIELD_BLOCK_NAME IS NOT NULL} 已经把另一套
     * {@code CODING_SORT_ID='1007'} 的同名记录排除了），故不再写死 sort_id。
     */
    private static final String BLOCK_DICT_WHERE = """
            FROM COMM_CODING_SORT_DETAIL c
            WHERE c.BSFLAG = '0'
              AND c.END_IF = '1'
              AND c.CODING_NAME IS NOT NULL
              AND c.OIL_FIELD_BLOCK_NAME IS NOT NULL
            """;

    /** 井型 / 井别字典关联（CD_WELL 本身无区块字段，区块由 {@link #resolveBlockByWellName} 单独解析） */
    private static final String BASE_SELECT = """
            SELECT w.WELL_ID,
                   w.WELL_COMMON_NAME,
                   w.WELL_LEGAL_NAME,
                   w.STRUCTURE_POS,
                   wt.NAME  AS WELL_TYPE_NAME,
                   wp.NAME  AS WELL_PURPOSE_NAME
            FROM CD_WELL w
            LEFT JOIN CD_ATTRIBUTE_SPECS_VALUE wt ON wt.VALUE_ID = w.WELL_TYPE
            LEFT JOIN CD_ATTRIBUTE_SPECS_VALUE wp ON wp.VALUE_ID = w.WELL_PURPOSE
            """;

    /**
     * 井号联想：按关键字模糊匹配 CD_WELL。
     *
     * <p>同时匹配「通用井名」和「规范井号」，并对结果做<b>相关度排序</b>：
     * 完全相等 → 前缀匹配 → 包含匹配，同档内短的在前（更贴近用户想找的那口井）。
     *
     * @param keyword 关键字，1 个字符即可（前端会做防抖）
     * @param limit   返回条数上限，默认 20，最大 100
     */
    public List<Map<String, Object>> suggest(String keyword, int limit) {
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) return new ArrayList<>();
        int cap = limit <= 0 ? 20 : Math.min(limit, 100);

        String like = "%" + escapeLike(kw) + "%";
        String prefix = escapeLike(kw) + "%";

        // 用 CASE 打相关度分档，再按「是否前缀 / 名称长度」排；DM8 支持 CASE WHEN 与 ROWNUM
        String sql = BASE_SELECT + """
                WHERE (UPPER(w.WELL_COMMON_NAME) LIKE UPPER(?)
                       OR UPPER(w.WELL_LEGAL_NAME) LIKE UPPER(?))
                ORDER BY
                    CASE
                        WHEN UPPER(w.WELL_COMMON_NAME) = UPPER(?) THEN 0
                        WHEN UPPER(w.WELL_LEGAL_NAME) = UPPER(?) THEN 0
                        WHEN UPPER(w.WELL_COMMON_NAME) LIKE UPPER(?) THEN 1
                        WHEN UPPER(w.WELL_LEGAL_NAME) LIKE UPPER(?) THEN 1
                        ELSE 2
                    END,
                    LENGTH(w.WELL_COMMON_NAME),
                    w.WELL_COMMON_NAME
                """;

        String wrapped = "SELECT * FROM (" + sql + ") WHERE ROWNUM <= " + cap;

        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    wrapped, like, like, kw, kw, prefix, prefix);
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (Map<String, Object> r : rows) {
                out.add(toSuggestion(r, kw));
            }
            return out;
        } catch (Exception e) {
            log.error("井库联想查询失败，keyword={}: {}", kw, e.getMessage());
            return new ArrayList<>();
        }
    }

    /** 精确查一口井（用于建井号时校验/回填） */
    public Map<String, Object> findExact(String wellName) {
        String name = wellName == null ? "" : wellName.trim();
        if (name.isEmpty()) return null;
        String sql = "SELECT * FROM (" + BASE_SELECT +
                " WHERE UPPER(w.WELL_COMMON_NAME) = UPPER(?) OR UPPER(w.WELL_LEGAL_NAME) = UPPER(?)" +
                ") WHERE ROWNUM <= 1";
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, name, name);
            return rows.isEmpty() ? null : toSuggestion(rows.get(0), name);
        } catch (Exception e) {
            log.error("井库精确查询失败，wellName={}: {}", name, e.getMessage());
            return null;
        }
    }

    /**
     * 由井名解析所属区块（返回区块字典的编码 + 名称）。
     *
     * <p>策略按优先级逐级降级，前一级命中即返回：
     * <ol>
     *   <li><b>前缀匹配</b>（主路径，实测最准）：取井名前缀去匹配区块名，如
     *       {@code 京273} → {@code 京27断块}。井名末尾的 {@code X} 先剥掉（{@code 高30-100X}）
     *   </li>
     *   <li><b>最长公共前缀</b>：把井名逐字符截短（至少 2 字），找到以该前缀开头的区块名，
     *       取最短的区块名（最贴近）。用于 {@code 郑58-5B-3平2} 这类带后缀的复杂井名</li>
     *   <li><b>STRUCTURE_POS 兜底</b>：构造位置文本里 {@code LIKE '%区块名%'}
     *       （仅 17% 井有值，命中即用）</li>
     * </ol>
     *
     * @return {@code {blockCodeId, blockName, blockMatchBy}}；解析不到时返回空 Map，
     *         <b>绝不返回 null</b>（前端无需判空）
     */
    public Map<String, String> resolveBlockByWellName(String wellName, String structurePos) {
        Map<String, String> out = new LinkedHashMap<>();
        String name = wellName == null ? "" : wellName.trim();
        if (name.isEmpty()) return out;

        // 剥掉末尾 X（高30-100X → 高30-100）
        String base = name.replaceAll("(?i)[Xx]$", "");

        Map<String, String> hit = matchBlockByWellName(base);
        if (hit != null) return hit;

        // ③ STRUCTURE_POS 兜底：构造位置文本里出现区块名
        //
        // 🔴 必须只认「断块 / 区块」结尾的候选（2026-11-15）：
        //    构造位置长文本里混着大量地名，如「冀中坳陷饶阳凹陷蠡县斜坡…」，
        //    而字典里存在「蠡县」这种条目 → 会把「高10」判成「蠡县」区块。
        //    只要限定后缀，`蠡县` / `任丘` / `保定凹陷` 这类就不会再乱命中。
        String pos = structurePos == null ? "" : structurePos.trim();
        if (!pos.isEmpty()) {
            try {
                String sql = "SELECT * FROM (SELECT c.CODING_CODE_ID, c.CODING_NAME " + BLOCK_DICT_WHERE +
                        "   AND (c.CODING_NAME LIKE '%断块' OR c.CODING_NAME LIKE '%区块')" +
                        "   AND INSTR(?, c.CODING_NAME) > 0" +
                        " ORDER BY LENGTH(c.CODING_NAME) DESC) WHERE ROWNUM <= 1";
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, pos);
                if (!rows.isEmpty()) {
                    out.put("blockCodeId", str(rows.get(0).get("CODING_CODE_ID")));
                    out.put("blockName", str(rows.get(0).get("CODING_NAME")));
                    out.put("blockMatchBy", "构造位置");
                    return out;
                }
            } catch (Exception e) {
                log.warn("按构造位置解析区块失败: {}", e.getMessage());
            }
        }
        return out;
    }

    /**
     * 按井名匹配区块字典 —— <b>必须在数字边界上对齐</b>。
     *
     * <p>🔴 这里踩过的坑（2026-11-15）：早先用「井名逐字截短 + {@code LIKE '前缀%'}」
     * 会大量误匹配 —— {@code 高1} 命中 {@code 高107断块}、{@code 高3} 命中
     * {@code 高30断块}、{@code 高2} 命中 {@code 高20断块}。原因是前缀后面紧跟的
     * 字符仍是数字，说明井号根本没断在这里。
     *
     * <p>正确做法是<b>反过来用区块名去对齐井名</b>：区块名去掉「断块 / 区块 / 构造 / 油田」
     * 等后缀得到「区块井号前缀」（如 {@code 高107断块 → 高107}），然后要求：
     * <ol>
     *   <li>井名以该前缀开头；</li>
     *   <li>且井名在该前缀处<b>恰好结束或遇到非数字字符</b>
     *       （{@code 高30-100X → 高30-100}，前缀 {@code 高30} 之后是 {@code -}，合法；
     *       而 {@code 高1} 对前缀 {@code 高107} 直接不满足「以它开头」）；</li>
     *   <li>多个候选时取最长前缀（最贴近），等长取 {@code CODING_SHOW_ID} 最小。</li>
     * </ol>
     */
    /**
     * 按井名匹配区块字典。
     *
     * <p>🔴 这里踩过两轮坑，最终规则如下（2026-11-15）：
     *
     * <p><b>坑 1</b>：用「井名逐字截短 + {@code LIKE '前缀%'}」会大量误匹配 ——
     * {@code 高1} 命中 {@code 高107断块}、{@code 高3} 命中 {@code 高30断块}、
     * {@code 高2} 命中 {@code 高20断块}。因为截短后的前缀恰好是更长区块键的前缀。
     *
     * <p><b>坑 2</b>：改成「区块键必须是井名前缀 + 数字边界不许是数字」后又把正常井拦掉了 ——
     * {@code 京273} 的区块键是 {@code 京27}，后面紧跟序号 {@code 3} 是数字，被误判为不匹配。
     *
     * <p><b>最终规则</b>：把区块键拆成「文字头 + 数字主号」（{@code 京27 → 京|27}、
     * {@code 高107 → 高|107}），然后要求：
     * <ol>
     *   <li>井名以文字头开头（{@code 京273} 以 {@code 京} 开头 ✓）；</li>
     *   <li>井名文字头之后那串<b>连续数字</b>（{@code 273}）必须以区块主号（{@code 27}）开头；
     *       —— {@code 高1} 的数字串是 {@code 1}，不以 {@code 107} 开头 → 不匹配 ✓
     *       —— {@code 高11} 的数字串是 {@code 11}，不以 {@code 30} 开头 → 不匹配 ✓
     *       —— {@code 高30-100X} 的数字串是 {@code 30}，以 {@code 30} 开头 → 匹配 ✓</li>
     *   <li>多个候选取区块主号最长者（最贴近），等长取 {@code CODING_SHOW_ID} 最小。</li>
     * </ol>
     */
    private Map<String, String> matchBlockByWellName(String wellName) {
        List<Map<String, Object>> rows;
        try {
            // 同首字过滤 + 名称长度接近，避免全量 368 条都参与比较
            String sql = "SELECT c.CODING_CODE_ID, c.CODING_NAME " + BLOCK_DICT_WHERE +
                    "   AND SUBSTR(c.CODING_NAME, 1, 1) = SUBSTR(?, 1, 1)" +
                    "   AND LENGTH(c.CODING_NAME) <= LENGTH(?) + 6" +
                    " ORDER BY c.CODING_SHOW_ID NULLS LAST, LENGTH(c.CODING_NAME)";
            rows = jdbcTemplate.queryForList(sql, wellName, wellName);
        } catch (Exception e) {
            log.warn("查询区块候选失败，wellName={}: {}", wellName, e.getMessage());
            return null;
        }
        if (rows.isEmpty()) return null;

        // 井名的「文字头 + 数字串」，如 京273 → 文字头「京」、数字串「273」
        String wHead = leadingNonDigit(wellName);
        String wNum = leadingDigits(wellName.substring(wHead.length()));
        if (wHead.isEmpty() || wNum.isEmpty()) return null;

        String bestName = null;
        String bestCode = null;
        String bestKey = null;
        int bestNumLen = -1;
        for (Map<String, Object> r : rows) {
            String blockName = str(r.get("CODING_NAME"));
            if (blockName.isEmpty()) continue;
            String key = blockNameKey(blockName);          // 京27断块 → 京27
            if (key.length() < 2) continue;

            String kHead = leadingNonDigit(key);
            String kNum = leadingDigits(key.substring(kHead.length()));
            if (kHead.isEmpty() || kNum.isEmpty()) continue;   // 无数字的区块名（任丘、蠡县）不走这条
            if (!wHead.equals(kHead)) continue;                // 文字头必须一致
            if (!wNum.startsWith(kNum)) continue;              // 井号数字串必须以区块主号开头
            if (kNum.length() > bestNumLen) {
                bestNumLen = kNum.length();
                bestName = blockName;
                bestCode = str(r.get("CODING_CODE_ID"));
                bestKey = key;
            }
        }
        if (bestName == null) return null;
        Map<String, String> m = new LinkedHashMap<>();
        m.put("blockCodeId", bestCode);
        m.put("blockName", bestName);
        m.put("blockMatchBy", "井名前缀 " + bestKey);
        return m;
    }

    /** 取开头连续的非数字部分（京273 → 京；高30-100X → 高） */
    private String leadingNonDigit(String s) {
        int i = 0;
        while (i < s.length() && !Character.isDigit(s.charAt(i))) i++;
        return s.substring(0, i);
    }

    /** 取开头连续的数字部分（273 → 273；30-100X → 30） */
    private String leadingDigits(String s) {
        int i = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        return s.substring(0, i);
    }

    /** 区块名 → 用于对齐井号的键（去掉「断块 / 区块 / 构造 / 油田 / 潜山」等后缀与括号内容） */
    private String blockNameKey(String blockName) {
        String s = blockName;
        // 去掉括号内容：何庄(潜山) → 何庄
        s = s.replaceAll("[（(].*?[)）]", "");
        // 去掉常见后缀（长的先替换）
        String[] suffixes = {"断块", "区块", "油藏", "构造带", "构造", "油田", "潜山", "山头", "背斜", "斜坡"};
        for (String suf : suffixes) {
            if (s.endsWith(suf)) {
                s = s.substring(0, s.length() - suf.length());
                break;
            }
        }
        return s.trim();
    }

    private Map<String, Object> toSuggestion(Map<String, Object> r, String kw) {
        String commonName = str(r.get("WELL_COMMON_NAME"));
        String legalName = str(r.get("WELL_LEGAL_NAME"));
        String structurePos = str(r.get("STRUCTURE_POS"));

        Map<String, Object> m = new LinkedHashMap<>();
        // 前端下拉展示用井号（汉字井名优先，空则退回规范名）
        m.put("wellName", commonName.isEmpty() ? legalName : commonName);
        m.put("commonName", commonName);
        m.put("legalName", legalName);
        m.put("wellId", str(r.get("WELL_ID")));

        // 区块：CD_WELL 无区块字段，靠井名前缀 + 构造位置解析「编码 + 名称」
        Map<String, String> block = resolveBlockByWellName(
                commonName.isEmpty() ? legalName : commonName, structurePos);
        m.put("block", block.getOrDefault("blockName", ""));
        m.put("blockCodeId", block.getOrDefault("blockCodeId", ""));
        m.put("blockMatchBy", block.getOrDefault("blockMatchBy", ""));

        m.put("wellType", str(r.get("WELL_TYPE_NAME")));
        m.put("wellPurpose", str(r.get("WELL_PURPOSE_NAME")));
        // 是否与关键字完全一致（前端可据此提示「井库已存在」）
        m.put("exact", commonName.equalsIgnoreCase(kw) || legalName.equalsIgnoreCase(kw));
        return m;
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    /** 转义 LIKE 通配符，避免用户输入的 % _ 被当成通配 */
    private String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
