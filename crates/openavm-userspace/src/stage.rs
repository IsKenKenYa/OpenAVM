use super::*;
use sha2::{Digest, Sha256};
use std::{collections::BTreeMap, fs, io::Write};

mod apex;
mod art;
pub use art::stage_art;

// 解释器本身不是沙箱。只为本轮逐项核对过的公开测试 GSI 启用外部进程。
// 这项限制只识别样本，不验证来源；其他镜像仍可在隔离进程完成只读检查。
const TEST_GSI: &str = "2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554";
const TOYBOX: &str = "/system/bin/toybox";
const GETPROP: &str = "/system/bin/getprop";
const SECILC: &str = "/system/bin/secilc";
const VENDOR_LEVEL: &str = include_str!("../../../guest-vendor/etc/selinux/plat_sepolicy_vers.txt");
const VENDOR_LEVEL_PATH: &str = "/vendor/etc/selinux/plat_sepolicy_vers.txt";
const VENDOR_PROPS: &str = "/vendor/build.prop";
// The diagnostic Guest has no /dev/ashmem. Let the original GSI libcutils
// create sealed regions through arm64emu-user's memfd implementation.
// Only Guest init has permission to set use_memfd_prop, not vendor_init.
const GUEST_MEMFD_RC: &str = "/system/etc/init/openavm-memfd.rc";
const GUEST_MEMFD_CONFIG: &[u8] = b"on early-init\n    setprop sys.use_memfd true\n";
const VENDOR_VINTF: &str = "/vendor/etc/vintf/manifest.xml";
// 后端 B 与 guest-vendor 使用相同的目标版本，尚未运行其中的设备 HAL。
// 向 libvintf 提供空设备清单，禁止导入宿主声明或预告尚未提供的服务。
const GUEST_DEVICE_MANIFEST: &[u8] =
    b"<manifest version=\"9.0\" type=\"device\" target-level=\"202504\"/>\n";
const FRAMEWORK_VINTF: [&str; 4] = [
    "/system/etc/vintf/manifest.xml",
    "/system_ext/etc/vintf/manifest.xml",
    "/system/etc/vintf/manifest/android.system.keystore2-service.xml",
    "/system/etc/vintf/manifest/android.system.vold-service.xml",
];
// 仅提供 ARM64 Guest。否则通用镜像会从 system 回退到未实现的 32 位 ABI。
const ARM64_PROPS: &[u8] = b"ro.zygote=zygote64\n\
ro.vendor.product.cpu.abilist=arm64-v8a\n\
ro.vendor.product.cpu.abilist64=arm64-v8a\n\
ro.vendor.product.cpu.abilist32=\n";
// The virtual vendor has no published patch level. Report this explicitly as
// empty for the debug Guest instead of copying a date from the host or GSI.
fn vendor_properties(debug: bool) -> Vec<u8> {
    let mut props = ARM64_PROPS.to_vec();
    if debug {
        props.extend_from_slice(b"ro.vendor.build.security_patch=\n");
        // The pinned GSI ships the system ANGLE implementation. Keep the
        // original Zygote EGL preload enabled and use only Guest libraries.
        props.extend_from_slice(b"ro.hardware.egl=angle\n");
        // AndroidRuntime falls back to -Xmx16m on this unmodified GSI.
        // Debug Guest only. Use the AOSP 2 GiB phone heap policy (see
        // THIRD_PARTY.md), independent of the host's ART settings.
        props.extend_from_slice(
            b"dalvik.vm.heapstartsize=8m\n\
dalvik.vm.heapgrowthlimit=192m\n\
dalvik.vm.heapsize=512m\n\
dalvik.vm.heaptargetutilization=0.75\n\
dalvik.vm.heapminfree=512k\n\
dalvik.vm.heapmaxfree=8m\n",
        );
    }
    props
}
const SERVICE_MANAGER: &str = "/system/bin/servicemanager";
const CASEFOLDING_REMOVER: &str = "/system/bin/casefolding_remover";
const APEXD: &str = "/system/bin/apexd";
const APEXD_RC: &str = "/system/etc/init/apexd.rc";
const GUEST_APEXD_RC: &str = "/system/etc/init/openavm-apexd.rc";
// 仅让固定 GSI 的 init 按原有动作显式启动这三个 Guest 服务。保留原始身份、
// 虚拟 capabilities、disabled 和 oneshot，不导入重启或调试动作。
const GUEST_APEXD_SERVICES: &str = "service apexd /system/bin/apexd
    interface aidl apexservice
    class core
    user root
    group system
    oneshot
    disabled
    capabilities CHOWN DAC_OVERRIDE DAC_READ_SEARCH FOWNER SYS_ADMIN MKNOD

service apexd-bootstrap /system/bin/apexd --bootstrap
    user root
    group system
    oneshot
    disabled
    capabilities SYS_ADMIN MKNOD

service apexd-snapshotde /system/bin/apexd --snapshotde
    user root
    group system
    oneshot
    disabled
    capabilities CHOWN DAC_OVERRIDE DAC_READ_SEARCH FOWNER
";
const KEYSTORE2: &str = "/system/bin/keystore2";
const KEYSTORE2_RC: &str = "/system/etc/init/keystore2.rc";
const GUEST_KEYSTORE2_RC: &str = "/system/etc/init/openavm-keystore2.rc";
const KEYSTORE2_CONTEXTS: [&str; 3] = [
    "/system/etc/selinux/plat_keystore2_key_contexts",
    "/system_ext/etc/selinux/system_ext_keystore2_key_contexts",
    "/product/etc/selinux/product_keystore2_key_contexts",
];
// keystore2 → libsqlite → libandroidicu。保持 i18n 的链接器命名空间，
// 不在 /system/lib64 创建私有 APEX 库的副本。
const I18N_APEX: &str = "/system/apex/com.android.i18n.apex";
const I18N_LIBRARIES: [&str; 3] = ["libandroidicu.so", "libicuuc.so", "libicui18n.so"];
// 固定样本在 late-fs 启动 early_hal，稍后由 post-fs-data 创建数据库目录。
// 只显式启动一次，不能等到 init 已在同一动作中等待模块摘要后再排队。
const GUEST_KEYSTORE2_SERVICE: &str = "service keystore2 /system/bin/keystore2 /data/misc/keystore
    class early_hal
    user keystore
    group keystore readproc log reserved_disk
    disabled
    oneshot

on late-fs
    start keystore2
