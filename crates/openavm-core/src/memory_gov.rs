use serde::{Deserialize, Serialize};
use thiserror::Error;

/// AOSP `include/lmkd.h` 二进制命令码（大端 32 位整数流）
pub const LMK_TARGET: u32 = 0;
pub const LMK_PROCPRIO: u32 = 1;
pub const LMK_PROCREMOVE: u32 = 2;
pub const LMK_PROCPURGE: u32 = 3;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum MemoryGovError {
    #[error("/proc/meminfo 缺少必需字段: {0}")]
    MissingField(&'static str),
    #[error("无效数值字段 {field}: {raw}")]
    InvalidNumber { field: &'static str, raw: String },
    #[error("Guest 内存上限不能为零")]
    ZeroGuestLimit,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct MemInfoSnapshot {
    pub timestamp_ms: u64,
    pub mem_total_kib: u64,
    pub mem_free_kib: u64,
    pub mem_available_kib: u64,
    pub buffers_kib: u64,
    pub cached_kib: u64,
    pub swap_total_kib: u64,
    pub swap_free_kib: u64,
}

impl MemInfoSnapshot {
    /// 解析标准 Linux `/proc/meminfo` 文本。
    pub fn parse_proc_meminfo(content: &str, timestamp_ms: u64) -> Result<Self, MemoryGovError> {
        let mut total = None;
        let mut free = 0u64;
        let mut available = None;
        let mut buffers = 0u64;
        let mut cached = 0u64;
        let mut swap_total = 0u64;
        let mut swap_free = 0u64;

        for line in content.lines() {
            let Some((key, rest)) = line.split_once(':') else {
                continue;
            };
            let first_token = rest.split_whitespace().next().unwrap_or("");
            let parse_val = |field: &'static str| -> Result<u64, MemoryGovError> {
                first_token.parse::<u64>().map_err(|_| MemoryGovError::InvalidNumber {
                    field,
                    raw: first_token.to_string(),
                })
            };
            match key.trim() {
                "MemTotal" => total = Some(parse_val("MemTotal")?),
                "MemFree" => free = parse_val("MemFree")?,
                "MemAvailable" => available = Some(parse_val("MemAvailable")?),
                "Buffers" => buffers = parse_val("Buffers")?,
                "Cached" => cached = parse_val("Cached")?,
                "SwapTotal" => swap_total = parse_val("SwapTotal")?,
                "SwapFree" => swap_free = parse_val("SwapFree")?,
                _ => {}
            }
        }

        let mem_total_kib = total.ok_or(MemoryGovError::MissingField("MemTotal"))?;
        let mem_available_kib = available.ok_or(MemoryGovError::MissingField("MemAvailable"))?;
        Ok(Self {
            timestamp_ms,
            mem_total_kib,
            mem_free_kib: free,
            mem_available_kib,
            buffers_kib: buffers,
            cached_kib: cached,
            swap_total_kib: swap_total,
            swap_free_kib: swap_free,
        })
    }

    /// 生成按预算缩放后的虚拟 `/proc/meminfo` 文本，防止 Guest 看到宿主 12–16 GB 物理内存后
    /// 过度缓存后台进程，触发宿主 LMK 将整个虚拟机进程树终止。
    pub fn format_scaled_for_guest(&self, guest_limit_kib: u64) -> Result<String, MemoryGovError> {
        if guest_limit_kib == 0 {
            return Err(MemoryGovError::ZeroGuestLimit);
        }
        let capped_total = self.mem_total_kib.min(guest_limit_kib);
        let avail_ratio = if self.mem_total_kib == 0 {
            0.0
        } else {
            (self.mem_available_kib as f64 / self.mem_total_kib as f64).clamp(0.0, 1.0)
        };
        let scaled_avail = ((capped_total as f64) * avail_ratio).round() as u64;
        let scaled_free = scaled_avail / 3;
        let scaled_cached = scaled_avail.saturating_sub(scaled_free);
        Ok(format!(
            "MemTotal:       {:>8} kB\n\
             MemFree:        {:>8} kB\n\
             MemAvailable:   {:>8} kB\n\
             Buffers:        {:>8} kB\n\
             Cached:         {:>8} kB\n\
             SwapTotal:      {:>8} kB\n\
             SwapFree:       {:>8} kB\n",
            capped_total,
            scaled_free,
            scaled_avail,
            self.buffers_kib.min(capped_total / 16),
            scaled_cached,
            self.swap_total_kib.min(capped_total / 2),
            self.swap_free_kib.min(capped_total / 2),
        ))
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MemPressureLevel {
    Normal,
    Moderate,
    Critical,
    Emergency,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct MemPressureDecision {
    pub level: MemPressureLevel,
    /// 可用内存一阶导数（MiB/s，负值代表内存正在被快速吞噬）
    pub decay_mib_per_sec: f64,
    /// 建议向 Guest `lmkd` 裁剪的最低 `oom_score_adj` 阈值（None 表示无需裁剪）
    pub target_min_oom_adj: Option<i32>,
}

/// 绕开 Android 14+ 后台已失效的 `onTrimMemory` 回调：
/// 通过 `/proc/meminfo` 可用内存占比与一阶时间导数（骤降斜率）实现提前主动回收。
#[derive(Debug, Clone)]
pub struct MemPressureMonitor {
    last_sample: Option<MemInfoSnapshot>,
}

impl Default for MemPressureMonitor {
    fn default() -> Self {
        Self::new()
    }
}

impl MemPressureMonitor {
    pub const fn new() -> Self {
        Self { last_sample: None }
    }

    pub fn observe(&mut self, current: MemInfoSnapshot) -> MemPressureDecision {
        let decay_mib_per_sec = match self.last_sample {
            Some(prev) if current.timestamp_ms > prev.timestamp_ms => {
                let dt_secs = (current.timestamp_ms - prev.timestamp_ms) as f64 / 1000.0;
                let delta_kib = current.mem_available_kib as f64 - prev.mem_available_kib as f64;
                (delta_kib / 1024.0) / dt_secs
            }
            _ => 0.0,
        };
        self.last_sample = Some(current);

        let avail_ratio = if current.mem_total_kib == 0 {
            0.0
        } else {
            current.mem_available_kib as f64 / current.mem_total_kib as f64
        };

        // 结合绝对水位与骤降斜率（例如瞬时下跌 > 256 MiB/s）提前干预
        let (level, target_min_oom_adj) =
            if avail_ratio < 0.08 || (avail_ratio < 0.14 && decay_mib_per_sec < -256.0) {
                (MemPressureLevel::Emergency, Some(200))
            } else if avail_ratio < 0.14 || (avail_ratio < 0.22 && decay_mib_per_sec < -128.0) {
                (MemPressureLevel::Critical, Some(500))
            } else if avail_ratio < 0.22 || decay_mib_per_sec < -64.0 {
                (MemPressureLevel::Moderate, Some(800))
            } else {
                (MemPressureLevel::Normal, None)
            };

        MemPressureDecision {
            level,
            decay_mib_per_sec,
            target_min_oom_adj,
        }
    }
}

/// AOSP `include/lmkd.h` 网络字节序（Big-Endian）命令编码器
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LmkCommand {
    ProcPrio { pid: i32, uid: i32, oom_adj: i32 },
    ProcRemove { pid: i32 },
    ProcPurge,
}

impl LmkCommand {
    pub fn encode_be(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(16);
        match *self {
            Self::ProcPrio { pid, uid, oom_adj } => {
                out.extend_from_slice(&LMK_PROCPRIO.to_be_bytes());
                out.extend_from_slice(&pid.to_be_bytes());
                out.extend_from_slice(&uid.to_be_bytes());
                out.extend_from_slice(&oom_adj.to_be_bytes());
            }
            Self::ProcRemove { pid } => {
                out.extend_from_slice(&LMK_PROCREMOVE.to_be_bytes());
                out.extend_from_slice(&pid.to_be_bytes());
            }
            Self::ProcPurge => {
                out.extend_from_slice(&LMK_PROCPURGE.to_be_bytes());
            }
        }
        out
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    const SAMPLE_MEMINFO: &str = "\
MemTotal:       12582912 kB
MemFree:         1048576 kB
MemAvailable:    2516582 kB
Buffers:          131072 kB
Cached:          1468006 kB
SwapTotal:       4194304 kB
SwapFree:        3145728 kB
";

    #[test]
    fn parses_meminfo_and_scales_guest_view() {
        let snap = MemInfoSnapshot::parse_proc_meminfo(SAMPLE_MEMINFO, 1_000).unwrap();
        assert_eq!(snap.mem_total_kib, 12_582_912);
        assert_eq!(snap.mem_available_kib, 2_516_582);

        let guest_txt = snap.format_scaled_for_guest(4 * 1024 * 1024).unwrap();
        let guest_snap = MemInfoSnapshot::parse_proc_meminfo(&guest_txt, 1_000).unwrap();
        assert_eq!(guest_snap.mem_total_kib, 4 * 1024 * 1024);
        assert!(guest_snap.mem_available_kib <= guest_snap.mem_total_kib);
    }

    #[test]
    fn slope_monitor_escalates_early_on_rapid_memory_drop() {
        let mut mon = MemPressureMonitor::new();
        let s1 = MemInfoSnapshot {
            timestamp_ms: 1_000,
            mem_total_kib: 10_000_000,
            mem_free_kib: 500_000,
            mem_available_kib: 2_300_000, // 23% 正常
            buffers_kib: 0,
            cached_kib: 0,
            swap_total_kib: 0,
            swap_free_kib: 0,
        };
        assert_eq!(mon.observe(s1).level, MemPressureLevel::Normal);

        // 1 秒内骤降 400 MiB，即使绝对值仍有 19%，也因负斜率提前进入 Critical 裁剪缓存进程
        let s2 = MemInfoSnapshot {
            timestamp_ms: 2_000,
            mem_available_kib: 2_300_000 - 400 * 1024,
            ..s1
        };
        let dec = mon.observe(s2);
        assert_eq!(dec.level, MemPressureLevel::Critical);
        assert_eq!(dec.target_min_oom_adj, Some(500));
        assert!(dec.decay_mib_per_sec < -390.0);
    }

    #[test]
    fn lmk_command_encodes_big_endian_aosp_wire_format() {
        let bytes = LmkCommand::ProcPrio {
            pid: 1234,
            uid: 10100,
            oom_adj: 900,
        }
        .encode_be();
        assert_eq!(bytes.len(), 16);
        assert_eq!(u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]), LMK_PROCPRIO);
        assert_eq!(i32::from_be_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]), 1234);
        assert_eq!(i32::from_be_bytes([bytes[8], bytes[9], bytes[10], bytes[11]]), 10100);
        assert_eq!(i32::from_be_bytes([bytes[12], bytes[13], bytes[14], bytes[15]]), 900);
    }
}
