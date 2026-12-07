package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.PluginException;
import com.neko.music.plugin.api.PluginRouteHandler;
import com.neko.music.plugin.api.PluginRoutes;

/** {@link PluginRoutes} 的运行时实现。 */
public final class PluginRoutesImpl implements PluginRoutes {

    private final String pluginId;
    private final PluginRouteRegistry registry;

    public PluginRoutesImpl(String pluginId, PluginRouteRegistry registry) {
        this.pluginId = pluginId;
        this.registry = registry;
    }

    @Override
    public void route(String method, String path, PluginRouteHandler handler) throws PluginException {
        try {
            registry.register(pluginId, method, path, handler);
        } catch (IllegalArgumentException e) {
            throw new PluginException(e.getMessage(), e);
        }
    }

    @Override
    public void absolute(String method, String path, PluginRouteHandler handler) throws PluginException {
        try {
            registry.registerAbsolute(pluginId, method, path, handler);
        } catch (IllegalArgumentException e) {
            throw new PluginException(e.getMessage(), e);
        }
    }
}
