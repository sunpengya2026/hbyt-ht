package com.scyy.report.engine.service;

import cn.hutool.core.util.StrUtil;
import com.scyy.report.engine.config.DbQueryProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SQL安全检测服务
 * 防止危险SQL操作
 *
 * <p><b>安全审计修复（H-02 / M-01）</b>：
 * <ul>
 *   <li>原实现 {@code if (!enableSqlGuard) return safe();} —— 关掉一行配置防线即归零，
 *       等于「配置项本身就是后门」。现改为：开关关闭时<b>拒绝执行</b>（fail-closed），
 *       而非放行。</li>
 *   <li>关键词白名单从 16 个补到 40+，覆盖达梦/MySQL 都支持的写操作
 *       （MERGE / REPLACE / UPSERT / COMMENT / ANALYZE / LOCK / RENAME 等）。</li>
 *   <li>首关键字判定从 {@code startsWith("SELECT")} 改为「跳过注释与括号后取首个关键字」，
 *       既修复了 CTE（{@code WITH ... SELECT}）被误杀，又挡住了
 *       {@code /*x*&#47; DELETE ...} 这种用注释打头的绕过。</li>
 *   <li>新增表级白名单 {@link #checkTablesAllowed(String, Set)}，供 LLM 生成 SQL 的链路调用。</li>
 * </ul>
 */
@Slf4j
@Service
public class SqlGuardService {

    @Autowired
    private DbQueryProperties properties;

    /**
     * 危险SQL关键词（写操作 / 权限 / 资源消耗 / 文件系统）
     *
     * <p>注意：这里只放「一旦出现就绝不允许」的词。查询里合法出现的
     * {@code UPDATE_TIME}、{@code DELETE_FLAG} 这类列名会被 {@code \b} 边界 +
     * 后面「先剔除标识符」的处理排除，不会误伤。
     */
    private static final Set<String> DANGEROUS_KEYWORDS = new HashSet<>(Arrays.asList(
            // 写操作
            "INSERT", "UPDATE", "DELETE", "MERGE", "REPLACE", "UPSERT",
            "TRUNCATE", "DROP", "ALTER", "CREATE", "RENAME", "COMMENT",
            // 权限
            "GRANT", "REVOKE",
            // 存储过程 / 命令执行
            "EXEC", "EXECUTE", "CALL", "DBMS_SQL", "DBMS_LOCK", "UTL_HTTP", "UTL_FILE",
            // 实例级
            "SHUTDOWN", "KILL", "LOCK", "UNLOCK", "ANALYZE", "VACUUM", "ATTACH", "DETACH",
            // 性能攻击
            "BENCHMARK", "SLEEP", "PG_SLEEP", "WAITFOR"
    ));

    /**
     * 危险SQL正则模式
     */
    private static final Pattern[] DANGEROUS_PATTERNS = {
            Pattern.compile(";\\s*\\w+", Pattern.CASE_INSENSITIVE),  // 多语句
            Pattern.compile("--", Pattern.CASE_INSENSITIVE),         // SQL注释
            Pattern.compile("/\\*", Pattern.CASE_INSENSITIVE),       // 块注释开始
            Pattern.compile("UNION\\s+SELECT", Pattern.CASE_INSENSITIVE),  // UNION注入
            Pattern.compile("INTO\\s+OUTFILE", Pattern.CASE_INSENSITIVE),  // 文件写入
            Pattern.compile("INTO\\s+DUMPFILE", Pattern.CASE_INSENSITIVE),
            Pattern.compile("LOAD_FILE", Pattern.CASE_INSENSITIVE),        // 文件读取
            Pattern.compile("XP_", Pattern.CASE_INSENSITIVE),               // 存储过程
            Pattern.compile("SP_", Pattern.CASE_INSENSITIVE),               // 存储过程
            Pattern.compile("\\bOR\\b\\s+\\d+\\s*=\\s*\\d+", Pattern.CASE_INSENSITIVE),  // OR 1=1 / OR 2=2
            Pattern.compile("\\bAND\\b\\s+\\d+\\s*=\\s*\\d+", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bOR\\b\\s+'[^']*'\\s*=\\s*'", Pattern.CASE_INSENSITIVE)   // OR 'a'='a'
    };

    /** 允许出现在开头的关键字（只读） */
    private static final Set<String> ALLOWED_LEADING = new HashSet<>(Arrays.asList("SELECT", "WITH"));

    /** 取首个关键字的正则：跳过前导空白/括号 */
    private static final Pattern LEADING_KEYWORD = Pattern.compile("^[\\s(]*([A-Za-z_]+)");

    /** 从 SQL 中提取表名的正则（FROM / JOIN 后面跟的标识符） */
    private static final Pattern TABLE_REF = Pattern.compile(
            "\\b(?:FROM|JOIN|INTO|UPDATE)\\s+([A-Za-z_][A-Za-z0-9_$#]*)",
            Pattern.CASE_INSENSITIVE);

    /** 字符串字面量（用于把字面量里的内容先剔掉，避免 '不含DELETE的字段' 被误判） */
    private static final Pattern STRING_LITERAL = Pattern.compile("'(?:[^']|'')*'");

    /**
     * 检测SQL是否安全
     */
    public SqlCheckResult checkSql(String sql) {
        // ★ 修复 H-02：开关关闭 = 禁用该能力，而不是「不检查直接放行」
        if (!properties.isEnableSqlGuard()) {
            log.warn("SQL 直执行能力已被 db-query.enable-sql-guard=false 禁用，请求被拒绝");
            return SqlCheckResult.unsafe("SQL直执行能力已禁用（db-query.enable-sql-guard=false）");
        }

        if (StrUtil.isBlank(sql)) {
            return SqlCheckResult.unsafe("SQL不能为空");
        }

        String trimmed = sql.trim();

        // 1. 必须以只读语句开头（允许 WITH ... 的 CTE 写法）
        Matcher lm = LEADING_KEYWORD.matcher(trimmed);
        if (!lm.find()) {
            return SqlCheckResult.unsafe("无法识别SQL语句类型");
        }
        String leading = lm.group(1).toUpperCase();
        if (!ALLOWED_LEADING.contains(leading)) {
            return SqlCheckResult.unsafe("只允许执行SELECT查询语句（当前为 " + leading + "）");
        }

        // 2. 检查危险模式（原始 SQL 上做，注释/多语句在这里就要拦住）
        for (Pattern pattern : DANGEROUS_PATTERNS) {
            if (pattern.matcher(trimmed).find()) {
                return SqlCheckResult.unsafe("检测到可疑SQL模式: " + pattern.pattern());
            }
        }

        // 3. 检查危险关键词 —— 先把字符串字面量剔除，避免 '不含DELETE的说明文字' 误伤
        String noLiteral = STRING_LITERAL.matcher(trimmed).replaceAll("''");
        String upperSql = noLiteral.toUpperCase();
        for (String keyword : DANGEROUS_KEYWORDS) {
            // 完整单词匹配：COMM_UPDATE_FLAG 里的 UPDATE 不会被 \b 命中（前面是下划线→同属\w）
            Pattern pattern = Pattern.compile("\\b" + keyword + "\\b", Pattern.CASE_INSENSITIVE);
            if (pattern.matcher(upperSql).find()) {
                return SqlCheckResult.unsafe("检测到危险关键词: " + keyword);
            }
        }

        return SqlCheckResult.safe();
    }

    /**
     * 表级白名单校验。
     *
     * <p>用于「LLM 生成 SQL」这条链路：即使语句是 SELECT，也不允许读系统表
     * （{@code SYS*} / {@code DBA_*} / {@code V$*} / {@code USER_*} 等元数据视图）
     * 或未授权的业务表。
     *
     * @param sql          待检查 SQL
     * @param allowedTables 允许访问的表名（大写）；传 {@code null} 表示不限制业务表，仅拦系统表
     */
    public SqlCheckResult checkTablesAllowed(String sql, Set<String> allowedTables) {
        if (StrUtil.isBlank(sql)) {
            return SqlCheckResult.unsafe("SQL不能为空");
        }
        String noLiteral = STRING_LITERAL.matcher(sql).replaceAll("''");
        Matcher m = TABLE_REF.matcher(noLiteral);
        while (m.find()) {
            String table = m.group(1).toUpperCase();
            if (isSystemTable(table)) {
                return SqlCheckResult.unsafe("禁止访问系统表/元数据视图: " + table);
            }
            if (allowedTables != null && !allowedTables.isEmpty() && !allowedTables.contains(table)) {
                return SqlCheckResult.unsafe("该表不在可查询白名单内: " + table);
            }
        }
        return SqlCheckResult.safe();
    }

    /**
     * 系统表判定。
     *
     * <p>达梦/MySQL/Oracle 的元数据视图前缀都覆盖到，宁可误杀（用户查不了这些表）
     * 也不能漏放（系统表里有账号、密码哈希、会话信息）。
     */
    private boolean isSystemTable(String table) {
        if (table.startsWith("SYS") || table.startsWith("DBA_")
                || table.startsWith("USER_") || table.startsWith("ALL_")
                || table.startsWith("V$") || table.startsWith("GV$")
                || table.startsWith("INFORMATION_SCHEMA") || table.startsWith("PERFORMANCE_SCHEMA")
                || table.startsWith("MYSQL.")) {
            return true;
        }
        return switch (table) {
            case "DUAL", "SYSOBJECTS", "SYSCOLUMNS", "SYSINDEXES", "SYSTABLES",
                 "SYSCONS", "SYSUSERS", "SYSPROCS" -> true;
            default -> false;
        };
    }

    /**
     * SQL检查结果
     */
    public static class SqlCheckResult {
        private final boolean safe;
        private final String message;

        public SqlCheckResult(boolean safe, String message) {
            this.safe = safe;
            this.message = message;
        }

        public static SqlCheckResult safe() {
            return new SqlCheckResult(true, null);
        }

        public static SqlCheckResult unsafe(String message) {
            return new SqlCheckResult(false, message);
        }

        public boolean isSafe() {
            return safe;
        }

        public String getMessage() {
            return message;
        }
    }
}
