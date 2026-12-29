//! ART 的外层 CAPEX 由 Android java.util.zip 解压。这里只接受已核对的固定输入。
//! 第二步与第一步共享 288 MiB Debug 上限，不给常规暂存流程增加空间。
use super::*;

pub(super) const CAPEX: &str = "/openavm-art.capex";
const CAPEX_SOURCE: &str = "/system/apex/com.android.art.capex";
const CAPEX_BYTES: u64 = 21_704_704;
const CAPEX_HASH: [u8; 32] = [
    0x36, 0x91, 0xc5, 0x1d, 0xf3, 0x20, 0x74, 0x53, 0xa6, 0x5c, 0x5a, 0xb8, 0xc3, 0xb3, 0x36, 0xa8,
    0xfd, 0x9c, 0xed, 0xfb, 0x73, 0x2b, 0x48, 0xab, 0x09, 0xde, 0x9c, 0xb9, 0xfa, 0xe4, 0xfe, 0x80,
];
const PACKAGE_BYTES: u64 = 46_620_672;
const PACKAGE_HASH: [u8; 32] = [
    0xa6, 0xf5, 0xb6, 0xc5, 0xd1, 0x4c, 0xdb, 0x3b, 0xfc, 0xda, 0x94, 0x6b, 0xc1, 0x9a, 0xe4, 0x85,
    0xda, 0x49, 0x4c, 0xc3, 0xb0, 0x1d, 0xd4, 0xbc, 0xf8, 0x59, 0x7b, 0x0c, 0xe8, 0xa9, 0x75, 0xdc,
];
const MAX_TREE: u64 = 50 * MIB;
pub(super) const FIRST_STAGE_LIMIT: u64 = 288 * MIB - PACKAGE_BYTES - MAX_TREE;

pub(super) const ART: apex::Payload = apex::Payload {
    package: "/system/apex/com.android.art.apex",
    target: "/openavm-runtime-payload/com.android.art",
    size: 46_432_256,
    sha256: [
        0xb3, 0x8d, 0x34, 0x60, 0x56, 0xd6, 0xd9, 0x71, 0x32, 0xf3, 0xf3, 0x1a, 0x27, 0x9e, 0x56,
        0x97, 0x2a, 0x4b, 0x17, 0xf6, 0x29, 0xef, 0x38, 0xb2, 0xd5, 0xcf, 0xc2, 0x6c, 0xc6, 0xb7,
        0x6b, 0x62,
    ],
    dirs: &[
        "/",
        "/lib64",
        "/lib",
        "/javalib",
        "/etc",
        "/etc/compatconfig",
        "/etc/classpaths",
        "/bin",
        "/lost+found",
    ],
    files: &[
        "/apex_manifest.pb",
        "/lib64/libunwindstack.so",
        "/lib64/libsigchain.so",
        "/lib64/libprofile.so",
        "/lib64/libperfetto_hprof.so",
        "/lib64/libopenjdkjvmti.so",
        "/lib64/libopenjdkjvm.so",
        "/lib64/libopenjdk.so",
        "/lib64/libnpt.so",
        "/lib64/libnativeloader.so",
        "/lib64/libnativehelper.so",
        "/lib64/libnativebridge.so",
        "/lib64/liblzma.so",
        "/lib64/liblz4.so",
        "/lib64/libjdwp.so",
        "/lib64/libjavacore.so",
        "/lib64/libexpat.so",
        "/lib64/libdt_socket.so",
        "/lib64/libdt_fd_forward.so",
        "/lib64/libdexfile.so",
        "/lib64/libc++.so",
        "/lib64/libbase.so",
        "/lib64/libarttools.so",
        "/lib64/libartservice.so",
        "/lib64/libartpalette.so",
        "/lib64/libartbase.so",
        "/lib64/libart.so",
        "/lib64/libart-disassembler.so",
        "/lib64/libandroidio.so",
        "/lib64/libadbconnection.so",
        "/lib/libunwindstack.so",
        "/lib/libsigchain.so",
        "/lib/libprofile.so",
        "/lib/libperfetto_hprof.so",
        "/lib/libopenjdkjvmti.so",
        "/lib/libopenjdkjvm.so",
        "/lib/libopenjdk.so",
        "/lib/libnpt.so",
        "/lib/libnativeloader.so",
        "/lib/libnativehelper.so",
        "/lib/libnativebridge.so",
        "/lib/liblzma.so",
        "/lib/liblz4.so",
        "/lib/libjdwp.so",
        "/lib/libjavacore.so",
        "/lib/libexpat.so",
        "/lib/libdt_socket.so",
        "/lib/libdt_fd_forward.so",
        "/lib/libdexfile.so",
        "/lib/libc++.so",
        "/lib/libbase.so",
        "/lib/libartpalette.so",
        "/lib/libartbase.so",
        "/lib/libart.so",
        "/lib/libart-disassembler.so",
        "/lib/libandroidio.so",
        "/lib/libadbconnection.so",
        "/javalib/service-art.jar.prof",
        "/javalib/service-art.jar",
        "/javalib/okhttp.jar",
        "/javalib/core-oj.jar",
        "/javalib/core-libart.jar",
        "/javalib/bouncycastle.jar",
        "/javalib/apache-xml.jar",
        "/etc/sdkinfo.pb",
        "/etc/package.map",
        "/etc/linker.config.pb",
        "/etc/init.rc",
        "/etc/flag.val",
        "/etc/flag.map",
        "/etc/flag.info",
        "/etc/dirty-image-objects",
        "/etc/compatconfig/libcore-platform-compat-config.xml",
        "/etc/classpaths/systemserverclasspath.pb",
        "/etc/classpaths/bootclasspath.pb",
        "/etc/boot-image.prof",
        "/etc/aconfig_flags.pb",
        "/bin/profman",
        "/bin/odrefresh",
        "/bin/oatdump",
        "/bin/dexoptanalyzer",
        "/bin/dexopt_chroot_setup",
        "/bin/dexlist",
        "/bin/dexdump",
        "/bin/dex2oat64",
        "/bin/dex2oat32",
        "/bin/dalvikvm64",
        "/bin/dalvikvm32",
        "/bin/artd",
        "/bin/art_exec",
        "/bin/art_boot",
    ],
    links: 2,
    max_file: 16 * MIB,
};

