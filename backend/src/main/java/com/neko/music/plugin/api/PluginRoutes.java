package com.neko.music.plugin.api;

/**
 * 插件 HTTP 路由。
 *
 * <p>注册 {@code "/hello"} 后，实际地址为 {@code /api/plugin/<插件ID>/hello}。插件卸载时路由会
 * 自动移除。</p>
 */
public interface PluginRoutes {

    void route(String method, String path, PluginRouteHandler handler) throws PluginException;

    default void get(String path, PluginRouteHandler handler) throws PluginException {
        route("GET", path, handler);
    }

    default void post(String path, PluginRouteHandler handler) throws PluginException {
        route("POST", path, handler);
    }

    default void put(String path, PluginRouteHandler handler) throws PluginException {
        route("PUT", path, handler);
    }

    default void delete(String path, PluginRouteHandler handler) throws PluginException {
        route("DELETE", path, handler);
    }
}
