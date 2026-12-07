package com.neko.music.plugin.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;

import java.nio.file.Path;

/** 单个插件实例可用的宿主能力。 */
public interface PluginContext {

    String pluginId();

    /** 插件私有数据目录，宿主会预先创建。 */
    Path dataDirectory();

    Logger logger();

    ObjectMapper objectMapper();

    PluginHooks hooks();

    PluginRoutes routes();

    PluginScheduler scheduler();

    PluginEventBus events();

    ClassLoader classLoader();
}