pub(super) fn stage_capex(root: &mut Root<'_>, image: &Ext4) -> Result<()> {
    let archive = read_file(image, CAPEX_SOURCE, CAPEX_BYTES)?;
    if archive.len() as u64 != CAPEX_BYTES || Sha256::digest(&archive)[..] != CAPEX_HASH {
        return Err("ART CAPEX 与固定 GSI 不符".into());
    }
    root.write(CAPEX, &archive, false)
}

fn checked_apex(directory: &Path) -> Result<Vec<u8>> {
    for dir in [
        directory.to_owned(),
        directory.join("system"),
        directory.join("system/apex"),
        directory.join("openavm-runtime-payload"),
    ] {
        if !fs::symlink_metadata(dir)?.is_dir() {
            return Err("ART 暂存目录不是普通目录".into());
        }
    }
    let path = directory.join(ART.package.trim_start_matches('/'));
    let before = fs::symlink_metadata(&path)?;
    if !before.is_file() || !before.permissions().readonly() || before.len() != PACKAGE_BYTES {
        return Err("ART APEX 需要长度匹配的只读普通文件".into());
    }
    let input = File::open(&path)?;
    let opened = input.metadata()?;
    if !opened.is_file() || !opened.permissions().readonly() || opened.len() != PACKAGE_BYTES {
        return Err("ART APEX 打开时发生变化".into());
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if before.dev() != opened.dev()
            || before.ino() != opened.ino()
            || opened.nlink() != 1
            || opened.uid() != fs::symlink_metadata(directory)?.uid()
        {
            return Err("ART APEX 身份不符或存在额外链接".into());
        }
    }
    let mut data = Vec::with_capacity(PACKAGE_BYTES as usize);
    input.take(PACKAGE_BYTES + 1).read_to_end(&mut data)?;
    if data.len() as u64 != PACKAGE_BYTES || Sha256::digest(&data)[..] != PACKAGE_HASH {
        return Err("ART APEX 摘要与固定样本不符".into());
    }
    Ok(data)
}

/// 在 Debug 暂存后、任何 Guest 程序启动前调用一次。整个过程由调用方独占本轮私有目录。
/// 宿主仅将 original_apex 解压到 system/apex/com.android.art.apex 并封为只读。
/// 失败后调用方必须丢弃整个暂存目录，禁止使用部分文件。
pub fn stage_art(directory: &Path) -> Result<()> {
    let package = checked_apex(directory)?;
    let image = apex_fs(&package, Some(&ART))?;
    drop(package);
    let mut root = Root {
        path: directory,
        bytes: 0,
        limit: MAX_TREE,
    };
    root.stage_payload(&image, &ART)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn art_requires_a_fresh_tree_and_a_readonly_package() -> Result<()> {
        let dir = std::env::temp_dir().join(format!("openavm-art-{}", std::process::id()));
        private_dir(&dir)?;
        assert!(stage_art(&dir).is_err());
        let package = dir.join("system/apex/com.android.art.apex");
        fs::create_dir_all(dir.join("system/apex"))?;
        private_dir(&dir.join("openavm-runtime-payload"))?;
        File::create_new(&package)?.set_len(PACKAGE_BYTES)?;
        assert!(stage_art(&dir).is_err());
        fs::remove_file(&package)?;
        fs::create_dir(&package)?;
        assert!(stage_art(&dir).is_err());
        fs::remove_dir(&package)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::{PermissionsExt, symlink};
            let other = dir.join("other");
            let file = File::create_new(&other)?;
            file.set_len(PACKAGE_BYTES)?;
            file.set_permissions(fs::Permissions::from_mode(0o400))?;
            symlink(&other, &package)?;
            assert!(stage_art(&dir).is_err());
            fs::remove_file(&package)?;
            fs::hard_link(&other, &package)?;
            assert!(stage_art(&dir).is_err());
            fs::remove_file(&package)?;
            fs::remove_file(other)?;
        }
        assert!(!dir.join(ART.target.trim_start_matches('/')).exists());
        for path in ["openavm-runtime-payload", "system/apex", "system", ""] {
            fs::remove_dir(dir.join(path))?;
        }
        Ok(())
    }

    #[test]
    fn debug_budget_reserves_the_entire_second_stage() {
        assert_eq!(FIRST_STAGE_LIMIT + PACKAGE_BYTES + MAX_TREE, 288 * MIB);
        let mut root = Root {
            path: Path::new("."),
            bytes: 0,
            limit: FIRST_STAGE_LIMIT,
        };
        assert!(root.account_bytes(FIRST_STAGE_LIMIT as usize).is_ok());
        assert!(root.account_bytes(1).is_err());
    }
}
