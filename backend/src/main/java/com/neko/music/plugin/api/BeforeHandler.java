package com.neko.music.plugin.api;

@FunctionalInterface
public interface BeforeHandler {

    HookResult before(MethodInvocation invocation) throws Throwable;
}
