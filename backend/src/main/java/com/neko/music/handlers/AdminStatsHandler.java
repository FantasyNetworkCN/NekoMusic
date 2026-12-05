package com.neko.music.handlers;

import com.neko.music.Main;
import com.neko.music.util.DbTimeUtil;
import com.neko.music.util.HttpResourceCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class AdminStatsHandler extends ApiServlet {
    private static final Logger logger = LoggerFactory.getLogger(AdminStatsHandler.class);

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        // 动态统计接口显式声明不缓存（CacheControlFilter 也兜底，这里保持契约显式）
        response.setHeader("Cache-Control", HttpResourceCache.CACHE_CONTROL_NO_STORE);
        response.setContentType("application/json;charset=UTF-8");

        // 处理预检请求
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            response.setStatus(HttpServletResponse.SC_OK);
            return;
        }

        // 检查是否有统计查看权限
        if (!com.neko.music.util.PermissionHelper.checkAdmin(request, response)) {
            logger.warn("权限不足，无统计查看权限");
            return;
        }

        try {
            Map<String, Object> stats = getPlatformStats();
            
            Map<String, Object> successResponse = new HashMap<>();
            successResponse.put("success", true);
            successResponse.put("data", stats);
            
            response.setStatus(HttpServletResponse.SC_OK);
            PrintWriter out = response.getWriter();
            out.print(Main.getObjectMapper().writeValueAsString(successResponse));
            out.flush();
        } catch (Exception e) {
            logger.error("获取统计信息错误", e);
            sendErrorResponse(response, 500, "common.internal_error");
        }
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        // 也可以通过POST请求获取统计信息（需要管理员登录验证）
        doGet(request, response);
    }



    private Map<String, Object> getPlatformStats() throws Exception {
        Map<String, Object> stats = new HashMap<>();

        try (Connection conn = Main.getDatabaseManager().getConnection()) {
            // 获取总音乐数
            String musicQuery = "SELECT COUNT(*) FROM music"; // 正确的音乐表
            try (PreparedStatement stmt = conn.prepareStatement(musicQuery);
                 ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    stats.put("totalMusic", rs.getInt(1));
                } else {
                    stats.put("totalMusic", 0);
                }
            }

            // 获取总用户数
            String userQuery = "SELECT COUNT(*) FROM users"; // 正确的用户表
            try (PreparedStatement stmt = conn.prepareStatement(userQuery);
                 ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    stats.put("totalUsers", rs.getInt(1));
                } else {
                    stats.put("totalUsers", 0);
                }
            }

            // 获取最近30天的用户注册趋势数据（与日活曲线共用同一时间轴）
            String userTrendQuery = "SELECT DATE(created_at) as date, COUNT(*) as count FROM users WHERE DATE(created_at) >= DATE_SUB(CURDATE(), INTERVAL 29 DAY) GROUP BY DATE(created_at) ORDER BY DATE(created_at)";
            try (PreparedStatement stmt = conn.prepareStatement(userTrendQuery);
                 ResultSet rs = stmt.executeQuery()) {
                // 创建一个包含最近7天数据的列表
                Map<String, Integer> userTrendMap = new HashMap<>();
                while (rs.next()) {
                    userTrendMap.put(rs.getString("date"), rs.getInt("count"));
                }
                stats.put("userTrendData", userTrendMap);
            }

            // 获取最近7天的音乐添加趋势数据
            String musicTrendQuery = "SELECT DATE(created_at) as date, COUNT(*) as count FROM music WHERE DATE(created_at) >= DATE_SUB(CURDATE(), INTERVAL 7 DAY) GROUP BY DATE(created_at) ORDER BY DATE(created_at)";
            try (PreparedStatement stmt = conn.prepareStatement(musicTrendQuery);
                 ResultSet rs = stmt.executeQuery()) {
                Map<String, Integer> musicTrendMap = new HashMap<>();
                while (rs.next()) {
                    musicTrendMap.put(rs.getString("date"), rs.getInt("count"));
                }
                stats.put("musicTrendData", musicTrendMap);
            }

            // 日活单独捕获：表查询失败时保留上面的业务总量，不让整页统计归零。
            try {
                appendActivityStats(conn, stats);
            } catch (SQLException e) {
                logger.warn("查询日活统计失败: {}", e.getMessage());
                appendEmptyActivityStats(stats);
            }
        } catch (Exception e) {
            logger.error("查询统计数据时出错", e);
            // 出错时返回默认值
            stats.put("totalMusic", 0);
            stats.put("totalUsers", 0);
            stats.put("userTrendData", new HashMap<>());
            stats.put("musicTrendData", new HashMap<>());
            appendEmptyActivityStats(stats);
        }

        return stats;
    }

    /**
     * 日活/周活/月活与最近 30 天趋势。
     *
     * <p>口径：自然日按 Asia/Shanghai 切分；只要当天有一次携带有效用户令牌的请求，
     * 该用户就计入当天 DAU。`user_activity_daily` 的主键保证同一用户同一天只有一行。</p>
     */
    private static void appendActivityStats(Connection conn, Map<String, Object> stats) throws SQLException {
        LocalDate today = LocalDate.now(DbTimeUtil.SHANGHAI);
        LocalDate yesterday = today.minusDays(1);

        long todayDau = countForDay(conn, today);
        long yesterdayDau = countForDay(conn, yesterday);
        long wau = countDistinctUsers(conn, today.minusDays(6), today);
        long mau = countDistinctUsers(conn, today.minusDays(29), today);

        stats.put("todayDau", todayDau);
        stats.put("yesterdayDau", yesterdayDau);
        stats.put("wau", wau);
        stats.put("mau", mau);
        stats.put("stickiness", mau > 0 ? round4((double) todayDau / mau) : 0.0);

        Map<String, Long> counts = new LinkedHashMap<>();
        String sql = "SELECT activity_date AS d, COUNT(*) AS c FROM user_activity_daily "
                + "WHERE activity_date >= ? AND activity_date <= ? "
                + "GROUP BY activity_date ORDER BY activity_date";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setDate(1, Date.valueOf(today.minusDays(29)));
            stmt.setDate(2, Date.valueOf(today));
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    counts.put(rs.getDate("d").toLocalDate().toString(), rs.getLong("c"));
                }
            }
        }

        List<Map<String, Object>> trend = new ArrayList<>(30);
        for (int i = 29; i >= 0; i--) {
            String date = today.minusDays(i).toString();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", date);
            row.put("count", counts.getOrDefault(date, 0L));
            trend.add(row);
        }
        stats.put("dauTrend", trend);
    }

    private static void appendEmptyActivityStats(Map<String, Object> stats) {
        LocalDate today = LocalDate.now(DbTimeUtil.SHANGHAI);
        stats.put("todayDau", 0L);
        stats.put("yesterdayDau", 0L);
        stats.put("wau", 0L);
        stats.put("mau", 0L);
        stats.put("stickiness", 0.0);

        List<Map<String, Object>> trend = new ArrayList<>(30);
        for (int i = 29; i >= 0; i--) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", today.minusDays(i).toString());
            row.put("count", 0L);
            trend.add(row);
        }
        stats.put("dauTrend", trend);
    }

    private static long countForDay(Connection conn, LocalDate day) throws SQLException {
        String sql = "SELECT COUNT(*) FROM user_activity_daily WHERE activity_date = ?";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setDate(1, Date.valueOf(day));
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static long countDistinctUsers(Connection conn, LocalDate from, LocalDate to) throws SQLException {
        String sql = "SELECT COUNT(DISTINCT user_id) FROM user_activity_daily "
                + "WHERE activity_date >= ? AND activity_date <= ?";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setDate(1, Date.valueOf(from));
            stmt.setDate(2, Date.valueOf(to));
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

}
