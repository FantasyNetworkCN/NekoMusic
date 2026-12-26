/*
 * NekoMusic
 * Copyright (C) 2026 NekoMusic contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package com.neko.music.search;

import com.neko.music.util.ChineseConverter;
import com.neko.music.util.PinyinUtil;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import java.sql.Connection;
import java.sql.SQLException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 歌名候选与正文索引共享事务。索引只负责定位，返回前必须用曲库 ID 和原始标题复核。 */
public final class TitleIndex {
    private TitleIndex() {}
    public static final int MAX_QUERY = 128;
    private static final int WINDOW = 64;
    private static final int MAX_ANCHORS = 6;
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    private static final Pattern SPOKEN = Pattern.compile("([零〇一二两三四五六七八九十]{1,3})冒号([零〇一二两三四五六七八九十]{1,3})");
    private static final Pattern DIGITS = Pattern.compile("[0-9]{3,4}");
    private static final Pattern CLOCK = Pattern.compile("[0-9]{1,2}:[0-9]{2}(?:am|pm)?");

    public record Hit(int id, String title, int tier, int quality) {}
    static final Comparator<Hit> ORDER = Comparator.comparingInt(Hit::tier).reversed()
            .thenComparing(Comparator.comparingInt(Hit::quality).reversed()).thenComparingInt(Hit::id);

    static void create(Connection db, boolean grams) throws SQLException {
        try (var st = db.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS title_lookup(doc INTEGER PRIMARY KEY, music_id INTEGER NOT NULL, raw TEXT NOT NULL, norm TEXT NOT NULL, spelling TEXT NOT NULL, initials TEXT NOT NULL)");
            for (String key : List.of("raw", "norm", "spelling", "initials")) {
                st.execute("CREATE INDEX IF NOT EXISTS title_" + key + " ON title_lookup(" + key + ", music_id)");
            }
            if (grams) st.execute("CREATE VIRTUAL TABLE IF NOT EXISTS title_postings USING fts5(grams,content='',contentless_delete=1,detail=none,tokenize='ascii')");
        }
    }

