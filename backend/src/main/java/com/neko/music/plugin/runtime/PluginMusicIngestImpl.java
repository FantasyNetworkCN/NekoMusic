package com.neko.music.plugin.runtime;

import com.neko.music.Main;
import com.neko.music.plugin.api.PluginMusicIngest;
import com.neko.music.service.AdminMusicIngestService;
import com.neko.music.service.SearchIndexService;
import com.neko.music.util.NekoLyrics;
import com.neko.music.util.RuntimeDiskGuard;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** 通过宿主现有管理员入库流程完成插件下载内容入库。 */
final class PluginMusicIngestImpl implements PluginMusicIngest {

    private final AdminMusicIngestService ingestService;
    private final Path dataDirectory;
    private final Logger logger;

    PluginMusicIngestImpl(AdminMusicIngestService ingestService, Path dataDirectory, Logger logger) {
        this.ingestService = ingestService;
        this.dataDirectory = dataDirectory;
        this.logger = logger;
    }

    @Override
    public Optional<Result> ingest(Request request) throws Exception {
        if (request == null || request.audioFile() == null) {
            throw new IllegalArgumentException("入库请求缺少音频文件");
        }
        Files.createDirectories(dataDirectory);
        Path lyricsFile = Files.createTempFile(dataDirectory, "plugin-lyrics-", ".lrc");
        try {
            String lyrics = request.lyricsContent() == null ? "" : request.lyricsContent();
            boolean rich = NekoLyrics.FORMAT.equalsIgnoreCase(request.lyricsFormat());
            String plainLyrics = plainLyricsForValidation(request.lyricsFormat(), lyrics);
            Files.writeString(lyricsFile, plainLyrics, StandardCharsets.UTF_8);

            Optional<AdminMusicIngestService.IngestedMusic> duplicate =
                    ingestService.findSameTitleDuplicate(request.title(), request.artist(), request.album());
            if (duplicate.isPresent()) {
                AdminMusicIngestService.IngestedMusic row = duplicate.get();
                return Optional.of(toResult(row, true));
            }

            Optional<AdminMusicIngestService.IngestedMusic> ingested =
                    ingestService.ingestFromTempFiles(
                            request.audioFile(),
                            request.coverFile(),
                            lyricsFile,
                            request.title(),
                            request.artist(),
                            request.album(),
                            request.language(),
                            request.tags(),
                            request.durationSeconds(),
                            request.uploadUserId(),
                            request.exactTitleOnly());
            if (ingested.isEmpty()) {
                return Optional.empty();
            }

            AdminMusicIngestService.IngestedMusic row = ingested.get();
            if (rich
                    && !lyrics.isBlank()
                    && Main.getLyricsDatabaseManager().upsert(row.id(), lyrics, NekoLyrics.FORMAT)) {
                SearchIndexService.notifyMusicChanged(row.id());
            }
            return Optional.of(toResult(row, false));
        } finally {
            Files.deleteIfExists(lyricsFile);
        }
    }

    @Override
    public boolean hasCapacity() {
        return RuntimeDiskGuard.hasSufficientSpaceForMusicWrites();
    }

    private static Result toResult(AdminMusicIngestService.IngestedMusic row, boolean existed) {
        return new Result(row.id(), row.title(), row.artist(), row.album(), row.duration(),
                row.createdAt(), existed);
    }

    static String plainLyricsForValidation(String format, String content) {
        String lyrics = content == null ? "" : content;
        String plain = NekoLyrics.FORMAT.equalsIgnoreCase(format)
                ? NekoLyrics.deserialize(lyrics).map(NekoLyrics::toLrc).orElse("")
                : lyrics;
        return plain.isBlank() ? "[00:00.00]暂无歌词\n" : plain;
    }
}
