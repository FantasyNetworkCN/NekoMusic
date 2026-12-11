package com.neko.music.service;

import com.neko.music.plugin.api.ExternalFetchProgress;
import com.neko.music.plugin.api.ExternalFetchRequest;
import com.neko.music.plugin.api.ExternalFetchResult;

/**
 * 外部歌单导入的 Fetch 扩展点。
 *
 * <p>主站只负责歌单解析与站内匹配；未命中时调用本方法。Fetch 插件通过方法 Hook 在
 * {@code before} 阶段替换返回值，完成第三方取链、下载与宿主入库。</p>
 */
public final class ExternalFetchBridge {

    private ExternalFetchBridge() {
    }

    public static ExternalFetchResult fetch(ExternalFetchRequest request, ExternalFetchProgress progress) {
        return ExternalFetchResult.unhandled("未安装可用的 Fetch 插件");
    }
}
