package com.neko.music.service;

import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.DataInputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.ref.Reference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractSet;
import java.util.BitSet;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.foreign.ValueLayout.*;

/**
 * Rust 所有的经典声纹索引。FFM 每次批量传入查询，posting 不在 Java 堆里留副本。
 * 自动 Arena 释放原生 Arc；查询期间通过 reachabilityFence 保证句柄仍然存活。
 *
 * <p>一层有两种形态：</p>
 * <ul>
 *   <li>映射层（{@link #open}）：只读映射持久化文件里的扁平段，数据是可回收的文件页缓存，
 *       不占匿名内存；重启后的整份索引就是一个映射层。</li>
 *   <li>哈希表层（{@link #create} / {@link #read}）：原生堆内存，只用于进程内的增量追加
 *       和旧格式文件的一次性读取。</li>
 * </ul>
 * <p>{@link #exportFlat} 把所有层合并回一个扁平段，因此落盘后的文件永远只有一层。</p>
 */
final class RustFingerprintIndex extends FingerprintPostings {
    private static final Bindings NATIVE = load();
    private final Arena owner = Arena.ofAuto();
    /** 只被清理回调与 {@link #releaseNow()} 捕获，保证原生句柄只释放一次。 */
    private final AtomicBoolean released = new AtomicBoolean();
    private final MemorySegment handle;
    private final RustFingerprintIndex base;
    private final int size;
    private final long count;
    private final long nativeBytes;

    static RustFingerprintIndex create(Map<Long, long[]> additions, RustFingerprintIndex base) {
        return new RustFingerprintIndex(additions, base);
    }

    private RustFingerprintIndex(Map<Long, long[]> additions, RustFingerprintIndex base) {
        this(additions.size(), count(additions), base, (slots, values, capacity) -> {
            long offset = 0;
            for (var entry : additions.entrySet()) {
                long[] posting = entry.getValue();
                insert(slots, capacity, entry.getKey(), offset, posting.length);
                MemorySegment.copy(posting, 0, values, JAVA_LONG, offset * 8, posting.length);
                offset += posting.length;
            }
        });
    }

    /** 从持久化流直接写入原生区域，不在堆里重建全量 Map 与 posting 数组。 */
    static RustFingerprintIndex read(DataInputStream input, int hashes, long postings, Set<Integer> musicIds)
            throws IOException {
        return read(input, hashes, postings, musicIds, null);
    }

    /** 读取增量层，基础层保持共享，不复制旧 posting。 */
    static RustFingerprintIndex read(DataInputStream input, int hashes, long postings,
            Set<Integer> musicIds, RustFingerprintIndex base) throws IOException {
        try {
            return new RustFingerprintIndex(hashes, postings, base, (slots, values, capacity) -> {
                long offset = 0;
                for (int i = 0; i < hashes; i++) {
                    long hash = input.readLong();
                    int length = input.readInt();
                    if (length <= 0 || length > 10_000_000 || offset + length > postings) {
                        throw new IOException("invalid hash posting count");
                    }
                    insert(slots, capacity, hash, offset, length);
                    for (int j = 0; j < length; j++) {
                        long posting = input.readLong();
                        // 增量层允许保留已删除曲目的旧 posting；查询会按曲目快照过滤。
                        values.set(JAVA_LONG, (offset + j) * 8, posting);
                    }
                    offset += length;
                }
                if (offset != postings) {
                    throw new IOException("invalid total posting count");
                }
            });
        } catch (RuntimeException error) {
            if (error.getCause() instanceof IOException io) {
                throw io;
            }
            throw error;
        }
    }

    private static void insert(MemorySegment slots, int capacity, long hash, long offset, int length)
            throws IOException {
        int slot = (int) nativeBucket(hash) & (capacity - 1);
        while (slots.get(JAVA_INT, slot * 16L + 12) != 0) {
            if (slots.get(JAVA_LONG, slot * 16L) == hash) {
                throw new IOException("duplicate hash in persistent index");
            }
            slot = (slot + 1) & (capacity - 1);
        }
        slots.set(JAVA_LONG, slot * 16L, hash);
        slots.set(JAVA_INT, slot * 16L + 8, Math.toIntExact(offset));
        slots.set(JAVA_INT, slot * 16L + 12, length);
    }

