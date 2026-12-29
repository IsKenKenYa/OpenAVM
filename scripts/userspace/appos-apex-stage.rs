// SPDX-License-Identifier: AGPL-3.0-only
//! Extend the private pre-init tree from the verified AppOS index. No Guest
//! runs until the caller has observed success and the store has been removed.
use appos_unpack::{
    facts::ApexFact,
    store::{Entry, Store},
};
use std::collections::BTreeMap;

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const BASE: [&str; 6] = [
    "com.android.runtime",
    "com.android.i18n",
    "com.android.tzdata",
    "com.android.art",
    "com.android.sdkext",
    "com.android.os.statsd",
];
const TREE: &str = "openavm-runtime-payload";

// init runs these original programs in early_hal and after perform_apex_config. The six
// base modules were extracted with ext4-view (without xattrs). Join their
// checked inodes back to the AppOS index, never to Guest-supplied labels.
struct BootInput {
    path: &'static str,
    bytes: u64,
    sha256: &'static str,
    label: &'static [u8],
    mode: u32,
}

const fn framework_jar(path: &'static str, bytes: u64, sha256: &'static str) -> BootInput {
    BootInput {
        path,
        bytes,
        sha256,
        label: b"u:object_r:system_file:s0\0",
        mode: 0o444,
    }
}

const ODSIGN: &str = "/system/bin/odsign";
const ODSIGN_RC: &str = "/system/etc/init/odsign.rc";
const APP_PROCESS64: &str = "/system/bin/app_process64";
const SUSPEND: &str = "/system/bin/hw/android.system.suspend-service";
const SUSPEND_RC: &str = "/system/etc/init/android.system.suspend-service.rc";
const SUSPEND_VINTF: &str = "/system/etc/vintf/manifest/android.system.suspend-service.xml";
const SURFACEFLINGER: &str = "/system/bin/surfaceflinger";
const SURFACEFLINGER_RC: &str = "/system/etc/init/surfaceflinger.rc";
const BOOT_INPUTS: [BootInput; 37] = [
    // Zygote's exact profile, framework resources, cached class loaders,
    // process profiles and app contexts from the same verified build.
    BootInput {
        path: "/system/etc/boot-image.bprof",
        bytes: 8211,
        sha256: "b87ffb216d5519269ae9d38510124bf5490695b7b6c4113cd4df792df684086b",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/etc/boot-image.prof",
        bytes: 50031,
        sha256: "d4b114f7cf78a9a554ce0315e42988a5089d4c97bf2ae9788f745441fbb9e7a8",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/etc/cgroups.json",
        bytes: 771,
        sha256: "c400e39dca40b6250283e11346b4358f0afaaf3a736e288c5157f88a21e608d4",
        label: b"u:object_r:cgroup_desc_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/etc/dirty-image-objects",
        bytes: 133109,
        sha256: "8ede3d2e84a5866b9fbb72b2e19066616db80e3ae1856275b715c72deb36498c",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/etc/preloaded-classes",
        bytes: 859812,
        sha256: "89d98afc3a01c435287081732b9809ddade911be33f13c5b9b839a0070000ad3",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/etc/selinux/plat_seapp_contexts",
        bytes: 5106,
        sha256: "cc1e3229777587e69f2e69fd0e93ce9aa3d44b7881e18c9f297433fde3db0c84",
        label: b"u:object_r:seapp_contexts_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/etc/task_profiles.json",
        bytes: 15439,
        sha256: "2597243dcef8cc7c4185459909c727c36b128189344f97bd146215cb34997618",
        label: b"u:object_r:task_profiles_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/framework/android.hidl.base-V1.0-java.jar",
        bytes: 11434,
        sha256: "919d7bbe36fd92799c7af0c1f817f1c526059a648055f8add45765ce3156c15d",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o444,
    },
    BootInput {
        path: "/system/framework/android.hidl.manager-V1.0-java.jar",
        bytes: 26418,
        sha256: "5654f162743d93512a827f76848013900290f80d155fbacf84972296830d1ca8",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o444,
    },
    BootInput {
        path: "/system/framework/android.test.base.jar",
        bytes: 30726,
        sha256: "1aeecb35130d515f8b307e8d545f8801324183ea2f0f22412ee3272f9f5ffe99",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o444,
    },
    BootInput {
        path: "/system/framework/framework-res.apk",
        bytes: 38711041,
        sha256: "af712962b8a03e4da5bfc6b35a08aab44a7ac1ef0d3e36370378855db1cd1534",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o444,
    },
    BootInput {
        path: "/system/framework/org.apache.http.legacy.jar",
        bytes: 439182,
        sha256: "249a2d67cc94900ce35e04febbe72cdac74f4414b2c2629a98201ad9aa3df6b0",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o444,
    },
    // The original zygote64 service runs as Guest root. Owner-only read and
    // execute suffice here. guest-exec separately validates argv and domain.
    BootInput {
        path: APP_PROCESS64,
        bytes: 51_856,
        sha256: "a42d8e28f1e8e7284d61b09d618c82bae1d95bfb13625125e36d0d4bf2fb29ae",
        label: b"u:object_r:zygote_exec:s0\0",
        mode: 0o500,
    },
    BootInput {
        path: ODSIGN,
        bytes: 224_576,
        sha256: "dda44cf33db9ba7161ca5385b05bf26cdf6babfa306618de6e6e3d3dc928ec2d",
        label: b"u:object_r:odsign_exec:s0\0",
        mode: 0o500,
    },
    BootInput {
        path: ODSIGN_RC,
        bytes: 517,
        sha256: "050034426570b9e084accefd20e69d636e3fe9cf4d043e75ca067b467d4e36e5",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    // The unmodified early_hal service runs as Guest system (UID 1000).
    // Only the complete Debug tree gets these files. No host power nodes.
    BootInput {
        path: SUSPEND,
        bytes: 187_176,
        sha256: "965c29aea79aa81ef574c086a9753955afbdbe8d58a21cacd88a2846b2a0f840",
        label: b"u:object_r:system_suspend_exec:s0\0",
        mode: 0o555,
    },
    BootInput {
        path: SUSPEND_RC,
        bytes: 162,
        sha256: "ba2068dad761c4a681c48fdad42ba1102d1491789328d0eb583899e0dcf18d4e",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: SUSPEND_VINTF,
        bytes: 292,
        sha256: "7eff4e114e33d1275dd99b0c1a5c91a04ef6f2ba84a7d1af32ad3635735371cb",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    // Guest init starts the compositor as system via its core class.
    BootInput {
        path: SURFACEFLINGER,
        bytes: 5_777_800,
        sha256: "dc24efcf41361cd5a617e3114fe2d034e167f9215babb9e341acc84665ac977c",
        label: b"u:object_r:surfaceflinger_exec:s0\0",
        mode: 0o555,
    },
    BootInput {
        path: SURFACEFLINGER_RC,
        bytes: 233,
        sha256: "c6f8279f4fff66ff9add26a521a01dbd563a38576c0f85e2c7d88de78e2c167d",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/apex/com.android.art@374399999/bin/odrefresh",
        bytes: 337_584,
        sha256: "677d3c6fb5ea182795847af79a032337b06b8096b06cbc8231b388f385b12e1d",
        label: b"u:object_r:odrefresh_exec:s0\0",
        mode: 0o500,
    },
    BootInput {
        path: "/apex/com.android.sdkext@374399999/bin/derive_sdk",
        bytes: 529_192,
        sha256: "ec04661a6e8c86a8ccd5edf20a9324115e302c953ca9394a54540964ebc35165",
        label: b"u:object_r:derive_sdk_exec:s0\0",
        mode: 0o555,
    },
    BootInput {
        path: "/apex/com.android.sdkext@374399999/bin/derive_classpath",
        bytes: 579_024,
        sha256: "cfb8d9856d2aab02d1a17421b1a3b177941fa796193a2022f5fb5dc241c5b16e",
        label: b"u:object_r:derive_classpath_exec:s0\0",
        mode: 0o555,
    },
    BootInput {
        path: "/apex/com.android.art@374399999/bin/art_boot",
        bytes: 51_800,
        sha256: "3f5e04736633ece66197d7ae0815ec74322117227bc28100c4a6445775cf63f5",
        label: b"u:object_r:art_boot_exec:s0\0",
        mode: 0o500,
    },
    BootInput {
        path: "/system/etc/classpaths/bootclasspath.pb",
        bytes: 934,
        sha256: "1dad34bee56070f5b1b1bb64e576499a8aa9dda50b524a68fe03ede7b527e2aa",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/etc/classpaths/systemserverclasspath.pb",
        bytes: 93,
        sha256: "4c93144d7ee0d12a19dd9ffbdebe5a4cd9e816ccf401225b8ad378a91dddc494",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    // The 11 system entries in this GSI's derive_classpath output. The other
    // 70 distinct JARs come from read-only APEX trees. No Guest path is input.
    framework_jar(
        "/system/framework/com.android.location.provider.jar",
        29_318,
        "ae2f129bf0e120be7f4ea60b81e2ca1a45916285455c2f259c374c2dda398eb1",
    ),
    framework_jar(
        "/system/framework/ext.jar",
        2_313_338,
        "768be3f69bbda67f37379669ba55a53e4f2f23e6ce4af6e15395fec0bb5e488f",
    ),
    framework_jar(
        "/system/framework/framework-files-platform.jar",
        81_113,
        "b4d9ed1f0e0efd41a21aada28ae88bcdf9eee438ff71db2daabbd8f66b410b67",
    ),
    framework_jar(
        "/system/framework/framework-graphics.jar",
        3_585,
        "5631851198619f34c92bad70b70541f1fbdf4295f82ab8916effc9766ae3a14b",
    ),
    framework_jar(
        "/system/framework/framework-location.jar",
        504_105,
        "897b655c1aeec9d173487d3ed0130d10a032826a400beea25e50d3bb688176d6",
    ),
    framework_jar(
        "/system/framework/framework-ondeviceintelligence-platform.jar",
        254_277,
        "da45aff6ae71b94a0c0876e407b30a03527341c2b84821e824d89bc66f518118",
    ),
    framework_jar(
        "/system/framework/framework.jar",
        45_568_379,
        "5baa9d61fb893c31a134e6e4662085fe9de99f174b5c6b846922804e4a15cc98",
    ),
    framework_jar(
        "/system/framework/ims-common.jar",
        500_149,
        "5be3d2aa3776357913d02edbc01f4b6430e4869ddae752a004ad38938667ea56",
    ),
    framework_jar(
        "/system/framework/services.jar",
        27_198_399,
        "060b7416c209b3680b664581e564d11f4856f678498bfc19f6a7126d3d96b4c2",
    ),
    framework_jar(
        "/system/framework/telephony-common.jar",
        5_676_136,
        "310bffbaf7c57b8e62c8f2e43a0eba4aa4f101c9547bd12f69009147c0d653ad",
    ),
    framework_jar(
        "/system/framework/voip-common.jar",
        741_077,
        "808b4f06434867caeb46ba55c76caa2fcd5ec07bab68f2fef38c98f9f038885a",
    ),
];

// Inventory only. Never put vold, its reboot-on-failure rc or any vdc
// invocation into BOOT_INPUTS before device, power and Binder isolation.
// These inputs have no publish destination and are absent on Android.
#[cfg(not(target_os = "android"))]
const VOLD_INVENTORY: [BootInput; 4] = [
    BootInput {
        path: "/system/bin/vdc",
        bytes: 119_496,
        sha256: "6966955df39b4945909372a2ff89f0dbe136d896395462ba200f2cbe075e28f8",
        label: b"u:object_r:vdc_exec:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/bin/vold",
        bytes: 1_125_320,
        sha256: "2c439d2472c81af9aca216c4768ddd1a2eaf9ac37b07107959242ad7e367299b",
        label: b"u:object_r:vold_exec:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/etc/init/vold.rc",
        bytes: 377,
        sha256: "655dabdfc2899115be32ff7ca923070c76443caced6923996fb0a07d42e2097b",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
    BootInput {
        path: "/system/etc/vintf/manifest/android.system.vold-service.xml",
        bytes: 241,
        sha256: "a211b21a679093c11afde045b54113268af6135edfa0d70ecb806a93e5fddd93",
        label: b"u:object_r:system_file:s0\0",
        mode: 0o400,
    },
];

// volddeps.mjs verifies this delta against both recursive ELF closures.
#[cfg(not(target_os = "android"))]
const VOLD_EXTRA_LIBS: &[&str; 9] = &[
    "android.hardware.boot-V1-ndk.so",
    "android.hardware.boot@1.0.so",
    "android.hardware.boot@1.1.so",
    "android.hardware.boot@1.2.so",
    "android.os.statsbootstrap_aidl-cpp.so",
    "libboot_control_client.so",
    "libf2fs_sparseblock.so",
    "libstatsbootstrap.so",
    "libsysutils.so",
];

impl BootInput {
    fn verified_label<'a>(&self, entries: &'a BTreeMap<String, Entry>) -> Result<&'a [u8]> {
        let (origin, mode, group) =
            if matches!(self.path, ODSIGN | APP_PROCESS64 | SUSPEND | SURFACEFLINGER) {
                ("system", 0o755, 2000)
            } else if self.mode & 0o111 != 0 {
                ("apex", 0o755, 2000)
            } else {
                ("system", 0o644, 0)
            };
        self.verify_source(entries, origin, mode, group)
    }

    fn verify_source<'a>(
        &self,
        entries: &'a BTreeMap<String, Entry>,
        origin: &str,
        mode: u16,
        group: u32,
    ) -> Result<&'a [u8]> {
        let e = entries.get(self.path).ok_or("missing boot input")?;
        let label = e.x.get("security.selinux").ok_or("missing boot label")?;
        if e.p != self.path
            || e.o != origin
            || e.t != 'f'
            || e.l.is_some()
            || e.r.is_some()
            || (e.m, e.u, e.g) != (mode, 0, group)
            || e.s != self.bytes
            || e.h.as_deref() != Some(self.sha256)
            || label.as_slice() != self.label
        {
            return Err(format!("invalid boot input {}", self.path).into());
        }
        Ok(label)
    }

    #[cfg(any(test, target_os = "android"))]
    fn destination(&self) -> Result<String> {
        if let Some(path) = self.path.strip_prefix("/apex/") {
            let (module, name) = path
                .split_once("@374399999/bin/")
                .ok_or("invalid boot tool")?;
            if !BASE.contains(&module) || !leaf(name) {
                return Err("invalid boot tool path".into());
            }
            Ok(format!("{TREE}/{module}/bin/{name}"))
        } else if matches!(self.path, ODSIGN | ODSIGN_RC)
            || (self.path == APP_PROCESS64 && self.mode == 0o500)
            || (matches!(self.path, SUSPEND | SURFACEFLINGER) && self.mode == 0o555)
            || (matches!(self.path, SUSPEND_RC | SUSPEND_VINTF | SURFACEFLINGER_RC)
                && self.mode == 0o400)
            || (self.path == "/system/framework/framework-res.apk" && self.mode == 0o444)
            || (self.mode == 0o400
                && matches!(
                    self.path,
                    "/system/etc/boot-image.bprof"
                        | "/system/etc/boot-image.prof"
                        | "/system/etc/dirty-image-objects"
                        | "/system/etc/preloaded-classes"
                        | "/system/etc/cgroups.json"
                        | "/system/etc/task_profiles.json"
                        | "/system/etc/selinux/plat_seapp_contexts"
                ))
        {
            Ok(self.path[1..].to_owned())
        } else if let Some(name) = self.path.strip_prefix("/system/framework/") {
            if !leaf(name) || !name.ends_with(".jar") || self.mode != 0o444 {
                return Err("invalid system framework input".into());
            }
            Ok(format!("system/framework/{name}"))
        } else {
            let name = self
                .path
                .strip_prefix("/system/etc/classpaths/")
                .ok_or("invalid fragment")?;
            if !leaf(name) || !name.ends_with(".pb") {
                return Err("invalid classpath fragment".into());
            }
            Ok(format!("system/etc/classpaths/{name}"))
        }
    }
}

