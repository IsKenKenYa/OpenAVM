// SPDX-License-Identifier: AGPL-3.0-only
//! Boot-time configuration only, independent of the validated read-only GSI
//! index. No Guest-supplied paths are accepted.
use super::*;
use sha2::{Digest, Sha256};
use std::io::{Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};

#[path = "openavm_ethernet.rs"]
mod ethernet;

macro_rules! policy {
    ($name:literal) => {
        (
            concat!("etc/selinux/", $name),
            include_bytes!(concat!("openavm_vendor/etc/selinux/", $name)),
        )
    };
}

const FILES: &[(&str, &[u8])] = &[
    // The GSI's software KeyMint waits for this read-only property. No
    // security patch level is claimed for our synthetic vendor partition.
    ("build.prop", include_bytes!("openavm_vendor/build.prop")),
    (
        "etc/init/hw/init.ranchu.rc",
        include_bytes!("openavm_vendor/etc/init.ranchu.rc"),
    ),
    (
        "etc/vintf/manifest.xml",
        br#"<manifest version="9.0" type="device" target-level="202604">
    <sepolicy><version>202604</version></sepolicy>
</manifest>
"#,
    ),
    // The software KeyMint front end is part of the framework manifest.
    // Keep the real device requirements separate from provided HALs.
    (
        "etc/vintf/compatibility_matrix.xml",
        br#"<compatibility-matrix version="9.0" type="device">
    <hal format="aidl">
        <name>android.hardware.security.keymint</name>
        <version>5</version>
        <interface><name>IKeyMintDevice</name><instance>default</instance></interface>
    </hal>
</compatibility-matrix>
"#,
    ),
    (
        "etc/fstab.ranchu",
        include_bytes!("openavm_vendor/etc/fstab.ranchu"),
    ),
    policy!("genfs_labels_version.txt"),
    policy!("plat_pub_versioned.cil"),
    policy!("plat_sepolicy_vers.txt"),
    policy!("selinux_denial_metadata"),
    policy!("vendor_file_contexts"),
    policy!("vendor_hwservice_contexts"),
    policy!("vendor_keystore2_key_contexts"),
    policy!("vendor_mac_permissions.xml"),
    policy!("vendor_property_contexts"),
    policy!("vendor_seapp_contexts"),
    policy!("vendor_sepolicy.cil"),
    policy!("vendor_service_contexts"),
    policy!("vendor_tee_service_contexts"),
    policy!("vndservice_contexts"),
];

// AppOS maps a Guest security.selinux label into an app-owned user xattr.
// Labels here follow this GSI's plat_file_contexts for /vendor/etc.
fn label(path: &str, ty: &str) -> Result<(), i32> {
    let path = CString::new(path).map_err(|_| libc::EINVAL)?;
    let value = format!("u:object_r:{ty}:s0\0");
    // SAFETY: the name/path are NUL-terminated, and value is live for the call.
    let result = unsafe {
        libc::lsetxattr(
            path.as_ptr(),
            c"user.appos.x.security.selinux".as_ptr(),
            value.as_ptr().cast(),
            value.len(),
            libc::XATTR_CREATE,
        )
    };
    if result != 0 {
        return Err(std::io::Error::last_os_error()
            .raw_os_error()
            .unwrap_or(libc::EIO));
    }
    Ok(())
}

fn put(dir: &str, name: &str, bytes: &[u8]) -> Result<(), i32> {
    let path = format!("{dir}/{name}");
    let mut file = fs::File::create_new(&path).map_err(|_| libc::EIO)?;
    file.write_all(bytes).map_err(|_| libc::EIO)?;
    meta_set(&path, [libc::S_IFREG | 0o644, 0, 0, 0])?;
    let ty = match name {
        name if name.starts_with("usr/idc/") => "vendor_idc_file",
        "etc/selinux/vendor_service_contexts" => "vendor_service_contexts_file",
        "overlay/OpenAvmNetwork.apk" | "overlay/OpenAvmSnapshots.apk" => "vendor_overlay_file",
        _ => "vendor_configs_file",
    };
    label(&path, ty)
}

