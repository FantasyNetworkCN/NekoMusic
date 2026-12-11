package com.neko.music.plugin.api;

/** 外部歌单导入未命中站内曲库时，交由 Fetch 插件处理的一首曲目。 */
public record ExternalFetchRequest(
        String source,
        String sourceId,
        String title,
        String artist,
        String album,
        int durationMs) {
}
