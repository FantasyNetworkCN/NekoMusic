package com.neko.music.plugin.api;

import java.util.function.Consumer;

/** 插件事件总线。插件卸载时其订阅会自动移除。 */
public interface PluginEventBus {

    <T> void subscribe(Class<T> eventType, Consumer<T> listener);

    void publish(Object event);
}
