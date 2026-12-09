// SPDX-License-Identifier: AGPL-3.0-or-later
// 匹配语义源自项目的 Panako 派生实现，保留原阈值、稳定排序及时间对齐表达式。
use std::collections::{HashMap, HashSet};
use std::ffi::{c_void, OsStr};
use std::fs::{File, OpenOptions};
use std::hash::{BuildHasherDefault, Hasher};
use std::mem::size_of;
use std::os::fd::AsRawFd;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::FileExt;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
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

#[derive(Default)]
pub struct Index {
    slots: Box<[Slot]>,
    postings: Box<[u64]>,
    entries: usize,
    total_postings: u64,
    base: Option<Arc<Index>>,
    /// 非空时本层数据来自只读文件映射，`slots` / `postings` 为空。
    mapped: Option<Mapped>,
}

/// 扁平索引段的文件布局（全部小端，段起点按 [`FLAT_ALIGNMENT`] 对齐）：
/// 32 字节段头（魔数、hash 数 H、posting 数 P、保留）、H 个升序 u64 hash、
/// H+1 个 u32 posting 起始下标（补齐到 8 字节）、P 个 u64 posting。
/// 每个 hash 固定占 12 字节，没有哈希表的空槽。
const FLAT_MAGIC: u64 = u64::from_le_bytes(*b"NFXFLAT1");
const FLAT_HEADER: usize = 32;
/// 兼容 4K~64K 页大小的内核，映射偏移必须是页大小的整数倍。
const FLAT_ALIGNMENT: u64 = 65_536;
/// 每 512 个 hash（正好一个 4K 页）取一个样本常驻内存：
/// 一次查找只触碰 hash 区的一个页，其余页可以随时被内核回收。
const SAMPLE_STEP: usize = 512;
/// 导出哈希表层时每次排序的条目数上限（约 16 MiB 下标）。
const SORT_PARTITION: usize = if cfg!(test) { 64 } else { 1 << 22 };

extern "C" {
    fn mmap(
        addr: *mut c_void,
        length: usize,
        prot: i32,
        flags: i32,
        fd: i32,
        offset: i64,
    ) -> *mut c_void;
    fn munmap(addr: *mut c_void, length: usize) -> i32;
}
const PROT_READ: i32 = 1;
const MAP_SHARED: i32 = 1;

fn flat_offsets_bytes(hashes: usize) -> Option<usize> {
    hashes.checked_add(1)?.checked_mul(4)?.checked_add(7).map(|bytes| bytes & !7)
}

fn flat_section_bytes(hashes: usize, postings: usize) -> Option<usize> {
    FLAT_HEADER
        .checked_add(hashes.checked_mul(8)?)?
        .checked_add(flat_offsets_bytes(hashes)?)?
        .checked_add(postings.checked_mul(8)?)
}

/// 只读映射的扁平索引层。映射区是文件页缓存，不占匿名内存，内存紧张时可被回收。
struct Mapped {
    address: *mut c_void,
    length: usize,
    hashes: *const u64,
    offsets: *const u32,
    postings: *const u64,
    count: usize,
    total: usize,
    sample: Box<[u64]>,
}

// 映射区只读且在 Drop 前始终有效；原始指针只指向该映射区。
unsafe impl Send for Mapped {}
unsafe impl Sync for Mapped {}

impl Drop for Mapped {
    fn drop(&mut self) {
        // SAFETY: address/length 来自成功的 mmap，且只在此处解除一次。
        unsafe {
            munmap(self.address, self.length);
        }
    }
}

