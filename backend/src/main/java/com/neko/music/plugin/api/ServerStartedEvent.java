package com.neko.music.plugin.api;

import java.time.Instant;

/** 服务端 HTTP 端口开始监听后发布。 */
public record ServerStartedEvent(Instant startedAt) {
}
