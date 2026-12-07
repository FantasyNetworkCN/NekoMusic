package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.PluginException;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;

/** 保存 `-javaagent` 注入的 Instrumentation，并在 Hook 变化时重转换目标类。 */
public final class InstrumentationBridge {

    private static volatile Instrumentation instrumentation;
    private static volatile ClassFileTransformer transformer;
    private static final Object LOCK = new Object();

    private InstrumentationBridge() {
    }

    public static void attach(Instrumentation inst) {
        synchronized (LOCK) {
            instrumentation = inst;
            if (transformer == null) {
                transformer = new PluginBytecodeTransformer(HookRegistry.global());
                inst.addTransformer(transformer, true);
            }
        }
    }

    public static boolean available() {
        return instrumentation != null;
    }

    public static Class<?> findLoadedClass(String className) {
        Instrumentation inst = instrumentation;
        if (inst == null || className == null) {
            return null;
        }
        for (Class<?> loaded : inst.getAllLoadedClasses()) {
            if (loaded.getName().equals(className)) {
                return loaded;
            }
        }
        return null;
    }

    /** 重新转换指定类；类尚未加载时直接返回。 */
    public static void retransform(String owner) throws PluginException {
        Instrumentation inst = instrumentation;
        if (inst == null) {
            throw new PluginException("字节码引擎未启用：请使用 -javaagent 启动后端");
        }
        List<Class<?>> classes = new ArrayList<>();
        for (Class<?> loaded : inst.getAllLoadedClasses()) {
            if (loaded.getName().equals(owner) && inst.isModifiableClass(loaded)) {
                classes.add(loaded);
            }
        }
        if (classes.isEmpty()) {
            return;
        }
        HookRegistry registry = HookRegistry.global();
        registry.clearInstrumentationError(owner);
        try {
            inst.retransformClasses(classes.toArray(Class<?>[]::new));
        } catch (Throwable e) {
            throw new PluginException("重转换类失败: " + owner + " - " + e.getMessage(), e);
        }
        String error = registry.takeInstrumentationError(owner);
        if (error != null) {
            throw new PluginException("注入 Hook 失败: " + error);
        }
    }
}
