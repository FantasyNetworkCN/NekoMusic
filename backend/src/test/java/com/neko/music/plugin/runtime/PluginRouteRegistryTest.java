package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.PluginException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PluginRouteRegistryTest {

    @Test
    void registersAndRemovesAbsoluteRoutes() throws Exception {
        PluginRouteRegistry registry = new PluginRouteRegistry();
        var handler = (com.neko.music.plugin.api.PluginRouteHandler) (request, response) -> {
        };

        registry.registerAbsolute("demo", "GET", "/api/ad", handler);
        assertNotNull(registry.findAbsolute("GET", "/api/ad"));
        assertNull(registry.findAbsolute("POST", "/api/ad"));
        assertEquals(1, registry.count("demo"));

        registry.removePlugin("demo");
        assertNull(registry.findAbsolute("GET", "/api/ad"));
        assertEquals(0, registry.count("demo"));
    }

    @Test
    void rejectsReservedAndDuplicateAbsoluteRoutes() throws Exception {
        PluginRouteRegistry registry = new PluginRouteRegistry();
        var handler = (com.neko.music.plugin.api.PluginRouteHandler) (request, response) -> {
        };

        assertThrows(PluginException.class,
                () -> registry.registerAbsolute("demo", "GET", "/api/admin/plugins", handler));

        registry.registerAbsolute("demo", "GET", "/api/ad", handler);
        assertThrows(PluginException.class,
                () -> registry.registerAbsolute("other", "GET", "/api/ad", handler));
    }
}
