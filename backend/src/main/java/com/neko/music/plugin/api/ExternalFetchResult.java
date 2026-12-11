package com.neko.music.plugin.api;

/**
 * Fetch 插件处理结果。
 *
 * <p>{@code handled=false} 表示没有 Fetch 插件接管，主站导入会把该曲目标记为失败；
 * {@code handled=true} 时应同时给出是否成功以及入库曲目 ID。</p>
 */
public record ExternalFetchResult(
        boolean handled,
        boolean success,
        Integer musicId,
        String title,
        String artist,
        String message) {

    public static ExternalFetchResult unhandled(String message) {
        return new ExternalFetchResult(false, false, null, "", "", message);
    }

    public static ExternalFetchResult success(int musicId, String title, String artist) {
        return new ExternalFetchResult(true, true, musicId, title, artist, "");
    }

    public static ExternalFetchResult failure(String message) {
        return new ExternalFetchResult(true, false, null, "", "", message);
    }
}