// Union of the two pinned ARM64 DT_NEEDED closures, keeping the ART namespace
// separate from the platform (both provide libbase.so and libc++.so). The
// digest of index.jsonl pins each library's digest, size and original xattr.
const OD_LIBS: &[(&str, &str, &[&str])] = &[
    (
        "/apex/com.android.art@374399999/lib64",
        "openavm-runtime-payload/com.android.art/lib64",
        &[
            "libart.so",
            "libartbase.so",
            "libartpalette.so",
            "libarttools.so",
            "libbase.so",
            "libc++.so",
            "libdexfile.so",
            "liblz4.so",
            "liblzma.so",
            "libnativebridge.so",
            "libnativeloader.so",
            "libprofile.so",
            "libsigchain.so",
            "libunwindstack.so",
        ],
    ),
    (
        "/apex/com.android.os.statsd@374399999/lib64",
        "openavm-runtime-payload/com.android.os.statsd/lib64",
        &["libstatspull.so", "libstatssocket.so"],
    ),
    (
        "/apex/com.android.runtime@1/lib64/bionic",
        "openavm-runtime-payload/content/lib64/bionic",
        &["libc.so", "libdl_android.so", "libdl.so", "libm.so"],
    ),
    (
        "/system/lib64",
        "system/lib64",
        &[
            "android.hardware.security.keymint-V1-cpp.so",
            "android.hardware.security.secureclock-V1-cpp.so",
            "android.system.keystore2-V1-cpp.so",
            "heapprofd_client_api.so",
            "ld-android.so",
            "libbase.so",
            "libbinder_ndk.so",
            "libbinder.so",
            "libc++.so",
            "libcom_android_compos_key_cache.so",
            "libcrypto_utils.so",
            "libcrypto.so",
            "libcutils.so",
            "libfsverity.so",
            "liblog.so",
            "liblogwrap.so",
            "liblzma.so",
            "libprocinfo.so",
            "libprotobuf-cpp-lite-7.36.2.so",
            "libselinux.so",
            "libunwindstack.so",
            "libutils.so",
            "libz.so",
        ],
    ),
];

