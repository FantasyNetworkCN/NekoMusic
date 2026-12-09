// SPDX-License-Identifier: AGPL-3.0-or-later
// 匹配语义源自项目的 Panako 派生实现，保留原阈值、稳定排序及时间对齐表达式。
use std::collections::{HashMap, HashSet};
use std::hash::{BuildHasherDefault, Hasher};
use std::mem::size_of;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Arc;

const MAX_COMPARISONS: usize = 8_000_000;
const HOP_SIZE: f64 = 128.0;
const SAMPLE_RATE: f64 = 16_000.0;

/// 哈希仅来自已提取的内部数值特征，使用混合全部位的整数散列。
#[derive(Default)]
struct FeatureHasher(u64);
impl Hasher for FeatureHasher {
    fn finish(&self) -> u64 {
        self.0
    }
    fn write(&mut self, bytes: &[u8]) {
        for byte in bytes {
            self.write_u64(*byte as u64);
        }
    }
    fn write_u64(&mut self, value: u64) {
        let mut mixed = value ^ self.0.wrapping_mul(0x9e3779b97f4a7c15);
        mixed = (mixed ^ (mixed >> 33)).wrapping_mul(0xff51afd7ed558ccd);
        mixed = (mixed ^ (mixed >> 33)).wrapping_mul(0xc4ceb9fe1a85ec53);
        self.0 = mixed ^ (mixed >> 33);
    }
    fn write_i32(&mut self, value: i32) {
        self.write_u64(value as u64);
    }
}
type FeatureBuildHasher = BuildHasherDefault<FeatureHasher>;

#[repr(C)]
#[derive(Clone, Copy, Default, Debug)]
struct Slot {
    hash: u64,
    offset: u32,
    length: u32,
}

const POSTING_BYTES: usize = 5;
const POSTING_FRAME_BITS: u32 = 18;
const POSTING_FRAME_MASK: u64 = (1 << POSTING_FRAME_BITS) - 1;

#[cfg(test)]
const POSTING_ID_MASK: u64 = (1 << 22) - 1;

#[cfg(test)]
fn pack_posting(posting: u64) -> [u8; POSTING_BYTES] {
    let packed = (((posting >> 32) & POSTING_ID_MASK) << POSTING_FRAME_BITS)
        | (posting & POSTING_FRAME_MASK);
    [
        packed as u8,
        (packed >> 8) as u8,
        (packed >> 16) as u8,
        (packed >> 24) as u8,
        (packed >> 32) as u8,
    ]
}

fn unpack_posting(bytes: &[u8], index: usize) -> u64 {
    let at = index * POSTING_BYTES;
    let packed = bytes[at] as u64
        | (bytes[at + 1] as u64) << 8
        | (bytes[at + 2] as u64) << 16
        | (bytes[at + 3] as u64) << 24
        | (bytes[at + 4] as u64) << 32;
    ((packed >> POSTING_FRAME_BITS) << 32) | (packed & POSTING_FRAME_MASK)
}

#[derive(Default)]
pub struct Index {
    slots: Box<[Slot]>,
    postings: Box<[u8]>,
    entries: usize,
    total_postings: u64,
    base: Option<Arc<Index>>,
}

fn bucket(mut key: u64) -> usize {
    key = (key ^ (key >> 33)).wrapping_mul(0xff51afd7ed558ccd);
    key = (key ^ (key >> 33)).wrapping_mul(0xc4ceb9fe1a85ec53);
    (key ^ (key >> 33)) as usize
}