";
const UEVENTD: &str = "/system/bin/ueventd";
const FILE_CONTEXTS: &str = "/system/etc/selinux/plat_file_contexts";
const LINKER: &str = "/system/bin/linker64";
const LINKERCONFIG: &str = "/apex/com.android.runtime/bin/linkerconfig";
const PAYLOAD_LINKERCONFIG: &str = "/openavm-runtime-payload/content/bin/linkerconfig";
const LINKERCONFIG_LABEL: &str = "u:object_r:linkerconfig_exec:s0";
// ext4-view 1.0.0 不提供 inode xattr。仅允许固定测试镜像的这个 Runtime
// 程序沿用经核对的系统规则，不推断其他 APEX 文件的安全标签。
const LINKERCONFIG_RULE: &str = "/system/bin/linkerconfig";
const LINKERCONFIG_SHA256: [u8; 32] = [
    0x95, 0x44, 0x7c, 0x5c, 0x96, 0x1f, 0x5e, 0x63, 0x00, 0x5e, 0xb8, 0x21, 0xf1, 0xb3, 0x9f, 0x40,
    0xa7, 0x91, 0xb9, 0xfb, 0x06, 0x69, 0xd5, 0xe0, 0x32, 0xb0, 0x11, 0xd8, 0x35, 0x2d, 0x34, 0x94,
];
const EXEC_LABELS: [(&str, &str); 4] = [
    (INIT, "u:object_r:init_exec:s0"),
    (SERVICE_MANAGER, "u:object_r:servicemanager_exec:s0"),
    (
        CASEFOLDING_REMOVER,
        "u:object_r:casefolding_remover_exec:s0",
    ),
    (LINKERCONFIG, LINKERCONFIG_LABEL),
];
const RUNTIME_CONFIG: &str = "/apex/com.android.runtime/etc/linker.config.pb";
const RUNTIME_MANIFEST: &str = "/apex/com.android.runtime/apex_manifest.pb";
// 与 /apex/com.android.runtime@1 同深度，保证两处看到的相对链接均止于私有根目录。
const PAYLOAD_ROOT: &str = "/openavm-runtime-payload/content";
const PAYLOAD_OFFSET: u64 = 16_384;
const PAYLOAD_SIZE: u64 = 13_328_384;
const PAYLOAD_SHA256: [u8; 32] = [
    0xdb, 0x49, 0xcc, 0x44, 0xb8, 0x3f, 0x49, 0x26, 0x2d, 0x66, 0x76, 0xfc, 0x93, 0x21, 0x31, 0x48,
    0x9b, 0x6d, 0xbd, 0x6a, 0xd1, 0xb5, 0xc3, 0x0b, 0xbe, 0xaa, 0x5c, 0xbd, 0xa4, 0xb5, 0x8c, 0x46,
];
const PAYLOAD_DIRS: [&str; 9] = [
    "/",
    "/bin",
    "/etc",
    "/lib",
    "/lib/bionic",
    "/lib64",
    "/lib64/bionic",
    "/lib64/bionic/hwasan",
    "/lost+found",
];
const PAYLOAD_FILES: [&str; 21] = [
    "/apex_manifest.pb",
    "/etc/linker.config.pb",
    "/bin/linker",
    "/bin/linker64",
    "/bin/linkerconfig",
    "/bin/crash_dump32",
    "/bin/crash_dump64",
    "/lib/libc_malloc_hooks.so",
    "/lib/libc_malloc_debug.so",
    "/lib/bionic/libc.so",
    "/lib/bionic/libdl.so",
    "/lib/bionic/libdl_android.so",
    "/lib/bionic/libm.so",
    "/lib64/libc_malloc_hooks.so",
    "/lib64/libc_malloc_debug.so",
    "/lib64/bionic/libc.so",
    "/lib64/bionic/libdl.so",
    "/lib64/bionic/libdl_android.so",
    "/lib64/bionic/libm.so",
    "/lib64/bionic/hwasan/libc.so",
    "/lib64/bionic/libclang_rt.hwasan-aarch64-android.so",
];
const PAYLOAD_LINKS: usize = 15;
const PAYLOAD_SYSTEM_LIBS: [&str; 6] = [
    "ld-android.so",
    "libbase.so",
    "libc++.so",
    "liblzma.so",
    "libprocinfo.so",
    "libunwindstack.so",
];

#[derive(Debug, Serialize)]
pub struct StageReport {
    pub libraries: usize,
    pub bytes: u64,
    pub prop_sha256: String,
    pub system_fingerprint: String,
}

fn verify(file: &mut File) -> Result<()> {
    file.rewind()?;
    let hash: String = stream_digest::FileDigest::new()
        .sha256(file)?
        .iter()
        .map(|v| format!("{v:02x}"))
        .collect();
    if hash != TEST_GSI {
        return Err("此镜像未列入可执行测试清单，仅提供隔离检查".into());
    }
    Ok(())
}

fn apex_fs(data: &[u8], spec: Option<&apex::Payload>) -> Result<Ext4> {
    let mut zip = zip::ZipArchive::new(Cursor::new(data))?;
    let member = zip.by_name("apex_payload.img")?;
    let size = member.size();
    if !(2048..=64 * MIB).contains(&size) || member.compression() != zip::CompressionMethod::Stored
    {
        return Err("仅支持未压缩的小型 ext4 APEX 载荷".into());
    }
    if let Some(spec) = spec
        && (member.data_start() != Some(PAYLOAD_OFFSET)
            || size != spec.size
            || member.compressed_size() != size
            || member.encrypted())
    {
        return Err(format!("{} 载荷区间与固定样本不符", spec.package).into());
    }
    let mut data = Vec::with_capacity(size as usize);
    member.take(size + 1).read_to_end(&mut data)?;
    if data.len() as u64 != size {
        return Err("APEX 载荷长度不符".into());
    }
    if let Some(spec) = spec
        && Sha256::digest(&data)[..] != spec.sha256
    {
        return Err(format!("{} 载荷摘要与固定样本不符", spec.package).into());
    }
    let sb = data[1024..2048].try_into()?;
    check_budget(sb, size)?;
    Ok(Ext4::load(Box::new(data))?)
}

struct Root<'a> {
    path: &'a Path,
    bytes: u64,
    limit: u64,
}

fn exec_labels(include_apexd: bool) -> impl Iterator<Item = (&'static str, &'static str)> {
    EXEC_LABELS
        .into_iter()
        .chain(include_apexd.then_some((APEXD, "u:object_r:apexd_exec:s0")))
        .chain(include_apexd.then_some((KEYSTORE2, "u:object_r:keystore_exec:s0")))
        // 挂载后使用载荷副本，其 inode 与预置的启动副本不同。
        .chain(include_apexd.then_some((PAYLOAD_LINKERCONFIG, LINKERCONFIG_LABEL)))
}

// 固定样本中这些程序都有唯一的字面规则。其他路径、正则和继承不能用此方式推断。
fn check_exec_labels(contexts: &str, include_apexd: bool) -> Result<()> {
    for (path, expected) in exec_labels(include_apexd) {
        let rule_path = if matches!(path, LINKERCONFIG | PAYLOAD_LINKERCONFIG) {
            LINKERCONFIG_RULE
        } else {
            path
        };
        let mut rules = contexts.lines().filter_map(|line| {
            let mut fields = line.split_ascii_whitespace();
            (fields.next() == Some(rule_path)).then_some(fields)
        });
        if !rules
            .next()
            .is_some_and(|mut rule| rule.next() == Some(expected) && rule.next().is_none())
            || rules.next().is_some()
        {
            return Err(format!("{rule_path} 的 Guest 标签与固定规则不符").into());
        }
    }
    Ok(())
}