impl Mapped {
    /// 文件由本服务原子替换（写临时文件后 rename），不会被原地截断，映射期间内容不变。
    fn open(file: &File, offset: u64, length: u64) -> Option<Self> {
        if !cfg!(target_endian = "little") || offset % FLAT_ALIGNMENT != 0 {
            return None;
        }
        let length = usize::try_from(length).ok()?;
        if length < FLAT_HEADER + 8 || offset.checked_add(length as u64)? > file.metadata().ok()?.len() {
            return None;
        }
        // SAFETY: 参数合法；失败时返回 MAP_FAILED，下面检查。
        let address = unsafe {
            mmap(
                std::ptr::null_mut(),
                length,
                PROT_READ,
                MAP_SHARED,
                file.as_raw_fd(),
                i64::try_from(offset).ok()?,
            )
        };
        if address as isize == -1 {
            return None;
        }
        // 先建立所有权，后续任何校验失败都会经 Drop 解除映射。
        let mut mapped = Self {
            address,
            length,
            hashes: std::ptr::null(),
            offsets: std::ptr::null(),
            postings: std::ptr::null(),
            count: 0,
            total: 0,
            sample: Box::default(),
        };
        // SAFETY: 映射区至少 FLAT_HEADER 字节，页对齐满足 u64 对齐。
        let header = unsafe { std::slice::from_raw_parts(address as *const u64, 4) };
        if header[0] != FLAT_MAGIC {
            return None;
        }
        let count = usize::try_from(header[1]).ok()?;
        let total = usize::try_from(header[2]).ok()?;
        if total > u32::MAX as usize || flat_section_bytes(count, total)? != length {
            return None;
        }
        let bytes = address as *const u8;
        // SAFETY: 上面已确认三个区域都完整落在映射区内，偏移均为 8 的倍数。
        unsafe {
            mapped.hashes = bytes.add(FLAT_HEADER) as *const u64;
            mapped.offsets = bytes.add(FLAT_HEADER + count * 8) as *const u32;
            mapped.postings =
                bytes.add(FLAT_HEADER + count * 8 + flat_offsets_bytes(count)?) as *const u64;
        }
        mapped.count = count;
        mapped.total = total;
        let offsets = mapped.offsets();
        if offsets[0] != 0 || offsets[count] as usize != total {
            return None;
        }
        let hashes = mapped.hashes();
        let mut sample = Vec::new();
        sample.try_reserve_exact(count.div_ceil(SAMPLE_STEP)).ok()?;
        sample.extend(hashes.iter().step_by(SAMPLE_STEP).copied());
        if sample.windows(2).any(|pair| pair[0] >= pair[1]) {
            return None;
        }
        mapped.sample = sample.into_boxed_slice();
        mapped.prefetch_directory();
        Some(mapped)
    }

    /// 把目录区（hash 与偏移，每个 hash 12 字节）读进页缓存。
    ///
    /// 一次查表要读 hash 页、偏移页和 posting 页。索引放在机械盘上时每次缺页都是一次寻道；
    /// 目录区在内存里时，每次查表最多只剩 posting 一次缺页。hash 区在建立样本时已经逐页读过，
    /// 这里补上偏移区。顺序读取，约 4 字节/hash。madvise(WILLNEED) 的预读量被内核限制在
    /// 一个预读窗口内，对这么大的区间不起作用，所以直接逐页触碰。
    /// posting 区保持按需读入并保留内核默认预读，让缓存随查询自然变热。
    fn prefetch_directory(&self) {
        const PAGE_ENTRIES: usize = 4096 / size_of::<u32>();
        let touched = self
            .offsets()
            .iter()
            .step_by(PAGE_ENTRIES)
            .fold(0_u32, |sum, &offset| sum.wrapping_add(offset));
        std::hint::black_box(touched);
    }

    fn hashes(&self) -> &[u64] {
        // SAFETY: open 已校验区域范围；映射在 self 存活期间有效。
        unsafe { std::slice::from_raw_parts(self.hashes, self.count) }
    }

    fn offsets(&self) -> &[u32] {
        // SAFETY: 同上，区域含 count + 1 个 u32。
        unsafe { std::slice::from_raw_parts(self.offsets, self.count + 1) }
    }

    /// 第 `at` 个 hash 的 posting；目录异常（文件损坏）时按空处理，绝不越界。
    fn postings_at(&self, at: usize) -> &[u64] {
        let offsets = self.offsets();
        let start = offsets[at] as usize;
        let end = offsets[at + 1] as usize;
        if start >= end || end > self.total {
            return &[];
        }
        // SAFETY: start..end 已确认在 posting 区内。
        unsafe { std::slice::from_raw_parts(self.postings.add(start), end - start) }
    }

    fn own(&self, hash: u64) -> Option<&[u64]> {
        let block = self.sample.partition_point(|&first| first <= hash).checked_sub(1)?;
        let start = block * SAMPLE_STEP;
        let end = (start + SAMPLE_STEP).min(self.count);
        let at = start + self.hashes()[start..end].binary_search(&hash).ok()?;
        let postings = self.postings_at(at);
        (!postings.is_empty()).then_some(postings)
    }

