package com.scyy.report.engine.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.scyy.report.engine.config.DbQueryProperties;
import com.scyy.report.engine.model.NaturalLanguageQueryRequest;
import com.scyy.report.engine.model.NaturalLanguageQueryResponse;
import com.scyy.report.engine.service.SqlGuardService.SqlCheckResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自然语言数据库查询服务
 * 将自然语言转换为SQL并执行查询
 */
@Slf4j
@Service
public class DatabaseQueryService {

    @Autowired
    private LLMService llmService;

    @Autowired
    private DatabaseSchemaService schemaService;

    @Autowired
    private SqlGuardService sqlGuardService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DbQueryProperties properties;

    /** 硬上限：无论配置与入参如何，单次查询最多返回这么多行 */
    private static final int HARD_ROW_LIMIT = 5000;

    /**
     * 系统提示词 - SQL生成
     */
    private static final String SQL_GENERATION_SYSTEM_PROMPT = """
            你是一个专业的SQL生成助手，负责将用户的自然语言查询转换为SQL语句。

            注意事项：
            1. 只生成 SELECT 查询语句，不要生成 INSERT、UPDATE、DELETE 等危险操作
            2. 使用达梦DM8数据库语法
            3. 只使用提供的表结构和字段，不要臆造字段
            4. 查询要简洁高效，避免全表扫描
            5. 如果用户询问的字段在表中不存在，返回空查询结果并说明原因
            6. 返回的结果要易读，字段名使用中文别名

            输出格式：
            请只返回SQL语句本身，不要有其他解释说明。
            如果无法生成有效的SQL，返回：UNABLE_TO_GENERATE:原因
            """;

    /**
     * 执行自然语言查询
     */
    public NaturalLanguageQueryResponse executeQuery(NaturalLanguageQueryRequest request) {
        long startTime = System.currentTimeMillis();

        try {
            // 1. 生成SQL
            String sql = generateSql(request.getQuery(), request.getTables());
            if (sql == null) {
                return buildErrorResponse("SQL生成失败", startTime);
            }

            if (sql.startsWith("UNABLE_TO_GENERATE:")) {
                return NaturalLanguageQueryResponse.builder()
                        .sql("")
                        .status("failed")
                        .errorMessage(sql.substring("UNABLE_TO_GENERATE:".length()))
                        .totalTimeMs(System.currentTimeMillis() - startTime)
                        .build();
            }

            // 清理SQL
            sql = cleanSql(sql);

            log.info("生成的SQL: {}", sql);

            // ★ 修复 H-06：LLM 生成的 SQL 同样是「不可信输入」，必须与用户直传 SQL
            //    走同一道校验。原实现只在 executeRawSql 里调 checkSql，
            //    自然语言链路可被提示词注入生成 DELETE 并直接执行。
            SqlCheckResult checkResult = assertReadOnly(sql);
            if (!checkResult.isSafe()) {
                log.warn("LLM 生成的 SQL 未通过安全检查: {} - SQL: {}", checkResult.getMessage(), sql);
                return buildErrorResponse("生成的SQL未通过安全检查: " + checkResult.getMessage(), startTime);
            }

            // 如果是dryRun模式，只返回SQL
            if (Boolean.TRUE.equals(request.getDryRun())) {
                return NaturalLanguageQueryResponse.builder()
                        .sql(sql)
                        .status("dry_run")
                        .totalTimeMs(System.currentTimeMillis() - startTime)
                        .build();
            }

            // 2. 执行查询
            long queryStartTime = System.currentTimeMillis();
            List<Map<String, Object>> results = executeSql(sql, request.getMaxRows());
            long queryTime = System.currentTimeMillis() - queryStartTime;

            // 3. 获取查询的表名
            List<String> queriedTables = extractTableNames(sql);

            return NaturalLanguageQueryResponse.builder()
                    .sql(sql)
                    .results(results)
                    .rowCount(results.size())
                    .queryTimeMs(queryTime)
                    .totalTimeMs(System.currentTimeMillis() - startTime)
                    .queriedTables(queriedTables)
                    .status("success")
                    .explanation(generateExplanation(request.getQuery(), results.size()))
                    .build();

        } catch (Exception e) {
            log.error("执行查询失败: {}", e.getMessage(), e);
            return buildErrorResponse(e.getMessage(), startTime);
        }
    }

    /**
     * 生成SQL语句
     */
    private String generateSql(String query, List<String> tables) {
        // 获取表结构上下文
        String schemaContext = schemaService.generateSchemaContext(tables);

        // 构建完整的提示词
        String fullPrompt = String.format("""
                表结构信息：
                %s

                用户查询：%s

                请生成对应的SQL查询语句。
                """, schemaContext, query);

        // 调用LLM生成SQL
        return llmService.generate(SQL_GENERATION_SYSTEM_PROMPT, fullPrompt);
    }

