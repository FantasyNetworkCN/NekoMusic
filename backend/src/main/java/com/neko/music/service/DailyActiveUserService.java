package com.neko.music.service;

import com.neko.music.Main;
import com.neko.music.util.DbTimeUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 日活采集：每个用户每个自然日只落一条 {@code user_activity_daily}。
 *
 * <p>请求线程只做一次进程内去重并把任务投入有界队列，数据库写入由单线程异步完成，
 * 避免统计链路给请求增加数据库往返；队列满时丢弃本次写入并清掉去重标记，让该用户
 * 下一次请求可以重试。日活是业务统计，不能让统计故障反压正常请求。</p>
 *
 * <p>主键 {@code (activity_date, user_id)} 保证多实例、进程重启和重复投递都不会重复计数。
 * 日期固定按 {@link DbTimeUtil#SHANGHAI} 切分，不依赖 JVM 默认时区。</p>
 */
public final class DailyActiveUserService {
    private static final Logger logger = LoggerFactory.getLogger(DailyActiveUserService.class);

    /** 进程内去重：用户 ID → 已记录的自然日。 */
    private static final ConcurrentHashMap<Integer, LocalDate> LAST_RECORDED = new ConcurrentHashMap<>();

    /** 去重表上限：超过后整体清空，最多让当天活跃用户各多写一次（upsert 幂等）。 */
    private static final int MAX_DEDUPE_ENTRIES = 200_000;

    /** 队列满告警的最小间隔，避免数据库故障时每个请求刷一行日志。 */
    private static final long REJECT_LOG_INTERVAL_MS = 60_000L;
    private static final AtomicLong LAST_REJECT_LOG_AT = new AtomicLong();

    /**
     * 单线程写入队列。容量按「一天内活跃用户数」预留，正常情况下远不会排队；
     * 数据库不可用时丢弃而不是阻塞请求。
     */
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(8192),
            Thread.ofPlatform().daemon().name("daily-active-", 0).factory(),
            new RetryOnNextRequestHandler());

    private DailyActiveUserService() {
    }

    /**
     * 记录一次用户活跃。必须在请求线程内调用；方法本身不访问数据库。
     *
     * @param userId          本地用户 ID；非正数直接忽略
     * @param occurredAtMillis 请求开始时间（epoch 毫秒），用于按请求发生日切分自然日
     */
    public static void record(int userId, long occurredAtMillis) {
        if (userId <= 0) {
            return;
        }
        LocalDate today = Instant.ofEpochMilli(occurredAtMillis)
                .atZone(DbTimeUtil.SHANGHAI)
                .toLocalDate();
        LocalDate previous = LAST_RECORDED.put(userId, today);
        if (today.equals(previous)) {
            return;
        }
        if (LAST_RECORDED.size() > MAX_DEDUPE_ENTRIES) {
            // 整体清空比逐个淘汰简单；清空后当天已记录的用户会再 upsert 一次，不会多计数。
            LAST_RECORDED.clear();
            LAST_RECORDED.put(userId, today);
        }
        EXECUTOR.execute(new ActivityTask(userId, today));
    }

    /** 队列满时不阻塞请求：撤销去重标记，下一次请求会重新投递。 */
    private static final class RetryOnNextRequestHandler implements RejectedExecutionHandler {
        @Override
        public void rejectedExecution(Runnable task, ThreadPoolExecutor executor) {
            if (task instanceof ActivityTask activityTask) {
                LAST_RECORDED.remove(activityTask.userId(), activityTask.day());
            }
            long now = System.currentTimeMillis();
            long last = LAST_REJECT_LOG_AT.get();
            if (now - last >= REJECT_LOG_INTERVAL_MS && LAST_REJECT_LOG_AT.compareAndSet(last, now)) {
                logger.warn("日活写入队列已满，丢弃本次记录并等待下一次请求重试");
            }
        }
    }

    private record ActivityTask(int userId, LocalDate day) implements Runnable {
        @Override
        public void run() {
            upsert(userId, day);
        }
    }

    private static void upsert(int userId, LocalDate day) {
        var databaseManager = Main.getDatabaseManager();
        if (databaseManager == null) {
            LAST_RECORDED.remove(userId, day);
            return;
        }
        String sql = "INSERT INTO user_activity_daily (activity_date, user_id, first_seen_at) "
                + "VALUES (?, ?, " + DbTimeUtil.SQL_NOW_SHANGHAI + ") "
                + "ON DUPLICATE KEY UPDATE user_id = VALUES(user_id)";
        try (Connection conn = databaseManager.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setDate(1, java.sql.Date.valueOf(day));
            stmt.setInt(2, userId);
            stmt.executeUpdate();
        } catch (SQLException e) {
            // 允许该用户下一次请求重试；数据库长期不可用时由队列上限兜底，不阻塞请求。
            LAST_RECORDED.remove(userId, day);
            logger.warn("记录日活失败: userId={} date={} error={}", userId, day, e.getMessage());
        }
    }
}