    fn bytes(&self) -> usize {
        self.length + self.sample.len() * 8
    }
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
        values.try_reserve_exact(postings).ok()?;
        values.resize(postings, 0);
        Some(Self {
            slots: slots.into_boxed_slice(),
            postings: values.into_boxed_slice(),
            entries: base.as_ref().map_or(0, |index| index.entries),
            total_postings: base.as_ref().map_or(0, |index| index.total_postings),
            base,
            mapped: None,
        })
    }

    fn open(path: &Path, offset: u64, length: u64) -> Option<Self> {
        let mapped = Mapped::open(&File::open(path).ok()?, offset, length)?;
        Some(Self {
            entries: mapped.count,
            total_postings: mapped.total as u64,
            mapped: Some(mapped),
            ..Self::default()
        })
    }

    fn own(&self, hash: u64) -> Option<&[u64]> {
        if let Some(mapped) = &self.mapped {
            return mapped.own(hash);
        }
        if self.slots.is_empty() {
            return None;
        }
        let mask = self.slots.len() - 1;
        let mut at = bucket(hash) & mask;
        loop {
            let slot = &self.slots[at];
            if slot.length == 0 {
                return None;
            }
            if slot.hash == hash {
                return Some(
                    &self.postings
                        [slot.offset as usize..slot.offset as usize + slot.length as usize],
                );
            }
            at = (at + 1) & mask;
        }
    }

    fn get(&self, hash: u64) -> Option<&[u64]> {
        self.own(hash)
            .or_else(|| self.base.as_ref().and_then(|base| base.get(hash)))
    }

    fn visit_postings<F: FnMut(&[u64])>(&self, hash: u64, visit: &mut F) {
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
                .is_none_or(|end| end > self.postings.len())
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

    fn bytes(&self) -> usize {
        size_of::<Self>()
            + 2 * size_of::<usize>()
            + self.slots.len() * size_of::<Slot>()
            + self.postings.len() * 8
            + self.mapped.as_ref().map_or(0, Mapped::bytes)
            + self.base.as_ref().map_or(0, |base| base.bytes())
    }

    /// 自底向上的各层（最旧的在前），与 `visit_postings` 的访问顺序一致。
    fn layers(&self) -> Vec<&Index> {
        let mut layers = vec![self];
        let mut current = self;
        while let Some(base) = &current.base {
            layers.push(base);
            current = base;
        }
        layers.reverse();
        layers
    }

    /// 本层按 hash 升序的目录游标。
    fn cursor(&self) -> LayerCursor<'_> {
        let mut cursor = LayerCursor {
            index: self,
            bounds: Vec::new(),
            part: 0,
            sorted: Vec::new(),
            at: 0,
        };
        if self.mapped.is_none() {
            cursor.bounds = self.partition_bounds();
            cursor.fill();
        }
        cursor
    }

    /// 把哈希表层的 hash 值域切成若干段，每段大约 [`SORT_PARTITION`] 个条目。
    /// 导出时逐段收集并排序，额外内存与层的大小无关：一次性转换旧格式的
    /// 上亿条目基础层时，不会在几 GiB 的表之外再申请一份同规模的排序缓冲。
    fn partition_bounds(&self) -> Vec<u64> {
        let occupied = self.slots.iter().filter(|slot| slot.length != 0).count();
        let parts = occupied.div_ceil(SORT_PARTITION);
        let mut bounds = Vec::new();
        if parts > 1 {
            // 槽位顺序由混合散列决定，等间隔抽样即是对 hash 值分布的均匀抽样。
            let stride = (occupied / (parts * 256)).max(1);
            let mut sample: Vec<u64> = self
                .slots
                .iter()
                .filter(|slot| slot.length != 0)
                .step_by(stride)
                .map(|slot| slot.hash)
                .collect();
            sample.sort_unstable();
            bounds.extend((1..parts).map(|part| sample[part * sample.len() / parts - 1]));
            bounds.dedup();
        }
        bounds.push(u64::MAX);
        bounds
    }

    /// 按 hash 升序归并所有层；同一 hash 的各层 posting 按层序（旧到新）交给 `visit`。
    fn merge<F: FnMut(u64, &[&[u64]]) -> Option<()>>(&self, mut visit: F) -> Option<()> {
        let mut cursors: Vec<_> = self.layers().into_iter().map(Index::cursor).collect();
        let mut parts: Vec<&[u64]> = Vec::with_capacity(cursors.len());
        loop {
            let Some(hash) = cursors.iter().filter_map(LayerCursor::hash).min() else {
                return Some(());
            };
            parts.clear();
            for cursor in &mut cursors {
                if cursor.hash() == Some(hash) {
                    parts.push(cursor.postings());
                    cursor.advance();
                }
            }
            visit(hash, &parts)?;
        }
    }

    /// 把所有层合并成一个扁平段追加到 `path` 末尾（对齐后），返回
    /// `[段偏移, 段长度, hash 数, posting 数]`。`live` 为曲目 ID 位图，
    /// 不在其中的 posting 被丢弃，posting 全部失效的 hash 整条丢弃。
    /// 额外内存只与增量层大小有关，与基础层无关。
    fn export(&self, path: &Path, live: Option<&[u64]>) -> Option<[u64; 4]> {
        let keep = |posting: u64| match live {
            None => true,
            Some(words) => {
                let music = (posting >> 32) as u32 as usize;
                (posting >> 63) == 0
                    && words.get(music / 64).is_some_and(|word| word >> (music % 64) & 1 == 1)
            }
        };
        let mut hashes = 0_usize;
        let mut total = 0_usize;
        self.merge(|_, parts| {
            let kept = parts.iter().flat_map(|part| part.iter()).filter(|&&p| keep(p)).count();
            if kept != 0 {
                hashes += 1;
                total = total.checked_add(kept)?;
            }
            Some(())
        })?;
        if total > u32::MAX as usize {
            return None;
        }
        let length = flat_section_bytes(hashes, total)? as u64;
        let file = OpenOptions::new().write(true).open(path).ok()?;
        let offset = file.metadata().ok()?.len().checked_next_multiple_of(FLAT_ALIGNMENT)?;
        file.set_len(offset.checked_add(length)?).ok()?;
        let mut header = [0_u8; FLAT_HEADER];
        header[..8].copy_from_slice(&FLAT_MAGIC.to_le_bytes());
        header[8..16].copy_from_slice(&(hashes as u64).to_le_bytes());
        header[16..24].copy_from_slice(&(total as u64).to_le_bytes());
        file.write_all_at(&header, offset).ok()?;
        let hashes_at = offset + FLAT_HEADER as u64;
        let offsets_at = hashes_at + hashes as u64 * 8;
        let postings_at = offsets_at + flat_offsets_bytes(hashes)? as u64;
        let mut hash_region = RegionWriter::new(&file, hashes_at);
        let mut offset_region = RegionWriter::new(&file, offsets_at);
        let mut posting_region = RegionWriter::new(&file, postings_at);
        let mut written = 0_u32;
        self.merge(|hash, parts| {
            let before = written;
            for &posting in parts.iter().flat_map(|part| part.iter()) {
                if keep(posting) {
                    posting_region.write(&posting.to_le_bytes())?;
                    written += 1;
                }
            }
            if written != before {
                hash_region.write(&hash.to_le_bytes())?;
                offset_region.write(&before.to_le_bytes())?;
            }
            Some(())
        })?;
        offset_region.write(&written.to_le_bytes())?;
        hash_region.finish()?;
        offset_region.finish()?;
        posting_region.finish()?;
        if written as usize != total {
            return None;
        }
        file.sync_data().ok()?;
        Some([offset, length, hashes as u64, total as u64])
    }
}

