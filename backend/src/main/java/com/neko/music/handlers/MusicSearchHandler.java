package com.neko.music.handlers;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.neko.music.Main;
import com.neko.music.service.AdminMusicIngestService;
import com.neko.music.service.MusicSearchRanker;
import com.neko.music.service.MusicSearchRanker.MetadataMatch;
import com.neko.music.service.MusicSearchRanker.MetadataQuery;
import com.neko.music.service.MusicPlayabilityService;
import com.neko.music.service.SearchIndexService;
import com.neko.music.search.SearchSession;
import com.neko.music.search.SearchScope;
import com.neko.music.search.TitleIndex;
import com.neko.music.util.ChineseConverter;
import com.neko.music.util.MusicAssetLocator;
import com.neko.music.util.PermissionHelper;
import com.neko.music.util.RequestAuthUtil;
import org.eclipse.jetty.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import com.neko.music.i18n.ApiMessages;

public class MusicSearchHandler extends ApiServlet {
    private static final Logger logger = LoggerFactory.getLogger(MusicSearchHandler.class);
    private static final int SEARCH_LIMIT = 50;
    /** 单个查询词条的候选上限；多词条查询按词条分别取回后在内存里合并去重。 */
    private static final int TERM_FETCH_LIMIT = SEARCH_LIMIT * 3;
    private static final int STRONG_METADATA_SCORE = 80;
    /** 索引召回的单次取回上限；与旧歌词索引的合并上限保持一致。 */
    private static final int MAX_INDEX_HITS = 80;
    private static final String MUSIC_BASE_COLUMNS =
            "id, title, artist, album, duration, upload_user_id, created_at, max_quality, "
                    + MusicPlayabilityService.playableSelect("music") + " AS playable";
    private static final String MUSIC_SEARCH_COLUMNS = MUSIC_BASE_COLUMNS + ", " +
            "title_pinyin, title_pinyin_initials, title_word_initials, " +
            "artist_pinyin, artist_pinyin_initials, artist_word_initials, album_pinyin ";
    // 按完整时间召回，先排除 15:20、5:200 等数字重叠，再限制候选数。
    private static final String CLOCK_TITLE_SQL = "SELECT " + MUSIC_SEARCH_COLUMNS + """
            FROM music
            WHERE (LOWER(title) LIKE ? OR LOWER(title) LIKE ?) AND LOWER(title) REGEXP ?
            ORDER BY CASE
                WHEN REPLACE(LOWER(TRIM(title)), '：', ':') = ? THEN 0
                WHEN REPLACE(LOWER(TRIM(title)), '：', ':') LIKE ? THEN 1
                ELSE 2 END, created_at DESC, id DESC
            LIMIT ?
            """;
    private static final String TERM_TEXT_CONDITION = "(title LIKE ? OR artist LIKE ? OR album LIKE ?)";
    private static final String TERM_PINYIN_CONDITION =
            "(title_pinyin LIKE ? OR title_pinyin_initials LIKE ? OR title_word_initials LIKE ? "
            + "OR artist_pinyin LIKE ? OR artist_pinyin_initials LIKE ? OR artist_word_initials LIKE ? "
            + "OR album_pinyin LIKE ?)";
    private static final int TERM_PINYIN_PARAM_COUNT = 7;

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        String requestBody = new String(request.getInputStream().readAllBytes(), "UTF-8");

