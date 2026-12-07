package com.neko.music.plugin.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@FunctionalInterface
public interface PluginRouteHandler {

    void handle(HttpServletRequest request, HttpServletResponse response) throws Exception;
}
