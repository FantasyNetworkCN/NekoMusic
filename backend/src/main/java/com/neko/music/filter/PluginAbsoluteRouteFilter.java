package com.neko.music.filter;

import com.neko.music.Main;
import com.neko.music.plugin.api.PluginRouteHandler;
import com.neko.music.plugin.runtime.PluginManager;
import com.neko.music.util.HttpResourceCache;
import com.neko.music.util.RequestPath;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/** 插件绝对路由分派：只有命中已注册路径时才接管请求，否则原样交给后续过滤器/Servlet。 */
public class PluginAbsoluteRouteFilter implements Filter {

    private static final Logger logger = LoggerFactory.getLogger(PluginAbsoluteRouteFilter.class);

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest httpRequest)
                || !(response instanceof HttpServletResponse httpResponse)
                || httpRequest.getDispatcherType() != DispatcherType.REQUEST) {
            chain.doFilter(request, response);
            return;
        }
        PluginManager manager = Main.getPluginManager();
        if (manager == null) {
            chain.doFilter(request, response);
            return;
        }
        PluginRouteHandler handler = manager.findAbsoluteRoute(
                httpRequest.getMethod(), RequestPath.of(httpRequest));
        if (handler == null) {
            chain.doFilter(request, response);
            return;
        }

        httpResponse.setHeader("Cache-Control", HttpResourceCache.CACHE_CONTROL_NO_STORE);
        try {
            handler.handle(httpRequest, httpResponse);
        } catch (Exception e) {
            logger.error("插件绝对路由执行失败 {} {}", httpRequest.getMethod(),
                    RequestPath.of(httpRequest), e);
            if (!httpResponse.isCommitted()) {
                httpResponse.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                httpResponse.setContentType("application/json;charset=UTF-8");
                httpResponse.getWriter().write("{\"success\":false,\"message\":\"插件路由执行失败\"}");
            }
        }
    }
}
