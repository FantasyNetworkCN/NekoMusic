package com.neko.music.handlers;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.neko.music.Main;
import com.neko.music.plugin.api.PluginException;
import com.neko.music.plugin.runtime.PluginManager;
import com.neko.music.util.HttpResourceCache;
import com.neko.music.util.PermissionHelper;
import com.neko.music.util.RequestAuthUtil;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/**
 * 后台插件管理：列表、上传、热加载、热卸载、热重载与移除。
 *
 * <p>管理员上传插件等同于部署任意 Java 代码，这是受信任插件模型的明确边界。</p>
 */
public class AdminPluginsHandler extends ApiServlet {

    private static final Logger logger = LoggerFactory.getLogger(AdminPluginsHandler.class);
    private static final long MAX_UPLOAD_BYTES = 64L * 1024L * 1024L;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!authorize(request, response)) {
            return;
        }
        String path = request.getPathInfo();
        if (path != null && !path.isBlank() && !"/".equals(path)) {
            serveAdminPage(request, response, normalizePath(path));
            return;
        }
        try {
            PluginManager manager = requireManager();
            ObjectNode data = MAPPER.createObjectNode();
            data.set("manager", MAPPER.valueToTree(manager.info()));
            ArrayNode plugins = data.putArray("plugins");
            manager.list().forEach(plugin -> plugins.add(MAPPER.valueToTree(plugin)));
            sendResponse(response, true, "ok", data);
        } catch (PluginException e) {
            sendErrorResponse(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, e.getMessage());
        }
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws IOException, ServletException {
        if (!authorize(request, response)) {
            return;
        }
        String path = normalizePath(request.getPathInfo());
        if ("/upload".equals(path)) {
            upload(request, response);
            return;
        }
        String[] segments = segments(path);
        if (segments.length != 2) {
            sendErrorResponse(response, HttpServletResponse.SC_NOT_FOUND, "插件接口不存在");
            return;
        }
        String id = segments[0];
        String action = segments[1].toLowerCase(Locale.ROOT);
        try {
            PluginManager.PluginInfo info = switch (action) {
                case "enable" -> requireManager().enable(id);
                case "disable" -> requireManager().disable(id);
                case "reload" -> requireManager().reload(id);
                default -> null;
            };
            if (info == null) {
                sendErrorResponse(response, HttpServletResponse.SC_NOT_FOUND, "未知插件操作: " + action);
                return;
            }
            sendResponse(response, true, actionMessage(action), MAPPER.valueToTree(info));
        } catch (PluginException e) {
            sendErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        }
    }

    @Override
    protected void doDelete(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!authorize(request, response)) {
            return;
        }
        String[] segments = segments(normalizePath(request.getPathInfo()));
        if (segments.length != 1) {
            sendErrorResponse(response, HttpServletResponse.SC_NOT_FOUND, "插件接口不存在");
            return;
        }
        try {
            requireManager().delete(segments[0]);
            sendResponse(response, true, "插件已移除", MAPPER.createObjectNode());
        } catch (PluginException e) {
            sendErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        }
    }

    private void upload(HttpServletRequest request, HttpServletResponse response)
            throws IOException, ServletException {
        Part filePart = null;
        for (Part part : request.getParts()) {
            if ("file".equals(part.getName()) && part.getSubmittedFileName() != null
                    && !part.getSubmittedFileName().isBlank()) {
                filePart = part;
                break;
            }
        }
        if (filePart == null) {
            sendErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, "请选择插件 JAR 文件");
            return;
        }
        String submitted = filePart.getSubmittedFileName();
        int separator = Math.max(submitted.lastIndexOf('/'), submitted.lastIndexOf('\\'));
        submitted = separator >= 0 ? submitted.substring(separator + 1) : submitted;
        if (!submitted.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            sendErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, "只支持 .jar 插件");
            return;
        }

        Path temp = Files.createTempFile("neko-plugin-upload-", ".jar");
        try {
            long copied;
            try (InputStream in = filePart.getInputStream();
                 OutputStream out = Files.newOutputStream(temp)) {
                copied = copyLimited(in, out, MAX_UPLOAD_BYTES);
            }
            if (copied == 0) {
                sendErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, "插件文件为空");
                return;
            }
            boolean enable = !"false".equalsIgnoreCase(request.getParameter("enable"));
            PluginManager.PluginInfo info = requireManager().install(temp, enable);
            sendResponse(response, true, enable ? "插件已上传并热加载" : "插件已上传", MAPPER.valueToTree(info));
            logger.info("管理员上传插件 id={} version={} enable={}", info.id(), info.version(), enable);
        } catch (PluginException e) {
            sendErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            sendErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void serveAdminPage(HttpServletRequest request, HttpServletResponse response, String path)
            throws IOException {
        String[] segments = segments(path);
        if (segments.length < 2 || !"ui".equalsIgnoreCase(segments[1])) {
            sendErrorResponse(response, HttpServletResponse.SC_NOT_FOUND, "插件接口不存在");
            return;
        }
        String id = segments[0];
        String asset = segments.length <= 2
                ? ""
                : String.join("/", Arrays.copyOfRange(segments, 2, segments.length));
        try {
            byte[] bytes = requireManager().readAdminResource(id, asset);
            if (bytes.length > 8 * 1024 * 1024) {
                sendErrorResponse(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "插件页面资源过大");
                return;
            }
            String effective = asset.isBlank() ? "index.html" : asset;
            if (asset.isBlank()) {
                rememberUiToken(request, response, id);
            }
            response.setContentType(contentType(effective));
            response.setContentLength(bytes.length);
            response.getOutputStream().write(bytes);
        } catch (PluginException e) {
            sendErrorResponse(response, HttpServletResponse.SC_NOT_FOUND, e.getMessage());
        }
    }

    private static void rememberUiToken(HttpServletRequest request, HttpServletResponse response, String pluginId) {
        String token = RequestAuthUtil.extractToken(request);
        if (token == null || token.isBlank()) {
            return;
        }
        Cookie cookie = new Cookie("neko_plugin_ui_token", token);
        cookie.setHttpOnly(true);
        cookie.setSecure(request.isSecure()
                || "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto")));
        cookie.setPath(request.getContextPath() + "/api/admin/plugins/" + pluginId + "/ui/");
        cookie.setMaxAge(300);
        cookie.setAttribute("SameSite", "Strict");
        response.addCookie(cookie);
    }

    private boolean authorize(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", HttpResourceCache.CACHE_CONTROL_NO_STORE);
        return PermissionHelper.checkAdmin(request, response);
    }

    private static PluginManager requireManager() throws PluginException {
        PluginManager manager = Main.getPluginManager();
        if (manager == null) {
            throw new PluginException("插件系统尚未初始化");
        }
        return manager;
    }

    private static String[] segments(String path) {
        String trimmed = path;
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isBlank() ? new String[0] : trimmed.split("/");
    }

    private static String normalizePath(String path) {
        return path == null || path.isBlank() ? "/" : path;
    }

    private static String actionMessage(String action) {
        return switch (action) {
            case "enable" -> "插件已热加载";
            case "disable" -> "插件已热卸载";
            case "reload" -> "插件已热重载";
            default -> "ok";
        };
    }

    private static String contentType(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html;charset=UTF-8";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "text/javascript;charset=UTF-8";
        if (lower.endsWith(".css")) return "text/css;charset=UTF-8";
        if (lower.endsWith(".json")) return "application/json;charset=UTF-8";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    private static long copyLimited(InputStream in, OutputStream out, long maxBytes) throws IOException {
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("插件文件超过 64 MiB");
            }
            out.write(buffer, 0, read);
        }
        return total;
    }
}
