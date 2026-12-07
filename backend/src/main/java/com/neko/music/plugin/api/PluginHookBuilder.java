package com.neko.music.plugin.api;

/** 方法 Hook 的链式构建器。 */
public interface PluginHookBuilder {

    /** Hook 该名称的全部重载。 */
    PluginHookBuilder method(String methodName);

    /** Hook 指定参数签名的单个方法；参数类型必须与目标方法声明一致。 */
    PluginHookBuilder method(String methodName, Class<?>... parameterTypes);

    PluginHookBuilder priority(int priority);

    PluginHookBuilder before(BeforeHandler handler);

    PluginHookBuilder after(AfterHandler handler);

    PluginHookBuilder error(ErrorHandler handler);

    HookRegistration install() throws PluginException;
}