// Platform DT_NEEDED dependencies of app_process64 and the original
// public.libraries.txt preloads. Verify with zygotedeps.mjs against the
// pinned AppOS export. APEX libraries stay in their own namespaces.
const ZYGOTE_LIBS: &[&str; 275] = &[
    "aaudio-aidl-cpp.so",
    "aconfig_mediacodec_flags_c_lib.so",
    "aconfig_text_flags_c_lib.so",
    "aconfig_view_flags_c_lib.so",
    "android.companion.virtual.virtualdevice_aidl-cpp.so",
    "android.content.res.flags-aconfig-cc.so",
    "android.database.sqlite-aconfig-cc.so",
    "android.hardware.camera.common@1.0.so",
    "android.hardware.camera.device@3.2.so",
    "android.hardware.cas.native@1.0.so",
    "android.hardware.cas@1.0.so",
    "android.hardware.common-V2-cpp.so",
    "android.hardware.common-V2-ndk.so",
    "android.hardware.common.fmq-V1-cpp.so",
    "android.hardware.common.fmq-V1-ndk.so",
    "android.hardware.contexthub-V5-ndk.so",
    "android.hardware.drm-V3-ndk.so",
    "android.hardware.drm.common-V1-cpp.so",
    "android.hardware.drm.common-V1-ndk.so",
    "android.hardware.drm@1.0.so",
    "android.hardware.drm@1.1.so",
    "android.hardware.drm@1.2.so",
    "android.hardware.drm@1.3.so",
    "android.hardware.drm@1.4.so",
    "android.hardware.graphics.allocator-V2-ndk.so",
    "android.hardware.graphics.allocator@4.0.so",
    "android.hardware.graphics.bufferqueue@1.0.so",
    "android.hardware.graphics.bufferqueue@2.0.so",
    "android.hardware.graphics.common-V7-ndk.so",
    "android.hardware.graphics.common@1.0.so",
    "android.hardware.graphics.common@1.1.so",
    "android.hardware.graphics.common@1.2.so",
    "android.hardware.graphics.composer3-V6-ndk.so",
    "android.hardware.graphics.mapper@4.0.so",
    "android.hardware.media.bufferpool2-V2-ndk.so",
    "android.hardware.media.bufferpool@2.0.so",
    "android.hardware.media.c2-V2-ndk.so",
    "android.hardware.media.c2@1.0.so",
    "android.hardware.media.c2@1.1.so",
    "android.hardware.media.c2@1.2.so",
    "android.hardware.media.omx@1.0.so",
    "android.hardware.media@1.0.so",
    "android.hardware.memtrack-V1-ndk.so",
    "android.hardware.power-V7-ndk.so",
    "android.hardware.power@1.0.so",
    "android.hardware.power@1.1.so",
    "android.hardware.power@1.2.so",
    "android.hardware.power@1.3.so",
    "android.hardware.renderscript@1.0.so",
    "android.hidl.allocator@1.0.so",
    "android.hidl.memory.token@1.0.so",
    "android.hidl.memory@1.0.so",
    "android.hidl.safe_union@1.0.so",
    "android.hidl.token@1.0-utils.so",
    "android.hidl.token@1.0.so",
    "android.media.audio-aconfig-cc.so",
    "android.media.audio.common.types-V6-cpp.so",
    "android.media.audiopolicy-aconfig-cc.so",
    "android.os.flags-aconfig-cc.so",
    "android.system.suspend-V1-ndk.so",
    "audio-permission-aidl-cpp.so",
    "audioclient-types-aidl-cpp.so",
    "audioflinger-aidl-cpp.so",
    "audiopolicy-aidl-cpp.so",
    "audiopolicy-types-aidl-cpp.so",
    "av-types-aidl-cpp.so",
    "camera_platform_flags_c_lib.so",
    "capture_state_listener-aidl-cpp.so",
    "chre_flags_c_lib.so",
    "com.android.media.aaudio-aconfig-cc.so",
    "com.android.media.audio-aconfig-cc.so",
    "com.android.media.audioclient-aconfig-cc.so",
    "com.android.media.audioserver-aconfig-cc.so",
    "com.android.window.flags.window-aconfig_flags_c_lib.so",
    "contexthub_data_flow.so",
    "dynamic_instrumentation_manager_aidl-cpp.so",
    "effect-aidl-cpp.so",
    "framework-permission-aidl-cpp.so",
    "graphicbuffersource-aidl-ndk.so",
    "graphicsenv_flags_c_lib.so",
    "hwui_flags_cc_lib.so",
    "lib-camera-compatibility-info-api.so",
    "lib-platform-compat-native-api.so",
    "libEGL.so",
    "libETC1.so",
    "libGLESv1_CM.so",
    "libGLESv2.so",
    "libGLESv3.so",
    "libOpenMAXAL.so",
    "libOpenSLES.so",
    "libRS.so",
    "libSurfaceFlingerProp.so",
    "libaaudio.so",
    "libaaudio_internal_builder.so",
    "libaaudio_internal_core.so",
    "libaaudio_internal_fifo.so",
    "libaaudio_internal_legacy.so",
    "libaaudio_internal_mmap.so",
    "libaaudio_internal_utils.so",
    "libaconfig_storage_read_api_cc.so",
    "libactivitymanager_aidl.so",
    "libamidi.so",
    "libandroid.so",
    "libandroid_runtime.so",
    "libandroidfw.so",
    "libapexsupport.so",
    "libappfuse.so",
    "libarchivestager.so",
    "libaudio_aidl_conversion_common_cpp_system.so",
    "libaudiobase.so",
    "libaudioclient.so",
    "libaudioclient_aidl_conversion.so",
    "libaudioeffect_jni.so",
    "libaudiofoundation.so",
    "libaudiomanager.so",
    "libaudiopolicy.so",
    "libaudioutils.so",
    "libbase.so",
    "libbattery.so",
    "libbinder.so",
    "libbinder_ndk.so",
    "libbinderdebug.so",
    "libbpf_bcc.so",
    "libbpf_minimal.so",
    "libc++.so",
    "libcamera2ndk.so",
    "libcamera_client.so",
    "libcamera_metadata.so",
    "libcameracompatbilityinfo.so",
    "libclang_rt.ubsan_standalone-aarch64-android.so",
    "libcodec2.so",
    "libcodec2_aidl_client.so",
    "libcodec2_client.so",
    "libcodec2_hal_common.so",
    "libcodec2_hidl_client@1.0.so",
    "libcodec2_vndk.so",
    "libcore_jni_flags_c.so",
    "libcrypto.so",
    "libcutils.so",
    "libdataloader.so",
    "libdatasource.so",
    "libdebuggerd_client.so",
    "libdebugstore_cxx.so",
    "libdmabufheap.so",
    "libdng_sdk.so",
    "libdrmframework.so",
    "libdrmframework_jni.so",
    "libdrmframeworkcommon.so",
    "libegl_flags.so",
    "libelfutils.so",
    "libexpat.so",
    "libfmq.so",
    "libft2.so",
    "libgralloctypes.so",
    "libgraphicsenv.so",
    "libgui.so",
    "libguiflags.so",
    "libhardware.so",
    "libhardware_legacy.so",
    "libharfbuzz_ng.so",
    "libharfbuzz_subset.so",
    "libhidlallocatorutils.so",
    "libhidlbase.so",
    "libhidlmemory.so",
    "libhwui.so",
    "libimage_io.so",
    "libimg_utils.so",
    "libincfs.so",
    "libinput.so",
    "libjnigraphics.so",
    "libjpeg.so",
    "libjpegdecoder.so",
    "libjpegencoder.so",
    "libjxl.so",
    "liblog.so",
    "liblzma.so",
    "libmedia.so",
    "libmedia_codeclist.so",
    "libmedia_codeclist_capabilities.so",
    "libmedia_helper.so",
    "libmedia_jni.so",
    "libmedia_jni_utils.so",
    "libmedia_omx.so",
    "libmedia_omx_client.so",
    "libmediadrm.so",
    "libmediadrmmetrics_consumer.so",
    "libmediadrmmetrics_full.so",
    "libmediadrmmetrics_lite.so",
    "libmediametrics.so",
    "libmediandk.so",
    "libmediandk_utils.so",
    "libmediautils.so",
    "libmeminfo.so",
    "libmemorybudgetmanager.so",
    "libmemtrack.so",
    "libmemunreachable.so",
    "libminikin.so",
    "libmtp.so",
    "libnativebridge_lazy.so",
    "libnativedisplay.so",
    "libnativeloader_lazy.so",
    "libnativewindow.so",
    "libnetd_client.so",
    "libnetdutils.so",
    "libpdfium.so",
    "libperfetto_c.so",
    "libperfetto_framework_jni.so",
    "libpermission.so",
    "libpiex.so",
    "libpng.so",
    "libpowermanager.so",
    "libprocessgroup.so",
    "libprocessgroup_flags_c.so",
    "libprocessgroup_platform.so",
    "libprocinfo.so",
    "libprotobuf-cpp-full-7.36.2.so",
    "libprotobuf-cpp-lite-7.36.2.so",
    "libprotolog.so",
    "librs_jni.so",
    "librtp_jni.so",
    "libselinux.so",
    "libsensor.so",
    "libsfplugin_ccodec.so",
    "libsfplugin_ccodec_utils.so",
    "libshmemcompat.so",
    "libshmemutil.so",
    "libskia_fontations_rust_ffi.so",
    "libskia_png_rust_ffi.so",
    "libsonivox.so",
    "libsoundpool.so",
    "libspeexresampler.so",
    "libsqlite.so",
    "libstagefright.so",
    "libstagefright_aidl_bufferpool2.so",
    "libstagefright_amrnb_common.so",
    "libstagefright_bufferpool@2.0.1.so",
    "libstagefright_bufferqueue_helper.so",
    "libstagefright_codecbase.so",
    "libstagefright_foundation.so",
    "libstagefright_framecapture_utils.so",
    "libstagefright_graphicbuffersource_aidl.so",
    "libstagefright_http_support.so",
    "libstagefright_omx_utils.so",
    "libstagefright_surface_utils.so",
    "libstagefright_xmlparser.so",
    "libstdc++.so",
    "libsync.so",
    "libtimeinstate.so",
    "libtinyxml2.so",
    "libtracing_perfetto.so",
    "libui.so",
    "libultrahdr.so",
    "libunwindstack.so",
    "libusbhost.so",
    "libutils.so",
    "libutilscallstack.so",
    "libvintf.so",
    "libvintf_jni.so",
    "libvndksupport.so",
    "libvulkan.so",
    "libwebviewchromium_loader.so",
    "libwebviewchromium_plat_support.so",
    "libwilhelm.so",
    "libz.so",
    "libziparchive.so",
    "media_metrics_aidl_interface-V1-ndk.so",
    "media_quality_aidl_interface-cpp.so",
    "mediametricsservice-aidl-V1-ndk.so",
    "packagemanager_aidl-cpp.so",
    "process_info_service_aidl-cpp.so",
    "pw_allocator.so",
    "server_configurable_flags.so",
    "shared-file-region-aidl-cpp.so",
    "spatializer-aidl-cpp.so",
    "volumegroupcallback-aidl-cpp.so",
];

// The original EGL loader resolves these at run time via ro.hardware.egl.
// Neither DT_NEEDED on the EGL wrapper nor public.libraries.txt lists them.
const ANGLE_LIBS: &[&str; 3] = &[
    "libEGL_angle.so",
    "libGLESv1_CM_angle.so",
    "libGLESv2_angle.so",
];