impl Index {
    fn new(entries: usize, postings: usize, base: Option<Arc<Index>>) -> Option<Self> {
        if postings > u32::MAX as usize {
            return None;
        }
        let capacity = entries
            .checked_mul(4)?
            .checked_div(3)?
            .checked_add(1)?
            .checked_next_power_of_two()?;
        let mut slots = Vec::new();
        slots.try_reserve_exact(capacity).ok()?;
        slots.resize(capacity, Slot::default());
        let mut values = Vec::new();
        let posting_bytes = postings.checked_mul(POSTING_BYTES)?;
        values.try_reserve_exact(posting_bytes).ok()?;
        values.resize(posting_bytes, 0);
        Some(Self {
            slots: slots.into_boxed_slice(),
            postings: values.into_boxed_slice(),
            entries: base.as_ref().map_or(0, |index| index.entries),
            total_postings: base.as_ref().map_or(0, |index| index.total_postings),
            base,
        })
    }

    fn own(&self, hash: u64) -> Option<&[u8]> {
        let mask = self.slots.len() - 1;
        let mut at = bucket(hash) & mask;
        loop {
            let slot = &self.slots[at];
            if slot.length == 0 {
                return None;
            }
            if slot.hash == hash {
                let start = slot.offset as usize * POSTING_BYTES;
                return Some(
                    &self.postings[start..start + slot.length as usize * POSTING_BYTES],
                );
            }
            at = (at + 1) & mask;
        }
    }

    fn get(&self, hash: u64) -> Option<&[u8]> {
        self.own(hash)
            .or_else(|| self.base.as_ref().and_then(|base| base.get(hash)))
    }

    fn visit_postings<F: FnMut(&[u8])>(&self, hash: u64, visit: &mut F) {
        if let Some(base) = &self.base {
            base.visit_postings(hash, visit);
        }
        if let Some(own) = self.own(hash) {
            visit(own);
        }
    }

    #[cfg(test)]
    fn insert(&mut self, hash: u64, offset: usize, length: usize) -> bool {
        if length == 0
            || length > u32::MAX as usize
            || offset
                .checked_add(length)
                .is_none_or(|end| end > self.postings.len() / POSTING_BYTES)
        {
            return false;
        }
        let mask = self.slots.len() - 1;
        let mut at = bucket(hash) & mask;
        for _ in 0..self.slots.len() {
            if self.slots[at].length == 0 {
                let previous = self.base.as_ref().and_then(|base| base.get(hash));
                self.total_postings += length as u64;
                if previous.is_none() {
                    self.entries += 1;
                }
                self.slots[at] = Slot {
                    hash,
                    offset: offset as u32,
                    length: length as u32,
                };
                return true;
            }
            if self.slots[at].hash == hash {
                return false;
            }
            at = (at + 1) & mask;
        }
        false
    }

    #[cfg(test)]
    fn set_posting(&mut self, index: usize, posting: u64) {
        let at = index * POSTING_BYTES;
        self.postings[at..at + POSTING_BYTES].copy_from_slice(&pack_posting(posting));
    }

    #[cfg(test)]
    fn unpacked(&self, hash: u64) -> Option<Vec<u64>> {
        self.get(hash)
            .map(|bytes| (0..bytes.len() / POSTING_BYTES).map(|i| unpack_posting(bytes, i)).collect())
    }

    fn bytes(&self) -> usize {
        size_of::<Self>()
            + 2 * size_of::<usize>()
            + self.slots.len() * size_of::<Slot>()
            + self.postings.len()
            + self.base.as_ref().map_or(0, |base| base.bytes())
    }
}

#[repr(C)]
#[derive(Clone, Copy, Default, Debug, PartialEq)]
pub struct Match {
    music_id: i32,
    aligned: i32,
    confidence: f64,
    offset: i32,
    runner_up: i32,
}

fn median(values: &mut [f64]) -> f64 {
    // 输入是有限的整数差和有限斜率，不包含 NaN。
    let middle = values.len() / 2;
    let even = values.len() % 2 == 0;
    let (lower, center, _) =
        values.select_nth_unstable_by(middle, |a, b| a.partial_cmp(b).unwrap());
    if even {
        let previous = lower.iter().copied().fold(f64::NEG_INFINITY, f64::max);
        (previous + *center) / 2.0
    } else {
        *center
    }
}

