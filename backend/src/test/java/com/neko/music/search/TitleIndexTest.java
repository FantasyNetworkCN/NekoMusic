package com.neko.music.search;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TitleIndexTest {
    @Test
    void bandedOsaMatchesFullMatrixAcrossCodePointsAndThresholds() {
        var words = new ArrayList<String>();
        enumerate(words, "", 4);
        for (String a : words) {
            for (String b : words) {
                int[] left = a.codePoints().toArray(), right = b.codePoints().toArray();
                int expected = fullOsa(left, right);
                for (int limit = 0; limit <= 3; limit++) {
                    int actual = TitleIndex.distance(left, right, limit);
                    assertEquals(Math.min(expected, limit + 1), actual,
                            a + " → " + b + ", limit=" + limit);
                }
            }
        }
        // OSA 不允许对同一段字符重复编辑，与无限制 Damerau-Levenshtein 在此例不同。
        assertEquals(3, TitleIndex.distance("CA".codePoints().toArray(), "ABC".codePoints().toArray(), 3));
    }

    private static void enumerate(List<String> words, String prefix, int remaining) {
        words.add(prefix);
        if (remaining == 0) return;
        for (String letter : List.of("a", "小", "🌙")) {
            enumerate(words, prefix + letter, remaining - 1);
        }
    }

    /** 朴素全矩阵作为参考，不使用带宽剪枝、滚动行或距离上限。 */
    private static int fullOsa(int[] a, int[] b) {
        int[][] d = new int[a.length + 1][b.length + 1];
        for (int i = 0; i <= a.length; i++) d[i][0] = i;
        for (int j = 0; j <= b.length; j++) d[0][j] = j;
        for (int i = 1; i <= a.length; i++) {
            for (int j = 1; j <= b.length; j++) {
                int replace = d[i - 1][j - 1] + (a[i - 1] == b[j - 1] ? 0 : 1);
                d[i][j] = Math.min(replace, 1 + Math.min(d[i - 1][j], d[i][j - 1]));
                if (i >= 2 && j >= 2 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    d[i][j] = Math.min(d[i][j], 1 + d[i - 2][j - 2]);
                }
            }
        }
        return d[a.length][b.length];
    }

    @Test
    void clockAliasesRespectHourAndMinuteBounds() {
        assertEquals("5:20", TitleIndex.alias("五冒号二十"));
        assertEquals("2:03", TitleIndex.alias("两冒号〇三"));
        assertEquals("23:59", TitleIndex.alias("二十三冒号五十九"));
        assertEquals("5:20", TitleIndex.alias("520"));
        assertEquals("23:59", TitleIndex.alias("2359"));
        for (String invalid : List.of("24", "560", "2400", "12345", "二十四冒号零", "五冒号六十", "五冒号十十")) {
            assertNull(TitleIndex.alias(invalid), invalid);
        }
    }

    @Test
    void rawNumericTitleBeatsAliasAndDoesNotResolveAnUnrelatedMusicId() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            TitleIndex.create(db, true);
            TitleIndex.put(db, 520, 3, "5:20", true);
            TitleIndex.put(db, 3, 520, "Other track", true);
            TitleIndex.put(db, 9, 5, "520", true);
            TitleIndex.put(db, 8, 8, "5:20AM", true);
            TitleIndex.put(db, 7, 7, "5:200", true);
            TitleIndex.put(db, 6, 6, "15:20", true);
            assertEquals(List.of(5, 3), ids(db, "520"));
            assertEquals(List.of(3), ids(db, "五冒号二十"));
            assertEquals(List.of(3, 8), ids(db, "５：２０"));
            assertEquals(List.of(3, 8), ids(db, "5:20"));
        }
    }

    @Test
    void distinctIdsSurviveNormalizationInRawThenStableIdOrder() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            TitleIndex.create(db, true);
            TitleIndex.put(db, 1, 90, "Café", true);
            TitleIndex.put(db, 2, 12, "Café", true);
            TitleIndex.put(db, 3, 4, "Ｃａｆｅ\u0301", true);
            assertEquals(List.of(12, 90, 4), ids(db, "Café"));
            assertEquals("Ｃａｆｅ\u0301", TitleIndex.lookup(db, "Café").getLast().title());
            assertEquals(List.of(4, 12, 90), ids(db, "Cafe\u0301"));
            assertTrue(db.getAutoCommit());
        }
    }

    @Test
    void limitCountsCodePointsBeforeAndAfterNormalization() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            TitleIndex.create(db, true);
            String max = "🌙".repeat(TitleIndex.MAX_QUERY);
            String expanded = "ﬃ".repeat(43);
            TitleIndex.put(db, 1, 31, max, true);
            TitleIndex.put(db, 2, 32, max + "a", true);
            TitleIndex.put(db, 3, 33, expanded, true);
            assertEquals(List.of(31), ids(db, max));
            assertTrue(ids(db, max + "a").isEmpty());
            assertTrue(ids(db, expanded).isEmpty());
            assertTrue(ids(db, "\u3000 \t").isEmpty());
            assertTrue(ids(db, null).isEmpty());
        }
    }

    @Test
    void prefixUpperBoundHandlesSurrogateGapAndFinalCodePoint() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            TitleIndex.create(db, true);
            String last = Character.toString(Character.MAX_CODE_POINT);
            TitleIndex.put(db, 1, 41, "\ud7ff song", true);
            TitleIndex.put(db, 2, 42, "\ue000 song", true);
            TitleIndex.put(db, 3, 43, last + " moon", true);
            TitleIndex.put(db, 4, 44, "x" + last + " moon", true);
            var rows = new LinkedHashMap<Integer, TitleIndex.Row>();
            TitleIndex.prefix(db, rows, "\ud7ff");
            assertEquals(List.of(41), List.copyOf(rows.keySet()));
            rows.clear();
            TitleIndex.prefix(db, rows, last);
            assertEquals(List.of(43), List.copyOf(rows.keySet()));
            rows.clear();
            TitleIndex.prefix(db, rows, "x" + last);
            assertEquals(List.of(44), List.copyOf(rows.keySet()));
        }
    }

    @Test
    void replacingAndDeletingLongDocIdsRemovesOldPostings() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            TitleIndex.create(db, true);
            long doc = 3_000_000_000L;
            TitleIndex.put(db, doc, 27, "星🌙光", true);
            for (String token : List.of("🌙", "星🌙", "星🌙光")) {
                assertEquals(List.of(doc), postingDocs(db, token));
            }
            TitleIndex.put(db, doc, 27, "小苹果", true);
            assertTrue(postingDocs(db, "🌙").isEmpty());
            assertEquals(List.of(doc), postingDocs(db, "苹果"));
            assertEquals(List.of(27), ids(db, "小苹果"));
            TitleIndex.delete(db, doc);
            assertTrue(postingDocs(db, "苹果").isEmpty());
            assertTrue(ids(db, "小苹果").isEmpty());
        }
    }

    private static List<Long> postingDocs(Connection db, String text) throws SQLException {
        int[] points = text.codePoints().toArray();
        try (var st = db.prepareStatement("SELECT rowid FROM title_postings WHERE title_postings MATCH ?")) {
            st.setString(1, TitleIndex.gram(points, 0, points.length));
            try (var rs = st.executeQuery()) {
                var docs = new ArrayList<Long>();
                while (rs.next()) docs.add(rs.getLong(1));
                return docs;
            }
        }
    }

    @Test
    void failedLookupRestoresSessionForReuse() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            assertThrows(SQLException.class, () -> TitleIndex.lookup(db, "Rage"));
            assertTrue(db.getAutoCommit());
            TitleIndex.create(db, true);
            TitleIndex.put(db, 1, 72, "Rage Your Dream", true);
            assertEquals(List.of(72), ids(db, "RYD"));
            assertEquals(List.of(72), ids(db, "Rage\u3000YOUR   dream"));
        }
    }

    private static List<Integer> ids(Connection db, String query) throws SQLException {
        return TitleIndex.lookup(db, query).stream().map(TitleIndex.Hit::id).toList();
    }

    @Test
    void oneMissingWordKeepsOrderAndExactPriority() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            TitleIndex.create(db, true);
            TitleIndex.put(db, 1, 1, "Rage Your Dream", true);
            TitleIndex.put(db, 2, 2, "Dream Your Rage", true);
            TitleIndex.put(db, 3, 3, "Rage Your Dreams", true);
            assertEquals(List.of(1), ids(db, "Rager Dream"));
            assertTrue(TitleIndex.omittedWord("keep moving", "keep on moving"));
            assertFalse(TitleIndex.omittedWord("1234 5678", "1234 and 5678"));
            assertFalse(TitleIndex.omittedWord("keep moving", "keep on slowly moving"));
            TitleIndex.put(db, 4, 4, "Rager Dream", true);
            assertEquals(4, ids(db, "Rager Dream").getFirst());
        }
    }
}
