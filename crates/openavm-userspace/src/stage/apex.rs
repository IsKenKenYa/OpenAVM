//! 固定 Android 17 GSI 的 ext4 APEX。目录布局、文件和摘要来自本机只读核验。
//! 仅用于受限启动实验，载荷摘要不代表已验证 APEX 或 AVB 签名。
use super::*;

pub(super) struct Payload {
    pub(super) package: &'static str,
    pub(super) target: &'static str,
    pub(super) size: u64,
    pub(super) sha256: [u8; 32],
    pub(super) dirs: &'static [&'static str],
    pub(super) files: &'static [&'static str],
    pub(super) links: usize,
    pub(super) max_file: u64,
}

impl Payload {
    pub(super) fn entries(&self) -> usize {
        self.dirs.len() - 1 + self.files.len() + self.links
    }

    pub(super) fn allows_file(&self, path: &str, program: bool) -> bool {
        path.strip_prefix(self.target)
            .is_some_and(|p| self.files.contains(&p) && program == p.starts_with("/bin/"))
    }

    pub(super) fn checked_link(&self, path: &str, target: &[u8]) -> Result<String> {
        match (self.package, path, target) {
            (RUNTIME_APEX, _, _) => payload_link(path, target),
            (
                "/system/apex/com.android.i18n.apex",
                "/lib/libbase.so" | "/lib64/libbase.so" | "/lib/libc++.so" | "/lib64/libc++.so",
                _,
            ) => payload_link(path, target),
            ("/system/apex/com.android.art.apex", "/bin/dalvikvm", b"dalvikvm64") => {
                Ok("dalvikvm64".into())
            }
            ("/system/apex/com.android.art.apex", "/bin/dex2oat", b"dex2oat64") => {
                Ok("dex2oat64".into())
            }
            _ => Err(format!("{} 非预期链接 · {path}", self.package).into()),
        }
    }
}

pub(super) const RUNTIME: Payload = Payload {
    package: RUNTIME_APEX,
    target: PAYLOAD_ROOT,
    size: PAYLOAD_SIZE,
    sha256: PAYLOAD_SHA256,
    dirs: &PAYLOAD_DIRS,
    files: &PAYLOAD_FILES,
    links: PAYLOAD_LINKS,
    max_file: 4 * MIB,
};

