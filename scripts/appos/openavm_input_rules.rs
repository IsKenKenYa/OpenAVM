// SPDX-License-Identifier: AGPL-3.0-only
//! Restrict the opt-in channel to type-B touch reports and complete short
//! presses on the Guest's five gpio-keys. Never dispatch a partial report.

pub const PREFIX: &str = "openavm.input.";
pub const SLOTS: usize = 10;
pub const SLOT: u16 = 0x2f;
pub const TRACKING: u16 = 0x39;
pub const MAX_EVENTS: usize = 4 * SLOTS + 1;
pub type Contacts = [Option<i32>; SLOTS];
type Event = (u16, u16, i32);

// DP11 /system/usr/keylayout/Generic.kl maps 102 to MOVE_HOME, not HOME.
pub const POWER: u16 = 116;
pub const WAKEUP: u16 = 143;
const BACK: u16 = 158;
const HOME: u16 = 172;
const APP_SWITCH: u16 = 580;

#[derive(Default)]
pub enum KeyTap {
    #[default]
    Idle,
    Down(u16),
    Synced(u16),
    Up(u16),
}

impl KeyTap {
    pub fn pending(&self) -> bool {
        !matches!(self, Self::Idle)
    }

    // Validate the entire wire words, including the zero event0 device index.
    // Only the trailing SYN_REPORT commits the pair to the Guest.
    pub fn push(&mut self, a: u64, b: u64) -> Result<Option<u16>, &'static str> {
        let code = a as u16;
        let key = a >> 16 == 1 && matches!(code, POWER | WAKEUP | BACK | HOME | APP_SWITCH);
        *self = match (&*self, a, b) {
            (Self::Idle, _, 1) if key => Self::Down(code),
            (Self::Down(code), 0, 0) => Self::Synced(*code),
            (Self::Synced(down), _, 0) if key && *down == code => Self::Up(code),
            (Self::Up(code), 0, 0) => {
                let result = *code;
                *self = Self::Idle;
                return Ok(Some(result));
            }
            _ => return Err("invalid Guest key sequence"),
        };
        Ok(None)
    }
}

pub fn valid_name(name: &str) -> bool {
    name.strip_prefix(PREFIX)
        .is_some_and(|nonce| nonce.len() == 32 && nonce.bytes().all(|b| b.is_ascii_hexdigit()))
}