fn query_time(hit: u64) -> i32 {
    (hit >> 32) as i32
}
fn delta(hit: u64) -> i32 {
    (hit as i32).wrapping_sub(query_time(hit))
}

fn alignment(hits: &[u64], work: &mut Vec<f64>) -> (f64, f64) {
    // 每次查询共用一块工作区，避免为每首候选曲目反复分配和释放。
    work.resize(hits.len(), 0.0);
    let mut slope = 0.0;
    if hits.len() >= 4 {
        let part = 2.max(hits.len() / 5);
        let first = &hits[..part];
        let last = &hits[hits.len() - part..];
        let average = |values: &[u64]| {
            values
                .iter()
                .fold(0.0, |sum, &hit| sum + query_time(hit) as f64)
                / values.len() as f64
        };
        let x1 = average(first);
        let x2 = average(last);
        for (target, &hit) in work.iter_mut().zip(first) {
            *target = delta(hit) as f64;
        }
        let y1 = median(&mut work[..part]);
        for (target, &hit) in work.iter_mut().zip(last) {
            *target = delta(hit) as f64;
        }
        let y2 = median(&mut work[..part]);
        if (x2 - x1).abs() > 1.0 {
            slope = (y2 - y1) / (x2 - x1);
            if !slope.is_finite() || slope.abs() > 0.35 {
                slope = 0.0;
            }
        }
    }
    for (target, &hit) in work.iter_mut().zip(hits) {
        *target = delta(hit) as f64 - slope * query_time(hit) as f64;
    }
    (slope, median(work))
}

fn retain_best(best: &mut Option<Match>, runner: &mut i32, candidate: Match) {
    match *best {
        None => *best = Some(candidate),
        Some(previous)
            if candidate.aligned > previous.aligned
                || (candidate.aligned == previous.aligned
                    && candidate.music_id < previous.music_id) =>
        {
            *runner = (*runner).max(previous.aligned);
            *best = Some(candidate);
        }
        Some(_) => *runner = (*runner).max(candidate.aligned),
    }
}