pub(super) const EARLY: [Payload; 4] = [
    Payload {
        package: "/system/apex/com.android.os.statsd.apex",
        target: "/openavm-runtime-payload/com.android.os.statsd",
        size: 3_739_648,
        sha256: [
            0xc8, 0xa9, 0xc4, 0xfe, 0x2c, 0x62, 0x2c, 0xe7, 0xe8, 0x3e, 0x0b, 0xff, 0x17, 0x03,
            0x63, 0x02, 0x39, 0x75, 0xb3, 0x1c, 0x11, 0x79, 0x3c, 0x1b, 0x15, 0xa4, 0x20, 0x5e,
            0x85, 0x91, 0xcb, 0xf2,
        ],
        dirs: &[
            "/",
            "/lib64",
            "/lib",
            "/javalib",
            "/etc",
            "/etc/classpaths",
            "/bin",
            "/lost+found",
        ],
        files: &[
            "/apex_manifest.pb",
            "/lib64/libstatssocket.so",
            "/lib64/libstatspull.so",
            "/lib64/libstats_jni.so",
            "/lib/libstatssocket.so",
            "/lib/libstatspull.so",
            "/lib/libstats_jni.so",
            "/javalib/service-statsd.jar",
            "/javalib/framework-statsd.jar",
            "/etc/sdkinfo.pb",
            "/etc/package.map",
            "/etc/init.rc",
            "/etc/flag.val",
            "/etc/flag.map",
            "/etc/flag.info",
            "/etc/classpaths/systemserverclasspath.pb",
            "/etc/classpaths/bootclasspath.pb",
            "/etc/boot-image.prof",
            "/etc/aconfig_flags.pb",
            "/bin/statsd",
        ],
        links: 0,
        max_file: 4 * MIB,
    },
    Payload {
        package: "/system/apex/com.android.sdkext.apex",
        target: "/openavm-runtime-payload/com.android.sdkext",
        size: 1_228_800,
        sha256: [
            0x54, 0x90, 0x24, 0xe4, 0xb6, 0x69, 0xb1, 0xc9, 0xb5, 0xbc, 0x0c, 0xe9, 0xff, 0xbc,
            0x32, 0x0d, 0x6f, 0xdd, 0xd9, 0xa5, 0xe3, 0x0d, 0xb7, 0xa3, 0x4c, 0x42, 0xe2, 0xee,
            0xb1, 0x81, 0x24, 0x35,
        ],
        dirs: &[
            "/",
            "/javalib",
            "/etc",
            "/etc/classpaths",
            "/bin",
            "/lost+found",
        ],
        files: &[
            "/apex_manifest.pb",
            "/javalib/framework-sdkextensions.jar",
            "/etc/sdkinfo.pb",
            "/etc/extensions_db.pb",
            "/etc/derive_sdk.rc",
            "/etc/derive_classpath.rc",
            "/etc/classpaths/bootclasspath.pb",
            "/bin/derive_sdk",
            "/bin/derive_classpath",
        ],
        links: 0,
        max_file: MIB,
    },
    Payload {
        package: "/system/apex/com.android.i18n.apex",
        target: "/openavm-runtime-payload/com.android.i18n",
        size: 42_274_816,
        sha256: [
            0x1e, 0x40, 0x58, 0x90, 0x2f, 0x38, 0x12, 0x06, 0x0f, 0x33, 0x9e, 0xac, 0x4f, 0x6c,
            0x05, 0xed, 0x02, 0x21, 0xdc, 0xf4, 0x0d, 0x78, 0x46, 0xff, 0xf6, 0xd8, 0x92, 0x65,
            0x74, 0xf7, 0x7e, 0xb4,
        ],
        dirs: &[
            "/",
            "/lib64",
            "/lib",
            "/javalib",
            "/etc",
            "/etc/icu",
            "/lost+found",
        ],
        files: &[
            "/apex_manifest.pb",
            "/lib64/libicuuc.so",
            "/lib64/libicui18n.so",
            "/lib64/libicu_jni.so",
            "/lib64/libicu.so",
            "/lib64/libandroidicu.so",
            "/lib/libicuuc.so",
            "/lib/libicui18n.so",
            "/lib/libicu_jni.so",
            "/lib/libicu.so",
            "/lib/libandroidicu.so",
            "/javalib/core-icu4j.jar",
            "/etc/package.map",
            "/etc/icu/icudt78l.dat",
            "/etc/flag.val",
            "/etc/flag.map",
            "/etc/flag.info",
            "/etc/aconfig_flags.pb",
        ],
        links: 4,
        max_file: 32 * MIB,
    },
    Payload {
        package: "/system/apex/com.android.tzdata.apex",
        target: "/openavm-runtime-payload/com.android.tzdata",
        size: 876_544,
        sha256: [
            0x19, 0x55, 0xcf, 0x2a, 0xd1, 0x07, 0x70, 0xfb, 0xac, 0x1c, 0x57, 0xcc, 0x5a, 0xbd,
            0xf9, 0xb7, 0xae, 0xce, 0x9b, 0xa3, 0x08, 0xf3, 0x83, 0x27, 0xd0, 0xad, 0xcc, 0xa5,
            0xc9, 0x28, 0x1b, 0x2a,
        ],
        dirs: &[
            "/",
            "/etc",
            "/etc/tz",
            "/etc/tz/versioned",
            "/etc/tz/versioned/9",
            "/etc/tz/versioned/9/icu",
            "/etc/tz/versioned/8",
            "/etc/tz/versioned/8/icu",
            "/etc/tz/versioned/10",
            "/etc/tz/versioned/10/icu",
            "/lost+found",
        ],
        files: &[
            "/apex_manifest.pb",
            "/etc/tz/versioned/9/tzlookup.xml",
            "/etc/tz/versioned/9/tzdata",
            "/etc/tz/versioned/9/tz_version",
            "/etc/tz/versioned/9/telephonylookup.xml",
            "/etc/tz/versioned/9/icu/zoneinfo64.res",
            "/etc/tz/versioned/9/icu/windowsZones.res",
            "/etc/tz/versioned/9/icu/timezoneTypes.res",
            "/etc/tz/versioned/9/icu/metaZones.res",
            "/etc/tz/versioned/8/tzlookup.xml",
            "/etc/tz/versioned/8/tzdata",
            "/etc/tz/versioned/8/tz_version",
            "/etc/tz/versioned/8/telephonylookup.xml",
            "/etc/tz/versioned/8/icu/zoneinfo64.res",
            "/etc/tz/versioned/8/icu/windowsZones.res",
            "/etc/tz/versioned/8/icu/timezoneTypes.res",
            "/etc/tz/versioned/8/icu/metaZones.res",
            "/etc/tz/versioned/10/tzlookup.xml",
            "/etc/tz/versioned/10/tzdata",
            "/etc/tz/versioned/10/tz_version",
            "/etc/tz/versioned/10/telephonylookup.xml",
            "/etc/tz/versioned/10/icu/zoneinfo64.res",
            "/etc/tz/versioned/10/icu/windowsZones.res",
            "/etc/tz/versioned/10/icu/timezoneTypes.res",
            "/etc/tz/versioned/10/icu/metaZones.res",
            "/etc/tz/tzdata",
            "/etc/tz/tz_version",
        ],
        links: 0,
        max_file: MIB,
    },
];

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_wrong_loop_extent_or_payload_before_reading_ext4() -> Result<()> {
        let payload = [0u8; 4096];
        let archive = |alignment| -> Result<Vec<u8>> {
            let mut writer = zip::ZipWriter::new(Cursor::new(Vec::new()));
            let options = zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Stored)
                .with_alignment(alignment);
            writer.start_file("apex_payload.img", options)?;
            writer.write_all(&payload)?;
            Ok(writer.finish()?.into_inner())
        };
        let aligned = archive(16384)?;
        let misaligned = archive(4096)?;
        let mut spec = Payload {
            size: payload.len() as u64,
            ..RUNTIME
        };
        for (bytes, config, reason) in [
            (&aligned, &RUNTIME, "载荷区间"),
            (&misaligned, &spec, "载荷区间"),
            (&aligned, &spec, "载荷摘要"),
        ] {
            let err = apex_fs(bytes, Some(config))
                .err()
                .ok_or("接受了错误的载荷")?;
            assert!(err.to_string().contains(reason));
        }
        spec.sha256 = Sha256::digest(payload).into();
        let err = apex_fs(&aligned, Some(&spec))
            .err()
            .ok_or("接受了非 ext4 载荷")?;
        assert!(err.to_string().contains("ext4"));
        Ok(())
    }

    #[test]
    fn distinct_bounded_payloads_keep_guest_links_at_the_same_depth() {
        let mut paths = BTreeSet::new();
        for (spec, count) in std::iter::once(&RUNTIME)
            .chain(&EARLY)
            .chain([&art::ART])
            .zip([44, 27, 14, 28, 37, 101])
        {
            assert_eq!(spec.entries(), count);
            assert!(paths.insert(spec.package));
            assert!(paths.insert(spec.target));
            assert_eq!(spec.target.matches('/').count(), 2);
            assert_eq!(spec.dirs.first(), Some(&"/"));
            assert_eq!(spec.size % 4096, 0);
            assert!(spec.size <= 64 * MIB);
            assert!(spec.max_file <= 32 * MIB);
            assert!(spec.files.contains(&"/apex_manifest.pb"));
            let mut names = BTreeSet::new();
            for name in spec.files.iter().chain(spec.dirs) {
                assert!(names.insert(name.to_ascii_lowercase()));
                assert!(!name.contains("..") && !name.contains("//"));
            }
        }
    }

    #[test]
    fn only_stages_declared_files_with_the_expected_modes() {
        for spec in EARLY.iter().chain([&art::ART]) {
            for file in spec.files {
                let path = format!("{}{file}", spec.target);
                let executable = file.starts_with("/bin/");
                assert!(spec.allows_file(&path, executable));
                assert!(!spec.allows_file(&path, !executable));
            }
            for bad in [
                "/bin/sh",
                "/lib64/other.so",
                "/etc/init/action.rc",
                "/../apex_manifest.pb",
                "//apex_manifest.pb",
            ] {
                assert!(!spec.allows_file(&format!("{}{bad}", spec.target), false));
            }
        }
    }

    #[test]
    fn only_allows_the_two_relative_64_bit_art_aliases() -> Result<()> {
        for name in ["dalvikvm", "dex2oat"] {
            let path = format!("/bin/{name}");
            let target = format!("{name}64");
            assert_eq!(art::ART.checked_link(&path, target.as_bytes())?, target);
            for invalid in [
                format!("{name}32"),
                format!("../bin/{name}64"),
                format!("/bin/{name}64"),
            ] {
                assert!(art::ART.checked_link(&path, invalid.as_bytes()).is_err());
            }
            for other in &EARLY {
                assert!(other.checked_link(&path, target.as_bytes()).is_err());
            }
        }
        assert!(
            art::ART
                .checked_link("/lib64/libbase.so", b"/system/lib64/libbase.so")
                .is_err()
        );
        Ok(())
    }
}