pub fn update(active: &mut Contacts, events: impl Iterator<Item = Event>) -> bool {
    let mut next = *active;
    let mut seen = [false; SLOTS];
    let mut frame = events.peekable();
    while let Some(event) = frame.next() {
        if event == (0, 0, 0) {
            if frame.peek().is_some() || !seen.contains(&true) {
                return false;
            }
            *active = next;
            return true;
        }
        let (3, SLOT, id) = event else { return false };
        let slot = id as usize;
        if slot >= SLOTS || seen[slot] {
            return false;
        }
        seen[slot] = true;
        match frame.peek().copied() {
            Some((3, TRACKING, -1)) if next[slot].is_some() => {
                frame.next();
                next[slot] = None;
                continue;
            }
            Some((3, TRACKING, value @ 0..=65535))
                if next[slot].is_none() && !next.contains(&Some(value)) =>
            {
                frame.next();
                next[slot] = Some(value);
            }
            _ if next[slot].is_some() => {}
            _ => return false,
        }
        if !matches!(frame.next(), Some((3, 0x35, 0..=32767)))
            || !matches!(frame.next(), Some((3, 0x36, 0..=32767)))
            || !matches!(frame.next(), Some((3, 0x3a, 1..=1024)))
        {
            return false;
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    const DOWN: [Event; 6] = [
        (3, SLOT, 0),
        (3, TRACKING, 7),
        (3, 0x35, 0),
        (3, 0x36, 32767),
        (3, 0x3a, 1024),
        (0, 0, 0),
    ];
    const UP: [Event; 3] = [(3, SLOT, 0), (3, TRACKING, -1), (0, 0, 0)];

    #[test]
    fn commits_only_after_the_matching_release_report() {
        let mut tap = KeyTap::default();
        for code in [116u16, 143, 158, 172, 580] {
            let key = (1 << 16) | u64::from(code);
            for (a, b) in [(key, 1), (0, 0), (key, 0)] {
                assert_eq!(tap.push(a, b), Ok(None));
                assert!(tap.pending());
            }
            assert_eq!(tap.push(0, 0), Ok(Some(code)));
            assert!(!tap.pending());
        }
    }

    #[test]
    fn rejects_unknown_keys_repeats_mixed_devices_and_unpaired_reports() {
        let home = (1 << 16) | 172;
        let back = (1 << 16) | 158;
        let valid = [(home, 1), (0, 0), (home, 0), (0, 0)];
        for (index, a, b) in [
            (0, (1 << 16) | 102, 1),
            (0, (1 << 16) | 142, 1), // SLEEP
            (0, (1 << 16) | 224, 1), // evdev BRIGHTNESS_DOWN, not Android KEYCODE_WAKEUP
            (0, (1 << 16) | 30, 1),
            (0, home, 0),
            (0, home, 2),
            (0, home, (1 << 32) | 1),
            (1, home, 0),
            (1, 0, 1),
            (2, back, 0),
            (2, home, 1),
            (2, home, 2),
            (3, 1, 0),
        ] {
            let mut tap = KeyTap::default();
            for &(a, b) in &valid[..index] {
                assert_eq!(tap.push(a, b), Ok(None));
            }
            assert!(tap.push(a, b).is_err());
        }
        for (index, &(a, b)) in valid.iter().enumerate() {
            let mut tap = KeyTap::default();
            for &(a, b) in &valid[..index] {
                assert_eq!(tap.push(a, b), Ok(None));
            }
            assert!(tap.push(a | (1 << 32), b).is_err());
        }
    }

    #[test]
    fn session_name_is_reserved() {
        assert!(valid_name("openavm.input.0123456789abcdef0123456789abcdef"));
        assert!(!valid_name("openavm.input."));
        assert!(!valid_name(
            "openavm.input.0123456789abcdef0123456789abcdex"
        ));
        assert!(!valid_name("renderer.0123456789abcdef0123456789abcdef"));
    }

    #[test]
    fn touch_lifetime_and_duplicate_id() {
        let mut active = [None; SLOTS];
        assert!(!update(&mut active, UP.into_iter()));
        assert!(update(&mut active, DOWN.into_iter()));
        assert!(!update(&mut active, DOWN.into_iter()));
        let mut other = DOWN;
        other[0].2 = 9;
        assert!(!update(&mut active, other.into_iter()));
        other[1].2 = 65535;
        assert!(update(&mut active, other.into_iter()));
        assert!(update(
            &mut active,
            [DOWN[0]].into_iter().chain(DOWN[2..].iter().copied())
        ));
        assert!(update(&mut active, UP.into_iter()));
        assert_eq!(active[0], None);
        assert_eq!(active[9], Some(65535));
    }

    #[test]
    fn invalid_frames_never_change_contacts() {
        let mut active = [None; SLOTS];
        for (index, bad) in [
            (0, (3, SLOT, 10)),
            (1, (3, TRACKING, -2)),
            (2, (3, 0x35, 32768)),
            (3, (1, 116, 1)),
            (4, (3, 0x3a, 0)),
            (5, (0, 0, 1)),
        ] {
            let mut frame = DOWN;
            frame[index] = bad;
            assert!(!update(&mut active, frame.into_iter()));
            assert_eq!(active, [None; SLOTS]);
        }
        assert!(!update(&mut active, DOWN.into_iter().take(5)));
        assert!(!update(&mut active, DOWN.into_iter().chain(UP)));
        assert_eq!(active, [None; SLOTS]);
    }
}
