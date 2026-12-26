package com.neko.music.handlers;

import com.neko.music.util.ChineseConverter;
import com.neko.music.util.PinyinUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Web 分类和续页。列名来自固定选择，查询值一律绑定。 */
final class SearchCatalog {
    static final int PAGE = 50;
    record Group(String name, String artist, int musicCount) {}
    record Page(boolean success, List<?> results, Integer next) {}

    private SearchCatalog() {}

    static String literal(String text) {
        return "%" + text.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private static String matches(String query, List<String> fields, List<String> spellings, List<Object> args) {
        var conditions = new ArrayList<String>();
        for (String variant : ChineseConverter.getFullSearchVariants(query)) {
            for (String field : fields) {
                conditions.add(field + " LIKE ? ESCAPE '!'");
                args.add(literal(variant));
            }
        }
        if (PinyinUtil.isLikelyPinyin(query)) {
            for (String field : spellings) {
                conditions.add(field + " LIKE ? ESCAPE '!'");
                args.add(literal(query.toLowerCase(java.util.Locale.ROOT)));
            }
        }
        return conditions.isEmpty() ? "1=0" : "(" + String.join(" OR ", conditions) + ")";
    }

    static PreparedStatement prepare(Connection conn, String sql, List<Object> args) throws SQLException {
        PreparedStatement stmt = conn.prepareStatement(sql);
        try {
            stmt.setQueryTimeout(3);
            for (int i = 0; i < args.size(); i++) stmt.setObject(i + 1, args.get(i));
            return stmt;
        } catch (SQLException e) {
            stmt.close();
            throw e;
        }
    }

    static Page groups(Connection conn, String query, boolean albums, int offset) throws SQLException {
        if (offset < 0 || offset > 100000) throw new IllegalArgumentException();
        String field = albums ? "album" : "artist";
        var args = new ArrayList<Object>();
        String where = matches(query, List.of(field), albums ? List.of("album_pinyin")
                : List.of("artist_pinyin", "artist_pinyin_initials", "artist_word_initials"), args);
        String group = albums ? "album, COALESCE(artist, '')" : "artist";
        String sql = "SELECT " + group + ", COUNT(*) AS n FROM music WHERE TRIM(" + field
                + ") <> '' AND " + where + " GROUP BY " + group
                + " ORDER BY CASE WHEN " + field + " = ? THEN 0 ELSE 1 END, n DESC, " + group
                + " LIMIT ? OFFSET ?";
        Collections.addAll(args, query, PAGE + 1, offset);
        var rows = new ArrayList<Group>();
        try (var stmt = prepare(conn, sql, args); var rs = stmt.executeQuery()) {
            while (rs.next()) {
                if (rows.size() == PAGE) return new Page(true, rows, offset < 100000 ? offset + PAGE : null);
                rows.add(new Group(rs.getString(1), albums ? rs.getString(2) : "", rs.getInt("n")));
            }
        }
        return new Page(true, rows, null);
    }

    static String trackFilter(String query, String view, String artist, int cursor,
                              List<Integer> skip, List<Object> args) {
        if (cursor < 0) throw new IllegalArgumentException();
        args.add(cursor);
        String where = "id > ? AND ";
        if (view.equals("artistTracks")) {
            args.add(query);
            return where + "artist = ?";
        }
        if (view.equals("albumTracks")) {
            if (artist == null || artist.length() > 1024) throw new IllegalArgumentException();
            Collections.addAll(args, query, artist);
            return where + "album = ? AND COALESCE(artist, '') = ?";
        }
        if (!view.equals("more")) throw new IllegalArgumentException();
        if (skip != null && !skip.isEmpty()) {
            if (skip.size() > PAGE || skip.stream().anyMatch(id -> id == null || id <= 0))
                throw new IllegalArgumentException();
            where += "id NOT IN (" + String.join(",", Collections.nCopies(skip.size(), "?")) + ") AND ";
            args.addAll(skip);
        }
        return where + matches(query, List.of("title", "artist", "album"),
                List.of("title_pinyin", "title_pinyin_initials", "title_word_initials",
                        "artist_pinyin", "artist_pinyin_initials", "artist_word_initials", "album_pinyin"), args);
    }
}
