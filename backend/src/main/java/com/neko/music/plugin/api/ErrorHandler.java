package com.neko.music.plugin.api;

@FunctionalInterface
public interface ErrorHandler {

    Throwable error(MethodInvocation invocation, Throwable throwable) throws Throwable;
}
