package com.neko.music.plugin.api;

import java.lang.reflect.Method;

/**
 * 一次被 Hook 的方法调用。
 *
 * <p>{@link #arguments()} 返回可修改的实参数组。宿主在执行原方法前会把数组写回局部变量，因此插件
 * 可以直接替换参数值。</p>
 */
public interface MethodInvocation {

    String targetClassName();

    String methodName();

    String descriptor();

    /** 实例方法返回接收者；静态方法返回 {@code null}。 */
    Object receiver();

    Object[] arguments();

    /** 反射方法对象；无法解析时返回 {@code null}。 */
    Method method();
}