    /**
     * 执行SQL查询
     *
     * <p><b>安全审计修复 M-01 / M-02 / M-03</b>：
     * <ul>
     *   <li>M-01：原实现 {@code maxRows == null || <= 0} 时<b>完全不加 ROWNUM 包裹</b>，
     *       等于允许一口气拉全表。现统一收敛到 {@link #HARD_ROW_LIMIT} 硬上限。</li>
     *   <li>M-02：原实现虽配置了 {@code db-query.query-timeout} 但<b>从未 setQueryTimeout</b>，
     *       慢查询会一直占连接。现真正生效。</li>
     *   <li>M-03：原实现把达梦异常原文 {@code e.getMessage()} 直接抛给前端，
     *       会泄漏表名/列名/约束名。现只回错误码，完整栈仅进日志。</li>
     * </ul>
     */
    private List<Map<String, Object>> executeSql(String sql, Integer maxRows) {
        // ★ M-01：无论外部传什么，都收敛到 [1, HARD_ROW_LIMIT]
        int limit = (maxRows == null || maxRows <= 0)
                ? properties.getMaxRows()
                : maxRows;
        if (limit <= 0) limit = properties.getMaxRows();
        limit = Math.min(limit, HARD_ROW_LIMIT);

        String baseSql = sql.trim();
        if (baseSql.endsWith(";")) {
            baseSql = baseSql.substring(0, baseSql.length() - 1).trim();
        }
        // 只在最外层没有分页子句时包裹，避免嵌套 ROWNUM 造成语法错误
        if (!baseSql.toUpperCase().contains(" ROWNUM ") && !baseSql.toUpperCase().contains(" FETCH ")) {
            baseSql = "SELECT * FROM (" + baseSql + ") WHERE ROWNUM <= " + limit;
        }

        final String finalSql = baseSql;
        long startTime = System.currentTimeMillis();
        final int queryTimeout = properties.getQueryTimeout();
        try {
            // ★ M-02：queryTimeout 真正生效。
            // 注意：JdbcTemplate.query(String, ResultSetExtractor) 没有超时入口，
            // 必须走 execute(ConnectionCallback) 拿到 Statement 才能 setQueryTimeout。
            // 同时用 setMaxRows 在 JDBC 层再兜一层行数限制（与 ROWNUM 包裹双保险）。
            List<Map<String, Object>> results = jdbcTemplate.execute((java.sql.Connection conn) -> {
                try (java.sql.Statement st = conn.createStatement()) {
                    if (queryTimeout > 0) {
                        st.setQueryTimeout(queryTimeout);
                    }
                    st.setMaxRows(HARD_ROW_LIMIT);
                    try (java.sql.ResultSet rs = st.executeQuery(finalSql)) {
                        List<Map<String, Object>> rows = new ArrayList<>();
                        java.sql.ResultSetMetaData md = rs.getMetaData();
                        int cols = md.getColumnCount();
                        while (rs.next() && rows.size() < HARD_ROW_LIMIT) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int i = 1; i <= cols; i++) {
                                row.put(md.getColumnLabel(i), rs.getObject(i));
                            }
                            rows.add(row);
                        }
                        return rows;
                    }
                }
            });
            log.info("查询执行成功，返回 {} 行，耗时 {} ms（超时 {}s）",
                    results == null ? 0 : results.size(), System.currentTimeMillis() - startTime, queryTimeout);
            return results == null ? new ArrayList<>() : results;
        } catch (Exception e) {
            // ★ M-03：完整栈只进日志，不回显给前端
            log.error("SQL执行失败 - SQL: {}", finalSql, e);
            throw new IllegalStateException("查询执行失败，请联系管理员（错误码 E-DB-QUERY）", e);
        }
    }

    /**
     * 清理SQL中的包装字符（Markdown 代码块 / 首尾空白 / 结尾分号）。
     *
     * <p><b>★ 安全审计修复 H-07（严重）</b>：
     * 原实现有一行 {@code sql = sql.replaceAll("SQL", "");} ——
     * {@code replaceAll} 首参是<b>正则</b>，会把 SQL 文本里所有 "SQL" 字样无差别删掉：
     * <pre>
     *   SELECT * FROM COMM_MYSQL_TABLE   →  SELECT * FROM COMM_MY_TABLE   （查错表，且不报错）
     *   SELECT sql_text FROM t           →  SELECT _text FROM t           （语法错）
     *   SELECT '不含SQL的说明' FROM t     →  SELECT '不含的说明' FROM t     （返回值被篡改）
     * </pre>
     * 这属于<b>静默数据篡改</b>，比报错危险得多。清理只做「去包装」，
     * 绝不改动语句内容本身。
     */
    private String cleanSql(String sql) {
        if (sql == null) return "";

        // 移除 markdown 代码块标记（只剥离开头/结尾的围栏，不动中间内容）
        String s = sql.trim();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) s = s.substring(firstNl + 1);
            int lastFence = s.lastIndexOf("```");
            if (lastFence >= 0) s = s.substring(0, lastFence);
        }
        s = s.trim();

        // 移除末尾的分号
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }

        return s;
    }

    /**
     * 从SQL中提取表名
     */
    private List<String> extractTableNames(String sql) {
        List<String> tables = new ArrayList<>();

        // 简单的FROM子句解析
        Pattern fromPattern = Pattern.compile("FROM\\s+(\\w+)", Pattern.CASE_INSENSITIVE);
        Matcher matcher = fromPattern.matcher(sql);

        while (matcher.find()) {
            String table = matcher.group(1).toUpperCase();
            if (!tables.contains(table)) {
                tables.add(table);
            }
        }

        // JOIN子句解析
        Pattern joinPattern = Pattern.compile("JOIN\\s+(\\w+)", Pattern.CASE_INSENSITIVE);
        Matcher joinMatcher = joinPattern.matcher(sql);

        while (joinMatcher.find()) {
            String table = joinMatcher.group(1).toUpperCase();
            if (!tables.contains(table)) {
                tables.add(table);
            }
        }

        return tables;
    }

    /**
     * 生成自然语言解释
     */
    private String generateExplanation(String originalQuery, int resultCount) {
        if (resultCount == 0) {
            return "根据您的查询「" + originalQuery + "」，未找到匹配的数据。";
        } else if (resultCount == 1) {
            return "根据您的查询「" + originalQuery + "」，找到了 1 条匹配的数据。";
        } else {
            return "根据您的查询「" + originalQuery + "」，找到了 " + resultCount + " 条匹配的数据。";
        }
    }

    /**
     * 构建错误响应
     */
    private NaturalLanguageQueryResponse buildErrorResponse(String errorMessage, long startTime) {
        return NaturalLanguageQueryResponse.builder()
                .status("failed")
                .errorMessage(errorMessage)
                .totalTimeMs(System.currentTimeMillis() - startTime)
                .build();
    }

    /**
     * 只读守门：语法检查 + 系统表检查。
     *
     * <p>两条链路（用户直传 SQL / LLM 生成 SQL）都必须过这一道，
     * 避免以后有人只改了其中一处又开个后门。
     */
    private SqlCheckResult assertReadOnly(String sql) {
        SqlCheckResult syntax = sqlGuardService.checkSql(sql);
        if (!syntax.isSafe()) return syntax;
        return sqlGuardService.checkTablesAllowed(sql, null);
    }

    /**
     * 仅生成SQL（不执行）
     */
    public NaturalLanguageQueryResponse generateSqlOnly(NaturalLanguageQueryRequest request) {
        request.setDryRun(true);
        return executeQuery(request);
    }

    /**
     * 执行已知的SQL
     */
    public NaturalLanguageQueryResponse executeRawSql(String sql, Integer maxRows) {
        long startTime = System.currentTimeMillis();

        try {
            sql = cleanSql(sql);

            // 安全检查（与自然语言链路共用同一道门，见 assertReadOnly）
            SqlCheckResult checkResult = assertReadOnly(sql);
            if (!checkResult.isSafe()) {
                log.warn("SQL安全检查未通过: {} - SQL: {}", checkResult.getMessage(), sql);
                return NaturalLanguageQueryResponse.builder()
                        .status("failed")
                        .errorMessage("SQL安全检查未通过: " + checkResult.getMessage())
                        .totalTimeMs(System.currentTimeMillis() - startTime)
                        .build();
            }

            long queryStartTime = System.currentTimeMillis();
            List<Map<String, Object>> results = executeSql(sql, maxRows);
            long queryTime = System.currentTimeMillis() - queryStartTime;

            return NaturalLanguageQueryResponse.builder()
                    .sql(sql)
                    .results(results)
                    .rowCount(results.size())
                    .queryTimeMs(queryTime)
                    .totalTimeMs(System.currentTimeMillis() - startTime)
                    .status("success")
                    .build();

        } catch (Exception e) {
            log.error("执行SQL失败: {}", e.getMessage(), e);
            return buildErrorResponse(e.getMessage(), startTime);
        }
    }
}
