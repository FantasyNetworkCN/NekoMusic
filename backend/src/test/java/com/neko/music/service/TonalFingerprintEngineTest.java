package com.neko.music.service;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Map;
import java.util.TreeMap;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;
import java.security.MessageDigest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TonalFingerprintEngineTest {
    private static final int[] ROOTS = {0, 5, 7, 3, 8, 0, 10, 5, 7, 0, 3, 8, 5, 7, 0, 3, 10, 5};
    private static final int[] QUALITIES = {0, 0, 1, 0, 1, 0, 1, 0, 0, 1, 0, 1, 1, 0, 0, 1, 0, 0};
    private static final int[] PITCHES = {0, 4, 7, 5, 9, 2, 7, 2, 11, 4, 7, 2, 5, 9, 0, 7, 2, 5};

    @Test
    void precomputedTablesPreserveTheOriginalExtractedFeatures() throws Exception {
        byte[] pcm = new byte[8 * AudioFingerprintEngine.SAMPLE_RATE * 2];
        new Random(7).nextBytes(pcm);
        short[] audio = new short[pcm.length / 2];
        for (int i = 0; i < audio.length; i++) {
            audio[i] = (short) ((pcm[i * 2] & 0xff) | (pcm[i * 2 + 1] << 8));
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        TonalFingerprintEngine engine = new TonalFingerprintEngine();
        for (int count : new int[]{0, 1, 7_999, 8_000, 16_001, audio.length}) {
            var extracted = engine.extract(Arrays.copyOf(audio, count));
            digest.update(extracted.chroma());
            digest.update(extracted.chords());
            digest.update(extracted.pitches());
        }
        // 由优化前实现生成，覆盖空输入、窗口边界和尾部不足一帧的情况。
        assertEquals("e010e9c4bfa04c9ae7d91d5c48d4ca344c8acbe34ccc3ab0177d426398729954",
                HexFormat.of().formatHex(digest.digest()));
    }

    @Test
    void matchesSameHarmonicProgression() {
        TonalFingerprintEngine.TonalFingerprint reference = fingerprint(ROOTS, QUALITIES, PITCHES, 0);
        TonalFingerprintEngine.Index.Builder builder = TonalFingerprintEngine.Index.builder();
        builder.add(7, reference);
        TonalFingerprintEngine.Index index = builder.build();

        TonalFingerprintEngine.TonalFingerprint query = slice(reference, 5, 10);
        TonalFingerprintEngine.Match match = index.findBest(query, Map.of(7, reference)).orElseThrow();

        assertEquals(7, match.musicId());
        assertTrue(match.chromaSimilarity() >= 0.99d);
        assertEquals(2.5d, match.offsetSeconds(), 0.01d);
    }

    @Test
    void matchesTransposedPerformance() {
        TonalFingerprintEngine.TonalFingerprint reference = fingerprint(ROOTS, QUALITIES, PITCHES, 0);
        TonalFingerprintEngine.Index.Builder builder = TonalFingerprintEngine.Index.builder();
        builder.add(7, reference);
        TonalFingerprintEngine.Index index = builder.build();

        TonalFingerprintEngine.TonalFingerprint query =
                fingerprint(ROOTS, QUALITIES, PITCHES, 3);
        TonalFingerprintEngine.Match match = index.findBest(query, Map.of(7, reference)).orElseThrow();

        assertEquals(7, match.musicId());
        assertTrue(match.chromaSimilarity() >= 0.97d);
    }

    @Test
    void rejectsPitchOnlyEvidenceWithoutChordProgression() {
        TonalFingerprintEngine.TonalFingerprint reference = fingerprint(ROOTS, QUALITIES, PITCHES, 0);
        TonalFingerprintEngine.Index.Builder builder = TonalFingerprintEngine.Index.builder();
        builder.add(7, reference);
        TonalFingerprintEngine.Index index = builder.build();
        TonalFingerprintEngine.TonalFingerprint query = slice(reference, 5, 10);
        for (int frame = 0; frame < query.frameCount(); frame++) {
            query.chords()[frame] = (byte) 0xff;
        }

        assertTrue(index.findBest(query, Map.of(7, reference)).isEmpty());
    }

    @Test
    void rejectsHarmonicallyUnrelatedReference() {
        TonalFingerprintEngine.TonalFingerprint reference = fingerprint(ROOTS, QUALITIES, PITCHES, 0);
        TonalFingerprintEngine.Index.Builder builder = TonalFingerprintEngine.Index.builder();
        builder.add(7, reference);
        TonalFingerprintEngine.Index index = builder.build();
        TonalFingerprintEngine.TonalFingerprint query = fingerprint(
                new int[]{1, 2, 6, 9, 4, 11, 1, 6, 2, 9, 4, 1},
                new int[]{1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0},
                new int[]{1, 5, 8, 9, 1, 6, 3, 9, 5, 1, 6, 10},
                0);

        assertTrue(index.findBest(query, Map.of(7, reference)).isEmpty());
    }

    @Test
    void repeatedIncrementalBuildsEqualOneFullBuild() throws Exception {
        TonalFingerprintEngine.TonalFingerprint first = fingerprint(ROOTS, QUALITIES, PITCHES, 0);
        TonalFingerprintEngine.TonalFingerprint second = fingerprint(ROOTS, QUALITIES, PITCHES, 3);
        TonalFingerprintEngine.TonalFingerprint third = fingerprint(PITCHES, QUALITIES, ROOTS, 0);

        TonalFingerprintEngine.Index.Builder fullBuilder = TonalFingerprintEngine.Index.builder();
        fullBuilder.add(1, first);
        fullBuilder.add(2, second);
        fullBuilder.add(3, third);
        TonalFingerprintEngine.Index full = fullBuilder.build();

        TonalFingerprintEngine.Index.Builder baseBuilder = TonalFingerprintEngine.Index.builder();
        baseBuilder.add(1, first);
        TonalFingerprintEngine.Index base = baseBuilder.build();
        TonalFingerprintEngine.Index.Builder secondBuilder = TonalFingerprintEngine.Index.builder(base);
        secondBuilder.add(2, second);
        TonalFingerprintEngine.Index afterSecond = secondBuilder.build();
        // 第二次增量建立在第一次增量之上：两层增量必须合并成一层，而不是丢失或重复。
        TonalFingerprintEngine.Index.Builder thirdBuilder = TonalFingerprintEngine.Index.builder(afterSecond);
        thirdBuilder.add(3, third);
        TonalFingerprintEngine.Index incremental = thirdBuilder.build();

        assertEquals(full.musicCount(), incremental.musicCount());
        assertEquals(full.uniqueHashCount(), incremental.uniqueHashCount());
        assertEquals(full.postingCount(), incremental.postingCount());
        Map<Long, long[]> expected = persisted(full);
        Map<Long, long[]> actual = persisted(incremental);
        assertEquals(expected.keySet(), actual.keySet());
        for (Map.Entry<Long, long[]> entry : expected.entrySet()) {
            assertArrayEquals(entry.getValue(), actual.get(entry.getKey()));
            assertArrayEquals(entry.getValue(), incremental.postings(entry.getKey()));
        }
        // 旧快照不受后续增量影响。
        assertEquals(persisted(baseBuilderCopy(first)).keySet(), persisted(base).keySet());

        Map<Integer, TonalFingerprintEngine.TonalFingerprint> references = Map.of(1, first, 2, second, 3, third);
        for (TonalFingerprintEngine.TonalFingerprint reference : references.values()) {
            TonalFingerprintEngine.TonalFingerprint query = slice(reference, 4, 12);
            assertEquals(full.findBest(query, references), incremental.findBest(query, references));
        }
    }

    private static TonalFingerprintEngine.Index baseBuilderCopy(TonalFingerprintEngine.TonalFingerprint first) {
        TonalFingerprintEngine.Index.Builder builder = TonalFingerprintEngine.Index.builder();
        builder.add(1, first);
        return builder.build();
    }

    /** 以持久化输出为准读回 hash -> posting 列表；键有序，便于与另一种构建方式逐项比较。 */
    private static Map<Long, long[]> persisted(TonalFingerprintEngine.Index index) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            index.writeTo(output, null);
        }
        Map<Long, long[]> postings = new TreeMap<>();
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            int hashes = input.readInt();
            for (int i = 0; i < hashes; i++) {
                long hash = input.readLong();
                long[] values = new long[input.readInt()];
                for (int j = 0; j < values.length; j++) {
                    values[j] = input.readLong();
                }
                postings.put(hash, values);
            }
            assertEquals(-1, input.read());
        }
        assertEquals(index.uniqueHashCount(), postings.size());
        return postings;
    }

    private static TonalFingerprintEngine.TonalFingerprint fingerprint(
            int[] roots, int[] qualities, int[] pitches, int rotation) {
        return fingerprint(roots, qualities, pitches, rotation, 0, 0);
    }

    private static TonalFingerprintEngine.TonalFingerprint fingerprint(
            int[] roots,
            int[] qualities,
            int[] pitches,
            int rotation,
            int frame,
            int deltaFrames) {
        int frames = Math.min(roots.length, Math.min(qualities.length, pitches.length));
        byte[] chroma = new byte[frames * 12];
        byte[] chords = new byte[frames];
        byte[] pitchClasses = new byte[frames];
        for (int i = 0; i < frames; i++) {
            int root = Math.floorMod(roots[i] + rotation, 12);
            int third = Math.floorMod(root + ((qualities[i] & 1) == 0 ? 4 : 3), 12);
            int fifth = Math.floorMod(root + 7, 12);
            for (int pc = 0; pc < 12; pc++) {
                int value = 18 + Math.floorMod(pc * 13 + i * 7, 48);
                if (pc == root) {
                    value = 248;
                } else if (pc == third) {
                    value = 205;
                } else if (pc == fifth) {
                    value = 178;
                } else if (pc == Math.floorMod(pitches[i] + rotation, 12)) {
                    value = 226;
                }
                chroma[i * 12 + pc] = (byte) value;
            }
            chords[i] = (byte) ((root << 1) | (qualities[i] & 1));
            pitchClasses[i] = (byte) Math.floorMod(pitches[i] + rotation, 12);
        }
        return new TonalFingerprintEngine.TonalFingerprint(
                chroma, chords, pitchClasses, frames,
                (long) (frames + deltaFrames) * TonalFingerprintEngine.FRAME_SAMPLES);
    }

    private static TonalFingerprintEngine.TonalFingerprint slice(
            TonalFingerprintEngine.TonalFingerprint source, int startFrame, int frameCount) {
        int frames = Math.min(frameCount, source.frameCount() - startFrame);
        byte[] chroma = new byte[frames * 12];
        byte[] chords = new byte[frames];
        byte[] pitches = new byte[frames];
        System.arraycopy(source.chroma(), startFrame * 12, chroma, 0, frames * 12);
        System.arraycopy(source.chords(), startFrame, chords, 0, frames);
        System.arraycopy(source.pitches(), startFrame, pitches, 0, frames);
        return new TonalFingerprintEngine.TonalFingerprint(
                chroma, chords, pitches, frames,
                (long) frames * TonalFingerprintEngine.FRAME_SAMPLES);
    }
}
