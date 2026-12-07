package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.PluginEventBus;
import org.slf4j.Logger;

import java.util.function.Consumer;

/** 绑定到某个插件的 EventBus 视图。 */
final class PluginEventBusView implements PluginEventBus {

    private final String pluginId;
    private final Logger logger;
    private final PluginEventBusImpl bus;

    PluginEventBusView(String pluginId, Logger logger, PluginEventBusImpl bus) {
        this.pluginId = pluginId;
        this.logger = logger;
        this.bus = bus;
    }

    @Override
    public <T> void subscribe(Class<T> eventType, Consumer<T> listener) {
        bus.subscribe(pluginId, logger, eventType, listener);
    }

    @Override
    public void publish(Object event) {
        bus.publish(event);
    }
}
