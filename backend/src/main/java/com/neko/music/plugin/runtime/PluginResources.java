package com.neko.music.plugin.runtime;

import org.slf4j.Logger;

/** 单个插件的全部可撤销资源。 */
public final class PluginResources implements AutoCloseable {

    private final String pluginId;
    private final HookRegistry hookRegistry;
    private final PluginRouteRegistry routeRegistry;
    private final PluginEventBusImpl eventBus;
    private final PluginSchedulerImpl scheduler;
    private final Logger logger;
    private final boolean ownsScheduler;

    public PluginResources(String pluginId, HookRegistry hookRegistry, PluginRouteRegistry routeRegistry,
                           PluginEventBusImpl eventBus, Logger logger) {
        this(pluginId, hookRegistry, routeRegistry, eventBus,
                new PluginSchedulerImpl(pluginId, logger), logger, true);
    }

    PluginResources(String pluginId, HookRegistry hookRegistry, PluginRouteRegistry routeRegistry,
                    PluginEventBusImpl eventBus, PluginSchedulerImpl scheduler,
                    Logger logger, boolean ownsScheduler) {
        this.pluginId = pluginId;
        this.hookRegistry = hookRegistry;
        this.routeRegistry = routeRegistry;
        this.eventBus = eventBus;
        this.scheduler = scheduler;
        this.logger = logger;
        this.ownsScheduler = ownsScheduler;
    }

    PluginRouteRegistry routeRegistry() {
        return routeRegistry;
    }

    PluginSchedulerImpl scheduler() {
        return scheduler;
    }

    @Override
    public synchronized void close() {
        if (ownsScheduler) {
            scheduler.close();
        }
        eventBus.removePlugin(pluginId);
        routeRegistry.removePlugin(pluginId);
        for (String owner : hookRegistry.removePlugin(pluginId)) {
            try {
                InstrumentationBridge.retransform(owner);
            } catch (Throwable e) {
                logger.warn("插件 {} 卸载后恢复字节码失败 {}: {}", pluginId, owner, e.getMessage());
            }
        }
    }
}
