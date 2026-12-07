package com.neko.music.plugin.api;

/** 插件安装、加载、启用或 Hook 注册失败。 */
public class PluginException extends Exception {

    public PluginException(String message) {
        super(message);
    }

    public PluginException(String message, Throwable cause) {
        super(message, cause);
    }
}
