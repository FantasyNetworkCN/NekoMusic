package com.neko.music.plugin.api;

/** 一组 Hook 回调。返回值语义见各回调类型。 */
public record MethodHook(BeforeHandler before, AfterHandler after, ErrorHandler error) {
}
