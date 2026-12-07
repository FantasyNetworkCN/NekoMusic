package com.neko.music.plugin.api;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** 插件专用调度器；插件卸载时会自动取消。 */
public interface PluginScheduler {

    void execute(Runnable task);

    ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit);

    ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long initialDelay, long period, TimeUnit unit);

    ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initialDelay, long delay, TimeUnit unit);
}
