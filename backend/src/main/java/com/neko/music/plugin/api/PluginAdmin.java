package com.neko.music.plugin.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 插件后台接口的宿主鉴权能力。
 *
 * <p>插件设置页与后台 API 必须通过本接口校验管理员身份，不允许自行解析或信任前端传入的角色。</p>
 */
public interface PluginAdmin {

    /**
     * 校验管理员令牌；未通过时由宿主写出 401/403 响应。
     *
     * @return 通过校验返回 {@code true}，否则返回 {@code false}
     */
    boolean requireAdmin(HttpServletRequest request, HttpServletResponse response);

    /** 当前管理员 ID；无有效管理员令牌时返回 {@code null}。 */
    Integer adminUserId(HttpServletRequest request);

    /** 当前管理员用户名；无有效管理员令牌时返回空串。 */
    String adminUsername(HttpServletRequest request);
}
