package com.neko.music.util;

import com.neko.music.Main;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 从请求中提取并校验用户令牌。
 *
 * <p>支持 {@code Authorization: <token>}、{@code Authorization: Bearer <token>}
 * 以及 {@code ?token=<token>}（浏览器 EventSource 无法自定义请求头时使用）。</p>
 */
public final class RequestAuthUtil {

    /** 仅用于插件后台页面静态子资源：由管理员页面入口下发，Path 限制在单个插件 ui/ 下。 */
    private static final String PLUGIN_UI_TOKEN_COOKIE = "neko_plugin_ui_token";

    private RequestAuthUtil() {
    }

    /** 提取原始令牌，缺失时返回 null。 */
    public static String extractToken(HttpServletRequest request) {
        String raw = request.getHeader("Authorization");
        if (raw == null || raw.isBlank()) {
            raw = request.getParameter("token");
        }
        if (raw == null || raw.isBlank()) {
            raw = pluginUiTokenCookie(request);
        }
        String token = normalizeBearerToken(raw);
        return token.isEmpty() ? null : token;
    }

    private static String pluginUiTokenCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (PLUGIN_UI_TOKEN_COOKIE.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    /** 去掉可选 Bearer 前缀并 trim；空令牌返回空串。 */
    public static String normalizeBearerToken(String raw) {
        if (raw == null) {
            return "";
        }
        String token = raw.trim();
        if (token.regionMatches(true, 0, "Bearer ", 0, "Bearer ".length())) {
            token = token.substring("Bearer ".length()).trim();
        } else if (token.equalsIgnoreCase("Bearer")) {
            token = "";
        }
        return token;
    }

    /** 校验令牌并返回用户 ID，未登录或令牌无效时返回 null。 */
    public static Integer authenticate(HttpServletRequest request) {
        String token = extractToken(request);
        if (token == null) {
            return null;
        }
        return Main.getUserAuthService().validateToken(token).orElse(null);
    }
}
