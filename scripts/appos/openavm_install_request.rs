// SPDX-License-Identifier: AGPL-3.0-only
//! No file names or shell fragments in the host request.
pub const LIMIT: u64 = 512 * 1024 * 1024;

pub struct Package<'a> {
    pub token: &'a str,
    pub size: u64,
    pub digest: &'a str,
}

pub fn parse(s: &str) -> Option<Package<'_>> {
    let (token, rest) = s.split_once(' ')?;
    let (length, digest) = rest.split_once(' ')?;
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
    })
}

pub fn install_command(size: u64) -> String {
    // Only a bounded integer can vary. The host also verifies the actual installed file.
    format!("if /system/bin/cmd package install --user 0 -r -S {size} < /vendor/etc/openavm-install.apk; then : < /dev/openavm-install-ok; else : < /dev/openavm-install-error; exit 21; fi")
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
        let cmd = install_command(12);
        assert!(cmd.contains("-S 12 < /vendor/etc/openavm-install.apk"));
        assert!(cmd.ends_with(
            "then : < /dev/openavm-install-ok; else : < /dev/openavm-install-error; exit 21; fi"
        ));
        assert!(!cmd.contains("activity start"));
        assert!(!cmd.contains(" -g "));
    }
}
