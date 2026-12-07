package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.HookResult;
import com.neko.music.plugin.api.MethodHook;
import com.neko.music.plugin.sample.HookTargetSample;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginBytecodeTransformerTest {

    private static final String TARGET = "com.neko.music.plugin.sample.HookTargetSample";
    private static final String TARGET_INTERNAL =
            "com/neko/music/plugin/sample/HookTargetSample";

    @AfterEach
    void clearRegistry() {
        HookRegistry.global().clearForTests();
    }

    @Test
    void modifiesArgumentsAndReturnValue() throws Exception {
        HookRegistry registry = HookRegistry.global();
        registry.register("test", TARGET, "greet", "(Ljava/lang/String;)", 100,
                new MethodHook(call -> {
                    call.arguments()[0] = "neko";
                    return HookResult.proceed();
                }, (call, result) -> result + "!", null));

        Object target = newInstance(transform());
        Method greet = target.getClass().getDeclaredMethod("greet", String.class);
        assertEquals("hello neko!", greet.invoke(target, "world"));
    }

    @Test
    void canSkipPrimitiveReturnMethods() throws Exception {
        HookRegistry registry = HookRegistry.global();
        registry.register("test", TARGET, "add", "(II)", 100,
                new MethodHook(call -> HookResult.replace(99), null, null));

        Object target = newInstance(transform());
        Method add = target.getClass().getDeclaredMethod("add", int.class, int.class);
        assertEquals(99, add.invoke(target, 2, 3));
    }

    @Test
    void rewritesStaticPrimitiveReturnAndVoidArguments() throws Exception {
        HookRegistry registry = HookRegistry.global();
        registry.register("test", TARGET, "staticSum", "(JJ)", 100,
                new MethodHook(null, (call, result) -> (Long) result * 2L, null));
        registry.register("test", TARGET, "touch", "(Ljava/lang/StringBuilder;Ljava/lang/String;)", 100,
                new MethodHook(call -> {
                    call.arguments()[1] = "plugin";
                    return HookResult.proceed();
                }, null, null));

        Class<?> type = transform();
        Method sum = type.getDeclaredMethod("staticSum", long.class, long.class);
        assertEquals(10L, sum.invoke(null, 2L, 3L));

        Object target = newInstance(type);
        StringBuilder builder = new StringBuilder();
        Method touch = type.getDeclaredMethod("touch", StringBuilder.class, String.class);
        touch.invoke(target, builder, "original");
        assertEquals("plugin", builder.toString());
    }

    @Test
    void rewritesThrownException() throws Exception {
        HookRegistry registry = HookRegistry.global();
        registry.register("test", TARGET, "fail", "()", 100,
                new MethodHook(null, null,
                        (call, error) -> new IllegalStateException("plugin:" + error.getMessage())));

        Object target = newInstance(transform());
        Method fail = target.getClass().getDeclaredMethod("fail");
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> fail.invoke(target));
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
        assertEquals("plugin:original", thrown.getCause().getMessage());
    }

    @Test
    void invokesConstructorHooksAfterSuperInitialization() throws Exception {
        AtomicBoolean called = new AtomicBoolean();
        HookRegistry.global().register("test", TARGET, "<init>", "()", 100,
                new MethodHook(null, (call, result) -> {
                    called.set(true);
                    return result;
                }, null));

        newInstance(transform());
        assertTrue(called.get());
    }

    private static Class<?> transform() throws Exception {
        byte[] original;
        try (var in = HookTargetSample.class.getResourceAsStream("HookTargetSample.class")) {
            original = in.readAllBytes();
        }
        byte[] transformed = new PluginBytecodeTransformer(HookRegistry.global())
                .transform(null, TARGET_INTERNAL, null, null, original);
        if (transformed == null) {
            throw new AssertionError("目标类没有被转换: "
                    + HookRegistry.global().takeInstrumentationError(TARGET));
        }
        return new ChildFirstClassLoader(TARGET, transformed).loadClass(TARGET);
    }

    private static Object newInstance(Class<?> type) throws Exception {
        return type.getDeclaredConstructor().newInstance();
    }

    private static final class ChildFirstClassLoader extends ClassLoader {

        private final String name;
        private final byte[] bytes;

        private ChildFirstClassLoader(String name, byte[] bytes) {
            super(PluginBytecodeTransformerTest.class.getClassLoader());
            this.name = name;
            this.bytes = bytes;
        }

        @Override
        protected Class<?> loadClass(String className, boolean resolve) throws ClassNotFoundException {
            if (!className.equals(name)) {
                return super.loadClass(className, resolve);
            }
            synchronized (getClassLoadingLock(className)) {
                Class<?> loaded = findLoadedClass(className);
                if (loaded == null) {
                    loaded = defineClass(className, bytes, 0, bytes.length);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }
}
