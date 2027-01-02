// SPDX-License-Identifier: AGPL-3.0-only
//! No file names or shell fragments in the host request.
use sha2::{Digest, Sha256};

pub const LIMIT: u64 = 512 * 1024 * 1024;
const OPEN: &str = " open=";
const MAX_PACKAGE: usize = 223;
const MAX_SPLIT_NAME: usize = 100;
pub const MAX_PARTS: usize = 64;
pub const MAX_TICKET: u64 = 16 * 1024;
pub const CMDLINE_MAX: usize = 512;

pub struct Part<'a> {
    pub name: Option<&'a str>,
    pub token: &'a str,
    pub size: u64,
    pub digest: &'a str,
}

pub struct Package<'a> {
    pub parts: Vec<Part<'a>>,
    open: Option<&'a str>,
}

fn hex_token(value: &str) -> bool {
    value.len() == 32
        && value
            .bytes()
            .all(|c| matches!(c, b'0'..=b'9' | b'a'..=b'f'))
}

fn hex_digest(value: &str) -> bool {
    value.len() == 64
        && value
            .bytes()
            .all(|c| matches!(c, b'0'..=b'9' | b'a'..=b'f'))
}

fn valid_package(name: &str) -> bool {
    // Mirror the host's apkName grammar. No components, options or shell syntax.
    name.len() <= MAX_PACKAGE
        && name.contains('.')
        && name.split('.').all(|part| {
            let mut bytes = part.bytes();
            bytes.next().is_some_and(|c| c.is_ascii_alphabetic())
                && bytes.all(|c| c.is_ascii_alphanumeric() || c == b'_')
        })
}

fn valid_split_name(name: &str) -> bool {
    if name.is_empty() || name.len() > MAX_SPLIT_NAME || name == "base" || name.contains("..") {
        return false;
    }
    let mut bytes = name.bytes();
    match bytes.next() {
        Some(first) if first.is_ascii_alphanumeric() || first == b'_' => {}
        _ => return false,
    }
    bytes.all(|c| c.is_ascii_alphanumeric() || c == b'_' || c == b'.' || c == b'-')
}

fn parse_size(value: &str) -> Option<u64> {
    if value.is_empty()
        || value.len() > 9
        || value.starts_with('0')
        || !value.bytes().all(|c| c.is_ascii_digit())
    {
        return None;
    }
    let size = value.parse().ok()?;
    (1..=LIMIT).contains(&size).then_some(size)
}

fn split_open<'a>(value: &'a str) -> Option<(&'a str, Option<&'a str>)> {
    match value.split_once(OPEN) {
        Some((head, name)) => valid_package(name).then_some((head, Some(name))),
        None => Some((value, None)),
    }
}

fn parse_single(s: &str) -> Option<Package<'_>> {
    let (token, rest) = s.split_once(' ')?;
    let (length, tail) = rest.split_once(' ')?;
    let (digest, open) = split_open(tail)?;
    if !hex_token(token) || !hex_digest(digest) {
        return None;
    }
    let size = parse_size(length)?;
    Some(Package {
        parts: vec![Part {
            name: None,
            token,
            size,
            digest,
        }],
        open,
    })
}