struct LayerCursor<'a> {
    index: &'a Index,
    /// 哈希表层：各段的 hash 上界（含），最后一段为 u64::MAX；映射层为空。
    bounds: Vec<u64>,
    part: usize,
    /// 哈希表层：当前段内按 hash 排序的槽位下标。
    sorted: Vec<u32>,
    at: usize,
}

impl<'a> LayerCursor<'a> {
    /// 收集并排序当前段；段为空则继续下一段，直到有条目或全部段耗尽。
    fn fill(&mut self) {
        let slots = &self.index.slots;
        while self.part < self.bounds.len() {
            let above = self.part.checked_sub(1).map(|previous| self.bounds[previous]);
            let upto = self.bounds[self.part];
            self.sorted.clear();
            self.at = 0;
            self.sorted.extend(
                slots
                    .iter()
                    .enumerate()
                    .filter(|(_, slot)| {
                        slot.length != 0
                            && slot.hash <= upto
                            && above.is_none_or(|above| slot.hash > above)
                    })
                    .map(|(at, _)| at as u32),
            );
            if !self.sorted.is_empty() {
                self.sorted.sort_unstable_by_key(|&at| slots[at as usize].hash);
                return;
            }
            self.part += 1;
        }
    }

    fn slot(&self) -> Option<&'a Slot> {
        self.sorted.get(self.at).map(|&at| &self.index.slots[at as usize])
    }

    fn hash(&self) -> Option<u64> {
        match &self.index.mapped {
            Some(mapped) => mapped.hashes().get(self.at).copied(),
            None => self.slot().map(|slot| slot.hash),
        }
    }

    /// 仅在 `hash()` 返回 Some 之后调用。
    fn postings(&self) -> &'a [u64] {
        match &self.index.mapped {
            Some(mapped) => mapped.postings_at(self.at),
            None => self.slot().map_or(&[], |slot| {
                &self.index.postings
                    [slot.offset as usize..slot.offset as usize + slot.length as usize]
            }),
        }
    }

    fn advance(&mut self) {
        self.at += 1;
        if self.index.mapped.is_none() && self.at >= self.sorted.len() {
            self.part += 1;
            self.fill();
        }
    }
}

