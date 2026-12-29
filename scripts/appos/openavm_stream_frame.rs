// SPDX-License-Identifier: AGPL-3.0-only
//! Android 17 DP11 screenrecord --output-format=frames, one layout per stream.

const EINVAL: i32 = 22;
const ENOMEM: i32 = 12;

/// Only the selected profile determines the allocation, never the incoming header.
#[derive(Copy, Clone, Eq, PartialEq, Debug)]
pub struct Layout {
    width: usize,
    height: usize,
}

impl Default for Layout {
    fn default() -> Self {
        Self {
            width: 1024,
            height: 768,
        }
    }
}

impl Layout {
    pub fn new(width: usize, height: usize) -> Option<Self> {
        match (width, height) {
            (1024, 768)
            | (640, 1024 | 1136 | 1184 | 1280 | 1376)
            | (768, 768 | 1024)
            | (1136 | 1376, 640)
            | (1536, 512) => Some(Self { width, height }),
            _ => None,
        }
    }

    pub fn width(self) -> usize {
        self.width
    }

    pub fn height(self) -> usize {
        self.height
    }

    pub fn rgba_bytes(self) -> usize {
        self.width * self.height * 4
    }

    fn rgb_bytes(self) -> usize {
        self.width * self.height * 3
    }
}

pub struct Frames {
    header: [u8; 20],
    header_bytes: usize,
    rgb_bytes: usize,
    rgb: Vec<u8>,
    error: Option<i32>,
}

impl Default for Frames {
    fn default() -> Self {
        Self::new(Layout::default())
    }
}

impl Frames {
    pub fn new(layout: Layout) -> Self {
        // The size excludes its own u32. Stride is in bytes and format 3 is RGB_888.
        let fields = [
            layout.rgb_bytes() + 16,
            layout.width(),
            layout.height(),
            layout.width() * 3,
            3,
        ];
        let mut header = [0; 20];
        for (word, field) in header.chunks_exact_mut(4).zip(fields) {
            word.copy_from_slice(&(field as u32).to_le_bytes());
        }
        Self {
            header,
            header_bytes: 0,
            rgb_bytes: layout.rgb_bytes(),
            rgb: Vec::new(),
            error: None,
        }
    }

    /// One instance per open stream. Errors end the stream. Scanning for a
    /// replacement header in arbitrary pixel data would lose frame boundaries.
    pub fn push(
        &mut self,
        mut data: &[u8],
        mut frame: impl FnMut(&[u8]) -> Result<(), i32>,
    ) -> Result<(), i32> {
        if let Some(code) = self.error {
            return Err(code);
        }
        while !data.is_empty() {
            if self.header_bytes < self.header.len() {
                let expected = &self.header[self.header_bytes..];
                let take = expected.len().min(data.len());
                if data[..take] != expected[..take] {
                    self.error = Some(EINVAL);
                    return Err(EINVAL);
                }
                self.header_bytes += take;
                data = &data[take..];
                continue;
            }

            let result = if self.rgb.is_empty() && data.len() >= self.rgb_bytes {
                let (pixels, rest) = data.split_at(self.rgb_bytes);
                data = rest;
                frame(pixels)
            } else {
                let remaining = self.rgb_bytes - self.rgb.len();
                if self.rgb.try_reserve_exact(remaining).is_err() {
                    self.error = Some(ENOMEM);
                    return Err(ENOMEM);
                }
                let (part, rest) = data.split_at(remaining.min(data.len()));
                self.rgb.extend_from_slice(part);
                data = rest;
                if self.rgb.len() < self.rgb_bytes {
                    continue;
                }
                frame(&self.rgb)
            };
            self.rgb.clear();
            self.header_bytes = 0;
            if let Err(code) = result {
                self.error = Some(code);
                return Err(code);
            }
        }
        Ok(())
    }
}

