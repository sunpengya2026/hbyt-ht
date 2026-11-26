package com.scyy.report.engine.service;

import com.scyy.report.engine.model.NaturalLanguageQueryRequest;
import com.scyy.report.engine.model.NaturalLanguageQueryResponse;
import com.scyy.report.engine.service.SqlGuardService.SqlCheckResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 自然语言数据库查询服务
 * 将自然语言转换为 SQL 供人工审阅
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

    public NaturalLanguageQueryResponse generateSqlOnly(NaturalLanguageQueryRequest request) {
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

            sql = cleanSql(sql);
            SqlCheckResult checkResult = sqlGuardService.checkSql(sql);
            if (checkResult.isSafe()) {
                checkResult = sqlGuardService.checkTablesAllowed(sql, null);
            }
            if (!checkResult.isSafe()) {
                return buildErrorResponse("生成的SQL未通过安全检查: " + checkResult.getMessage(), startTime);
            }

            return NaturalLanguageQueryResponse.builder()
                    .sql(sql)
                    .status("dry_run")
                    .totalTimeMs(System.currentTimeMillis() - startTime)
                    .build();
        } catch (Exception e) {
            log.error("生成 SQL 失败", e);
            return buildErrorResponse("SQL 生成失败", startTime);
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
     * 构建错误响应
     */
    private NaturalLanguageQueryResponse buildErrorResponse(String errorMessage, long startTime) {
        return NaturalLanguageQueryResponse.builder()
                .status("failed")
                .errorMessage(errorMessage)
                .totalTimeMs(System.currentTimeMillis() - startTime)
                .build();
    }
}
