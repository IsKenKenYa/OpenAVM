use std::cell::UnsafeCell;
use std::marker::PhantomData;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use thiserror::Error;

/// 64 字节缓存行隔离的原子游标，防止生产者与消费者在不同核心上触发伪共享（False Sharing）
#[repr(C, align(64))]
struct CachePaddedAtomicU64 {
    value: AtomicU64,
}

impl CachePaddedAtomicU64 {
    const fn new(val: u64) -> Self {
        Self {
            value: AtomicU64::new(val),
        }
    }
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum RingError {
    #[error("环形缓冲容量必须为非零的 2 的幂，收到 {0}")]
    CapacityNotPowerOfTwo(usize),
}

struct RingInner {
    write_pos: CachePaddedAtomicU64,
    read_pos: CachePaddedAtomicU64,
    overrun_events: CachePaddedAtomicU64,
    underrun_events: CachePaddedAtomicU64,
    mask: usize,
    capacity: usize,
    storage: Box<[UnsafeCell<u8>]>,
}

// 安全性前提：RingInner 仅被唯一的 SpscProducer 与唯一的 SpscConsumer 持有；
// 二者均为 !Clone 且 !Sync，编译期确保任意时刻最多只有 1 个写者与 1 个读者。
unsafe impl Send for RingInner {}
unsafe impl Sync for RingInner {}

/// 面向跨线程 / 共享内存 `memfd` 的 64 字节隔离无锁 SPSC 字节环构造入口。
pub struct SpscRing;

impl SpscRing {
    /// 创建一对独占、不可克隆、非 `Sync` 的生产者与消费者端点，
    /// 在安全 Rust 类型系统层面杜绝双写者并发修改 `UnsafeCell` 的未定义行为。
    pub fn split(capacity: usize) -> Result<(SpscProducer, SpscConsumer), RingError> {
        if capacity == 0 || !capacity.is_power_of_two() {
            return Err(RingError::CapacityNotPowerOfTwo(capacity));
        }
        let storage = (0..capacity)
            .map(|_| UnsafeCell::new(0u8))
            .collect::<Vec<_>>()
            .into_boxed_slice();
        let inner = Arc::new(RingInner {
            write_pos: CachePaddedAtomicU64::new(0),
            read_pos: CachePaddedAtomicU64::new(0),
            overrun_events: CachePaddedAtomicU64::new(0),
            underrun_events: CachePaddedAtomicU64::new(0),
            mask: capacity - 1,
            capacity,
            storage,
        });
        Ok((
            SpscProducer {
                inner: Arc::clone(&inner),
                _not_sync: PhantomData,
            },
            SpscConsumer {
                inner,
                _not_sync: PhantomData,
            },
        ))
    }
}

/// 独占单生产者端点：`Send + !Sync + !Clone`
pub struct SpscProducer {
    inner: Arc<RingInner>,
    // `Cell<()>` 是 Send + !Sync，保证 SpscProducer 无法在多线程间共享 `&SpscProducer`
    _not_sync: PhantomData<std::cell::Cell<()>>,
}

/// 独占单消费者端点：`Send + !Sync + !Clone`
pub struct SpscConsumer {
    inner: Arc<RingInner>,
    _not_sync: PhantomData<std::cell::Cell<()>>,
}

impl SpscProducer {
    pub fn capacity(&self) -> usize {
        self.inner.capacity
    }

    pub fn available_write(&self) -> usize {
        let w = self.inner.write_pos.value.load(Ordering::Relaxed);
        let r = self.inner.read_pos.value.load(Ordering::Acquire);
        self.inner
            .capacity
            .saturating_sub(w.saturating_sub(r) as usize)
    }

    pub fn overrun_count(&self) -> u64 {
        self.inner.overrun_events.value.load(Ordering::Relaxed)
    }

