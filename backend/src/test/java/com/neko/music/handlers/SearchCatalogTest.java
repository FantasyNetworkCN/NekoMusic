package com.neko.music.handlers;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class SearchCatalogTest {
    private Connection library() throws Exception {
        var db = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (var st = db.createStatement()) {
            st.execute("CREATE TABLE music(id INTEGER PRIMARY KEY, title, artist, album, duration, upload_user_id,"
                    + "created_at, max_quality, title_pinyin, title_pinyin_initials, title_word_initials,"
                    + "artist_pinyin, artist_pinyin_initials, artist_word_initials, album_pinyin)");
            st.execute("CREATE TABLE music_playability(music_id, playable)");
            st.execute("INSERT INTO music_playability VALUES(51,0)");
            for (int i = 1; i <= 151; i++) {
                String who = i == 1 ? "周" : i < 75 ? "周甲" : "周乙";
                st.execute("INSERT INTO music(id,title,artist,album) VALUES(" + i + ",'星光" + i
                        + "','" + who + "','星空')");
            }
        }
        return db;
    }

    @Test void groupsAreNotTrackCounts() throws Exception {
        try (var db = library()) {
            var artists = SearchCatalog.groups(db, "周", false, 0);
            assertEquals(3, artists.results().size());
            assertEquals(new SearchCatalog.Group("周", "", 1), artists.results().getFirst());
            assertEquals(3, SearchCatalog.groups(db, "星空", true, 0).results().size());
            assertTrue(SearchCatalog.groups(db, "%", true, 0).results().isEmpty());
            assertEquals(23, MusicSearchHandler.tracksAfter(db, "星空", "albumTracks",
                    "周甲", 51, null, false).results().size());
            assertEquals(1, MusicSearchHandler.tracksAfter(db, "周", "artistTracks",
                    null, 0, null, false).results().size());
        }
    }

    @Test void cursorExcludesSeedAndStopsAtExactlyFifty() throws Exception {
        try (var db = library()) {
            var seed = java.util.stream.IntStream.rangeClosed(1, 50).boxed().toList();
            var a = MusicSearchHandler.tracksAfter(db, "星光", "more", null, 0, seed, false);
            assertEquals(100, a.next());
            assertEquals(50, a.results().size());
            var json = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(a.results()).get(0);
            assertEquals(51, json.get("id").asInt());
            assertFalse(json.get("playable").asBoolean());
            var b = MusicSearchHandler.tracksAfter(db, "星光", "more", null, a.next(), seed, false);
            assertEquals(150, b.next());
            var last = MusicSearchHandler.tracksAfter(db, "星光", "more", null, b.next(), seed, false);
            assertNull(last.next());
            assertEquals(1, last.results().size());
            assertNull(MusicSearchHandler.tracksAfter(db, "星光", "more", null, 101, seed, false).next());
            assertThrows(IllegalArgumentException.class, () ->
                    SearchCatalog.trackFilter("a", "more", null, -1, seed, new ArrayList<>()));
        }
    }

    @Test void onlyVerifiedSnippets() {
        assertEquals("Hello World", SearchExcerpt.snippet("hello world", "Hello\n World"));
        assertNull(SearchExcerpt.snippet("没有匹配", "其他歌词"));
        assertTrue(SearchExcerpt.snippet("小苹果", "歌".repeat(60) + "小苹果" + "声".repeat(50))
                .matches("…歌{12}小苹果声{12}…"));
        assertEquals("A+B", SearchExcerpt.snippet("a+b", "A+B"));
    }

    @Test void supplementEvenWithExactResultsButNotIdsOrFullPages() {
        assertTrue(MusicSearchHandler.shouldSupplement("晴天", 1));
        assertFalse(MusicSearchHandler.shouldSupplement("520", 1));
        assertFalse(MusicSearchHandler.shouldSupplement("5:20", 1));
        assertFalse(MusicSearchHandler.shouldSupplement("晴天", 50));
    }
}
