package com.neko.music.plugin.api;

@FunctionalInterface
public interface AfterHandler {

    Object after(MethodInvocation invocation, Object result) throws Throwable;
}
