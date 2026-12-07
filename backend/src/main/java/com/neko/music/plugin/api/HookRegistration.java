package com.neko.music.plugin.api;

/** 已注册的方法 Hook；关闭后对应字节码会自动恢复。 */
@FunctionalInterface
public interface HookRegistration extends AutoCloseable {

    @Override
    void close();
}
