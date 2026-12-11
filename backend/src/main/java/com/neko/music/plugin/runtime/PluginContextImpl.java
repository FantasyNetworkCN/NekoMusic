package com.neko.music.plugin.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.neko.music.plugin.api.PluginContext;
import com.neko.music.plugin.api.PluginAdmin;
import com.neko.music.plugin.api.PluginEventBus;
import com.neko.music.plugin.api.PluginHooks;
import com.neko.music.plugin.api.PluginMusicIngest;
import com.neko.music.plugin.api.PluginRoutes;
import com.neko.music.plugin.api.PluginScheduler;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sql.DataSource;
import com.neko.music.Main;

final class PluginContextImpl implements PluginContext {

    private final String pluginId;
    private final Path dataDirectory;
    private final Logger logger;
    private final ObjectMapper objectMapper;
    private final DataSource dataSource;
    private final ClassLoader classLoader;
    private final PluginHooks hooks;
    private final PluginRoutes routes;
    private final PluginScheduler scheduler;
    private final PluginEventBus events;
    private final PluginAdmin admin;
    private final PluginMusicIngest musicIngest;

    PluginContextImpl(String pluginId, Path dataDirectory, Logger logger, ObjectMapper objectMapper,
                      DataSource dataSource, ClassLoader classLoader, PluginResources resources,
                      PluginEventBusImpl eventBus) {
        this.pluginId = pluginId;
        this.dataDirectory = dataDirectory;
        this.logger = logger;
        this.objectMapper = objectMapper;
        this.dataSource = dataSource;
        this.classLoader = classLoader;
        this.hooks = new PluginHooksImpl(pluginId, HookRegistry.global());
        this.routes = new PluginRoutesImpl(pluginId, resources.routeRegistry());
        this.scheduler = resources.scheduler();
        this.events = new PluginEventBusView(pluginId, logger, eventBus);
        this.admin = new PluginAdminImpl();
        this.musicIngest = new PluginMusicIngestImpl(Main.getAdminMusicIngestService(), dataDirectory, logger);
        try {
            Files.createDirectories(dataDirectory);
        } catch (IOException e) {
            throw new IllegalStateException("创建插件数据目录失败: " + dataDirectory, e);
        }
    }

    @Override
    public String pluginId() {
        return pluginId;
    }

    @Override
    public Path dataDirectory() {
        return dataDirectory;
    }

    @Override
    public Logger logger() {
        return logger;
    }

    @Override
    public ObjectMapper objectMapper() {
        return objectMapper;
    }

    @Override
    public DataSource dataSource() {
        if (dataSource == null) {
            throw new IllegalStateException("插件数据库连接池尚未初始化");
        }
        return dataSource;
    }

    @Override
    public PluginHooks hooks() {
        return hooks;
    }

    @Override
    public PluginRoutes routes() {
        return routes;
    }

    @Override
    public PluginScheduler scheduler() {
        return scheduler;
    }

    @Override
    public PluginEventBus events() {
        return events;
    }

    @Override
    public ClassLoader classLoader() {
        return classLoader;
    }

    @Override
    public PluginAdmin admin() {
        return admin;
    }

    @Override
    public PluginMusicIngest musicIngest() {
        return musicIngest;
    }
}
