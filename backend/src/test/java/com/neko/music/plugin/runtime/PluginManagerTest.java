package com.neko.music.plugin.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void installsEnablesAndHotUnloadsPlugin() throws Exception {
        Path jar = createPluginJar();
        PluginManager manager = new PluginManager(tempDir.resolve("plugins"), new ObjectMapper());
        try {
            PluginManager.PluginInfo installed = manager.install(jar, true);
            assertEquals("demo", installed.id());
            assertTrue(installed.enabled());
            assertEquals(PluginManager.Status.ENABLED, installed.status());

            Path events = tempDir.resolve("plugins").resolve("data").resolve("demo").resolve("events.log");
            assertTrue(Files.readString(events).contains("enable"));
            assertTrue(new String(manager.readAdminResource("demo", ""), StandardCharsets.UTF_8)
                    .contains("admin-page"));
            assertTrue(new String(manager.readAdminResource("demo", "app.js"), StandardCharsets.UTF_8)
                    .contains("console.log"));

            manager.disable("demo");
            String log = Files.readString(events);
            assertTrue(log.contains("disable"));
            assertTrue(log.contains("unload"));
        } finally {
            manager.shutdown();
        }
    }

    private Path createPluginJar() throws Exception {
        Path jar = tempDir.resolve("demo.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(PluginDescriptor.DESCRIPTOR_ENTRY));
            out.write("""
                    {
                      "apiVersion": 1,
                      "id": "demo",
                      "name": "Demo",
                      "version": "1.0.0",
                      "mainClass": "sampleplugin.DummyPlugin",
                      "admin": {
                        "title": "Demo",
                        "page": "web/index.html"
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();

            out.putNextEntry(new JarEntry("web/index.html"));
            out.write("<div>admin-page</div>".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new JarEntry("web/app.js"));
            out.write("console.log('ok')".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();

            String className = "sampleplugin.DummyPlugin";
            try (InputStream in = Class.forName(className).getResourceAsStream("DummyPlugin.class")) {
                out.putNextEntry(new JarEntry(className.replace('.', '/') + ".class"));
                out.write(in.readAllBytes());
                out.closeEntry();
            }
        }
        return jar;
    }
}