// SystemServer.run loads libandroid_servers.so after the fork. Only add its
// platform closure beyond Zygote. system-server-deps.mjs checks the original
// ELF files, keeping the APEX providers (including adbd) module-qualified.
const SYSTEM_SERVER_LIBS: &[&str; 70] = &[
    "aconfig_libgui_flags_c_lib.so",
    "adb_jni_pairing_server_flags_cc_lib.so",
    "android.frameworks.sensorservice-V1-ndk.so",
    "android.frameworks.sensorservice@1.0.so",
    "android.frameworks.stats-V3-ndk.so",
    "android.hardware.audio.common@2.0.so",
    "android.hardware.broadcastradio@1.0.so",
    "android.hardware.broadcastradio@1.1.so",
    "android.hardware.contexthub@1.0.so",
    "android.hardware.gnss-V8-cpp.so",
    "android.hardware.gnss.measurement_corrections@1.0.so",
    "android.hardware.gnss.measurement_corrections@1.1.so",
    "android.hardware.gnss.visibility_control@1.0.so",
    "android.hardware.gnss@1.0.so",
    "android.hardware.gnss@1.1.so",
    "android.hardware.gnss@2.0.so",
    "android.hardware.gnss@2.1.so",
    "android.hardware.input.common-V1-ndk.so",
    "android.hardware.input.processor-V1-ndk.so",
    "android.hardware.power.stats-V1-ndk.so",
    "android.hardware.power.stats@1.0.so",
    "android.hardware.sensors-V3-ndk.so",
    "android.hardware.sensors@1.0.so",
    "android.hardware.sensors@2.0.so",
    "android.hardware.sensors@2.1.so",
    "android.hardware.thermal-V3-ndk.so",
    "android.hardware.thermal@1.0.so",
    "android.hardware.tv.input-V4-ndk.so",
    "android.hardware.tv.input@1.0.so",
    "android.hardware.vibrator-V5-ndk.so",
    "android.media.audio.common.types-V6-ndk.so",
    "android.os.vibrator.flags-aconfig-cc.so",
    "android.server.display.flags-aconfig-cc.so",
    "android.system.suspend.control-V1-cpp.so",
    "android.system.suspend.control.internal-cpp.so",
    "android_location_flags_c_lib.so",
    "attentionmanager_native_aidl-cpp.so",
    "com.android.server.inputflinger-ndk.so",
    "input_vibration_aidl-cpp.so",
    "libandroid_servers.so",
    "libattention_native.so",
    "libbatterystats_aidl.so",
    "libbindernetlink.so",
    "libcap.so",
    "libchrome.so",
    "libinputconfig.so",
    "libinputflinger.so",
    "libinputreporter.so",
    "libinputservice.so",
    "libjsoncpp.so",
    "libkll.so",
    "libmemevents.so",
    "libmemtrackproxy.so",
    "libnetutils.so",
    "libnl.so",
    "libprotoutil.so",
    "libpsi.so",
    "libsensorprivacy.so",
    "libsensorservice.so",
    "libsensorserviceaidl.so",
    "libsensorservicehidl.so",
    "libservices.core-gnss.so",
    "libstatshidl.so",
    "libstatslog_inputflinger.so",
    "libstatslog_surfaceflinger.so",
    "libtimestats_atoms_proto.so",
    "libtinyalsa.so",
    "libvibrationflinger.so",
    "service.incremental.so",
    "virtual_input_aidl-cpp.so",
];

// Platform delta beyond Zygote and system_server. These are the Guest
// compositor's client libraries, not Vendor HAL services.
const SURFACEFLINGER_LIBS: &[&str; 12] = &[
    "android.adpf.sessionmanager_aidl-ndk.so",
    "android.hardware.graphics.allocator@2.0.so",
    "android.hardware.graphics.allocator@3.0.so",
    "android.hardware.graphics.composer@2.1.so",
    "android.hardware.graphics.composer@2.2.so",
    "android.hardware.graphics.composer@2.3.so",
    "android.hardware.graphics.composer@2.4.so",
    "android.hardware.graphics.mapper@2.0.so",
    "android.hardware.graphics.mapper@3.0.so",
    "android.os.statsbootstrap_aidl-cpp.so",
    "libstatsbootstrap.so",
    "libstatslog_surfaceflinger_bootstrap.so",
];

// The pinned SurfaceFlinger RC restarts Zygote when the compositor exits.
// Keep the original service and its entire delta exclusive to the graphics run.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Stage {
    Standard,
    Graphics,
}

fn boot_files(stage: Stage) -> impl Iterator<Item = &'static BootInput> {
    BOOT_INPUTS.iter().filter(move |input| {
        stage == Stage::Graphics || !matches!(input.path, SURFACEFLINGER | SURFACEFLINGER_RC)
    })
}

#[cfg(any(test, target_os = "android"))]
fn graphics_destinations() -> impl Iterator<Item = String> {
    [SURFACEFLINGER, SURFACEFLINGER_RC]
        .into_iter()
        .map(|path| path[1..].to_owned())
        .chain(
            SURFACEFLINGER_LIBS
                .iter()
                .map(|name| format!("system/lib64/{name}")),
        )
}

// The same system inode can serve odsign, Zygote and APEX symlinks. Visit
// each output once so create_new on the inode label remains fail-closed.
fn boot_libraries(
    stage: Stage,
) -> impl Iterator<Item = (&'static str, &'static str, &'static str)> {
    let graphics = match stage {
        Stage::Standard => &[][..],
        Stage::Graphics => SURFACEFLINGER_LIBS.as_slice(),
    };
    let od = OD_LIBS
        .iter()
        .flat_map(|&(source, dest, names)| names.iter().map(move |&name| (source, dest, name)));
    let additional = ZYGOTE_LIBS
        .iter()
        .chain(ANGLE_LIBS)
        .chain(["libcompiler_rt.so"].iter())
        .chain(SYSTEM_SERVER_LIBS)
        .chain(graphics)
        .copied()
        .filter(|name| {
            !OD_LIBS
                .iter()
                .any(|&(source, _, existing)| source == "/system/lib64" && existing.contains(name))
        })
        .map(|name| ("/system/lib64", "system/lib64", name));
    od.chain(additional)
}

const LIB_LABEL: &[u8] = b"u:object_r:system_lib_file:s0\0";

fn boot_library<'a>(entries: &'a BTreeMap<String, Entry>, source: &str) -> Result<&'a Entry> {
    let e = entries.get(source).ok_or("missing boot library")?;
    let (origin, id) = if source.starts_with("/system/lib64/") {
        ("system", 0)
    } else {
        ("apex", 1000)
    };
    if e.p != source
        || e.o != origin
        || e.t != 'f'
        || e.l.is_some()
        || e.r.is_some()
        || (e.m, e.u, e.g) != (0o644, id, id)
        || !(1..=32 << 20).contains(&e.s)
        || !e
            .h
            .as_ref()
            .is_some_and(|h| h.len() == 64 && h.bytes().all(|b| b.is_ascii_hexdigit()))
        || e.x.get("security.selinux").map(Vec::as_slice) != Some(LIB_LABEL)
    {
        return Err(format!("unexpected boot library {source}").into());
    }
    Ok(e)
}

#[cfg(any(test, target_os = "android"))]
pub fn run_id(id: &str) -> bool {
    id.len() == 36
        && id.bytes().enumerate().all(|(i, b)| match i {
            8 | 13 | 18 | 23 => b == b'-',
            _ => b.is_ascii_digit() || (b'a'..=b'f').contains(&b),
        })
}

fn leaf(name: &str) -> bool {
    !matches!(name, "" | "." | "..")
        && name.len() <= 255
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_+@.-".contains(&b))
}

fn archive(module: &ApexFact) -> Result<String> {
    let name = &module.name;
    if !leaf(name) || !name.starts_with("com.android.") {
        return Err("invalid package name".into());
    }
    let (partition, file) = module
        .file
        .rsplit_once('/')
        .ok_or("missing package directory")?;
    if file != format!("{name}.apex") && file != format!("{name}.capex") {
        return Err("package name mismatch".into());
    }
    let dir = match partition {
        "/system/apex" => "system/apex",
        "/system/system_ext/apex" => "system_ext/apex",
        _ => return Err("unsupported package partition".into()),
    };
    Ok(format!("{dir}/{name}.apex"))
}

// Only these two additional payloads contain symlinks. Like the existing
// runtime, they are at depth two in both the staging and mounted trees.
fn library_link(module: &str, relative: &str, target: Option<&str>) -> Result<String> {
    let lib = relative
        .strip_prefix("lib64/")
        .ok_or("unexpected APEX link")?;
    if !matches!(module, "com.android.compos" | "com.android.virt")
        || !leaf(lib)
        || !lib.ends_with(".so")
        || target != Some(format!("/system/{relative}").as_str())
    {
        return Err("unsafe APEX library link".into());
    }
    Ok(format!("../../../system/{relative}"))
}

const FONT_DIR: &str = "/system/fonts";
const FONT_XML: &str = "/system/etc/fonts.xml";
const FALLBACK_XML: &str = "/system/etc/font_fallback.xml";
const EMOJI_HASH: &str = "5ca3f637dfebc8da8f887ffc4e5fcd433802f93994f813f7ff9f179e6a8dd625";
const EMOJI_BYTES: u64 = 218_345_004;

// Do not raise the general blob limit for the large color emoji typeface.
fn allowed_size(hash: &str, bytes: u64) -> bool {
    if hash == EMOJI_HASH {
        bytes == EMOJI_BYTES
    } else {
        bytes <= 80 << 20
    }
}

fn check_font_entry(e: &Entry) -> Result<()> {
    let label: &[u8] = if e.p == FALLBACK_XML {
        b"u:object_r:system_font_fallback_file:s0\0"
    } else {
        b"u:object_r:system_file:s0\0"
    };
    if e.o != "system"
        || (e.u, e.g) != (0, 0)
        || e.r.is_some()
        || e.x.get("security.selinux").map(Vec::as_slice) != Some(label)
    {
        return Err("invalid font metadata".into());
    }
    if e.p == FONT_DIR {
        if e.t != 'd' || e.m != 0o755 || e.l.is_some() || e.h.is_some() {
            return Err("invalid font directory".into());
        }
        return Ok(());
    }
    if e.m != 0o644 {
        return Err("invalid font mode".into());
    }
    if !matches!(e.p.as_str(), FONT_XML | FALLBACK_XML) {
        let name =
            e.p.strip_prefix("/system/fonts/")
                .ok_or("invalid font path")?;
        if !leaf(name) || !matches!(name.rsplit_once('.'), Some((_, "ttf" | "ttc" | "otf"))) {
            return Err("invalid font name".into());
        }
        if matches!(name, "DroidSans.ttf" | "DroidSans-Bold.ttf") {
            if e.t != 'l' || e.l.as_deref() != Some("Roboto-Regular.ttf") || e.h.is_some() {
                return Err("invalid font alias".into());
            }
            return Ok(());
        }
    }
    let hash = e.h.as_deref().ok_or("missing font hash")?;
    if e.t != 'f'
        || e.l.is_some()
        || e.s == 0
        || !allowed_size(hash, e.s)
        || hash.len() != 64
        || !hash.bytes().all(|b| b.is_ascii_hexdigit())
    {
        return Err("invalid font file".into());
    }
    Ok(())
}

