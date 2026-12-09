package com.neko.music.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicRecognitionPersistenceTest {
    @TempDir
    Path tempDirectory;

    @Test
    void restoresDirectlyIntoRustAcrossBufferedDirectoryBoundaries() throws Exception {
        var track = track(1, "Large");
        var catalog = List.of(entry(track, "1.mp3", 1, 1));
        List<AudioFingerprintEngine.Landmark> points = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            points.add(new AudioFingerprintEngine.Landmark(1000L * i, i));
        }
        var original = AudioFingerprintEngine.Index.build(Map.of(1,
                new AudioFingerprintEngine.Fingerprint(points, 160_000)));
        var cache = cache();
        cache.save(new MusicRecognitionService.IndexSnapshot(
                original, Map.of(1, track), catalog, System.currentTimeMillis()));
        var restored = cache.load().orElseThrow().index();
        assertTrue(restored.usesRust());
        assertEquals(original.uniqueHashCount(), restored.uniqueHashCount());
        for (int i : new int[]{0, 1, 3276, 3277, 19_999}) {
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                    original.postingsView().get(i * 1000L), restored.postingsView().get(i * 1000L));
        }
    }

    @Test
    void savesAndRestoresDirectlyQueryableInvertedIndex() throws Exception {
        MusicRecognitionService.Track first = track(1, "First");
        MusicRecognitionService.Track second = track(2, "Second");
        List<MusicRecognitionService.CatalogEntry> catalog = List.of(
                entry(first, "1.mp3", 101L, 1_000L),
                entry(second, "2.flac", 202L, 2_000L));

        AudioFingerprintEngine.Fingerprint firstFingerprint = fingerprint(
                landmark(100, 10), landmark(200, 210), landmark(300, 410));
        AudioFingerprintEngine.Fingerprint secondFingerprint = fingerprint(
                landmark(400, 10), landmark(500, 210));
        AudioFingerprintEngine.Index index = AudioFingerprintEngine.Index.build(Map.of(
                1, firstFingerprint,
                2, secondFingerprint));
        MusicRecognitionService.IndexSnapshot snapshot = new MusicRecognitionService.IndexSnapshot(
                index, Map.of(1, first, 2, second), catalog, System.currentTimeMillis());
        MusicRecognitionService.FullIndexDiskCache cache = cache();

        cache.save(snapshot);
        MusicRecognitionService.IndexSnapshot restored = cache.load(catalog).orElseThrow();

        assertEquals(2, restored.index().musicCount());
        assertEquals(index.uniqueHashCount(), restored.index().uniqueHashCount());
        assertEquals("First", restored.tracks().get(1).title());
        AudioFingerprintEngine.Fingerprint query = fingerprint(
                landmark(100, 1), landmark(200, 201), landmark(300, 401));
        AudioFingerprintEngine.Match match = restored.index().findBest(query, 2, 0.1).orElseThrow();
        assertEquals(1, match.musicId());
        assertEquals(9, match.offsetFrames());
    }

    @Test
    void savesAndRestoresTonalIndex() throws Exception {
        MusicRecognitionService.Track track = track(1, "First");
        List<MusicRecognitionService.CatalogEntry> catalog =
                List.of(entry(track, "1.mp3", 101L, 1_000L));
        AudioFingerprintEngine.Fingerprint fingerprint = fingerprint(
                landmark(100, 10), landmark(200, 210), landmark(300, 410));
        TonalFingerprintEngine.TonalFingerprint tonal = tonalFingerprint(24);
        TonalFingerprintEngine.Index.Builder tonalBuilder = TonalFingerprintEngine.Index.builder();
        tonalBuilder.add(1, tonal);
        MusicRecognitionService.IndexSnapshot snapshot = new MusicRecognitionService.IndexSnapshot(
                AudioFingerprintEngine.Index.build(Map.of(1, fingerprint)),
                tonalBuilder.build(), Map.of(1, track), Map.of(1, tonal),
                catalog, System.currentTimeMillis());

        MusicRecognitionService.FullIndexDiskCache cache = cache();
        cache.save(snapshot);
        MusicRecognitionService.IndexSnapshot restored = cache.load(catalog).orElseThrow();

        assertEquals(tonal, restored.tonalFingerprints().get(1));
        assertTrue(restored.tonalIndex().findBest(tonal, restored.tonalFingerprints()).isPresent());
    }

    @Test
    void rejectsFingerprintCacheWithoutCurrentTonalTrailer() throws Exception {
        Path audio = Files.write(tempDirectory.resolve("legacy.mp3"), new byte[]{1, 2, 3, 4});
        Path directory = tempDirectory.resolve(".fingerprints");
        Files.createDirectories(directory);
        try (DataOutputStream output = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(directory.resolve("1.nfp"))))) {
            output.writeInt(0x4e465031);
            output.writeInt(AudioFingerprintEngine.ALGORITHM_VERSION);
            output.writeInt(1);
            output.writeLong(Files.size(audio));
            output.writeLong(Files.getLastModifiedTime(audio).toMillis());
            output.writeUTF(audio.getFileName().toString());
            output.writeLong(110_250L);
            output.writeInt(3);
            for (AudioFingerprintEngine.Landmark landmark : List.of(
                    landmark(100, 10), landmark(200, 210), landmark(300, 410))) {
                output.writeLong(landmark.hash());
                output.writeInt(landmark.timeFrame());
                output.writeInt(landmark.frequencyBin());
            }
        }

        assertTrue(new MusicRecognitionService.FingerprintDiskCache(directory).load(1, audio).isEmpty());
    }

    @Test
    void rejectsObsoleteFullIndexFormat() throws Exception {
        MusicRecognitionService.Track track = track(1, "First");
        MusicRecognitionService.CatalogEntry entry = entry(track, "1.mp3", 101L, 1_000L);
        Path file = tempDirectory.resolve("legacy.nfi");
        try (DataOutputStream output = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(file)))) {
            output.writeInt(0x4e464931);
            output.writeInt(2);
            output.writeInt(AudioFingerprintEngine.ALGORITHM_VERSION);
            output.writeInt(1);
            writeCatalogEntry(output, entry);
            output.writeInt(1);
            output.writeInt(1);
            output.writeInt(1);
            output.writeLong(123L);
            output.writeInt(3);
            output.writeLong(((long) 1 << 32) | 10);
            output.writeLong(((long) 1 << 32) | 210);
            output.writeLong(((long) 1 << 32) | 410);
        }

        assertTrue(new MusicRecognitionService.FullIndexDiskCache(file).load().isEmpty());
    }

    @Test
    void persistsIncrementalAdditionsThatShareBaseHashes() throws Exception {
        MusicRecognitionService.Track first = track(1, "First");
        MusicRecognitionService.Track second = track(2, "Second");
        List<MusicRecognitionService.CatalogEntry> catalog = List.of(
                entry(first, "1.mp3", 101L, 1_000L),
                entry(second, "2.mp3", 202L, 2_000L));

        AudioFingerprintEngine.Fingerprint firstFingerprint = fingerprint(
                landmark(100, 10), landmark(200, 210), landmark(300, 410));
        AudioFingerprintEngine.Fingerprint secondFingerprint = fingerprint(
                landmark(100, 20), landmark(200, 220), landmark(300, 420), landmark(400, 620));
        AudioFingerprintEngine.Index base =
                AudioFingerprintEngine.Index.build(Map.of(1, firstFingerprint));
        AudioFingerprintEngine.Index.Builder exactBuilder = AudioFingerprintEngine.Index.builder(base);
        exactBuilder.add(2, secondFingerprint);
        TonalFingerprintEngine.TonalFingerprint firstTonal = tonalFingerprint(24);
        TonalFingerprintEngine.TonalFingerprint secondTonal = tonalFingerprint(30);
        TonalFingerprintEngine.Index.Builder tonalBuilder = TonalFingerprintEngine.Index.builder();
        tonalBuilder.add(1, firstTonal);
        tonalBuilder.add(2, secondTonal);

        MusicRecognitionService.IndexSnapshot snapshot = new MusicRecognitionService.IndexSnapshot(
                exactBuilder.build(), tonalBuilder.build(), Map.of(1, first, 2, second),
                Map.of(1, firstTonal, 2, secondTonal), catalog, System.currentTimeMillis());
        MusicRecognitionService.FullIndexDiskCache cache = cache();
        cache.save(snapshot);
        MusicRecognitionService.IndexSnapshot restored = cache.load(catalog).orElseThrow();

        assertEquals(4, restored.index().uniqueHashCount(),
                "shared hashes must be overridden, not duplicated");
        AudioFingerprintEngine.Fingerprint query = fingerprint(
                landmark(100, 21), landmark(200, 221), landmark(300, 421), landmark(400, 621));
        AudioFingerprintEngine.Match match = restored.index().findBest(query, 3, 0.1).orElseThrow();
        assertEquals(2, match.musicId(),
                "persisted postings must carry the overridden values of the layered map");
    }

    @Test
    void incrementalIndexWithDeletedTrackSurvivesRestart() throws Exception {
        MusicRecognitionService.Track first = track(1, "First");
        MusicRecognitionService.Track third = track(3, "Third");
        TonalFingerprintEngine.TonalFingerprint firstTonal = tonalFingerprint(24);
        TonalFingerprintEngine.TonalFingerprint secondTonal = tonalFingerprint(30);
        TonalFingerprintEngine.TonalFingerprint thirdTonal = tonalFingerprint(36);

        AudioFingerprintEngine.Index base = AudioFingerprintEngine.Index.build(Map.of(
                1, fingerprint(landmark(100, 10), landmark(200, 210), landmark(300, 410)),
                2, fingerprint(landmark(100, 15), landmark(400, 215), landmark(500, 415), landmark(600, 615))));
        TonalFingerprintEngine.Index.Builder baseTonal = TonalFingerprintEngine.Index.builder();
        baseTonal.add(1, firstTonal);
        baseTonal.add(2, secondTonal);

        // 与服务的低内存增量一致：曲目 2 被删除但旧 posting 仍留在内存索引里，曲目 3 追加为新层。
        AudioFingerprintEngine.Index.Builder exactBuilder = AudioFingerprintEngine.Index.builder(base);
        exactBuilder.add(3, fingerprint(landmark(100, 20), landmark(700, 220), landmark(800, 420)));
        TonalFingerprintEngine.Index.Builder tonalBuilder =
                TonalFingerprintEngine.Index.builder(baseTonal.build());
        tonalBuilder.add(3, thirdTonal);
        List<MusicRecognitionService.CatalogEntry> catalog = List.of(
                entry(first, "1.mp3", 101L, 1_000L), entry(third, "3.mp3", 303L, 3_000L));
        MusicRecognitionService.IndexSnapshot snapshot = new MusicRecognitionService.IndexSnapshot(
                exactBuilder.build(), tonalBuilder.build(), Map.of(1, first, 3, third),
                Map.of(1, firstTonal, 3, thirdTonal), catalog, System.currentTimeMillis());
        assertEquals(8, snapshot.index().uniqueHashCount(), "内存索引仍保留已删除曲目的 hash");

        MusicRecognitionService.FullIndexDiskCache cache = cache();
        cache.save(snapshot);
        MusicRecognitionService.IndexSnapshot restored = cache.load(catalog)
                .orElseThrow(() -> new AssertionError("带删除项的增量索引落盘后必须能在重启时加载"));

        assertEquals(5, restored.index().uniqueHashCount(), "只属于已删除曲目的 hash 应在落盘时清除");
        assertEquals(null, restored.index().postingsView().get(400L));
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                new long[]{((long) 1 << 32) | 10, ((long) 3 << 32) | 20},
                restored.index().postingsView().get(100L), "共享 hash 只保留在库曲目的 posting");
        TonalFingerprintEngine.Index.Builder expectedTonal = TonalFingerprintEngine.Index.builder();
        expectedTonal.add(1, firstTonal);
        expectedTonal.add(3, thirdTonal);
        TonalFingerprintEngine.Index expected = expectedTonal.build();
        assertEquals(expected.postingCount(), restored.tonalIndex().postingCount());
        assertEquals(expected.uniqueHashCount(), restored.tonalIndex().uniqueHashCount());
        assertEquals(3, restored.index().findBest(
                fingerprint(landmark(100, 21), landmark(700, 221), landmark(800, 421)), 3, 0.1)
                .orElseThrow().musicId());
    }

    @Test
    void loadsIndexWrittenWithStalePostingsOfDeletedTracks() throws Exception {
        // 修复前的版本会把已删除曲目（这里是 2）的 posting 原样写进文件。
        MusicRecognitionService.Track track = track(1, "First");
        MusicRecognitionService.CatalogEntry entry = entry(track, "1.mp3", 101L, 1_000L);
        Path file = tempDirectory.resolve("library.nfi");
        try (DataOutputStream output = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(file)))) {
            output.writeInt(0x4e464931);
            output.writeInt(3);
            output.writeInt(AudioFingerprintEngine.ALGORITHM_VERSION);
            output.writeInt(1);
            writeCatalogEntry(output, entry);
            output.writeInt(1);
            output.writeInt(1);
            output.writeInt(2);
            output.writeLong(123L);
            output.writeInt(2);
            output.writeLong(((long) 1 << 32) | 10);
            output.writeLong(((long) 2 << 32) | 20);
            output.writeLong(456L);
            output.writeInt(1);
            output.writeLong(((long) 2 << 32) | 30);
            output.writeInt(2);
            output.writeLong(9L);
            output.writeInt(1);
            output.writeLong(((long) 2 << 32) | 5);
            output.writeLong(10L);
            output.writeInt(2);
            output.writeLong(((long) 2 << 32) | 6);
            output.writeLong(((long) 1 << 32) | 7);
            output.writeInt(0);
        }

        MusicRecognitionService.FullIndexDiskCache cache = cache();
        MusicRecognitionService.IndexSnapshot loaded = cache.load(List.of(entry))
                .orElseThrow(() -> new AssertionError("含陈旧 posting 的旧索引不应整份作废"));
        assertEquals(1, loaded.tonalIndex().uniqueHashCount(), "和声陈旧 posting 在加载时丢弃");
        assertEquals(1L, loaded.tonalIndex().postingCount());

        cache.save(loaded);
        MusicRecognitionService.IndexSnapshot rewritten = cache.load(List.of(entry)).orElseThrow();
        assertEquals(1, rewritten.index().uniqueHashCount(), "重新落盘后经典索引也不再含陈旧 posting");
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                new long[]{((long) 1 << 32) | 10}, rewritten.index().postingsView().get(123L));
    }

    @Test
    void everySaveFlattensLayersSoAnyNumberOfIncrementsSurvivesRestart() throws Exception {
        for (boolean adoptSavedSnapshot : new boolean[]{true, false}) {
            Map<Integer, MusicRecognitionService.Track> tracks = new java.util.LinkedHashMap<>();
            List<MusicRecognitionService.CatalogEntry> catalog = new ArrayList<>();
            MusicRecognitionService.FullIndexDiskCache cache = new MusicRecognitionService.FullIndexDiskCache(
                    tempDirectory.resolve("layers-" + adoptSavedSnapshot + ".nfi"));
            AudioFingerprintEngine.Index index = null;
            // 旧的分层格式最多 16 层；这里做 24 次增量。
            for (int id = 1; id <= 25; id++) {
                MusicRecognitionService.Track track = track(id, "Track " + id);
                tracks.put(id, track);
                catalog.add(entry(track, id + ".mp3", id, id));
                AudioFingerprintEngine.Fingerprint fingerprint = fingerprint(
                        landmark(77, id), landmark(1000 * id, 100), landmark(1000 * id + 5, 300),
                        landmark(1000 * id + 9, 500));
                if (index == null) {
                    index = AudioFingerprintEngine.Index.build(Map.of(id, fingerprint));
                } else {
                    AudioFingerprintEngine.Index.Builder builder = AudioFingerprintEngine.Index.builder(index);
                    builder.add(id, fingerprint);
                    index = builder.build();
                }
                if (adoptSavedSnapshot) {
                    // 服务每次落盘后改用返回的快照：经典索引只剩一个映射层。
                    index = cache.save(new MusicRecognitionService.IndexSnapshot(
                            index, Map.copyOf(tracks), List.copyOf(catalog), System.currentTimeMillis())).index();
                }
            }
            MusicRecognitionService.IndexSnapshot saved = cache.save(new MusicRecognitionService.IndexSnapshot(
                    index, Map.copyOf(tracks), List.copyOf(catalog), System.currentTimeMillis()));
            MusicRecognitionService.IndexSnapshot restored = cache.load(catalog)
                    .orElseThrow(() -> new AssertionError("多次增量后的索引必须能在重启时加载"));

            for (MusicRecognitionService.IndexSnapshot snapshot : List.of(saved, restored)) {
                assertEquals(76, snapshot.index().uniqueHashCount());
                long[] shared = snapshot.index().postingsView().get(77L);
                assertEquals(25, shared.length, "同一 hash 在各层的 posting 必须合并且不重复");
                for (int id = 1; id <= 25; id++) {
                    assertEquals(((long) id << 32) | id, shared[id - 1], "合并后保持旧到新的层序");
                }
                for (int id : new int[]{1, 2, 16, 17, 25}) {
                    assertEquals(id, snapshot.index().findBest(fingerprint(
                            landmark(1000 * id, 101), landmark(1000 * id + 5, 301),
                            landmark(1000 * id + 9, 501)), 3, 0.1).orElseThrow().musicId());
                }
            }
        }
    }

    @Test
    void convertsLayeredFormatToMappedFormatOnFirstLoad() throws Exception {
        MusicRecognitionService.Track track = track(1, "First");
        MusicRecognitionService.CatalogEntry entry = entry(track, "1.mp3", 101L, 1_000L);
        Path file = tempDirectory.resolve("library.nfi");
        try (DataOutputStream output = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(file)))) {
            output.writeInt(0x4e464931);
            output.writeInt(4);
            output.writeInt(AudioFingerprintEngine.ALGORITHM_VERSION);
            output.writeInt(1);
            writeCatalogEntry(output, entry);
            output.writeInt(1);
            output.writeInt(1);
            output.writeInt(2);
            output.writeInt(2);
            output.writeLong(123L);
            output.writeInt(1);
            output.writeLong(((long) 1 << 32) | 10);
            output.writeLong(456L);
            output.writeInt(1);
            output.writeLong(((long) 1 << 32) | 30);
            output.writeInt(1);
            output.writeLong(123L);
            output.writeInt(1);
            output.writeLong(((long) 1 << 32) | 50);
            output.writeInt(0);
            output.writeInt(0);
        }

        MusicRecognitionService.FullIndexDiskCache cache = cache();
        MusicRecognitionService.IndexSnapshot converted = cache.load(List.of(entry)).orElseThrow();
        assertEquals(5, java.nio.ByteBuffer.wrap(Files.readAllBytes(file)).getInt(4),
                "旧格式文件读入后应立即改写为当前格式");
        MusicRecognitionService.IndexSnapshot reloaded = cache.load(List.of(entry)).orElseThrow();
        for (MusicRecognitionService.IndexSnapshot snapshot : List.of(converted, reloaded)) {
            assertEquals(2, snapshot.index().uniqueHashCount());
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                    new long[]{((long) 1 << 32) | 10, ((long) 1 << 32) | 50},
                    snapshot.index().postingsView().get(123L));
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                    new long[]{((long) 1 << 32) | 30}, snapshot.index().postingsView().get(456L));
            assertEquals(2, snapshot.index().postingsView().entrySet().size());
        }
    }

    @Test
    void rejectsTruncatedOrDamagedMappedSection() throws Exception {
        MusicRecognitionService.Track track = track(1, "First");
        List<MusicRecognitionService.CatalogEntry> catalog = List.of(entry(track, "1.mp3", 101L, 1_000L));
        MusicRecognitionService.FullIndexDiskCache cache = cache();
        cache.save(new MusicRecognitionService.IndexSnapshot(
                AudioFingerprintEngine.Index.build(Map.of(1, fingerprint(landmark(100, 10), landmark(200, 20)))),
                Map.of(1, track), catalog, System.currentTimeMillis()));
        Path file = tempDirectory.resolve("library.nfi");
        byte[] intact = Files.readAllBytes(file);
        assertTrue(intact.length > 65_536, "扁平段应对齐追加在数据流之后");
        assertTrue(cache.load(catalog).isPresent());

        Files.write(file, java.util.Arrays.copyOf(intact, intact.length - 8));
        assertFalse(cache.load(catalog).isPresent(), "截断的映射段必须被拒绝");
        Files.write(file, java.util.Arrays.copyOf(intact, 65_536));
        assertFalse(cache.load(catalog).isPresent(), "缺少映射段必须被拒绝");
        byte[] damaged = intact.clone();
        damaged[65_536] ^= 1;
        Files.write(file, damaged);
        assertFalse(cache.load(catalog).isPresent(), "段头损坏必须被拒绝");
        Files.write(file, intact);
        assertTrue(cache.load(catalog).isPresent());
    }

    @Test
    void tonalFingerprintsStayInTheIndexFileInsteadOfTheHeap() throws Exception {
        Map<Integer, TonalFingerprintEngine.TonalFingerprint> originals = Map.of(
                1, tonalFingerprint(24), 2, tonalFingerprint(30), 3, tonalFingerprint(36));
        Map<Integer, MusicRecognitionService.Track> tracks = new java.util.HashMap<>();
        List<MusicRecognitionService.CatalogEntry> catalog = new ArrayList<>();
        TonalFingerprintEngine.Index.Builder tonalBuilder = TonalFingerprintEngine.Index.builder();
        for (int id = 1; id <= 3; id++) {
            tracks.put(id, track(id, "Track " + id));
            catalog.add(entry(tracks.get(id), id + ".mp3", 100L + id, 1_000L * id));
            tonalBuilder.add(id, originals.get(id));
        }
        AudioFingerprintEngine.Index exact = AudioFingerprintEngine.Index.build(Map.of(
                1, fingerprint(landmark(100, 10), landmark(200, 210), landmark(300, 410))));
        MusicRecognitionService.FullIndexDiskCache cache = cache();

        MusicRecognitionService.IndexSnapshot saved = cache.save(new MusicRecognitionService.IndexSnapshot(
                exact, tonalBuilder.build(), Map.copyOf(tracks), originals, List.copyOf(catalog), 1L));
        MusicRecognitionService.IndexSnapshot restored = cache.load(catalog).orElseThrow();
        for (MusicRecognitionService.IndexSnapshot snapshot : List.of(saved, restored)) {
            assertTrue(snapshot.tonalFingerprints() instanceof MappedTonalFingerprints,
                    "落盘与加载后的和声声纹应按需从文件映射读取");
            assertEquals(3, snapshot.tonalFingerprints().size());
            assertEquals(java.util.Set.of(1, 2, 3),
                    new java.util.HashSet<>(snapshot.tonalFingerprints().keySet()));
            for (int id = 1; id <= 3; id++) {
                assertTrue(snapshot.tonalFingerprints().containsKey(id));
                assertEquals(originals.get(id), snapshot.tonalFingerprints().get(id));
            }
            assertEquals(null, snapshot.tonalFingerprints().get(4));
            assertFalse(snapshot.tonalFingerprints().containsKey(4));
            for (int id = 1; id <= 3; id++) {
                assertEquals(snapshot.tonalIndex().findBest(originals.get(id), originals),
                        snapshot.tonalIndex().findBest(originals.get(id), snapshot.tonalFingerprints()),
                        "映射读取的参考声纹必须与堆上的参考声纹给出相同的匹配结果");
            }
        }

        // 增量：删除曲目 2、新增曲目 4，只在堆上保存变化的部分。
        TonalFingerprintEngine.TonalFingerprint fourth = tonalFingerprint(40);
        LayeredTonalFingerprints layered = new LayeredTonalFingerprints(restored.tonalFingerprints());
        layered.remove(2);
        layered.put(4, fourth);
        assertEquals(3, layered.size());
        assertEquals(java.util.Set.of(1, 3, 4), new java.util.HashSet<>(layered.keySet()));
        assertEquals(null, layered.get(2));
        assertFalse(layered.containsKey(2));
        assertEquals(fourth, layered.get(4));
        assertEquals(originals.get(3), layered.get(3));

        // 在分层表之上再做一轮增量时合并成一层，结果与逐步修改一致。
        LayeredTonalFingerprints again = new LayeredTonalFingerprints(layered);
        again.put(2, tonalFingerprint(26));
        again.remove(4);
        assertEquals(java.util.Set.of(1, 2, 3), new java.util.HashSet<>(again.keySet()));
        assertEquals(tonalFingerprint(26), again.get(2));
        assertEquals(3, layered.size(), "后续增量不得改动已发布的上一层");
        assertEquals(fourth, layered.get(4));

        tracks.remove(2);
        tracks.put(4, track(4, "Track 4"));
        catalog.remove(1);
        catalog.add(entry(tracks.get(4), "4.mp3", 104L, 4_000L));
        TonalFingerprintEngine.Index.Builder nextTonal =
                TonalFingerprintEngine.Index.builder(restored.tonalIndex());
        nextTonal.add(4, fourth);
        MusicRecognitionService.IndexSnapshot next = new MusicRecognitionService.IndexSnapshot(
                restored.index(), nextTonal.build(), Map.copyOf(tracks), layered, List.copyOf(catalog), 2L);
        assertTrue(next.tonalFingerprints() == layered, "快照不得把分层表整体复制到堆上");

        MusicRecognitionService.IndexSnapshot resaved = cache.save(next);
        MusicRecognitionService.IndexSnapshot reloaded = cache.load(catalog).orElseThrow();
        for (MusicRecognitionService.IndexSnapshot snapshot : List.of(resaved, reloaded)) {
            assertTrue(snapshot.tonalFingerprints() instanceof MappedTonalFingerprints);
            assertEquals(java.util.Set.of(1, 3, 4),
                    new java.util.HashSet<>(snapshot.tonalFingerprints().keySet()));
            assertEquals(originals.get(1), snapshot.tonalFingerprints().get(1));
            assertEquals(originals.get(3), snapshot.tonalFingerprints().get(3));
            assertEquals(fourth, snapshot.tonalFingerprints().get(4));
            assertEquals(null, snapshot.tonalFingerprints().get(2));
            Map<Integer, TonalFingerprintEngine.TonalFingerprint> onHeap =
                    Map.of(1, originals.get(1), 3, originals.get(3), 4, fourth);
            for (TonalFingerprintEngine.TonalFingerprint query : onHeap.values()) {
                assertEquals(snapshot.tonalIndex().findBest(query, onHeap),
                        snapshot.tonalIndex().findBest(query, snapshot.tonalFingerprints()));
            }
        }
        // 旧文件已被替换，但先前的映射视图仍然可读。
        assertEquals(originals.get(2), restored.tonalFingerprints().get(2));
    }

    @Test
    void rejectsPersistedIndexWhenAudioManifestChanges() throws Exception {
        MusicRecognitionService.Track track = track(1, "First");
        List<MusicRecognitionService.CatalogEntry> original = List.of(entry(track, "1.mp3", 101L, 1_000L));
        AudioFingerprintEngine.Index index = AudioFingerprintEngine.Index.build(
                Map.of(1, fingerprint(landmark(100, 10), landmark(200, 20))));
        MusicRecognitionService.FullIndexDiskCache cache = cache();
        cache.save(new MusicRecognitionService.IndexSnapshot(
                index, Map.of(1, track), original, System.currentTimeMillis()));

        List<MusicRecognitionService.CatalogEntry> changed = List.of(entry(track, "1.mp3", 102L, 1_000L));

        assertTrue(cache.load(original).isPresent());
        assertFalse(cache.load(changed).isPresent());
    }

    @Test
    void ignoresCorruptPersistentIndex() throws Exception {
        MusicRecognitionService.FullIndexDiskCache cache = cache();
        Files.write(tempDirectory.resolve("library.nfi"), new byte[]{1, 2, 3, 4});

        assertFalse(cache.load(List.of()).isPresent());
    }

    private MusicRecognitionService.FullIndexDiskCache cache() {
        return new MusicRecognitionService.FullIndexDiskCache(tempDirectory.resolve("library.nfi"));
    }

    private static MusicRecognitionService.Track track(int id, String title) {
        return new MusicRecognitionService.Track(id, title, "Artist", "Album", 180, "", "", "2026-09-05T00:00:00Z");
    }

    private static MusicRecognitionService.CatalogEntry entry(
            MusicRecognitionService.Track track,
            String fileName,
            long size,
            long modifiedAtMillis) {
        return new MusicRecognitionService.CatalogEntry(
                track, new MusicRecognitionService.AudioAsset(fileName, size, modifiedAtMillis));
    }

    private static void writeCatalogEntry(
            DataOutputStream output,
            MusicRecognitionService.CatalogEntry entry) throws Exception {
        MusicRecognitionService.Track track = entry.track();
        output.writeInt(track.id());
        writeString(output, track.title());
        writeString(output, track.artist());
        writeString(output, track.album());
        output.writeInt(track.duration());
        writeString(output, track.language());
        writeString(output, track.tags());
        writeString(output, track.updatedAt());
        output.writeBoolean(entry.audio() != null);
        if (entry.audio() != null) {
            writeString(output, entry.audio().fileName());
            output.writeLong(entry.audio().size());
            output.writeLong(entry.audio().modifiedAtMillis());
        }
    }

    private static void writeString(DataOutputStream output, String value) throws Exception {
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static TonalFingerprintEngine.TonalFingerprint tonalFingerprint(int frames) {
        byte[] chroma = new byte[frames * 12];
        byte[] chords = new byte[frames];
        byte[] pitches = new byte[frames];
        int[] roots = {0, 5, 7, 3, 8, 0, 10, 5};
        for (int frame = 0; frame < frames; frame++) {
            int root = roots[frame % roots.length];
            int third = (root + ((frame & 1) == 0 ? 4 : 3)) % 12;
            int fifth = (root + 7) % 12;
            for (int pitch = 0; pitch < 12; pitch++) {
                int value = 20 + Math.floorMod(pitch * 11 + frame * 5, 40);
                if (pitch == root) {
                    value = 245;
                } else if (pitch == third) {
                    value = 210;
                } else if (pitch == fifth) {
                    value = 185;
                }
                chroma[frame * 12 + pitch] = (byte) value;
            }
            chords[frame] = (byte) ((root << 1) | (frame & 1));
            pitches[frame] = (byte) (root + (frame % 3) * 2);
        }
        return new TonalFingerprintEngine.TonalFingerprint(
                chroma, chords, pitches, frames,
                (long) frames * TonalFingerprintEngine.FRAME_SAMPLES);
    }

    private static AudioFingerprintEngine.Landmark landmark(int hash, int frame) {
        return new AudioFingerprintEngine.Landmark(hash, frame, hash & 511);
    }

    private static AudioFingerprintEngine.Fingerprint fingerprint(AudioFingerprintEngine.Landmark... landmarks) {
        return new AudioFingerprintEngine.Fingerprint(List.of(landmarks), 110_250L);
    }
}
