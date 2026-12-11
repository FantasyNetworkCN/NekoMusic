package com.neko.music.plugin.api;

/** Fetch 插件下载进度回调。 */
@FunctionalInterface
public interface ExternalFetchProgress {

    void onProgress(long bytesRead, long totalBytes);
}