// 仅允许镜像内这些服务按原有读、执行权限在 Guest 降权后启动。
fn is_unprivileged_service(path: &str) -> bool {
    matches!(path, SERVICE_MANAGER | CASEFOLDING_REMOVER | KEYSTORE2)
}

fn service_rules(rc: &str) -> impl Iterator<Item = &str> {
    rc.lines()
        .map(|line| line.split_once('#').map_or(line, |(rule, _)| rule).trim())
        .filter(|line| !line.is_empty())
}

fn payload_link(path: &str, target: &[u8]) -> Result<String> {
    let expected = match path {
        "/bin/linker_asan" => "linker",
        "/bin/linker_asan64" | "/bin/linker_hwasan64" => "linker64",
        _ => {
            let name = path
                .strip_prefix("/lib/")
                .or_else(|| path.strip_prefix("/lib64/"));
            if !name.is_some_and(|lib| PAYLOAD_SYSTEM_LIBS.contains(&lib))
                || target != format!("/system{path}").as_bytes()
            {
                return Err("Runtime APEX 库链接不在固定清单内".into());
            }
            return Ok(format!("../../../system{path}"));
        }
    };
    if target != expected.as_bytes() {
        return Err("Runtime APEX linker 别名目标不符".into());
    }
    Ok(expected.into())
}

fn private_dir(path: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        // 目录可由宿主删除，Guest 端由只读挂载限制目录操作。
        fs::DirBuilder::new().mode(0o700).create(path)?;
    }
    #[cfg(not(unix))]
    fs::create_dir(path)?;
    Ok(())
}

impl Root<'_> {
    fn stage_apexd_services(&mut self, rc: &str) -> Result<()> {
        // 仅前两个上游服务带有 reboot_on_failure。snapshotde 由 post-fs-data
        // 同步执行，不挂载 APEX，也不应引入任何重启动作。绝不透传输入行。
        let (services, _) = rc
            .split_once("\non property:apexd.debug.lsof=*\n")
            .ok_or("apexd.rc 缺少预期调试动作边界")?;
        let boundary = services
            .find("\nservice apexd-snapshotde ")
            .ok_or("apexd.rc 缺少预期服务边界")?;
        let (early, snapshot) = services.split_at(boundary);
        let actual = service_rules(early)
            .filter(|line| !line.starts_with("reboot_on_failure "))
            .chain(service_rules(snapshot));
        if !actual.eq(service_rules(GUEST_APEXD_SERVICES)) {
            return Err("apexd.rc 的服务声明与固定样本不符".into());
        }
        self.write(GUEST_APEXD_RC, GUEST_APEXD_SERVICES.as_bytes(), false)
    }

    fn stage_keystore2_service(&mut self, rc: &str) -> Result<()> {
        // 核实上游声明，但不导入宿主不支持的调度、资源上限和崩溃重启策略。
        let expected = service_rules(GUEST_KEYSTORE2_SERVICE)
            .take_while(|line| *line != "disabled")
            .chain([
                "task_profiles ProcessCapacityHigh",
                "rlimit memlock unlimited unlimited",
                "critical window=0",
            ]);
        if !service_rules(rc).eq(expected) {
            return Err("keystore2.rc 的服务声明与固定样本不符".into());
        }
        self.write(
            GUEST_KEYSTORE2_RC,
            GUEST_KEYSTORE2_SERVICE.as_bytes(),
            false,
        )
    }

    #[cfg(unix)]
    fn write_exec_labels(&mut self, include_apexd: bool) -> Result<()> {
        use std::os::unix::fs::MetadataExt;
        // 沿用 scripts/userspace/openavm_labels.h 的私有 inode 索引。只在全新目录写入。
        for (path, label) in exec_labels(include_apexd) {
            let st = fs::symlink_metadata(self.path.join(path.trim_start_matches('/')))?;
            if !st.is_file() || st.nlink() != 1 {
                return Err("无效的 Guest 程序文件".into());
            }
            let name = format!(".label-{:x}-{:x}", st.dev(), st.ino());
            let mut file = File::create_new(self.path.join(name))?;
            file.write_all(label.as_bytes())?;
            file.write_all(&[0])?;
            self.account_bytes(label.len() + 1)?;
        }
        Ok(())
    }

    // 样本的 ueventd 是 init 的同目录别名。只重建这一条，不复制镜像提供的任意链接。
    fn link_ueventd(&self, target: &[u8]) -> Result<()> {
        if target != b"init" {
            return Err("ueventd 未指向同目录的 init".into());
        }
        let bin = self.path.join("system/bin");
        if !fs::symlink_metadata(bin.join("init"))?.is_file() {
            return Err("暂存的 init 不是普通文件".into());
        }
        #[cfg(unix)]
        std::os::unix::fs::symlink("init", bin.join("ueventd"))?;
        // Windows 的离线准备检查不依赖符号链接权限，仍须保持同一文件身份。
        #[cfg(not(unix))]
        fs::hard_link(bin.join("init"), bin.join("ueventd"))?;
        Ok(())
    }

    fn stage_payload(&mut self, image: &Ext4, spec: &apex::Payload) -> Result<()> {
        let base = self.path.join(spec.target.trim_start_matches('/'));
        let mut entries = BTreeSet::new();
        let mut links = Vec::new();
        for &dir in spec.dirs {
            let meta = image.symlink_metadata(dir)?;
            let owner = match dir {
                "/" => (0o755, 1000, 1000),
                "/lost+found" => (0o700, 0, 0),
                _ => (0o755, 0, 2000),
            };
            if !meta.is_dir() || (meta.mode(), meta.uid(), meta.gid()) != owner {
                return Err(format!("{} 目录类型或权限不符 · {dir}", spec.package).into());
            }
            private_dir(&base.join(dir.trim_start_matches('/')))?;
            for (i, entry) in image.read_dir(dir)?.enumerate() {
                if i >= spec.entries() + 2 {
                    return Err("APEX 目录条目超限".into());
                }
                let entry = entry?;
                let name = entry.file_name();
                let name = name.as_str()?;
                if matches!(name, "." | "..") {
                    continue;
                }
                let path = format!("{}/{name}", dir.trim_end_matches('/'));
                if !entries.insert(path.clone()) || entries.len() > spec.entries() {
                    return Err("APEX 路径重复或超限".into());
                }
                if spec.dirs.contains(&path.as_str()) {
                    continue;
                }
                let meta = image.symlink_metadata(path.as_str())?;
                let program = dir == "/bin";
                let owner = if program {
                    (0o755, 0, 2000)
                } else {
                    (0o644, 1000, 1000)
                };
                if (meta.mode(), meta.uid(), meta.gid()) != owner {
                    return Err(format!("{} 文件权限不符 · {path}", spec.package).into());
                }
                if meta.is_symlink() {
                    if links.len() >= spec.links || spec.files.contains(&path.as_str()) {
                        return Err(format!("{} 非预期链接 · {path}", spec.package).into());
                    }
                    let raw = image.read_link(path.as_str())?;
                    let target = spec.checked_link(&path, raw.as_ref())?;
                    links.push((base.join(path.trim_start_matches('/')), target));
                } else if meta.file_type().is_regular_file() && spec.files.contains(&path.as_str())
                {
                    let data = read_file(image, &path, spec.max_file)?;
                    self.write(&format!("{}{path}", spec.target), &data, program)?;
                } else {
                    return Err(format!("{} 文件不在固定清单内 · {path}", spec.package).into());
                }
            }
        }
        if entries.len() != spec.entries() || links.len() != spec.links {
            return Err(format!("{} 文件清单不完整", spec.package).into());
        }
        // 所有目录和普通文件就绪后才建立链接。Windows 离线审查只写入相对目标文本。
        for (dest, target) in links {
            self.account_bytes(target.len())?;
            #[cfg(unix)]
            std::os::unix::fs::symlink(&target, dest)?;
            #[cfg(not(unix))]
            File::create_new(dest)?.write_all(target.as_bytes())?;
        }
        Ok(())
    }

    fn account_bytes(&mut self, size: usize) -> Result<()> {
        self.bytes = self
            .bytes
            .checked_add(size as u64)
            .ok_or("启动文件长度溢出")?;
        if self.bytes > self.limit {
            return Err(format!("启动文件超过本阶段 {} 字节预算", self.limit).into());
        }
        Ok(())
    }

    fn write(&mut self, path: &str, data: &[u8], program: bool) -> Result<()> {
        if (path == VENDOR_VINTF && (program || data != GUEST_DEVICE_MANIFEST))
            || (path.starts_with("/system/etc/vintf/")
                || path.starts_with("/system_ext/etc/vintf/"))
                && (program || !FRAMEWORK_VINTF.contains(&path))
        {
            return Err("仅允许只读的 Guest VINTF 清单".into());
        }
        if matches!(path, APEXD_RC | KEYSTORE2_RC)
            || (path == GUEST_MEMFD_RC && (program || data != GUEST_MEMFD_CONFIG))
            || (path == art::CAPEX && program)
            || (path == GUEST_APEXD_RC && (program || data != GUEST_APEXD_SERVICES.as_bytes()))
            || (path == GUEST_KEYSTORE2_RC
                && (program || data != GUEST_KEYSTORE2_SERVICE.as_bytes()))
            || (path.starts_with("/system/apex/")
                && (program
                    || (path != RUNTIME_APEX
                        && !apex::EARLY.iter().any(|spec| spec.package == path))))
        {
            return Err("只允许受限的 Guest 服务声明及只读 APEX 输入".into());
        }
        if matches!(path, LINKERCONFIG | PAYLOAD_LINKERCONFIG)
            && (!program || Sha256::digest(data)[..] != LINKERCONFIG_SHA256)
        {
            return Err("Runtime linkerconfig 程序摘要与固定样本不符".into());
        }
        self.account_bytes(data.len())?;
        let name = path.strip_prefix('/').ok_or("只允许绝对 Guest 路径")?;
        let payload_file = apex::RUNTIME.allows_file(path, program)
            || art::ART.allows_file(path, program)
            || apex::EARLY
                .iter()
                .any(|spec| spec.allows_file(path, program));
        if !matches!(
            path,
            VENDOR_LEVEL_PATH
                | VENDOR_PROPS
                | VENDOR_VINTF
                | LINKERCONFIG
                | RUNTIME_CONFIG
                | RUNTIME_MANIFEST
                | art::CAPEX
        ) && !payload_file
            && !KEYSTORE2_CONTEXTS.contains(&path)
            && !FRAMEWORK_VINTF.contains(&path)
            && !name.starts_with("system/")
            && !matches!(
                name,
                "system_ext/etc/selinux/system_ext_property_contexts"
                    | "product/etc/selinux/product_property_contexts"
                    | "system_ext/etc/selinux/system_ext_sepolicy.cil"
                    | "product/etc/selinux/product_sepolicy.cil"
                    | "init.environ.rc"
            )
        {
            return Err("启动文件不在许可目录内".into());
        }
        if name
            .split('/')
            .any(|s| matches!(s, "" | "." | "..") || s.contains(['\\', ':']))
        {
            return Err("路径必须在系统目录内".into());
        }
        let dest = self.path.join(name);
        if !payload_file {
            fs::create_dir_all(dest.parent().ok_or("缺少父目录")?)?;
        }
        let mut out = File::create_new(&dest)?;
        out.write_all(data)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            // 仅保留解释器需要的 Guest 文件模式。宿主只执行 APK 内的 PIE。
            out.set_permissions(fs::Permissions::from_mode(if !program {
                0o400
            } else if is_unprivileged_service(path) {
                0o555
            } else {
                0o500
            }))?;
        }
        #[cfg(windows)]
        if path.starts_with("/system/apex/") || path == art::CAPEX || payload_file {
            let mut permissions = out.metadata()?.permissions();
            permissions.set_readonly(true);
            out.set_permissions(permissions)?;
        }
        Ok(())
    }
}

