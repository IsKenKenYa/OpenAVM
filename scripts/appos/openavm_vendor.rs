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
    // Both the virtual vendor and the SELinux load gate use this instance's
    // verified layout. A mismatch must never fall back to the other policy.
    pub(crate) fn openavm_policy(
        &self,
    ) -> Result<&'static crate::selinuxfs::trusted::Profile, i32> {
        let layout = self
            .layout_facts
            .as_deref()
            .filter(|layout| layout.api == 37 && layout.ramdisk.format == "absent")
            .ok_or(libc::EACCES)?;
        crate::selinuxfs::trusted::profile(&self.guest_dir, &layout.build_id)
    }

    pub(super) fn framework_image(&self) -> bool {
        self.guest_dir.ends_with("no_backup/appos-framework")
            && self.layout_facts.as_ref().is_some_and(|layout| layout.build_id == "CP2A.260605.016")
    }

    // Match AOSP init's split-policy format. image_file looks up an exact
    // store entry, without resolving guest symlinks or searching partitions.
    fn precompiled_policy(&self, dir: &str) -> Result<(), i32> {
        let selected = self.openavm_policy()?;
        let root = self.guest_dir().join("rw");
        if !fs::symlink_metadata(&root).is_ok_and(|m| m.is_dir()) {
            return Err(libc::EINVAL);
        }
        let file = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(root.join(if self.framework_image() {
                format!("openavm-v33-{}.policy", &selected.sha256[..8])
            } else {
                "openavm-v33.policy".to_owned()
            }))
            .map_err(|e| e.raw_os_error().unwrap_or(libc::EIO))?;
        let meta = file.metadata().map_err(|_| libc::EIO)?;
        if !meta.is_file() || meta.nlink() != 1 || meta.len() != selected.size as u64 {
            return Err(libc::EINVAL);
        }
        let mut bytes = Vec::with_capacity(selected.size);
        file.take(selected.size as u64 + 1)
            .read_to_end(&mut bytes)
            .map_err(|_| libc::EIO)?;
        if bytes.len() != selected.size
            || format!("{:x}", Sha256::digest(&bytes)) != selected.sha256
        {
            return Err(libc::EACCES);
        }
        let base = "etc/selinux/precompiled_sepolicy";
        put(dir, base, &bytes)?;
        for (partition, name, expected) in selected.mappings {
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

    // Both @image (secilc) and boot must see the same restricted Vendor policy.
    fn stage_vendor_policy(&self, dir: &str, goldfish: bool) -> Result<(), i32> {
        let (policy_path, policy) = policy!("vendor_sepolicy.cil");
        let (contexts_path, base) = policy!("vendor_service_contexts");
        let mut contexts = base.to_vec();
        if self.framework_image() {
            let mut cil = policy.to_vec();
            cil.push(b'\n');
            cil.extend_from_slice(include_bytes!("openavm_vendor/optional.cil"));
            put(dir, policy_path, &cil)?;
            contexts.extend_from_slice(
                b"\nvendor.xiaomi.hardware.aidl.mtdservice.IMTService/default u:object_r:hal_openavm_optional_service:s0\n",
            );
        } else {
            put(dir, policy_path, policy)?;
        }
        if goldfish {
            // servicemanager checks isDeclared before the mapper is loaded.
            contexts.extend_from_slice(b"\nmapper/ranchu u:object_r:hal_graphics_mapper_service:s0\n");
        }
        put(dir, contexts_path, &contexts)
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
        self.stage_vendor_policy(dir, false)?;
        for &(name, bytes) in FILES {
            put(dir, name, bytes)?;
        }
        let fstab = include_str!("openavm_vendor/etc/fstab.ranchu");
        if self.framework_image() {
            let erofs = fstab.replacen("/system ext4 ", "/system erofs ", 1);
            put(dir, "etc/fstab.ranchu", erofs.as_bytes())?;
            // CP2A sets media.settings.xml explicitly, so libmedia does not
            // fall back to the default during Zygote's MediaProfiles preload.
            put(
                dir,
                "etc/media_profiles_vendor.xml",
                include_bytes!("openavm_vendor/etc/media_profiles_V1_0.xml"),
            )?;
            // Let Android's SystemConfig configure only the hardware-specific
            // components. Keep the source packages and user state untouched.
            put(
                dir,
                "etc/permissions/openavm-components.xml",
                include_bytes!("openavm_vendor/etc/openavm-components.xml"),
            )?;
        } else {
            put(dir, "etc/fstab.ranchu", fstab.as_bytes())?;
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
