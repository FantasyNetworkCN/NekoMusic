package com.neko.music.plugin.sample;

/** 仅用于插件字节码转换测试的稳定目标类。 */
public class HookTargetSample {

    public String greet(String name) {
        return "hello " + name;
    }

    public int add(int left, int right) {
        return left + right;
    }

    public static long staticSum(long left, long right) {
        return left + right;
    }

    public void touch(StringBuilder target, String value) {
        target.append(value);
    }

    public String fail() {
        throw new IllegalArgumentException("original");
    }
}