/// 只允许调用方提供全新的应用私有暂存目录，执行完成后由调用方统一回收。
pub fn prepare(image: File, directory: &Path) -> Result<StageReport> {
    prepare_inner(image, directory, false)
}

/// 仅供 Debug 诊断，额外提供原版 apexd、keystore2、受限服务声明和早期只读 APEX。
/// 先返回包含 ART CAPEX 的第一阶段字节数。解压后必须在运行前调用 [stage_art]。
/// Android 仅生成指向私有 Guest 的相对链接。Windows 离线核验以目标文本替代链接。
/// 目录要求同 [prepare]。不启动服务或生成激活清单。
pub fn prepare_for_apexd_diagnostics(image: File, directory: &Path) -> Result<StageReport> {
    prepare_inner(image, directory, true)
}

fn prepare_inner(mut image: File, directory: &Path, include_apexd: bool) -> Result<StageReport> {
    verify(&mut image)?;
    let fs = open_gsi(image)?;
    let package = read_file(&fs, RUNTIME_APEX, 64 * MIB)?;
    let runtime = apex_fs(&package, include_apexd.then_some(&apex::RUNTIME))?;
    fs::create_dir(directory)?;
    // 仅提供 Guest 私有目录。绝不挂载手机自身的 /dev、Binder 或内核视图。
    for name in [
        "dev",
        "proc",
        "sys",
        "mnt",
        "data",
        "data_mirror",
        "metadata",
        "debug_ramdisk",
        "second_stage_resources",
        "apex",
        "bootstrap-apex",
        "config",
        "odm",
        "oem",
        "storage",
        "tmp",
        "vendor",
        "linkerconfig",
    ] {
        fs::create_dir(directory.join(name))?;
    }
    let mut root = Root {
        path: directory,
        bytes: 0,
        limit: if include_apexd {
            art::FIRST_STAGE_LIMIT
        } else {
            160 * MIB
        },
    };
    if include_apexd {
        let rc = read_file(&fs, APEXD_RC, 16 * 1024)?;
        root.stage_apexd_services(std::str::from_utf8(&rc)?)?;
        let rc = read_file(&fs, KEYSTORE2_RC, 16 * 1024)?;
        root.stage_keystore2_service(std::str::from_utf8(&rc)?)?;
        for path in KEYSTORE2_CONTEXTS.into_iter().chain(FRAMEWORK_VINTF) {
            root.write(path, &read_file(&fs, path, MIB)?, false)?;
        }
        root.write(VENDOR_VINTF, GUEST_DEVICE_MANIFEST, false)?;
        root.write(RUNTIME_APEX, &package, false)?;
    }
    drop(package);
    let mut apex_needed = BTreeMap::new();
    if include_apexd {
        private_dir(&directory.join("openavm-runtime-payload"))?;
        root.stage_payload(&runtime, &apex::RUNTIME)?;
        // 逐包处理，展开前释放 ZIP，避免各包及解包缓存同时驻留。
        for spec in &apex::EARLY {
            let package = read_file(&fs, spec.package, 64 * MIB)?;
            let image = apex_fs(&package, Some(spec))?;
            root.write(spec.package, &package, false)?;
            drop(package);
            root.stage_payload(&image, spec)?;
            if spec.package == I18N_APEX {
                for name in I18N_LIBRARIES {
                    let data = read_file(&image, &format!("/lib64/{name}"), spec.max_file)?;
                    apex_needed.insert(name, parse_elf(&data)?.needed);
                }
            }
        }
        art::stage_capex(&mut root, &fs)?;
    }
    let props = read_file(&fs, PROP, 256 * 1024)?;
    root.write(PROP, &props, false)?;
    // B 与仓库的虚拟 Vendor 共享目标版本。只有样本自带对应映射才准备它。
    let level = VENDOR_LEVEL.trim();
    if level.len() != 6 || !level.bytes().all(|b| b.is_ascii_digit()) {
        return Err("虚拟 Vendor 策略版本格式错误".into());
    }
    let mapping = format!("/system/etc/selinux/mapping/{level}.cil");
    root.write(&mapping, &read_file(&fs, &mapping, 4 * MIB)?, false)?;
    root.write(VENDOR_LEVEL_PATH, format!("{level}\n").as_bytes(), false)?;
    // B 暂时只准备 ARM64。让原版 init 从私有 Vendor 配置选择对应的 zygote rc。
    root.write(VENDOR_PROPS, &vendor_properties(include_apexd), false)?;
    if include_apexd {
        root.write(GUEST_MEMFD_RC, GUEST_MEMFD_CONFIG, false)?;
    }
    // 从同一份镜像读取平台策略。单独验证编译，绝不读取或加载手机的策略。
    for path in [
        "/system/etc/selinux/plat_sepolicy.cil",
        "/system_ext/etc/selinux/system_ext_sepolicy.cil",
        "/product/etc/selinux/product_sepolicy.cil",
    ] {
        root.write(path, &read_file(&fs, path, 8 * MIB)?, false)?;
    }
    for path in [
        "/init.environ.rc",
        "/system/etc/selinux/plat_property_contexts",
        "/system_ext/etc/selinux/system_ext_property_contexts",
        "/product/etc/selinux/product_property_contexts",
        FILE_CONTEXTS,
        "/system/etc/selinux/plat_service_contexts",
        "/system/etc/init/hw/init.rc",
        "/system/etc/init/hw/init.usb.rc",
        "/system/etc/init/hw/init.usb.configfs.rc",
        "/system/etc/init/init-perfetto.rc",
        "/system/etc/init/hw/init.zygote64.rc",
        "/system/etc/init/servicemanager.rc",
        "/system/etc/init/casefolding_remover.rc",
        "/system/etc/ueventd.rc",
        "/system/etc/linker.config.pb",
        "/system/etc/llndk.libraries.txt",
        "/system/etc/public.libraries.txt",
        "/system/etc/sanitizer.libraries.txt",
    ] {
        let data = read_file(&fs, path, MIB)?;
        if path == FILE_CONTEXTS {
            check_exec_labels(std::str::from_utf8(&data)?, include_apexd)?;
        }
        root.write(path, &data, false)?;
    }
    // 只提供原版 linkerconfig 的输入。由 apexd 自行生成激活列表。
    for (dest, source) in [
        (RUNTIME_CONFIG, "/etc/linker.config.pb"),
        (RUNTIME_MANIFEST, "/apex_manifest.pb"),
    ] {
        root.write(dest, &read_file(&runtime, source, MIB)?, false)?;
    }
    let mut pending = BTreeSet::new();
    // Runtime 的 ARM64 链接还引用未出现在 DT_NEEDED 闭包中的系统库。
    if include_apexd {
        pending.extend(PAYLOAD_SYSTEM_LIBS.map(str::to_owned));
        // libart.so 的非 APEX 依赖。统计接口由独立 statsd 包提供。
        pending.insert("heapprofd_client_api.so".to_owned());
        // libartpalette.so 在运行时 dlopen，ELF 静态闭包不包含系统实现。
        pending.insert("libartpalette-system.so".to_owned());
        // /apex/com.android.os.statsd/bin/statsd 的系统依赖。
        pending.insert("libincident.so".to_owned());
    }
    for path in [
        INIT,
        SECILC,
        SERVICE_MANAGER,
        CASEFOLDING_REMOVER,
        TOYBOX,
        GETPROP,
        BOOT_LINKER,
        LINKER,
        LINKERCONFIG,
    ]
    .into_iter()
    .chain(include_apexd.then_some(APEXD))
    .chain(include_apexd.then_some(KEYSTORE2))
    {
        if is_unprivileged_service(path) {
            let meta = fs.symlink_metadata(path)?;
            if !meta.file_type().is_regular_file() || meta.uid() != 0 || meta.mode() != 0o755 {
                return Err(format!(
                    "{path} 的服务权限与固定样本不符 · uid={} mode={:o}",
                    meta.uid(),
                    meta.mode()
                )
                .into());
            }
        }
        let data = match path {
            LINKER => read_file(&runtime, "/bin/linker64", 8 * MIB)?,
            LINKERCONFIG => read_file(&runtime, "/bin/linkerconfig", 8 * MIB)?,
            _ => read_file(&fs, path, 16 * MIB)?,
        };
        let info = parse_elf(&data)?;
        if (matches!(path, INIT | SECILC | SERVICE_MANAGER | APEXD)
            && info.interp.as_deref() != Some(BOOT_LINKER))
            || (matches!(
                path,
                TOYBOX | GETPROP | CASEFOLDING_REMOVER | LINKERCONFIG | KEYSTORE2
            ) && info.interp.as_deref() != Some(LINKER))
        {
            return Err("ELF 解释器与镜像布局不一致".into());
        }
        pending.extend(info.needed);
        root.write(path, &data, true)?;
    }

    root.link_ueventd(fs.read_link(UEVENTD)?.as_ref())?;
    #[cfg(unix)]
    root.write_exec_labels(include_apexd)?;
    let mut loaded = BTreeSet::new();
    while let Some(lib) = pending.pop_first() {
        // 动态链接器本身提供此 SONAME，只有完整 Runtime 的文件链接需要实体。
        if (!include_apexd && lib == "ld-android.so") || !loaded.insert(lib.clone()) {
            continue;
        }
        if loaded.len() > 128 {
            return Err("启动库依赖超限".into());
        }
        if let Some(needed) = apex_needed.remove(lib.as_str()) {
            pending.extend(needed);
            continue;
        }
        let path = format!("/system/lib64/{lib}");
        let bytes = if matches!(
            lib.as_str(),
            "libc.so" | "libm.so" | "libdl.so" | "libdl_android.so"
        ) {
            let bootstrap = format!("/system/lib64/bootstrap/{lib}");
            let b = read_file(&fs, &bootstrap, 8 * MIB)?;
            pending.extend(parse_elf(&b)?.needed);
            root.write(&bootstrap, &b, false)?;
            read_file(&runtime, &format!("/lib64/bionic/{lib}"), 8 * MIB)?
        } else {
            read_file(&fs, &path, 32 * MIB)?
        };
        pending.extend(parse_elf(&bytes)?.needed);
        root.write(&path, &bytes, false)?;
    }
    Ok(StageReport {
        libraries: loaded.len(),
        bytes: root.bytes,
        system_fingerprint: std::str::from_utf8(&props)?
            .lines()
            .find_map(|line| line.strip_prefix("ro.system.build.fingerprint="))
            .filter(|v| (1..=256).contains(&v.len()) && v.bytes().all(|b| b.is_ascii_graphic()))
            .ok_or("缺少系统构建指纹")?
            .to_string(),
        prop_sha256: Sha256::digest(&props)
            .iter()
            .map(|v| format!("{v:02x}"))
            .collect(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_only_unique_exact_executable_labels() {
        let rules = "/system/bin/init\tu:object_r:init_exec:s0\n\
                     /system/bin/servicemanager u:object_r:servicemanager_exec:s0\n\
                     /system/bin/casefolding_remover u:object_r:casefolding_remover_exec:s0\n\
                     /system/bin/linkerconfig u:object_r:linkerconfig_exec:s0\n";
        let check = |contexts: &str| check_exec_labels(contexts, false);
        assert!(check(rules).is_ok());
        assert!(check(&rules.repeat(2)).is_err());
        assert!(check(&rules.replace("init_exec", "shell_exec")).is_err());
        assert!(check(&rules.replace("/servicemanager ", "/service.* ")).is_err());
        assert!(check(&rules.replace("casefolding_remover_exec", "init_exec")).is_err());
        assert!(check(&rules.replace(CASEFOLDING_REMOVER, "/system/bin/other")).is_err());
        assert!(check(&rules.replace(LINKERCONFIG_RULE, LINKERCONFIG)).is_err());
        assert!(check(&rules.replace("linkerconfig_exec", "shell_exec")).is_err());
        assert!(
            check(&format!(
                "{rules}{LINKERCONFIG_RULE} u:object_r:linkerconfig_exec:s0"
            ))
            .is_err()
        );
        assert!(check_exec_labels(rules, true).is_err());
        let apexd = "/system/bin/apexd u:object_r:apexd_exec:s0\n";
        let keystore = "/system/bin/keystore2 u:object_r:keystore_exec:s0\n";
        let all = format!("{rules}{apexd}{keystore}");
        assert!(check_exec_labels(&all, true).is_ok());
        for rule in [apexd, keystore] {
            assert!(check_exec_labels(&all.replace(rule, ""), true).is_err());
            assert!(check_exec_labels(&format!("{all}{rule}"), true).is_err());
            let wrong = rule.replace("_exec:s0", "_data_file:s0");
            assert!(check_exec_labels(&all.replace(rule, &wrong), true).is_err());
        }
    }

    #[test]
    fn payload_links_stay_inside_the_private_guest() -> Result<()> {
        assert_eq!(payload_link("/bin/linker_asan", b"linker")?, "linker");
        for name in ["/bin/linker_asan64", "/bin/linker_hwasan64"] {
            assert_eq!(payload_link(name, b"linker64")?, "linker64");
            assert!(payload_link(name, b"../linker64").is_err());
            assert!(payload_link(name, b"linker").is_err());
        }
        for dir in ["/lib", "/lib64"] {
            let path = format!("{dir}/libbase.so");
            let target = format!("/system{path}");
            assert_eq!(
                payload_link(&path, target.as_bytes())?,
                format!("../../..{target}")
            );
            for invalid in [
                "/vendor/lib/libbase.so",
                "../../libbase.so",
                "/system/lib64/libbase.so/..",
            ] {
                assert!(payload_link(&path, invalid.as_bytes()).is_err());
            }
        }
        for path in [
            "/bin/other",
            "/lib64/other.so",
            "/lib64/../libbase.so",
            "/lib64/bionic/libbase.so",
        ] {
            assert!(payload_link(path, format!("/system{path}").as_bytes()).is_err());
        }
        Ok(())
    }

    #[test]
    fn payload_has_a_fixed_layout_and_uses_the_shared_budget() -> Result<()> {
        let path =
            std::env::temp_dir().join(format!("openavm-payload-test-{}", std::process::id()));
        private_dir(&path)?;
        assert!(private_dir(&path).is_err());
        let mut root = Root {
            path: &path,
            bytes: 0,
            limit: 160 * MIB,
        };
        for (name, program) in [
            ("/bin/other", true),
            ("/bin/../bin/linker", true),
            ("/bin/linker", false),
            ("/lib64/bionic/libc.so", true),
            ("/lib/libbase.so", false),
            ("/apex_manifest.pb", true),
            ("/bin/linker_asan", true),
        ] {
            assert!(
                root.write(&format!("{PAYLOAD_ROOT}{name}"), b"invalid", program)
                    .is_err()
            );
        }
        assert!(!path.join("openavm-runtime-payload").exists());
        root.bytes = 160 * MIB - 1;
        root.account_bytes(1)?;
        assert!(root.account_bytes(1).is_err());
        root.bytes = u64::MAX;
        assert!(root.account_bytes(1).is_err());
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(fs::metadata(&path)?.permissions().mode() & 0o777, 0o700);
        }
        fs::remove_dir(path)?;
        Ok(())
    }

    #[test]
    fn memfd_configuration_is_fixed_and_never_executable() {
        let mut root = Root {
            path: std::path::Path::new(""),
            bytes: 0,
            limit: 0,
        };
        for (data, program) in [
            (
                b"on early-init\n    setprop sys.boot_completed 1\n".as_slice(),
                false,
            ),
            (GUEST_MEMFD_CONFIG, true),
        ] {
            assert!(root.write(GUEST_MEMFD_RC, data, program).is_err());
            assert_eq!(root.bytes, 0);
        }
        assert_eq!(
            GUEST_MEMFD_CONFIG,
            b"on early-init\n    setprop sys.use_memfd true\n"
        );
    }

    #[test]
    fn never_stages_original_apexd_rc_or_executable_package() -> Result<()> {
        let path = std::env::temp_dir().join(format!("openavm-apexd-test-{}", std::process::id()));
        fs::create_dir(&path)?;
        let mut root = Root {
            path: &path,
            bytes: 0,
            limit: 160 * MIB,
        };
        assert!(
            root.write("/system/etc/init/apexd.rc", b"unsafe service", false)
                .is_err()
        );
        assert!(root.write(RUNTIME_APEX, b"package", true).is_err());
        assert!(
            root.write(GUEST_APEXD_RC, b"unsafe service", false)
                .is_err()
        );
        assert!(
            root.write(GUEST_APEXD_RC, GUEST_APEXD_SERVICES.as_bytes(), true)
                .is_err()
        );
        assert!(!path.join("system").exists());
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            root.write(RUNTIME_APEX, b"package", false)?;
            let package = path.join(RUNTIME_APEX.trim_start_matches('/'));
            assert_eq!(fs::metadata(&package)?.permissions().mode() & 0o777, 0o400);
            fs::remove_file(package)?;
            fs::remove_dir(path.join("system/apex"))?;
            fs::remove_dir(path.join("system"))?;
        }
        fs::remove_dir(path)?;
        Ok(())
    }

    #[test]
    fn keystore2_uses_bootstrap_i18n_payload_for_sqlite() -> Result<()> {
        assert!(!exec_labels(false).any(|(path, _)| path == KEYSTORE2));
        assert!(is_unprivileged_service(KEYSTORE2));
        let i18n = apex::EARLY
            .iter()
            .find(|spec| spec.package == I18N_APEX)
            .ok_or("缺少 i18n APEX")?;
        for lib in ["libandroidicu.so", "libicuuc.so", "libicui18n.so"] {
            assert!(I18N_LIBRARIES.contains(&lib));
            assert!(i18n.allows_file(&format!("{}/lib64/{lib}", i18n.target), false));
        }
        Ok(())
    }

    #[test]
    fn confines_keystore2_to_one_early_start_with_its_database_path() -> Result<()> {
        let path =
            std::env::temp_dir().join(format!("openavm-keystore2-rc-{}", std::process::id()));
        fs::create_dir(&path)?;
        let mut root = Root {
            path: &path,
            bytes: 0,
            limit: MIB,
        };
        let rc = "service keystore2 /system/bin/keystore2 /data/misc/keystore
    class early_hal
    user keystore
    group keystore readproc log reserved_disk
    task_profiles ProcessCapacityHigh
    # Guest must not change host limits.
    rlimit memlock unlimited unlimited
    critical window=0
";
        for invalid in [
            rc.replace("/data/misc/keystore", "/data/local/tmp"),
            rc.replace("user keystore", "user root"),
            rc.replace("group keystore", "group system"),
            rc.replace("class early_hal", "class core"),
            rc.replace("critical window=0", "onrestart restart apexd"),
            format!("{rc}    reboot_on_failure reboot,failed\n"),
            format!("{rc}on boot\n    setprop keystore.module_hash.sent true\n"),
        ] {
            assert!(root.stage_keystore2_service(&invalid).is_err());
        }
        assert!(root.write(KEYSTORE2_RC, rc.as_bytes(), false).is_err());
        assert!(
            root.write(GUEST_KEYSTORE2_RC, rc.as_bytes(), false)
                .is_err()
        );
        assert!(
            root.write(GUEST_KEYSTORE2_RC, GUEST_KEYSTORE2_SERVICE.as_bytes(), true)
                .is_err()
        );
        assert!(!path.join("system").exists());
        root.stage_keystore2_service(rc)?;
        let output = path.join(GUEST_KEYSTORE2_RC.trim_start_matches('/'));
        let data = fs::read_to_string(&output)?;
        assert_eq!(
            service_rules(&data).collect::<Vec<_>>(),
            [
                "service keystore2 /system/bin/keystore2 /data/misc/keystore",
                "class early_hal",
                "user keystore",
                "group keystore readproc log reserved_disk",
                "disabled",
                "oneshot",
                "on late-fs",
                "start keystore2",
            ]
        );
        assert!(!path.join(KEYSTORE2_RC.trim_start_matches('/')).exists());
        fs::remove_file(output)?;
        for dir in ["system/etc/init", "system/etc", "system", ""] {
            fs::remove_dir(path.join(dir))?;
        }
        Ok(())
    }

    #[test]
    fn stages_only_three_explicit_oneshot_apexd_services() -> Result<()> {
        let path = std::env::temp_dir().join(format!("openavm-apexd-rc-{}", std::process::id()));
        fs::create_dir(&path)?;
        let mut root = Root {
            path: &path,
            bytes: 0,
            limit: 160 * MIB,
        };
        let rc = GUEST_APEXD_SERVICES.replacen(
            "    disabled\n",
            "    disabled # not in class_start\n    reboot_on_failure reboot,failed\n",
            2,
        ) + "\non property:apexd.debug.lsof=*\n    exec /system/bin/sh\n";
        for invalid in [
            rc.replace(" --bootstrap", " --other"),
            rc.replace("group system", "group root"),
            rc.replace("oneshot", "restart_period 1"),
            rc.replace("disabled", "onrestart restart apexd"),
            rc.replace("MKNOD", "MKNOD KILL"),
            rc.replace("apexd-snapshotde", "other"),
            rc.replace(" --snapshotde", " --snapshotde --bootstrap"),
            rc.replace("    oneshot\n    disabled\n", "    disabled\n"),
            rc.replace("    disabled\n", "    reboot_on_failure reboot,failed\n"),
            rc.replace("FOWNER\n", "FOWNER SYS_ADMIN\n"),
            rc.replace("FOWNER\n", "FOWNER\n    reboot_on_failure reboot,failed\n"),
            rc.replace("on property:apexd.debug.lsof=*", "on boot"),
        ] {
            assert!(root.stage_apexd_services(&invalid).is_err());
        }
        assert!(!path.join("system").exists());
        root.stage_apexd_services(&rc)?;
        let output = path.join(GUEST_APEXD_RC.trim_start_matches('/'));
        let data = fs::read_to_string(&output)?;
        assert_eq!(data.matches("service apexd").count(), 3);
        assert_eq!(data.matches("    disabled\n").count(), 3);
        assert_eq!(data.matches("    oneshot\n").count(), 3);
        assert_eq!(
            service_rules(data.rsplit_once("\n\n").ok_or("缺少 snapshotde")?.1).collect::<Vec<_>>(),
            [
                "service apexd-snapshotde /system/bin/apexd --snapshotde",
                "user root",
                "group system",
                "oneshot",
                "disabled",
                "capabilities CHOWN DAC_OVERRIDE DAC_READ_SEARCH FOWNER",
            ]
        );
        for forbidden in ["reboot", "restart", "on property:", "exec "] {
            assert!(!data.contains(forbidden));
        }
        assert!(!path.join(APEXD_RC.trim_start_matches('/')).exists());
        fs::remove_file(output)?;
        for dir in ["system/etc/init", "system/etc", "system", ""] {
            fs::remove_dir(path.join(dir))?;
        }
        Ok(())
    }

    #[test]
    fn stages_only_runtime_linkerconfig_inputs() -> Result<()> {
        let path =
            std::env::temp_dir().join(format!("openavm-linkerconfig-test-{}", std::process::id()));
        fs::create_dir(&path)?;
        let mut root = Root {
            path: &path,
            bytes: 0,
            limit: 160 * MIB,
        };
        for bad in [
            "/apex/apex-info-list.xml",
            "/apex/com.android.runtime/bin/other",
            "/apex/com.android.runtime/../bin/linkerconfig",
            "/apex/com.android.art/etc/linker.config.pb",
        ] {
            assert!(root.write(bad, b"not staged", false).is_err());
        }
        assert!(root.write(LINKERCONFIG, b"wrong program", true).is_err());
        assert!(
            root.write(PAYLOAD_LINKERCONFIG, b"wrong program", true)
                .is_err()
        );
        assert!(!exec_labels(false).any(|(path, _)| path == PAYLOAD_LINKERCONFIG));
        assert!(exec_labels(true).any(|entry| entry == (PAYLOAD_LINKERCONFIG, LINKERCONFIG_LABEL)));
        assert_eq!(
            PAYLOAD_LINKERCONFIG,
            format!("{PAYLOAD_ROOT}/bin/linkerconfig")
        );
        assert!(!path.join("apex").exists());
        for allowed in [RUNTIME_CONFIG, RUNTIME_MANIFEST] {
            let dest = path.join(allowed.trim_start_matches('/'));
            root.write(allowed, b"test file", false)?;
            assert_eq!(fs::read(&dest)?, b"test file");
            fs::remove_file(dest)?;
        }
        let runtime = path.join("apex/com.android.runtime");
        fs::remove_dir(runtime.join("etc"))?;
        fs::remove_dir(runtime)?;
        fs::remove_dir(path.join("apex"))?;
        fs::remove_dir(path)?;
        Ok(())
    }

    #[test]
    fn only_links_ueventd_to_staged_init_without_overwriting() -> Result<()> {
        let path =
            std::env::temp_dir().join(format!("openavm-ueventd-test-{}", std::process::id()));
        fs::create_dir(&path)?;
        let mut root = Root {
            path: &path,
            bytes: 0,
            limit: 160 * MIB,
        };
        assert!(root.link_ueventd(b"init").is_err());
        root.write(INIT, b"staged init", true)?;
        for invalid in ["", "../init", INIT, "init/../init", "sh"] {
            assert!(root.link_ueventd(invalid.as_bytes()).is_err());
        }
        root.link_ueventd(b"init")?;
        assert!(root.link_ueventd(b"init").is_err());
        let bin = path.join("system/bin");
        let alias = bin.join("ueventd");
        assert_eq!(fs::read(&alias)?, b"staged init");
        #[cfg(unix)]
        assert_eq!(fs::read_link(&alias)?, Path::new("init"));
        fs::remove_file(alias)?;
        fs::remove_file(bin.join("init"))?;
        fs::remove_dir(bin)?;
        fs::remove_dir(path.join("system"))?;
        fs::remove_dir(path)?;
        Ok(())
    }

    #[test]
    fn targets_project_vendor_contract() {
        let manifest = include_str!("../../../guest-vendor/vintf/manifest.xml");
        assert!(manifest.contains(&format!("target-level=\"{}\"", VENDOR_LEVEL.trim())));
    }

    #[test]
    fn diagnostic_vintf_has_no_device_hals_and_only_selected_gsi_inputs() -> Result<()> {
        let path = std::env::temp_dir().join(format!("openavm-vintf-{}", std::process::id()));
        fs::create_dir(&path)?;
        let mut root = Root {
            path: &path,
            bytes: 0,
            limit: MIB,
        };
        let full_vendor = include_bytes!("../../../guest-vendor/vintf/manifest.xml");
        assert!(root.write(VENDOR_VINTF, full_vendor, false).is_err());
        assert!(
            root.write(VENDOR_VINTF, GUEST_DEVICE_MANIFEST, true)
                .is_err()
        );
        for extra in [
            "/vendor/etc/vintf/manifest/keymint.xml",
            "/system/etc/vintf/manifest/unexpected.xml",
            "/system_ext/etc/vintf/manifest/unexpected.xml",
        ] {
            assert!(root.write(extra, full_vendor, false).is_err());
        }
        for input in FRAMEWORK_VINTF {
            assert!(root.write(input, b"program", true).is_err());
        }
        assert_eq!(fs::read_dir(&path)?.count(), 0);
        root.write(VENDOR_VINTF, GUEST_DEVICE_MANIFEST, false)?;
        let device = path.join("vendor/etc/vintf/manifest.xml");
        assert_eq!(
            fs::read_to_string(&device)?,
            format!(
                "<manifest version=\"9.0\" type=\"device\" target-level=\"{}\"/>\n",
                VENDOR_LEVEL.trim()
            )
        );
        fs::remove_file(device)?;
        for dir in ["vendor/etc/vintf", "vendor/etc", "vendor", ""] {
            fs::remove_dir(path.join(dir))?;
        }
        Ok(())
    }

    #[test]
    fn advertises_only_the_emulated_abi() -> Result<()> {
        let fields: std::collections::BTreeMap<_, _> = std::str::from_utf8(ARM64_PROPS)?
            .lines()
            .filter_map(|line| line.split_once('='))
            .collect();
        assert_eq!(fields.get("ro.zygote"), Some(&"zygote64"));
        assert_eq!(
            fields.get("ro.vendor.product.cpu.abilist64"),
            Some(&"arm64-v8a")
        );
        assert_eq!(fields.get("ro.vendor.product.cpu.abilist32"), Some(&""));
        Ok(())
    }

    #[test]
    fn diagnostic_vendor_claims_no_patch_date_or_boot_completion() {
        assert_eq!(vendor_properties(false), ARM64_PROPS);
        let debug = vendor_properties(true);
        let extra = debug
            .strip_prefix(ARM64_PROPS)
            .and_then(|d| std::str::from_utf8(d).ok());
        assert_eq!(
            extra.map(|text| text.lines().collect::<Vec<_>>()),
            Some(vec![
                "ro.vendor.build.security_patch=",
                "ro.hardware.egl=angle",
                "dalvik.vm.heapstartsize=8m",
                "dalvik.vm.heapgrowthlimit=192m",
                "dalvik.vm.heapsize=512m",
                "dalvik.vm.heaptargetutilization=0.75",
                "dalvik.vm.heapminfree=512k",
                "dalvik.vm.heapmaxfree=8m",
            ])
        );
    }

    #[test]
    fn refuses_unknown_image_before_creating_root() -> Result<()> {
        let input = File::open("Cargo.toml")?;
        let path =
            std::env::temp_dir().join(format!("openavm-userspace-test-{}", std::process::id()));
        assert!(prepare(input, &path).is_err());
        assert!(prepare_for_apexd_diagnostics(File::open("Cargo.toml")?, &path).is_err());
        assert!(!path.exists());
        Ok(())
    }
}
