// SPDX-License-Identifier: AGPL-3.0-only
//! No file names or shell fragments in the host request.
pub const LIMIT: u64 = 512 * 1024 * 1024;
const OPEN: &str = " open=";
const MAX_PACKAGE: usize = 223;
pub const MAX_TICKET: u64 = (107 + OPEN.len() + MAX_PACKAGE) as u64;
pub const CMDLINE_MAX: usize = 512;

pub struct Package<'a> {
    pub token: &'a str,
    pub size: u64,
    pub digest: &'a str,
    open: Option<&'a str>,
}

pub fn parse(s: &str) -> Option<Package<'_>> {
    let (token, rest) = s.split_once(' ')?;
    let (length, tail) = rest.split_once(' ')?;
    let (digest, open) = match tail.split_once(OPEN) {
        Some((digest, name)) => {
            // Mirror the host's apkName grammar. No components, options or shell syntax.
            if name.len() > MAX_PACKAGE
                || !name.contains('.')
                || !name.split('.').all(|part| {
                    let mut bytes = part.bytes();
                    bytes.next().is_some_and(|c| c.is_ascii_alphabetic())
                        && bytes.all(|c| c.is_ascii_alphanumeric() || c == b'_')
                })
            {
                return None;
            }
            (digest, Some(name))
        }
        None => (tail, None),
    };
    let hex = |c| matches!(c, b'0'..=b'9' | b'a'..=b'f');
    if token.len() != 32
        || digest.len() != 64
        || !token.bytes().all(hex)
        || !digest.bytes().all(hex)
        || length.len() > 9
        || length.starts_with('0')
        || !length.bytes().all(|c| c.is_ascii_digit())
    {
        return None;
    }
    let size = length.parse().ok()?;
    (1..=LIMIT).contains(&size).then_some(Package {
        token,
        size,
        digest,
        open,
    })
}

impl Package<'_> {
    pub fn command(&self) -> String {
        let size = self.size;
        // Each argument is one validated init token, never shell source.
        let mut cmd = format!("/system/bin/sh /vendor/etc/openavm-install.sh {size}");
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
            assert_eq!(
                (p.token, p.size, p.digest),
                (token.as_str(), length, digest.as_str())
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
        assert_eq!(ticket.len() as u64, MAX_TICKET);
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
}