        try {
            SearchRequest searchRequest = Main.getObjectMapper().readValue(requestBody, SearchRequest.class);
            boolean hasQuery = searchRequest.query() != null && !searchRequest.query().isBlank();
            boolean hasItems = searchRequest.items() != null && !searchRequest.items().isEmpty();

            if (hasQuery && hasItems) {
                sendErrorResponse(response, HttpStatus.BAD_REQUEST_400, "search.query_and_items_conflict");
                return;
            }
            if (!hasQuery && !hasItems) {
                sendErrorResponse(response, HttpStatus.BAD_REQUEST_400, "search.query_or_items_required");
                return;
            }

            if (searchRequest.view() != null) {
                if (hasItems) throw new IllegalArgumentException();
                webSearch(searchRequest, request, response);
                return;
            }
            if (hasItems) {
                handleBatchSearch(searchRequest.items(), request, response);
                return;
            }

            try {
                handleQuerySearch(searchRequest.query().trim(), request, response);
            } catch (IllegalStateException e) {
                logger.error("单曲搜索失败", e);
                writeSearchResponse(response, false, "search.not_found", null);
            }

        } catch (Exception e) {
            // Jackson 解析异常的 message 含全限定处理器/DTO 类名与字段清单，只能落日志，响应只回泛化提示
            logger.warn("搜索请求处理失败", e);
            sendErrorResponse(response, HttpStatus.BAD_REQUEST_400, "auth.bad_request");
        }
    }


    private void webSearch(SearchRequest input, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        String view = input.view();
        boolean detail = view.equals("artistTracks") || view.equals("albumTracks");
        String q = detail ? input.query() : input.query().trim();
        if (q.codePointCount(0, q.length()) > (detail ? 1024 : TitleIndex.MAX_QUERY))
            throw new IllegalArgumentException();
        int cursor = input.cursor() == null ? 0 : input.cursor();
        if (cursor < 0 || !Set.of("tracks", "suggest", "artists", "albums", "artistTracks", "albumTracks", "more").contains(view))
            throw new IllegalArgumentException();
        boolean exempt = PermissionHelper.canBypassPlayability(request);
        try {
            SearchCatalog.Page page;
            if (view.equals("tracks") || view.equals("suggest")) {
                List<Music> rows = searchMusic(q);
                applyEffectivePlayability(rows, exempt);
                for (Music row : rows) row.matchKind = reason(row, q);
                if (view.equals("tracks") && !rows.isEmpty()) {
                    recordAuthenticatedSearch(request, q);
                    addExcerpts(rows, q);
                }
                // 满页时可继续查字面和拼写匹配，不表示一定有下一首。
                page = new SearchCatalog.Page(true, rows, view.equals("tracks") && rows.size() == SEARCH_LIMIT ? 0 : null);
            } else {
                try (Connection conn = Main.getDatabaseManager().getConnection()) {
                    if (view.equals("artists") || view.equals("albums")) {
                        page = SearchCatalog.groups(conn, q, view.equals("albums"), cursor);
                    } else {
                        page = tracksAfter(conn, q, view, input.artist(), cursor, input.skip(), exempt);
                    }
                }
            }
            writeJson(response, 200, Main.getObjectMapper().writeValueAsString(page));
        } catch (SQLException | IllegalStateException e) {
            logger.warn("分类检索失败", e);
            sendErrorResponse(response, 500, "common.internal_error");
        }
    }

    static SearchCatalog.Page tracksAfter(Connection conn, String query, String view, String artist,
                                          int cursor, List<Integer> skip, boolean exempt) throws SQLException {
        var args = new ArrayList<Object>();
        String filter = SearchCatalog.trackFilter(query, view, artist, cursor, skip, args);
        String sql = "SELECT " + MUSIC_BASE_COLUMNS + " FROM music WHERE " + filter
                + " ORDER BY id LIMIT " + (SEARCH_LIMIT + 1);
        List<Music> rows = new ArrayList<>();
        Integer next = null;
        try (var stmt = SearchCatalog.prepare(conn, sql, args); var rs = stmt.executeQuery()) {
            while (rs.next()) {
                if (rows.size() == SEARCH_LIMIT) {
                    next = rows.getLast().getId();
                    break;
                }
                Music row = mapMusicRow(rs);
                if (view.equals("more")) row.matchKind = reason(row, query);
                rows.add(row);
            }
        }
        applyEffectivePlayability(rows, exempt);
        return new SearchCatalog.Page(true, rows, next);
    }

    private static String reason(Music row, String query) {
        if (row.lrc) return "lyrics";
        if (row.title.equalsIgnoreCase(query) || row.tier >= 5) return "exact";
        if (Integer.toString(row.id).equals(query)) return "id";
        if (row.tier == 1) return "fuzzy";
        String key = query.toLowerCase(Locale.ROOT);
        if (row.title.toLowerCase(Locale.ROOT).contains(key)) return "title";
        if (row.tier == 4 || row.tier == 2) {
            String compact = key.replace(" ", "");
            String initials = com.neko.music.util.PinyinUtil.getWordInitials(row.title);
            if (initials.isEmpty()) initials = com.neko.music.util.PinyinUtil.getPinyinInitials(row.title);
            if (initials.toLowerCase(Locale.ROOT).startsWith(compact)) return "initials";
            if (com.neko.music.util.PinyinUtil.getPinyin(row.title).replace(" ", "")
                    .toLowerCase(Locale.ROOT).startsWith(compact)) return "spelling";
            return "alias";
        }
        if (row.tier > 0) return "alias";
        if (row.artist.toLowerCase(Locale.ROOT).contains(key)) return "artist";
        if (row.album.toLowerCase(Locale.ROOT).contains(key)) return "album";
        return "metadata";
    }

    private static void addExcerpts(List<Music> rows, String query) {
        Map<Integer, Music> hits = new HashMap<>();
        for (Music row : rows) if (row.lrc && row.playable) hits.put(row.id, row);
        if (hits.isEmpty()) return;
        String ids = String.join(",", java.util.Collections.nCopies(hits.size(), "?"));
        String sql = "SELECT music_id, plain_text, content, format FROM music_lyrics WHERE is_placeholder = 0"
                + " AND music_id IN (" + ids + ")";
        try (var conn = Main.getDatabaseManager().getConnection();
             var stmt = SearchCatalog.prepare(conn, sql, new ArrayList<>(hits.keySet()));
             var rs = stmt.executeQuery()) {
            while (rs.next()) {
                var row = hits.get(rs.getInt(1));
                String plain = SearchExcerpt.plain(rs.getString(2), rs.getString(3), rs.getString(4));
                row.excerpt = SearchExcerpt.snippet(query, plain);
            }
        } catch (Exception e) {
            logger.warn("歌词片段暂不可用，保留歌曲结果", e);
        }
    }

    private void handleQuerySearch(String query, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        boolean playbackExempt = PermissionHelper.canBypassPlayability(request);
        List<Music> results = searchMusic(query);

        String message = results.isEmpty() ? "search.not_found" : "playlist.search_ok";
        Object responseResults = results.isEmpty() ? null : results;
        if (!results.isEmpty()) {
            recordAuthenticatedSearch(request, query);
        }
        applyEffectivePlayability(results, playbackExempt);
        writeSearchResponse(response, !results.isEmpty(), message, responseResults);
    }

    /**
     * 只记录已登录用户且确有站内结果的搜索词。记录异步执行，队列满时放弃画像信号，
     * 不在公开搜索路径上等待数据库。
     */
    private static void recordAuthenticatedSearch(HttpServletRequest request, String query) {
        String token = RequestAuthUtil.extractToken(request);
        var authService = Main.getUserAuthService();
        Integer userId = token == null || authService == null
                ? null
                : authService.validateToken(token).orElse(null);
        if (userId == null) {
            return;
        }
        var historyService = Main.getUserSearchHistoryService();
        if (historyService != null) {
            historyService.recordAsync(userId, query);
        }
    }

    private void handleBatchSearch(List<SearchItem> items, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        boolean playbackExempt = PermissionHelper.canBypassPlayability(request);
        List<Music> results = new ArrayList<>(items.size());
        int foundCount = 0;

        for (SearchItem item : items) {
            if (item == null || item.title() == null || item.title().isBlank()) {
                sendErrorResponse(response, HttpStatus.BAD_REQUEST_400, "search.items_title_required");
                return;
            }
            String title = item.title().trim();
            String artist = item.artist() == null ? "" : item.artist().trim();

            Music music = null;
            try {
                music = findBestLocalMusicForBatchItem(title, artist);
            } catch (SQLException e) {
                logger.error("批量搜索查库失败 title={} artist={}", title, artist, e);
            }

            results.add(music);
            if (music != null) {
                foundCount++;
            }
        }

        String message = foundCount == items.size()
                ? "playlist.search_ok"
                : foundCount == 0 ? "search.not_found" : "search.ok_partial";
        applyEffectivePlayability(results, playbackExempt);
        writeSearchResponse(response, foundCount > 0, message, results);
    }

    private void writeSearchResponse(
            HttpServletResponse response,
            boolean success,
            String message,
            Object results
    ) throws IOException {
        SearchResponse searchResponse = new SearchResponse(success, ApiMessages.translate(message), results);
        response.setStatus(HttpStatus.OK_200);
        response.setContentType("application/json;charset=utf-8");
        response.getWriter().println(Main.getObjectMapper().writeValueAsString(searchResponse));
    }

    private Music findBestLocalMusicForBatchItem(String title, String artist) throws SQLException {
        return Main.getAdminMusicIngestService()
                .findBestLocalMatchForBatchItem(title, artist)
                .map(MusicSearchHandler::toSearchMusic)
                .orElse(null);
    }

    /**
     * 使用预计算拼音列进行SQL筛选，避免全表加载到内存。
     *
     * <p>查询串先按「歌名 + 歌手」拆成词条（如 晴天 周杰伦、周杰伦-晴天），
     * 每个词条各自取回一批候选后再在内存里合并去重：这样即使歌手名下曲目极多，
     * 歌名词条的候选也不会被 created_at 排序窗口挤掉。
     */
    private List<Music> searchMusic(String query) {
        if (query == null || query.length() > 2 * TitleIndex.MAX_QUERY
                || query.codePointCount(0, query.length()) > TitleIndex.MAX_QUERY) return List.of();
        MetadataQuery metadata = new MetadataQuery(query);
        List<String> terms = metadata.terms();
        if (terms.isEmpty()) {
            return new ArrayList<>();
        }

        List<Music> results = new ArrayList<>();

        SearchIndexService index = Main.getSearchIndexService();
        // 先取待处理快照，再查索引。等待本地读会话时不占用主库连接。
        List<Integer> pending = index == null ? List.of() : index.pendingIds();
        List<TitleIndex.Hit> titles = index == null ? null : index.searchTitles(query);
        try (Connection conn = Main.getDatabaseManager().getConnection()) {
            if (titles != null) return indexedResults(conn, metadata, index, titles, pending);

            // 纯数字查询先按歌曲 ID 精确命中：用户从详情页地址（/detail/148）或客户端里抄来的编号，
            // 直接给这一首，不再去拼标题 / 歌手 / 歌词的模糊匹配——也就不会因为「148」这串数字
            // 恰好出现在别的曲目里，把用户要的那首挤到后面去。
            Optional<Integer> musicId = parseMusicId(query);
            if (musicId.isPresent()) {
                Music byId = findMusicById(conn, musicId.get());
                if (byId != null) {
                    // 不查歌词索引：lrc 的语义是「本次由歌词正文命中」（见 Music#lrc），按 ID 命中
                    // 与歌词无关，一律保持 false——否则客户端拿这个徽标当「含歌词」用就会时真时假。
                    results.add(byId);
                    logger.debug("搜索按歌曲 ID 命中: query='{}', id={}", query, musicId.get());
                    return results;
                }
            }

            // SQL已经筛选了候选集，只需在内存中做精细打分排序
            List<ScoredMusic> scoredResults = new ArrayList<>();
            int topMetadataScore = collectScoredCandidates(conn, metadata, null, scoredResults);

            // 站内没有任何元数据命中时，再尝试「歌名 + 歌手」直接连写的拆分（如 晴天周杰伦）
            if (scoredResults.isEmpty()) {
                List<List<String>> concatenations = MusicSearchRanker.splitConcatenations(query);
                if (!concatenations.isEmpty()) {
                    topMetadataScore = collectScoredCandidates(conn, metadata, concatenations, scoredResults);
                }
            }

            // 歌词正文 / 拼音 / 首字母命中走本地索引库；短查询且元数据已有结果时不必再跑一遍索引。
            boolean allowLyrics = shouldSearchLyricsForQuery(
                    query, topMetadataScore, !scoredResults.isEmpty());
            if (allowLyrics || scoredResults.isEmpty()) {
                // 索引召回 / 回表失败只降级：已经拿到的元数据结果必须照常返回。
                try {
                    mergeIndexSearchResults(conn, metadata, scoredResults, allowLyrics, 0);
                } catch (Exception e) {
                    logger.warn("索引召回失败，继续使用元数据结果: query='{}', error={}",
                            query, e.toString());
                }
            }

            // 按分数排序
            scoredResults.sort((a, b) -> Integer.compare(b.score, a.score));

            for (int i = 0; i < Math.min(SEARCH_LIMIT, scoredResults.size()); i++) {
                results.add(scoredResults.get(i).music);
            }

            logger.debug("搜索完成: query='{}', 词条={}, 结果数={}", query, terms, results.size());

        } catch (Exception e) {
            throw new IllegalStateException("搜索音乐时出错", e);
        }

        return results;
    }

    /** 主库按真实 ID 回表。只对仍然存在且标题未变的候选采用歌名索引排名。 */
    private List<Music> indexedResults(Connection conn, MetadataQuery metadata,
                                       SearchIndexService index, List<TitleIndex.Hit> titles,
                                       List<Integer> pending) throws SQLException {
        String query = metadata.raw();
        Integer requested = parseMusicId(query).orElse(null);
        var ids = new LinkedHashSet<Integer>();
        if (requested != null) ids.add(requested);
        titles.stream().limit(MAX_INDEX_HITS).forEach(hit -> ids.add(hit.id()));
        ids.addAll(pending);
        Map<Integer, Music> current = fetchMusicByIdsWithPinyin(conn, new ArrayList<>(ids));
        if (!pending.isEmpty()) {
            var changed = new HashMap<Integer, String>();
            for (int id : pending) {
                Music music = current.get(id);
                if (music != null && music.getTitle() != null) changed.put(id, music.getTitle());
            }
            var combined = new ArrayList<>(TitleIndex.changed(query, changed));
            for (var hit : titles) if (!changed.containsKey(hit.id())) combined.add(hit);
            titles = combined;
        }
        // 保留编号直达的单曲语义。仅当有同名数字标题时，才一起返回相互独立的候选。
        if (requested != null && current.containsKey(requested) && titles.stream().noneMatch(hit ->
                hit.tier() >= 5 && current.containsKey(hit.id()) && hit.title().equals(current.get(hit.id()).getTitle()))) {
            return List.of(current.get(requested));
        }
        var ranked = new ArrayList<ScoredMusic>();
        // 独立的整数区间保证完全和规范化匹配优先。纯编号定位在别名之前。
        boolean strong = false;
        for (var hit : titles) {
            Music music = current.get(hit.id());
            if (music == null || !hit.title().equals(music.getTitle())) continue;
            if (hit.tier() < 5 && requested != null && requested == hit.id()) continue;
            if (hit.tier() >= 5 && requested != null && requested == hit.id()) requested = null;
            music.tier = hit.tier();
            strong |= hit.tier() >= 4;
            ranked.add(new ScoredMusic(music, 3_000_000 + hit.tier() * 100_000 + hit.quality()));
        }
        if (requested != null && current.containsKey(requested)) {
            ranked.add(new ScoredMusic(current.get(requested), 3_450_000));
            strong = true;
        }
        if (shouldSupplement(query, ranked.size())) {
            try {
                // 文字解析、词序和“歌名 + 歌手”仍由原有评分器验证。
                boolean lyrics = !strong && shouldSearchLyricsForQuery(query, 0, !ranked.isEmpty());
                long deadline = System.nanoTime() + 200_000_000L;
                mergeIndexSearchResults(conn, metadata, ranked, lyrics, deadline);
                if (ranked.isEmpty()) mergeCombined(conn, query, index, ranked, deadline);
            } catch (Exception e) {
                logger.warn("补充索引召回失败，保留歌名结果", e);
            }
        }
        ranked.sort(java.util.Comparator.comparingInt((ScoredMusic s) -> s.score).reversed()
                .thenComparingInt(s -> s.music.getId()));
        return ranked.stream().limit(SEARCH_LIMIT).map(s -> s.music).toList();
    }

    // 标题仍排在补充项前。纯编号、满页和时间标题不引入额外噪声。
    static boolean shouldSupplement(String query, int size) {
        return size < SEARCH_LIMIT && (size == 0 || (!query.matches("[0-9]+") && !query.contains(":")
                && !query.contains("：") && !query.contains("冒号")));
    }

    private void mergeCombined(Connection conn, String query, SearchIndexService index,
                               List<ScoredMusic> ranked, long deadline) throws SQLException {
        List<List<String>> splits = MusicSearchRanker.splitConcatenations(query);
        if (splits.isEmpty()) return;
        Set<Integer> ids = new LinkedHashSet<>();
        // 至多七种拆分，两段都必须分别命中角色。限制每种假设的候选数。
        for (List<String> split : splits) {
            for (var hit : index.supplement(String.join(" ", split), 10, SearchScope.METADATA, deadline)) {
                int id = parseTrackId(hit.trackId());
                if (id > 0) ids.add(id);
            }
        }
        for (Music music : fetchMusicByIdsWithPinyin(conn, new ArrayList<>(ids)).values()) {
            int score = MusicSearchRanker.concatenatedConfidentScore(toRankerFields(music), splits);
            if (score > 0) ranked.add(new ScoredMusic(music, score));
        }
    }

    /**
     * 取回候选并在内存中打分，结果追加到 {@code collected}。
     *
     * @param metadata       原始查询与用于 SQL 筛选的词条
     * @param concatenations 非空时按「歌名 + 歌手」连写拆分打分，否则先检查完整标题
     * @return 本批候选里「完整查询串」的最高元数据分（用于决定是否还要搜歌词）
     */
    private int collectScoredCandidates(
            Connection conn, MetadataQuery metadata, List<List<String>> concatenations,
            List<ScoredMusic> collected) throws SQLException {
        List<String> terms = concatenations == null ? metadata.terms() : concatenationParts(concatenations);
        int topMetadataScore = 0;
        Set<Integer> seenIds = new HashSet<>();

        boolean clock = metadata.clockPattern() != null;
        try (PreparedStatement stmt = conn.prepareStatement(clock ? CLOCK_TITLE_SQL : buildCandidateSql(terms))) {
            if (clock) {
                String term = terms.getFirst();
                stmt.setString(1, "%" + term + "%");
                stmt.setString(2, "%" + term.replace(':', '：') + "%");
                stmt.setString(3, metadata.clockPattern().pattern());
                stmt.setString(4, term);
                stmt.setString(5, term + "%");
                stmt.setInt(6, TERM_FETCH_LIMIT);
            } else {
                bindCandidateTerms(stmt, terms);
            }

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    int id = rs.getInt("id");
                    if (!seenIds.add(id)) {
                        continue;
                    }

                    Music music = mapMusicRow(rs);
                    applyPinyinColumns(music, rs);

                    MusicSearchRanker.MusicFields fields = toRankerFields(music);
                    MetadataMatch match = concatenations == null
                            ? metadata.match(fields)
                            : new MetadataMatch(MusicSearchRanker.concatenatedConfidentScore(fields, concatenations), false);
                    if (match.score() > 0) {
                        collected.add(new ScoredMusic(music, match.score()));
                        int strength = match.exactTitle() ? STRONG_METADATA_SCORE
                                : MusicSearchRanker.wholeQueryStrength(fields, metadata.raw());
                        topMetadataScore = Math.max(topMetadataScore, strength);
                    }
                }
            }
        }
        return topMetadataScore;
    }

    private static void bindCandidateTerms(PreparedStatement stmt, List<String> terms) throws SQLException {
        int paramIndex = 1;
        for (String term : terms) {
            for (String variant : searchVariants(term)) {
                String likeVariant = "%" + variant + "%";
                for (int i = 0; i < 3; i++) {
                    stmt.setString(paramIndex++, likeVariant);
                }
            }
            String likeTerm = "%" + term.toLowerCase(Locale.ROOT) + "%";
            if (needsPinyinConditions(term)) {
                for (int i = 0; i < TERM_PINYIN_PARAM_COUNT; i++) {
                    stmt.setString(paramIndex++, likeTerm);
                }
            }
            stmt.setInt(paramIndex++, TERM_FETCH_LIMIT);
        }
    }

    /** 连写拆分涉及的全部片段（用于 SQL 候选筛选，去重保序）。 */
    private static List<String> concatenationParts(List<List<String>> concatenations) {
        Set<String> parts = new LinkedHashSet<>();
        for (List<String> hypothesis : concatenations) {
            parts.addAll(hypothesis);
        }
        return List.copyOf(parts);
    }

    /** 每个词条一个子查询，各自按 {@link #TERM_FETCH_LIMIT} 取候选，再 UNION ALL 合并。 */
    private static String buildCandidateSql(List<String> terms) {
        StringBuilder sql = new StringBuilder();
        for (int i = 0; i < terms.size(); i++) {
            if (i > 0) {
                sql.append(" UNION ALL ");
            }
            List<String> conditions = new ArrayList<>();
            for (int variant = 0; variant < searchVariants(terms.get(i)).size(); variant++) {
                conditions.add(TERM_TEXT_CONDITION);
            }
            // 拼音列只可能是 ASCII（pinyin4j 生成）：纯中文 / 全角词条永远不可能命中它们，
            // 加上这 7 个 LIKE 分支只是让每一行多比较 7 次。混合词条（如「晴天zhou」）仍然保留。
            if (needsPinyinConditions(terms.get(i))) {
                conditions.add(TERM_PINYIN_CONDITION);
            }
            sql.append("(SELECT ").append(MUSIC_SEARCH_COLUMNS)
                    .append("FROM music WHERE (").append(String.join(" OR ", conditions))
                    .append(") ORDER BY created_at DESC LIMIT ?)");
        }
        return sql.toString();
    }

    /** 该词条是否需要拼上拼音条件：含 ASCII 字母或数字时才有意义。 */
    static boolean needsPinyinConditions(String term) {
        if (term == null || term.isEmpty()) {
            return false;
        }
        for (int i = 0; i < term.length(); i++) {
            char c = term.charAt(i);
            if (c < 0x80 && Character.isLetterOrDigit(c)) {
                return true;
            }
        }
        return false;
    }

    /** 词条的繁简体/拼音变体（大小写归一后去重）。 */
    private static List<String> searchVariants(String term) {
        return ChineseConverter.getFullSearchVariants(term.toLowerCase(Locale.ROOT));
    }

    private static MusicSearchRanker.MusicFields toRankerFields(Music music) {
        return new MusicSearchRanker.MusicFields(
                music.getTitle(), music.getArtist(), music.getAlbum(),
                music.getTitlePinyin(), music.getTitlePinyinInitials(), music.getTitleWordInitials(),
                music.getArtistPinyin(), music.getArtistPinyinInitials(), music.getArtistWordInitials(),
                music.getAlbumPinyin());
    }

    /**
     * 用本地搜索索引召回候选（灰度开关 {@code search_index.enabled}）。
     *
     * <p>索引把歌名 / 歌手 / 专辑 / 歌词正文 / 拼音 / 首字母 / 读音统一建成词元，
     * 能补上 SQL LIKE 覆盖不到的拼音首字母、模糊音与歌词正文命中。
     * 命中后仍用既有排序器按元数据重新打分，与 SQL 候选保持同一尺度；
     * 元数据候选必须通过相关度检查；歌词候选由歌词范围独立查询，
     * 只对歌词范围的命中按歌词档位给分并标记 lrc。</p>
     *
     * @return 本次新增的候选数；索引未启用 / 无命中时返回 0
     */
    private int mergeIndexSearchResults(
            Connection conn, MetadataQuery metadata, List<ScoredMusic> scoredResults, boolean allowLyrics, long deadline)
            throws SQLException {
        boolean bounded = deadline != 0;
        String query = metadata.raw();
        SearchIndexService indexService = Main.getSearchIndexService();
        if (indexService == null || !indexService.enabled()) {
            return 0;
        }

        Set<Integer> seenIds = new HashSet<>();
        List<Integer> metadataIds = new ArrayList<>();
        for (SearchSession.SearchHit hit : bounded
                ? indexService.supplement(query, MAX_INDEX_HITS, SearchScope.METADATA, deadline)
                : indexService.searchMetadata(query, MAX_INDEX_HITS, 1)) {
            int id = parseTrackId(hit.trackId());
            if (id > 0 && seenIds.add(id)) {
                metadataIds.add(id);
            }
        }

        Set<Integer> existingIds = new HashSet<>();
        for (ScoredMusic scored : scoredResults) {
            existingIds.add(scored.music.getId());
        }

        int lyricsScore = calculateLyricsMatchScore(query);

        int added = 0;
        if (!metadataIds.isEmpty()) {
            Map<Integer, Music> hitMusicById = fetchMusicByIdsWithPinyin(conn, metadataIds);
            for (Integer id : metadataIds) {
                if (existingIds.contains(id)) {
                    continue;
                }
                Music music = hitMusicById.get(id);
                if (music == null) {
                    continue;
                }
                MetadataMatch match = metadata.match(toRankerFields(music));
                if (match.score() <= 0) {
                    continue;
                }
                if (match.exactTitle()) {
                    // SQL 未召回的完整标题也应阻止歌词兜底，仍要收完其余同名曲目。
                    allowLyrics = false;
                }
                scoredResults.add(new ScoredMusic(music, match.score()));
                existingIds.add(id);
                added++;
            }
        }

        if (!allowLyrics) {
            return added;
        }

        List<Integer> lyricIds = new ArrayList<>();
        seenIds.clear();
        for (SearchSession.SearchHit hit : bounded
                ? indexService.supplement(query, MAX_INDEX_HITS, SearchScope.LYRICS, deadline)
                : indexService.searchLyrics(query, MAX_INDEX_HITS, 1)) {
            int id = parseTrackId(hit.trackId());
            if (id > 0 && seenIds.add(id) && !existingIds.contains(id)) {
                lyricIds.add(id);
            }
        }
        if (lyricIds.isEmpty()) {
            return added;
        }

        Map<Integer, Music> lyricMusicById = fetchMusicByIdsWithPinyin(conn, lyricIds);
        for (Integer id : lyricIds) {
            Music music = lyricMusicById.get(id);
            if (music == null) {
                continue;
            }
            music.setLrc(true);
            scoredResults.add(new ScoredMusic(music, lyricsScore));
            existingIds.add(id);
            added++;
        }
        return added;
    }

    /** 索引里的曲目标识就是 music.id 的字符串形式。 */
    private static int parseTrackId(String trackId) {
        if (trackId == null || trackId.isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(trackId);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 按 ID 批量取回曲目（含预计算拼音列），供索引召回后重新打分。 */
    private Map<Integer, Music> fetchMusicByIdsWithPinyin(Connection conn, List<Integer> ids) throws SQLException {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }

        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                placeholders.append(',');
            }
            placeholders.append('?');
        }

        String sql = "SELECT " + MUSIC_SEARCH_COLUMNS + " FROM music WHERE id IN (" + placeholders + ")";
        Map<Integer, Music> byId = new HashMap<>();
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (int i = 0; i < ids.size(); i++) {
                stmt.setInt(i + 1, ids.get(i));
            }
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    Music music = mapMusicRow(rs);
                    applyPinyinColumns(music, rs);
                    byId.put(music.getId(), music);
                }
            }
        }
        return byId;
    }

    static boolean shouldSearchLyricsForQuery(String query, int topMetadataScore, boolean hasMetadataResults) {
        if (query == null || query.isBlank()) {
            return false;
        }
        if (topMetadataScore >= STRONG_METADATA_SCORE) {
            return false;
        }

        QueryTextStats stats = analyzeQueryText(query);
        if (stats.letterOrDigitCount == 0 || stats.digitCount == stats.letterOrDigitCount) {
            return false;
        }

        if (stats.cjkCount > 0) {
            return stats.cjkCount > 6;
        }

        if (stats.latinWordCount > 0) {
            if (stats.latinWordCount <= 2) {
                return false;
            }
            int minLetters = stats.latinWordCount >= 4 ? 10 : 12;
            return stats.meaningfulLatinWordCount >= 2 && stats.latinLetterCount >= minLetters;
        }

        return stats.wordLikeTokenCount >= 2 && stats.letterOrDigitCount >= 8;
    }

    private static int calculateLyricsMatchScore(String query) {
        QueryTextStats stats = analyzeQueryText(query);
        if (stats.cjkCount >= 8 || stats.meaningfulLatinWordCount >= 4) {
            return 45;
        }
        if (stats.cjkCount >= 5 || stats.meaningfulLatinWordCount >= 3) {
            return 35;
        }
        return 25;
    }

    private static QueryTextStats analyzeQueryText(String query) {
        String normalized = com.neko.music.util.ChineseConverter.toSimplified(query)
                .toLowerCase(Locale.ROOT);
        int cjkCount = 0;
        int latinLetterCount = 0;
        int digitCount = 0;
        int letterOrDigitCount = 0;
        int wordLikeTokenCount = 0;
        int latinWordCount = 0;
        int meaningfulLatinWordCount = 0;
        Set<String> seenMeaningfulLatinWords = new HashSet<>();
        StringBuilder token = new StringBuilder();
        Character.UnicodeScript tokenScript = null;

        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            if (isCjkCodePoint(cp)) {
                cjkCount++;
            }
            if (Character.isDigit(cp)) {
                digitCount++;
            }
            if (Character.isLetterOrDigit(cp)) {
                letterOrDigitCount++;
            }

            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            if (Character.isLetter(cp)) {
                if (script == Character.UnicodeScript.LATIN) {
                    latinLetterCount++;
                }
                if (token.length() > 0 && tokenScript != script) {
                    TokenStats tokenStats = countToken(token.toString(), tokenScript);
                    wordLikeTokenCount += tokenStats.wordLikeTokenCount;
                    latinWordCount += tokenStats.latinWordCount;
                    meaningfulLatinWordCount += addMeaningfulLatinWord(
                            tokenStats.meaningfulLatinWord, seenMeaningfulLatinWords);
                    token.setLength(0);
                }
                token.appendCodePoint(cp);
                tokenScript = script;
            } else {
                if (token.length() > 0) {
                    TokenStats tokenStats = countToken(token.toString(), tokenScript);
                    wordLikeTokenCount += tokenStats.wordLikeTokenCount;
                    latinWordCount += tokenStats.latinWordCount;
                    meaningfulLatinWordCount += addMeaningfulLatinWord(
                            tokenStats.meaningfulLatinWord, seenMeaningfulLatinWords);
                    token.setLength(0);
                    tokenScript = null;
                }
            }
            i += Character.charCount(cp);
        }

        if (token.length() > 0) {
            TokenStats tokenStats = countToken(token.toString(), tokenScript);
            wordLikeTokenCount += tokenStats.wordLikeTokenCount;
            latinWordCount += tokenStats.latinWordCount;
            meaningfulLatinWordCount += addMeaningfulLatinWord(
                    tokenStats.meaningfulLatinWord, seenMeaningfulLatinWords);
        }

        return new QueryTextStats(cjkCount, latinLetterCount, digitCount, letterOrDigitCount,
                wordLikeTokenCount, latinWordCount, meaningfulLatinWordCount);
    }

    private static int addMeaningfulLatinWord(String word, Set<String> seen) {
        if (word == null || word.isBlank() || !seen.add(word)) {
            return 0;
        }
        return 1;
    }

    private static TokenStats countToken(String token, Character.UnicodeScript script) {
        if (token == null || token.isBlank()) {
            return new TokenStats(0, 0, null);
        }
        if (script == Character.UnicodeScript.LATIN) {
            String lower = token.toLowerCase(Locale.ROOT);
            boolean meaningful = lower.length() >= 3 && !MusicSearchRanker.isLowInformationTerm(lower);
            return new TokenStats(1, 1, meaningful ? lower : null);
        }
        return new TokenStats(1, 0, null);
    }

    private static boolean isCjkCodePoint(int cp) {
        Character.UnicodeScript script = Character.UnicodeScript.of(cp);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL;
    }

    private static Music toSearchMusic(AdminMusicIngestService.IngestedMusic row) {
        Music music = new Music();
        music.setId(row.id());
        music.setTitle(row.title());
        music.setArtist(row.artist());
        music.setAlbum(row.album());
        music.setDuration(row.duration());
        music.setUploadUserId(row.uploadUserId());
        music.setCreatedAt(row.createdAt());
        music.setMaxQuality(row.maxQuality());
        music.setCoverPath(MusicAssetLocator.coverApiUrl(row.id()));
        music.setPlayable(true);
        return music;
    }

    /** 读取 music 行的公共字段（不含预计算拼音列）。 */
    /**
     * 查询串是不是「歌曲 ID」。
     *
     * <p>只在整串都是 ASCII 数字时才认，并且要求首位不为 0：带空格、连字符、字母，或者
     * {@code 007}、全角数字这类写法一律交回模糊搜索，否则「专辑叫 1989」「歌名是 24」这类
     * 正常搜索会被一个恰好存在的 ID 抢走。</p>
     *
     * @return 合法 ID；不是纯数字 / 越界 / 为 0 时返回 {@link Optional#empty()}
     */
    static Optional<Integer> parseMusicId(String query) {
        if (query == null) {
            return Optional.empty();
        }
        String trimmed = query.trim();
        if (trimmed.isEmpty() || trimmed.length() > 9 || trimmed.charAt(0) == '0') {
            return Optional.empty();
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < '0' || c > '9') {
                return Optional.empty();
            }
        }
        try {
            return Optional.of(Integer.parseInt(trimmed));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** 按 ID 取一首曲目；不存在返回 null。列与模糊搜索一致，保证返回结构（含 maxQuality）同形。 */
    private static Music findMusicById(Connection conn, int musicId) throws SQLException {
        String sql = "SELECT " + MUSIC_BASE_COLUMNS + " FROM music WHERE id = ?";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, musicId);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? mapMusicRow(rs) : null;
            }
        }
    }

    private static Music mapMusicRow(ResultSet rs) throws SQLException {
        Music music = new Music();
        music.setId(rs.getInt("id"));
        music.setTitle(rs.getString("title") != null ? rs.getString("title") : "");
        music.setArtist(rs.getString("artist") != null ? rs.getString("artist") : "");
        music.setAlbum(rs.getString("album") != null ? rs.getString("album") : "");
        music.setDuration(rs.getInt("duration"));
        music.setUploadUserId(rs.getInt("upload_user_id"));
        music.setCreatedAt(rs.getTimestamp("created_at") != null ? rs.getTimestamp("created_at").toString() : "");
        music.setMaxQuality(rs.getString("max_quality"));
        music.setCoverPath(MusicAssetLocator.coverApiUrl(music.getId()));
        music.setPlayable(rs.getBoolean("playable"));
        return music;
    }

    /** 管理员及以上或 TEST 角色不受曲目禁播限制；playable 反映当前调用者实际能否播放。 */
    private static void applyEffectivePlayability(List<Music> results, boolean playbackExempt) {
        if (!playbackExempt || results == null || results.isEmpty()) {
            return;
        }
        for (Music music : results) {
            if (music != null) {
                music.setPlayable(true);
            }
        }
    }

    /** 读取查询侧需要用到的预计算拼音列（不返回给客户端）。 */
    private static void applyPinyinColumns(Music music, ResultSet rs) throws SQLException {
        music.setTitlePinyin(rs.getString("title_pinyin"));
        music.setTitlePinyinInitials(rs.getString("title_pinyin_initials"));
        music.setTitleWordInitials(rs.getString("title_word_initials"));
        music.setArtistPinyin(rs.getString("artist_pinyin"));
        music.setArtistPinyinInitials(rs.getString("artist_pinyin_initials"));
        music.setArtistWordInitials(rs.getString("artist_word_initials"));
        music.setAlbumPinyin(rs.getString("album_pinyin"));
    }

    // 辅助类：带分数的音乐
    private static class ScoredMusic {
        final Music music;
        int score;
        ScoredMusic(Music music, int score) {
            this.music = music;
            this.score = score;
        }
    }

    private record QueryTextStats(
            int cjkCount,
            int latinLetterCount,
            int digitCount,
            int letterOrDigitCount,
            int wordLikeTokenCount,
            int latinWordCount,
            int meaningfulLatinWordCount
    ) {
    }

    private record TokenStats(int wordLikeTokenCount, int latinWordCount, String meaningfulLatinWord) {
    }

    // 搜索请求（Jackson 反序列化，只读）
    private record SearchRequest(String query, List<SearchItem> items, String view,
                                 Integer cursor, String artist, List<Integer> skip) {
    }

    private record SearchItem(String title, String artist) {
    }

    // 内部类：音乐对象（含拼音列）
    private static class Music {
        private int id;
        private String title;
        private String artist;
        private String album;
        private int duration;
        private int uploadUserId;
        private String createdAt;
        private String coverPath;
        /** 该曲最高音质（standard/hq/sq/hires/dolby），与 /api/music/info 的 maxQuality 同义；未探测过为 null。 */
        private String maxQuality;
        /** 当前请求身份下是否可播放；管理员及以上角色对禁播曲目也返回 true。 */
        private boolean playable = true;
        // 预计算拼音列
        private String titlePinyin;
        private String titlePinyinInitials;
        private String titleWordInitials;
        private String artistPinyin;
        private String artistPinyinInitials;
        private String artistWordInitials;
        private String albumPinyin;
        /** 是否由本次歌词正文搜索命中。 */
        private boolean lrc = false;
        @JsonIgnore private int tier;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        public String matchKind;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        public String excerpt;

        public int getId() { return id; }
        public void setId(int id) { this.id = id; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getArtist() { return artist; }
        public void setArtist(String artist) { this.artist = artist; }
        public String getAlbum() { return album; }
        public void setAlbum(String album) { this.album = album; }
        public int getDuration() { return duration; }
        public void setDuration(int duration) { this.duration = duration; }
        public int getUploadUserId() { return uploadUserId; }
        public void setUploadUserId(int uploadUserId) { this.uploadUserId = uploadUserId; }
        public String getCreatedAt() { return createdAt; }
        public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }
        public String getCoverPath() { return coverPath; }
        public void setCoverPath(String coverPath) { this.coverPath = coverPath; }
        public String getMaxQuality() { return maxQuality; }
        public void setMaxQuality(String maxQuality) { this.maxQuality = maxQuality; }
        public boolean getPlayable() { return playable; }
        public void setPlayable(boolean playable) { this.playable = playable; }
        public boolean getLrc() { return lrc; }
        public void setLrc(boolean lrc) { this.lrc = lrc; }
        @JsonIgnore
        public String getTitlePinyin() { return titlePinyin; }
        public void setTitlePinyin(String titlePinyin) { this.titlePinyin = titlePinyin; }
        @JsonIgnore
        public String getTitlePinyinInitials() { return titlePinyinInitials; }
        public void setTitlePinyinInitials(String titlePinyinInitials) { this.titlePinyinInitials = titlePinyinInitials; }
        @JsonIgnore
        public String getTitleWordInitials() { return titleWordInitials; }
        public void setTitleWordInitials(String titleWordInitials) { this.titleWordInitials = titleWordInitials; }
        @JsonIgnore
        public String getArtistPinyin() { return artistPinyin; }
        public void setArtistPinyin(String artistPinyin) { this.artistPinyin = artistPinyin; }
        @JsonIgnore
        public String getArtistPinyinInitials() { return artistPinyinInitials; }
        public void setArtistPinyinInitials(String artistPinyinInitials) { this.artistPinyinInitials = artistPinyinInitials; }
        @JsonIgnore
        public String getArtistWordInitials() { return artistWordInitials; }
        public void setArtistWordInitials(String artistWordInitials) { this.artistWordInitials = artistWordInitials; }
        @JsonIgnore
        public String getAlbumPinyin() { return albumPinyin; }
        public void setAlbumPinyin(String albumPinyin) { this.albumPinyin = albumPinyin; }
    }

    private record SearchResponse(boolean success, String message, Object results) {
    }

}
