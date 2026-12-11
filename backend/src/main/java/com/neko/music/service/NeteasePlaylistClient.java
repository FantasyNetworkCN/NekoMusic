package com.neko.music.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.neko.music.util.HttpTransport;
import com.neko.music.util.OutboundUrlGuard;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 网易云公开歌单、歌曲元数据与歌词读取。
 *
 * <p>只使用公开明文 API，不携带账号 Cookie，也不包含取链、下载、扫码登录或任何加密实现。</p>
 */
public class NeteasePlaylistClient {

    private static final String MUSIC_BASE = "https://music.163.com";
    private static final Set<String> ALLOWED_HOSTS = Set.of("163.com", "126.net", "netease.com");
    private static final String USER_AGENT = "NekoMusic-Web/1.0";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpTransport.create(TIMEOUT);

    public NeteasePlaylistClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public JsonNode searchRaw(String keywords, int type, int limit, int offset) throws IOException {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("s", keywords == null ? "" : keywords);
        data.put("type", Integer.toString(type <= 0 ? 1 : type));
        data.put("limit", Integer.toString(Math.max(1, Math.min(100, limit))));
        data.put("offset", Integer.toString(Math.max(0, offset)));
        return postForm("/api/search/get", data);
    }

    public JsonNode fetchSongDetailRaw(List<Long> songIds) throws IOException {
        if (songIds == null || songIds.isEmpty()) {
            return objectMapper.createObjectNode().put("code", 400).put("msg", "ids 不能为空");
        }
        StringBuilder ids = new StringBuilder("[");
        for (int i = 0; i < songIds.size(); i++) {
            if (i > 0) {
                ids.append(',');
            }
            ids.append("{\"id\":").append(songIds.get(i)).append('}');
        }
        ids.append(']');
        return postForm("/api/v3/song/detail", Map.of("c", ids.toString()));
    }

    public JsonNode fetchPlaylistDetail(long playlistId) throws IOException {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("id", Long.toString(playlistId));
        data.put("n", "100000");
        data.put("s", "8");
        return postForm("/api/v6/playlist/detail", data);
    }

    public JsonNode fetchPlaylistTrackAll(long playlistId, int limit, int offset) throws IOException {
        JsonNode playlistRoot = fetchPlaylistDetail(playlistId);
        if (playlistRoot.path("code").asInt(0) != 200) {
            return playlistRoot;
        }
        JsonNode trackIds = playlistRoot.path("playlist").path("trackIds");
        if (!trackIds.isArray()) {
            return objectMapper.createObjectNode().put("code", 404).put("msg", "playlist.not_found");
        }
        int start = Math.max(0, offset);
        int end = Math.min(trackIds.size(), start + (limit <= 0 ? 5000 : Math.min(limit, 5000)));
        ArrayNode songs = objectMapper.createArrayNode();
        ArrayNode privileges = objectMapper.createArrayNode();
        for (int cursor = start; cursor < end; cursor += 1000) {
            int batchEnd = Math.min(end, cursor + 1000);
            List<Long> ids = new ArrayList<>(batchEnd - cursor);
            for (int i = cursor; i < batchEnd; i++) {
                long id = trackIds.get(i).path("id").asLong(0);
                if (id > 0) {
                    ids.add(id);
                }
            }
            if (ids.isEmpty()) {
                continue;
            }
            JsonNode details = fetchSongDetailRaw(ids);
            if (details.path("songs").isArray()) {
                details.path("songs").forEach(songs::add);
            }
            if (details.path("privileges").isArray()) {
                details.path("privileges").forEach(privileges::add);
            }
        }
        ObjectNode result = objectMapper.createObjectNode();
        result.set("songs", songs);
        result.set("privileges", privileges);
        result.put("code", 200);
        return result;
    }

    public JsonNode fetchLyricRaw(long songId) throws IOException {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("id", Long.toString(songId));
        data.put("lv", "-1");
        data.put("kv", "-1");
        data.put("tv", "-1");
        data.put("rv", "-1");
        return postForm("/api/song/lyric", data);
    }

    private JsonNode postForm(String path, Map<String, String> data) throws IOException {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> entry : data.entrySet()) {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        URI uri = URI.create(MUSIC_BASE + path);
        OutboundUrlGuard.requireAllowedHttpUrl(uri.toString(), ALLOWED_HOSTS);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Referer", "https://music.163.com/")
                .header("User-Agent", USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpTransport.requireAllowedTarget(request, ALLOWED_HOSTS);
        HttpResponse<String> response = HttpTransport.sendString(httpClient, request, "请求网易云接口被中断");
        if (!HttpTransport.isSuccess(response.statusCode())) {
            throw new IOException("网易云接口 HTTP " + response.statusCode());
        }
        return objectMapper.readTree(response.body());
    }
}