// SHA-256 of the selected AppOS index.jsonl lines in original key order,
// including LF. Pin every name, alias target, owner, size, xattr and digest.
fn font_plan(entries: &BTreeMap<String, Entry>) -> Result<Vec<&Entry>> {
    use sha2::{Digest, Sha256};
    let mut selected = Vec::new();
    let mut manifest = Sha256::new();
    let mut bytes = 0_u64;
    for (path, e) in entries {
        if !matches!(path.as_str(), FONT_DIR | FONT_XML | FALLBACK_XML)
            && !path.starts_with("/system/fonts/")
        {
            continue;
        }
        if path != &e.p {
            return Err("misdirected font entry".into());
        }
        check_font_entry(e)?;
        manifest.update(e.json());
        manifest.update(b"\n");
        if e.t == 'f' {
            bytes = bytes.checked_add(e.s).ok_or("font size overflow")?;
        }
        selected.push(e);
    }
    if selected.len() != 212
        || bytes != 311_724_093
        || format!("{:x}", manifest.finalize())
            != "8cbdaaa49d7c788cf98ac8c3602855a9ab478c5e5638a025441fbcee52e78b4c"
    {
        return Err("unexpected font inventory".into());
    }
    Ok(selected)
}

// SystemServer starts SystemConfig before loading its JNI library. Include
// the platform's own policy only, never substitute device/vendor declarations.
const SYSTEM_CONFIG_DIRS: [&str; 2] = ["/system/etc/permissions", "/system/etc/sysconfig"];
const SYSTEM_CONFIG_SHA256: &str =
    "230b752d2cbedce82d6ccce56228ea45843633c6c01d7ae9bbc5a360afb46da4";

fn check_system_config(e: &Entry) -> Result<()> {
    let (dir, name) = e.p.rsplit_once('/').ok_or("invalid SystemConfig path")?;
    if !SYSTEM_CONFIG_DIRS.contains(&dir)
        || !leaf(name)
        || !name.ends_with(".xml")
        || e.o != "system"
        || e.t != 'f'
        || e.l.is_some()
        || e.r.is_some()
        || (e.m, e.u, e.g) != (0o644, 0, 0)
        || !(1..=127_055).contains(&e.s)
        || !e
            .h
            .as_ref()
            .is_some_and(|h| h.len() == 64 && h.bytes().all(|b| b.is_ascii_hexdigit()))
        || e.x.get("security.selinux").map(Vec::as_slice) != Some(b"u:object_r:system_file:s0\0")
    {
        return Err(format!("invalid SystemConfig entry {}", e.p).into());
    }
    Ok(())
}

fn system_config_plan(entries: &BTreeMap<String, Entry>) -> Result<Vec<&Entry>> {
    use sha2::{Digest, Sha256};
    let mut selected = Vec::new();
    let mut manifest = Sha256::new();
    for dir in SYSTEM_CONFIG_DIRS {
        let prefix = format!("{dir}/");
        for (path, e) in entries.range(prefix.clone()..) {
            if !path.starts_with(&prefix) {
                break;
            }
            if path != &e.p {
                return Err("misdirected SystemConfig entry".into());
            }
            check_system_config(e)?;
            manifest.update(e.json());
            manifest.update(b"\n");
            selected.push(e);
        }
    }
    if selected.len() != 28 || format!("{:x}", manifest.finalize()) != SYSTEM_CONFIG_SHA256 {
        return Err("unexpected SystemConfig inventory".into());
    }
    Ok(selected)
}

// The caller has already pinned the digest of the complete index, including
// all owner/mode bits, xattrs and link targets. Validate the layout on the
// host as well, without needing Windows symlink privileges.
pub fn plan<'a>(
    store: &'a Store,
    modules: &[ApexFact],
    stage: Stage,
) -> Result<BTreeMap<String, &'a Entry>> {
    font_plan(&store.entries)?;
    system_config_plan(&store.entries)?;
    #[cfg(not(target_os = "android"))]
    {
        for input in &VOLD_INVENTORY {
            if input.path.starts_with("/system/bin/") {
                input.verify_source(&store.entries, "system", 0o755, 2000)?;
            } else {
                input.verified_label(&store.entries)?;
            }
        }
        for name in VOLD_EXTRA_LIBS {
            boot_library(&store.entries, &format!("/system/lib64/{name}"))?;
        }
    }
    for input in boot_files(stage) {
        input.verified_label(&store.entries)?;
    }
    for (source, _, name) in boot_libraries(stage) {
        boot_library(&store.entries, &format!("{source}/{name}"))?;
    }
    let mut items = BTreeMap::new();
    let (mut dirs, mut files, mut links, mut bytes) = (0, 0, 0, 0_u64);
    let mut base = 0;
    for m in modules {
        archive(m)?;
        if BASE.contains(&m.name.as_str()) {
            base += 1;
            continue;
        }
        let prefix = format!("/apex/{}@{}", m.name, m.version);
        if !store
            .entries
            .get(&prefix)
            .is_some_and(|entry| entry.t == 'd')
        {
            return Err("missing APEX payload root".into());
        }
        for (key, entry) in store.entries.range(prefix.clone()..) {
            if !key.starts_with(&prefix) {
                break;
            }
            let tail = &key[prefix.len()..];
            let relative = if tail.is_empty() {
                ""
            } else {
                let rest = tail.strip_prefix('/').ok_or("invalid APEX root")?;
                if !rest.split('/').all(leaf) {
                    return Err(format!("invalid payload path {key}").into());
                }
                rest
            };
            if entry.o != "apex" || entry.p != *key {
                return Err("incorrect payload source".into());
            }
            match entry.t {
                'd' => dirs += 1,
                'f' if entry.s <= 32 << 20 && entry.h.is_some() => {
                    files += 1;
                    bytes = bytes.checked_add(entry.s).ok_or("payload size overflow")?;
                }
                'l' => {
                    library_link(&m.name, relative, entry.l.as_deref())?;
                    let target = entry.l.as_ref().ok_or("missing link target")?;
                    if !store
                        .entries
                        .get(target)
                        .is_some_and(|entry| entry.t == 'f' && entry.o == "system")
                    {
                        return Err(format!("invalid system library {target}").into());
                    }
                    links += 1;
                }
                _ => return Err(format!("unsupported payload entry {key}").into()),
            }
            let path = format!("{TREE}/{}{tail}", m.name);
            if items.insert(path, entry).is_some() {
                return Err("duplicate payload output".into());
            }
        }
    }
    if modules.len() != 44
        || base != BASE.len()
        || (dirs, files, links, bytes) != (339, 2131, 20, 687_056_293)
    {
        return Err(format!("unexpected extra APEX set {dirs}/{files}/{links}/{bytes}").into());
    }
    Ok(items)
}