    static String normalize(String value) {
        String s = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        s = SPACE.matcher(s).replaceAll(" ").trim();
        return s.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)
                ? ChineseConverter.toSimplified(s) : s;
    }

    /** 最近变更由主库补读，用相同规则打分，等待写线程同步期间也可定位。 */
    public static List<Hit> changed(String query, Map<Integer, String> titles) {
        String key = normalize(query);
        if (key.isBlank() || key.codePointCount(0, key.length()) > MAX_QUERY) return List.of();
        var rows = new LinkedHashMap<Integer, Row>();
        titles.forEach((id, raw) -> rows.put(id, row(id, raw)));
        return rank(query, key, alias(key), rows, true, true);
    }

    private static Row row(int id, String raw) {
        String normalized = normalize(raw);
        String pin = PinyinUtil.getPinyin(normalized).replace(" ", "");
        String initials = PinyinUtil.getWordInitials(normalized);
        if (initials.isEmpty()) initials = PinyinUtil.getPinyinInitials(normalized);
        return new Row(id, raw, normalized, pin, initials);
    }

    static void put(Connection db, long doc, int id, String raw, boolean grams) throws SQLException {
        Row row = row(id, raw);
        String normalized = row.norm;
        try (var st = db.prepareStatement("INSERT OR REPLACE INTO title_lookup VALUES(?,?,?,?,?,?)")) {
            st.setLong(1, doc);
            st.setInt(2, id);
            st.setString(3, raw);
            st.setString(4, normalized);
            st.setString(5, row.pin);
            st.setString(6, row.initials);
            st.executeUpdate();
        }
        if (grams) {
            int[] cp = normalized.codePoints().toArray();
            StringBuilder tokens = new StringBuilder();
            for (int i = 0; i < cp.length; i++) {
                for (int n = 1; n <= 3 && i + n <= cp.length; n++) {
                    tokens.append(gram(cp, i, n)).append(' ');
                }
            }
            try (var st = db.prepareStatement("INSERT OR REPLACE INTO title_postings(rowid,grams) VALUES(?,?)")) {
                st.setLong(1, doc);
                st.setString(2, tokens.toString());
                st.executeUpdate();
            }
        }
    }

    static void delete(Connection db, long doc) throws SQLException {
        for (String sql : List.of("DELETE FROM title_lookup WHERE doc=?", "DELETE FROM title_postings WHERE rowid=?")) {
            try (var st = db.prepareStatement(sql)) {
                st.setLong(1, doc);
                st.executeUpdate();
            }
        }
    }

    // 十六进制码点以非十六进制字母分隔，避免标点、空白被分词器丢弃。
    static String gram(int[] cp, int start, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = start; i < start + n; i++) b.append('u').append(Integer.toHexString(cp[i]));
        return b.toString();
    }

    private static int number(String s) {
        s = s.replace('〇','零').replace('两','二');
        int tens = s.indexOf('十');
        String digits = "零一二三四五六七八九";
        if (tens < 0 && s.length() <= 2) {
            return (s.length() == 2 ? digits.indexOf(s.charAt(0)) * 10 : 0) + digits.indexOf(s.charAt(s.length()-1));
        }
        if (tens < 0 || tens > 1 || s.length() - tens > 2 || s.lastIndexOf('十') != tens) return -1;
        return (tens == 0 ? 10 : digits.indexOf(s.charAt(0)) * 10)
                + (s.length() == tens + 1 ? 0 : digits.indexOf(s.charAt(tens + 1)));
    }

    static String alias(String query) {
        var m = SPOKEN.matcher(query);
        if (m.matches()) {
            int h = number(m.group(1)), min = number(m.group(2));
            if (h >= 0 && h <= 23 && min >= 0 && min <= 59) return h + ":" + (min < 10 ? "0" : "") + min;
        }
        if (DIGITS.matcher(query).matches()) {
            int at = query.length() - 2;
            if (Integer.parseInt(query.substring(0, at)) < 24 && query.charAt(at) < '6')
                return query.substring(0, at) + ":" + query.substring(at);
        }
        return null;
    }

    record Row(int id, String raw, String norm, String pin, String initials) {}
    static void collect(Connection db, Map<Integer, Row> rows, String where, String... keys) throws SQLException {
        try (var st = db.prepareStatement("SELECT music_id,raw,norm,spelling,initials FROM title_lookup WHERE " + where + " LIMIT " + WINDOW)) {
            for (int i=0; i<keys.length; i++) st.setString(i+1, keys[i]);
            try (var rs = st.executeQuery()) {
                while (rs.next()) {
                    int id = rs.getInt(1);
                    if (!rows.containsKey(id)) rows.put(id, new Row(id,rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5)));
                }
            }
        }
    }

    private static String upperBound(String key) {
        for (int end = key.length(); end > 0;) {
            int cp = key.codePointBefore(end);
            end -= Character.charCount(cp);
            if (cp < Character.MAX_CODE_POINT) return key.substring(0,end) + Character.toString(cp == 0xd7ff ? 0xe000 : cp+1);
        }
        return null;
    }

    static void direct(Connection db, Map<Integer, Row> rows, String raw, String key, String alias) throws SQLException {
        collect(db, rows, "raw=? ORDER BY music_id", raw);
        collect(db, rows, "norm=? ORDER BY music_id", key);
        if (alias != null) collect(db, rows, "norm=? ORDER BY music_id", alias);
    }

    static void prefix(Connection db, Map<Integer, Row> rows, String key) throws SQLException {
        String high = upperBound(key);
        if (high != null) collect(db, rows, "norm>=? AND norm<? ORDER BY norm,music_id", key, high);
        else collect(db, rows, "norm>=? ORDER BY norm,music_id", key);
        String compact = key.replace(" ", "");
        collect(db, rows, "spelling=? ORDER BY music_id", compact);
        collect(db, rows, "initials=? ORDER BY music_id", compact);
    }

    private static final Pattern PAIR = Pattern.compile("[a-z]{4,} [a-z]{4,}");
    private static final Pattern TRIPLE = Pattern.compile("[a-z]{4,} [a-z]{1,8} [a-z]{4,}");

    static boolean rawPair(String s) {
        return PAIR.matcher(s).matches();
    }

    // 仅容忍一个短中间词缺失，尾词必须完整，首词最多一次编辑。
    static boolean omittedWord(String key, String title) {
        if (title.length() > 73 || !rawPair(key) || !TRIPLE.matcher(title).matches()) return false;
        if (!title.endsWith(key.substring(key.indexOf(' ')))) return false;
        return distance(key.substring(0, key.indexOf(' ')).codePoints().toArray(),
                title.substring(0, title.indexOf(' ')).codePoints().toArray(), 1) <= 1;
    }

    static Set<String> probes(int[] q) {
        int n = q.length >= 5 ? 3 : Math.min(2, q.length);
        int count = q.length - n + 1;
        Set<String> probes = new LinkedHashSet<>();
        for (int k=0; k<Math.min(MAX_ANCHORS,count); k++) {
            int pos = k * (count-1) / Math.max(1, Math.min(MAX_ANCHORS,count)-1);
            probes.add(gram(q,pos,n));
        }
        return probes;
    }

    static void postings(Connection db, Map<Integer, Row> rows, String expr) throws SQLException {
        collect(db, rows, "doc IN (SELECT rowid FROM title_postings WHERE title_postings MATCH ? LIMIT " + WINDOW + ")", expr);
    }

    /** 借用会话独占的只读连接。所有探针使用同一快照，超时保留已取得的强匹配。 */
    static List<Hit> lookup(Connection db, String raw) throws SQLException {
        if (raw == null || raw.isBlank() || raw.codePointCount(0, raw.length()) > MAX_QUERY) return List.of();
        String key = normalize(raw);
        if (key.isBlank() || key.codePointCount(0, key.length()) > MAX_QUERY) return List.of();
        String alias = alias(key);
        var rows = new LinkedHashMap<Integer, Row>();
        long deadline = System.nanoTime() + 75_000_000L;
        db.setAutoCommit(false);
        try {
            direct(db, rows, raw, key, alias);
            // 短时间词需要补齐 AM/PM 等标题。其他完整命中直接跳过容错。
            if (!rows.isEmpty() && !key.contains(":")) return rank(raw, key, alias, rows, false);
            prefix(db, rows, key);
            String compact = key.replace(" ", "");
            if (compact.length() >= 2 && compact.chars().allMatch(c -> c >= 'a' && c <= 'z')) {
                String high = upperBound(compact);
                collect(db, rows, "initials>=? AND initials<? ORDER BY initials,music_id", compact, high);
                collect(db, rows, "spelling>=? AND spelling<? ORDER BY spelling,music_id", compact, high);
            }
            return expand(db, raw, key, alias, rows, deadline);
        } finally {
            db.setAutoCommit(true);
        }
    }

    private static List<Hit> expand(Connection db, String raw, String key, String alias,
                                    Map<Integer, Row> rows, long deadline) throws SQLException {
        int[] cp = key.codePoints().toArray();
        // 交集遇到高频字可能遍历很长的倒排表。仅限制扩展查询，保留已命中的标题。
        ProgressHandler.setHandler(db, 2048, new ProgressHandler() {
            @Override protected int progress() {
                return System.nanoTime() - deadline >= 0 ? 1 : 0;
            }
        });
        try {
            // 用首尾两段同时定位候选，避免常见单词先耗尽单段窗口。
            if (cp.length <= 64 && rawPair(key) && System.nanoTime() < deadline) {
                postings(db, rows, gram(cp, 0, 3) + " AND " + gram(cp, cp.length - 3, 3));
            }
            for (String probe : probes(cp)) {
                if (System.nanoTime() - deadline >= 0) break;
                postings(db, rows, probe);
            }
            List<Hit> hits = rank(raw, key, alias, rows, System.nanoTime() - deadline < 0, true);
            if (!hits.isEmpty() || cp.length < 3 || cp.length > 64 || key.codePoints().noneMatch(Character::isLetter)) {
                return hits;
            }
            // 单段结果容易被早期入库的同名曲目截断。零命中时先求两段的交集再限量。
            int n = cp.length < 7 ? 1 : 3;
            int count = Math.min(MAX_ANCHORS, cp.length - n);
            for (int i = 0; i < count && System.nanoTime() - deadline < 0; i++) {
                int start = i * (cp.length - n - 1) / (count - 1);
                int other = (start + cp.length / 2) % (cp.length - n + 1);
                postings(db, rows, gram(cp, start, n) + " AND " + gram(cp, other, n));
            }
            return rank(raw, key, alias, rows, System.nanoTime() - deadline < 0, true);
        } catch (SQLiteException e) {
            if (e.getResultCode() != SQLiteErrorCode.SQLITE_INTERRUPT) throw e;
            return rank(raw, key, alias, rows, false, true);
        } finally {
            ProgressHandler.clearHandler(db);
        }
    }

    // 受限 Damerau-Levenshtein（OSA），码点距离。只计算目标带宽，复用三行。
    static int distance(int[] a, int[] b, int limit) {
        if (Math.abs(a.length-b.length)>limit) return limit+1;
        int[] older = new int[b.length+1], prev = new int[b.length+1], cur = new int[b.length+1];
        for (int i=0;i<=b.length;i++) prev[i]=i;
        for (int i=1;i<=a.length;i++) {
            int lo=Math.max(1,i-limit), hi=Math.min(i+limit,b.length);
            cur[0]=i;
            if (lo>1) cur[lo-1]=limit+1;
            if (hi<b.length) cur[hi+1]=limit+1;
            for (int j=lo;j<=hi;j++) {
                cur[j]=Math.min(Math.min(prev[j]+1,cur[j-1]+1),prev[j-1]+(a[i-1]==b[j-1]?0:1));
                if (i>1 && j>1 && a[i-1]==b[j-2] && a[i-2]==b[j-1])
                    cur[j]=Math.min(cur[j],older[j-2]+1);
            }
            int[] tmp=older;older=prev;prev=cur;cur=tmp;
        }
        return Math.min(limit+1,prev[b.length]);
    }

    private static Set<Long> pairs(int[] v) {
        Set<Long> keys=new HashSet<>();
        for(int i=1;i<v.length;i++) keys.add(((long)v[i-1]<<21)|v[i]);
        return keys;
    }

    static List<Hit> rank(String raw, String key, String alias, Map<Integer,Row> rows, boolean fuzzy) {
        return rank(raw, key, alias, rows, fuzzy, false);
    }

    private static List<Hit> rank(String raw, String key, String alias, Map<Integer,Row> rows,
                                  boolean fuzzy, boolean spellingPrefix) {
        int[] query = key.codePoints().toArray();
        String compact = key.replace(" ", "");
        boolean clock = CLOCK.matcher(key).matches();
        boolean canEdit = fuzzy && query.length >= 3 && query.length <= 64 && key.codePoints().anyMatch(Character::isLetter);
        int edits = query.length >= 8 ? 2 : 1;
        Set<Long> qPairs = null;
        List<Hit> hits=new ArrayList<>();
        for (Row row:rows.values()) {
            String s=row.norm;
            int tier, quality=-s.codePointCount(0,s.length());
            if (raw.equals(row.raw)) tier=6;
            else if (key.equals(s)) tier=5;
            else if (s.equals(alias) || row.pin.equals(compact) || row.initials.equals(compact)) tier=4;
            else if (clock) {
                int pos = clockPosition(s,key);
                if(pos<0) continue;
                tier=pos==0 ? 3 : 2;
            } else if (s.startsWith(key)) tier=3;
            else if (s.contains(key)) tier=2;
            else if (spellingPrefix && compact.length() >= 2
                    && (row.initials.startsWith(compact) || row.pin.startsWith(compact))) tier=2;
            else if (canEdit) {
                int[] text=s.codePoints().toArray();
                int d=distance(query,text,edits);
                if (d > edits) {
                    if (!omittedWord(key, s)) continue;
                    d = edits + 1;
                }
                if (qPairs==null) qPairs=pairs(query);
                var other=pairs(text);
                int total=qPairs.size()+other.size();
                other.retainAll(qPairs);
                quality=-10000*d+1000*other.size()/Math.max(1,total-other.size());
                tier=1;
            } else continue;
            hits.add(new Hit(row.id,row.raw,tier,quality));
        }
        hits.sort(ORDER);
        return hits;
    }

    private static int clockPosition(String s,String key) {
        for (int i=s.indexOf(key);i>=0;i=s.indexOf(key,i+1)) {
            int end=i+key.length();
            if(i>0 && Character.isDigit(s.codePointBefore(i))) continue;
            if(end==s.length() || !(key.endsWith("m") ? Character.isLetterOrDigit(s.codePointAt(end)) : Character.isDigit(s.codePointAt(end)))) return i;
        }
        return -1;
    }
}
