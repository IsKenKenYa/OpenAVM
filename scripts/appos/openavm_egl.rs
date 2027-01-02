// SPDX-License-Identifier: AGPL-3.0-only
//! Pinned Cuttlefish 17174557 and Goldfish 17096306 graphics and Vendor services.
//! Services run in the Guest. No host DRM node or host vendor service is exposed.
use super::*;
include!("composer_pins.rs");
include!("goldfish_pins.rs");

const ALLOCATOR: &str = "android.hardware.graphics.allocator-service.minigbm";
const GOLDFISH_ALLOCATOR: &str = "android.hardware.graphics.allocator-service.ranchu";
const GOLDFISH_COMPOSER: &str = "android.hardware.graphics.composer3-service.ranchu";
const GOLDFISH_HOST: &str = "openavm.desktop.";
const PROBE_HOST: &str = "openavm.gfxprobe.";
const V2: &str = "android.hardware.graphics.allocator-V2-ndk.so";

macro_rules! lib {
    ($name:literal) => {
        (
            concat!("lib64/", $name),
            include_bytes!(concat!("gralloc/", $name)),
        )
    };
}

// Same dependencies as GuestAllocator.kt. The three support libraries
// shared with pastel must not be published twice.
const FILES: &[(&str, &[u8])] = &[
    lib!("android.hardware.graphics.allocator-V3-ndk.so"),
    lib!("libminigbm_gralloc4_utils.so"),
    lib!("android.hardware.common-V2-ndk.so"),
    lib!("android.hardware.graphics.common-V7-ndk.so"),
    lib!("android.hardware.graphics.common@1.0.so"),
    lib!("android.hardware.graphics.common@1.1.so"),
    lib!("android.hardware.graphics.common@1.2.so"),
    lib!("android.hardware.graphics.mapper@4.0.so"),
    lib!("libdmabufheap.so"),
    lib!("libgralloctypes.so"),
    lib!("libhidlbase.so"),
    lib!("libutils.so"),
    lib!("libdrm.so"),
    lib!("libminigbm_gralloc.so"),
    ("lib64/hw/mapper.minigbm.so", include_bytes!("gralloc/mapper.minigbm.so")),
    ("etc/vintf/manifest/mapper.minigbm.xml", include_bytes!("gralloc/mapper.minigbm.xml")),
    ("etc/vintf/manifest/allocator.minigbm.xml", br#"<manifest version="9.0" type="device">
    <hal format="aidl">
        <name>android.hardware.graphics.allocator</name>
        <version>3</version>
        <fqname>IAllocator/default</fqname>
    </hal>
</manifest>
"#),
    // Original service lifecycle with the executable on the private Vendor.
    ("etc/init/openavm-allocator.rc", b"service vendor.graphics.allocator /vendor/bin/hw/android.hardware.graphics.allocator-service.minigbm
    class hal animation
    user system
    group graphics drmrpc
    capabilities SYS_NICE
    onrestart restart surfaceflinger
    task_profiles ServiceCapacityLow
"),
];

// ProcessBuilder's working directory is the app's private data directory.
// Only bytes matching the compiled allowlist are staged, never host paths.
type Pins = &'static [(&'static str, u64, &'static str)];
type Bundle = Vec<(&'static str, Vec<u8>)>;

fn read_bundle(folder: &str, pins: Pins) -> Result<Option<Bundle>, i32> {
    let cache = std::path::Path::new(folder);
    let uid = unsafe { libc::geteuid() };
    for path in [std::path::Path::new("cache"), cache] {
        match fs::symlink_metadata(path) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Ok(meta) if meta.is_dir() && meta.uid() == uid => {}
            _ => return Err(libc::EACCES),
        }
    }
    if fs::read_dir(cache).map_err(|_| libc::EIO)?.count() != pins.len() {
        return Err(libc::EINVAL);
    }
    let mut files = Vec::with_capacity(pins.len());
    for &(name, len, digest) in pins {
        let file = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(cache.join(name))
            .map_err(|e| e.raw_os_error().unwrap_or(libc::EIO))?;
        let meta = file.metadata().map_err(|_| libc::EIO)?;
        if !meta.is_file() || meta.uid() != uid || meta.nlink() != 1 || meta.len() != len {
            return Err(libc::EACCES);
        }
        let mut data = Vec::with_capacity(len as usize);
        file.take(len + 1)
            .read_to_end(&mut data)
            .map_err(|_| libc::EIO)?;
        if data.len() as u64 != len || format!("{:x}", Sha256::digest(&data)) != digest {
            return Err(libc::EACCES);
        }
        files.push((name, data));
    }
    Ok(Some(files))
}

const GFX_PROBE: &str = "m3_06_probe";
#[rustfmt::skip]
const GFX_PINS: Pins = &[
    ("NOTICE.xml.gz", 98043, "6b3091b90dac4d005ce25bdc96330bbcc172a48ff2fefaf71067ec91db1ad656"),
    ("libEGL_emulation.so", 368704, "4c5abf73e4f09b1d331222d64cb88ca843d9c0c5e81ac42bf33665a24969d677"),
    // eglDisplay loads both GLES interfaces via dlopen, even for an ES2 context.
    ("libGLESv1_CM_emulation.so", 101184, "eb0a37505fcde564eaa8ce5f356ed28f3dd4decdab0b12c5e7c8d4d90c7e7db5"),
    ("libGLESv2_emulation.so", 150336, "e2cca492735c547e931410ceca2b8b4f8534688bd50fa7c965d25dcc12443dac"),
    ("libOpenglSystemCommon.so", 367552, "110772cbba4b7e303f9a80b3844683371dc0e6bc4cba8fbf1922899606a30cde"),
    ("libOpenglCodecCommon.so", 217584, "c5160967e21745aa19573401a57d18f72a029b42084d09c22f29ede0b7f7dc25"),
    ("libGLESv1_enc.so", 268696, "5afb5def3bd05899aff4b4e04f43bcc10021a3ea8aa6979098f42763ebe81edf"),
    ("libGLESv2_enc.so", 1741592, "d8d2274e486a2610ed8c5fe9767982c065231b390f5f572590115aea6f10a40b"),
    ("lib_renderControl_enc.so", 135224, "a380aef36e484d7fb200d3c7e8d0022e8984c4f16b26b38df173ce19beb13e37"),
    (GFX_PROBE, 22792, "9e48dcc0392122e0c3e7d730e7db40c70615fbbd1bce952aaed9bcd1e1040852"),
];

// The loader converts APPOS_GFX_HOST to a kernel argument and drops the
// environment variable. Input, probe and desktop sessions are mutually exclusive.
fn gfx_host_nonce<S: AsRef<str>>(args: impl IntoIterator<Item = S>, prefix: &str) -> Option<String> {
    let mut found = None;
    for arg in args {
        let Some(name) = arg.as_ref().strip_prefix("--gfx-host=") else {
            continue;
        };
        let mut nonce = name.strip_prefix(prefix)?;
        if prefix == GOLDFISH_HOST {
            let (hz, id) = nonce.split_once('.')?;
            if !matches!(hz.parse::<u32>(), Ok(10..=240)) {
                return None;
            }
            nonce = id.strip_prefix("vk.asg.").or_else(|| id.strip_prefix("vk.")).unwrap_or(id);
        }
        if found.is_some() || nonce.len() != 32 ||
            !nonce.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
            return None;
        }
        found = Some(nonce.to_owned());
    }
    found
}

fn gfx_host_requested<S: AsRef<str>>(args: impl IntoIterator<Item = S>, prefix: &str) -> bool {
    gfx_host_nonce(args, prefix).is_some()
}

pub(super) fn goldfish_nonce() -> Option<String> {
    gfx_host_nonce(std::env::args().skip(1), GOLDFISH_HOST)
}

fn stage_dir(dir: &str, name: &str, ty: &str) -> Result<(), i32> {
    let path = format!("{dir}/{name}");
    fs::create_dir(&path).map_err(|_| libc::EIO)?;
    meta_set(&path, [libc::S_IFDIR | 0o755, 0, 0, 0])?;
    label(&path, ty)
}

fn emulation_lib(dir: &str, name: &str, data: &[u8]) -> Result<(), i32> {
    let folder = match name {
        "libEGL_emulation.so" | "libGLESv1_CM_emulation.so" | "libGLESv2_emulation.so" => "lib64/egl",
        n if n.ends_with(".so") => "lib64",
        _ => return Err(libc::EINVAL),
    };
    put(dir, &format!("{folder}/{name}"), data)
}

fn stage_gfx_probe(dir: &str) -> Result<Option<Vec<u8>>, i32> {
    if !gfx_host_requested(std::env::args().skip(1), PROBE_HOST) {
        return Ok(None);
    }
    let files = read_bundle("cache/openavm-gfxstream-17174557", GFX_PINS)?.ok_or(libc::ENOENT)?;
    stage_dir(dir, "lib64/egl", "vendor_hal_file")?;
    let mut probe = None;
    for (name, data) in files {
        match name {
            GFX_PROBE => probe = Some(data),
            "NOTICE.xml.gz" => (),
            _ => emulation_lib(dir, name, &data)?,
        }
    }
    eprintln!("appos-kernel: Guest gfxstream 17174557 probe verified");
    probe.map(Some).ok_or(libc::EINVAL)
}

#[test]
fn gfx_modes_need_one_dedicated_host() {
    let probe = "--gfx-host=openavm.gfxprobe.1234567890abcdef1234567890abcdef";
    let desktop = "--gfx-host=openavm.desktop.144.1234567890abcdef1234567890abcdef";
    let vulkan = desktop.replace("144.", "144.vk.");
    assert!(gfx_host_requested([&vulkan], GOLDFISH_HOST));
    let asg = vulkan.replace(".vk.", ".vk.asg.");
    for name in [desktop, &vulkan, &asg] {
        assert_eq!(gfx_host_nonce([name], GOLDFISH_HOST).as_deref(),
            Some("1234567890abcdef1234567890abcdef"));
    }
    assert!(gfx_host_requested([&asg], GOLDFISH_HOST));
    assert!(!gfx_host_requested([&asg, &vulkan], GOLDFISH_HOST));
    for mode in [".asg.", ".asg.vk.", ".vk.asg.asg.", ".vk.imm.", ".vk.asg.imm."] {
        assert!(!gfx_host_requested([vulkan.replace(".vk.", mode)], GOLDFISH_HOST));
    }
    assert!(!gfx_host_requested([&vulkan], PROBE_HOST));
    assert!(!gfx_host_requested([vulkan.replace(".vk.", ".vk.vk.")], GOLDFISH_HOST));
    assert!(!gfx_host_requested([vulkan.replace(".vk.", ".other.")], GOLDFISH_HOST));
    assert!(!gfx_host_requested([desktop, &vulkan], GOLDFISH_HOST));
    assert!(!gfx_host_requested([desktop.replace("144.", "0.")], GOLDFISH_HOST));
    assert!(!gfx_host_requested([desktop.replace("144.", "241.")], GOLDFISH_HOST));
    let input = "--gfx-host=openavm.input.1234567890abcdef1234567890abcdef";
    for (prefix, valid, other) in [(PROBE_HOST, probe, desktop), (GOLDFISH_HOST, desktop, probe)] {
        assert!(gfx_host_requested(["--instance-fd=3", valid], prefix));
        assert!(!gfx_host_requested(["--instance-fd=3"], prefix));
        assert!(!gfx_host_requested([input], prefix));
        assert!(!gfx_host_requested([other], prefix));
        assert!(!gfx_host_requested([input, valid], prefix));
        assert!(!gfx_host_requested([valid, other], prefix));
        assert!(!gfx_host_requested([valid, valid], prefix));
        assert!(!gfx_host_requested([&valid[..valid.len() - 1]], prefix));
        assert!(!gfx_host_requested([format!("{valid}0")], prefix));
        assert!(!gfx_host_requested([valid.replace("abcdef", "ABCDEF")], prefix));
        assert!(!gfx_host_requested([valid.replace("abcdef", "abcdeg")], prefix));
    }
}

// The optional cache is the very same one checked by GuestComposer.kt.
fn stage_composer(dir: &str) -> Result<Option<Vec<u8>>, i32> {
    let Some(files) = read_bundle("cache/openavm-composer-17174557", COMPOSER)? else {
        return Ok(None);
    };
    let mut service = None;
    for (name, data) in files {
        match name {
            SERVICE => service = Some(data),
            FRAGMENT => put(dir, "etc/vintf/manifest/composer.drm.xml", &data)?,
            NOTICE => (),
            _ => put(dir, &format!("lib64/{name}"), &data)?,
        }
    }
    put(
        dir,
        "etc/init/openavm-composer.rc",
        b"service vendor.hwcomposer-3 /vendor/bin/hw/android.hardware.composer.hwc3-service.drm
    class core animation
    interface aidl android.hardware.graphics.composer3.IComposer/default
    user system
    group graphics drmrpc
    capabilities SYS_NICE
    onrestart restart surfaceflinger
    task_profiles ServiceCapacityLow
",
    )?;
    eprintln!("appos-kernel: Guest Cuttlefish Composer 17174557 verified");
    service.map(Some).ok_or(libc::EINVAL)
}

const HEALTH: &str = "android.hardware.health-service.cuttlefish";
const POWER: &str = "android.hardware.power-service.example";

fn stage_companion(
    dir: &str,
    kind: &str,
    service_name: &str,
    apex: &str,
    pins: Pins,
) -> Result<Option<Vec<u8>>, i32> {
    let Some(files) = read_bundle(&format!("cache/openavm-{kind}-17174557"), pins)? else {
        return Ok(None);
    };
    let mut service = None;
    for (name, data) in files {
        match name {
            NOTICE => (),
            n if n == service_name => service = Some(data),
            n if n.ends_with(".rc") => {
                let source = std::str::from_utf8(&data).map_err(|_| libc::EINVAL)?;
                // Only publish the service pinned above. The Power RC also
                // defines PowerStats, which is not part of this bundle.
                let primary = source
                    .split("\nservice ")
                    .next()
                    .ok_or(libc::EINVAL)?
                    .trim_end();
                let exec = format!("/apex/{apex}/bin/hw/{service_name}");
                let rc = primary.replacen(&exec, &format!("/vendor/bin/hw/{service_name}"), 1);
                if rc == primary {
                    return Err(libc::EINVAL);
                }
                put(
                    dir,
                    &format!("etc/init/openavm-{kind}.rc"),
                    format!("{rc}\n").as_bytes(),
                )?;
            }
            n if n.ends_with(".xml") => put(dir, &format!("etc/vintf/manifest/{n}"), &data)?,
            n if n.ends_with(".so") => put(dir, &format!("lib64/{n}"), &data)?,
            _ => return Err(libc::EINVAL),
        }
    }
    eprintln!("appos-kernel: Guest Cuttlefish {kind} 17174557 verified");
    service.map(Some).ok_or(libc::EINVAL)
}

const AUDIO_CORE: &str = "android.hardware.audio.service-aidl.example";
const AUDIO_EFFECT: &str = "android.hardware.audio.effect.service-aidl.example";

fn stage_audio(dir: &str, shared_ready: bool) -> Result<Bundle, i32> {
    let Some(files) = read_bundle("cache/openavm-audio-17174557", AUDIO_PINS)? else {
        return Ok(Vec::new());
    };
    // Power and Composer provide the same verified FMQ and aconfig binaries.
    if !shared_ready {
        return Err(libc::ENOENT);
    }
    let mut executables = Vec::new();
    for (name, data) in files {
        match name {
            NOTICE | "NOTICE.xml.gz" => (),
            AUDIO_CORE | AUDIO_EFFECT => executables.push((name, data)),
            "android.hardware.audio.service-aidl.example.rc" => {
                let source = std::str::from_utf8(&data).map_err(|_| libc::EINVAL)?;
                let prefix = "/apex/com.android.hardware.audio/bin/hw/";
                if source.matches(prefix).count() != 2
                    || ![AUDIO_CORE, AUDIO_EFFECT]
                        .iter()
                        .all(|s| source.contains(&format!("{prefix}{s}\n")))
                {
                    return Err(libc::EINVAL);
                }
                let rc = source.replace(prefix, "/vendor/bin/hw/");
                put(dir, "etc/init/openavm-audio.rc", rc.as_bytes())?;
            }
            "android.hardware.audio.service-aidl.xml" | "bluetooth_audio.xml" => {
                put(dir, &format!("etc/vintf/manifest/{name}"), &data)?;
            }
            n if n.ends_with(".xml") => put(dir, &format!("etc/{n}"), &data)?,
            n if n.ends_with(".so") => put(dir, &format!("lib64/{n}"), &data)?,
            _ => return Err(libc::EINVAL),
        }
    }
    if executables.len() != 2 {
        return Err(libc::EINVAL);
    }
    eprintln!("appos-kernel: Guest Cuttlefish Audio 17174557 verified");
    Ok(executables)
}

const BLUETOOTH: &str = "android.hardware.bluetooth-service.default";
const WIFI: &str = "android.hardware.wifi-service";

// CP2A's framework expects both managers during system_server startup. Publish
// the AOSP feature declarations only with their matching, pinned Guest HALs.
fn stage_radios(dir: &str, audio_ready: bool) -> Result<Bundle, i32> {
    let Some(files) = read_bundle("cache/openavm-goldfish-17096306-radios", GOLDFISH_RADIO_PINS)?
    else {
        return Ok(Vec::new());
    };
    let mut executables = Vec::new();
    for (name, data) in files {
        match name {
            "NOTICE.xml.gz" => (),
            BLUETOOTH | WIFI => executables.push((name, data)),
            "android.hardware.bluetooth.xml" | "android.hardware.wifi.xml" => {
                put(dir, &format!("etc/permissions/{name}"), &data)?;
            }
            "bluetooth-service-default.xml" | "android.hardware.wifi-service.xml" => {
                put(dir, &format!("etc/vintf/manifest/{name}"), &data)?;
            }
            n if n.ends_with(".rc") => put(dir, &format!("etc/init/{n}"), &data)?,
            // Cuttlefish Audio already provides the required libxml2 ABI.
            "libxml2.so" if audio_ready => (),
            n if n.ends_with(".so") => put(dir, &format!("lib64/{n}"), &data)?,
            _ => return Err(libc::EINVAL),
        }
    }
    if executables.len() != 2 {
        return Err(libc::EINVAL);
    }
    eprintln!("appos-kernel: Guest Goldfish radio services 17096306 verified");
    Ok(executables)
}

#[derive(Default)]
pub(super) struct Services {
    goldfish_allocator: Option<Vec<u8>>,
    composer: Option<Vec<u8>>,
    gfx_probe: Option<Vec<u8>>,
    health: Option<Vec<u8>>,
    power: Option<Vec<u8>>,
    audio: Bundle,
    radios: Bundle,
    mtd: Option<Vec<u8>>,
}

// The Ranchu services and mapper must use the same gralloc handles as the
// emulation drivers. Do not mix in the Cuttlefish V2, minigbm or DRM HALs.
fn stage_goldfish(dir: &str, framework_image: bool) -> Result<Services, i32> {
    // The direct surface has no CPU bitmap. Let Android's input policy wake
    // this AppOS evdev touchscreen, even when the display isn't posting.
    stage_dir(dir, "usr", "vendor_file")?;
    stage_dir(dir, "usr/idc", "vendor_idc_file")?;
    put(dir, "usr/idc/virtio_input_multi_touch_1.idc", b"touch.wake = 1\n")?;

    // The renderer reports the capability after gfxstream initialization. Never
    // mix two caches or publish a Vulkan property before verifying the whole set.
    let candidate = if crate::bootconfig::goldfish_vulkan() {
        match read_bundle("cache/openavm-goldfish-17096306-vulkan", GOLDFISH_VULKAN_PINS) {
            Ok(Some(files)) => Some(files),
            Ok(None) => {
                eprintln!("appos-kernel: Goldfish Vulkan cache absent, using GLES");
                None
            }
            Err(errno) => {
                eprintln!("appos-kernel: Goldfish Vulkan verification failed ({errno}), using GLES");
                None
            }
        }
    } else {
        None
    };
    let vulkan = candidate.is_some();
    let files = match candidate {
        Some(files) => files,
        None => read_bundle("cache/openavm-goldfish-17096306", GOLDFISH_PINS)?.ok_or(libc::ENOENT)?,
    };
    // A signed build can supply a Mesa encoder for ASG only. The entire
    // original bundle, including the stock driver, must still authenticate.
    crate::bootconfig::confirm_goldfish_driver(vulkan);
    let asg = crate::bootconfig::goldfish_asg();
    let mesa = ASG_VULKAN.filter(|_| asg && vulkan);
    stage_dir(dir, "lib64/egl", "vendor_hal_file")?;
    // Both HALs must agree on the native window stride. Select only after
    // validating the entire stock bundle, including its original HALs.
    // Vulkan needs the allocator's per-buffer CPU usage on GSI as well.
    // Preserve the stock GLES path on GSI and never mix allocator/mapper builds.
    let gralloc = if framework_image || vulkan { FRAMEWORK_GRALLOC } else { None };
    if framework_image && gralloc.is_none() {
        eprintln!("appos-kernel: using stock Ranchu gralloc without YV12 stride support");
    }
    let mut services = Services::default();
    for (name, data) in files {
        match name {
            GOLDFISH_ALLOCATOR => {
                let bytes = gralloc.map_or(data, |(allocator, _)| allocator.to_vec());
                services.goldfish_allocator = Some(bytes);
            }
            GOLDFISH_COMPOSER => services.composer = Some(data),
            "NOTICE.xml.gz" => (),
            "mapper.ranchu.so" => {
                let bytes = gralloc.map_or(data.as_slice(), |(_, mapper)| mapper);
                put(dir, "lib64/hw/mapper.ranchu.so", bytes)?;
            }
            "vulkan.ranchu.so" => put(dir, "lib64/hw/vulkan.ranchu.so", mesa.unwrap_or(&data))?,
            "allocator.xml" | "mapper.ranchu.xml" | "hwc3.xml" => {
                put(dir, &format!("etc/vintf/manifest/{name}"), &data)?;
            }
            _ => emulation_lib(dir, name, &data)?,
        }
    }
    if services.goldfish_allocator.is_none() || services.composer.is_none() {
        return Err(libc::EINVAL);
    }
    let mut props = include_bytes!("goldfish.prop").to_vec();
    if vulkan {
        props.extend_from_slice(b"ro.hardware.vulkan=ranchu\n");
        // CP2A also initializes its HWUI effects in the graphics preload.
        // Its display rc keeps the process-bound Vulkan driver out of Zygote.
        if !framework_image {
            props.extend_from_slice(b"ro.zygote.disable_gl_preload=1\n");
        }
    }
    put(dir, "build.prop", &props)?;
    // Goldfish HWC3 uses port 0. Without DisplayDeviceConfig, DP11's default
    // render vote is at most 60 Hz, which can divide a fixed 144 Hz mode by 3.
    let hz = crate::bootconfig::goldfish_hz().ok_or(libc::EINVAL)?;
    let config = format!(include_str!("display_port_0.xml"), hz = hz);
    stage_dir(dir, "etc/displayconfig", "vendor_configs_file")?;
    put(dir, "etc/displayconfig/display_port_0.xml", config.as_bytes())?;
    put(dir, "etc/init/openavm-goldfish.rc", include_bytes!("goldfish.rc"))?;
    eprintln!(
        "appos-kernel: Guest Goldfish 17096306 graphics verified vulkan={vulkan} asg={asg} mesa={} gralloc_pair={}",
        mesa.is_some(),
        gralloc.is_some()
    );
    Ok(services)
}

fn stage_cuttlefish(storage: &Storage, dir: &str) -> Result<Services, i32> {
    // The native mapper uses allocator V2, while the service itself uses V3.
    // Fetch V2 from the validated Guest index only. Never ship a system blob.
    let v2 = storage
        .image_file(&format!("/system/lib64/{V2}"))
        .ok_or(libc::ENOENT)?;
    let (size, hash) = if storage.framework_image() {
        (86_016, "df38c25684242f4478c50898a184361835e6e27659e87aacc80caf05d504ce77")
    } else {
        (69_152, "8292932c31f78c1a65603bf48927a7453b69f4e39d76cb57c74a4fbab4291c0e")
    };
    if v2.len() != size || format!("{:x}", Sha256::digest(&v2)) != hash {
        return Err(libc::EACCES);
    }
    put(dir, &format!("lib64/{V2}"), &v2)?;
    for &(name, bytes) in FILES {
        put(dir, name, bytes)?;
    }
    Ok(Services {
        composer: stage_composer(dir)?,
        gfx_probe: stage_gfx_probe(dir)?,
        ..Services::default()
    })
}

// The verified partition receipt covers the source ODM VINTF declaration.
// Limit the optional provider to the matching client in the projected store.
// The original ODM executable and the host's credentials are never used.
fn stage_mtd(storage: &Storage, dir: &str) -> Result<Option<Vec<u8>>, i32> {
    const CLIENT: &str = "/product/priv-app/MIUIFindDeviceCN/MIUIFindDeviceCN.apk";
    const PINS: Pins = &[(
        "mtdstub",
        7040,
        "c4b710a22b0e5eef40ba0cb52592fd5dcea3a7986dd5fe6b84cafec208b15440",
    )];
    let Some(client) = storage.store().and_then(|store| store.entry(CLIENT)) else {
        return Ok(None);
    };
    if client.kind != crate::apexstore::Kind::File
        || client.payload
        || client.target != "51648ff817c50f1c3be3e8c2fde306f0744558d78138c09413e88d17fd2bfbdf"
    {
        return Ok(None);
    }
    let Some(mut files) = read_bundle("cache/openavm-mtd-4687ee7-16k", PINS)? else {
        eprintln!("appos-kernel: optional IMTService provider absent");
        return Ok(None);
    };
    let (_, executable) = files.pop().ok_or(libc::ENOENT)?;
    put(
        dir,
        "etc/vintf/manifest/openavm-mtd.xml",
        br#"<manifest version="9.0" type="device">
    <hal format="aidl">
        <name>vendor.xiaomi.hardware.aidl.mtdservice</name>
        <version>1</version>
        <fqname>IMTService/default</fqname>
    </hal>
</manifest>
"#,
    )?;
    put(
        dir,
        "etc/init/openavm-mtd.rc",
        b"service openavm-mtd /vendor/bin/hw/mtdstub
    class hal
    user nobody
    group nobody
    interface aidl vendor.xiaomi.hardware.aidl.mtdservice.IMTService/default
",
    )?;
    Ok(Some(executable))
}

pub(super) fn stage(storage: &Storage, dir: &str) -> Result<Services, i32> {
    stage_dir(dir, "bin", "vendor_file")?;
    stage_dir(dir, "etc/vintf/manifest", "vendor_configs_file")?;
    let mut services = if goldfish_nonce().is_some() {
        stage_goldfish(dir, storage.framework_image())?
    } else {
        stage_cuttlefish(storage, dir)?
    };
    services.power = stage_companion(
        dir,
        "power",
        POWER,
        "com.android.hardware.power",
        POWER_PINS,
    )?;
    services.audio = stage_audio(dir, services.composer.is_some() && services.power.is_some())?;
    services.health = stage_companion(dir, "health", HEALTH, "com.google.cf.health", HEALTH_PINS)?;
    if storage.framework_image() {
        services.radios = stage_radios(dir, !services.audio.is_empty())?;
        services.mtd = stage_mtd(storage, dir)?;
    }
    Ok(services)
}

fn executable(hw: &str, name: &str, bytes: &[u8], ty: &str) -> Result<(), i32> {
    let path = format!("{hw}/{name}");
    let mut file = fs::File::create_new(&path).map_err(|_| libc::EIO)?;
    file.write_all(bytes).map_err(|_| libc::EIO)?;
    drop(file);
    meta_set(&path, [libc::S_IFREG | 0o755, 0, 0, 0])?;
    label(&path, ty)
}

// Keep the parent Vendor mount noexec. Only the pinned service bytes
// are copied into this read-only submount with their own Guest exec labels.
pub(super) fn mount_bin(
    storage: &Arc<Storage>,
    st: &mut State,
    ns: NsId,
    services: Services,
) -> Result<(), i32> {
    let (backing, dev) = storage.tmpfs_new(st, Some("mode=0755"))?;
    let Backing::Host { dir } = &backing else {
        return Err(libc::EINVAL);
    };
    if !fs::symlink_metadata(dir).is_ok_and(|m| m.is_dir())
        || fs::read_dir(dir).map_err(|_| libc::EIO)?.next().is_some()
    {
        return Err(libc::EEXIST);
    }
    label(dir, "vendor_file")?;
    let hw = format!("{dir}/hw");
    fs::create_dir(&hw).map_err(|_| libc::EIO)?;
    meta_set(&hw, [libc::S_IFDIR | 0o755, 0, 0, 0])?;
    label(&hw, "vendor_file")?;
    let (allocator, bytes, composer): (&str, &[u8], &str) = match services.goldfish_allocator.as_deref() {
        Some(bytes) => (GOLDFISH_ALLOCATOR, bytes, GOLDFISH_COMPOSER),
        None => (
            ALLOCATOR,
            include_bytes!("gralloc/android.hardware.graphics.allocator-service.minigbm"),
            SERVICE,
        ),
    };
    executable(&hw, allocator, bytes, "hal_graphics_allocator_default_exec")?;
    if let Some(bytes) = services.mtd.as_deref() {
        executable(&hw, "mtdstub", bytes, "hal_openavm_optional_exec")?;
    }
    if let Some(bytes) = services.composer.as_deref() {
        executable(&hw, composer, bytes, "hal_graphics_composer_default_exec")?;
    }
    if let Some(bytes) = services.health.as_deref() {
        executable(&hw, HEALTH, bytes, "hal_health_default_exec")?;
    }
    if let Some(bytes) = services.power.as_deref() {
        executable(&hw, POWER, bytes, "hal_power_default_exec")?;
    }
    if let Some(bytes) = services.gfx_probe.as_deref() {
        executable(&hw, GFX_PROBE, bytes, "vendor_file")?;
    }
    for (name, bytes) in services.audio {
        executable(&hw, name, &bytes, "hal_audio_default_exec")?;
    }
    for (name, bytes) in services.radios {
        let label = match name {
            BLUETOOTH => "hal_bluetooth_default_exec",
            WIFI => "hal_wifi_default_exec",
            _ => return Err(libc::EINVAL),
        };
        executable(&hw, name, &bytes, label)?;
    }
    let spec = MountSpec {
        dev,
        source: "tmpfs".into(),
        fstype: "tmpfs".into(),
        flags: MS_RDONLY | MS_NOSUID | MS_NODEV,
        backing,
        hidden: false,
        opts: String::new(),
    };
    if storage.mount_row(st, ns, "/vendor/bin", spec) != 0 {
        return Err(libc::EIO);
    }
    Ok(())
}
