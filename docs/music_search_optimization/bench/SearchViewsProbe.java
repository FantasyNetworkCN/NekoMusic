import com.fasterxml.jackson.databind.JsonNode;
import com.neko.music.Main;
import com.neko.music.handlers.MusicSearchHandler;

import java.nio.file.Files;
import java.util.Map;

/** 独立进程，模拟匿名客户端，不需要线上曲库。 */
public final class SearchViewsProbe extends MusicSearchHandler {
    private JsonNode post(int expected, Object payload) throws Exception {
        var capture = new ServletProbe.Capture();
        doPost(ServletProbe.request(Main.getObjectMapper().writeValueAsBytes(payload)), capture.response());
        capture.writer.flush();
        JsonNode result = Main.getObjectMapper().readTree(capture.body.toByteArray());
        if (capture.http != expected) throw new AssertionError(payload + " / " + capture.http + " " + result);
        return result;
    }

    private JsonNode query(String q, String view) throws Exception {
        var result = post(200, Map.of("query", q, "view", view));
        check(result.path("success").asBoolean() && result.path("results").isArray(), q);
        return result.path("results");
    }

    private static void check(boolean valid, String description) {
        if (!valid) throw new AssertionError(description);
        System.out.println("PASS " + description);
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("run.dir", Files.createTempDirectory("search-views-").toString());
        Fixture.main(new String[]{"1200"});
        try (var service = Fixture.wire(true)) {
            var app = new SearchViewsProbe();
            var legacy = app.post(200, Map.of("query", "Rage Your Dream")).path("results").path(0);
            check(legacy.path("id").asInt() == 2 && !legacy.has("matchKind"), "旧客户端字段");
            // 固定样本还有只差一个字符的 Rage Dream，必须保留它的排序优势。
            var hits = app.query("Rager Dream", "tracks");
            check("Rage Dream".equals(hits.path(0).path("title").asText()), "更近的拼写优先");
            var typo = hits.path(1);
            check(typo.path("id").asInt() == 2 && "fuzzy".equals(typo.path("matchKind").asText()), "漏词结果紧随其后");
            var initials = app.query("RYD", "suggest").path(0);
            check(initials.path("id").asInt() == 2 && "initials".equals(initials.path("matchKind").asText()), "缩写");
            var digits = app.query("520", "tracks");
            check(digits.path(0).path("id").asInt() == 5 && digits.path(1).path("id").asInt() == 520, "数字歌名与编号");
            check(app.query("5:20", "tracks").path(0).path("id").asInt() == 3, "时间歌名");
            var lyrics = app.query("海边还留着昨天的约定", "tracks");
            check(lyrics.findValuesAsText("excerpt").contains("海边还留着昨天的约定"), "正文片段");
            var artist = app.query("a", "artists");
            check(artist.size() > 1, "多个艺人");
            check(!app.query(artist.get(0).get("name").asText(), "artistTracks").isEmpty(), "艺人作品");
            var album = app.query("Record 1", "albums").get(0);
            var tracks = app.post(200, Map.of("query", album.get("name").asText(), "artist",
                    album.get("artist").asText(), "view", "albumTracks"));
            check(!tracks.path("results").isEmpty(), "专辑曲目");
            check(!app.query("Record", "more").isEmpty(), "续查");
            app.post(400, Map.of("query", "Record", "view", "more", "cursor", -1));
            app.post(400, Map.of("query", "Record", "view", "invalid"));
            System.out.println("PASS 参数校验");
        }
    }
}
