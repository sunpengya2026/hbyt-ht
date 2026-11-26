package com.scyy.report.engine.service;

import com.scyy.report.engine.model.Well;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 井管理服务
 */
@Slf4j
@Service
public class WellService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 从数据库查询所有井
     */
    private static final String BASE_QUERY = """
        SELECT WELL_ID, WELL_NAME, WELL_TYPE, WELL_SORT, OIL_FIELD_BLOCK,
               HORIZONTAL_LENGTH
        FROM comm_base_well_info
        WHERE BSFLAG = '0' AND LOCKED_IF = '0'
        """;

    private static final String COUNT_QUERY = """
        SELECT COUNT(*) FROM comm_base_well_info 
        WHERE BSFLAG = '0' AND LOCKED_IF = '0'
        """;

    /**
     * RowMapper 将数据库记录映射为 Well 对象
     */
    private final RowMapper<Well> wellRowMapper = new RowMapper<Well>() {
        @Override
        public Well mapRow(ResultSet rs, int rowNum) throws SQLException {
            Well well = new Well();
            well.setWellId(rs.getString("WELL_ID"));
            well.setWellName(rs.getString("WELL_NAME"));
            well.setWellNumber(rs.getString("WELL_ID"));
            
            // 井型映射（简化显示）
            String wellType = rs.getString("WELL_TYPE");
            well.setWellType(mapWellType(wellType));
            
            // 井别映射
            String wellSort = rs.getString("WELL_SORT");
            well.setWellSort(mapWellSort(wellSort));
            
            well.setBlock(rs.getString("OIL_FIELD_BLOCK"));
            well.setHorizontalLength(rs.getDouble("HORIZONTAL_LENGTH"));
            well.setDepth(rs.getDouble("HORIZONTAL_LENGTH")); // 使用水平长度作为参考
            well.setStatus("待生成");
            well.setCreateTime(new Date());
            return well;
        }
    };

    /**
     * 井型映射（编码 -> 中文）
     */
    private String mapWellType(String code) {
        if (code == null) return "未知";
        if (code.contains("0002")) return "采油井";
        if (code.contains("0003")) return "注水井";
        if (code.contains("0004")) return "观察井";
        if (code.contains("0005")) return "水平井";
        if (code.contains("0006")) return "定向井";
        if (code.contains("0007")) return "直井";
        return "其他";
    }

    /**
     * 井别映射（编码 -> 中文）
     */
    private String mapWellSort(String code) {
        if (code == null) return "未知";
        if (code.contains("0011")) return "油井";
        if (code.contains("0012")) return "气井";
        if (code.contains("0013")) return "水井";
        return "其他";
    }

    /**
     * 获取所有井列表（分页）
     */
    public List<Well> listWells() {
        try {
            String sql = BASE_QUERY + " ORDER BY WELL_NAME";
            log.info("查询井列表，SQL: {}", sql);
            return jdbcTemplate.query(sql, wellRowMapper);
        } catch (Exception e) {
            log.error("查询井列表失败: {}", e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    /** 单页最大条数（★ 审计 M-04） */
    private static final int MAX_PAGE_SIZE = 200;

    private static int normalizePage(int page) {
        return Math.max(page, 1);
    }

    private static int normalizePageSize(int pageSize) {
        if (pageSize <= 0) return 20;
        return Math.min(pageSize, MAX_PAGE_SIZE);
    }

    /**
     * 分页查询井列表
     *
     * <p><b>★ 审计 M-04</b>：{@code page}/{@code pageSize} 是 {@code int}，
     * 不存在 SQL 注入；但原实现<b>完全不做范围校验</b>，
     * {@code pageSize=1000000} 会拼出 {@code ROWNUM <= 1000000} 一次拉全表
     * （DB + 内存双重压力）。现统一收敛到 {@link #MAX_PAGE_SIZE}。
     */
    public List<Well> listWells(int page, int pageSize) {
        page = normalizePage(page);
        pageSize = normalizePageSize(pageSize);
        try {
            int offset = (page - 1) * pageSize;
            // DM8 使用 ROWNUM 分页
            String sql = BASE_QUERY + " ORDER BY WELL_NAME";
            sql = "SELECT * FROM (" + sql + ") WHERE ROWNUM <= " + (offset + pageSize);
            
            // 如果需要偏移（第二页及以后），再嵌套一层
            if (offset > 0) {
                sql = "SELECT * FROM (" + sql + ") WHERE ROWNUM > " + offset;
            }
            
            log.info("分页查询井列表，页码: {}, 每页: {}", page, pageSize);
            return jdbcTemplate.query(sql, wellRowMapper);
        } catch (Exception e) {
            log.error("分页查询井列表失败: {}", e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    /**
     * 获取井总数
     */
    public long getTotalCount() {
        try {
            return jdbcTemplate.queryForObject(COUNT_QUERY, Long.class);
        } catch (Exception e) {
            log.error("获取井总数失败: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 根据ID获取井
     */
    public Well getWellById(String wellId) {
        try {
            String sql = BASE_QUERY + " AND WELL_ID = ?";
            List<Well> wells = jdbcTemplate.query(sql, wellRowMapper, wellId);
            return wells.isEmpty() ? null : wells.get(0);
        } catch (Exception e) {
            log.error("查询井详情失败: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * 搜索井（按井名模糊查询）
     */
    public List<Well> searchWells(String keyword) {
        if (keyword == null || keyword.trim().isEmpty()) {
            return listWells();
        }
        try {
            String sql = BASE_QUERY + " AND WELL_NAME LIKE ? ORDER BY WELL_NAME";
            String likePattern = "%" + keyword.trim() + "%";
            log.info("搜索井，关键字: {}, SQL: {}", keyword, sql);
            return jdbcTemplate.query(sql, wellRowMapper, likePattern);
        } catch (Exception e) {
            log.error("搜索井失败: {}", e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    /**
     * 更新井状态
     */
    public void updateWellStatus(String wellId, String status) {
        log.info("更新井状态: {} -> {}", wellId, status);
        // 数据库中的井是只读的，这里只更新内存中的状态
        // 实际项目中可能需要单独的表来存储报告生成状态
    }

    /**
     * 获取井列表（带分页和搜索）
     */
    public Map<String, Object> getWellList(String keyword, int page, int pageSize) {
        page = normalizePage(page);
        pageSize = normalizePageSize(pageSize);
        Map<String, Object> result = new HashMap<>();
        List<Well> wells;
        long total;
        
        if (keyword != null && !keyword.trim().isEmpty()) {
            // 搜索模式
            String sql = BASE_QUERY + " AND WELL_NAME LIKE ? ORDER BY WELL_NAME";
            String likePattern = "%" + keyword.trim() + "%";
            sql = "SELECT * FROM (" + sql + ") WHERE ROWNUM <= " + pageSize;
            
            try {
                wells = jdbcTemplate.query(sql, wellRowMapper, likePattern);
                // 搜索时统计总数
                String countSql = "SELECT COUNT(*) FROM comm_base_well_info WHERE BSFLAG = '0' AND LOCKED_IF = '0' AND WELL_NAME LIKE ?";
                total = jdbcTemplate.queryForObject(countSql, Long.class, likePattern);
            } catch (Exception e) {
                log.error("搜索井失败: {}", e.getMessage());
                wells = new ArrayList<>();
                total = 0;
            }
        } else {
            // 普通分页模式
            wells = listWells(page, pageSize);
            total = getTotalCount();
        }
        
        result.put("list", wells);
        result.put("total", total);
        result.put("page", page);
        result.put("pageSize", pageSize);
        return result;
    }
}
