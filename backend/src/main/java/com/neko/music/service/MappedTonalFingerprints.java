package com.neko.music.service;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Set;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * 曲目和声声纹的只读视图：数据留在总索引文件里，按需从只读映射中取出单首曲目。
 *
 * <p>全曲库的和声声纹（每帧 14 字节）是识曲服务里最大的一块常驻堆内存，但一次查询只会
 * 校验几十首候选曲目。这里只在堆上保留每首曲目的定位信息，{@link #get} 时才物化成
 * {@link TonalFingerprintEngine.TonalFingerprint}；映射页是可回收的文件页缓存。</p>
 *
 * <p>总索引文件只会被原子替换，已映射的旧文件在本对象被回收前保持不变。</p>
 */
final class MappedTonalFingerprints extends AbstractMap<Integer, TonalFingerprintEngine.TonalFingerprint> {
    /** 每帧 12 字节色度 + 1 字节和弦 + 1 字节主音高。 */
    private static final long FRAME_BYTES = 14L;

    private final MemorySegment region;
    private final int[] ids;
    private final long[] offsets;
    private final int[] frameCounts;
    private final long[] sampleCounts;

    private MappedTonalFingerprints(MemorySegment region, int[] ids, long[] offsets,
            int[] frameCounts, long[] sampleCounts) {
        this.region = region;
        this.ids = ids;
        this.offsets = offsets;
        this.frameCounts = frameCounts;
        this.sampleCounts = sampleCounts;
    }

    /** 记录各曲目声纹在文件中的位置，最后一次性映射覆盖它们的最小区间。 */
    static final class Builder {
        private int[] ids = new int[1024];
        private long[] offsets = new long[1024];
        private int[] frameCounts = new int[1024];
        private long[] sampleCounts = new long[1024];
        private int size;

        /** @param offset 色度数据在文件中的绝对偏移，其后依次是和弦与主音高 */
        void add(int musicId, long offset, int frameCount, long sampleCount) {
            if (musicId <= 0 || offset < 0 || frameCount < 0) {
                throw new IllegalArgumentException("invalid tonal fingerprint location");
            }
            if (size == ids.length) {
                ids = Arrays.copyOf(ids, size * 2);
                offsets = Arrays.copyOf(offsets, size * 2);
                frameCounts = Arrays.copyOf(frameCounts, size * 2);
                sampleCounts = Arrays.copyOf(sampleCounts, size * 2);
            }
            ids[size] = musicId;
            offsets[size] = offset;
            frameCounts[size] = frameCount;
            sampleCounts[size] = sampleCount;
            size++;
        }

        MappedTonalFingerprints map(Path file) throws IOException {
            Integer[] order = new Integer[size];
            for (int i = 0; i < size; i++) {
                order[i] = i;
            }
            Arrays.sort(order, (left, right) -> Integer.compare(ids[left], ids[right]));
            int[] sortedIds = new int[size];
            long[] sortedOffsets = new long[size];
            int[] sortedFrames = new int[size];
            long[] sortedSamples = new long[size];
            long start = Long.MAX_VALUE;
            long end = 0;
            for (int i = 0; i < size; i++) {
                int from = order[i];
                sortedIds[i] = ids[from];
                if (i > 0 && sortedIds[i] == sortedIds[i - 1]) {
                    throw new IOException("duplicate tonal music id: " + sortedIds[i]);
                }
                sortedOffsets[i] = offsets[from];
                sortedFrames[i] = frameCounts[from];
                sortedSamples[i] = sampleCounts[from];
                start = Math.min(start, offsets[from]);
                end = Math.max(end, offsets[from] + frameCounts[from] * FRAME_BYTES);
            }
            if (size == 0 || end == start) {
                return new MappedTonalFingerprints(
                        MemorySegment.NULL, sortedIds, sortedOffsets, sortedFrames, sortedSamples);
            }
            for (int i = 0; i < size; i++) {
                sortedOffsets[i] -= start;
            }
            try (FileChannel channel = FileChannel.open(file)) {
                if (end > channel.size()) {
                    throw new IOException("tonal fingerprints extend past the end of the index file");
                }
                // 自动 Arena：映射随本对象一起被回收，关闭通道不影响映射。
                MemorySegment region = channel.map(
                        FileChannel.MapMode.READ_ONLY, start, end - start, Arena.ofAuto());
                return new MappedTonalFingerprints(
                        region, sortedIds, sortedOffsets, sortedFrames, sortedSamples);
            }
        }
    }

    @Override
    public TonalFingerprintEngine.TonalFingerprint get(Object key) {
        if (!(key instanceof Integer musicId)) {
            return null;
        }
        int at = Arrays.binarySearch(ids, musicId);
        return at < 0 ? null : materialize(at);
    }

    private TonalFingerprintEngine.TonalFingerprint materialize(int at) {
        int frames = frameCounts[at];
        if (frames == 0) {
            return new TonalFingerprintEngine.TonalFingerprint(
                    new byte[0], new byte[0], new byte[0], 0, sampleCounts[at]);
        }
        long offset = offsets[at];
        byte[] chroma = region.asSlice(offset, frames * 12L).toArray(JAVA_BYTE);
        byte[] chords = region.asSlice(offset + frames * 12L, frames).toArray(JAVA_BYTE);
        byte[] pitches = region.asSlice(offset + frames * 13L, frames).toArray(JAVA_BYTE);
        return new TonalFingerprintEngine.TonalFingerprint(
                chroma, chords, pitches, frames, sampleCounts[at]);
    }

    @Override
    public boolean containsKey(Object key) {
        return key instanceof Integer musicId && Arrays.binarySearch(ids, musicId) >= 0;
    }

    @Override
    public int size() {
        return ids.length;
    }

    /** 只遍历曲目 ID，不物化声纹。 */
    @Override
    public Set<Integer> keySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Integer> iterator() {
                return new Iterator<>() {
                    private int next;

                    @Override
                    public boolean hasNext() {
                        return next < ids.length;
                    }

                    @Override
                    public Integer next() {
                        if (!hasNext()) {
                            throw new NoSuchElementException();
                        }
                        return ids[next++];
                    }
                };
            }

            @Override
            public boolean contains(Object key) {
                return containsKey(key);
            }

            @Override
            public int size() {
                return ids.length;
            }
        };
    }

    /** 逐条物化；只应用于测试或落盘这类顺序遍历，不要整体复制到堆上。 */
    @Override
    public Set<Entry<Integer, TonalFingerprintEngine.TonalFingerprint>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<Integer, TonalFingerprintEngine.TonalFingerprint>> iterator() {
                return new Iterator<>() {
                    private int next;

                    @Override
                    public boolean hasNext() {
                        return next < ids.length;
                    }

                    @Override
                    public Entry<Integer, TonalFingerprintEngine.TonalFingerprint> next() {
                        if (!hasNext()) {
                            throw new NoSuchElementException();
                        }
                        int at = next++;
                        return new SimpleImmutableEntry<>(ids[at], materialize(at));
                    }
                };
            }

            @Override
            public int size() {
                return ids.length;
            }
        };
    }
}
