// SPDX-License-Identifier: AGPL-3.0-only
//! Uncompressed DP11 screencap output, not a general image decoder.

const HEADER: usize = 16;
const MAX_PIXELS: usize = 4 * 1024 * 1024;

pub fn request_id(bytes: &[u8]) -> Option<&str> {
    if bytes.len() != 32 || !bytes.iter().all(|c| matches!(c, b'0'..=b'9' | b'a'..=b'f')) {
        return None;
    }
    std::str::from_utf8(bytes).ok()
}

/// Throttle the readback stream, independently of Android's display mode.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Rate {
    // Let the existing Android VirtualDisplay producer and blocking socket pace
    // the stream. This does not synthesize frames or change the Guest mode.
    Display = 0,
    Low = 10,
    Standard = 20,
    High = 30,
    Fps60 = 60,
    Fps90 = 90,
    Fps120 = 120,
    Fps144 = 144,
    Fps165 = 165,
}

impl Rate {
    pub fn interval(self) -> std::time::Duration {
        if self == Self::Display {
            return std::time::Duration::ZERO;
        }
        std::time::Duration::from_nanos(1_000_000_000u64.div_ceil(self as u64))
    }
}

#[derive(Debug, PartialEq, Eq)]
pub struct Options<'a> {
    pub id: &'a str,
    pub trim: bool,
    pub size: (usize, usize),
    pub rate: Rate,
}

pub fn options(bytes: &[u8]) -> Option<Options<'_>> {
    let (id, suffix) = bytes.split_at_checked(32)?;
    let id = request_id(id)?;
    // Non-default rates always follow a mode and a layout. The trim flag
    // stays in the same position for both new and legacy requests.
    let (suffix, rate) = match suffix {
        [_, _, code] => {
            let rate = match code {
                b'M' => Rate::Display,
                b'1' => Rate::Low,
                b'3' => Rate::High,
                b'6' => Rate::Fps60,
                b'9' => Rate::Fps90,
                b'A' => Rate::Fps120,
                b'B' => Rate::Fps144,
                b'C' => Rate::Fps165,
                _ => return None,
            };
            (&suffix[..2], rate)
        }
        _ => (suffix, Rate::Standard),
    };
    let (trim, size) = match suffix {
        // The two legacy requests select the original landscape layout.
        [] => (false, (1024, 768)),
        [b'T'] => (true, (1024, 768)),
        [mode @ (b'N' | b'T'), code] => {
            let size = match code {
                b'L' if rate != Rate::Standard => (1024, 768),
                b'P' => (640, 1184),
                b'T' => (640, 1280),
                b'X' => (640, 1376),
                b'H' => (640, 1136),
                b'C' => (640, 1024),
                b'D' => (768, 1024),
                b'S' => (768, 768),
                b'W' => (1136, 640),
                b'F' => (1376, 640),
                b'U' => (1536, 512),
                _ => return None,
            };
            (*mode == b'T', size)
        }
        _ => return None,
    };
    Some(Options {
        id,
        trim,
        size,
        rate,
    })
}

#[test]
fn legacy_requests_keep_the_landscape_layout() {
    let id = "abc0123456789def".repeat(2);
    assert_eq!(
        options(id.as_bytes()),
        Some(Options {
            id: &id,
            trim: false,
            size: (1024, 768),
            rate: Rate::Standard
        })
    );
    assert_eq!(
        options(format!("{id}T").as_bytes()),
        Some(Options {
            id: &id,
            trim: true,
            size: (1024, 768),
            rate: Rate::Standard
        })
    );
}

#[test]
fn adaptive_layouts_are_independent_of_one_shot_trim() {
    let id = "abc0123456789def".repeat(2);
    for (code, size) in [
        ('L', (1024, 768)),
        ('P', (640, 1184)),
        ('T', (640, 1280)),
        ('X', (640, 1376)),
        ('H', (640, 1136)),
        ('C', (640, 1024)),
        ('D', (768, 1024)),
        ('S', (768, 768)),
        ('W', (1136, 640)),
        ('F', (1376, 640)),
        ('U', (1536, 512)),
    ] {
        for (mode, trim) in [('N', false), ('T', true)] {
            for (suffix, rate) in [
                ("", Rate::Standard),
                ("1", Rate::Low),
                ("3", Rate::High),
                ("M", Rate::Display),
                ("6", Rate::Fps60),
                ("9", Rate::Fps90),
                ("A", Rate::Fps120),
                ("B", Rate::Fps144),
                ("C", Rate::Fps165),
            ] {
                let expected = (code != 'L' || rate != Rate::Standard).then_some(Options {
                    id: &id,
                    trim,
                    size,
                    rate,
                });
                assert_eq!(
                    options(format!("{id}{mode}{code}{suffix}").as_bytes()),
                    expected
                );
            }
        }
    }
}

