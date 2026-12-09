package com.neko.music.service;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * 增量构建用的和声声纹表：共享只读的基础表，只在堆上保存本轮新增与删除的曲目。
 *
 * <p>旧实现每次增量都把全曲库声纹复制进一个新的 {@code LinkedHashMap} 再 {@code Map.copyOf}，
 * 基础表若是 {@link MappedTonalFingerprints}，那样会把整份映射数据物化回堆上。</p>
 *
 * <p>构建线程写完后随快照发布，之后只读。以另一个分层表为基础时会合并成一层。</p>
 */
final class LayeredTonalFingerprints extends AbstractMap<Integer, TonalFingerprintEngine.TonalFingerprint> {
    private final Map<Integer, TonalFingerprintEngine.TonalFingerprint> base;
    private final Map<Integer, TonalFingerprintEngine.TonalFingerprint> added;
    private final Set<Integer> removed;

    LayeredTonalFingerprints(Map<Integer, TonalFingerprintEngine.TonalFingerprint> base) {
        if (base instanceof LayeredTonalFingerprints layered) {
            this.base = layered.base;
            this.added = new HashMap<>(layered.added);
            this.removed = new HashSet<>(layered.removed);
        } else {
            this.base = base == null ? Map.of() : base;
            this.added = new HashMap<>();
            this.removed = new HashSet<>();
        }
    }

    @Override
    public TonalFingerprintEngine.TonalFingerprint get(Object key) {
        TonalFingerprintEngine.TonalFingerprint own = added.get(key);
        if (own != null) {
            return own;
        }
        return removed.contains(key) ? null : base.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
        return added.containsKey(key) || !removed.contains(key) && base.containsKey(key);
    }

    /** 不返回被替换的旧值，避免为此从映射中物化一份声纹。 */
    @Override
    public TonalFingerprintEngine.TonalFingerprint put(
            Integer musicId, TonalFingerprintEngine.TonalFingerprint fingerprint) {
        if (musicId == null || fingerprint == null) {
            throw new NullPointerException();
        }
        removed.remove(musicId);
        added.put(musicId, fingerprint);
        return null;
    }

    /** 同样不返回旧值。 */
    @Override
    public TonalFingerprintEngine.TonalFingerprint remove(Object key) {
        added.remove(key);
        if (key instanceof Integer musicId && base.containsKey(musicId)) {
            removed.add(musicId);
        }
        return null;
    }

    @Override
    public int size() {
        int extra = 0;
        for (Integer musicId : added.keySet()) {
            if (!base.containsKey(musicId)) {
                extra++;
            }
        }
        return base.size() - removed.size() + extra;
    }

    /** 只遍历曲目 ID，不物化声纹：先是基础表中未删除的，再是只在本层新增的。 */
    @Override
    public Set<Integer> keySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Integer> iterator() {
                Iterator<Integer> inherited = base.keySet().iterator();
                Iterator<Integer> own = added.keySet().iterator();
                return new Iterator<>() {
                    private Integer next;

                    @Override
                    public boolean hasNext() {
                        while (next == null && inherited.hasNext()) {
                            Integer candidate = inherited.next();
                            if (!removed.contains(candidate)) {
                                next = candidate;
                            }
                        }
                        while (next == null && own.hasNext()) {
                            Integer candidate = own.next();
                            if (!base.containsKey(candidate)) {
                                next = candidate;
                            }
                        }
                        return next != null;
                    }

                    @Override
                    public Integer next() {
                        if (!hasNext()) {
                            throw new NoSuchElementException();
                        }
                        Integer result = next;
                        next = null;
                        return result;
                    }
                };
            }

            @Override
            public boolean contains(Object key) {
                return containsKey(key);
            }

            @Override
            public int size() {
                return LayeredTonalFingerprints.this.size();
            }
        };
    }

    /** 逐条取值；基础表是映射时会逐条物化，只应用于顺序遍历。 */
    @Override
    public Set<Entry<Integer, TonalFingerprintEngine.TonalFingerprint>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<Integer, TonalFingerprintEngine.TonalFingerprint>> iterator() {
                Iterator<Integer> keys = keySet().iterator();
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return keys.hasNext();
                    }

                    @Override
                    public Entry<Integer, TonalFingerprintEngine.TonalFingerprint> next() {
                        Integer musicId = keys.next();
                        return new SimpleImmutableEntry<>(musicId, get(musicId));
                    }
                };
            }

            @Override
            public int size() {
                return LayeredTonalFingerprints.this.size();
            }
        };
    }
}
