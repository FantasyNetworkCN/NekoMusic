package com.neko.music.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.neko.music.util.HttpTransport;
import com.neko.music.util.OutboundUrlGuard;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * QQ 音乐公开歌单读取。只包含歌单元数据解析，不包含登录、签名、取链、歌词解密或下载。
 */
public class QQMusicPlaylistClient {

    private static final String UPSTREAM = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final Set<String> ALLOWED_HOSTS = Set.of("qq.com", "gtimg.cn");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    private static final String MODULE = "music.srfDissInfo.DissInfo";
    private static final String METHOD = "CgiGetDiss";

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpTransport.create(REQUEST_TIMEOUT);

    public QQMusicPlaylistClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record QqTrack(String mid, String title, String artist) {
    }

    public record QqPlaylist(String disstid, String name, List<QqTrack> tracks) {
    }

    public static class UpstreamException extends IOException {
        private final int statusCode;

        public UpstreamException(int statusCode) {
            super("QQ 音乐接口 HTTP " + statusCode);
            this.statusCode = statusCode;
        }

        public int getStatusCode() {
            return statusCode;
        }
    }

    public JsonNode fetchPlaylistDetailRaw(String disstid) throws IOException {
        long numericDisstid;
        try {
            numericDisstid = Long.parseLong(disstid);
        } catch (NumberFormatException e) {
            throw new IOException("QQ 歌单 ID 无效");
        }
        if (numericDisstid <= 0) {
            throw new IOException("QQ 歌单 ID 无效");
        }

        ObjectNode param = objectMapper.createObjectNode();
        param.put("disstid", numericDisstid);
        param.put("dirid", 0);
        param.put("tag", 1);
        param.put("song_begin", 0);
        param.put("song_num", 0);
        param.put("userinfo", 1);

        ObjectNode requestNode = objectMapper.createObjectNode();
        requestNode.put("module", MODULE);
        requestNode.put("method", METHOD);
        requestNode.set("param", param);

        ObjectNode comm = objectMapper.createObjectNode();
        comm.put("ct", 6);
        comm.put("cv", "80600");
        comm.put("mn", 0);
        comm.put("format", "json");
        comm.put("inCharset", "utf-8");
        comm.put("outCharset", "utf-8");
        comm.put("notice", 0);
        comm.put("platform", "yqq.json");
        comm.put("needNewCode", 0);

        ObjectNode body = objectMapper.createObjectNode();
        body.set("comm", comm);
        body.set("req_0", requestNode);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(UPSTREAM))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", "https://y.qq.com/")
                .header("User-Agent", "NekoMusic-Web/1.0")
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        OutboundUrlGuard.requireAllowedHttpUrl(request.uri().toString(), ALLOWED_HOSTS);
        HttpTransport.requireAllowedTarget(request, ALLOWED_HOSTS);
        HttpResponse<String> response = HttpTransport.sendString(httpClient, request, "请求 QQ 音乐接口被中断");
        if (!HttpTransport.isSuccess(response.statusCode())) {
            throw new UpstreamException(response.statusCode());
        }
        JsonNode json = objectMapper.readTree(response.body());
        if (json == null || json.isMissingNode()) {
            throw new IOException("QQ 音乐接口返回为空");
        }
        return toLegacyPlaylistNode(json);
    }

    public QqPlaylist fetchPlaylist(String disstid) throws IOException {
        JsonNode root = fetchPlaylistDetailRaw(disstid);
        JsonNode cdlist = root.path("cdlist");
        JsonNode first = cdlist.isArray() && !cdlist.isEmpty() ? cdlist.get(0) : null;
        String name = first == null ? "" : first.path("dissname").asText("");
        List<QqTrack> tracks = new ArrayList<>();
        if (first != null) {
            for (JsonNode song : first.path("songlist")) {
                String mid = song.path("mid").asText(song.path("songmid").asText(""));
                String title = song.path("name").asText(song.path("songname").asText("")).trim();
                String artist = joinSingers(song.path("singer"));
                if (!title.isEmpty()) {
                    tracks.add(new QqTrack(mid, title, artist));
                }
            }
        }
        return new QqPlaylist(disstid, name, tracks);
    }

    private ObjectNode toLegacyPlaylistNode(JsonNode root) {
        JsonNode data = root.path("req_0").path("data");
        ObjectNode response = objectMapper.createObjectNode();
        int code = data.path("code").asInt(0);
        int subcode = data.path("subcode").asInt(0);
        String msg = data.path("msg").asText("");
        response.put("code", code);
        response.put("subcode", subcode);
        if (!msg.isEmpty()) {
            response.put("msg", msg);
        }
        if (code != 0) {
            return response;
        }

        JsonNode dirinfo = data.path("dirinfo");
        ObjectNode cd = objectMapper.createObjectNode();
        cd.put("disstid", dirinfo.path("id").asLong(0));
        cd.put("dissid", dirinfo.path("id").asLong(0));
        cd.put("dirid", dirinfo.path("dirid").asInt(0));
        cd.put("dissname", dirinfo.path("title").asText(""));
        cd.put("desc", dirinfo.path("desc").asText(""));
        cd.put("logo", dirinfo.path("picurl").asText(""));
        cd.put("songnum", data.path("total_song_num").asInt(0));

        ArrayNode songlist = cd.putArray("songlist");
        for (JsonNode song : data.path("songlist")) {
            ObjectNode entry = songlist.addObject();
            entry.put("mid", song.path("mid").asText(song.path("songmid").asText("")));
            entry.put("name", song.path("name").asText(song.path("title").asText("")).trim());
            ArrayNode singers = entry.putArray("singer");
            for (JsonNode singer : song.path("singer")) {
                singers.addObject().put("name", singer.path("name").asText("").trim());
            }
        }
        response.putArray("cdlist").add(cd);
        return response;
    }

    private static String joinSingers(JsonNode singers) {
        if (!singers.isArray()) {
            return "";
        }
        List<String> names = new ArrayList<>();
        for (JsonNode singer : singers) {
            String name = singer.path("name").asText("").trim();
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return String.join(" / ", names);
    }
}