/// 向文件固定区域顺序写入的缓冲；三个区域交替写入时避免逐条系统调用。
struct RegionWriter<'a> {
    file: &'a File,
    position: u64,
    buffer: Vec<u8>,
}

impl<'a> RegionWriter<'a> {
    fn new(file: &'a File, position: u64) -> Self {
        Self { file, position, buffer: Vec::with_capacity(1 << 20) }
    }

    fn write(&mut self, bytes: &[u8]) -> Option<()> {
        if self.buffer.len() + bytes.len() > self.buffer.capacity() {
            self.finish()?;
        }
        self.buffer.extend_from_slice(bytes);
        Some(())
    }

    fn finish(&mut self) -> Option<()> {
        self.file.write_all_at(&self.buffer, self.position).ok()?;
        self.position += self.buffer.len() as u64;
        self.buffer.clear();
        Some(())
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
                    if postings.is_empty() || postings.len() > maximum {
                        return;
                    }
                    any = true;
                    for &posting in postings {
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
    // 调用方传 minimum<=1 且 confidence<=0 时进入无门槛兜底模式：
    // 即使只有一个对齐点、时间跨度不足或前两名接近，也返回当前最接近候选。
    let relaxed = minimum <= 1 && minimum_confidence <= 0.0;
    let minimum = if relaxed {
        1
    } else if short {
        3
    } else {
        3.max(minimum)
    };
    let confidence_threshold = if relaxed {
        0.0
    } else if short {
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
        let time_span = last.wrapping_sub(first).wrapping_mul(HOP_SIZE as i32) as f64 / SAMPLE_RATE;
        if aligned < minimum || (!relaxed && time_span < 1.0) {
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
    if !relaxed
        && runner != 0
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
pub unsafe extern "C" fn neko_index_values(index: *const Index) -> *mut u64 {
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
) -> *const u64 {
    match (*index).get(hash) {
        Some(values) => {
            *output = values.len() as u64;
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
            if slot.offset as u64 + slot.length as u64 > index.postings.len() as u64 {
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
    2
}

unsafe fn path_from_raw<'a>(path: *const u8, length: u64) -> Option<&'a Path> {
    if path.is_null() || length == 0 || length > 16_384 {
        return None;
    }
    Some(Path::new(OsStr::from_bytes(std::slice::from_raw_parts(path, length as usize))))
}

/// 只读映射 `path` 中 `[offset, offset + length)` 的扁平索引段，失败返回空指针。
/// # Safety
/// path 指向 path_length 字节的文件路径；返回指针须且仅须经 drop 释放一次。
/// 映射期间文件不得被原地改写或截断（本服务只做原子替换）。
#[no_mangle]
pub unsafe extern "C" fn neko_index_open(
    path: *const u8,
    path_length: u64,
    offset: u64,
    length: u64,
) -> *const Index {
    catch_unwind(AssertUnwindSafe(|| {
        Index::open(path_from_raw(path, path_length)?, offset, length)
            .map(|index| Arc::into_raw(Arc::new(index)))
    }))
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null())
}

/// 把索引的所有层合并写成扁平段，追加到文件末尾；成功返回 0 并写出
/// `[段偏移, 段长度, hash 数, posting 数]`。
/// # Safety
/// index 必须已封装且存活；live 为空或指向 live_words 个 u64 的曲目 ID 位图；
/// output 指向 4 个可写 u64。
#[no_mangle]
pub unsafe extern "C" fn neko_index_export(
    index: *const Index,
    path: *const u8,
    path_length: u64,
    live: *const u64,
    live_words: u64,
    output: *mut u64,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        if index.is_null() || output.is_null() || live_words > (isize::MAX as u64 / 8) {
            return -1;
        }
        let live = (!live.is_null()).then(|| std::slice::from_raw_parts(live, live_words as usize));
        let Some(path) = path_from_raw(path, path_length) else {
            return -1;
        };
        match (*index).export(path, live) {
            Some(written) => {
                std::slice::from_raw_parts_mut(output, 4).copy_from_slice(&written);
                0
            }
            None => -1,
        }
    }))
    .unwrap_or(-1)
}

/// 只取本层（不含基础层）的 posting。
/// # Safety
/// index 必须已封装且存活，output 指向可写的 u64；返回切片不得超出 index 的生命周期。
#[no_mangle]
pub unsafe extern "C" fn neko_index_own(
    index: *const Index,
    hash: u64,
    output: *mut u64,
) -> *const u64 {
    match (*index).own(hash) {
        Some(values) => {
            *output = values.len() as u64;
            values.as_ptr()
        }
        None => {
            *output = 0;
            std::ptr::null()
        }
    }
}

/// 把所有层去重后的 hash 按升序写入 output（最多 capacity 个），返回 hash 总数；失败返回 u64::MAX。
/// 仅供测试与离线核对遍历索引。
/// # Safety
/// index 必须已封装且存活；output 为空或指向 capacity 个可写 u64。
#[no_mangle]
pub unsafe extern "C" fn neko_index_keys(
    index: *const Index,
    output: *mut u64,
    capacity: u64,
) -> u64 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut count = 0_u64;
        (*index)
            .merge(|hash, _| {
                if !output.is_null() && count < capacity {
                    *output.add(count as usize) = hash;
                }
                count += 1;
                Some(())
            })
            .map_or(u64::MAX, |_| count)
    }))
    .unwrap_or(u64::MAX)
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
        base.postings.copy_from_slice(&[11, 22, 33]);
        assert!(base.insert(0, 0, 1));
        assert!(base.insert(u64::MAX, 1, 1));
        assert!(base.insert(1 << 56, 2, 1));
        assert_eq!(base.get(0), Some(&[11][..]));
        let base = Arc::new(base);
        let mut next = Index::new(2, 3, Some(base.clone())).unwrap();
        next.postings.copy_from_slice(&[44, 55, 66]);
        assert!(next.insert(0, 0, 2));
        assert!(next.insert(2 << 56, 2, 1));
        assert_eq!(next.entries, 4);
        assert_eq!(next.total_postings, 6);
        assert_eq!(next.get(0), Some(&[44, 55][..]));
        assert_eq!(next.get(u64::MAX), Some(&[22][..]));
        assert_eq!(base.get(0), Some(&[11][..]));
        assert!(!next.insert(0, 0, 1));
        assert!(!next.insert(9, 9, 1));
    }

    fn table(entries: &[(u64, &[u64])], base: Option<Arc<Index>>) -> Index {
        let total = entries.iter().map(|(_, postings)| postings.len()).sum();
        let mut index = Index::new(entries.len(), total, base).unwrap();
        let mut offset = 0;
        for (hash, postings) in entries {
            index.postings[offset..offset + postings.len()].copy_from_slice(postings);
            assert!(index.insert(*hash, offset, postings.len()));
            offset += postings.len();
        }
        index
    }

    fn posting(music: u64, frame: u64) -> u64 {
        (music << 32) | frame
    }

    fn scratch(name: &str) -> std::path::PathBuf {
        let path = std::env::temp_dir().join(format!("neko-flat-{}-{name}", std::process::id()));
        // 模拟 Java 先写入的头部：段必须对齐追加在其后。
        std::fs::write(&path, [7_u8; 100]).unwrap();
        path
    }

    #[test]
    fn exports_layers_as_one_sorted_mapped_layer() {
        let base = Arc::new(table(
            &[
                (500, &[posting(1, 10), posting(2, 20)]),
                (u64::MAX, &[posting(2, 30)]),
                (0, &[posting(1, 40)]),
                (1 << 56, &[posting(2, 50)]),
            ],
            None,
        ));
        let next = table(
            &[(500, &[posting(3, 60)]), (7, &[posting(3, 70)]), (9, &[posting(2, 80)])],
            Some(base),
        );
        let path = scratch("layers");
        // 曲目 2 已删除：只保留 1 和 3。
        let live = [0b1010_u64];
        let [offset, length, hashes, total] = next.export(&path, Some(&live)).unwrap();
        assert_eq!(offset, FLAT_ALIGNMENT);
        assert_eq!((hashes, total), (3, 4));
        assert_eq!(std::fs::metadata(&path).unwrap().len(), offset + length);

        let flat = Index::open(&path, offset, length).unwrap();
        assert_eq!((flat.entries, flat.total_postings), (3, 4));
        assert_eq!(flat.get(0), Some(&[posting(1, 40)][..]));
        assert_eq!(flat.get(7), Some(&[posting(3, 70)][..]));
        assert_eq!(flat.get(500), Some(&[posting(1, 10), posting(3, 60)][..]));
        for missing in [9, 1 << 56, u64::MAX, 1, 499, 501] {
            assert_eq!(flat.get(missing), None);
        }

        // 映射层可以继续作为增量层的基础，并再次导出。
        let flat = Arc::new(flat);
        let third = table(&[(500, &[posting(4, 90)]), (u64::MAX, &[posting(4, 95)])], Some(flat));
        assert_eq!((third.entries, third.total_postings), (4, 6));
        let mut seen = Vec::new();
        third.visit_postings(500, &mut |postings| seen.extend_from_slice(postings));
        assert_eq!(seen, [posting(1, 10), posting(3, 60), posting(4, 90)]);
        let again = scratch("again");
        let [offset, length, hashes, total] = third.export(&again, None).unwrap();
        assert_eq!((hashes, total), (4, 6));
        let reopened = Index::open(&again, offset, length).unwrap();
        assert_eq!(
            reopened.get(500),
            Some(&[posting(1, 10), posting(3, 60), posting(4, 90)][..])
        );
        assert_eq!(reopened.get(u64::MAX), Some(&[posting(4, 95)][..]));
        std::fs::remove_file(path).unwrap();
        std::fs::remove_file(again).unwrap();
    }

    #[test]
    fn mapped_lookup_crosses_sample_blocks_and_rejects_damaged_sections() {
        let entries: Vec<(u64, Vec<u64>)> = (0..3_000_u64)
            .map(|i| (i * 3 + 1, vec![posting(1, i), posting(1, i + 1)]))
            .collect();
        let borrowed: Vec<(u64, &[u64])> =
            entries.iter().map(|(hash, postings)| (*hash, &postings[..])).collect();
        let index = table(&borrowed, None);
        let path = scratch("blocks");
        let [offset, length, hashes, total] = index.export(&path, None).unwrap();
        assert_eq!((hashes, total), (3_000, 6_000));
        let flat = Index::open(&path, offset, length).unwrap();
        for (hash, postings) in &entries {
            assert_eq!(flat.get(*hash), Some(&postings[..]));
            assert_eq!(flat.get(hash + 1), None);
        }
        assert_eq!(flat.get(0), None);
        assert_eq!(flat.get(u64::MAX), None);
        drop(flat);

        assert!(Index::open(&path, offset, length - 8).is_none());
        assert!(Index::open(&path, offset + 1, length - 1).is_none());
        assert!(Index::open(&path, 0, length).is_none());
        let mut bytes = std::fs::read(&path).unwrap();
        bytes[offset as usize] ^= 1;
        std::fs::write(&path, &bytes).unwrap();
        assert!(Index::open(&path, offset, length).is_none());
        std::fs::remove_file(path).unwrap();

        let empty = scratch("empty");
        let [offset, length, hashes, total] = Index::new(0, 0, None).unwrap().export(&empty, None).unwrap();
        assert_eq!((hashes, total), (0, 0));
        let flat = Index::open(&empty, offset, length).unwrap();
        assert_eq!(flat.get(1), None);
        std::fs::remove_file(empty).unwrap();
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
                index.postings[offset] = (7 << 32) | (time + 500);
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
    fn zero_threshold_mode_returns_best_single_posting_candidate() {
        let index = table(&[(555, &[posting(7, 900)])], None);
        assert_eq!(
            find(&index, &[555, 0], 8 * 16_000, 1, 1, 0.0),
            Some(Match {
                music_id: 7,
                aligned: 1,
                confidence: 1.0,
                offset: 900,
                runner_up: 0,
            })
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
