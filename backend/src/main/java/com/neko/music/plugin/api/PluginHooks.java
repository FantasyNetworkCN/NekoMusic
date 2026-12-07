package com.neko.music.plugin.api;

/**
 * 方法 Hook 入口。
 *
 * <p>插件可以通过 Hook 修改任意后端方法的参数、返回值、异常，或在原方法执行前直接替换结果。
 * 不允许 Hook Java/JDK 类与插件运行时自身。</p>
 */
public interface PluginHooks {

    PluginHookBuilder target(Class<?> targetClass);

    PluginHookBuilder target(String targetClassName);
}
