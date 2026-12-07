package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.PluginException;
import com.neko.music.plugin.api.PluginRouteHandler;

import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 插件 HTTP 路由表；所有路由都挂在 /api/plugin/<插件ID>/ 下。 */
public final class PluginRouteRegistry {

    private record Route(String pluginId, String path, PluginRouteHandler handler) {
    }

    private final Map<String, Route> routes = new ConcurrentHashMap<>();
    private final Map<String, Route> absoluteRoutes = new ConcurrentHashMap<>();

    private static final List<String> RESERVED_ABSOLUTE_PATHS = List.of(
            "/api/admin",
            "/api/plugin",
            "/sso",
            "/update"
    );

    public void register(String pluginId, String method, String path, PluginRouteHandler handler)
            throws PluginException {
        String normalizedMethod = method == null ? "" : method.trim().toUpperCase(Locale.ROOT);
        if (normalizedMethod.isEmpty() || handler == null) {
            throw new PluginException("路由方法或处理器为空");
        }
        String normalizedPath = normalizePath(path);
        String key = normalizedMethod + " " + normalizedPath;
        Route route = new Route(pluginId, normalizedPath, handler);
        Route previous = routes.putIfAbsent(key, route);
        if (previous != null) {
            throw new PluginException("路由已被占用: " + normalizedMethod + " " + normalizedPath);
        }
    }

    public void registerAbsolute(String pluginId, String method, String path, PluginRouteHandler handler)
            throws PluginException {
        String normalizedMethod = method == null ? "" : method.trim().toUpperCase(Locale.ROOT);
        if (normalizedMethod.isEmpty() || handler == null) {
            throw new PluginException("路由方法或处理器为空");
        }
        String normalizedPath = normalizePath(path);
        for (String reserved : RESERVED_ABSOLUTE_PATHS) {
            if (normalizedPath.equals(reserved) || normalizedPath.startsWith(reserved + "/")) {
                throw new PluginException("绝对路由不能覆盖保留路径: " + normalizedPath);
            }
        }
        String key = normalizedMethod + " " + normalizedPath;
        Route route = new Route(pluginId, normalizedPath, handler);
        Route previous = absoluteRoutes.putIfAbsent(key, route);
        if (previous != null) {
            throw new PluginException("绝对路由已被占用: " + normalizedMethod + " " + normalizedPath);
        }
    }

    public PluginRouteHandler find(String pluginId, String method, String path) {
        String normalizedMethod = method == null ? "" : method.toUpperCase(Locale.ROOT);
        String normalizedPath;
        try {
            normalizedPath = normalizePath(path);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Route route = routes.get(normalizedMethod + " " + normalizedPath);
        if (route == null || !route.pluginId().equals(pluginId)) {
            return null;
        }
        return route.handler();
    }

    public PluginRouteHandler findAbsolute(String method, String path) {
        String normalizedMethod = method == null ? "" : method.toUpperCase(Locale.ROOT);
        String normalizedPath;
        try {
            normalizedPath = normalizePath(path);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Route route = absoluteRoutes.get(normalizedMethod + " " + normalizedPath);
        return route == null ? null : route.handler();
    }

    public int count(String pluginId) {
        int count = 0;
        for (Route route : routes.values()) {
            if (route.pluginId().equals(pluginId)) {
                count++;
            }
        }
        for (Route route : absoluteRoutes.values()) {
            if (route.pluginId().equals(pluginId)) {
                count++;
            }
        }
        return count;
    }

    public void removePlugin(String pluginId) {
        routes.entrySet().removeIf(entry -> entry.getValue().pluginId().equals(pluginId));
        absoluteRoutes.entrySet().removeIf(entry -> entry.getValue().pluginId().equals(pluginId));
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "/";
        }
        String normalized = path.trim();
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        while (normalized.contains("//")) {
            normalized = normalized.replace("//", "/");
        }
        if (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.contains("..") || normalized.contains("?") || normalized.contains("#")) {
            throw new IllegalArgumentException("插件路由路径非法: " + path);
        }
        return normalized;
    }
}