fn parse_set(s: &str) -> Option<Package<'_>> {
    let mut lines = s.split('\n');
    let header = lines.next()?.strip_prefix("set ")?;
    let (fixed, open) = split_open(header)?;
    let fields: Vec<&str> = fixed.split(' ').collect();
    if fields.len() != 5 {
        return None;
    }
    let token = fields[0];
    let base_size = parse_size(fields[1])?;
    let digest = fields[2];
    let set_digest = fields[3];
    let count = fields[4];
    if !hex_token(token) || !hex_digest(digest) || !hex_digest(set_digest) {
        return None;
    }
    if count.is_empty()
        || count.len() > 2
        || count.starts_with('0')
        || !count.bytes().all(|c| c.is_ascii_digit())
    {
        return None;
    }
    let count: usize = count.parse().ok()?;
    if count == 0 || count >= MAX_PARTS {
        return None;
    }
    let mut parts = Vec::with_capacity(count + 1);
    parts.push(Part {
        name: None,
        token,
        size: base_size,
        digest,
    });
    let mut total = base_size;
    for _ in 0..count {
        let line = lines.next()?;
        let mut fields = line.split(' ');
        let name = fields.next()?;
        let token = fields.next()?;
        let size = fields.next()?;
        let digest = fields.next()?;
        if fields.next().is_some() {
            return None;
        }
        if !valid_split_name(name)
            || parts
                .iter()
                .any(|p| p.name == Some(name) || p.token == token)
        {
            return None;
        }
        if !hex_token(token) || !hex_digest(digest) {
            return None;
        }
        let size = parse_size(size)?;
        total = total.checked_add(size)?;
        if total > LIMIT {
            return None;
        }
        parts.push(Part {
            name: Some(name),
            token,
            size,
            digest,
        });
    }
    if lines.next().is_some() {
        return None;
    }
    // Match guestApkSetDigest: the base, then splits in ASCII name order.
    // stage_file checks the actual bytes of every part against these digests.
    parts.sort_unstable_by_key(|p| p.name);
    let mut hash = Sha256::new();
    for part in &parts {
        let name = part.name.unwrap_or("base");
        hash.update(format!("{name} {} {}\n", part.size, part.digest));
    }
    if format!("{:x}", hash.finalize()) != set_digest {
        return None;
    }
    Some(Package { parts, open })
}

pub fn parse(s: &str) -> Option<Package<'_>> {
    if s.len() as u64 > MAX_TICKET || s.contains('\r') || s.contains('\0') {
        return None;
    }
    if s.starts_with("set ") {
        parse_set(s)
    } else {
        parse_single(s)
    }
}

impl Package<'_> {
    pub fn command(&self) -> String {
        let total: u64 = self.parts.iter().map(|part| part.size).sum();
        // Each argument is one validated init token, never shell source.
        let mut cmd = format!("/system/bin/sh /vendor/etc/openavm-install.sh {total}");
        if let Some(name) = self.open {
            cmd.push(' ');
            cmd.push_str(name);
        }
        cmd
    }
}

