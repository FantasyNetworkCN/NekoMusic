package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.PluginEventBus;
import org.slf4j.Logger;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** 全进程插件事件总线；订阅按插件归属，卸载时移除。 */
public final class PluginEventBusImpl implements PluginEventBus {

    private record Subscription(String pluginId, Class<?> eventType, Consumer<Object> listener,
                                Logger logger) {
    }

    private final List<Subscription> subscriptions = new CopyOnWriteArrayList<>();

    @Override
    public <T> void subscribe(Class<T> eventType, Consumer<T> listener) {
        if (eventType == null || listener == null) {
            return;
        }
        // 调用方通过 PluginContext 拿到的是带 pluginId 的包装器。
        throw new IllegalStateException("请通过 PluginContext.events() 订阅事件");
    }

    @SuppressWarnings("unchecked")
    <T> void subscribe(String pluginId, Logger logger, Class<T> eventType, Consumer<T> listener) {
        subscriptions.add(new Subscription(pluginId, eventType,
                event -> ((Consumer<T>) listener).accept((T) event), logger));
    }

    @Override
    public void publish(Object event) {
        if (event == null) {
            return;
        }
        for (Subscription subscription : List.copyOf(subscriptions)) {
            if (!subscription.eventType().isInstance(event)) {
                continue;
            }
            try {
                subscription.listener().accept(event);
            } catch (Throwable e) {
                subscription.logger().error("插件事件处理器失败 event={}", event.getClass().getName(), e);
            }
        }
    }

    void removePlugin(String pluginId) {
        subscriptions.removeIf(subscription -> subscription.pluginId().equals(pluginId));
    }
}
