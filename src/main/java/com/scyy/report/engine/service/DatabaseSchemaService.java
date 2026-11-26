package com.scyy.report.engine.service;

import com.scyy.report.engine.model.TableSchema;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 数据库Schema服务
 * 获取数据库表结构信息，用于给LLM提供上下文
 */
@Slf4j
@Service
public class DatabaseSchemaService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 缓存表结构信息，避免频繁查询数据库
     */
    private final Map<String, TableSchema> schemaCache = new ConcurrentHashMap<>();

    /**
     * 缓存过期时间(分钟)
     */
    private static final long CACHE_EXPIRE_MINUTES = 30;

    /**
     * 缓存时间记录
     */
    private long lastRefreshTime = 0;

    /**
     * 是否为达梦数据库
     */
    private boolean isDmDatabase = false;

    @PostConstruct
    public void init() {
        // ★ 审计 L-01：原实现 getConnection() 后从不 close，
        // 每次启动/重连都漏一个连接，连接池耗尽后表现为「系统突然全部 500」。
        try (java.sql.Connection conn = jdbcTemplate.getDataSource().getConnection()) {
            String databaseProductName = conn.getMetaData().getDatabaseProductName();
            log.info("检测到数据库类型: {}", databaseProductName);
            String lower = databaseProductName.toLowerCase();
            isDmDatabase = lower.contains("dm") || lower.contains("dameng");
        } catch (Exception e) {
            log.warn("检测数据库类型失败: {}", e.getMessage());
        }
    }

    /**
     * 获取所有表的信息
     */
    public List<String> getAllTables() {
        try {
            // ★ 审计 L-02：原实现 if/else 两个分支的 SQL 完全相同（死代码，误导维护者）。
            //   USER_TABLES 是达梦/Oracle 的视图，MySQL 需走 INFORMATION_SCHEMA。
            String sql = isDmDatabase
                    ? "SELECT TABLE_NAME FROM USER_TABLES ORDER BY TABLE_NAME"
                    : "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES "
                      + "WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME";
            return jdbcTemplate.queryForList(sql).stream()
                    .map(row -> (String) row.get("TABLE_NAME"))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("获取表列表失败: {}", e.getMessage(), e);
            return Collections.emptyList();
        }
    }

    /**
     * 获取指定表的结构信息
     */
    public TableSchema getTableSchema(String tableName) {
        // 先检查缓存
        TableSchema cached = schemaCache.get(tableName);
        if (cached != null) {
            return cached;
        }

        try {
            String columnsSql;
            if (isDmDatabase) {
                columnsSql = "SELECT " +
                        "  a.COLUMN_NAME, " +
                        "  a.DATA_TYPE, " +
                        "  a.DATA_LENGTH, " +
                        "  a.DATA_PRECISION, " +
                        "  a.DATA_SCALE, " +
                        "  a.NULLABLE, " +
                        "  a.DATA_DEFAULT, " +
                        "  b.COMMENTS as COLUMN_COMMENT " +
                        "FROM USER_TAB_COLUMNS a " +
                        "LEFT JOIN USER_COL_COMMENTS b ON a.TABLE_NAME = b.TABLE_NAME AND a.COLUMN_NAME = b.COLUMN_NAME " +
                        "WHERE a.TABLE_NAME = ? " +
                        "ORDER BY a.COLUMN_ID";
            } else {
                // MySQL 兼容
                columnsSql = "SELECT " +
                        "  COLUMN_NAME, " +
                        "  DATA_TYPE, " +
                        "  COLUMN_TYPE, " +
                        "  IS_NULLABLE, " +
                        "  COLUMN_DEFAULT, " +
                        "  COLUMN_COMMENT " +
                        "FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? " +
                        "ORDER BY ORDINAL_POSITION";
            }

            List<Map<String, Object>> columnRows = jdbcTemplate.queryForList(columnsSql, tableName.toUpperCase());

            // 获取主键信息
            Set<String> primaryKeys = getPrimaryKeys(tableName);

            List<TableSchema.ColumnInfo> columns = new ArrayList<>();
            for (Map<String, Object> row : columnRows) {
                String columnName = getStringValue(row, "COLUMN_NAME");
                String dataType = buildDataType(row, isDmDatabase);

                TableSchema.ColumnInfo columnInfo = TableSchema.ColumnInfo.builder()
                        .columnName(columnName)
                        .dataType(dataType)
                        .columnComment(getStringValue(row, "COLUMN_COMMENT"))
                        .nullable("N".equalsIgnoreCase(getStringValue(row, "NULLABLE")) ||
                                  "NO".equalsIgnoreCase(getStringValue(row, "IS_NULLABLE")) ? false : true)
                        .defaultValue(getStringValue(row, "DATA_DEFAULT"))
                        .isPrimaryKey(primaryKeys.contains(columnName))
                        .build();
                columns.add(columnInfo);
            }

            // 获取表注释
            String tableComment = getTableComment(tableName);

            TableSchema schema = TableSchema.builder()
                    .tableName(tableName)
                    .tableComment(tableComment)
                    .columns(columns)
                    .primaryKeys(new ArrayList<>(primaryKeys))
                    .build();

            // 缓存
            schemaCache.put(tableName, schema);
            return schema;

        } catch (Exception e) {
            log.error("获取表 {} 的结构信息失败: {}", tableName, e.getMessage(), e);
            return null;
        }
    }

    /**
     * 获取表的主键信息
     */
    private Set<String> getPrimaryKeys(String tableName) {
        try {
            String pkSql;
            if (isDmDatabase) {
                pkSql = "SELECT b.COLUMN_NAME FROM USER_CONSTRAINTS a " +
                        "JOIN USER_CONS_COLUMNS b ON a.CONSTRAINT_NAME = b.CONSTRAINT_NAME " +
                        "WHERE a.CONSTRAINT_TYPE = 'P' AND a.TABLE_NAME = ?";
            } else {
                pkSql = "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND CONSTRAINT_NAME = 'PRIMARY'";
            }

            return jdbcTemplate.queryForList(pkSql, tableName.toUpperCase()).stream()
                    .map(row -> (String) row.get("COLUMN_NAME"))
                    .collect(Collectors.toSet());
        } catch (Exception e) {
            log.warn("获取表 {} 主键信息失败: {}", tableName, e.getMessage());
            return Collections.emptySet();
        }
    }

    /**
     * 获取表注释
     */
    private String getTableComment(String tableName) {
        try {
            String commentSql;
            if (isDmDatabase) {
                commentSql = "SELECT COMMENTS FROM USER_TAB_COMMENTS WHERE TABLE_NAME = ?";
            } else {
                commentSql = "SELECT TABLE_COMMENT FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?";
            }
            List<Map<String, Object>> result = jdbcTemplate.queryForList(commentSql, tableName.toUpperCase());
            if (!result.isEmpty()) {
                return getStringValue(result.get(0), "COMMENTS") != null ?
                       getStringValue(result.get(0), "COMMENTS") :
                       getStringValue(result.get(0), "TABLE_COMMENT");
            }
        } catch (Exception e) {
            log.warn("获取表 {} 注释失败: {}", tableName, e.getMessage());
        }
        return "";
    }

    /**
     * 构建数据类型字符串
     */
    private String buildDataType(Map<String, Object> row, boolean isDm) {
        if (isDm) {
            String dataType = getStringValue(row, "DATA_TYPE");
            Long dataLength = getLongValue(row, "DATA_LENGTH");
            Long precision = getLongValue(row, "DATA_PRECISION");
            Long scale = getLongValue(row, "DATA_SCALE");

            if ("VARCHAR".equalsIgnoreCase(dataType) || "CHAR".equalsIgnoreCase(dataType)) {
                return dataType + "(" + dataLength + ")";
            } else if (precision != null && scale != null && precision > 0) {
                return dataType + "(" + precision + "," + scale + ")";
            }
            return dataType;
        } else {
            return getStringValue(row, "COLUMN_TYPE");
        }
    }

    /**
     * 安全获取字符串值
     */
    private String getStringValue(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value != null ? value.toString() : null;
    }

    /**
     * 安全获取Long值
     */
    private Long getLongValue(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) return null;
        if (value instanceof Long) return (Long) value;
        if (value instanceof Number) return ((Number) value).longValue();
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 生成表结构的文本描述，用于给LLM做上下文
     */
    public String generateSchemaContext(List<String> tables) {
        StringBuilder context = new StringBuilder();
        context.append("数据库表结构如下：\n\n");

        List<String> tablesToQuery = (tables != null && !tables.isEmpty()) ? tables : getAllTables();

        for (String tableName : tablesToQuery) {
            TableSchema schema = getTableSchema(tableName);
            if (schema == null) continue;

            context.append("## ").append(schema.getTableName());
            if (schema.getTableComment() != null && !schema.getTableComment().isEmpty()) {
                context.append(" (").append(schema.getTableComment()).append(")");
            }
            context.append("\n");

            if (schema.getPrimaryKeys() != null && !schema.getPrimaryKeys().isEmpty()) {
                context.append("主键: ").append(String.join(", ", schema.getPrimaryKeys())).append("\n");
            }

            context.append("| 字段名 | 类型 | 说明 |\n");
            context.append("|--------|------|------|\n");

            for (TableSchema.ColumnInfo col : schema.getColumns()) {
                String comment = col.getColumnComment() != null ? col.getColumnComment() : "";
                context.append("| ").append(col.getColumnName())
                       .append(" | ").append(col.getDataType())
                       .append(" | ").append(comment).append(" |\n");
            }
            context.append("\n");
        }

        return context.toString();
    }

    /**
     * 清除缓存
     */
    public void clearCache() {
        schemaCache.clear();
        lastRefreshTime = 0;
        log.info("数据库Schema缓存已清除");
    }

    /**
     * 检查并刷新缓存
     */
    public void checkAndRefreshCache() {
        if (System.currentTimeMillis() - lastRefreshTime > CACHE_EXPIRE_MINUTES * 60 * 1000) {
            clearCache();
            lastRefreshTime = System.currentTimeMillis();
        }
    }
}
