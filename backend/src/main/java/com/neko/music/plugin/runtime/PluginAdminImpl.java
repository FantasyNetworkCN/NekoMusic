package com.neko.music.plugin.runtime;

import com.neko.music.model.AuthPrincipal;
import com.neko.music.plugin.api.PluginAdmin;
import com.neko.music.util.PermissionHelper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** 插件后台接口统一复用宿主管理员鉴权。 */
final class PluginAdminImpl implements PluginAdmin {

    @Override
    public boolean requireAdmin(HttpServletRequest request, HttpServletResponse response) {
        return PermissionHelper.checkAdmin(request, response);
    }

    @Override
    public Integer adminUserId(HttpServletRequest request) {
        AuthPrincipal admin = PermissionHelper.getAdminFromRequest(request);
        return admin == null ? null : admin.userId();
    }

    @Override
    public String adminUsername(HttpServletRequest request) {
        AuthPrincipal admin = PermissionHelper.getAdminFromRequest(request);
        return admin == null || admin.username() == null ? "" : admin.username();
    }
}