    private static long count(Map<Long, long[]> additions) {
        long ownCount = 0;
        for (long[] posting : additions.values()) {
            if (posting == null || posting.length == 0) {
                throw new IllegalArgumentException("posting list cannot be empty");
            }
            ownCount = Math.addExact(ownCount, posting.length);
        }
        return ownCount;
    }

    @FunctionalInterface
    private interface Writer {
        void write(MemorySegment slots, MemorySegment values, int capacity) throws IOException;
    }

    private RustFingerprintIndex(int hashes, long ownCount, RustFingerprintIndex base, Writer writer) {
        this.base = base;
        MemorySegment created;
        try {
            MemorySegment parent = base == null ? MemorySegment.NULL : base.handle;
            created = (MemorySegment) NATIVE.create.invokeExact((long) hashes, ownCount,
                    parent);
        } catch (Throwable error) {
            throw failed(error);
        } finally {
            Reference.reachabilityFence(base);
        }
        if (created.address() == 0) {
            throw new OutOfMemoryError("Rust 声纹索引分配失败");
        }
        boolean registered = false;
        try {
            int capacity = Math.toIntExact((long) NATIVE.capacity.invokeExact(created));
            MemorySegment rawSlots = (MemorySegment) NATIVE.slots.invokeExact(created);
            MemorySegment rawValues = (MemorySegment) NATIVE.values.invokeExact(created);
            MemorySegment writableSlots = rawSlots.reinterpret(capacity * 16L);
            MemorySegment writableValues = rawValues.reinterpret(ownCount * 8L);
            writer.write(writableSlots, writableValues, capacity);
            int status = (int) NATIVE.seal.invokeExact(created, (long) hashes);
            if (status != 0) {
                throw new IllegalStateException("Rust 声纹索引封装失败");
            }
            size = Math.toIntExact((long) NATIVE.size.invokeExact(created));
            count = (long) NATIVE.count.invokeExact(created);
            nativeBytes = (long) NATIVE.bytes.invokeExact(created);
            handle = register(created);
            registered = true;
        } catch (Throwable error) {
            throw failed(error);
        } finally {
            if (!registered) {
                release(created);
            }
        }
    }

    /** 只读映射 {@code file} 中 {@code [offset, offset + length)} 的扁平索引段。 */
    static RustFingerprintIndex open(Path file, long offset, long length) throws IOException {
        return new RustFingerprintIndex(file, offset, length);
    }

    private RustFingerprintIndex(Path file, long offset, long length) throws IOException {
        this.base = null;
        MemorySegment created;
        try (Arena request = Arena.ofConfined()) {
            MemorySegment path = nativePath(request, file);
            created = (MemorySegment) NATIVE.open.invokeExact(path, path.byteSize(), offset, length);
        } catch (Throwable error) {
            throw failed(error);
        }
        if (created.address() == 0) {
            throw new IOException("persistent index section is missing or damaged");
        }
        boolean registered = false;
        try {
            size = Math.toIntExact((long) NATIVE.size.invokeExact(created));
            count = (long) NATIVE.count.invokeExact(created);
            nativeBytes = (long) NATIVE.bytes.invokeExact(created);
            handle = register(created);
            registered = true;
        } catch (Throwable error) {
            throw failed(error);
        } finally {
            if (!registered) {
                release(created);
            }
        }
    }

    private MemorySegment register(MemorySegment created) {
        AtomicBoolean guard = released;
        // 回调不能捕获 this，否则自动 Arena 永远不会被回收。
        return created.reinterpret(0, owner, segment -> {
            if (guard.compareAndSet(false, true)) {
                release(segment);
            }
        });
    }

