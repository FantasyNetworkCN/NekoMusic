package com.neko.music.handlers;

import com.neko.music.i18n.ApiMessages;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neko.music.Main;
import com.neko.music.service.MusicPlayabilityService;
import com.neko.music.database.DatabaseManager;
import com.neko.music.util.PermissionHelper;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

@WebServlet("/api/artists/search")
public class SearchArtistsHandler extends ApiServlet {
    private static final Logger logger = LoggerFactory.getLogger(SearchArtistsHandler.class);
    private DatabaseManager databaseManager;

    @Override
    public void init() throws ServletException {
        databaseManager = Main.getDatabaseManager();
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        resp.setContentType("application/json;charset=UTF-8");

        logger.info("收到搜索歌手请求");

        try {
            // 读取请求体
            String requestBody = readBody(req);

            JsonObject requestData = Main.getGson().fromJson(requestBody.toString(), JsonObject.class);

            if (requestData == null || !requestData.has("query")) {
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST, "playlist.search_keyword_missing");
                return;
            }

            String query = requestData.get("query").getAsString().trim();

            if (query.isEmpty()) {
                sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST, "playlist.search_keyword_required");
                return;
            }

            // 搜索歌手
            JsonObject artistResult = searchArtists(query, PermissionHelper.canBypassPlayability(req));

            logger.info("搜索歌手结果: query={}", query);

            JsonObject response = new JsonObject();
            response.addProperty("success", true);
            response.addProperty("message", ApiMessages.translate("playlist.search_ok"));

            response.add("artist", artistResult);

            sendSuccessResponse(resp, response);
        } catch (Exception e) {
            logger.error("处理搜索歌手请求时发生错误: {}", e.getMessage(), e);
            sendErrorResponse(resp, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "common.internal_error");
        }
    }

    /**
     * 搜索歌手（单连接完成聚合查询 + 曲目列表，配合 idx_music_artist 降低第二段查询成本）
     */
    private JsonObject searchArtists(String query, boolean playbackExempt) {
        logger.debug("searchArtists: query len={}", query != null ? query.length() : 0);

        JsonObject result = new JsonObject();
        boolean isPinyin = com.neko.music.util.PinyinUtil.isLikelyPinyin(query);

        String foundArtist = null;
        int musicCount = 0;
        List<JsonObject> musicList = new ArrayList<>();

        String musicSql = "SELECT m.id, m.title, m.artist, m.album, m.duration, m.file_format, "
                + "m.language, m.max_quality, "
                + MusicPlayabilityService.playableSelect("m") + " AS playable "
                + "FROM music m WHERE m.artist = ? ORDER BY m.id";

        try (Connection conn = databaseManager.getConnection()) {
            String queryLower = query.toLowerCase();

            if (isPinyin) {
                String aggSql = """
                    SELECT m.artist, COUNT(*) AS music_count FROM music m
                    WHERE (m.artist LIKE ? OR m.artist_pinyin LIKE ? OR m.artist_pinyin_initials LIKE ?
                           OR m.artist_word_initials LIKE ?)
                    GROUP BY m.artist ORDER BY music_count DESC LIMIT 1
                    """;
                try (PreparedStatement stmt = conn.prepareStatement(aggSql)) {
                    String likeQuery = "%" + queryLower + "%";
                    stmt.setString(1, likeQuery);
                    stmt.setString(2, likeQuery);
                    stmt.setString(3, likeQuery);
                    stmt.setString(4, likeQuery);
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (rs.next()) {
                            foundArtist = rs.getString("artist");
                            musicCount = rs.getInt("music_count");
                        }
                    }
                }
            } else {
                List<String> variants = com.neko.music.util.ChineseConverter.getFullSearchVariants(query);
                logger.debug("searchArtists variants: {}", variants);

                StringBuilder sqlBuilder = new StringBuilder();
                sqlBuilder.append("SELECT m.artist, COUNT(*) AS music_count FROM music m WHERE (");
                List<String> conditions = new ArrayList<>();
                for (int i = 0; i < variants.size(); i++) {
                    conditions.add("artist LIKE ?");
                }
                sqlBuilder.append(String.join(" OR ", conditions));
                sqlBuilder.append(") GROUP BY m.artist ORDER BY music_count DESC LIMIT 1");

                try (PreparedStatement stmt = conn.prepareStatement(sqlBuilder.toString())) {
                    int paramIndex = 1;
                    for (String variant : variants) {
                        stmt.setString(paramIndex++, "%" + variant + "%");
                    }
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (rs.next()) {
                            foundArtist = rs.getString("artist");
                            musicCount = rs.getInt("music_count");
                        }
                    }
                }
            }

            if (foundArtist == null) {
                result.addProperty("name", "");
                result.addProperty("musicCount", 0);
                result.add("musicList", new JsonArray());
                return result;
            }

            try (PreparedStatement stmt = conn.prepareStatement(musicSql)) {
                stmt.setString(1, foundArtist);
                try (ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        JsonObject music = new JsonObject();
                        music.addProperty("id", rs.getInt("id"));
                        music.addProperty("title", rs.getString("title"));
                        music.addProperty("artist", rs.getString("artist"));
                        music.addProperty("album", rs.getString("album"));
                        music.addProperty("duration", rs.getInt("duration"));
                        music.addProperty("fileFormat", rs.getString("file_format"));
                        music.addProperty("language", rs.getString("language"));
                        music.addProperty("maxQuality", rs.getString("max_quality"));
                        music.addProperty("playable", playbackExempt || rs.getBoolean("playable"));
                        musicList.add(music);
                    }
                }
            }

            logger.info("搜索歌手成功: query={}, artist={}, tracks={}", query, foundArtist, musicList.size());
        } catch (Exception e) {
            logger.error("搜索歌手失败: {}", e.getMessage(), e);
            result.addProperty("name", "");
            result.addProperty("musicCount", 0);
            result.add("musicList", new JsonArray());
            return result;
        }

        result.addProperty("name", foundArtist);
        result.addProperty("musicCount", musicCount);

        JsonArray musicArray = new JsonArray();
        for (JsonObject music : musicList) {
            musicArray.add(music);
        }
        result.add("musicList", musicArray);

        return result;
    }
    
    /**
     * 发送成功响应
     */

    /**
     * 发送错误响应
     */
}
