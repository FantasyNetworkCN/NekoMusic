package com.neko.music.plugin.agent;

import com.neko.music.plugin.runtime.InstrumentationBridge;

import java.lang.instrument.Instrumentation;

/** 后端 JAR 自身也作为 Java Agent：入口脚本使用 `-javaagent:<backend.jar>` 启动。 */
public final class NekoPluginAgent {

    private NekoPluginAgent() {
    }

    public static void premain(String args, Instrumentation instrumentation) {
        InstrumentationBridge.attach(instrumentation);
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        InstrumentationBridge.attach(instrumentation);
    }
}
