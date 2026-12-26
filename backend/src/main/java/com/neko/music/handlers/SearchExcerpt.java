package com.neko.music.handlers;

import com.neko.music.util.LyricsPlainTextExtractor;
import com.neko.music.util.NekoLyrics;

import java.util.regex.Pattern;

final class SearchExcerpt {
    private SearchExcerpt() {}

    static String plain(String text, String content, String format) {
        if (text != null && !text.isBlank()) return text;
        if (content == null || content.isBlank()) return "";
        return NekoLyrics.isNekoFormat(format)
                ? NekoLyrics.deserialize(content).map(NekoLyrics::plainText).orElse("")
                : LyricsPlainTextExtractor.fromLrc(content);
    }

    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");

    static String snippet(String query, String plain) {
        String text = SPACE.matcher(plain).replaceAll(" ").trim();
        String key = SPACE.matcher(query).replaceAll(" ").trim();
        if (key.isEmpty() || key.codePointCount(0, key.length()) > 56) return null;
        var match = Pattern.compile(key, Pattern.LITERAL | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(text);
        if (!match.find()) return null;
        int start = text.offsetByCodePoints(match.start(), -Math.min(12, text.codePointCount(0, match.start())));
        int end = text.offsetByCodePoints(match.end(), Math.min(12, text.codePointCount(match.end(), text.length())));
        return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
    }
}
