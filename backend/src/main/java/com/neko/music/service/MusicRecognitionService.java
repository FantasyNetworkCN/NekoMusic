package com.neko.music.service;

import com.neko.music.config.ConfigManager;
import com.neko.music.database.DatabaseManager;
import com.neko.music.util.BundledFfmpegSupport;
import com.neko.music.util.MusicAssetLocator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;

/**
 * Builds and queries the self-hosted music library's acoustic fingerprint index.
 * No recognition data leaves the server.
 */
public final class MusicRecognitionService implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(MusicRecognitionService.class);
    private static final String INDEX_BUILD_RETRY_MESSAGE = "曲库声纹索引构建暂时失败，请稍后重试";
    static final int MAX_LANDMARKS_PER_TRACK = 8_192;
    static final int MAX_LANDMARKS_PER_LONG_TRACK = 32_768;

    private final ConfigManager config;
    private final TrackCatalog catalog;
    private final FingerprintDecoder decoder;
    private final FingerprintDecoder queryDecoder;
    private final AudioFingerprintEngine liveQueryEngine;
    private final FingerprintDiskCache diskCache;
    private final FullIndexDiskCache fullIndexCache;
    private final AudioFileLocator audioFileLocator;
    private final ExecutorService indexExecutor;
    private final ExecutorService fingerprintExecutor;
    private final Semaphore querySlots;
    private final Semaphore liveStreamSlots;
    private final Object buildLock = new Object();
    /**
     * 已确认无法建立声纹索引的曲目：没有音频、超过索引时长上限、解码失败或声纹为空。
     *
     * <p>这些曲目始终不在已索引集合里，曲库元数据每变化一次（播放数、更新时间等）都会被当成
     * “新增曲目”再完整解码一遍。这里记下曲目当时的音频文件，文件未变化时增量刷新直接跳过。
     * 只在进程内记忆：重启后各重试一次；索引时长上限是重启生效的设置，改动后记录自然清空。</p>
     */
    private final Map<Integer, UnindexableTrack> unindexableTracks = new ConcurrentHashMap<>();
    private volatile long buildRetryNotBeforeMillis;

    private volatile IndexSnapshot currentIndex;
    private volatile CompletableFuture<IndexSnapshot> indexBuild;
    private long requestedGeneration;

    public MusicRecognitionService(DatabaseManager databaseManager, ConfigManager config) {
        this(
                config,
                new DatabaseTrackCatalog(databaseManager),
                new FfmpegFingerprintDecoder(config, new AudioFingerprintEngine(), false),
                new FfmpegFingerprintDecoder(config, new AudioFingerprintEngine(), true),
                new FingerprintDiskCache(MusicAssetLocator.baseDir().resolve("Music/.fingerprints")),
                new FullIndexDiskCache(MusicAssetLocator.baseDir().resolve("Music/.fingerprints/library.nfi")));
    }

    MusicRecognitionService(
            ConfigManager config,
            TrackCatalog catalog,
            FingerprintDecoder decoder,
            FingerprintDiskCache diskCache,
            FullIndexDiskCache fullIndexCache) {
        this(config, catalog, decoder, decoder, diskCache, fullIndexCache);
    }

    MusicRecognitionService(
            ConfigManager config,
            TrackCatalog catalog,
            FingerprintDecoder decoder,
            FingerprintDecoder queryDecoder,
            FingerprintDiskCache diskCache,
            FullIndexDiskCache fullIndexCache) {
        this(config, catalog, decoder, queryDecoder, diskCache, fullIndexCache,
                MusicAssetLocator::findAudioFiles);
    }

    MusicRecognitionService(
            ConfigManager config,
            TrackCatalog catalog,
            FingerprintDecoder decoder,
            FingerprintDecoder queryDecoder,
            FingerprintDiskCache diskCache,
            FullIndexDiskCache fullIndexCache,
            AudioFileLocator audioFileLocator) {
        this.config = config;
        this.catalog = catalog;
        this.decoder = decoder;
        this.queryDecoder = queryDecoder;
        this.liveQueryEngine = new AudioFingerprintEngine();
        this.diskCache = diskCache;
        this.fullIndexCache = fullIndexCache;
        this.audioFileLocator = audioFileLocator;
        this.querySlots = new Semaphore(config.getMusicRecognitionMaxConcurrentRequests(), true);
        this.liveStreamSlots = new Semaphore(config.getMusicRecognitionMaxConcurrentRequests(), true);
        this.indexExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "music-fingerprint-index");
            thread.setDaemon(true);
            return thread;
        });
        AtomicInteger workerNumber = new AtomicInteger();
        this.fingerprintExecutor = Executors.newFixedThreadPool(
                config.getMusicRecognitionIndexBuildThreads(),
                runnable -> {
                    Thread thread = new Thread(
                            runnable,
                            "music-fingerprint-worker-" + workerNumber.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
    }

    /** Starts loading or building the persistent library index before the first recognition request. */
    public void warmUp() {
        if (!config.isMusicRecognitionEnabled()) {
            return;
        }
        startBuildIfNeeded();
        logger.info("听歌识曲索引预热已启动：优先增量更新，{}全量重建",
                config.isMusicRecognitionIndexAutoFullRebuildEnabled() ? "允许" : "禁止服务内");
    }

    public Optional<RecognitionResult> recognize(Path uploadedAudio)
            throws IOException, InvalidAudioException, AudioTooLongException,
            BusyException, IndexUnavailableException {
        if (!querySlots.tryAcquire()) {
            logger.warn("识曲请求被拒绝: source=http reason=busy");
            throw new BusyException("识曲任务繁忙，请稍后重试");
        }
        long started = System.currentTimeMillis();
        try {
            IndexSnapshot snapshot = getUsableIndex();
            AudioFingerprintEngine.Fingerprint query = queryDecoder.decode(
                    uploadedAudio,
                    config.getMusicRecognitionMaxSampleDurationSeconds(),
                    Duration.ofSeconds(config.getMusicRecognitionFfmpegTimeoutSeconds()));
            logger.info("识曲查询: source=http file={} duration={}s landmarks={} tonalFrames={} indexedMusic={} indexReady={}",
                    uploadedAudio.getFileName(), query.durationSeconds(), query.landmarks().size(),
                    query.tonal().frameCount(), snapshot.index.musicCount(), snapshot.tracks.size());
            Optional<RecognitionResult> result = matchFingerprint(snapshot, query);
            if (result.isPresent()) {
                RecognitionResult match = result.get();
                logger.info("识曲结果: source=http matched=true id={} title={} confidence={} landmarks={} elapsedMs={}",
                        match.track().id(), match.track().title(), match.confidence(),
                        match.matchedLandmarks(), System.currentTimeMillis() - started);
            } else {
                logger.info("识曲结果: source=http matched=false elapsedMs={}",
                        System.currentTimeMillis() - started);
            }
            return result;
        } catch (IndexUnavailableException | InvalidAudioException | AudioTooLongException error) {
            logger.warn("识曲失败: source=http error={} elapsedMs={}",
                    error.getMessage(), System.currentTimeMillis() - started);
            throw error;
        } finally {
            querySlots.release();
        }
    }

    /**
     * Matches a growing 16 kHz mono signed-16-bit little-endian PCM sample.
     * The caller may invoke this repeatedly as audio arrives over a live connection.
     */
    public Optional<RecognitionResult> recognizePcm16k(byte[] pcm)
            throws IOException, InvalidAudioException, AudioTooLongException,
            BusyException, IndexUnavailableException {
        return recognizePcm16k(pcm, pcm == null ? 0 : pcm.length);
    }

    /** 同步读取缓冲区的有效前缀，不保留引用；调用期间调用方不得修改该缓冲区。 */
    public Optional<RecognitionResult> recognizePcm16k(byte[] pcm, int length)
            throws IOException, InvalidAudioException, AudioTooLongException,
            BusyException, IndexUnavailableException {
        return recognizePcm16k(pcm, length, true);
    }

    /**
     * @param includeTonalFallback 精确索引未命中时是否继续做和声匹配。流式识曲在录音仍在增长时传
     *        {@code false}：精确匹配只要几毫秒，而和声匹配在全曲库上要 2 秒以上，每秒重复一次会让
     *        连接上的消息越积越多、并长时间占住识别并发槽。录音结束或达到时长上限时再传 {@code true}。
     */
    public Optional<RecognitionResult> recognizePcm16k(byte[] pcm, int length, boolean includeTonalFallback)
            throws IOException, InvalidAudioException, AudioTooLongException,
            BusyException, IndexUnavailableException {
        if (pcm == null || length <= 0 || length > pcm.length || (length & 1) != 0) {
            throw new InvalidAudioException("PCM 数据为空或长度无效");
        }
        if (!querySlots.tryAcquire()) {
            logger.warn("识曲请求被拒绝: source=websocket reason=busy");
            throw new BusyException("识曲任务繁忙，请稍后重试");
        }
        long started = System.currentTimeMillis();
        try {
            long inputSamples = length / 2L;
            double inputDuration = inputSamples / 16_000d;
            int maxDuration = config.getMusicRecognitionMaxSampleDurationSeconds();
            if (inputDuration > maxDuration) {
                throw new AudioTooLongException("音频时长不得超过 " + maxDuration + " 秒", null);
            }
            if (inputDuration < config.getMusicRecognitionMinSampleDurationSeconds()) {
                throw new InvalidAudioException("录音过短，请至少录制 "
                        + config.getMusicRecognitionMinSampleDurationSeconds() + " 秒");
            }

            short[] source = new short[(int) inputSamples];
            for (int i = 0, offset = 0; i < source.length; i++, offset += 2) {
                source[i] = (short) ((pcm[offset] & 0xff) | (pcm[offset + 1] << 8));
            }
            IndexSnapshot snapshot = getUsableIndex();
            AudioFingerprintEngine.Fingerprint query =
                    liveQueryEngine.fingerprint(resample16kToEngineRate(source));
            logger.info("识曲查询: source=websocket bytes={} duration={}s landmarks={} tonalFrames={} indexedMusic={}",
                    length, query.durationSeconds(), query.landmarks().size(),
                    query.tonal().frameCount(), snapshot.index.musicCount());
            Optional<RecognitionResult> result = matchFingerprint(snapshot, query, includeTonalFallback);
            if (result.isPresent()) {
                RecognitionResult match = result.get();
                logger.info("识曲结果: source=websocket matched=true id={} title={} confidence={} landmarks={} elapsedMs={}",
                        match.track().id(), match.track().title(), match.confidence(),
                        match.matchedLandmarks(), System.currentTimeMillis() - started);
            } else {
                logger.info("识曲结果: source=websocket matched=false tonalFallback={} elapsedMs={}",
                        includeTonalFallback, System.currentTimeMillis() - started);
            }
            return result;
        } catch (IndexUnavailableException | InvalidAudioException | AudioTooLongException error) {
            logger.warn("识曲失败: source=websocket error={} elapsedMs={}",
                    error.getMessage(), System.currentTimeMillis() - started);
            throw error;
        } finally {
            querySlots.release();
        }
    }

    private Optional<RecognitionResult> matchFingerprint(
            IndexSnapshot snapshot, AudioFingerprintEngine.Fingerprint query) throws InvalidAudioException {
        return matchFingerprint(snapshot, query, true);
    }

    /** 对已提取的声纹做匹配；包内可见，供测试直接驱动匹配阶段。 */
    Optional<RecognitionResult> matchQuery(
            AudioFingerprintEngine.Fingerprint query, boolean includeTonalFallback)
            throws InvalidAudioException, IndexUnavailableException {
        return matchFingerprint(getUsableIndex(), query, includeTonalFallback);
    }

    /**
     * 取当前精确索引中最接近的候选。高门槛只负责优先选择更可信的结果；
     * 未达门槛时仍返回最接近项，并通过 confidence / matchedLandmarks 告知可信度。
     */
    private Optional<ExactCandidate> findNearestCandidate(
            IndexSnapshot snapshot, AudioFingerprintEngine.Fingerprint query) {
        try {
            // 与原生匹配器一致：不足 6 秒的样本使用宽松门槛。
            boolean shortSample = query.durationSeconds() < 6d;
            int requiredLandmarks = shortSample ? 3
                    : Math.max(3, config.getMusicRecognitionMinimumMatchingLandmarks());
            double requiredConfidence = shortSample
                    ? Math.min(config.getMusicRecognitionMinimumConfidence(), 0.03d)
                    : config.getMusicRecognitionMinimumConfidence();
            Map<Integer, CandidateAccumulator> candidates = new HashMap<>();
            int probes = 1;
            snapshot.index.findBest(query, 1, 0d)
                    .ifPresent(match -> addCandidate(candidates, match, 0));

            // 整段录音会把噪声、环境声和无人声片段全部计入置信度分母。短窗口通常能保留更纯的
            // 局部特征；多个窗口按歌曲投票，比单个窗口偶然命中稳定。只复用已提取的 landmark，
            // 不重复运行 Gabor 变换。
            int totalFrames = (int) Math.ceil(
                    query.sampleCount() / (double) AudioFingerprintEngine.HOP_SIZE);
            for (int windowSeconds : new int[]{5, 6}) {
                int windowFrames = windowSeconds * AudioFingerprintEngine.SAMPLE_RATE
                        / AudioFingerprintEngine.HOP_SIZE;
                int stepFrames = Math.max(1, windowFrames / 2);
                for (int start = 0; start + windowFrames <= totalFrames; start += stepFrames) {
                    int end = start + windowFrames;
                    List<AudioFingerprintEngine.Landmark> windowLandmarks = new ArrayList<>();
                    for (AudioFingerprintEngine.Landmark landmark : query.landmarks()) {
                        int frame = landmark.timeFrame();
                        if (frame >= start && frame < end) {
                            windowLandmarks.add(new AudioFingerprintEngine.Landmark(
                                    landmark.hash(), frame - start, landmark.frequencyBin()));
                        }
                    }
                    if (windowLandmarks.isEmpty()) {
                        continue;
                    }
                    probes++;
                    AudioFingerprintEngine.Fingerprint window = new AudioFingerprintEngine.Fingerprint(
                            windowLandmarks,
                            (long) windowFrames * AudioFingerprintEngine.HOP_SIZE);
                    int windowStart = start;
                    snapshot.index.findBest(window, 1, 0d)
                            .ifPresent(match -> addCandidate(candidates, match, windowStart));
                }
            }
            if (candidates.isEmpty()) {
                logger.info("识曲候选: 无任何可对齐候选"
                                + " landmarks={} windows={} 门槛: aligned>={} confidence>={}",
                        query.landmarks().size(), probes, requiredLandmarks, requiredConfidence);
                return Optional.empty();
            }
            CandidateAccumulator selected = candidates.values().stream()
                    .sorted(Comparator
                            .comparingInt(CandidateAccumulator::support).reversed()
                            .thenComparing(Comparator.comparingDouble(
                                    CandidateAccumulator::confidence).reversed())
                            .thenComparing(Comparator.comparingInt(
                                    CandidateAccumulator::aligned).reversed())
                            .thenComparingInt(CandidateAccumulator::musicId))
                    .findFirst()
                    .orElseThrow();
            AudioFingerprintEngine.Match match = selected.best;
            Track track = snapshot.tracks.get(match.musicId());
            logger.info("识曲候选: 最接近 id={} title={} aligned={} confidence={} runnerUp={} offsetSeconds={}"
                            + " support={}/{} windows={} 门槛: aligned>={} confidence>={}",
                    match.musicId(), track == null ? "(已不在曲库)" : track.title(),
                    match.alignedLandmarks(), match.confidence(), match.runnerUpLandmarks(),
                    selected.offsetSeconds, selected.support, probes, probes,
                    requiredLandmarks, requiredConfidence);
            return Optional.of(new ExactCandidate(
                    match, selected.offsetSeconds, selected.support, probes));
        } catch (RuntimeException e) {
            logger.warn("识曲候选兜底查询失败: {}", safeMessage(e));
            return Optional.empty();
        }
    }

    private static void addCandidate(
            Map<Integer, CandidateAccumulator> candidates,
            AudioFingerprintEngine.Match match,
            int startFrame) {
        double offsetSeconds = Math.max(0d, match.offsetSeconds()
                - startFrame * AudioFingerprintEngine.HOP_SIZE
                / (double) AudioFingerprintEngine.SAMPLE_RATE);
        CandidateAccumulator accumulator = candidates.computeIfAbsent(
                match.musicId(), ignored -> new CandidateAccumulator(
                        match, offsetSeconds));
        accumulator.support++;
        if (match.confidence() > accumulator.best.confidence()
                || (match.confidence() == accumulator.best.confidence()
                && match.alignedLandmarks() > accumulator.best.alignedLandmarks())) {
            accumulator.best = match;
            accumulator.offsetSeconds = offsetSeconds;
        }
    }

    private Optional<RecognitionResult> matchFingerprint(
            IndexSnapshot snapshot, AudioFingerprintEngine.Fingerprint query, boolean includeTonalFallback)
            throws InvalidAudioException {
        if (query.durationSeconds() < config.getMusicRecognitionMinSampleDurationSeconds()) {
            throw new InvalidAudioException("录音过短，请至少录制 "
                    + config.getMusicRecognitionMinSampleDurationSeconds() + " 秒");
        }
        if (query.landmarks().isEmpty() && query.tonal().frameCount() < 3) {
            throw new InvalidAudioException("录音中没有足够清晰的声音");
        }
        Optional<AudioFingerprintEngine.Match> exact = snapshot.index.findBest(
                query,
                config.getMusicRecognitionMinimumMatchingLandmarks(),
                config.getMusicRecognitionMinimumConfidence());
        logger.info("识曲阶段: landmarks={} tonalFrames={} exactHit={} exactId={} exactAligned={} exactConfidence={}",
                query.landmarks().size(), query.tonal().frameCount(), exact.isPresent(),
                exact.map(AudioFingerprintEngine.Match::musicId).orElse(-1),
                exact.map(AudioFingerprintEngine.Match::alignedLandmarks).orElse(0),
                exact.map(AudioFingerprintEngine.Match::confidence).orElse(0d));
        if (exact.isPresent()) {
            AudioFingerprintEngine.Match value = exact.get();
            Track track = snapshot.tracks.get(value.musicId());
            if (track != null) {
                return Optional.of(new RecognitionResult(
                        track,
                        value.confidence(),
                        value.alignedLandmarks(),
                        Math.max(0d, value.offsetSeconds()),
                        query.durationSeconds()));
            }
            // 低内存增量索引保留旧 posting，但会从曲目快照移除已删除歌曲；
            // 陈旧命中不应阻断后续和声匹配。
        }
        Optional<ExactCandidate> nearest = findNearestCandidate(snapshot, query);
        if (nearest.isPresent()) {
            ExactCandidate candidate = nearest.get();
            AudioFingerprintEngine.Match value = candidate.match();
            Track track = snapshot.tracks.get(value.musicId());
            if (track != null) {
                logger.info("识曲兜底: 精确索引未达高门槛，返回最接近候选 id={} title={} aligned={} confidence={} support={}/{}",
                        value.musicId(), track.title(), value.alignedLandmarks(), value.confidence(),
                        candidate.support(), candidate.probes());
                return Optional.of(new RecognitionResult(
                        track,
                        value.confidence(),
                        value.alignedLandmarks(),
                        candidate.offsetSeconds(),
                        query.durationSeconds()));
            }
        }
        if (!includeTonalFallback) {
            logger.info("识曲和声阶段: 已跳过（录音仍在进行，结束时再做和声匹配）");
            return Optional.empty();
        }

        Optional<TonalFingerprintEngine.Match> tonal = snapshot.tonalIndex.findBest(
                query.tonal(), snapshot.tonalFingerprints);
        logger.info("识曲和声阶段: tonalHit={} tonalId={} tonalAligned={} tonalConfidence={}",
                tonal.isPresent(),
                tonal.map(TonalFingerprintEngine.Match::musicId).orElse(-1),
                tonal.map(TonalFingerprintEngine.Match::alignedFeatures).orElse(0),
                tonal.map(TonalFingerprintEngine.Match::confidence).orElse(0d));
        if (tonal.isPresent()) {
            Track track = snapshot.tracks.get(tonal.get().musicId());
            if (track != null) {
                TonalFingerprintEngine.Match value = tonal.get();
                return Optional.of(new RecognitionResult(
                        track,
                        value.confidence(),
                        value.alignedFeatures(),
                        Math.max(0d, value.offsetSeconds()),
                        query.durationSeconds()));
            }
        }
        logger.info("识曲未命中: 没有可返回的现存曲目候选");
        return Optional.empty();
    }

    static short[] resample16kToEngineRate(short[] input) {
        if (AudioFingerprintEngine.SAMPLE_RATE == 16_000) {
            return input;
        }
        int outputLength = (int) ((long) input.length * AudioFingerprintEngine.SAMPLE_RATE / 16_000L);
        short[] output = new short[outputLength];
        for (int i = 0; i < output.length; i++) {
            double sourcePosition = i * (16_000d / AudioFingerprintEngine.SAMPLE_RATE);
            int left = Math.min(input.length - 1, (int) sourcePosition);
            int right = Math.min(input.length - 1, left + 1);
            double fraction = sourcePosition - left;
            output[i] = (short) Math.round(input[left] * (1d - fraction) + input[right] * fraction);
        }
        return output;
    }

    public IndexStatus status() {
        IndexSnapshot snapshot = currentIndex;
        CompletableFuture<IndexSnapshot> build = indexBuild;
        return new IndexStatus(
                snapshot != null,
                build != null && !build.isDone(),
                snapshot == null ? 0 : snapshot.index.musicCount(),
                snapshot == null ? 0 : snapshot.index.uniqueHashCount(),
                snapshot == null ? 0 : snapshot.builtAtMillis);
    }

    /** Reserves a bounded server slot for the lifetime of a streaming recognition connection. */
    public boolean tryAcquireLiveStreamSlot() {
        return liveStreamSlots.tryAcquire();
    }

    public void releaseLiveStreamSlot() {
        liveStreamSlots.release();
    }

    /** Keep serving the last good snapshot while an updated index is rebuilt and atomically swapped in. */
    public void invalidateIndex() {
        synchronized (buildLock) {
            requestedGeneration++;
            buildRetryNotBeforeMillis = 0L;
        }
        startBuildIfNeeded();
    }

    private IndexSnapshot getUsableIndex() throws IndexUnavailableException {
        IndexSnapshot ready = currentIndex;
        if (ready != null) {
            long ageMillis = System.currentTimeMillis() - ready.builtAtMillis;
            if (ageMillis >= TimeUnit.SECONDS.toMillis(
                    config.getMusicRecognitionIndexRefreshSeconds())) {
                startBuildIfNeeded();
            }
            return ready;
        }

        CompletableFuture<IndexSnapshot> build = startBuildIfNeeded();
        try {
            return build.get(config.getMusicRecognitionIndexBuildWaitSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IndexUnavailableException("曲库声纹索引正在构建，请稍后重试", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IndexUnavailableException("等待曲库声纹索引时被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IndexUnavailableException("曲库声纹索引构建失败: " + safeMessage(cause), cause);
        }
    }

    private CompletableFuture<IndexSnapshot> startBuildIfNeeded() {
        CompletableFuture<IndexSnapshot> existing = indexBuild;
        if (existing != null && !existing.isDone()) {
            return existing;
        }
        long retryNotBefore = buildRetryNotBeforeMillis;
        if (retryNotBefore > System.currentTimeMillis()) {
            return CompletableFuture.failedFuture(new IOException(INDEX_BUILD_RETRY_MESSAGE));
        }
        synchronized (buildLock) {
            existing = indexBuild;
            if (existing != null && !existing.isDone()) {
                return existing;
            }
            retryNotBefore = buildRetryNotBeforeMillis;
            if (retryNotBefore > System.currentTimeMillis()) {
                return CompletableFuture.failedFuture(new IOException(INDEX_BUILD_RETRY_MESSAGE));
            }
            long buildGeneration = requestedGeneration;
            CompletableFuture<IndexSnapshot> created = CompletableFuture.supplyAsync(() -> {
                try {
                    return buildIndex();
                } catch (Throwable e) {
                    throw new CompletionException(e);
                }
            }, indexExecutor);
            indexBuild = created;
            created.whenComplete((snapshot, error) -> {
                boolean rebuildRequested;
                synchronized (buildLock) {
                    // Publish a completed snapshot even if the catalog changed while it
                    // was building. The old snapshot remains queryable until the next
                    // build swaps in the newer one; discarding it would make recognition
                    // unavailable during a burst of ingest events.
                    if (error == null && snapshot != null) {
                        currentIndex = snapshot;
                    }
                    if (indexBuild == created) {
                        indexBuild = null;
                    }
                    rebuildRequested = buildGeneration != requestedGeneration;
                }
                if (error != null && !rebuildRequested) {
                    logger.error("曲库声纹索引构建失败", unwrapCompletion(error));
                    // Avoid immediately starting another full build after OOM or
                    // another fatal build error. A restart/config change clears it.
                    buildRetryNotBeforeMillis = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2);
                }
                if (rebuildRequested) {
                    if (error == null && snapshot != null) {
                        logger.info("曲库在声纹索引构建期间发生变化，已发布本次索引并继续后台刷新: indexedMusic={}",
                                snapshot.index.musicCount());
                    }
                    startBuildIfNeeded();
                }
            });
            return created;
        }
    }

    private IndexSnapshot buildIndex() throws Exception {
        long started = System.currentTimeMillis();
        List<Track> catalogTracks = catalog.loadTracks();
        if (currentIndex == null) {
            IndexSnapshot persisted = fullIndexCache.load().orElse(null);
            if (persisted != null) {
                // Publish the persisted index before validating and refreshing the
                // catalog. Recognition can then keep serving while a restart or a
                // large catalog change is being processed in the background.
                currentIndex = persisted;
                logger.info("已先发布持久化声纹索引，后台继续校验并刷新: indexedMusic={}, uniqueHashes={}",
                        persisted.index.musicCount(), persisted.index.uniqueHashCount());
            }
        }
        List<Integer> catalogIds = catalogTracks.stream().map(Track::id).toList();
        Map<Integer, Path> audioFiles = audioFileLocator.findAudioFiles(catalogIds);
        diskCache.prune(new HashSet<>(catalogIds));
        List<CatalogEntry> catalogEntries = describeCatalog(catalogTracks, audioFiles);

        IndexSnapshot ready = currentIndex;
        if (ready != null && ready.catalogEntries.equals(catalogEntries)) {
            logger.info("曲库未变化，继续使用当前声纹索引: indexedMusic={}, uniqueHashes={}",
                    ready.index.musicCount(), ready.index.uniqueHashCount());
            IndexSnapshot refreshed = new IndexSnapshot(
                    ready.index, ready.tonalIndex, ready.tracks, ready.tonalFingerprints,
                    catalogEntries, System.currentTimeMillis());
            return persistSnapshot(refreshed, true, "补写曲库声纹总索引失败: {}");
        }

        IndexSnapshot incrementalBase = currentIndex;
        if (incrementalBase == null) {
            incrementalBase = fullIndexCache.load().orElse(null);
        }
        if (incrementalBase != null
                && incrementalBase.catalogEntries.equals(catalogEntries)) {
            logger.info("已从持久化文件恢复曲库声纹索引: indexedMusic={}, uniqueHashes={}, elapsedMs={}",
                    incrementalBase.index.musicCount(), incrementalBase.index.uniqueHashCount(),
                    System.currentTimeMillis() - started);
            return incrementalBase;
        }
        if (incrementalBase != null
                && isAudioIncrementalCatalog(
                        incrementalBase.catalogEntries, incrementalBase.tracks.keySet(), catalogEntries)) {
            IndexSnapshot incremental = buildIncrementalIndex(
                    incrementalBase, catalogTracks, audioFiles, catalogEntries, started);
            if (incremental != null) {
                return incremental;
            }
        }
        if (!config.isMusicRecognitionIndexAutoFullRebuildEnabled()) {
            if (incrementalBase != null) {
                logger.warn("曲库发生非追加变化，已跳过服务进程内全量重建，继续使用上一版声纹索引: indexedMusic={}",
                        incrementalBase.index.musicCount());
                return incrementalBase;
            }
            throw new IOException("缺少可用持久化声纹索引，且服务进程内全量重建已关闭");
        }
        Map<Integer, Track> indexedTracks = new LinkedHashMap<>();
        Map<Integer, TonalFingerprintEngine.TonalFingerprint> tonalFingerprints = new LinkedHashMap<>();
        AudioFingerprintEngine.Index.Builder indexBuilder = AudioFingerprintEngine.Index.builder();
        TonalFingerprintEngine.Index.Builder tonalBuilder = TonalFingerprintEngine.Index.builder();
        int cacheHits = 0;
        int audioFileCount = 0;
        int failed = 0;
        Exception lastFailure = null;
        ExecutorCompletionService<FingerprintBuildResult> completion =
                new ExecutorCompletionService<>(fingerprintExecutor);
        Set<Future<FingerprintBuildResult>> pendingTasks = ConcurrentHashMap.newKeySet();

        logger.info("开始构建曲库声纹索引，数据库歌曲数={}", catalogTracks.size());
        Map<Integer, AudioAsset> assets = audioAssets(catalogEntries);
        for (Track track : catalogTracks) {
            Path audio = audioFiles.get(track.id());
            AudioAsset asset = assets.get(track.id());
            if (audio == null) {
                rememberUnindexable(track, asset, null, "没有可用的音频文件");
                continue;
            }
            String tooLong = overLengthReason(track);
            if (tooLong != null) {
                rememberUnindexable(track, asset, audio, tooLong);
                continue;
            }
            audioFileCount++;
            try {
                FingerprintDiskCache.CachedFingerprint cached =
                        diskCache.addToIndex(track.id(), audio, indexBuilder);
                if (cached == null) {
                    pendingTasks.add(completion.submit(() -> generateFingerprint(track, audio)));
                } else {
                    cacheHits++;
                    addCachedFingerprint(track, cached, tonalBuilder, indexedTracks, tonalFingerprints);
                    if (!indexedTracks.containsKey(track.id())) {
                        rememberUnindexable(track, asset, audio, "声纹缓存中没有可用于索引的特征");
                    }
                }
            } catch (Exception e) {
                failed++;
                lastFailure = e;
                rememberUnindexable(track, asset, audio, safeMessage(e));
            }
        }

        int pendingCount = pendingTasks.size();
        int firstPassProcessed = cacheHits + failed;
        int progressInterval = Math.max(1, pendingCount / 20);
        logger.info("曲库声纹索引扫描完成，待生成={}，缓存命中={}，扫描失败={}",
                pendingCount, cacheHits, failed);
        int generated = 0;
        try {
            for (int completed = 0; completed < pendingCount;) {
                Future<FingerprintBuildResult> completedTask = completion.poll(30, TimeUnit.SECONDS);
                if (completedTask == null) {
                    continue;
                }
                completed++;
                // Do not retain completed FutureTask results for the entire
                // catalog; each result can contain hundreds of landmark objects.
                pendingTasks.remove(completedTask);
                FingerprintBuildResult result = completedTask.get();
                AudioAsset asset = assets.get(result.track().id());
                if (result.failure() == null) {
                    generated++;
                    addFingerprint(
                            result.track(), result.audio(), result.fingerprint(),
                            indexBuilder, tonalBuilder, indexedTracks, tonalFingerprints);
                    if (!indexedTracks.containsKey(result.track().id())) {
                        rememberUnindexable(result.track(), asset, result.audio(), "未提取到可用于索引的声纹特征");
                    }
                } else {
                    failed++;
                    lastFailure = result.failure();
                    rememberUnindexable(result.track(), asset, result.audio(), safeMessage(result.failure()));
                }
                if (completed == pendingCount || completed % progressInterval == 0) {
                    logIndexBuildProgress("曲库声纹索引生成",
                            firstPassProcessed + completed, audioFileCount,
                            cacheHits, generated, failed);
                }
            }
        } catch (InterruptedException | ExecutionException e) {
            abortFingerprintDrain(e, pendingTasks, "曲库声纹索引构建被中断", "曲库声纹并行任务异常: ");
        }
        // Completed FutureTask instances retain their result. Release them
        // before assembling the large inverted index so full fingerprints can
        // be reclaimed after their bounded landmark copies are retained.
        pendingTasks.clear();
        if (audioFileCount > 0 && indexedTracks.isEmpty() && lastFailure != null) {
            throw new IOException("没有任何曲库音频成功生成声纹", lastFailure);
        }
        if (failed > 0 && lastFailure != null) {
            logger.warn("曲库声纹索引跳过 {} 首无法处理的歌曲，最近错误: {}",
                    failed, safeMessage(lastFailure));
        }

        IndexSnapshot snapshot = new IndexSnapshot(
                indexBuilder.build(), tonalBuilder.build(), Map.copyOf(indexedTracks),
                Map.copyOf(tonalFingerprints), catalogEntries, System.currentTimeMillis());
        snapshot = persistSnapshot(snapshot, false, "持久化曲库声纹总索引失败，本次仍使用内存索引: {}");
        logger.info("曲库声纹索引构建完成: indexedMusic={}, uniqueHashes={}, cacheHits={}, generated={}, failed={}, workers={}, elapsedMs={}",
                snapshot.index.musicCount(), snapshot.index.uniqueHashCount(), cacheHits, generated, failed,
                config.getMusicRecognitionIndexBuildThreads(),
                System.currentTimeMillis() - started);
        return snapshot;
    }

    private static void addTonalFingerprint(
            Track track,
            AudioFingerprintEngine.Fingerprint fingerprint,
            TonalFingerprintEngine.Index.Builder tonalBuilder,
            Map<Integer, TonalFingerprintEngine.TonalFingerprint> tonalFingerprints) {
        TonalFingerprintEngine.TonalFingerprint tonal = fingerprint.tonal();
        if (tonal.frameCount() < 3) {
            return;
        }
        tonalBuilder.add(track.id(), tonal);
        tonalFingerprints.put(track.id(), tonal);
    }

    /** 缓存命中：经典 posting 已由 {@code addToIndex} 写入，这里补上和声声纹与曲目记录。 */
    private static void addCachedFingerprint(
            Track track,
            FingerprintDiskCache.CachedFingerprint cached,
            TonalFingerprintEngine.Index.Builder tonalBuilder,
            Map<Integer, Track> indexedTracks,
            Map<Integer, TonalFingerprintEngine.TonalFingerprint> tonalFingerprints) {
        TonalFingerprintEngine.TonalFingerprint tonal = cached.tonal();
        if (tonal != null && tonal.frameCount() >= 3) {
            tonalBuilder.add(track.id(), tonal);
            tonalFingerprints.put(track.id(), tonal);
        }
        if (cached.postings() > 0 || tonalFingerprints.containsKey(track.id())) {
            indexedTracks.put(track.id(), track);
        } else {
            logger.debug("歌曲无法生成有效声纹，已跳过 musicId={}", track.id());
        }
    }

    private IndexSnapshot buildIncrementalIndex(
            IndexSnapshot base,
            List<Track> catalogTracks,
            Map<Integer, Path> audioFiles,
            List<CatalogEntry> catalogEntries,
            long started) throws Exception {
        Set<Integer> baseIds = new HashSet<>(base.tracks.keySet());
        Set<Integer> currentIds = new HashSet<>(catalogTracks.stream().map(Track::id).toList());
        Set<Integer> removedIds = new HashSet<>(baseIds);
        removedIds.removeAll(currentIds);
        Map<Integer, AudioAsset> assets = audioAssets(catalogEntries);
        // 已确认无法建立索引、且音频文件没有变化的曲目不算“新增”：否则它们会在每次
        // 元数据变化后被重新解码一遍，而结果不会改变。
        List<Track> addedTracks = catalogTracks.stream()
                .filter(track -> !baseIds.contains(track.id()))
                .filter(track -> !isKnownUnindexable(track.id(), assets.get(track.id())))
                .toList();
        Map<Integer, Track> catalogById = new HashMap<>(catalogTracks.size());
        catalogTracks.forEach(track -> catalogById.put(track.id(), track));
        Map<Integer, Track> indexedTracks = new LinkedHashMap<>(base.tracks.size() + addedTracks.size());
        for (Map.Entry<Integer, Track> entry : base.tracks.entrySet()) {
            Track current = catalogById.get(entry.getKey());
            if (current != null) {
                indexedTracks.put(entry.getKey(), current);
            }
        }

        if (addedTracks.isEmpty()) {
            // 只有元数据（标题 / 播放数 / updated_at 等）变化：倒排索引依赖的是音频，
            // 直接沿用 posting 表并刷新曲目快照，避免每首歌播放一次就触发全量重建。
            // 不重写 NFI：元数据会在下次启动的内存快照中刷新，GB 级索引不应为此反复落盘。
            IndexSnapshot snapshot = new IndexSnapshot(
                    base.index, base.tonalIndex, Map.copyOf(indexedTracks),
                    base.tonalFingerprints, catalogEntries, System.currentTimeMillis());
            logger.info("曲库仅元数据变化，沿用现有声纹索引: indexedMusic={}, uniqueHashes={}",
                    snapshot.index.musicCount(), snapshot.index.uniqueHashCount());
            return snapshot;
        }

        logger.info("检测到可增量更新的曲库变化，开始增量构建声纹索引: added={}, removed={}, baseIndexed={}, baseHashes={}",
                addedTracks.size(), removedIds.size(), base.index.musicCount(), base.index.uniqueHashCount());
        AudioFingerprintEngine.Index.Builder indexBuilder =
                AudioFingerprintEngine.Index.builder(base.index);
        TonalFingerprintEngine.Index.Builder tonalBuilder =
                TonalFingerprintEngine.Index.builder(base.tonalIndex);
        // 基础表只读共享（通常是总索引文件的映射），堆上只放本轮新增的曲目。
        Map<Integer, TonalFingerprintEngine.TonalFingerprint> tonalFingerprints =
                new LayeredTonalFingerprints(base.tonalFingerprints);
        removedIds.forEach(tonalFingerprints::remove);
        ExecutorCompletionService<FingerprintBuildResult> completion =
                new ExecutorCompletionService<>(fingerprintExecutor);
        Set<Future<FingerprintBuildResult>> pendingTasks = ConcurrentHashMap.newKeySet();
        int cacheHits = 0;
        int generated = 0;
        int failed = 0;
        int audioFileCount = 0;
        Exception lastFailure = null;

        for (Track track : addedTracks) {
            Path audio = audioFiles.get(track.id());
            AudioAsset asset = assets.get(track.id());
            if (audio == null) {
                rememberUnindexable(track, asset, null, "没有可用的音频文件");
                continue;
            }
            String tooLong = overLengthReason(track);
            if (tooLong != null) {
                rememberUnindexable(track, asset, audio, tooLong);
                continue;
            }
            audioFileCount++;
            try {
                FingerprintDiskCache.CachedFingerprint cached =
                        diskCache.addToIndex(track.id(), audio, indexBuilder);
                if (cached != null) {
                    cacheHits++;
                    addCachedFingerprint(track, cached, tonalBuilder, indexedTracks, tonalFingerprints);
                    if (!indexedTracks.containsKey(track.id())) {
                        rememberUnindexable(track, asset, audio, "声纹缓存中没有可用于索引的特征");
                    }
                } else {
                    pendingTasks.add(completion.submit(() -> generateFingerprint(track, audio)));
                }
            } catch (Exception e) {
                failed++;
                lastFailure = e;
                rememberUnindexable(track, asset, audio, safeMessage(e));
            }
        }

        int pendingCount = pendingTasks.size();
        int firstPassProcessed = cacheHits + failed;
        int progressInterval = Math.max(1, pendingCount / 20);
        logger.info("增量声纹索引扫描完成，待生成={}，缓存命中={}，扫描失败={}",
                pendingCount, cacheHits, failed);
        try {
            for (int completed = 0; completed < pendingCount;) {
                Future<FingerprintBuildResult> task = completion.poll(30, TimeUnit.SECONDS);
                if (task == null) {
                    continue;
                }
                completed++;
                pendingTasks.remove(task);
                FingerprintBuildResult result = task.get();
                AudioAsset asset = assets.get(result.track().id());
                if (result.failure() == null) {
                    generated++;
                    addFingerprint(result.track(), result.audio(), result.fingerprint(),
                            indexBuilder, tonalBuilder, indexedTracks, tonalFingerprints);
                    if (!indexedTracks.containsKey(result.track().id())) {
                        rememberUnindexable(result.track(), asset, result.audio(), "未提取到可用于索引的声纹特征");
                    }
                } else {
                    failed++;
                    lastFailure = result.failure();
                    rememberUnindexable(result.track(), asset, result.audio(), safeMessage(result.failure()));
                }
                if (completed == pendingCount || completed % progressInterval == 0) {
                    logIndexBuildProgress("增量曲库声纹索引生成",
                            firstPassProcessed + completed, audioFileCount,
                            cacheHits, generated, failed);
                }
            }
        } catch (InterruptedException | ExecutionException e) {
            abortFingerprintDrain(e, pendingTasks, "增量曲库声纹索引构建被中断", "增量曲库声纹并行任务异常: ");
        }
        pendingTasks.clear();
        if (failed > 0 && lastFailure != null) {
            logger.warn("增量声纹索引跳过 {} 首无法处理的歌曲，最近错误: {}",
                    failed, safeMessage(lastFailure));
        }
        IndexSnapshot snapshot = new IndexSnapshot(
                indexBuilder.build(), tonalBuilder.build(), Map.copyOf(indexedTracks),
                tonalFingerprints, catalogEntries, System.currentTimeMillis());
        if (indexedTracks.size() > base.tracks.size()) {
            snapshot = persistSnapshot(snapshot, false, "持久化增量曲库声纹总索引失败，本次仍使用内存索引: {}");
        } else {
            // 新增曲目全部未能生成声纹：索引内容与旧索引一致，没必要为此重写 GB 级 NFI。
            logger.info("新增曲目均未生成有效声纹，沿用现有持久化索引文件");
        }
        logger.info("增量曲库声纹索引构建完成: indexedMusic={}, uniqueHashes={}, cacheHits={}, generated={}, failed={}, elapsedMs={}",
                snapshot.index.musicCount(), snapshot.index.uniqueHashCount(), cacheHits, generated, failed,
                System.currentTimeMillis() - started);
        return snapshot;
    }

    private void logIndexBuildProgress(
            String phase,
            int processed,
            int total,
            int cacheHits,
            int generated,
            int failed) {
        if (total <= 0) {
            return;
        }
        int percent = (int) Math.min(100L, processed * 100L / total);
        logger.info("{}进度: {}/{} ({}%)，缓存命中={}，新生成={}，失败={}",
                phase, processed, total, percent, cacheHits, generated, failed);
    }

    private static void abortFingerprintDrain(Exception failure,
            Set<Future<FingerprintBuildResult>> pendingTasks,
            String interruptedMessage, String parallelMessage) throws IOException {
        pendingTasks.forEach(task -> task.cancel(true));
        if (failure instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            throw new IOException(interruptedMessage, failure);
        }
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        throw new IOException(parallelMessage + safeMessage(cause), cause);
    }

    /** Persists the full index, ignoring storage failures so the in-memory snapshot stays usable. */
    private IndexSnapshot persistSnapshot(IndexSnapshot snapshot, boolean onlyIfMissing, String failureMessage) {
        if (onlyIfMissing && fullIndexCache.exists()) {
            return snapshot;
        }
        try {
            return fullIndexCache.save(snapshot);
        } catch (IOException e) {
            logger.warn(failureMessage, safeMessage(e));
            return snapshot;
        }
    }

    /**
     * 是否可以沿用旧倒排表、只补齐变化的部分。
     *
     * <p>posting 只由音频内容决定，标题 / 歌手 / 专辑 / 播放数 / {@code updated_at}
     * 的变化不应触发全量重建。旧曲目允许被删除；仍在曲库中的旧曲目以文件名和大小
     * 确认音频未替换。文件系统复制导致的 mtime 毫秒误差不视为音频变化。</p>
     *
     * <p>只检查已进入索引的曲目。当时没能建立索引的曲目在倒排表里没有任何 posting，
     * 之后补上或更换音频等同于新增曲目；把它算作“音频被替换”会让修复一首坏文件
     * 也必须全量重建。</p>
     */
    private static boolean isAudioIncrementalCatalog(
            List<CatalogEntry> baseCatalog,
            Set<Integer> indexedIds,
            List<CatalogEntry> currentCatalog) {
        Map<Integer, CatalogEntry> currentById = new HashMap<>(currentCatalog.size());
        currentCatalog.forEach(entry -> currentById.put(entry.track.id(), entry));
        for (CatalogEntry oldEntry : baseCatalog) {
            if (!indexedIds.contains(oldEntry.track.id())) {
                continue;
            }
            CatalogEntry currentEntry = currentById.get(oldEntry.track.id());
            if (currentEntry == null) {
                continue;
            }
            if (!sameAudioIdentity(oldEntry.audio(), currentEntry.audio())) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameAudioIdentity(AudioAsset left, AudioAsset right) {
        if (left == null || right == null) {
            return left == right;
        }
        return left.fileName().equals(right.fileName()) && left.size() == right.size();
    }

    private FingerprintBuildResult generateFingerprint(Track track, Path audio) {
        try {
            AudioFingerprintEngine.Fingerprint fingerprint = decoder.decode(
                    audio,
                    config.getMusicRecognitionIndexMaxTrackDurationSeconds(),
                    Duration.ofSeconds(config.getMusicRecognitionIndexFfmpegTimeoutSeconds()));
            // Keep the on-disk cache and completion queue bounded as well as the
            // final inverted index. The denser cap improves recall for short
            // clips taken from long tracks while remaining bounded per worker.
            AudioFingerprintEngine.Fingerprint bounded = limitLandmarks(fingerprint);
            diskCache.save(track.id(), audio, bounded);
            return new FingerprintBuildResult(track, audio, bounded, null);
        } catch (Exception e) {
            return new FingerprintBuildResult(track, audio, null, e);
        }
    }

    private static void addFingerprint(
            Track track,
            Path audio,
            AudioFingerprintEngine.Fingerprint fingerprint,
            AudioFingerprintEngine.Index.Builder indexBuilder,
            TonalFingerprintEngine.Index.Builder tonalBuilder,
            Map<Integer, Track> indexedTracks,
            Map<Integer, TonalFingerprintEngine.TonalFingerprint> tonalFingerprints) {
        AudioFingerprintEngine.Fingerprint bounded = limitLandmarks(fingerprint);
        if (bounded.landmarks().isEmpty()) {
            addTonalFingerprint(track, bounded, tonalBuilder, tonalFingerprints);
            if (tonalFingerprints.containsKey(track.id())) {
                indexedTracks.put(track.id(), track);
            } else {
                logger.debug("歌曲无法生成有效声纹，已跳过 musicId={} path={}", track.id(), audio);
            }
            return;
        }
        indexBuilder.add(track.id(), bounded);
        addTonalFingerprint(track, bounded, tonalBuilder, tonalFingerprints);
        indexedTracks.put(track.id(), track);
    }

    static AudioFingerprintEngine.Fingerprint limitLandmarks(
            AudioFingerprintEngine.Fingerprint fingerprint) {
        // A short query only covers a small time window of a long track.
        // Uniformly keeping 512 landmarks for the whole track leaves too few
        // candidates in that window (a 3-second clip of a 4-minute song has
        // roughly 6). Keep enough density for real microphone queries while
        // the inverted index still has a global posting budget. Very long
        // tracks use a larger per-track budget because their time window
        // otherwise contains proportionally fewer landmarks.
        int maxLandmarks = fingerprint.durationSeconds() > 600d
                ? MAX_LANDMARKS_PER_LONG_TRACK
                : MAX_LANDMARKS_PER_TRACK;
        List<AudioFingerprintEngine.Landmark> landmarks = fingerprint.landmarks();
        if (landmarks.size() <= maxLandmarks) {
            return fingerprint;
        }
        List<AudioFingerprintEngine.Landmark> sampled = new ArrayList<>(maxLandmarks);
        double step = (landmarks.size() - 1d) / (maxLandmarks - 1d);
        for (int i = 0; i < maxLandmarks; i++) {
            sampled.add(landmarks.get((int) Math.round(i * step)));
        }
        return new AudioFingerprintEngine.Fingerprint(
                sampled, fingerprint.sampleCount(), fingerprint.tonal());
    }

    private static List<CatalogEntry> describeCatalog(
            List<Track> catalogTracks,
            Map<Integer, Path> audioFiles) throws IOException {
        List<CatalogEntry> entries = new ArrayList<>(catalogTracks.size());
        for (Track track : catalogTracks) {
            Path audio = audioFiles.get(track.id());
            AudioAsset asset = audio == null ? null : new AudioAsset(
                    audio.getFileName().toString(),
                    Files.size(audio),
                    Files.getLastModifiedTime(audio).toMillis());
            entries.add(new CatalogEntry(track, asset));
        }
        return List.copyOf(entries);
    }

    @Override
    public void close() {
        indexExecutor.shutdownNow();
        fingerprintExecutor.shutdownNow();
        try {
            if (!fingerprintExecutor.awaitTermination(5, TimeUnit.SECONDS)
                    || !indexExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                logger.warn("关闭识曲服务时仍有后台任务未退出");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    public record Track(
            int id,
            String title,
            String artist,
            String album,
            int duration,
            String language,
            String tags,
            String updatedAt) {
    }

    public record RecognitionResult(
            Track track,
            double confidence,
            int matchedLandmarks,
            double offsetSeconds,
            double sampleDurationSeconds) {
    }

    public record IndexStatus(
            boolean ready,
            boolean building,
            int indexedMusic,
            int uniqueHashes,
            long builtAtMillis) {
    }

    interface TrackCatalog {
        List<Track> loadTracks() throws Exception;
    }

    @FunctionalInterface
    interface AudioFileLocator {
        Map<Integer, Path> findAudioFiles(Collection<Integer> musicIds) throws IOException;
    }

    interface FingerprintDecoder {
        AudioFingerprintEngine.Fingerprint decode(Path audio, int maxDurationSeconds, Duration timeout)
                throws IOException, InvalidAudioException, AudioTooLongException;
    }

    record AudioAsset(String fileName, long size, long modifiedAtMillis) {
    }

    record CatalogEntry(Track track, AudioAsset audio) {
    }

    /** @param audio 判定时的音频文件；{@code null} 表示当时没有音频 */
    private record UnindexableTrack(AudioAsset audio, String reason) {
    }

    private boolean isKnownUnindexable(int musicId, AudioAsset audio) {
        UnindexableTrack known = unindexableTracks.get(musicId);
        return known != null && Objects.equals(known.audio, audio);
    }

    /** 记录并逐首写日志；同一曲目、同一音频、同一原因只写一次。 */
    private void rememberUnindexable(Track track, AudioAsset audio, Path file, String reason) {
        UnindexableTrack current = new UnindexableTrack(audio, reason == null ? "" : reason);
        UnindexableTrack previous = unindexableTracks.put(track.id(), current);
        if (!current.equals(previous)) {
            logger.warn("曲目无法建立声纹索引，音频文件变化或服务重启前不再重试: musicId={}, title={}, file={}, reason={}",
                    track.id(), track.title(), file == null ? "-" : file, current.reason);
        }
    }

    /**
     * 数据库时长已超过索引上限时返回原因，否则返回 {@code null}。
     *
     * <p>解码器只能读到超限那一刻才放弃，上限较大时每首超长曲目都要先在堆上攒下上百 MB 的 PCM。
     * 时长未知（0）或未超限的曲目照常解码，由解码器兜底。</p>
     */
    private String overLengthReason(Track track) {
        int limit = config.getMusicRecognitionIndexMaxTrackDurationSeconds();
        return track.duration() > limit
                ? "曲目时长 " + track.duration() + " 秒超过索引上限 " + limit + " 秒"
                : null;
    }

    private static Map<Integer, AudioAsset> audioAssets(List<CatalogEntry> catalogEntries) {
        Map<Integer, AudioAsset> assets = new HashMap<>(catalogEntries.size());
        catalogEntries.forEach(entry -> assets.put(entry.track.id(), entry.audio));
        return assets;
    }

    private record ExactCandidate(
            AudioFingerprintEngine.Match match,
            double offsetSeconds,
            int support,
            int probes) {
    }

    private static final class CandidateAccumulator {
        private final int musicId;
        private AudioFingerprintEngine.Match best;
        private double offsetSeconds;
        private int support;

        private CandidateAccumulator(AudioFingerprintEngine.Match best, double offsetSeconds) {
            this.musicId = best.musicId();
            this.best = best;
            this.offsetSeconds = offsetSeconds;
        }

        private int musicId() {
            return musicId;
        }

        private int support() {
            return support;
        }

        private int aligned() {
            return best.alignedLandmarks();
        }

        private double confidence() {
            return best.confidence();
        }
    }

    private record FingerprintBuildResult(
            Track track,
            Path audio,
            AudioFingerprintEngine.Fingerprint fingerprint,
            Exception failure) {
    }

    record IndexSnapshot(
            AudioFingerprintEngine.Index index,
            TonalFingerprintEngine.Index tonalIndex,
            Map<Integer, Track> tracks,
            Map<Integer, TonalFingerprintEngine.TonalFingerprint> tonalFingerprints,
            List<CatalogEntry> catalogEntries,
            long builtAtMillis) {
        IndexSnapshot {
            tonalIndex = tonalIndex == null ? TonalFingerprintEngine.Index.builder().build() : tonalIndex;
            // 文件映射表与增量分层表按需取值，原样保留；Map.copyOf 会把全曲库声纹物化到堆上。
            tonalFingerprints = tonalFingerprints == null ? Map.of()
                    : tonalFingerprints instanceof MappedTonalFingerprints
                            || tonalFingerprints instanceof LayeredTonalFingerprints
                    ? tonalFingerprints
                    : Map.copyOf(tonalFingerprints);
        }

        /** 创建不包含和声特征的内存快照。 */
        IndexSnapshot(
                AudioFingerprintEngine.Index index,
                Map<Integer, Track> tracks,
                List<CatalogEntry> catalogEntries,
                long builtAtMillis) {
            this(index, null, tracks, Map.of(), catalogEntries, builtAtMillis);
        }
    }

    private static final class DatabaseTrackCatalog implements TrackCatalog {
        private final DatabaseManager databaseManager;

        private DatabaseTrackCatalog(DatabaseManager databaseManager) {
            this.databaseManager = databaseManager;
        }

        @Override
        public List<Track> loadTracks() throws Exception {
            String sql = "SELECT id, title, artist, album, duration, language, tags, updated_at "
                    + "FROM music ORDER BY id";
            List<Track> tracks = new ArrayList<>();
            try (Connection connection = databaseManager.getConnection();
                 PreparedStatement statement = connection.prepareStatement(sql);
                 ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Timestamp updatedAt = result.getTimestamp("updated_at");
                    tracks.add(new Track(
                            result.getInt("id"),
                            nullToEmpty(result.getString("title")),
                            nullToEmpty(result.getString("artist")),
                            nullToEmpty(result.getString("album")),
                            result.getInt("duration"),
                            nullToEmpty(result.getString("language")),
                            nullToEmpty(result.getString("tags")),
                            updatedAt == null
                                    ? ""
                                    : updatedAt.toInstant().toString()));
                }
            }
            return tracks;
        }
    }

    private static final class FfmpegFingerprintDecoder implements FingerprintDecoder {
        private final ConfigManager config;
        private final AudioFingerprintEngine engine;
        private final boolean queryMode;

        private FfmpegFingerprintDecoder(
                ConfigManager config,
                AudioFingerprintEngine engine,
                boolean queryMode) {
            this.config = config;
            this.engine = engine;
            this.queryMode = queryMode;
        }

        @Override
        public AudioFingerprintEngine.Fingerprint decode(Path audio, int maxDurationSeconds, Duration timeout)
                throws IOException, InvalidAudioException, AudioTooLongException {
            String ffmpeg = BundledFfmpegSupport.resolve(
                    config.getVideoRenderFfmpegPath(),
                    config.isVideoRenderPreferBundledFfmpeg());
            List<String> command = List.of(
                    ffmpeg,
                    "-hide_banner",
                    "-loglevel", "error",
                    "-nostdin",
                    "-i", audio.toAbsolutePath().normalize().toString(),
                    "-map", "0:a:0",
                    "-vn",
                    "-sn",
                    "-dn",
                    "-ac", "1",
                    "-ar", String.valueOf(AudioFingerprintEngine.SAMPLE_RATE),
                    "-t", String.valueOf(maxDurationSeconds + 1L),
                    "-f", "s16le",
                    "-acodec", "pcm_s16le",
                    "pipe:1");
            ProcessBuilder processBuilder = new ProcessBuilder(command);
            processBuilder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process process = processBuilder.start();
            CompletableFuture<Void> killer = CompletableFuture.runAsync(
                    () -> killIfAlive(process),
                    CompletableFuture.delayedExecutor(Math.max(1L, timeout.toSeconds()), TimeUnit.SECONDS));

            try (InputStream stdout = process.getInputStream()) {
                long maxSamples = (long) maxDurationSeconds * AudioFingerprintEngine.SAMPLE_RATE;
                AudioFingerprintEngine.Fingerprint fingerprint;
                try {
                    fingerprint = queryMode
                            ? engine.fingerprintQuery(stdout, maxSamples)
                            : engine.fingerprint(stdout, maxSamples);
                } catch (AudioFingerprintEngine.SampleLimitExceededException e) {
                    process.destroyForcibly();
                    throw new AudioTooLongException("音频时长不得超过 " + maxDurationSeconds + " 秒", e);
                }

                boolean exited;
                try {
                    exited = process.waitFor(Math.max(1L, timeout.toSeconds()), TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                    throw new IOException("等待 FFmpeg 解码时被中断", e);
                }
                if (!exited) {
                    process.destroyForcibly();
                    throw new IOException("FFmpeg 解码超时");
                }
                if (process.exitValue() != 0) {
                    throw new InvalidAudioException("无法解码上传的音频");
                }
                return fingerprint;
            } finally {
                killer.cancel(false);
                killIfAlive(process);
            }
        }
    }

    /** Persistent, directly loadable inverted index plus a catalog/audio validity manifest. */
    static final class FullIndexDiskCache {
        private static final int MAGIC = 0x4e464931; // NFI1
        /**
         * v5：经典索引不再写进大端数据流，而是作为一个按 hash 排序的扁平段追加在文件末尾
         * （按 {@link #EXACT_SECTION_ALIGNMENT} 对齐），由 Rust 只读映射。索引页是可回收的
         * 文件页缓存，不再常驻匿名内存；落盘时所有增量层合并成一层。
         */
        private static final int FORMAT_VERSION = 5;
        /** v4：经典索引按层内嵌在数据流里。只读取一次，随即转换成当前格式。 */
        private static final int LAYERED_FORMAT_VERSION = 4;
        private static final int LEGACY_FORMAT_VERSION = 3;
        /** 必须与原生库的 FLAT_ALIGNMENT 一致。 */
        private static final long EXACT_SECTION_ALIGNMENT = 65_536L;
        private static final int MAX_EXACT_LAYERS = 16;
        private static final int MAX_TRACKS = 1_000_000;
        // Panako 的 34-bit 哈希在数万首曲库中会产生大量唯一键；
        // 旧的 1000 万上限会让新索引每次重启都被拒绝并触发全量重建。
        private static final int MAX_HASHES = 400_000_000;
        private static final int MAX_POSTINGS_PER_HASH = 10_000_000;
        private static final long MAX_TOTAL_POSTINGS = 600_000_000L;
        private static final int MAX_TONAL_HASHES = 100_000_000;
        private static final int MAX_TONAL_POSTINGS_PER_HASH = 10_000_000;
        private static final long MAX_TOTAL_TONAL_POSTINGS = 160_000_000L;
        private static final int MAX_TONAL_FRAMES = 2_000_000;
        private static final int MAX_STRING_BYTES = 1024 * 1024;

        private final Path file;

        FullIndexDiskCache(Path file) {
            this.file = file;
        }

        boolean exists() {
            return Files.isRegularFile(file);
        }

        Optional<IndexSnapshot> load(List<CatalogEntry> currentCatalog) {
            Optional<IndexSnapshot> snapshot = load();
            if (snapshot.isEmpty() || !snapshot.get().catalogEntries.equals(currentCatalog)) {
                return Optional.empty();
            }
            return snapshot;
        }

        Optional<IndexSnapshot> load() {
            if (!Files.isRegularFile(file)) {
                return Optional.empty();
            }
            try (FileChannel channel = FileChannel.open(file);
                 CountingInputStream counted = new CountingInputStream(
                         new BufferedInputStream(Channels.newInputStream(channel)));
                 DataInputStream input = new DataInputStream(counted)) {
                if (input.readInt() != MAGIC) {
                    return Optional.empty();
                }
                int formatVersion = input.readInt();
                int algorithmVersion = input.readInt();
                boolean flat = formatVersion == FORMAT_VERSION;
                if (!flat && formatVersion != LAYERED_FORMAT_VERSION && formatVersion != LEGACY_FORMAT_VERSION
                        || algorithmVersion != AudioFingerprintEngine.ALGORITHM_VERSION) {
                    return Optional.empty();
                }

                int catalogCount = readCount(input, MAX_TRACKS, "catalog tracks");
                List<CatalogEntry> storedCatalog = new ArrayList<>(catalogCount);
                for (int i = 0; i < catalogCount; i++) {
                    storedCatalog.add(readCatalogEntry(input));
                }

                Map<Integer, Track> currentTracks = new HashMap<>(storedCatalog.size());
                storedCatalog.forEach(entry -> currentTracks.put(entry.track.id(), entry.track));
                int indexedCount = readCount(input, MAX_TRACKS, "indexed tracks");
                Map<Integer, Track> indexedTracks = new LinkedHashMap<>(indexedCount);
                Set<Integer> indexedIds = new HashSet<>(indexedCount);
                for (int i = 0; i < indexedCount; i++) {
                    int musicId = input.readInt();
                    Track track = currentTracks.get(musicId);
                    if (track == null || !indexedIds.add(musicId)) {
                        throw new IOException("invalid indexed music id: " + musicId);
                    }
                    indexedTracks.put(musicId, track);
                }

                RustFingerprintIndex exactIndex = null;
                int exactLayers = flat ? 0
                        : formatVersion == LEGACY_FORMAT_VERSION
                        ? 1
                        : readCount(input, MAX_EXACT_LAYERS, "exact layers");
                for (int layer = 0; layer < exactLayers; layer++) {
                    int hashCount = readCount(input, MAX_HASHES, "unique hashes");
                    long total = scanPostingCount(channel, counted.position, hashCount);
                    exactIndex = RustFingerprintIndex.read(
                            input, hashCount, total, indexedIds, exactIndex);
                }
                Map<Long, int[]> tonalPostings = new HashMap<>();
                MappedTonalFingerprints.Builder tonalLocations = new MappedTonalFingerprints.Builder();
                Set<Integer> tonalIds = new HashSet<>();
                int tonalHashCount = readCount(input, MAX_TONAL_HASHES, "tonal hashes");
                long totalTonalPostings = 0L;
                long staleTonalPostings = 0L;
                Set<Long> seenTonalHashes = new HashSet<>();
                for (int i = 0; i < tonalHashCount; i++) {
                    long hash = input.readLong();
                    int postingCount = readCount(input, MAX_TONAL_POSTINGS_PER_HASH, "tonal postings");
                    if (postingCount == 0 || totalTonalPostings + postingCount > MAX_TOTAL_TONAL_POSTINGS) {
                        throw new IOException("invalid total tonal posting count");
                    }
                    int[] values = new int[postingCount];
                    int kept = 0;
                    for (int j = 0; j < postingCount; j++) {
                        long posting = input.readLong();
                        int musicId = (int) (posting >>> 32);
                        if (musicId <= 0) {
                            throw new IOException("tonal posting references invalid music id: " + musicId);
                        }
                        if (indexedIds.contains(musicId)) {
                            try {
                                values[kept++] = TonalPostings.pack(musicId, (int) posting);
                            } catch (IllegalArgumentException error) {
                                throw new IOException("tonal posting out of range", error);
                            }
                        }
                    }
                    staleTonalPostings += postingCount - kept;
                    totalTonalPostings += postingCount;
                    if (!seenTonalHashes.add(hash)) {
                        throw new IOException("duplicate tonal hash in persistent index");
                    }
                    if (kept > 0) {
                        tonalPostings.put(hash, kept == postingCount
                                ? values
                                : Arrays.copyOf(values, kept));
                    }
                }
                if (staleTonalPostings > 0) {
                    logger.warn("持久化和声索引含 {} 条已删除曲目的陈旧 posting，已在加载时丢弃",
                            staleTonalPostings);
                }
                int tonalTrackCount = readCount(input, MAX_TRACKS, "tonal tracks");
                for (int i = 0; i < tonalTrackCount; i++) {
                    int musicId = input.readInt();
                    if (!indexedIds.contains(musicId) || !tonalIds.add(musicId)) {
                        throw new IOException("invalid tonal music id: " + musicId);
                    }
                    long sampleCount = input.readLong();
                    int frameCount = readCount(input, MAX_TONAL_FRAMES, "tonal frames");
                    // 只记下位置并跳过数据：声纹留在文件里，查询校验候选曲目时再按需映射读取。
                    tonalLocations.add(musicId, counted.position, frameCount, sampleCount);
                    input.skipNBytes(frameCount * 14L);
                }
                Map<Integer, TonalFingerprintEngine.TonalFingerprint> tonalFingerprints =
                        tonalLocations.map(file);
                if (flat) {
                    // 数据流到此结束；其后是对齐的扁平段，一直到文件末尾。原生侧校验段头与长度。
                    long sectionOffset = Math.ceilDiv(counted.position, EXACT_SECTION_ALIGNMENT)
                            * EXACT_SECTION_ALIGNMENT;
                    exactIndex = RustFingerprintIndex.open(
                            file, sectionOffset, channel.size() - sectionOffset);
                } else if (input.read() != -1) {
                    throw new IOException("persistent index contains trailing data");
                }
                AudioFingerprintEngine.Index index = exactIndex == null
                        ? AudioFingerprintEngine.Index.restore(Map.of(), indexedCount)
                        : AudioFingerprintEngine.Index.restore(exactIndex, indexedCount);
                TonalFingerprintEngine.Index tonalIndex =
                        TonalFingerprintEngine.Index.restorePacked(tonalPostings, indexedCount);
                IndexSnapshot loaded = new IndexSnapshot(
                        index, tonalIndex, Map.copyOf(indexedTracks), tonalFingerprints,
                        List.copyOf(storedCatalog), System.currentTimeMillis());
                return Optional.of(flat ? loaded : convertToCurrentFormat(loaded, exactIndex));
            } catch (Exception e) {
                logger.warn("读取持久化曲库声纹总索引失败，将从单曲缓存重建: file={} error={}",
                        file, safeMessage(e));
                return Optional.empty();
            }
        }

        /** 对同一已打开文件按位置预读目录，不改变输入流位置，也不保留逐哈希对象。 */
        private static long scanPostingCount(FileChannel channel, long position, int hashes) throws IOException {
            ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
            buffer.limit(0);
            long bufferStart = -1;
            long total = 0;
            long fileSize = channel.size();
            for (int i = 0; i < hashes; i++) {
                if (position < bufferStart || position + 12 > bufferStart + buffer.limit()) {
                    buffer.clear();
                    bufferStart = position;
                    while (buffer.hasRemaining()) {
                        int read = channel.read(buffer, position + buffer.position());
                        if (read < 0) {
                            break;
                        }
                    }
                    buffer.flip();
                    if (buffer.remaining() < 12) {
                        throw new IOException("truncated hash directory");
                    }
                }
                int length = buffer.getInt((int) (position - bufferStart) + 8);
                if (length <= 0 || length > MAX_POSTINGS_PER_HASH || total + length > MAX_TOTAL_POSTINGS) {
                    throw new IOException("invalid total posting count");
                }
                total += length;
                position += 12L + length * 8L;
                if (position > fileSize) {
                    throw new IOException("truncated posting data");
                }
            }
            return total;
        }

        /** 记录已写出的字节数；DataOutputStream 自带的计数是 int，超过 2 GiB 会饱和。 */
        private static final class CountingOutputStream extends java.io.FilterOutputStream {
            private long position;

            private CountingOutputStream(java.io.OutputStream output) {
                super(output);
            }

            @Override
            public void write(int value) throws IOException {
                out.write(value);
                position++;
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                out.write(bytes, offset, length);
                position += length;
            }
        }

        private static final class CountingInputStream extends FilterInputStream {
            private long position;

            private CountingInputStream(InputStream input) {
                super(input);
            }

            @Override
            public long skip(long count) throws IOException {
                long skipped = in.skip(count);
                if (skipped > 0) {
                    position += skipped;
                }
                return skipped;
            }

            @Override
            public int read() throws IOException {
                int value = in.read();
                if (value >= 0) {
                    position++;
                }
                return value;
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                int count = in.read(bytes, offset, length);
                if (count > 0) {
                    position += count;
                }
                return count;
            }
        }

        /**
         * 旧格式文件只能整份读进原生堆内存。读完立刻改写成当前格式并换成映射索引，
         * 然后马上归还那几 GiB 内存；转换失败时继续使用已读入的索引。
         */
        private IndexSnapshot convertToCurrentFormat(IndexSnapshot legacy, RustFingerprintIndex legacyExact) {
            try {
                IndexSnapshot converted = save(legacy);
                if (converted.index != legacy.index && legacyExact != null) {
                    // legacy 尚未发布给任何查询线程，这里是它唯一的引用。
                    legacyExact.releaseNow();
                }
                logger.info("已将旧格式声纹总索引转换为内存映射格式: file={}", file);
                return converted;
            } catch (IOException e) {
                logger.warn("旧格式声纹总索引转换失败，本次继续使用内存索引: file={} error={}",
                        file, safeMessage(e));
                return legacy;
            }
        }

        /**
         * 原子地写出整份索引。
         *
         * @return 经典索引与和声声纹都已换成新文件映射的快照：所有增量层合并为一层，已删除曲目的
         *         posting 被清除，原先占用原生堆的增量层、占用 Java 堆的新增声纹随旧快照一起回收。
         *         写出成功但映射失败时返回原快照。
         */
        IndexSnapshot save(IndexSnapshot snapshot) throws IOException {
            Path parent = file.getParent();
            if (parent == null) {
                throw new IOException("persistent index has no parent directory");
            }
            Files.createDirectories(parent);
            if (!(snapshot.index.postingsView() instanceof RustFingerprintIndex exact)) {
                throw new IOException("unexpected classic index implementation");
            }
            Path temp = Files.createTempFile(parent, "library-", ".nfi.tmp");
            BitSet liveIds = new BitSet();
            long[] section;
            MappedTonalFingerprints.Builder tonalLocations = new MappedTonalFingerprints.Builder();
            try {
                try (CountingOutputStream counted = new CountingOutputStream(
                        new BufferedOutputStream(Files.newOutputStream(temp)));
                     DataOutputStream output = new DataOutputStream(counted)) {
                    output.writeInt(MAGIC);
                    output.writeInt(FORMAT_VERSION);
                    output.writeInt(AudioFingerprintEngine.ALGORITHM_VERSION);
                    output.writeInt(snapshot.catalogEntries.size());
                    for (CatalogEntry entry : snapshot.catalogEntries) {
                        writeCatalogEntry(output, entry);
                    }

                    List<Integer> indexedIds = snapshot.tracks.keySet().stream().sorted().toList();
                    output.writeInt(indexedIds.size());
                    for (int musicId : indexedIds) {
                        output.writeInt(musicId);
                    }
                    // 增量索引在内存里保留已删除曲目的旧 posting（查询时按曲目快照过滤）。
                    // 落盘时必须清掉：文件里的 posting 只能引用上面写出的 indexedIds。
                    indexedIds.forEach(liveIds::set);
                    IntPredicate live = musicId -> musicId > 0 && liveIds.get(musicId);

                    snapshot.tonalIndex.writeTo(output, live);

                    List<Integer> tonalIds = snapshot.tonalFingerprints.keySet().stream().sorted().toList();
                    output.writeInt(tonalIds.size());
                    for (int musicId : tonalIds) {
                        TonalFingerprintEngine.TonalFingerprint fingerprint =
                                snapshot.tonalFingerprints.get(musicId);
                        output.writeInt(musicId);
                        output.writeLong(fingerprint.sampleCount());
                        output.writeInt(fingerprint.frameCount());
                        tonalLocations.add(musicId, counted.position,
                                fingerprint.frameCount(), fingerprint.sampleCount());
                        output.write(fingerprint.chroma(), 0, fingerprint.frameCount() * 12);
                        output.write(fingerprint.chords(), 0, fingerprint.frameCount());
                        output.write(fingerprint.pitches(), 0, fingerprint.frameCount());
                    }
                }
                // 经典索引由原生侧流式归并成扁平段，追加在数据流之后。
                section = exact.exportFlat(temp, liveIds);
                moveAtomically(temp, file);
            } finally {
                Files.deleteIfExists(temp);
            }
            try {
                RustFingerprintIndex mapped = RustFingerprintIndex.open(file, section[0], section[1]);
                return new IndexSnapshot(
                        AudioFingerprintEngine.Index.restore(mapped, snapshot.tracks.size()),
                        snapshot.tonalIndex, snapshot.tracks, tonalLocations.map(file),
                        snapshot.catalogEntries, snapshot.builtAtMillis);
            } catch (IOException e) {
                logger.warn("声纹总索引已写出但映射失败，本次继续使用内存索引: file={} error={}",
                        file, safeMessage(e));
                return snapshot;
            }
        }

        private static void writeCatalogEntry(DataOutputStream output, CatalogEntry entry) throws IOException {
            Track track = entry.track;
            output.writeInt(track.id());
            writeString(output, track.title());
            writeString(output, track.artist());
            writeString(output, track.album());
            output.writeInt(track.duration());
            writeString(output, track.language());
            writeString(output, track.tags());
            writeString(output, track.updatedAt());
            output.writeBoolean(entry.audio != null);
            if (entry.audio != null) {
                writeString(output, entry.audio.fileName());
                output.writeLong(entry.audio.size());
                output.writeLong(entry.audio.modifiedAtMillis());
            }
        }

        private static CatalogEntry readCatalogEntry(DataInputStream input) throws IOException {
            Track track = new Track(
                    input.readInt(), readString(input), readString(input), readString(input), input.readInt(),
                    readString(input), readString(input), readString(input));
            AudioAsset audio = input.readBoolean()
                    ? new AudioAsset(readString(input), input.readLong(), input.readLong())
                    : null;
            return new CatalogEntry(track, audio);
        }

        private static void writeString(DataOutputStream output, String value) throws IOException {
            byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_STRING_BYTES) {
                throw new IOException("persistent index string is too large");
            }
            output.writeInt(bytes.length);
            output.write(bytes);
        }

        private static String readString(DataInputStream input) throws IOException {
            int length = readCount(input, MAX_STRING_BYTES, "string bytes");
            byte[] bytes = new byte[length];
            input.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }

        private static int readCount(DataInputStream input, int maximum, String label) throws IOException {
            int count = input.readInt();
            if (count < 0 || count > maximum) {
                throw new IOException("invalid " + label + " count: " + count);
            }
            return count;
        }
    }

    static final class FingerprintDiskCache {
        private static final int MAGIC = 0x4e465031; // NFP1
        private static final int TONAL_MAGIC = 0x4e465431; // NFT1
        private static final int MAX_CACHED_LANDMARKS = 2_000_000;
        private static final int MAX_CACHED_TONAL_FRAMES = 2_000_000;

        private final Path directory;
        /** 串行构建时复用的读缓冲，避免为每首歌分配临时数组。 */
        private long[] readHashes = new long[0];
        private int[] readTimes = new int[0];

        FingerprintDiskCache(Path directory) {
            this.directory = directory;
        }

        /** 一条可用缓存的内容：经典 posting 已直接写入构建器，这里只带回和声声纹。 */
        record CachedFingerprint(TonalFingerprintEngine.TonalFingerprint tonal, int postings) {
        }

        /**
         * 把一条磁盘声纹直接写入索引构建器，不创建 {@link AudioFingerprintEngine.Landmark} 列表。
         *
         * <p>50k 曲库重建时逐首调用；复用读缓冲可以避免为每首歌分配上千个临时对象。
         * 构建由 {@code indexExecutor} 串行驱动，因此这里的缓冲不需要额外同步。</p>
         *
         * @return 缓存有效时返回和声声纹与写入的 posting 数；{@code null} 表示缓存缺失、
         *         已失效或缺少和声声纹，调用方需要重新解码
         */
        CachedFingerprint addToIndex(int musicId, Path audio, AudioFingerprintEngine.Index.Builder builder) {
            Path cacheFile = cacheFile(musicId);
            if (!Files.isRegularFile(cacheFile)) {
                return null;
            }
            try (DataInputStream input = new DataInputStream(
                    new BufferedInputStream(Files.newInputStream(cacheFile)))) {
                if (input.readInt() != MAGIC
                        || input.readInt() != AudioFingerprintEngine.ALGORITHM_VERSION
                        || input.readInt() != musicId
                        || input.readLong() != Files.size(audio)
                        || input.readLong() != Files.getLastModifiedTime(audio).toMillis()
                        || !input.readUTF().equals(audio.getFileName().toString())) {
                    return null;
                }
                long sampleCount = input.readLong();
                int count = input.readInt();
                if (sampleCount < 0 || count < 0 || count > MAX_CACHED_LANDMARKS) {
                    return null;
                }
                if (readHashes.length < count) {
                    readHashes = new long[count];
                    readTimes = new int[count];
                }
                for (int i = 0; i < count; i++) {
                    readHashes[i] = input.readLong();
                    readTimes[i] = input.readInt();
                    input.readInt(); // frequencyBin：只用于展示，倒排索引不需要
                }
                TonalFingerprintEngine.TonalFingerprint tonal = readTonal(input, sampleCount);
                if (input.read() != -1) {
                    return null;
                }
                if (tonal.frameCount() == 0) {
                    return null;
                }
                int postings = appendLandmarks(builder, musicId, count, sampleCount);
                return new CachedFingerprint(tonal, postings);
            } catch (Exception e) {
                logger.debug("读取声纹缓存失败 musicId={} cache={}: {}", musicId, cacheFile, safeMessage(e));
                return null;
            }
        }

        /** 按 {@code limitLandmarks} 相同的抽样规则写入经典 posting。 */
        private int appendLandmarks(
                AudioFingerprintEngine.Index.Builder builder,
                int musicId,
                int count,
                long sampleCount) {
            if (count == 0) {
                return 0;
            }
            int maxLandmarks = sampleCount / (double) AudioFingerprintEngine.SAMPLE_RATE > 600d
                    ? MAX_LANDMARKS_PER_LONG_TRACK
                    : MAX_LANDMARKS_PER_TRACK;
            boolean sample = count > maxLandmarks;
            double step = sample ? (count - 1d) / (maxLandmarks - 1d) : 0d;
            int kept = 0;
            int written = 0;
            try (AudioFingerprintEngine.Index.Builder.TrackAppender appender =
                         builder.beginTrack(musicId, true)) {
                for (int i = 0; i < count; i++) {
                    if (sample) {
                        if (kept >= maxLandmarks) {
                            break;
                        }
                        if (i != (int) Math.round(kept * step)) {
                            continue;
                        }
                    }
                    kept++;
                    if (appender.add(readHashes[i], readTimes[i])) {
                        written++;
                    }
                }
            }
            return written;
        }

        private static TonalFingerprintEngine.TonalFingerprint readTonal(
                DataInputStream input, long sampleCount) throws IOException {
            int marker = input.readInt();
            int tonalVersion = input.readInt();
            if (marker != TONAL_MAGIC || tonalVersion != TonalFingerprintEngine.ALGORITHM_VERSION) {
                throw new IOException("unsupported tonal fingerprint version");
            }
            int tonalFrames = readIndexCount(input, MAX_CACHED_TONAL_FRAMES, "tonal frames");
            byte[] chroma = new byte[tonalFrames * 12];
            byte[] chords = new byte[tonalFrames];
            byte[] pitches = new byte[tonalFrames];
            input.readFully(chroma);
            input.readFully(chords);
            input.readFully(pitches);
            return new TonalFingerprintEngine.TonalFingerprint(
                    chroma, chords, pitches, tonalFrames, sampleCount);
        }

        Optional<AudioFingerprintEngine.Fingerprint> load(int musicId, Path audio) {
            Path cacheFile = cacheFile(musicId);
            if (!Files.isRegularFile(cacheFile)) {
                return Optional.empty();
            }
            try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(cacheFile)))) {
                if (input.readInt() != MAGIC
                        || input.readInt() != AudioFingerprintEngine.ALGORITHM_VERSION
                        || input.readInt() != musicId
                        || input.readLong() != Files.size(audio)
                        || input.readLong() != Files.getLastModifiedTime(audio).toMillis()
                        || !input.readUTF().equals(audio.getFileName().toString())) {
                    return Optional.empty();
                }
                long sampleCount = input.readLong();
                int count = input.readInt();
                if (sampleCount < 0 || count < 0 || count > MAX_CACHED_LANDMARKS) {
                    return Optional.empty();
                }
                List<AudioFingerprintEngine.Landmark> landmarks = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    landmarks.add(new AudioFingerprintEngine.Landmark(
                            input.readLong(),
                            input.readInt(),
                            input.readInt()));
                }
                TonalFingerprintEngine.TonalFingerprint tonal = readTonal(input, sampleCount);
                if (input.read() != -1) {
                    throw new IOException("fingerprint cache contains trailing data");
                }
                return Optional.of(new AudioFingerprintEngine.Fingerprint(landmarks, sampleCount, tonal));
            } catch (Exception e) {
                logger.debug("读取声纹缓存失败 musicId={} cache={}: {}", musicId, cacheFile, safeMessage(e));
                return Optional.empty();
            }
        }

        void save(int musicId, Path audio, AudioFingerprintEngine.Fingerprint fingerprint) throws IOException {
            Files.createDirectories(directory);
            Path target = cacheFile(musicId);
            Path temp = Files.createTempFile(directory, musicId + "-", ".tmp");
            try {
                try (DataOutputStream output = new DataOutputStream(
                        new BufferedOutputStream(Files.newOutputStream(temp)))) {
                    output.writeInt(MAGIC);
                    output.writeInt(AudioFingerprintEngine.ALGORITHM_VERSION);
                    output.writeInt(musicId);
                    output.writeLong(Files.size(audio));
                    output.writeLong(Files.getLastModifiedTime(audio).toMillis());
                    output.writeUTF(audio.getFileName().toString());
                    output.writeLong(fingerprint.sampleCount());
                    output.writeInt(fingerprint.landmarks().size());
                    for (AudioFingerprintEngine.Landmark landmark : fingerprint.landmarks()) {
                        output.writeLong(landmark.hash());
                        output.writeInt(landmark.timeFrame());
                        output.writeInt(landmark.frequencyBin());
                    }
                    TonalFingerprintEngine.TonalFingerprint tonal = fingerprint.tonal();
                    output.writeInt(TONAL_MAGIC);
                    output.writeInt(TonalFingerprintEngine.ALGORITHM_VERSION);
                    output.writeInt(tonal.frameCount());
                    int chromaBytes = tonal.frameCount() * 12;
                    output.write(tonal.chroma(), 0, chromaBytes);
                    output.write(tonal.chords(), 0, tonal.frameCount());
                    output.write(tonal.pitches(), 0, tonal.frameCount());
                }
                moveAtomically(temp, target);
            } finally {
                Files.deleteIfExists(temp);
            }
        }

        private static int readIndexCount(DataInputStream input, int maximum, String label)
                throws IOException {
            int count = input.readInt();
            if (count < 0 || count > maximum) {
                throw new IOException("invalid " + label + " count: " + count);
            }
            return count;
        }

        private Path cacheFile(int musicId) {
            return directory.resolve(musicId + ".nfp");
        }

        void prune(Set<Integer> validMusicIds) {
            if (!Files.isDirectory(directory)) {
                return;
            }
            try (var files = Files.list(directory)) {
                files.filter(Files::isRegularFile).forEach(path -> {
                    String name = path.getFileName().toString();
                    if (!name.endsWith(".nfp")) {
                        return;
                    }
                    int musicId;
                    try {
                        musicId = Integer.parseInt(name.substring(0, name.length() - 4));
                    } catch (NumberFormatException ignored) {
                        return;
                    }
                    if (!validMusicIds.contains(musicId)) {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException e) {
                            logger.warn("删除过期单曲声纹缓存失败 cache={}: {}", path, safeMessage(e));
                        }
                    }
                });
            } catch (IOException e) {
                logger.warn("清理过期单曲声纹缓存失败 directory={}: {}", directory, safeMessage(e));
            }
        }
    }

    public static final class InvalidAudioException extends Exception {
        public InvalidAudioException(String message) {
            super(message);
        }
    }

    public static final class AudioTooLongException extends Exception {
        public AudioTooLongException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class BusyException extends Exception {
        public BusyException(String message) {
            super(message);
        }
    }

    public static final class IndexUnavailableException extends Exception {
        public IndexUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static void killIfAlive(Process process) {
        if (process.isAlive()) {
            process.destroyForcibly();
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String safeMessage(Throwable error) {
        String message = error == null ? null : error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private static Throwable unwrapCompletion(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