impl Storage {
    // Match AOSP init's split-policy format. The policy and all three input
    // digests are bound to the same GSI. No kernel policy comes from the host.
    fn precompiled_policy(&self, dir: &str) -> Result<(), i32> {
        let root = self.guest_dir().join("rw");
        if !fs::symlink_metadata(&root).is_ok_and(|m| m.is_dir()) {
            return Err(libc::EINVAL);
        }
        let file = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(root.join("openavm-v33.policy"))
            .map_err(|e| e.raw_os_error().unwrap_or(libc::EIO))?;
        let meta = file.metadata().map_err(|_| libc::EIO)?;
        if !meta.is_file() || meta.nlink() != 1 || meta.len() != 889_797 {
            return Err(libc::EINVAL);
        }
        let mut bytes = Vec::with_capacity(889_797);
        file.take(889_798)
            .read_to_end(&mut bytes)
            .map_err(|_| libc::EIO)?;
        if format!("{:x}", Sha256::digest(&bytes)) != crate::selinuxfs::trusted::EXPECTED_SHA256 {
            return Err(libc::EACCES);
        }
        let base = "etc/selinux/precompiled_sepolicy";
        put(dir, base, &bytes)?;
        for (partition, name, expected) in [
            (
                "system",
                "plat",
                "67e2af5d546572d1bd095b0c53f4103f09ae0892632bd648d8ae62089799368d",
            ),
            (
                "system/system_ext",
                "system_ext",
                "2bcd11bf8ab2d6419c2898be7e5d3e51c18955326f562b7bf8cb42d4cc69727a",
            ),
            (
                "system/product",
                "product",
                "2bcd11bf8ab2d6419c2898be7e5d3e51c18955326f562b7bf8cb42d4cc69727a",
            ),
        ] {
            let suffix = format!("{name}_sepolicy_and_mapping.sha256");
            let digest = self
                .image_file(&format!("/{partition}/etc/selinux/{suffix}"))
                .ok_or(libc::ENOENT)?;
            if format!("{:x}", Sha256::digest(&digest)) != expected {
                return Err(libc::EACCES);
            }
            put(dir, &format!("{base}.{suffix}"), &digest)?;
        }
        Ok(())
    }

    pub(super) fn mount_openavm_vendor(
        self: &Arc<Self>,
        st: &mut State,
        ns: NsId,
        boot: bool,
    ) -> Result<(), i32> {
        let (backing, dev) = self.tmpfs_new(st, Some("mode=0755"))?;
        let Backing::Host { dir } = &backing else {
            return Err(libc::EINVAL);
        };
        // Never merge stale contents or follow a stale link inside a reused PID.
        if !fs::symlink_metadata(dir).is_ok_and(|m| m.is_dir())
            || fs::read_dir(dir).map_err(|_| libc::EIO)?.next().is_some()
        {
            return Err(libc::EEXIST);
        }
        label(dir, "vendor_file")?;
        for name in [
            "etc",
            "etc/selinux",
            "etc/init",
            "etc/init/hw",
            "etc/vintf",
            "etc/permissions",
        ] {
            let path = format!("{dir}/{name}");
            fs::create_dir(&path).map_err(|_| libc::EIO)?;
            meta_set(&path, [libc::S_IFDIR | 0o755, 0, 0, 0])?;
            label(&path, "vendor_configs_file")?;
        }
        for &(name, bytes) in FILES {
            put(dir, name, bytes)?;
        }
        if boot {
            // The pinned GSI ships CompanionDeviceManager, Launcher3QuickStep
            // and LatinIME. Only opt into the corresponding framework
            // services. Do not inherit physical Cuttlefish hardware claims.
            put(
                dir,
                "etc/permissions/openavm-handheld.xml",
                br#"<permissions>
    <feature name="android.software.app_widgets" />
    <feature name="android.software.companion_device_setup" />
    <feature name="android.software.home_screen" />
    <feature name="android.software.input_methods" />
</permissions>
"#,
            )?;
            self.precompiled_policy(dir)?;
            // The kernel accepts this exact option only on its own command line.
            // Do not advertise Ethernet on offline boots, even with a saved config.
            let online = std::env::args_os().skip(1).any(|arg| arg == "--outbound-open");
            let regional = online && std::env::var("OPENAVM_REGION_PROBE").as_deref() == Ok("cn");
            if goldfish || regional {
                let path = format!("{dir}/overlay");
                fs::create_dir(&path).map_err(|_| libc::EIO)?;
                meta_set(&path, [libc::S_IFDIR | 0o755, 0, 0, 0])?;
                label(&path, "vendor_overlay_file")?;
            }
            if goldfish {
                put(dir, "overlay/OpenAvmSnapshots.apk",
                    include_bytes!("openavm_vendor/OpenAvmSnapshots.apk"))?;
            }
            if online {
                ethernet::provision(&self.guest_dir(), |path, mode| {
                    meta_set(path, [mode, 1000, 1000, 0])
                }).inspect_err(|errno| {
                    eprintln!("appos-kernel: openavm-ethernet: config-error={errno}");
                })?;
                put(
                    dir,
                    "etc/permissions/openavm-ethernet.xml",
                    br#"<permissions><feature name="android.hardware.ethernet" /></permissions>"#,
                )?;
                eprintln!("appos-kernel: openavm-ethernet: configured");
                // AOSP's regional 204 probes, selected for this boot only.
                // Never edit Settings.Global, the GSI, or the host network.
                if regional {
                    put(dir, "overlay/OpenAvmNetwork.apk",
                        include_bytes!("openavm_vendor/OpenAvmNetwork.apk"))?;
                    eprintln!("appos-kernel: openavm-ethernet: regional-overlay");
                }
            }
        }
        // Publish only after all metadata and bytes have been written.
        let spec = MountSpec {
            dev,
            source: "tmpfs".into(),
            fstype: "tmpfs".into(),
            flags: MS_RDONLY | MS_NOEXEC | MS_NOSUID | MS_NODEV,
            backing,
            hidden: false,
            opts: String::new(),
        };
        if self.mount_row(st, ns, "/vendor", spec) != 0 {
            return Err(libc::EIO);
        }
        Ok(())
    }
}