#[test]
fn pacing_always_rounds_up_to_avoid_exceeding_the_cap() {
    assert!(Rate::Display.interval().is_zero());
    for (rate, fps) in [
        (Rate::Low, 10u128),
        (Rate::Standard, 20),
        (Rate::High, 30),
        (Rate::Fps60, 60),
        (Rate::Fps90, 90),
        (Rate::Fps120, 120),
        (Rate::Fps144, 144),
        (Rate::Fps165, 165),
    ] {
        let nanos = rate.interval().as_nanos();
        assert!(nanos * fps >= 1_000_000_000);
        assert!((nanos - 1) * fps < 1_000_000_000);
    }
}

#[test]
fn rejects_unknown_or_misplaced_flags_and_malformed_ids() {
    let id = "abc0123456789def".repeat(2);
    for suffix in [
        "X", "N", "P", "T\n", "\n", ";", "t", "PN", "XT", "TN", "NN", "TZ", "Np", "nP", "NTT",
        "NP\n", "TT\0", "T P", "NP2", "NP0", "NP30", "LP1", "TL4", "1", "T1", "N1", "NL3\n", "NZ3",
    ] {
        assert!(options(format!("{id}{suffix}").as_bytes()).is_none());
    }
    for token in [&id[1..], &id.to_ascii_uppercase(), &format!("{id}0")] {
        for suffix in ["", "T", "NP", "TT"] {
            assert!(options(format!("{token}{suffix}").as_bytes()).is_none());
        }
    }
}

#[derive(Default)]
pub struct Frame {
    bytes: Vec<u8>,
    expected: Option<usize>,
    failed: bool,
}

impl Frame {
    pub fn push(&mut self, offset: u64, bytes: &[u8]) -> bool {
        if self.failed || offset != self.bytes.len() as u64 || !self.append(bytes) {
            self.failed = true;
            return false;
        }
        true
    }

    fn append(&mut self, mut bytes: &[u8]) -> bool {
        if self.bytes.len() < HEADER {
            let prefix = (HEADER - self.bytes.len()).min(bytes.len());
            self.bytes.extend_from_slice(&bytes[..prefix]);
            if self.bytes.len() < HEADER {
                return true;
            }
            bytes = &bytes[prefix..];
            let [width, height, format, _] = self.header();
            // Only RGBA_8888 and RGBX_8888 have the layout consumed here.
            if !matches!(format, 1 | 2)
                || !(1..=4096).contains(&width)
                || !(1..=4096).contains(&height)
            {
                return false;
            }
            let pixels = width as usize * height as usize;
            if pixels > MAX_PIXELS || self.bytes.try_reserve_exact(4 * pixels).is_err() {
                return false;
            }
            self.expected = Some(HEADER + pixels * 4);
        }
        if self
            .expected
            .is_none_or(|size| bytes.len() > size - self.bytes.len())
        {
            return false;
        }
        self.bytes.extend_from_slice(bytes);
        true
    }

    fn header(&self) -> [u32; 4] {
        std::array::from_fn(|i| {
            let mut word = [0; 4];
            word.copy_from_slice(&self.bytes[i * 4..i * 4 + 4]);
            u32::from_le_bytes(word)
        })
    }

    pub fn complete(&self) -> Option<([u32; 4], &[u8])> {
        if self.failed || self.expected? != self.bytes.len() {
            return None;
        }
        Some((self.header(), &self.bytes))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn header(w: u32, h: u32, f: u32) -> Vec<u8> {
        [w, h, f, 1]
            .into_iter()
            .flat_map(u32::to_le_bytes)
            .collect()
    }

    #[test]
    fn accepts_split_header_and_rows_only_when_complete() {
        for f in [1, 2] {
            let mut frame = Frame::default();
            let mut raw = header(2, 2, f);
            raw.extend(0..16);
            for (index, chunk) in raw.chunks(5).enumerate() {
                assert!(frame.complete().is_none());
                assert!(frame.push((5 * index) as u64, chunk));
            }
            assert_eq!(frame.complete(), Some(([2, 2, f, 1], raw.as_slice())));
            assert!(!frame.push(32, &[0]));
            assert!(frame.complete().is_none());
        }
    }

    #[test]
    fn rejects_size_format_reordering_and_untrusted_paths() {
        for bad in [
            header(0, 1, 1),
            header(u32::MAX, 1, 1),
            header(1, 1, 3),
            header(4096, 4096, 1),
        ] {
            assert!(!Frame::default().push(0, &bad));
        }
        let mut frame = Frame::default();
        assert!(frame.push(0, &header(1, 1, 1)));
        assert!(frame.complete().is_none());
        assert!(!frame.push(5, &[1]));
        assert!(!frame.push(16, &[0; 4]));
        assert!(frame.complete().is_none());
        assert!(request_id(b"0123456789abcdef0123456789abcdef").is_some());
        for bad in [
            b"0123456789abcdef0123456789abcde/".as_slice(),
            b"123",
            b"../file",
            b"",
        ] {
            assert!(request_id(bad).is_none());
        }
    }
}
