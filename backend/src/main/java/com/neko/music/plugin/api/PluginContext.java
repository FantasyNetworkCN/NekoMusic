package com.neko.music.plugin.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;

import java.nio.file.Path;
import javax.sql.DataSource;

/** 单个插件实例可用的宿主能力。 */
public interface PluginContext {

    String pluginId();

    /** 插件私有数据目录，宿主会预先创建。 */
    Path dataDirectory();

    Logger logger();

    ObjectMapper objectMapper();

    /** 主库标准 JDBC 数据源；由 NekoMusic 连接池提供，插件不得关闭。 */
    DataSource dataSource();

    PluginHooks hooks();

    PluginRoutes routes();

    PluginScheduler scheduler();

    PluginEventBus events();

    ClassLoader classLoader();

    /** 后台插件页面 / API 的宿主管理员鉴权。 */
    PluginAdmin admin();

    /** 宿主曲库入库服务。插件不得自行写 music、lyrics 或媒体目录。 */
    PluginMusicIngest musicIngest();
}
