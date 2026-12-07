package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.AfterHandler;
import com.neko.music.plugin.api.BeforeHandler;
import com.neko.music.plugin.api.ErrorHandler;
import com.neko.music.plugin.api.HookRegistration;
import com.neko.music.plugin.api.MethodHook;
import com.neko.music.plugin.api.PluginException;
import com.neko.music.plugin.api.PluginHookBuilder;
import com.neko.music.plugin.api.PluginHooks;

import java.util.concurrent.atomic.AtomicBoolean;

/** {@link PluginHooks} 的运行时实现。 */
public final class PluginHooksImpl implements PluginHooks {

    private final String pluginId;
    private final HookRegistry registry;

    public PluginHooksImpl(String pluginId, HookRegistry registry) {
        this.pluginId = pluginId;
        this.registry = registry;
    }

    @Override
    public PluginHookBuilder target(Class<?> targetClass) {
        return new Builder(targetClass.getName(), targetClass);
    }

    @Override
    public PluginHookBuilder target(String targetClassName) {
        return new Builder(targetClassName, null);
    }

    private final class Builder implements PluginHookBuilder {

        private final String targetClassName;
        private final Class<?> targetClass;
        private String methodName;
        private String descriptor;
        private int priority = 100;
        private BeforeHandler before;
        private AfterHandler after;
        private ErrorHandler error;

        private Builder(String targetClassName, Class<?> targetClass) {
            this.targetClassName = targetClassName;
            this.targetClass = targetClass;
        }

        @Override
        public PluginHookBuilder method(String methodName) {
            this.methodName = methodName;
            this.descriptor = null;
            return this;
        }

        @Override
        public PluginHookBuilder method(String methodName, Class<?>... parameterTypes) {
            this.methodName = methodName;
            this.descriptor = parameterDescriptor(parameterTypes);
            return this;
        }

        @Override
        public PluginHookBuilder priority(int priority) {
            this.priority = priority;
            return this;
        }

        @Override
        public PluginHookBuilder before(BeforeHandler handler) {
            this.before = handler;
            return this;
        }

        @Override
        public PluginHookBuilder after(AfterHandler handler) {
            this.after = handler;
            return this;
        }

        @Override
        public PluginHookBuilder error(ErrorHandler handler) {
            this.error = handler;
            return this;
        }

        @Override
        public HookRegistration install() throws PluginException {
            if (targetClassName == null || targetClassName.isBlank()) {
                throw new PluginException("Hook 目标类不能为空");
            }
            if (methodName == null || methodName.isBlank()) {
                throw new PluginException("Hook 方法名不能为空");
            }
            if (before == null && after == null && error == null) {
                throw new PluginException("至少需要注册一个 before / after / error 回调");
            }
            if (PluginRuntimeGuard.isReserved(targetClassName)) {
                throw new PluginException("禁止 Hook JDK 或插件运行时类: " + targetClassName);
            }
            if (!InstrumentationBridge.available()) {
                throw new PluginException("字节码引擎未启用：请使用 -javaagent 启动后端");
            }
            if (descriptor == null && targetClass != null) {
                // 明确目标类已加载时，仍允许按方法名匹配全部重载。
                descriptor = null;
            }

            HookRegistry.HookEntry entry = registry.register(pluginId, targetClassName, methodName,
                    descriptor, priority, new MethodHook(before, after, error));
            try {
                InstrumentationBridge.retransform(targetClassName);
            } catch (PluginException e) {
                registry.remove(entry);
                throw e;
            }

            AtomicBoolean closed = new AtomicBoolean(false);
            return () -> {
                if (!closed.compareAndSet(false, true)) {
                    return;
                }
                registry.remove(entry);
                try {
                    InstrumentationBridge.retransform(targetClassName);
                } catch (PluginException ignored) {
                    // 插件卸载阶段会再统一重转换一次；这里只负责尽力恢复。
                }
            };
        }
    }

    private static String parameterDescriptor(Class<?>[] types) {
        if (types == null || types.length == 0) {
            return "()";
        }
        StringBuilder descriptor = new StringBuilder("(");
        for (Class<?> type : types) {
            descriptor.append(typeDescriptor(type));
        }
        return descriptor.append(')').toString();
    }

    private static String typeDescriptor(Class<?> type) {
        if (type == boolean.class) {
            return "Z";
        }
        if (type == byte.class) {
            return "B";
        }
        if (type == char.class) {
            return "C";
        }
        if (type == short.class) {
            return "S";
        }
        if (type == int.class) {
            return "I";
        }
        if (type == long.class) {
            return "J";
        }
        if (type == float.class) {
            return "F";
        }
        if (type == double.class) {
            return "D";
        }
        if (type == void.class) {
            return "V";
        }
        return "L" + type.getName().replace('.', '/') + ";";
    }
}