    /// 独占可变借用写入：写入当前可容纳的最大字节数，超出部分不覆盖未读数据并记录 overrun 计数。
    pub fn write(&mut self, src: &[u8]) -> usize {
        if src.is_empty() {
            return 0;
        }
        let w = self.inner.write_pos.value.load(Ordering::Relaxed);
        let r = self.inner.read_pos.value.load(Ordering::Acquire);
        let free = self
            .inner
            .capacity
            .saturating_sub(w.saturating_sub(r) as usize);
        if free == 0 {
            self.inner
                .overrun_events
                .value
                .fetch_add(1, Ordering::Relaxed);
            return 0;
        }
        let to_write = src.len().min(free);
        if to_write < src.len() {
            self.inner
                .overrun_events
                .value
                .fetch_add(1, Ordering::Relaxed);
        }
        let start = (w as usize) & self.inner.mask;
        let first_len = to_write.min(self.inner.capacity - start);
        let second_len = to_write - first_len;

        // 安全性：类型系统保证仅有本独占 `&mut SpscProducer` 可写入 `[w, w + to_write)`，
        // 且消费者仅在 `[r, w)` 区间读取，两者内存区间严格不相交。
        unsafe {
            for (i, &byte) in src[..first_len].iter().enumerate() {
                *self.inner.storage[start + i].get() = byte;
            }
            for (i, &byte) in src[first_len..first_len + second_len].iter().enumerate() {
                *self.inner.storage[i].get() = byte;
            }
        }
        self.inner
            .write_pos
            .value
            .store(w + to_write as u64, Ordering::Release);
        to_write
    }
}

impl SpscConsumer {
    pub fn capacity(&self) -> usize {
        self.inner.capacity
    }

    pub fn available_read(&self) -> usize {
        let w = self.inner.write_pos.value.load(Ordering::Acquire);
        let r = self.inner.read_pos.value.load(Ordering::Relaxed);
        w.saturating_sub(r) as usize
    }

    pub fn fill_ratio(&self) -> f64 {
        self.available_read() as f64 / self.inner.capacity as f64
    }

    pub fn underrun_count(&self) -> u64 {
        self.inner.underrun_events.value.load(Ordering::Relaxed)
    }

    /// 独占可变借用读取：读取当前已提交数据，不足请求长度时记录 underrun 计数并返回实际字节数。
    pub fn read(&mut self, dst: &mut [u8]) -> usize {
        if dst.is_empty() {
            return 0;
        }
        let r = self.inner.read_pos.value.load(Ordering::Relaxed);
        let w = self.inner.write_pos.value.load(Ordering::Acquire);
        let avail = w.saturating_sub(r) as usize;
        if avail == 0 {
            self.inner
                .underrun_events
                .value
                .fetch_add(1, Ordering::Relaxed);
            return 0;
        }
        let to_read = dst.len().min(avail);
        if to_read < dst.len() {
            self.inner
                .underrun_events
                .value
                .fetch_add(1, Ordering::Relaxed);
        }
        let start = (r as usize) & self.inner.mask;
        let first_len = to_read.min(self.inner.capacity - start);
        let second_len = to_read - first_len;

        // 安全性：生产者已在 Release 屏障前完成 `[r, w)` 写入，且类型系统保证仅有本独占
        // `&mut SpscConsumer` 读取并推进 `read_pos`。
        unsafe {
            for (i, slot) in dst[..first_len].iter_mut().enumerate() {
                *slot = *self.inner.storage[start + i].get();
            }
            for (i, slot) in dst[first_len..first_len + second_len].iter_mut().enumerate() {
                *slot = *self.inner.storage[i].get();
            }
        }
        self.inner
            .read_pos
            .value
            .store(r + to_read as u64, Ordering::Release);
        to_read
    }
}

/// 面向 Oboe / AAudio 低延迟音频桥接的 PI 控制器分数阶重采样比率调节器。
#[derive(Debug, Clone)]
pub struct PiResamplerController {
    target_fill_ratio: f64,
    kp: f64,
    ki: f64,
    max_skew: f64,
    integral: f64,
}

impl PiResamplerController {
    /// 默认参数（面向 20 ms 音频环，目标水位 0.50，阻尼比 ζ ≈ 0.91 临界阻尼无过冲）：
    /// 最大时钟补偿 ±0.5%（5000 ppm，远低于人耳音高敏感阈值）。
    pub const fn new_audio_default() -> Self {
        Self {
            target_fill_ratio: 0.50,
            kp: 0.020,
            ki: 0.006,
            max_skew: 0.005,
            integral: 0.0,
        }
    }

