package com.neko.music.handlers;

import com.neko.music.Main;
import com.neko.music.plugin.api.PluginRouteHandler;
import com.neko.music.plugin.runtime.PluginManager;
import com.neko.music.util.HttpResourceCache;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/** 插件自定义 HTTP 路由的统一入口：/api/plugin/&lt;插件ID&gt;/... */
public class PluginApiServlet extends ApiServlet {

    private static final Logger logger = LoggerFactory.getLogger(PluginApiServlet.class);

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        dispatch(request, response);
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        dispatch(request, response);
    }

    @Override
    protected void doPut(HttpServletRequest request, HttpServletResponse response) throws IOException {
        dispatch(request, response);
    }

    @Override
    protected void doDelete(HttpServletRequest request, HttpServletResponse response) throws IOException {
        dispatch(request, response);
    }

    @Override
    protected void doPatch(HttpServletRequest request, HttpServletResponse response) throws IOException {
        dispatch(request, response);
    }

    private void dispatch(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", HttpResourceCache.CACHE_CONTROL_NO_STORE);
        PluginManager manager = Main.getPluginManager();
        if (manager == null) {
            sendErrorResponse(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "插件系统尚未初始化");
            return;
        }
        String pathInfo = request.getPathInfo();
        if (pathInfo == null || pathInfo.isBlank() || "/".equals(pathInfo)) {
            sendErrorResponse(response, HttpServletResponse.SC_NOT_FOUND, "插件路由不存在");
            return;
        }
        String normalized = pathInfo.startsWith("/") ? pathInfo.substring(1) : pathInfo;
        int slash = normalized.indexOf('/');
        String pluginId = slash < 0 ? normalized : normalized.substring(0, slash);
        String routePath = slash < 0 ? "/" : normalized.substring(slash);
        PluginRouteHandler handler = manager.findRoute(pluginId, request.getMethod(), routePath);
        if (handler == null) {
            sendErrorResponse(response, HttpServletResponse.SC_NOT_FOUND, "插件路由不存在");
            return;
        }
        try {
            handler.handle(request, response);
        } catch (Exception e) {
            logger.error("插件路由执行失败 plugin={} path={}", pluginId, routePath, e);
            if (!response.isCommitted()) {
                sendErrorResponse(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "插件路由执行失败");
            }
        }
    }
}