pub fn cmdline(command: &str) -> Vec<u8> {
    let mut bytes = command.replace(' ', "\0").into_bytes();
    bytes.push(0);
    bytes
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bounded_single_file() {
        let token = "a".repeat(32);
        let digest = "0".repeat(64);
        assert_eq!(LIMIT, 536_870_912);
        for length in [1, 8_413_221, 134_217_729, 184 * 1024 * 1024, LIMIT] {
            let s = format!("{token} {length} {digest}");
            assert!(s.len() <= 107);
            let p = parse(&s).unwrap();
            assert_eq!(p.parts.len(), 1);
            assert_eq!(
                (
                    p.parts[0].token,
                    p.parts[0].size,
                    p.parts[0].digest,
                    p.parts[0].name
                ),
                (token.as_str(), length, digest.as_str(), None)
            );
        }
        for length in [
            "0",
            "00",
            "01",
            "-1",
            "+1",
            "536870913",
            "2147483648",
            "1 ",
            "1a",
            "1\n",
            "1;",
        ] {
            assert!(parse(&format!("{token} {length} {digest}")).is_none());
        }
    }

    #[test]
    fn launcher_is_optional_and_package_scoped() {
        let base = format!("{} {LIMIT} {}", "a".repeat(32), "1".repeat(64));
        let name = format!("org.{}", "X_1".repeat(73));
        let ticket = format!("{base} open={name}");
        assert!((ticket.len() as u64) < MAX_TICKET);
        let command = parse(&ticket).unwrap().command();
        assert!(command.ends_with(&format!(" {LIMIT} {name}")));
        assert!(cmdline(&command).len() < CMDLINE_MAX);
        assert!(!command.contains(" -g "));
        assert!(parse(&format!("{ticket}A")).is_none());
        for bad in [
            "",
            "android",
            ".ab",
            "a.",
            "a..b",
            "org.0",
            "a.π",
            "org.a/.Main",
            "-p a.b",
            "org.a open=a.b",
            "org.a;id",
            "org.a$(id)",
            "a.b\n",
            "a.b\0",
        ] {
            assert!(parse(&format!("{base} open={bad}")).is_none());
        }
    }

    #[test]
    fn no_names_or_additional_parameters() {
        let valid = format!("{} 12 {}", "e".repeat(32), "7".repeat(64));
        for s in [
            valid.replace('e', "."),
            valid.replace('7', "/"),
            valid.replace('7', "A"),
            format!("{valid}\n"),
            format!("{valid} 2"),
            valid[1..].to_owned(),
            valid[..95].to_owned(),
        ] {
            assert!(parse(&s).is_none());
        }
        let cmd = parse(&valid).unwrap().command();
        assert_eq!(
            cmdline(&cmd),
            b"/system/bin/sh\0/vendor/etc/openavm-install.sh\x0012\0"
        );
    }

    #[test]
    fn split_set_is_bounded_and_validated() {
        // Same two-split vector as GuestInstallTest on the Android host.
        let token = "0".repeat(32);
        let digest = "c".repeat(64);
        let set_digest = "94cd2dd0c5d1ad48ab58825c86f919c804da0dbc917c35bd09749c094dce1a3f";
        let header = format!("set {token} 100 {digest} {set_digest} 2 open=org.example.app");
        let line1 = format!("config.arm64_v8a {} 40 {}", "1".repeat(32), "a".repeat(64));
        let line2 = format!("config.xxhdpi {} 60 {}", "2".repeat(32), "b".repeat(64));
        let ticket = format!("{header}\n{line1}\n{line2}");
        let p = parse(&ticket).unwrap();
        assert_eq!(p.parts.len(), 3);
        assert_eq!(p.parts[0].name, None);
        assert_eq!(p.parts[1].name, Some("config.arm64_v8a"));
        assert_eq!(p.parts[2].size, 60);
        let cmd = p.command();
        assert!(cmd.ends_with(" 200 org.example.app"));
        assert!(cmdline(&cmd).len() < CMDLINE_MAX);

        let reversed = format!("{header}\n{line2}\n{line1}");
        assert_eq!(
            parse(&reversed).unwrap().parts[1].name,
            Some("config.arm64_v8a")
        );
        assert!(parse(&ticket.replace(set_digest, &"a".repeat(64))).is_none());
        assert!(parse(&ticket.replace("config.xxhdpi", "config.xhdpi")).is_none());
        assert!(parse(&ticket.replace(" 40 ", " 41 ")).is_none());
        assert!(parse(&ticket.replace(&"2".repeat(32), &token)).is_none());
        assert!(parse(&ticket.replace(&"2".repeat(32), &"1".repeat(32))).is_none());
        let duplicate = format!("{header}\n{line1}\n{line1}");
        assert!(parse(&duplicate).is_none());
        let bad_name = format!(
            "{header}\n{} {} 40 {}",
            "bad/name",
            "1".repeat(32),
            "d".repeat(64)
        );
        assert!(parse(&format!("{header}\n{bad_name}")).is_none());
        let base_name = format!("{header}\nbase {} 40 {}", "1".repeat(32), "d".repeat(64));
        assert!(parse(&format!("{base_name}\n{line2}")).is_none());
        let extra = format!("{ticket}\n");
        assert!(parse(&extra).is_none());
        let short = format!("{header}\n{line1}");
        assert!(parse(&short).is_none());
        let too_big = format!(
            "set {token} {LIMIT} {digest} {set_digest} 1\n{} {} 1 {}",
            "config.x",
            "1".repeat(32),
            "d".repeat(64)
        );
        assert!(parse(&too_big).is_none());
        let bad_open = format!("{header}\n{line1}\n{line2}");
        assert!(parse(&bad_open.replace("open=org.example.app", "open=org.a;id")).is_none());
        assert!(parse(&ticket.replace("set ", "set  ")).is_none());
    }
}