#[cfg(target_os = "android")]
pub use android::{check_root, publish};

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use crate::apexstore;
    use sha2::{Digest, Sha256};
    use std::{
        ffi::CString,
        fs::{self, File, OpenOptions, Permissions},
        io::{self, Seek, Write},
        os::unix::{
            ffi::OsStrExt,
            fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt, symlink},
        },
        path::Path,
    };

    fn private_dir(path: &Path) -> Result<()> {
        fs::DirBuilder::new().mode(0o700).create(path)?;
        Ok(())
    }

    pub fn check_root(root: &Path) -> Result<()> {
        if root.canonicalize()? != root {
            return Err("non-canonical run root".into());
        }
        let owner = fs::symlink_metadata(root)?.uid();
        for part in [
            "",
            TREE,
            "system",
            "system/bin",
            "system/etc",
            "system/etc/selinux",
            "system/etc/init",
            "system/etc/vintf",
            "system/etc/vintf/manifest",
            "openavm-runtime-payload/com.android.sdkext/bin",
            "openavm-runtime-payload/com.android.art/bin",
            "openavm-runtime-payload/com.android.art/lib64",
            "openavm-runtime-payload/com.android.os.statsd/lib64",
            "openavm-runtime-payload/content/lib64",
            "openavm-runtime-payload/content/lib64/bionic",
            "system/lib64",
            "system/apex",
            "system_ext",
        ] {
            let meta = fs::symlink_metadata(root.join(part))?;
            if !meta.is_dir() || meta.uid() != owner || meta.mode() & 0o022 != 0 {
                return Err(format!("unsafe startup directory {part}").into());
            }
        }
        // A reused tree must never import a previous graphics run into a
        // standard run, even through dangling links. Both modes start clean.
        for path in graphics_destinations() {
            match fs::symlink_metadata(root.join(&path)) {
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                Err(e) => return Err(e.into()),
                Ok(_) => return Err(format!("preexisting graphics input {path}").into()),
            }
        }
        for module in BASE {
            let name = if module == "com.android.runtime" {
                "content"
            } else {
                module
            };
            let meta = fs::symlink_metadata(root.join(TREE).join(name))?;
            if !meta.is_dir() || meta.uid() != owner || meta.mode() & 0o022 != 0 {
                return Err(format!("unsafe base tree {name}").into());
            }
        }
        Ok(())
    }

    fn verified(path: &Path, hash: &str, owner: u32, readonly: bool) -> Result<File> {
        let mut file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(path)?;
        let meta = file.metadata()?;
        if !meta.is_file()
            || meta.uid() != owner
            || meta.nlink() != 1
            || !allowed_size(hash, meta.len())
            || (readonly && !meta.permissions().readonly())
        {
            return Err(format!("bad staged file {}", path.display()).into());
        }
        let mut check = Sha256::new();
        io::copy(&mut file, &mut check)?;
        if format!("{:x}", check.finalize()) != hash {
            return Err(format!("staged digest mismatch {}", path.display()).into());
        }
        Ok(file)
    }

    fn write_label(root: &Path, meta: &fs::Metadata, label: &[u8]) -> Result<()> {
        let name = format!(".label-{:x}-{:x}", meta.dev(), meta.ino());
        let mut sidecar = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o400)
            .open(root.join(name))?;
        sidecar.write_all(label)?;
        Ok(())
    }

    fn boot_inputs(root: &Path, store: &Store, owner: u32, stage: Stage) -> Result<()> {
        // Normalize the GSI's /etc alias to a private, relative link.
        let etc = store.entries.get("/etc").ok_or("missing /etc link")?;
        if etc.t != 'l' || etc.l.as_deref() != Some("/system/etc") {
            return Err("bad system config alias".into());
        }
        symlink("system/etc", root.join("etc"))?;
        private_dir(&root.join("system/bin/hw"))?;
        private_dir(&root.join("system/etc/classpaths"))?;
        private_dir(&root.join("system/framework"))?;
        for dir in SYSTEM_CONFIG_DIRS {
            private_dir(&root.join(&dir[1..]))?;
        }
        for e in system_config_plan(&store.entries)? {
            let path = root.join(&e.p[1..]);
            let hash = e.h.as_deref().ok_or("missing SystemConfig hash")?;
            install(store, &path, hash, owner, false, false)?;
            let file = verified(&path, hash, owner, true)?;
            let meta = file.metadata()?;
            if meta.len() != e.s || meta.mode() & 0o7777 != 0o400 {
                return Err(format!("invalid SystemConfig inode {}", e.p).into());
            }
            file.set_permissions(Permissions::from_mode(0o444))?;
            write_label(
                root,
                &meta,
                e.x.get("security.selinux")
                    .ok_or("missing SystemConfig label")?,
            )?;
        }
        for input in boot_files(stage) {
            let label = input.verified_label(&store.entries)?;
            let path = root.join(input.destination()?);
            // Never reuse a pre-existing service executable or declaration.
            // install(..., last=false) creates each destination exclusively.
            if matches!(
                input.path,
                SUSPEND | SUSPEND_RC | SUSPEND_VINTF | SURFACEFLINGER | SURFACEFLINGER_RC
            ) || (input.path.starts_with("/system/") && !path.try_exists()?)
            {
                // Keep the blob for other references in the remaining APEX plan.
                install(
                    store,
                    &path,
                    input.sha256,
                    owner,
                    input.mode & 0o111 != 0,
                    false,
                )?;
            }
            let file = verified(&path, input.sha256, owner, true)?;
            let meta = file.metadata()?;
            if meta.len() != input.bytes || meta.mode() & 0o7777 != input.mode & 0o700 {
                return Err(format!("unexpected boot inode {}", input.path).into());
            }
            // Unprivileged Guest services need execute permission on their
            // original program. The enclosing host tree remains app-private.
            file.set_permissions(Permissions::from_mode(input.mode))?;
            write_label(root, &meta, label)?;
        }
        for (source, dest, name) in boot_libraries(stage) {
            let e = boot_library(&store.entries, &format!("{source}/{name}"))?;
            let hash = e.h.as_deref().ok_or("missing library hash")?;
            let path = root.join(dest).join(name);
            // Base APEX libraries are already present. A platform DSO may
            // also be shared by the original Keystore or a compos link.
            if source == "/system/lib64" && !path.try_exists()? {
                install(store, &path, hash, owner, false, false)?;
            }
            let file = verified(&path, hash, owner, true)?;
            let meta = file.metadata()?;
            if meta.len() != e.s || meta.mode() & 0o7777 != 0o400 {
                return Err(format!("invalid library inode {}", e.p).into());
            }
            write_label(root, &meta, LIB_LABEL)?;
        }
        Ok(())
    }

    // Move the final reference. Duplicated payload bytes get independent
    // inodes since openavm_labels and the Guest loop bridge forbid aliases.
    fn install(
        store: &Store,
        dest: &Path,
        hash: &str,
        owner: u32,
        executable: bool,
        last: bool,
    ) -> Result<()> {
        let source = store.blob_path(hash);
        let mut file = verified(&source, hash, owner, false)?;
        let mode = Permissions::from_mode(if executable { 0o500 } else { 0o400 });
        if last {
            let src = CString::new(source.as_os_str().as_bytes())?;
            let dst = CString::new(dest.as_os_str().as_bytes())?;
            // SAFETY: both strings are NUL terminated, owned and live for the call.
            // Never replace an existing inode, even a dangling symlink.
            if unsafe {
                libc::renameat2(
                    libc::AT_FDCWD,
                    src.as_ptr(),
                    libc::AT_FDCWD,
                    dst.as_ptr(),
                    libc::RENAME_NOREPLACE as u32,
                )
            } != 0
            {
                return Err(io::Error::last_os_error().into());
            }
            let before = file.metadata()?;
            let after = fs::symlink_metadata(dest)?;
            if after.dev() != before.dev() || after.ino() != before.ino() || after.nlink() != 1 {
                return Err("staged file changed during rename".into());
            }
            file.set_permissions(mode)?;
        } else {
            file.rewind()?;
            let mut out = File::create_new(dest)?;
            if io::copy(&mut file, &mut out)? != file.metadata()?.len() {
                return Err("short payload copy".into());
            }
            out.set_permissions(mode)?;
        }
        Ok(())
    }

    fn publish_fonts(root: &Path, store: &Store, owner: u32) -> Result<()> {
        let entries = font_plan(&store.entries)?;
        private_dir(&root.join("system/fonts"))?;
        // In this pinned store all 209 regular files have distinct blobs
        // used nowhere else. Move verified inodes without a second copy.
        for e in entries.iter().filter(|e| e.t == 'f') {
            let dest = root.join(&e.p[1..]);
            let hash = e.h.as_deref().ok_or("missing font blob")?;
            install(store, &dest, hash, owner, false, true)?;
            let meta = fs::symlink_metadata(&dest)?;
            if !meta.is_file()
                || meta.uid() != owner
                || meta.nlink() != 1
                || meta.len() != e.s
                || meta.mode() & 0o7777 != 0o400
            {
                return Err("invalid staged font inode".into());
            }
            let label = e.x.get("security.selinux").ok_or("missing font label")?;
            write_label(root, &meta, label)?;
        }
        // The two checked relative aliases refer to the same directory's
        // regular Roboto file. Do not resolve or traverse any input link.
        for e in entries.iter().filter(|e| e.t == 'l') {
            symlink("Roboto-Regular.ttf", root.join(&e.p[1..]))?;
        }
        Ok(())
    }

    pub fn publish(
        root: &Path,
        store: &Store,
        reader: &apexstore::Store,
        modules: &[ApexFact],
        plan: BTreeMap<String, &Entry>,
        stage: Stage,
    ) -> Result<()> {
        check_root(root)?;
        let owner = fs::symlink_metadata(root)?.uid();
        boot_inputs(root, store, owner, stage)?;
        private_dir(&root.join("system_ext/apex"))?;
        let mut files = BTreeMap::new();
        let mut links = Vec::new();
        for m in modules {
            let source = reader.entry(&m.file).ok_or("missing source")?;
            let desc = reader
                .identify(&source.target)
                .ok_or("missing activation descriptor")?;
            let path = root.join(archive(m)?);
            if BASE.contains(&m.name.as_str()) {
                verified(&path, &desc.active_h, owner, true)?;
            } else {
                files.insert(path, (desc.active_h.as_str(), false));
            }
        }
        // BTreeMap visits parents before children. Every payload directory is
        // newly created. Delay *all* links until all file writes have ended.
        for (relative, entry) in plan {
            let path = root.join(&relative);
            match entry.t {
                'd' => private_dir(&path)?,
                'f' => {
                    let hash = entry.h.as_deref().ok_or("missing payload hash")?;
                    files.insert(path, (hash, entry.m & 0o111 != 0));
                }
                'l' => {
                    let (_, tail) = relative.split_once('/').ok_or("missing root")?;
                    let (module, name) = tail.split_once('/').ok_or("missing module")?;
                    links.push((path, library_link(module, name, entry.l.as_deref())?));
                    let lib = entry.l.as_ref().ok_or("missing library")?;
                    let hash = store
                        .entries
                        .get(lib)
                        .and_then(|e| e.h.as_deref())
                        .ok_or("missing system library blob")?;
                    let dest = root.join(lib.trim_start_matches('/'));
                    if dest.try_exists()? {
                        verified(&dest, hash, owner, true)?;
                    } else {
                        files.insert(dest, (hash, false));
                    }
                }
                _ => return Err("unexpected APEX entry".into()),
            }
        }
        let mut counts = BTreeMap::new();
        for (hash, _) in files.values() {
            *counts.entry(*hash).or_insert(0usize) += 1;
        }
        for (dest, (hash, executable)) in files {
            let remaining = counts.get_mut(hash).ok_or("missing blob count")?;
            *remaining -= 1;
            install(store, &dest, hash, owner, executable, *remaining == 0)?;
        }
        publish_fonts(root, store, owner)?;
        for (path, target) in links {
            symlink(target, path)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn system_config_rejects_incomplete_or_redirected_xml() -> Result<()> {
        let mut e = Entry::new(
            "/system/etc/permissions/platform.xml".into(),
            0o100644,
            0,
            0,
            42,
            "system",
        )?;
        e.x.insert(
            "security.selinux".into(),
            b"u:object_r:system_file:s0\0".into(),
        );
        e.h = Some("a".repeat(64));
        check_system_config(&e)?;
        assert!(system_config_plan(&BTreeMap::from([(e.p.clone(), e.clone())])).is_err());
        e.p = "/system/etc/sysconfig/framework-sysconfig.xml".into();
        check_system_config(&e)?;
        let mutations: &[fn(&mut Entry)] = &[
            |e| e.p = "/vendor/etc/permissions/platform.xml".into(),
            |e| e.p = "/system/etc/sysconfig/../platform.xml".into(),
            |e| e.p.push_str(".bak"),
            |e| e.t = 'l',
            |e| e.l = Some("platform.xml".into()),
            |e| e.o.clear(),
            |e| e.m = 0o666,
            |e| e.u = 1000,
            |e| e.s = 0,
            |e| e.h = None,
            |e| e.x.clear(),
        ];
        for mutate in mutations {
            let mut bad = e.clone();
            mutate(&mut bad);
            assert!(check_system_config(&bad).is_err());
        }
        Ok(())
    }

    #[test]
    fn font_inventory_rejects_substitution_and_incomplete_trees() -> Result<()> {
        let mut e = Entry::new(
            "/system/fonts/Roboto-Regular.ttf".into(),
            0o100644,
            0,
            0,
            42,
            "system",
        )?;
        e.x.insert(
            "security.selinux".into(),
            b"u:object_r:system_file:s0\0".into(),
        );
        e.h = Some("a".repeat(64));
        check_font_entry(&e)?;
        assert!(font_plan(&BTreeMap::from([(e.p.clone(), e.clone())])).is_err());
        for name in [
            "../other.ttf",
            "subdir/font.ttf",
            "x.ttf.fsv_meta",
            "DroidSans.ttf",
        ] {
            let bad = Entry {
                p: format!("/system/fonts/{name}"),
                ..e.clone()
            };
            assert!(check_font_entry(&bad).is_err());
        }
        assert!(allowed_size(EMOJI_HASH, EMOJI_BYTES));
        assert!(!allowed_size(EMOJI_HASH, EMOJI_BYTES - 1));
        assert!(!allowed_size(&"a".repeat(64), EMOJI_BYTES));
        e.p = FONT_XML.into();
        check_font_entry(&e)?;
        e.p = FALLBACK_XML.into();
        assert!(check_font_entry(&e).is_err());
        e.x.insert(
            "security.selinux".into(),
            b"u:object_r:system_font_fallback_file:s0\0".into(),
        );
        check_font_entry(&e)?;
        e.m |= 0o002;
        assert!(check_font_entry(&e).is_err());
        Ok(())
    }

    #[test]
    fn font_aliases_only_refer_to_the_regular_sibling() -> Result<()> {
        let mut link = Entry::new(
            "/system/fonts/DroidSans.ttf".into(),
            0o120644,
            0,
            0,
            18,
            "system",
        )?;
        link.x.insert(
            "security.selinux".into(),
            b"u:object_r:system_file:s0\0".into(),
        );
        link.l = Some("Roboto-Regular.ttf".into());
        check_font_entry(&link)?;
        link.p = "/system/fonts/DroidSans-Bold.ttf".into();
        check_font_entry(&link)?;
        for target in [
            "../Roboto-Regular.ttf",
            "/system/fonts/Roboto-Regular.ttf",
            "DroidSans.ttf",
        ] {
            link.l = Some(target.into());
            assert!(check_font_entry(&link).is_err());
        }
        link.p = "/system/fonts/Roboto-Regular.ttf".into();
        link.l = Some("Roboto-Regular.ttf".into());
        assert!(check_font_entry(&link).is_err());
        Ok(())
    }

    #[cfg(not(target_os = "android"))]
    #[test]
    fn vold_inventory_cannot_publish_or_substitute_executables() -> Result<()> {
        for input in &VOLD_INVENTORY {
            assert!(BOOT_INPUTS.iter().all(|b| b.path != input.path));
            assert_eq!(input.mode, 0o400);
            assert!(input.destination().is_err());
            if !input.path.starts_with("/system/bin/") {
                continue;
            }
            let mut e = Entry::new(input.path.into(), 0o100755, 0, 2000, input.bytes, "system")?;
            e.h = Some(input.sha256.into());
            e.x.insert("security.selinux".into(), input.label.to_vec());
            let mut entries = BTreeMap::from([(input.path.to_owned(), e.clone())]);
            input.verify_source(&entries, "system", 0o755, 2000)?;
            e.x.insert(
                "security.selinux".into(),
                b"u:object_r:init_exec:s0\0".into(),
            );
            entries.insert(input.path.to_owned(), e);
            assert!(
                input
                    .verify_source(&entries, "system", 0o755, 2000)
                    .is_err()
            );
        }
        assert!(VOLD_EXTRA_LIBS.windows(2).all(|pair| pair[0] < pair[1]));
        Ok(())
    }

    #[test]
    fn boot_inputs_pin_the_index_and_distinct_destinations() -> Result<()> {
        let mut paths = std::collections::BTreeSet::new();
        for input in &BOOT_INPUTS {
            let dest = input.destination()?;
            assert!(paths.insert(dest.clone()));
            let program = dest.starts_with("openavm-runtime-payload/");
            let (origin, mode, group) = if matches!(
                dest.as_str(),
                "system/bin/odsign"
                    | "system/bin/app_process64"
                    | "system/bin/hw/android.system.suspend-service"
                    | "system/bin/surfaceflinger"
            ) {
                ("system", 0o755, 2000)
            } else if program {
                ("apex", 0o755, 2000)
            } else {
                assert!(dest.starts_with("system/etc/") || dest.starts_with("system/framework/"));
                ("system", 0o644, 0)
            };
            assert_eq!(input.mode & 0o222, 0);
            let mut entry = Entry::new(
                input.path.into(),
                0o100000 | mode,
                0,
                group,
                input.bytes,
                origin,
            )?;
            entry.h = Some(input.sha256.into());
            entry
                .x
                .insert("security.selinux".into(), input.label.to_vec());
            let verify = |e| {
                let entries = BTreeMap::from([(input.path.to_owned(), e)]);
                input.verified_label(&entries).map(<[u8]>::to_vec)
            };
            assert_eq!(verify(entry.clone())?, input.label);
            let mutations: &[fn(&mut Entry)] = &[
                |e: &mut Entry| e.p.push_str("/other"),
                |e: &mut Entry| e.o.clear(),
                |e: &mut Entry| e.t = 'l',
                |e: &mut Entry| e.l = Some("/system/bin/init".into()),
                |e: &mut Entry| e.m |= 0o002,
                |e: &mut Entry| e.u = 1000,
                |e: &mut Entry| e.s += 1,
                |e: &mut Entry| e.h = None,
                |e: &mut Entry| e.h = Some("0".repeat(64)),
                |e: &mut Entry| e.x.clear(),
                |e: &mut Entry| {
                    e.x.insert(
                        "security.selinux".into(),
                        b"u:object_r:init_exec:s0\0".to_vec(),
                    );
                },
            ];
            for mutate in mutations {
                let mut bad = entry.clone();
                mutate(&mut bad);
                assert!(verify(bad).is_err());
            }
        }
        assert_eq!(paths.len(), BOOT_INPUTS.len());
        assert!(paths.contains("system/etc/preloaded-classes"));
        assert!(paths.contains("system/etc/selinux/plat_seapp_contexts"));
        assert!(paths.contains("system/framework/framework-res.apk"));
        assert!(paths.contains("system/bin/app_process64"));
        let app = BOOT_INPUTS
            .iter()
            .find(|input| input.path == APP_PROCESS64)
            .ok_or("missing app_process64")?;
        assert_eq!(app.mode, 0o500);
        assert_eq!(app.label, b"u:object_r:zygote_exec:s0\0");
        for mode in [0o400, 0o501, 0o550, 0o555, 0o700, 0o4500] {
            let invalid = BootInput { mode, ..*app };
            assert!(invalid.destination().is_err());
        }
        assert!(paths.contains("system/bin/odsign"));
        assert!(paths.contains("system/etc/init/odsign.rc"));
        assert!(paths.contains("openavm-runtime-payload/com.android.art/bin/odrefresh"));
        assert_eq!(
            paths
                .iter()
                .filter(|p| p.starts_with("system/framework/"))
                .count(),
            16
        );
        for bad in [
            "/system/framework/../x.jar",
            "/system/framework/services.dex",
            "/system/framework/other.apk",
            "/system/etc/preloaded-classes",
        ] {
            assert!(framework_jar(bad, 1, "unused").destination().is_err());
        }
        Ok(())
    }

    #[test]
    fn system_suspend_requires_original_early_hal_and_fixed_paths() -> Result<()> {
        use sha2::{Digest, Sha256};

        for (path, expected) in [
            (SUSPEND, 0o555),
            (SUSPEND_RC, 0o400),
            (SUSPEND_VINTF, 0o400),
        ] {
            let input = BOOT_INPUTS
                .iter()
                .find(|input| input.path == path)
                .ok_or("missing system_suspend input")?;
            assert_eq!(input.destination()?, &path[1..]);
            assert_eq!(input.mode, expected);
            for mode in [0o400, 0o500, 0o555, 0o755, 0o4555] {
                if mode != expected {
                    assert!(BootInput { mode, ..*input }.destination().is_err());
                }
            }
            if path == SUSPEND {
                assert_eq!(input.label, b"u:object_r:system_suspend_exec:s0\0");
            } else {
                assert_eq!(input.label, b"u:object_r:system_file:s0\0");
            }
            if path == SUSPEND_RC {
                let rc = concat!(
                    "service system_suspend /system/bin/hw/android.system.suspend-service\n",
                    "    class early_hal\n",
                    "    user system\n",
                    "    group system wakelock\n",
                    "    capabilities BLOCK_SUSPEND\n",
                );
                assert_eq!(rc.len() as u64, input.bytes);
                assert_eq!(format!("{:x}", Sha256::digest(rc.as_bytes())), input.sha256);
            }
            for other in [
                "/system/bin/hw/other",
                "/system/etc/init/other.rc",
                "/system/etc/vintf/manifest/other.xml",
            ] {
                assert!(
                    BootInput {
                        path: other,
                        ..*input
                    }
                    .destination()
                    .is_err()
                );
            }
        }
        Ok(())
    }

    #[test]
    fn surfaceflinger_keeps_the_original_core_service_and_private_modes() -> Result<()> {
        use sha2::{Digest, Sha256};

        let rc = concat!(
            "service surfaceflinger /system/bin/surfaceflinger\n",
            "    class core animation\n",
            "    user system\n",
            "    group graphics drmrpc readproc\n",
            "    capabilities SYS_NICE\n",
            "    onrestart restart --only-if-running zygote\n",
            "    task_profiles HighPerformance\n",
        );
        for (path, expected) in [(SURFACEFLINGER, 0o555), (SURFACEFLINGER_RC, 0o400)] {
            let input = BOOT_INPUTS
                .iter()
                .find(|input| input.path == path)
                .ok_or("missing surfaceflinger input")?;
            assert_eq!(input.destination()?, &path[1..]);
            assert_eq!(input.mode, expected);
            if path == SURFACEFLINGER {
                assert_eq!(input.label, b"u:object_r:surfaceflinger_exec:s0\0");
            } else {
                assert_eq!(input.label, b"u:object_r:system_file:s0\0");
                assert_eq!(rc.len() as u64, input.bytes);
                assert_eq!(format!("{:x}", Sha256::digest(rc.as_bytes())), input.sha256);
            }
            for mode in [0o400, 0o444, 0o500, 0o555, 0o755, 0o4555] {
                if mode != expected {
                    assert!(BootInput { mode, ..*input }.destination().is_err());
                }
            }
        }
        Ok(())
    }

    #[test]
    fn standard_omits_exactly_the_graphics_delta() -> Result<()> {
        use std::collections::BTreeSet;
        let destinations = |stage| -> Result<BTreeSet<String>> {
            let mut files = BTreeSet::new();
            for input in boot_files(stage) {
                assert!(files.insert(input.destination()?));
            }
            for (_, dest, name) in boot_libraries(stage) {
                assert!(files.insert(format!("{dest}/{name}")));
            }
            Ok(files)
        };
        let standard = destinations(Stage::Standard)?;
        let graphics = destinations(Stage::Graphics)?;
        let extra = graphics_destinations().collect::<BTreeSet<_>>();
        assert_eq!(extra.len(), 14);
        assert!(standard.contains(&SUSPEND[1..]));
        assert!(standard.contains(&APP_PROCESS64[1..]));
        assert!(standard.is_disjoint(&extra));
        assert_eq!(graphics, &standard | &extra);
        Ok(())
    }

    #[test]
    fn surfaceflinger_adds_only_platform_libraries_outside_the_framework_closure() {
        assert!(SURFACEFLINGER_LIBS.windows(2).all(|w| w[0] < w[1]));
        for name in SURFACEFLINGER_LIBS {
            assert!(!ZYGOTE_LIBS.contains(name));
            assert!(!SYSTEM_SERVER_LIBS.contains(name));
            assert!(!ANGLE_LIBS.contains(name));
            assert!(boot_libraries(Stage::Graphics).any(|(from, to, n)| {
                (from, to, n) == ("/system/lib64", "system/lib64", *name)
            }));
        }
        assert!(SURFACEFLINGER_LIBS.contains(&"android.hardware.graphics.composer@2.4.so"));
        assert!(SURFACEFLINGER_LIBS.contains(&"android.hardware.graphics.mapper@3.0.so"));
        assert!(SURFACEFLINGER_LIBS.contains(&"android.hardware.graphics.allocator@3.0.so"));
    }

    #[test]
    fn system_suspend_reuses_existing_platform_and_runtime_closures() {
        // DP11.261030.003 has 13 direct DT_NEEDED entries. libdl_android.so
        // is the only additional runtime dependency in the recursive set.
        for (source, names) in [
            (
                "/system/lib64",
                &[
                    "libaconfig_storage_read_api_cc.so",
                    "libbase.so",
                    "libbinder.so",
                    "libbinder_ndk.so",
                    "libcutils.so",
                    "liblog.so",
                    "libutils.so",
                    "android.system.suspend-V1-ndk.so",
                    "libbpf_minimal.so",
                    "libc++.so",
                ][..],
            ),
            (
                "/apex/com.android.runtime@1/lib64/bionic",
                &["libc.so", "libdl.so", "libm.so", "libdl_android.so"][..],
            ),
        ] {
            for &name in names {
                assert!(
                    boot_libraries(Stage::Standard)
                        .any(|(src, _, lib)| src == source && lib == name)
                );
            }
        }
    }

    #[test]
    fn checks_boot_library_ownership_and_namespace() -> Result<()> {
        let mut outputs = std::collections::BTreeSet::new();
        let mut entries = BTreeMap::new();
        for (source, dest, name) in boot_libraries(Stage::Graphics) {
            let (origin, id) = if dest == "system/lib64" {
                ("system", 0)
            } else {
                assert!(dest.starts_with("openavm-runtime-payload/"));
                ("apex", 1000)
            };
            assert!(leaf(name) && name.ends_with(".so"));
            assert!(outputs.insert(format!("{dest}/{name}")));
            let path = format!("{source}/{name}");
            let mut e = Entry::new(path.clone(), 0o100644, id, id, 4096, origin)?;
            e.h = Some("a".repeat(64));
            e.x.insert("security.selinux".into(), LIB_LABEL.into());
            assert!(entries.insert(path.clone(), e.clone()).is_none());
            boot_library(&entries, &path)?;
            let mutations: &[fn(&mut Entry)] = &[
                |e| e.x.clear(),
                |e| e.t = 'l',
                |e| e.u = 9999,
                |e| e.o.clear(),
                |e| e.h = Some("../invalid".into()),
                |e| e.s = 0,
                |e| e.m = 0o666,
            ];
            for mutate in mutations {
                let mut bad = e.clone();
                mutate(&mut bad);
                entries.insert(path.clone(), bad);
                assert!(boot_library(&entries, &path).is_err());
            }
        }
        // 14 system DSOs overlap. ART's own copies must remain separate.
        assert_eq!(
            outputs.len(),
            43 + ZYGOTE_LIBS.len()
                + ANGLE_LIBS.len()
                + 1
                + SYSTEM_SERVER_LIBS.len()
                + SURFACEFLINGER_LIBS.len()
                - 14
        );
        assert!(outputs.contains("system/lib64/libcompiler_rt.so"));
        assert!(outputs.contains("system/lib64/librtp_jni.so"));
        assert!(outputs.contains("system/lib64/libperfetto_framework_jni.so"));
        assert!(outputs.contains("system/lib64/libmedia_jni.so"));
        assert!(outputs.contains("system/lib64/libsoundpool.so"));
        assert!(outputs.contains("system/lib64/libaudioeffect_jni.so"));
        assert!(outputs.contains("system/lib64/librs_jni.so"));
        assert!(outputs.contains("system/lib64/libwebviewchromium_loader.so"));
        assert!(outputs.contains("system/lib64/libdrmframework_jni.so"));
        assert!(outputs.contains("system/lib64/libvintf_jni.so"));
        assert!(outputs.contains("system/lib64/libstagefright_amrnb_common.so"));
        assert!(ZYGOTE_LIBS.windows(2).all(|pair| pair[0] < pair[1]));
        for name in ZYGOTE_LIBS
            .iter()
            .chain(ANGLE_LIBS)
            .chain(SYSTEM_SERVER_LIBS)
            .chain(SURFACEFLINGER_LIBS)
        {
            assert!(outputs.contains(&format!("system/lib64/{name}")));
        }
        assert!(ANGLE_LIBS.iter().all(|name| name.ends_with("_angle.so")));
        assert!(outputs.contains("system/lib64/libandroid_runtime.so"));
        assert!(outputs.contains("system/lib64/libandroid.so"));
        assert!(outputs.contains("system/lib64/libOpenSLES.so"));
        assert!(!outputs.contains("system/lib64/libneuralnetworks.so"));
        assert!(outputs.contains("system/lib64/libbase.so"));
        assert!(outputs.contains("openavm-runtime-payload/com.android.art/lib64/libbase.so"));
        assert!(outputs.contains("system/lib64/libfsverity.so"));
        Ok(())
    }

    #[test]
    fn system_server_extends_the_platform_without_shadowing_apex() {
        assert!(SYSTEM_SERVER_LIBS.windows(2).all(|w| w[0] < w[1]));
        for name in [
            "libandroid_servers.so",
            "libinputflinger.so",
            "libjsoncpp.so",
            "libsensorservice.so",
        ] {
            assert!(SYSTEM_SERVER_LIBS.contains(&name));
        }
        for export in [
            "libadb_pairing_server.so",
            "libadb_pairing_connection.so",
            "libnativehelper.so",
            "libcom.android.tethering.connectivity_native.so",
        ] {
            assert!(
                !boot_libraries(Stage::Graphics)
                    .any(|(_, dest, n)| dest == "system/lib64" && n == export)
            );
        }
    }

    #[test]
    fn only_fixed_shape_run_ids() {
        let uuid = "ea2001d2-c979-44c9-9862-b1eb4c5ec114";
        assert!(run_id(uuid));
        for bad in [
            "",
            "../",
            &uuid.to_uppercase(),
            &uuid.replace('-', "/"),
            &format!("{uuid}/.."),
        ] {
            assert!(!run_id(bad));
        }
    }

    #[test]
    fn keeps_payloads_and_library_aliases_below_guest_root() -> Result<()> {
        for bad in ["", ".", "..", "a..\\b", "/system", "lib/sub", "c:foo"] {
            assert!(!leaf(bad));
        }
        let link = |file, target| library_link("com.android.virt", file, Some(target));
        assert_eq!(
            link("lib64/libstd.dylib.so", "/system/lib64/libstd.dylib.so")?,
            "../../../system/lib64/libstd.dylib.so"
        );
        assert!(link("lib64/libbase.so", "/system/lib64/libcap.so").is_err());
        assert!(link("lib64/../libbase.so", "/system/lib64/../libbase.so").is_err());
        assert!(
            library_link(
                "com.android.shell",
                "lib64/a.so",
                Some("/system/lib64/a.so")
            )
            .is_err()
        );
        Ok(())
    }

    #[test]
    fn normalizes_only_pinned_partitions_and_module_names() -> Result<()> {
        let mut m = ApexFact {
            name: "com.android.virt".into(),
            file: "/system/apex/com.android.virt.capex".into(),
            version: 1,
        };
        assert_eq!(archive(&m)?, "system/apex/com.android.virt.apex");
        m.file = "/system/system_ext/apex/com.android.virt.apex".into();
        assert_eq!(archive(&m)?, "system_ext/apex/com.android.virt.apex");
        m.file = "/vendor/apex/com.android.virt.apex".into();
        assert!(archive(&m).is_err());
        m.file = "/system/apex/../com.android.virt.apex".into();
        assert!(archive(&m).is_err());
        m.name = "com.android.virt/..".into();
        assert!(archive(&m).is_err());
        Ok(())
    }
}
