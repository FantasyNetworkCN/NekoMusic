package com.neko.music.service;

import com.neko.music.config.ConfigManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MusicRecognitionIndexRefreshTest {
    @TempDir
    Path tempDirectory;

    @Test
    void streamingRecognitionOnlyReadsTheValidBufferPrefix() throws Exception {
        short[] samples = new short[8 * AudioFingerprintEngine.SAMPLE_RATE];
        byte[] padded = new byte[samples.length * 2 + 257];
        Random random = new Random(20261120);
        random.nextBytes(padded);
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) ((padded[i * 2] & 0xff) | (padded[i * 2 + 1] << 8));
        }
        MutableCatalog catalog = new MutableCatalog(List.of(track(1)), false);
        FakeDecoder decoder = new FakeDecoder();
        decoder.put("1.mp3", new AudioFingerprintEngine().fingerprint(samples));
        MusicRecognitionService service = service(catalog, decoder, Map.of(1, audioFile("1.mp3")));
        try {
            service.warmUp();
            awaitIndexed(service, 1, 10);
            var prefix = service.recognizePcm16k(padded, samples.length * 2);
            assertTrue(prefix.isPresent());
            assertEquals(service.recognizePcm16k(Arrays.copyOf(padded, samples.length * 2)), prefix);
            assertThrows(MusicRecognitionService.InvalidAudioException.class,
                    () -> service.recognizePcm16k(padded));
            for (int invalid : new int[]{-1, 0, 1, padded.length + 1}) {
                assertThrows(MusicRecognitionService.InvalidAudioException.class,
                        () -> service.recognizePcm16k(padded, invalid));
            }
        } finally {
            service.close();
        }
    }

    @Test
    void publishesFirstBuildEvenIfCatalogChangesDuringBuildAndKeepsServingIt() throws Exception {
        MutableCatalog catalog = new MutableCatalog(List.of(track(1), track(2)), true);
        FakeDecoder decoder = new FakeDecoder();
        decoder.put("1.mp3", fingerprint(100_000));
        decoder.put("2.mp3", fingerprint(200_000));
        decoder.put("query1.wav", fingerprint(100_000));
        decoder.blockOnce("1.mp3");

        Map<Integer, Path> audioFiles = new ConcurrentHashMap<>();
        audioFiles.put(1, audioFile("1.mp3"));
        audioFiles.put(2, audioFile("2.mp3"));
        MusicRecognitionService service = service(catalog, decoder, audioFiles);
        try {
            service.warmUp();
            assertTrue(decoder.awaitBlocked(5), "initial build should reach the blocked track");

            // Simulate an ingest while the first full build is still running.
            service.invalidateIndex();
            decoder.release();

            assertTrue(catalog.awaitSecondLoad(10),
                    "the follow-up build should start after the invalidated build finishes");
            assertTrue(service.status().ready(), "the completed snapshot must be published before the follow-up build");
            assertEquals(2, service.status().indexedMusic());

            Optional<MusicRecognitionService.RecognitionResult> result =
                    service.recognize(tempDirectory.resolve("query1.wav"));
            assertTrue(result.isPresent(), "old index should serve recognition while the follow-up build is blocked");
            assertEquals(1, result.orElseThrow().track().id());
        } finally {
            catalog.releaseSecondLoad();
            decoder.release();
            service.close();
        }
    }

    @Test
    void keepsExistingIndexQueryableWhileOnlyNewTracksAreBeingBuilt() throws Exception {
        MutableCatalog catalog = new MutableCatalog(List.of(track(1), track(2)), false);
        FakeDecoder decoder = new FakeDecoder();
        decoder.put("1.mp3", fingerprint(100_000));
        decoder.put("2.mp3", fingerprint(200_000));
        decoder.put("query1.wav", fingerprint(100_000));
        decoder.put("3.mp3", fingerprint(300_000));
        decoder.put("query3.wav", fingerprint(300_000));

        Map<Integer, Path> audioFiles = new ConcurrentHashMap<>();
        audioFiles.put(1, audioFile("1.mp3"));
        audioFiles.put(2, audioFile("2.mp3"));
        MusicRecognitionService service = service(catalog, decoder, audioFiles);
        try {
            service.warmUp();
            awaitIndexed(service, 2, 10);

            catalog.add(track(3));
            audioFiles.put(3, audioFile("3.mp3"));
            decoder.blockOnce("3.mp3");
            service.invalidateIndex();
            assertTrue(decoder.awaitBlocked(5), "new-track build should reach the blocked track");

            assertTrue(service.status().ready(), "old index must remain ready while new tracks are built");
            Optional<MusicRecognitionService.RecognitionResult> oldResult =
                    service.recognize(tempDirectory.resolve("query1.wav"));
            assertTrue(oldResult.isPresent(), "recognition must keep working during the new-track build");
            assertEquals(1, oldResult.orElseThrow().track().id());

            decoder.release();
            awaitIndexed(service, 3, 10);

            Optional<MusicRecognitionService.RecognitionResult> newResult =
                    service.recognize(tempDirectory.resolve("query3.wav"));
            assertTrue(newResult.isPresent(), "newly indexed track should be matchable after the swap");
            assertEquals(3, newResult.orElseThrow().track().id());
        } finally {
            decoder.release();
            service.close();
        }
    }

    @Test
    void publishesPersistedIndexBeforeRefreshingAChangedCatalog() throws Exception {
        MutableCatalog initialCatalog = new MutableCatalog(List.of(track(1), track(2)), false);
        FakeDecoder initialDecoder = new FakeDecoder();
        initialDecoder.put("1.mp3", fingerprint(100_000));
        initialDecoder.put("2.mp3", fingerprint(200_000));
        initialDecoder.put("query1.wav", fingerprint(100_000));

        Map<Integer, Path> audioFiles = new ConcurrentHashMap<>();
        audioFiles.put(1, audioFile("1.mp3"));
        audioFiles.put(2, audioFile("2.mp3"));
        MusicRecognitionService first = service(initialCatalog, initialDecoder, audioFiles);
        try {
            first.warmUp();
            awaitIndexed(first, 2, 10);
        } finally {
            first.close();
        }

        MutableCatalog changedCatalog = new MutableCatalog(List.of(track(1), track(2), track(3)), false);
        FakeDecoder changedDecoder = new FakeDecoder();
        changedDecoder.put("1.mp3", fingerprint(100_000));
        changedDecoder.put("2.mp3", fingerprint(200_000));
        changedDecoder.put("3.mp3", fingerprint(300_000));
        changedDecoder.put("query1.wav", fingerprint(100_000));
        changedDecoder.blockOnce("3.mp3");
        audioFiles.put(3, audioFile("3.mp3"));
        MusicRecognitionService restarted = service(changedCatalog, changedDecoder, audioFiles);
        try {
            restarted.warmUp();
            assertTrue(changedDecoder.awaitBlocked(5),
                    "changed catalog refresh should reach the blocked new track");
            assertTrue(restarted.status().ready(),
                    "persisted index must be published before the catalog refresh completes");
            Optional<MusicRecognitionService.RecognitionResult> result =
                    restarted.recognize(tempDirectory.resolve("query1.wav"));
            assertTrue(result.isPresent(), "persisted index should serve while the refresh is blocked");
            assertEquals(1, result.orElseThrow().track().id());
        } finally {
            changedDecoder.release();
            restarted.close();
        }
    }

    @Test
    void lowMemoryModeStillBuildsIncrementalIndexForNewTracks() throws Exception {
        MutableCatalog initialCatalog = new MutableCatalog(List.of(track(1), track(2)), false);
        FakeDecoder initialDecoder = new FakeDecoder();
        initialDecoder.put("1.mp3", fingerprint(100_000));
        initialDecoder.put("2.mp3", fingerprint(200_000));
        Path one = Files.writeString(audioFile("1.mp3"), "1.mp3");
        Path two = Files.writeString(audioFile("2.mp3"), "2.mp3");
        Map<Integer, Path> audioFiles = Map.of(1, one, 2, two);
        MusicRecognitionService first = service(initialCatalog, initialDecoder, audioFiles);
        try {
            first.warmUp();
            awaitIndexed(first, 2, 10);
        } finally {
            first.close();
        }

        ConfigManager lowMemoryConfig = new ConfigManager();
        lowMemoryConfig.applyOverrides(Map.of(
                "music_recognition.index_auto_full_rebuild_enabled", "false"));
        FakeDecoder queryDecoder = new FakeDecoder();
        queryDecoder.put("3.mp3", fingerprint(300_000));
        queryDecoder.put("query3.wav", fingerprint(300_000));
        queryDecoder.put("query1.wav", fingerprint(100_000));
        MutableCatalog changedCatalog = new MutableCatalog(List.of(track(1), track(2), track(3)), false);
        Map<Integer, Path> changedAudioFiles = Map.of(
                1, one,
                2, two,
                3, Files.writeString(audioFile("3.mp3"), "3.mp3"));
        MusicRecognitionService restarted = service(
                changedCatalog, queryDecoder, changedAudioFiles,
                new MusicRecognitionService.FullIndexDiskCache(tempDirectory.resolve("library.nfi")),
                lowMemoryConfig);
        try {
            restarted.warmUp();
            awaitIndexed(restarted, 3, 10);
            assertEquals(1, queryDecoder.decodeCount(),
                    "低内存模式应只解码新增曲目");
            Optional<MusicRecognitionService.RecognitionResult> result =
                    restarted.recognize(tempDirectory.resolve("query3.wav"));
            assertTrue(result.isPresent(), "增量加入的新曲目应可识曲");
            assertEquals(3, result.orElseThrow().track().id());
        } finally {
            restarted.close();
        }
    }

    @Test
    void lowMemoryModeDefersFullRebuildForChangedAudio() throws Exception {
        MutableCatalog initialCatalog = new MutableCatalog(List.of(track(1), track(2)), false);
        FakeDecoder initialDecoder = new FakeDecoder();
        initialDecoder.put("1.mp3", fingerprint(100_000));
        initialDecoder.put("2.mp3", fingerprint(200_000));
        Path one = Files.writeString(audioFile("1.mp3"), "1.mp3");
        Path two = Files.writeString(audioFile("2.mp3"), "2.mp3");
        Map<Integer, Path> audioFiles = Map.of(1, one, 2, two);
        MusicRecognitionService first = service(initialCatalog, initialDecoder, audioFiles);
        try {
            first.warmUp();
            awaitIndexed(first, 2, 10);
        } finally {
            first.close();
        }

        Files.writeString(audioFiles.get(1), "replaced-audio");
        ConfigManager lowMemoryConfig = new ConfigManager();
        lowMemoryConfig.applyOverrides(Map.of(
                "music_recognition.index_auto_full_rebuild_enabled", "false"));
        FakeDecoder queryDecoder = new FakeDecoder();
        queryDecoder.put("query1.wav", fingerprint(100_000));
        MusicRecognitionService restarted = service(
                new MutableCatalog(List.of(track(1), track(2)), false),
                queryDecoder, audioFiles,
                new MusicRecognitionService.FullIndexDiskCache(tempDirectory.resolve("library.nfi")),
                lowMemoryConfig);
        try {
            restarted.warmUp();
            awaitIndexed(restarted, 2, 10);
            assertEquals(0, queryDecoder.decodeCount(),
                    "结构性音频变化不应在主进程触发全量解码");
            Optional<MusicRecognitionService.RecognitionResult> result =
                    restarted.recognize(tempDirectory.resolve("query1.wav"));
            assertTrue(result.isPresent(), "跳过全量重建后旧索引仍应可用");
            assertEquals(1, result.orElseThrow().track().id());
        } finally {
            restarted.close();
        }
    }

    @Test
    void lowMemoryModeAppliesAddedAndRemovedTracks() throws Exception {
        Path one = Files.writeString(audioFile("1.mp3"), "1.mp3");
        Path two = Files.writeString(audioFile("2.mp3"), "2.mp3");
        Path three = Files.writeString(audioFile("3.mp3"), "3.mp3");
        Map<Integer, Path> initialAudioFiles = Map.of(1, one, 2, two, 3, three);
        FakeDecoder initialDecoder = new FakeDecoder();
        initialDecoder.put("1.mp3", fingerprint(100_000));
        initialDecoder.put("2.mp3", fingerprint(200_000));
        initialDecoder.put("3.mp3", fingerprint(300_000));
        MusicRecognitionService first = service(
                new MutableCatalog(List.of(track(1), track(2), track(3)), false),
                initialDecoder, initialAudioFiles);
        try {
            first.warmUp();
            awaitIndexed(first, 3, 10);
        } finally {
            first.close();
        }

        ConfigManager lowMemoryConfig = new ConfigManager();
        lowMemoryConfig.applyOverrides(Map.of(
                "music_recognition.index_auto_full_rebuild_enabled", "false"));
        FakeDecoder queryDecoder = new FakeDecoder();
        queryDecoder.put("4.mp3", fingerprint(400_000));
        queryDecoder.put("query4.wav", fingerprint(400_000));
        queryDecoder.put("query2.wav", fingerprint(200_000));
        Path four = Files.writeString(audioFile("4.mp3"), "4.mp3");
        MusicRecognitionService restarted = service(
                new MutableCatalog(List.of(track(1), track(3), track(4)), false),
                queryDecoder, Map.of(1, one, 3, three, 4, four),
                new MusicRecognitionService.FullIndexDiskCache(tempDirectory.resolve("library.nfi")),
                lowMemoryConfig);
        try {
            restarted.warmUp();
            awaitIndexed(restarted, 4, 10);
            Optional<MusicRecognitionService.RecognitionResult> added =
                    restarted.recognize(tempDirectory.resolve("query4.wav"));
            assertTrue(added.isPresent(), "新增曲目应通过低内存增量进入索引");
            assertEquals(4, added.orElseThrow().track().id());
            assertTrue(restarted.recognize(tempDirectory.resolve("query2.wav")).isEmpty(),
                    "删除曲目的陈旧 posting 不应继续返回结果");
        } finally {
            restarted.close();
        }
    }

    @Test
    void metadataOnlyCatalogChangesReuseIndexWithoutRewriteOrDecode() throws Exception {
        MusicRecognitionService.Track track = track(1);
        Path audio = audioFile("1.mp3");
        Path indexFile = tempDirectory.resolve("metadata-library.nfi");
        FakeDecoder decoder = new FakeDecoder();
        decoder.put("1.mp3", fingerprint(100_000));
        decoder.put("query.wav", fingerprint(100_000));
        MusicRecognitionService.FullIndexDiskCache fullIndexCache =
                new MusicRecognitionService.FullIndexDiskCache(indexFile);
        MutableCatalog catalog = new MutableCatalog(List.of(track), false);
        MusicRecognitionService service = service(catalog, decoder, Map.of(1, audio), fullIndexCache);
        try {
            service.warmUp();
            awaitIndexed(service, 1, 5);
            int decodesAfterFirstBuild = decoder.decodeCount();
            long persistedAt = Files.getLastModifiedTime(indexFile).toMillis();
            int hashes = service.status().uniqueHashes();

            // 播放计数 / 标题更新只改 updated_at 与元数据，不应重建 posting 或重写索引文件。
            catalog.rename(1, "Renamed after play count");
            service.invalidateIndex();
            assertTrue(catalog.awaitLoadCount(2, 5), "the refresh should re-read the catalog");
            awaitIndexed(service, 1, 5);

            assertEquals(decodesAfterFirstBuild, decoder.decodeCount(),
                    "metadata-only changes must not decode audio again");
            assertTrue(service.status().ready(), "the reused index must stay ready");
            assertEquals(hashes, service.status().uniqueHashes(), "postings must be reused");
            assertEquals(persistedAt, Files.getLastModifiedTime(indexFile).toMillis(),
                    "metadata-only changes must not rewrite the persisted index");

            Optional<MusicRecognitionService.RecognitionResult> result =
                    service.recognize(tempDirectory.resolve("query.wav"));
            assertTrue(result.isPresent(), "reused index must keep serving recognition");
            assertEquals("Renamed after play count", result.orElseThrow().track().title(),
                    "catalog metadata should be refreshed without rebuilding postings");
        } finally {
            service.close();
        }
    }

    @Test
    void unindexableTracksAreNotRetriedUntilTheirAudioChanges() throws Exception {
        Map<Integer, Path> audioFiles = new ConcurrentHashMap<>();
        audioFiles.put(1, audioFile("1.mp3"));
        audioFiles.put(2, audioFile("2.mp3"));   // 解码失败：解码器里没有它
        audioFiles.put(4, audioFile("4.mp3"));   // 能解码，但提取不到任何特征
        FakeDecoder decoder = new FakeDecoder();
        decoder.put("1.mp3", fingerprint(100_000));
        decoder.put("4.mp3", new AudioFingerprintEngine.Fingerprint(
                List.of(), 8L * AudioFingerprintEngine.SAMPLE_RATE));
        // 曲目 3 在数据库里但没有音频文件。
        MutableCatalog catalog = new MutableCatalog(List.of(track(1), track(2), track(3), track(4)), false);
        ConfigManager incrementalOnly = new ConfigManager();
        incrementalOnly.applyOverrides(Map.of(
                "music_recognition.index_auto_full_rebuild_enabled", "false"));
        MusicRecognitionService service = service(catalog, decoder, audioFiles,
                new MusicRecognitionService.FullIndexDiskCache(tempDirectory.resolve("library.nfi")),
                incrementalOnly);
        MusicRecognitionService bootstrap = service(catalog, decoder, audioFiles);
        try {
            // 先由允许全量构建的实例生成首份索引，再由线上同款“禁止服务内全量重建”的实例接手。
            bootstrap.warmUp();
            awaitIndexed(bootstrap, 1, 10);
        } finally {
            bootstrap.close();
        }
        try {
            service.warmUp();
            awaitIndexed(service, 1, 10);
            int loads = catalog.loadCount.get();

            // 重启后的第一次元数据变化：三首进不了索引的曲目各重试一次，并被记住。
            catalog.rename(1, "Played once");
            service.invalidateIndex();
            assertTrue(catalog.awaitLoadCount(++loads, 5));
            awaitIndexed(service, 1, 10);
            int decodesAfterFirstRetry = decoder.decodeCount();

            // 之后每次元数据变化（线上是每几分钟一次）都不应再解码它们。
            for (int round = 0; round < 3; round++) {
                catalog.rename(1, "Played again " + round);
                service.invalidateIndex();
                assertTrue(catalog.awaitLoadCount(++loads, 5));
                awaitIndexed(service, 1, 10);
            }
            assertEquals(decodesAfterFirstRetry, decoder.decodeCount(),
                    "音频未变化的不可索引曲目不得在每次刷新时重新解码");

            // 修复曲目 2 的音频：只有它被重新解码并进入索引，不需要全量重建。
            audioFiles.put(2, Files.writeString(tempDirectory.resolve("2.mp3"), "2.mp3 repaired"));
            decoder.put("2.mp3", fingerprint(200_000));
            decoder.put("query2.wav", fingerprint(200_000));
            catalog.rename(1, "After repair");
            service.invalidateIndex();
            assertTrue(catalog.awaitLoadCount(++loads, 5));
            awaitIndexed(service, 2, 10);
            assertEquals(decodesAfterFirstRetry + 1, decoder.decodeCount(),
                    "音频更换后只重试这一首");
            int decodesBeforeQuery = decoder.decodeCount();
            assertEquals(2, service.recognize(tempDirectory.resolve("query2.wav"))
                    .orElseThrow().track().id());
            assertEquals(decodesBeforeQuery + 1, decoder.decodeCount());

            // 给曲目 3 补上音频：同样只处理这一首。
            audioFiles.put(3, audioFile("3.mp3"));
            decoder.put("3.mp3", fingerprint(300_000));
            catalog.rename(1, "After upload");
            service.invalidateIndex();
            assertTrue(catalog.awaitLoadCount(++loads, 5));
            awaitIndexed(service, 3, 10);
            assertEquals(decodesBeforeQuery + 2, decoder.decodeCount());
        } finally {
            service.close();
        }
    }

    @Test
    void tracksLongerThanTheIndexLimitAreSkippedWithoutDecoding() throws Exception {
        MusicRecognitionService.Track tooLong = new MusicRecognitionService.Track(
                5, "Hour-long mix", "Artist", "Album", 1_000, "", "", "2026-11-18T00:00:00Z");
        Map<Integer, Path> audioFiles = new ConcurrentHashMap<>();
        audioFiles.put(1, audioFile("1.mp3"));
        audioFiles.put(5, audioFile("5.mp3"));
        FakeDecoder decoder = new FakeDecoder();
        decoder.put("1.mp3", fingerprint(100_000));
        decoder.put("5.mp3", fingerprint(500_000));
        MutableCatalog catalog = new MutableCatalog(List.of(track(1), tooLong), false);
        MusicRecognitionService service = service(catalog, decoder, audioFiles);
        try {
            service.warmUp();
            awaitIndexed(service, 1, 10);
            assertEquals(1, decoder.decodeCount(),
                    "数据库时长已超过索引上限（默认 900 秒）的曲目不应被解码");

            catalog.rename(1, "Played once");
            service.invalidateIndex();
            assertTrue(catalog.awaitLoadCount(2, 5));
            awaitIndexed(service, 1, 10);
            assertEquals(1, decoder.decodeCount());
        } finally {
            service.close();
        }
    }

    @Test
    void liveAttemptsSkipTheTonalFallbackUntilAskedForIt() throws Exception {
        TonalFingerprintEngine.TonalFingerprint reference = tonalReference();
        FakeDecoder decoder = new FakeDecoder();
        decoder.put("1.mp3", new AudioFingerprintEngine.Fingerprint(
                landmarks(100_000), 9L * AudioFingerprintEngine.SAMPLE_RATE, reference));
        MusicRecognitionService service = service(
                new MutableCatalog(List.of(track(1)), false), decoder, Map.of(1, audioFile("1.mp3")));
        try {
            service.warmUp();
            awaitIndexed(service, 1, 10);

            // 翻唱 / 哼唱：频谱特征对不上，只有和声走向一致。
            AudioFingerprintEngine.Fingerprint cover = new AudioFingerprintEngine.Fingerprint(
                    landmarks(900_000), 8L * AudioFingerprintEngine.SAMPLE_RATE, tonalSlice(reference, 5, 10));
            assertTrue(service.matchQuery(cover, false).isEmpty(),
                    "录音进行中的尝试不做和声匹配");
            assertEquals(1, service.matchQuery(cover, true).orElseThrow().track().id(),
                    "录音结束时的完整匹配仍然由和声兜底命中");

            // 精确匹配不受影响：录音进行中即可命中。
            AudioFingerprintEngine.Fingerprint original = new AudioFingerprintEngine.Fingerprint(
                    landmarks(100_000), 8L * AudioFingerprintEngine.SAMPLE_RATE);
            assertEquals(1, service.matchQuery(original, false).orElseThrow().track().id());
        } finally {
            service.close();
        }
    }

    @Test
    void liveAttemptsReturnNearestExactCandidateWithoutThresholds() throws Exception {
        FakeDecoder decoder = new FakeDecoder();
        decoder.put("1.mp3", new AudioFingerprintEngine.Fingerprint(
                landmarks(100_000), 9L * AudioFingerprintEngine.SAMPLE_RATE));
        MusicRecognitionService service = service(
                new MutableCatalog(List.of(track(1)), false), decoder, Map.of(1, audioFile("1.mp3")));
        try {
            service.warmUp();
            awaitIndexed(service, 1, 10);

            AudioFingerprintEngine.Fingerprint nearest = new AudioFingerprintEngine.Fingerprint(
                    List.of(new AudioFingerprintEngine.Landmark(100_000, 0)),
                    16L * AudioFingerprintEngine.SAMPLE_RATE);
            MusicRecognitionService.RecognitionResult result = service.matchQuery(nearest, false)
                    .orElseThrow();
            assertEquals(1, result.track().id());
            assertEquals(1, result.matchedLandmarks());
        } finally {
            service.close();
        }
    }

    private static TonalFingerprintEngine.TonalFingerprint tonalReference() {
        int[] roots = {0, 5, 7, 3, 8, 0, 10, 5, 7, 0, 3, 8, 5, 7, 0, 3, 10, 5};
        int[] qualities = {0, 0, 1, 0, 1, 0, 1, 0, 0, 1, 0, 1, 1, 0, 0, 1, 0, 0};
        int[] pitches = {0, 4, 7, 5, 9, 2, 7, 2, 11, 4, 7, 2, 5, 9, 0, 7, 2, 5};
        int frames = roots.length;
        byte[] chroma = new byte[frames * 12];
        byte[] chords = new byte[frames];
        byte[] pitchClasses = new byte[frames];
        for (int i = 0; i < frames; i++) {
            int root = roots[i];
            int third = (root + ((qualities[i] & 1) == 0 ? 4 : 3)) % 12;
            int fifth = (root + 7) % 12;
            for (int pc = 0; pc < 12; pc++) {
                int value = 18 + Math.floorMod(pc * 13 + i * 7, 48);
                if (pc == root) {
                    value = 248;
                } else if (pc == third) {
                    value = 205;
                } else if (pc == fifth) {
                    value = 178;
                } else if (pc == pitches[i]) {
                    value = 226;
                }
                chroma[i * 12 + pc] = (byte) value;
            }
            chords[i] = (byte) ((root << 1) | (qualities[i] & 1));
            pitchClasses[i] = (byte) pitches[i];
        }
        return new TonalFingerprintEngine.TonalFingerprint(
                chroma, chords, pitchClasses, frames, (long) frames * TonalFingerprintEngine.FRAME_SAMPLES);
    }

    private static TonalFingerprintEngine.TonalFingerprint tonalSlice(
            TonalFingerprintEngine.TonalFingerprint source, int startFrame, int frames) {
        return new TonalFingerprintEngine.TonalFingerprint(
                Arrays.copyOfRange(source.chroma(), startFrame * 12, (startFrame + frames) * 12),
                Arrays.copyOfRange(source.chords(), startFrame, startFrame + frames),
                Arrays.copyOfRange(source.pitches(), startFrame, startFrame + frames),
                frames, (long) frames * TonalFingerprintEngine.FRAME_SAMPLES);
    }

    private static List<AudioFingerprintEngine.Landmark> landmarks(long baseHash) {
        List<AudioFingerprintEngine.Landmark> landmarks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            landmarks.add(new AudioFingerprintEngine.Landmark(baseHash + i * 10_000L, 100 + i * 60, i));
        }
        return List.copyOf(landmarks);
    }

    private MusicRecognitionService service(
            MutableCatalog catalog,
            FakeDecoder decoder,
            Map<Integer, Path> audioFiles) {
        return service(catalog, decoder, audioFiles,
                new MusicRecognitionService.FullIndexDiskCache(tempDirectory.resolve("library.nfi")));
    }

    private MusicRecognitionService service(
            MutableCatalog catalog,
            FakeDecoder decoder,
            Map<Integer, Path> audioFiles,
            MusicRecognitionService.FullIndexDiskCache fullIndexCache) {
        return service(catalog, decoder, audioFiles, fullIndexCache, new ConfigManager());
    }

    private MusicRecognitionService service(
            MutableCatalog catalog,
            FakeDecoder decoder,
            Map<Integer, Path> audioFiles,
            MusicRecognitionService.FullIndexDiskCache fullIndexCache,
            ConfigManager config) {
        return new MusicRecognitionService(
                config,
                catalog,
                decoder,
                decoder,
                new MusicRecognitionService.FingerprintDiskCache(tempDirectory.resolve("cache")),
                fullIndexCache,
                ids -> audioFiles.entrySet().stream()
                        .filter(entry -> ids.contains(entry.getKey()))
                        .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    private static void awaitIndexed(MusicRecognitionService service, int expected, int timeoutSeconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            MusicRecognitionService.IndexStatus status = service.status();
            if (status.ready() && !status.building() && status.indexedMusic() == expected) {
                return;
            }
            Thread.sleep(20);
        }
        MusicRecognitionService.IndexStatus status = service.status();
        throw new AssertionError("index did not reach expected state: expected=" + expected
                + " ready=" + status.ready() + " building=" + status.building()
                + " indexed=" + status.indexedMusic());
    }

    private Path audioFile(String fileName) throws IOException {
        return Files.writeString(tempDirectory.resolve(fileName), fileName);
    }

    private static MusicRecognitionService.Track track(int id) {
        return new MusicRecognitionService.Track(id, "Track " + id, "Artist", "Album",
                240, "", "", "2026-11-18T00:00:00Z");
    }

    private static AudioFingerprintEngine.Fingerprint fingerprint(long baseHash) {
        List<AudioFingerprintEngine.Landmark> landmarks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            landmarks.add(new AudioFingerprintEngine.Landmark(baseHash + i * 10_000L, 100 + i * 60, i));
        }
        return new AudioFingerprintEngine.Fingerprint(landmarks, 8L * AudioFingerprintEngine.SAMPLE_RATE);
    }

    private static final class MutableCatalog implements MusicRecognitionService.TrackCatalog {
        private final AtomicReference<List<MusicRecognitionService.Track>> tracks;
        private final AtomicInteger loadCount = new AtomicInteger();
        private final CountDownLatch secondLoadStarted = new CountDownLatch(1);
        private final CountDownLatch secondLoadRelease = new CountDownLatch(1);
        private final boolean pauseSecondLoad;

        private MutableCatalog(List<MusicRecognitionService.Track> tracks, boolean pauseSecondLoad) {
            this.tracks = new AtomicReference<>(List.copyOf(tracks));
            this.pauseSecondLoad = pauseSecondLoad;
        }

        private void add(MusicRecognitionService.Track track) {
            List<MusicRecognitionService.Track> updated = new ArrayList<>(tracks.get());
            updated.add(track);
            tracks.set(List.copyOf(updated));
        }

        /** 模拟播放计数写入：保持曲目与音频不变，只改标题与 updated_at。 */
        private void rename(int id, String title) {
            List<MusicRecognitionService.Track> updated = new ArrayList<>(tracks.get().size());
            for (MusicRecognitionService.Track track : tracks.get()) {
                updated.add(track.id() == id
                        ? new MusicRecognitionService.Track(track.id(), title, track.artist(),
                                track.album(), track.duration(), track.language(), track.tags(),
                                "2026-11-18T01:00:00Z")
                        : track);
            }
            tracks.set(List.copyOf(updated));
        }

        private boolean awaitLoadCount(int expected, int timeoutSeconds) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            while (System.nanoTime() < deadline) {
                if (loadCount.get() >= expected) {
                    return true;
                }
                Thread.sleep(20);
            }
            return loadCount.get() >= expected;
        }

        @Override
        public List<MusicRecognitionService.Track> loadTracks() throws Exception {
            int loads = loadCount.incrementAndGet();
            if (pauseSecondLoad && loads == 2) {
                secondLoadStarted.countDown();
                if (!secondLoadRelease.await(10, TimeUnit.SECONDS)) {
                    throw new IOException("second build was not released");
                }
            }
            return tracks.get();
        }

        private boolean awaitSecondLoad(int timeoutSeconds) throws InterruptedException {
            return secondLoadStarted.await(timeoutSeconds, TimeUnit.SECONDS);
        }

        private void releaseSecondLoad() {
            secondLoadRelease.countDown();
        }
    }

    private static final class FakeDecoder implements MusicRecognitionService.FingerprintDecoder {
        private final Map<String, AudioFingerprintEngine.Fingerprint> fingerprints = new ConcurrentHashMap<>();
        private final Set<String> blockOnce = ConcurrentHashMap.newKeySet();
        private final AtomicInteger decodeCount = new AtomicInteger();
        private final CountDownLatch blocked = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        private void put(String fileName, AudioFingerprintEngine.Fingerprint fingerprint) {
            fingerprints.put(fileName, fingerprint);
        }

        private void blockOnce(String fileName) {
            blockOnce.add(fileName);
        }

        private boolean awaitBlocked(int timeoutSeconds) throws InterruptedException {
            return blocked.await(timeoutSeconds, TimeUnit.SECONDS);
        }

        private int decodeCount() {
            return decodeCount.get();
        }

        private void release() {
            released.countDown();
        }

        @Override
        public AudioFingerprintEngine.Fingerprint decode(
                Path audio, int maxDurationSeconds, Duration timeout) throws IOException {
            decodeCount.incrementAndGet();
            String fileName = audio.getFileName().toString();
            if (blockOnce.remove(fileName)) {
                blocked.countDown();
                try {
                    if (!released.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("decoder was not released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("decoder interrupted", e);
                }
            }
            AudioFingerprintEngine.Fingerprint fingerprint = fingerprints.get(fileName);
            if (fingerprint == null) {
                throw new IOException("missing test fingerprint: " + fileName);
            }
            return fingerprint;
        }
    }
}
