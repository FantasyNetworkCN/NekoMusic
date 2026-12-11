package com.neko.music.plugin.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neko.music.plugin.api.PluginException;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/** 插件 JAR 根目录的 neko-plugin.json。 */
public record PluginDescriptor(String id, String name, String version, String mainClass,
                               String description, String author, String adminPage,
                               String adminTitle, String adminIcon) {

    public static final String DESCRIPTOR_ENTRY = "neko-plugin.json";
    private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final Pattern VERSION_PATTERN = Pattern.compile("[0-9A-Za-z._+-]{1,64}");
    private static final int MAX_DESCRIPTOR_BYTES = 64 * 1024;

    public static PluginDescriptor read(Path jarPath, ObjectMapper mapper) throws PluginException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            JarEntry entry = jar.getJarEntry(DESCRIPTOR_ENTRY);
            if (entry == null) {
                throw new PluginException("插件 JAR 缺少 " + DESCRIPTOR_ENTRY);
            }
            JsonNode root;
            try (InputStream in = jar.getInputStream(entry)) {
                byte[] bytes = in.readNBytes(MAX_DESCRIPTOR_BYTES + 1);
                if (bytes.length > MAX_DESCRIPTOR_BYTES) {
                    throw new PluginException("插件描述文件超过 64 KiB");
                }
                root = mapper.readTree(bytes);
            }
            if (root == null || !root.isObject()) {
                throw new PluginException("插件描述文件必须是 JSON 对象");
            }
            if (root.has("apiVersion") && root.path("apiVersion").asInt(1) != 1) {
                throw new PluginException("不支持的插件 API 版本: " + root.path("apiVersion").asText());
            }
            String id = text(root, "id", true);
            if (!ID_PATTERN.matcher(id).matches()) {
                throw new PluginException("插件 id 只能使用小写字母、数字、点、下划线和连字符，最长 64 字符");
            }
            String name = text(root, "name", false);
            if (name == null) {
                name = id;
            }
            String version = text(root, "version", true);
            if (!VERSION_PATTERN.matcher(version).matches()) {
                throw new PluginException("插件 version 非法");
            }
            String mainClass = text(root, "mainClass", true);
            if (mainClass.startsWith("com.neko.music.") || PluginRuntimeGuard.isReserved(mainClass)) {
                throw new PluginException("插件主类不能占用 NekoMusic 或插件运行时包名");
            }
            String description = text(root, "description", false);
            String author = text(root, "author", false);
            String adminPage = null;
            String adminTitle = "";
            String adminIcon = "";
            JsonNode admin = root.path("admin");
            if (admin.isObject()) {
                adminPage = normalizeAdminPage(text(admin, "page", true));
                adminTitle = text(admin, "title", false);
                adminIcon = text(admin, "icon", false);
                if (adminTitle == null || adminTitle.isBlank()) {
                    adminTitle = name;
                }
                if (adminIcon == null) {
                    adminIcon = "";
                }
            } else if (!admin.isMissingNode() && !admin.isNull()) {
                throw new PluginException("插件描述字段 admin 必须是对象");
            }
            return new PluginDescriptor(id, name, version, mainClass,
                    description == null ? "" : description,
                    author == null ? "" : author, adminPage,
                    adminTitle == null ? "" : adminTitle.trim(),
                    adminIcon == null ? "" : adminIcon.trim());
        } catch (PluginException e) {
            throw e;
        } catch (Exception e) {
            throw new PluginException("读取插件描述失败: " + e.getMessage(), e);
        }
    }

    private static String text(JsonNode root, String field, boolean required) throws PluginException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            if (required) {
                throw new PluginException("插件描述缺少字段: " + field);
            }
            return null;
        }
        String value = node.asText("").trim();
        if (required && value.isEmpty()) {
            throw new PluginException("插件描述字段不能为空: " + field);
        }
        return value;
    }

    private static String normalizeAdminPage(String raw) throws PluginException {
        String value = raw.replace('\\', '/').trim();
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        if (value.isEmpty() || value.contains("..") || value.indexOf('\0') >= 0
                || (!value.endsWith(".html") && !value.endsWith(".htm"))) {
            throw new PluginException("插件 admin.page 必须是 JAR 内的 HTML 相对路径");
        }
        return value;
    }
}