fn find(
    index: &Index,
    query: &[u64],
    sample_count: i64,
    music_count: i32,
    minimum: i32,
    minimum_confidence: f64,
) -> Option<Match> {
    let mut by_music: HashMap<i32, Vec<u64>, FeatureBuildHasher> = HashMap::default();
    // 提取器按时间、signed hash 排序，重复点必然相邻；该路径无需为整段录音建立去重哈希表。
    // 先验证顺序，无序输入仍保留完整去重语义。
    let ordered = query
        .chunks_exact(2)
        .map(|point| (point[1] as i32, point[0] as i64))
        .is_sorted();
    let mut unique = if ordered {
        HashSet::default()
    } else {
        HashSet::with_capacity_and_hasher(query.len() / 2, FeatureBuildHasher::default())
    };
    let mut previous = None;
    let mut comparable = 0;
    let mut comparisons = 0;
    let maximum = 512.max(music_count.wrapping_mul(64)) as usize;
    for point in query.chunks_exact(2) {
        let hash = point[0];
        let time = point[1] as i32;
        if ordered {
            if previous == Some((hash, time)) {
                continue;
            }
            previous = Some((hash, time));
        } else if !unique.insert((hash, time)) {
            continue;
        }
        let mut any = false;
        // 与 Java 相同，邻近范围按 signed long 判断是否发生溢出。
        let start = (hash as i64).wrapping_sub(2);
        let end = (hash as i64).wrapping_add(2);
        if start <= end {
            for candidate in start..=end {
                index.visit_postings(candidate as u64, &mut |postings| {
                    let posting_count = postings.len() / POSTING_BYTES;
                    if posting_count == 0 || posting_count > maximum {
                        return;
                    }
                    any = true;
                    for i in 0..posting_count {
                        let posting = unpack_posting(postings, i);
                        by_music
                            .entry((posting >> 32) as i32)
                            .or_default()
                            .push(((time as u64) << 32) | (posting & 0xffff_ffff));
                        comparisons += 1;
                        if comparisons >= MAX_COMPARISONS {
                            break;
                        }
                    }
                });
                if comparisons >= MAX_COMPARISONS {
                    break;
                }
            }
        }
        if any {
            comparable += 1;
        }
        if comparisons >= MAX_COMPARISONS {
            break;
        }
    }
    if comparable == 0 {
        return None;
    }
    let short = (sample_count as f64 / SAMPLE_RATE) < 6.0;
    let minimum = if short { 3 } else { 3.max(minimum) };
    let confidence_threshold = if short {
        minimum_confidence.min(0.03)
    } else {
        minimum_confidence
    };
    let mut best = None;
    let mut runner = 0;
    let mut work = Vec::new();
    for (music, mut hits) in by_music {
        if hits.len() < minimum as usize {
            continue;
        }
        if hits
            .windows(2)
            .any(|pair| query_time(pair[0]) > query_time(pair[1]))
        {
            hits.sort_by_key(|&hit| query_time(hit));
        }
        let (slope, intercept) = alignment(&hits, &mut work);
        let mut aligned = 0;
        let mut first = i32::MAX;
        let mut last = i32::MIN;
        for hit in hits {
            let time = query_time(hit);
            if (delta(hit) as f64 - (slope * time as f64 + intercept)).abs() <= 2.5 {
                aligned += 1;
                first = first.min(time);
                last = last.max(time);
            }
        }
        if aligned < minimum
            || (last.wrapping_sub(first).wrapping_mul(HOP_SIZE as i32) as f64 / SAMPLE_RATE) < 1.0
        {
            continue;
        }
        let confidence = (aligned as f64 / comparable as f64).min(1.0);
        if confidence < confidence_threshold {
            continue;
        }
        // 保持原先「对齐数降序、歌曲 ID 升序」的稳定择优，只维护判定需要的前两名。
        retain_best(
            &mut best,
            &mut runner,
            Match {
                music_id: music,
                aligned,
                confidence,
                offset: ((intercept + 0.5).floor() as i64 as i32).max(0),
                runner_up: 0,
            },
        );
    }
    let mut best = best?;
    let gap = if short { 1 } else { 3 };
    if runner != 0
        && best.aligned < runner + gap
        && (best.aligned as f64) < (runner as f64 * 1.10).ceil()
    {
        return None;
    }
    best.runner_up = runner;
    Some(best)
}

// ABI 只接收受信 Java 桥接层的参数；不可变 Arc 索引支持并发查询。
// 所有可能分配或 panic 的入口都截获 unwind，不允许异常穿过 C ABI。
/// # Safety
/// base 必须为空或仍存活的 Arc 原始指针；返回指针须且仅须释放一次。
#[no_mangle]
pub unsafe extern "C" fn neko_index_new(
    entries: u64,
    postings: u64,
    base: *const Index,
) -> *const Index {
    catch_unwind(AssertUnwindSafe(|| {
        let base = if base.is_null() {
            None
        } else {
            Arc::increment_strong_count(base);
            Some(Arc::from_raw(base))
        };
        Index::new(entries.try_into().ok()?, postings.try_into().ok()?, base)
            .map(|index| Arc::into_raw(Arc::new(index)))
    }))
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null())
}

/// # Safety
/// index 必须存活；返回内存仅允许在 seal 前由唯一构建线程写入。
#[no_mangle]
pub unsafe extern "C" fn neko_index_values(index: *const Index) -> *mut u8 {
    let mut owner = std::mem::ManuallyDrop::new(Arc::from_raw(index));
    Arc::get_mut(&mut owner)
        .map(|index| index.postings.as_mut_ptr())
        .unwrap_or(std::ptr::null_mut())
}

