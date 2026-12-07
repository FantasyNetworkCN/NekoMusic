package com.neko.music.plugin.runtime;

import java.util.Set;

/** 字节码 Hook 的保留区域：禁止插件修改 JDK 与插件运行时自身，避免无法恢复的递归。 */
public final class PluginRuntimeGuard {

    private static final Set<String> RESERVED_PREFIXES = Set.of(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.sun.",
            "net.bytebuddy.",
            "org.objectweb.asm.",
            "com.neko.music.plugin.api.",
            "com.neko.music.plugin.runtime.",
            "com.neko.music.plugin.agent.");

    private PluginRuntimeGuard() {
    }

    public static boolean isReserved(String className) {
        if (className == null || className.isBlank()) {
            return true;
        }
        for (String prefix : RESERVED_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
