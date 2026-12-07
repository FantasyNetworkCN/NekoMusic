package com.neko.music.plugin.api;

/**
 * 插件 HTTP 路由。
 *
 * <p>注册 {@code "/hello"} 后，实际地址为 {@code /api/plugin/<插件ID>/hello}。插件卸载时路由会
 * 自动移除。</p>
 */
public interface PluginRoutes {

    void route(String method, String path, PluginRouteHandler handler) throws PluginException;

    /**
     * 注册一个绝对路径路由，例如 {@code "/api/ad"}。
     *
     * <p>绝对路由由宿主的全局插件路由过滤器匹配，不需要修改 Jetty ServletContext。插件卸载时自动
     * 移除。后台管理、插件管理、SSO 与安装包分发路径为保留路径，禁止覆盖。</p>
     */
    void absolute(String method, String path, PluginRouteHandler handler) throws PluginException;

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

    default void getAbsolute(String path, PluginRouteHandler handler) throws PluginException {
        absolute("GET", path, handler);
    }

    default void postAbsolute(String path, PluginRouteHandler handler) throws PluginException {
        absolute("POST", path, handler);
    }

    default void putAbsolute(String path, PluginRouteHandler handler) throws PluginException {
        absolute("PUT", path, handler);
    }

    default void deleteAbsolute(String path, PluginRouteHandler handler) throws PluginException {
        absolute("DELETE", path, handler);
    }
}