/// # Safety
/// index 必须已封装且存活，output 指向可写的 u64；返回切片不得超出 index 的生命周期。
#[no_mangle]
pub unsafe extern "C" fn neko_index_get(
    index: *const Index,
    hash: u64,
    output: *mut u64,
) -> *const u8 {
    match (*index).get(hash) {
        Some(values) => {
            *output = (values.len() / POSTING_BYTES) as u64;
            values.as_ptr()
        }
        None => {
            *output = 0;
            std::ptr::null()
        }
    }
}

/// # Safety
/// index 必须存活；返回内存仅允许在 seal 前由唯一构建线程写入合法 Slot。
#[no_mangle]
pub unsafe extern "C" fn neko_index_slots(index: *const Index) -> *mut u8 {
    let mut owner = std::mem::ManuallyDrop::new(Arc::from_raw(index));
    Arc::get_mut(&mut owner)
        .map(|index| index.slots.as_mut_ptr() as *mut u8)
        .unwrap_or(std::ptr::null_mut())
}
/// # Safety
/// index 必须指向仍存活的 Index。
#[no_mangle]
pub unsafe extern "C" fn neko_index_capacity(index: *const Index) -> u64 {
    let index = &*index;
    index.slots.len() as u64
}
/// # Safety
/// index 必须已封装且存活。
#[no_mangle]
pub unsafe extern "C" fn neko_index_size(index: *const Index) -> u64 {
    (*index).entries as u64
}
/// # Safety
/// index 必须已封装且存活。
#[no_mangle]
pub unsafe extern "C" fn neko_index_count(index: *const Index) -> u64 {
    (*index).total_postings
}
/// # Safety
/// index 必须指向仍存活的 Index。
#[no_mangle]
pub unsafe extern "C" fn neko_index_bytes(index: *const Index) -> u64 {
    (*index).bytes() as u64
}
/// # Safety
/// index 必须为空或由 new 返回且尚未释放的指针，不得与使用同一指针的调用并发。
#[no_mangle]
pub unsafe extern "C" fn neko_index_drop(index: *const Index) {
    if !index.is_null() {
        drop(Arc::from_raw(index));
    }
}

/// # Safety
/// index 必须为唯一拥有且尚未发布的索引；桥接层须写好不重复、可寻址的目录与 posting。
#[no_mangle]
pub unsafe extern "C" fn neko_index_seal(index: *const Index, expected: u64) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut owner = std::mem::ManuallyDrop::new(Arc::from_raw(index));
        let Some(index) = Arc::get_mut(&mut owner) else {
            return -1;
        };
        let mut entries = index.base.as_ref().map_or(0, |base| base.entries);
        let mut total = index.base.as_ref().map_or(0, |base| base.total_postings);
        let mut own_entries = 0;
        for slot in &index.slots {
            if slot.length == 0 {
                continue;
            }
            if slot.offset as u64 + slot.length as u64
                > index.postings.len() as u64 / POSTING_BYTES as u64
            {
                return -1;
            }
            own_entries += 1;
            if index.base.as_ref().and_then(|base| base.get(slot.hash)).is_none() {
                entries += 1;
            }
            total += slot.length as u64;
        }
        if own_entries != expected {
            return -1;
        }
        index.entries = entries;
        index.total_postings = total;
        0
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "C" fn neko_index_abi() -> i32 {
    1
}