    pub fn update(&mut self, current_fill_ratio: f64, dt_secs: f64) -> f64 {
        let clamped_fill = current_fill_ratio.clamp(0.0, 1.0);
        let dt = dt_secs.clamp(0.0001, 0.2);
        let error = clamped_fill - self.target_fill_ratio;
        let max_integral = self.max_skew / self.ki.max(1e-9);
        self.integral = (self.integral + error * dt).clamp(-max_integral, max_integral);
        let skew = (self.kp * error + self.ki * self.integral).clamp(-self.max_skew, self.max_skew);
        1.0 + skew
    }

    pub fn reset(&mut self) {
        self.integral = 0.0;
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;
    use std::thread;

    #[test]
    fn cache_line_padding_is_64_bytes() {
        assert_eq!(std::mem::align_of::<CachePaddedAtomicU64>(), 64);
        assert_eq!(std::mem::size_of::<CachePaddedAtomicU64>(), 64);
    }

    #[test]
    fn rejects_non_power_of_two_capacity() {
        assert_eq!(
            SpscRing::split(0).err(),
            Some(RingError::CapacityNotPowerOfTwo(0))
        );
        assert_eq!(
            SpscRing::split(300).err(),
            Some(RingError::CapacityNotPowerOfTwo(300))
        );
    }

    #[test]
    fn wrap_around_and_backpressure_preserve_byte_order() {
        let (mut tx, mut rx) = SpscRing::split(16).unwrap();
        assert_eq!(tx.write(&[1, 2, 3, 4, 5, 6, 7, 8, 9, 10]), 10);
        let mut buf = [0u8; 6];
        assert_eq!(rx.read(&mut buf), 6);
        assert_eq!(buf, [1, 2, 3, 4, 5, 6]);

        let written = tx.write(&[11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24]);
        assert_eq!(written, 12);
        assert_eq!(tx.overrun_count(), 1);

        let mut drained = [0u8; 16];
        assert_eq!(rx.read(&mut drained), 16);
        assert_eq!(
            drained,
            [7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22]
        );
        assert_eq!(rx.read(&mut buf), 0);
        assert_eq!(rx.underrun_count(), 1);
    }

    #[test]
    fn concurrent_spsc_transfers_all_bytes_without_corruption() {
        let (mut tx, mut rx) = SpscRing::split(1024).unwrap();
        let total = 128 * 1024usize;

        let producer = thread::spawn(move || {
            let mut sent = 0usize;
            let mut chunk = [0u8; 97];
            while sent < total {
                let n = chunk.len().min(total - sent);
                for (i, slot) in chunk[..n].iter_mut().enumerate() {
                    *slot = ((sent + i) % 251) as u8;
                }
                let mut offset = 0;
                while offset < n {
                    let w = tx.write(&chunk[offset..n]);
                    if w == 0 {
                        thread::yield_now();
                    } else {
                        offset += w;
                    }
                }
                sent += n;
            }
        });

        let mut received = 0usize;
        let mut out = [0u8; 113];
        while received < total {
            let r = rx.read(&mut out);
            if r == 0 {
                thread::yield_now();
                continue;
            }
            for &byte in &out[..r] {
                assert_eq!(byte, (received % 251) as u8);
                received += 1;
            }
        }
        producer.join().unwrap();
        assert_eq!(received, total);
    }

    #[test]
    fn pi_resampler_converges_clock_drift_within_safe_bounds() {
        let mut ctrl = PiResamplerController::new_audio_default();
        let mut fill = 0.50f64;
        let dt = 0.005f64;
        let buf_secs = 0.020f64;
        for _ in 0..1600 {
            let ratio = ctrl.update(fill, dt);
            assert!((0.995..=1.005).contains(&ratio));
            fill = (fill + (1.002 - ratio) * (dt / buf_secs)).clamp(0.0, 1.0);
        }
        assert!((fill - 0.50).abs() < 0.02, "水位未稳定收敛: {fill}");
    }
}
