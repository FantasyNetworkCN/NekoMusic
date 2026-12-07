package com.neko.music.plugin.api;

/**
 * NekoMusic 插件生命周期。
 *
 * <p>插件运行在服务端同一个 JVM 中，拥有完整的主机权限；它不是安全沙箱。只有管理员上传并显式启用
 * 的插件才会被加载。</p>
 */
public interface NekoPlugin {

    /** 插件类实例化后调用；此时插件路由、Hook 与调度器已经可用。 */
    default void onLoad(PluginContext context) throws Exception {
    }

    /** 插件正式启用。 */
    default void onEnable() throws Exception {
    }

    /** 插件停用；应在此释放插件自己的资源。宿主随后会强制注销路由、Hook、事件与调度器。 */
    default void onDisable() throws Exception {
    }

    /** ClassLoader 关闭前调用。 */
    default void onUnload() throws Exception {
    }
}