/// # Safety
/// index 必须已封装且存活；query 包含 points * 2 个 u64，时间必须为非负 i32；
/// output 指向可写 Match。调用期间所有输入保持只读且存活。
#[no_mangle]
pub unsafe extern "C" fn neko_index_find(
    index: *const Index,
    query: *const u64,
    points: u64,
    samples: i64,
    music_count: i32,
    minimum: i32,
    confidence: f64,
    output: *mut Match,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        if index.is_null()
            || output.is_null()
            || points > (isize::MAX as u64 / 16)
            || (query.is_null() && points != 0)
        {
            return -1;
        }
        let query = if points == 0 {
            &[]
        } else {
            std::slice::from_raw_parts(query, points as usize * 2)
        };
        match find(&*index, query, samples, music_count, minimum, confidence) {
            Some(found) => {
                *output = found;
                1
            }
            None => 0,
        }
    }))
    .unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn indexes_full_hashes_and_layers_with_shared_base() {
        let mut base = Index::new(3, 3, None).unwrap();
        base.set_posting(0, 11);
        base.set_posting(1, 22);
        base.set_posting(2, 33);
        assert!(base.insert(0, 0, 1));
        assert!(base.insert(u64::MAX, 1, 1));
        assert!(base.insert(1 << 56, 2, 1));
        assert_eq!(base.unpacked(0), Some(vec![11]));
        let base = Arc::new(base);
        let mut next = Index::new(2, 3, Some(base.clone())).unwrap();
        next.set_posting(0, 44);
        next.set_posting(1, 55);
        next.set_posting(2, 66);
        assert!(next.insert(0, 0, 2));
        assert!(next.insert(2 << 56, 2, 1));
        assert_eq!(next.entries, 4);
        assert_eq!(next.total_postings, 6);
        assert_eq!(next.unpacked(0), Some(vec![44, 55]));
        assert_eq!(next.unpacked(u64::MAX), Some(vec![22]));
        assert_eq!(base.unpacked(0), Some(vec![11]));
        assert!(!next.insert(0, 0, 1));
        assert!(!next.insert(9, 9, 1));
    }

    #[test]
    fn finds_duplicate_unordered_full_width_query() {
        let mut index = Index::new(12, 12, None).unwrap();
        let mut query = Vec::new();
        for i in 0..6 {
            for high in [0, 1 << 40] {
                let hash = high + 10_000 + i * 100;
                let time = i * 60;
                let offset = query.len() / 4;
                index.set_posting(offset, (7 << 32) | (time + 500));
                assert!(index.insert(hash, offset, 1));
                query.extend([hash, time, hash, time]);
            }
        }
        let points: Vec<_> = query
            .chunks_exact(2)
            .rev()
            .flat_map(|point| [point[0], point[1]])
            .collect();
        assert_eq!(
            find(&index, &points, 128_000, 1, 3, 0.05),
            Some(Match {
                music_id: 7,
                aligned: 12,
                confidence: 1.0,
                offset: 500,
                runner_up: 0,
            })
        );
        assert_eq!(find(&index, &[987654321, 0], 128_000, 1, 3, 0.05), None);
        let mut ordered: Vec<_> = query
            .chunks_exact(2)
            .map(|point| [point[0], point[1]])
            .collect();
        ordered.sort_by_key(|point| (point[1] as i32, point[0] as i64));
        let ordered: Vec<_> = ordered.into_iter().flatten().collect();
        assert_eq!(
            find(&index, &ordered, 128_000, 1, 3, 0.05),
            find(&index, &points, 128_000, 1, 3, 0.05)
        );
    }

    #[test]
    fn top_two_preserves_stable_ties_and_runner_for_every_input_order() {
        let mut random = 7_u64;
        for _ in 0..2000 {
            let mut candidates = Vec::new();
            for music_id in -20..20 {
                random = random.wrapping_mul(6364136223846793005).wrapping_add(1);
                candidates.push(Match {
                    music_id,
                    aligned: 3 + (random % 32) as i32,
                    confidence: 0.5,
                    offset: music_id.abs(),
                    runner_up: 0,
                });
            }
            let mut expected = candidates.clone();
            expected.sort_by_key(|candidate| {
                (std::cmp::Reverse(candidate.aligned), candidate.music_id)
            });
            let mut best = None;
            let mut runner = 0;
            for candidate in candidates.iter().rev() {
                retain_best(&mut best, &mut runner, *candidate);
            }
            assert_eq!(best, Some(expected[0]));
            assert_eq!(runner, expected[1].aligned);
        }
    }
}
