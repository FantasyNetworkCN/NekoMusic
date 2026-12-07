package com.neko.music.plugin.api;

/** {@link BeforeHandler} 的返回值：继续执行原方法，或直接替换返回值。 */
public final class HookResult {

    private static final HookResult PROCEED = new HookResult(false, null);

    private final boolean cancelled;
    private final Object value;

    private HookResult(boolean cancelled, Object value) {
        this.cancelled = cancelled;
        this.value = value;
    }

    public static HookResult proceed() {
        return PROCEED;
    }

    /**
     * 跳过原方法，直接返回给定值。
     *
     * <p>void 方法使用 {@code replace(null)}；基本类型必须传入对应的包装类型。</p>
     */
    public static HookResult replace(Object value) {
        return new HookResult(true, value);
    }

    public boolean cancelled() {
        return cancelled;
    }

    public Object value() {
        return value;
    }
}
