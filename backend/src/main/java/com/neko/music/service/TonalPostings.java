package com.neko.music.service;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** 和声索引的 32 位 posting：18 位曲目 ID + 14 位和声帧。 */
final class TonalPostings {
    static final int ID_BITS = 18;
    static final int FRAME_BITS = 14;
    static final int ID_MASK = (1 << ID_BITS) - 1;
    static final int FRAME_MASK = (1 << FRAME_BITS) - 1;

    private final Map<Long, int[]> values;
    private final long postingCount;

    private TonalPostings(Map<Long, int[]> values, long postingCount) {
        this.values = Map.copyOf(values);
        this.postingCount = postingCount;
    }

    static TonalPostings empty() {
        return new TonalPostings(Map.of(), 0L);
    }

    static TonalPostings fromLong(Map<Long, long[]> source) {
        if (source == null || source.isEmpty()) {
            return empty();
        }
        Map<Long, int[]> packed = new HashMap<>(source.size());
        long count = 0;
        for (Map.Entry<Long, long[]> entry : source.entrySet()) {
            long[] values = entry.getValue();
            int[] target = new int[values.length];
            for (int i = 0; i < values.length; i++) {
                long posting = values[i];
                int musicId = (int) (posting >>> 32);
                int frame = (int) posting;
                target[i] = pack(musicId, frame);
            }
            packed.put(entry.getKey(), target);
            count += target.length;
        }
        return new TonalPostings(packed, count);
    }

    static TonalPostings copyOf(Map<Long, int[]> source) {
        if (source == null || source.isEmpty()) {
            return empty();
        }
        long count = 0;
        for (int[] values : source.values()) {
            count += values.length;
        }
        return new TonalPostings(source, count);
    }

    static int pack(int musicId, int frame) {
        if (musicId <= 0 || musicId > ID_MASK
                || frame < 0 || frame > FRAME_MASK) {
            throw new IllegalArgumentException("tonal posting out of range");
        }
        return (musicId << FRAME_BITS) | frame;
    }

    static int musicId(int posting) {
        return posting >>> FRAME_BITS;
    }

    static int frame(int posting) {
        return posting & FRAME_MASK;
    }

    int[] get(long hash) {
        return values.get(hash);
    }

    int size() {
        return values.size();
    }

    boolean isEmpty() {
        return values.isEmpty();
    }

    long postingCount() {
        return postingCount;
    }

    Iterable<Map.Entry<Long, int[]>> entries() {
        return Collections.unmodifiableMap(values).entrySet();
    }
}
