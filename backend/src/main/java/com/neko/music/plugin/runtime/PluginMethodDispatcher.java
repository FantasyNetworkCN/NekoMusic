package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.HookResult;
import com.neko.music.plugin.api.MethodInvocation;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 被注入目标方法字节码的唯一入口。
 *
 * <p>生成代码只引用本类与字符串 key，不直接引用插件 ClassLoader 中的类型，因此插件卸载后经过一次
 * 重转换即可彻底去除 Hook。</p>
 */
public final class PluginMethodDispatcher {

    public record EnterResult(boolean cancelled, Object value) {

        public static final EnterResult PROCEED = new EnterResult(false, null);
    }

    private static final ConcurrentHashMap<String, Optional<Method>> METHOD_CACHE =
            new ConcurrentHashMap<>();

    private PluginMethodDispatcher() {
    }

    public static EnterResult enter(String key, Object receiver, Object[] arguments) throws Throwable {
        List<HookRegistry.HookEntry> hooks = snapshot(key);
        if (hooks.isEmpty()) {
            return EnterResult.PROCEED;
        }
        MethodInvocation invocation = invocation(key, receiver, arguments);
        for (HookRegistry.HookEntry entry : hooks) {
            if (entry.hook().before() == null) {
                continue;
            }
            HookResult result = entry.hook().before().before(invocation);
            if (result != null && result.cancelled()) {
                return new EnterResult(true, result.value());
            }
        }
        return EnterResult.PROCEED;
    }

    public static Object exit(String key, Object receiver, Object[] arguments, Object result) throws Throwable {
        List<HookRegistry.HookEntry> hooks = snapshot(key);
        if (hooks.isEmpty()) {
            return result;
        }
        MethodInvocation invocation = invocation(key, receiver, arguments);
        Object current = result;
        for (HookRegistry.HookEntry entry : hooks) {
            if (entry.hook().after() != null) {
                current = entry.hook().after().after(invocation, current);
            }
        }
        return current;
    }

    public static Throwable error(String key, Object receiver, Object[] arguments, Throwable throwable)
            throws Throwable {
        List<HookRegistry.HookEntry> hooks = snapshot(key);
        if (hooks.isEmpty()) {
            return throwable;
        }
        MethodInvocation invocation = invocation(key, receiver, arguments);
        Throwable current = throwable;
        for (HookRegistry.HookEntry entry : hooks) {
            if (entry.hook().error() != null) {
                current = entry.hook().error().error(invocation, current);
            }
        }
        return current == null ? throwable : current;
    }

    private static List<HookRegistry.HookEntry> snapshot(String key) {
        int hash = key.indexOf('#');
        int descriptor = key.indexOf('(', hash + 1);
        if (hash <= 0 || descriptor <= hash + 1) {
            return List.of();
        }
        String owner = key.substring(0, hash);
        String methodName = key.substring(hash + 1, descriptor);
        return HookRegistry.global().snapshot(owner, methodName, key.substring(descriptor));
    }

    private static MethodInvocation invocation(String key, Object receiver, Object[] arguments) {
        int hash = key.indexOf('#');
        int descriptor = key.indexOf('(', hash + 1);
        String owner = key.substring(0, hash);
        String methodName = key.substring(hash + 1, descriptor);
        String methodDescriptor = key.substring(descriptor);
        return new Invocation(owner, methodName, methodDescriptor, receiver, arguments,
                METHOD_CACHE.computeIfAbsent(key,
                        ignored -> Optional.ofNullable(resolveMethod(owner, methodName, methodDescriptor)))
                        .orElse(null));
    }

    private static Method resolveMethod(String owner, String methodName, String descriptor) {
        Class<?> type = InstrumentationBridge.findLoadedClass(owner);
        if (type == null) {
            return null;
        }
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(methodName)
                    && org.objectweb.asm.Type.getMethodDescriptor(method).equals(descriptor)) {
                return method;
            }
        }
        return null;
    }

    private record Invocation(String targetClassName, String methodName, String descriptor,
                              Object receiver, Object[] arguments, Method method)
            implements MethodInvocation {
    }
}
