package com.neko.music.handlers;

import com.neko.music.database.DatabaseManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UserFavoriteHandlerTest {

    @TempDir
    Path tempDir;

    @Test
    void bannedMusicCanBeFavoritedAndRepeatedAddIsIdempotent() throws Exception {
        String url = "jdbc:sqlite:" + tempDir.resolve("favorites.db");
        createSchema(url);
        try (Connection conn = DriverManager.getConnection(url);
             Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO music (id) VALUES (39713)");
            stmt.execute("INSERT INTO music_playability (music_id, playable) VALUES (39713, FALSE)");
        }

        UserFavoriteHandler handler = new UserFavoriteHandler(new SqliteDatabaseManager(url));

        assertTrue(handler.addFavorite(1, 39713));
        assertTrue(handler.addFavorite(1, 39713));
        try (Connection conn = DriverManager.getConnection(url);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT COUNT(*) FROM user_favorites WHERE user_id = 1 AND music_id = 39713")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }
    }

    private static void createSchema(String url) throws SQLException {
        try (Connection conn = DriverManager.getConnection(url);
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE music (id INTEGER PRIMARY KEY)");
            stmt.execute("CREATE TABLE music_playability ("
                    + "music_id INTEGER PRIMARY KEY, playable BOOLEAN NOT NULL)");
            stmt.execute("CREATE TABLE user_favorites ("
                    + "user_id INTEGER NOT NULL, music_id INTEGER NOT NULL,"
                    + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                    + "UNIQUE (user_id, music_id))");
        }
    }

    /**
     * 生产库是 MySQL；测试用 SQLite，仅把 MySQL 的 INSERT IGNORE 映射成等价语法，
     * 其余 SQL 原样执行，以覆盖真实收藏写入路径。
     */
    private static Connection mysqlCompatibleConnection(String url) throws SQLException {
        Connection delegate = DriverManager.getConnection(url);
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())
                            && args != null && args.length > 0 && args[0] instanceof String sql) {
                        Object[] rewritten = args.clone();
                        rewritten[0] = sql.replace("INSERT IGNORE INTO", "INSERT OR IGNORE INTO");
                        return invoke(delegate, method, rewritten);
                    }
                    return invoke(delegate, method, args);
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static final class SqliteDatabaseManager extends DatabaseManager {
        private final String url;

        private SqliteDatabaseManager(String url) {
            super(null);
            this.url = url;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return mysqlCompatibleConnection(url);
        }
    }
}