/// Expand one packed RGB888 frame to opaque RGBA8888 without row padding.
pub fn rgba(layout: Layout, rgb: &[u8], output: &mut [u8]) -> bool {
    if rgb.len() != layout.rgb_bytes() || output.len() != layout.rgba_bytes() {
        return false;
    }
    for (src, dst) in rgb.chunks_exact(3).zip(output.chunks_exact_mut(4)) {
        dst.copy_from_slice(&[src[0], src[1], src[2], 255]);
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    const RGB_BYTES: usize = 1024 * 768 * 3;
    const RGBA_BYTES: usize = 1024 * 768 * 4;

    // Independent wire sample: 0x240010 bytes after the first length word.
    const PREFIX: [u8; 20] = [
        0x10, 0, 0x24, 0, 0, 4, 0, 0, 0, 3, 0, 0, 0, 12, 0, 0, 3, 0, 0, 0,
    ];

    #[test]
    fn accepts_only_known_profiles_with_their_exact_stride_and_length() {
        assert_eq!(Layout::new(1024, 768), Some(Layout::default()));
        for (w, h, len, stride) in [
            (640, 1184, 0x22b010_u32, 1920_u32),
            (640, 1280, 0x258010, 1920),
            (640, 1376, 0x285010, 1920),
            (640, 1136, 0x214810, 1920),
            (640, 1024, 0x1e0010, 1920),
            (768, 1024, 0x240010, 2304),
            (768, 768, 0x1b0010, 2304),
            (1136, 640, 0x214810, 3408),
            (1376, 640, 0x285010, 4128),
            (1536, 512, 0x240010, 4608),
        ] {
            let layout = Layout::new(w, h).unwrap();
            assert_eq!((layout.width(), layout.height()), (w, h));
            assert_eq!(layout.rgba_bytes(), w * h * 4);
            let header: Vec<u8> = [len, w as u32, h as u32, stride, 3]
                .into_iter()
                .flat_map(u32::to_le_bytes)
                .collect();
            let mut stream = Frames::new(layout);
            for part in header.chunks(3) {
                assert_eq!(stream.push(part, |_| panic!("premature frame")), Ok(()));
            }
            let mut bytes = vec![7; (len - 16) as usize];
            bytes.extend_from_slice(&header[..7]);
            let mut count = 0;
            let mut receive = |rgb: &[u8]| {
                assert_eq!(rgb.len(), w * h * 3);
                count += 1;
                Ok(())
            };
            assert_eq!(stream.push(&bytes, &mut receive), Ok(()));
            assert_eq!(stream.push(&header[7..], &mut receive), Ok(()));
            assert_eq!(stream.push(&bytes[..1], &mut receive), Ok(()));
            assert_eq!(
                stream.push(&bytes[1..bytes.len() - 7], &mut receive),
                Ok(())
            );
            assert_eq!(count, 2);
        }
        for (w, h) in [
            (0, 0),
            (640, 768),
            (768, 1184),
            (641, 1184),
            (usize::MAX, 1),
        ] {
            assert_eq!(Layout::new(w, h), None);
        }
    }

    #[test]
    fn a_rotated_frame_of_the_same_size_cannot_change_the_stream_layout() {
        let layout = Layout::new(768, 1024).unwrap();
        let mut stream = Frames::new(layout);
        let portrait = stream.header;
        let mut bytes = portrait.to_vec();
        bytes.resize(20 + RGB_BYTES, 42);
        bytes.extend_from_slice(&PREFIX);
        let mut count = 0;
        let result = stream.push(&bytes, |_| {
            count += 1;
            Ok(())
        });
        assert_eq!(count, 1);
        assert_eq!(result, Err(EINVAL));
        assert_eq!(stream.push(&portrait, |_| Ok(())), Err(EINVAL));
    }

    #[test]
    fn forged_portrait_header_never_allocates_a_payload() {
        let layout = Layout::new(640, 1184).unwrap();
        for i in 0..20 {
            let mut stream = Frames::new(layout);
            let mut bad = stream.header;
            bad[i] ^= 1;
            assert_eq!(stream.push(&bad[..i], |_| Ok(())), Ok(()));
            assert_eq!(stream.push(&bad[i..], |_| Ok(())), Err(EINVAL));
            assert_eq!(stream.rgb.capacity(), 0);
        }
        let rgb = vec![0; 640 * 1184 * 3];
        let mut out = vec![0; layout.rgba_bytes()];
        assert!(!rgba(Layout::default(), &rgb, &mut out));
        assert!(rgba(layout, &rgb, &mut out));
        assert_eq!(&out[out.len() - 4..], &[0, 0, 0, 255]);
    }

    #[test]
    fn only_publishes_after_last_pixel() {
        let mut stream = Frames::default();
        let mut count = 0;
        let receive = |_: &[u8]| panic!("incomplete frame");
        for byte in PREFIX {
            assert_eq!(stream.push(&[byte], receive), Ok(()));
        }
        assert_eq!(stream.push(&[], receive), Ok(()));
        assert_eq!(stream.push(&[1, 2, 3], receive), Ok(()));
        assert_eq!(stream.push(&vec![0; RGB_BYTES - 6], receive), Ok(()));
        assert_eq!(stream.push(&[4, 5], receive), Ok(()));
        assert_eq!(
            stream.push(&[6], |pixels| {
                assert_eq!(pixels.len(), RGB_BYTES);
                assert_eq!(&pixels[..3], &[1, 2, 3]);
                assert_eq!(&pixels[RGB_BYTES - 3..], &[4, 5, 6]);
                count += 1;
                Ok(())
            }),
            Ok(())
        );
        assert_eq!(count, 1);
    }

    #[test]
    fn rejects_each_invalid_header_byte_and_does_not_resync() {
        for i in 0..PREFIX.len() {
            let mut stream = Frames::default();
            let mut bad = PREFIX;
            bad[i] ^= 0x80;
            assert_eq!(stream.push(&bad, |_| panic!("invalid frame")), Err(22));
            assert_eq!(stream.push(&PREFIX, |_| Ok(())), Err(22));
            assert_eq!(stream.rgb.capacity(), 0);
        }
    }

    #[test]
    fn split_full_split_in_one_write_reuses_one_buffer() {
        let mut stream = Frames::default();
        let mut bytes = Vec::new();
        for color in 1..=3 {
            bytes.extend_from_slice(&PREFIX);
            bytes.resize(bytes.len() + RGB_BYTES, color);
        }
        let mut seen = Vec::new();
        let mut receive = |pixels: &[u8]| {
            assert_eq!(pixels.len(), RGB_BYTES);
            assert!(pixels.iter().all(|&value| value == pixels[0]));
            seen.push(pixels[0]);
            Ok(())
        };
        let end = bytes.len() - 3;
        assert_eq!(stream.push(&bytes[..21], &mut receive), Ok(()));
        let buffer = stream.rgb.as_ptr();
        assert_eq!(stream.push(&bytes[21..end], &mut receive), Ok(()));
        assert_eq!(stream.push(&bytes[end..], &mut receive), Ok(()));
        assert_eq!(seen, [1, 2, 3]);
        assert_eq!(stream.rgb.as_ptr(), buffer);
        assert!(stream.rgb.is_empty());
    }

    #[test]
    fn callback_failure_stops_before_next_frame() {
        let mut stream = Frames::default();
        let mut bytes = PREFIX.to_vec();
        bytes.resize(bytes.len() + RGB_BYTES, 9);
        bytes.extend_from_slice(&PREFIX);
        assert_eq!(stream.push(&bytes, |_| Err(110)), Err(110));
        assert_eq!(stream.push(&bytes, |_| panic!("retry")), Err(110));
        assert_eq!(stream.rgb.capacity(), 0);
    }

    #[test]
    fn expands_every_pixel_and_rejects_mismatched_lengths_before_writing() {
        let layout = Layout::default();
        let rgb: Vec<u8> = (0..RGB_BYTES).map(|i| i as u8).collect();
        let mut out = vec![0; RGBA_BYTES + 1];
        assert!(!rgba(layout, &rgb, &mut out));
        assert!(!rgba(layout, &rgb, &mut out[..RGBA_BYTES - 1]));
        assert!(!rgba(layout, &rgb[..RGB_BYTES - 1], &mut out[..RGBA_BYTES]));
        assert!(out.iter().all(|&v| v == 0));
        assert!(rgba(layout, &rgb, &mut out[..RGBA_BYTES]));
        for (i, pixel) in out[..RGBA_BYTES].chunks_exact(4).enumerate() {
            let p = i * 3;
            assert_eq!(pixel, [p as u8, (p + 1) as u8, (p + 2) as u8, 255]);
        }
        assert_eq!(out[RGBA_BYTES], 0);
    }
}