    private static MemorySegment nativePath(Arena arena, Path file) {
        byte[] bytes = file.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8);
        MemorySegment path = arena.allocate(bytes.length);
        MemorySegment.copy(bytes, 0, path, JAVA_BYTE, 0, bytes.length);
        return path;
    }

    /**
     * 立刻释放本层及其所有基础层的原生内存，不等垃圾回收。
     *
     * <p>只能在确认没有任何线程还会使用这些层之后调用（旧格式文件读入并转换完成、
     * 尚未对外发布时）；调用后再使用这些对象是释放后使用。</p>
     */
    void releaseNow() {
        for (RustFingerprintIndex layer = this; layer != null; layer = layer.base) {
            if (layer.released.compareAndSet(false, true)) {
                release(layer.handle);
            }
        }
    }

    /**
     * 把所有层合并成一个按 hash 排序的扁平段，追加到 {@code file} 末尾（对齐后）。
     * {@code live} 非空时只保留其中曲目的 posting，posting 全部失效的 hash 整条丢弃。
     * 合并在原生侧流式完成，额外内存只与增量层大小有关。
     *
     * @return {@code [段偏移, 段长度, hash 数, posting 数]}
     */
    long[] exportFlat(Path file, BitSet live) throws IOException {
        try (Arena request = Arena.ofConfined()) {
            MemorySegment path = nativePath(request, file);
            MemorySegment words = MemorySegment.NULL;
            long wordCount = 0;
            if (live != null) {
                long[] bits = live.toLongArray();
                wordCount = bits.length;
                words = request.allocate(Math.max(8L, bits.length * 8L), 8);
                MemorySegment.copy(bits, 0, words, JAVA_LONG, 0, bits.length);
            }
            MemorySegment output = request.allocate(32, 8);
            int status = (int) NATIVE.export.invokeExact(
                    handle, path, path.byteSize(), words, wordCount, output);
            if (status != 0) {
                throw new IOException("failed to write persistent index section");
            }
            return output.toArray(JAVA_LONG);
        } catch (IOException error) {
            throw error;
        } catch (Throwable error) {
            throw failed(error);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    private static long nativeBucket(long hash) {
        hash = (hash ^ (hash >>> 33)) * 0xff51afd7ed558ccdL;
        hash = (hash ^ (hash >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return hash ^ (hash >>> 33);
    }

    Optional<AudioFingerprintEngine.Match> findBest(AudioFingerprintEngine.Fingerprint query,
            int musicCount, int minimum, double confidence) {
        try (Arena request = Arena.ofConfined()) {
            MemorySegment points = request.allocate(query.landmarks().size() * 16L, 8);
            int i = 0;
            for (var landmark : query.landmarks()) {
                points.set(JAVA_LONG, i * 16L, landmark.hash());
                points.set(JAVA_LONG, i * 16L + 8, landmark.timeFrame());
                i++;
            }
            MemorySegment output = request.allocate(24, 8);
            int status = (int) NATIVE.find.invokeExact(handle, points, (long) i, query.sampleCount(),
                    musicCount, minimum, confidence, output);
            if (status < 0) {
                throw new IllegalStateException("Rust 声纹匹配失败");
            }
            if (status == 0) {
                return Optional.empty();
            }
            return Optional.of(new AudioFingerprintEngine.Match(output.get(JAVA_INT, 0),
                    output.get(JAVA_INT, 4), output.get(JAVA_DOUBLE, 8),
                    output.get(JAVA_INT, 16), output.get(JAVA_INT, 20)));
        } catch (Throwable error) {
            throw failed(error);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    long nativeBytes() {
        return nativeBytes;
    }

    @Override
    long[] get(long hash) {
        long[] own = ownPostings(hash);
        long[] inherited = base == null ? null : base.get(hash);
        if (own == null) {
            return inherited;
        }
        if (inherited == null) {
            return own;
        }
        long[] merged = new long[inherited.length + own.length];
        System.arraycopy(inherited, 0, merged, 0, inherited.length);
        System.arraycopy(own, 0, merged, inherited.length, own.length);
        return merged;
    }

    private long[] ownPostings(long hash) {
        try (Arena request = Arena.ofConfined()) {
            MemorySegment length = request.allocate(JAVA_LONG);
            MemorySegment found = (MemorySegment) NATIVE.own.invokeExact(handle, hash, length);
            long count = length.get(JAVA_LONG, 0);
            return found.address() == 0 ? null : found.reinterpret(count * 8).toArray(JAVA_LONG);
        } catch (Throwable error) {
            throw failed(error);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    long postingCount() {
        return count;
    }

    /** 所有层去重后的 hash（升序）。一次性取出全部键，仅供测试与离线核对遍历。 */
    private long[] keys() {
        try (Arena request = Arena.ofConfined()) {
            MemorySegment output = request.allocate(Math.max(8L, size * 8L), 8);
            long written = (long) NATIVE.keys.invokeExact(handle, output, (long) size);
            if (written != size) {
                throw new IllegalStateException("Rust 声纹索引目录遍历失败");
            }
            return output.asSlice(0, size * 8L).toArray(JAVA_LONG);
        } catch (Throwable error) {
            throw failed(error);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    @Override
    public Set<Entry<Long, long[]>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public int size() {
                return size;
            }

            @Override
            public Iterator<Entry<Long, long[]>> iterator() {
                long[] hashes = keys();
                return new Iterator<>() {
                    private int next;

                    @Override
                    public boolean hasNext() {
                        return next < hashes.length;
                    }

                    @Override
                    public Entry<Long, long[]> next() {
                        if (!hasNext()) {
                            throw new NoSuchElementException();
                        }
                        long hash = hashes[next++];
                        return new SimpleImmutableEntry<>(hash, RustFingerprintIndex.this.get(hash));
                    }
                };
            }
        };
    }

    private static void release(MemorySegment handle) {
        try {
            NATIVE.drop.invokeExact(handle);
        } catch (Throwable error) {
            LoggerFactory.getLogger(RustFingerprintIndex.class).error("释放 Rust 声纹索引失败", error);
        }
    }

    private static RuntimeException failed(Throwable error) {
        if (error instanceof Error fatal) {
            throw fatal;
        }
        return error instanceof RuntimeException runtime ? runtime
                : new IllegalStateException("调用 Rust 识曲库失败", error);
    }

    private static Bindings load() {
        try {
            String resource = "/native/linux-x86_64/libneko_recognition.so";
            Path library = null;
            for (Path candidate : new Path[]{
                    Path.of("native/recognition/target/release/libneko_recognition.so"),
                    Path.of("backend/native/recognition/target/release/libneko_recognition.so")}) {
                if (Files.isRegularFile(candidate)) {
                    library = candidate.toAbsolutePath();
                    break;
                }
            }
            if (library == null) {
                try (var input = RustFingerprintIndex.class.getResourceAsStream(resource)) {
                    if (input == null) {
                        throw new IOException("未找到内嵌 Rust 识曲库");
                    }
                    library = Files.createTempFile("neko-recognition-", ".so");
                    Files.copy(input, library, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    library.toFile().deleteOnExit();
                }
            }
            Bindings bindings = new Bindings(SymbolLookup.libraryLookup(library, Arena.global()));
            LoggerFactory.getLogger(RustFingerprintIndex.class).info("经典声纹索引与匹配已启用 Rust 引擎");
            return bindings;
        } catch (Throwable error) {
            if (error instanceof Error fatal) {
                throw fatal;
            }
            throw new IllegalStateException("Rust 识曲库不可用，请检查原生库打包与运行环境", error);
        }
    }

    private static final class Bindings {
        private final MethodHandle create, values, slots, capacity, size, count, bytes, seal, drop, find;
        private final MethodHandle open, export, own, keys;

        private Bindings(SymbolLookup symbols) throws Throwable {
            var linker = Linker.nativeLinker();
            MethodHandle abi = linker.downcallHandle(symbols.findOrThrow("neko_index_abi"),
                    FunctionDescriptor.of(JAVA_INT));
            if ((int) abi.invokeExact() != 2) {
                throw new IllegalStateException("Rust 识曲 ABI 版本不匹配");
            }
            create = bind(symbols, "new", FunctionDescriptor.of(ADDRESS, JAVA_LONG, JAVA_LONG, ADDRESS));
            values = bind(symbols, "values", FunctionDescriptor.of(ADDRESS, ADDRESS));
            slots = bind(symbols, "slots", FunctionDescriptor.of(ADDRESS, ADDRESS));
            capacity = bind(symbols, "capacity", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
            size = bind(symbols, "size", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
            count = bind(symbols, "count", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
            bytes = bind(symbols, "bytes", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
            seal = bind(symbols, "seal", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG));
            drop = bind(symbols, "drop", FunctionDescriptor.ofVoid(ADDRESS));
            open = bind(symbols, "open", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_LONG));
            export = bind(symbols, "export", FunctionDescriptor.of(
                    JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS));
            own = bind(symbols, "own", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
            keys = bind(symbols, "keys", FunctionDescriptor.of(JAVA_LONG, ADDRESS, ADDRESS, JAVA_LONG));
            find = bind(symbols, "find", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG,
                    JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_DOUBLE, ADDRESS));
        }

        private static MethodHandle bind(SymbolLookup symbols, String name, FunctionDescriptor descriptor) {
            return Linker.nativeLinker().downcallHandle(symbols.findOrThrow("neko_index_" + name), descriptor);
        }
    }
}
