//! 面向 Android 宿主（Kotlin / Jetpack Compose）的薄 JNI 桥接层。
//! 核心业务位于 core、storage、protocol 与 userspace 模块，
//! 本层仅负责无 Panic 的结构化 JSON / 字节帧编解码与 JNI 类型转换。

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring};
use openavm_core::{
    AvfLaunchSpecBuilder, DeviceCapabilities, GpuPipelineConfig, GuestKernelProfile, LmkCommand,
    MemInfoSnapshot, MemPressureMonitor, QuirkDecision, resolve_backend_and_quirks,
};
use openavm_protocol::{ChannelId, FrameFlags, VsockFrame};
use openavm_storage::{expand_sparse_file, inspect_image_file};
use serde::{Deserialize, Serialize};
use std::path::Path;

#[derive(Serialize)]
#[serde(tag = "ok")]
enum BridgeResult<T: Serialize> {
    #[serde(rename = "true")]
    Ok { data: T },
    #[serde(rename = "false")]
    Err { error: String },
}

fn to_json_envelope<T: Serialize>(res: Result<T, String>) -> String {
    let payload = match res {
        Ok(data) => BridgeResult::Ok { data },
        Err(error) => BridgeResult::Err { error },
    };
    serde_json::to_string(&payload).unwrap_or_else(|e| {
        format!(r#"{{"ok":"false","error":"json serialize failed: {e}"}}"#)
    })
}

fn read_jstring(env: &mut JNIEnv, input: JString) -> Result<String, String> {
    env.get_string(&input)
        .map(|s| s.into())
        .map_err(|e| format!("读取 JNI 字符串失败: {e}"))
}

fn write_jstring(env: &mut JNIEnv, value: &str) -> jstring {
    match env.new_string(value) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn write_jbyte_array(env: &mut JNIEnv, bytes: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[derive(Deserialize)]
struct AvfBuildRequest {
    vm_name: String,
    kernel_path: String,
    kernel_profile: Option<GuestKernelProfile>,
    initrd_path: String,
    system_gsi_path: String,
    vendor_erofs_path: String,
    userdata_path: String,
    memory_mib: Option<u64>,
    display_width: u32,
    display_height: u32,
    display_dpi: u32,
    target_refresh_hz: u32,
}

#[derive(Serialize)]
struct ExpandedSparseResponse {
    expanded_size_bytes: u64,
}

pub fn resolve_quirks_json(capabilities_json: &str) -> String {
    let res = serde_json::from_str::<DeviceCapabilities>(capabilities_json)
        .map_err(|e| format!("解析设备能力 JSON 失败: {e}"))
        .map(|cap| resolve_backend_and_quirks(&cap));
    to_json_envelope(res)
}

pub fn build_avf_spec_json(request_json: &str, quirks_json: &str) -> String {
    let res = (|| {
        let req = serde_json::from_str::<AvfBuildRequest>(request_json)
            .map_err(|e| format!("解析启动请求 JSON 失败: {e}"))?;
        let quirk = serde_json::from_str::<QuirkDecision>(quirks_json)
            .map_err(|e| format!("解析 Quirk 决策 JSON 失败: {e}"))?;
        let mut builder = AvfLaunchSpecBuilder::new(req.vm_name)
            .kernel(req.kernel_path)
            .initrd(req.initrd_path)
            .system_gsi(req.system_gsi_path)
            .vendor_erofs(req.vendor_erofs_path)
            .userdata(req.userdata_path)
            .display(
                req.display_width,
                req.display_height,
                req.display_dpi,
                req.target_refresh_hz,
            );
        if let Some(profile) = req.kernel_profile {
            builder = builder.kernel_profile(profile);
        }
        if let Some(mib) = req.memory_mib {
            builder = builder.memory_mib(mib);
        }
        builder.build(&quirk).map_err(|e| e.to_string())
    })();
    to_json_envelope(res)
}

pub fn inspect_image_path_json(path: &str) -> String {
    let res = inspect_image_file(Path::new(path)).map_err(|e| e.to_string());
    to_json_envelope(res)
}

pub fn expand_sparse_image_json(src_path: &str, dst_path: &str) -> String {
    let res = expand_sparse_file(Path::new(src_path), Path::new(dst_path))
        .map(|expanded_size_bytes| ExpandedSparseResponse {
            expanded_size_bytes,
        })
        .map_err(|e| e.to_string());
    to_json_envelope(res)
}

pub fn resolve_gpu_policy_json(vendor: &str) -> String {
    let cfg = GpuPipelineConfig::for_mobile_vendor(vendor);
    to_json_envelope(Ok(cfg))
}

pub fn evaluate_memory_slope_json(
    prev_meminfo: &str,
    prev_ts_ms: u64,
    curr_meminfo: &str,
    curr_ts_ms: u64,
) -> String {
    let res = (|| {
        let prev = MemInfoSnapshot::parse_proc_meminfo(prev_meminfo, prev_ts_ms)
            .map_err(|e| e.to_string())?;
        let curr = MemInfoSnapshot::parse_proc_meminfo(curr_meminfo, curr_ts_ms)
            .map_err(|e| e.to_string())?;
        let mut mon = MemPressureMonitor::new();
        let _ = mon.observe(prev);
        Ok(mon.observe(curr))
    })();
    to_json_envelope(res)
}

pub fn encode_vsock_frame_bytes(
    channel_raw: u8,
    flags_raw: u16,
    seq: u32,
    payload: Vec<u8>,
) -> Result<Vec<u8>, String> {
    let channel = ChannelId::from_u8(channel_raw).map_err(|e| e.to_string())?;
    let frame = VsockFrame::new(channel, FrameFlags(flags_raw), seq, payload)
        .map_err(|e| e.to_string())?;
    frame.encode().map_err(|e| e.to_string())
}

pub fn encode_lmk_trim_frame_bytes(seq: u32, min_oom_adj: i32) -> Result<Vec<u8>, String> {
    // 将 AOSP `LMK_PROCPRIO` 指令封装至 `ChannelId::Control` Vsock 帧发送给 Guest 守护进程
    let cmd = LmkCommand::ProcPrio {
        pid: 0,
        uid: 0,
        oom_adj: min_oom_adj,
    }
    .encode_be();
    encode_vsock_frame_bytes(ChannelId::Control as u8, 0, seq, cmd)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeCoreVersion(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    write_jstring(&mut env, env!("CARGO_PKG_VERSION"))
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeSendHardwareBuffer(
    env: JNIEnv,
    _this: jni::objects::JObject,
    buffer: jni::objects::JObject,
    socket: jint,
) -> jint {
    use std::ffi::c_void;

    #[link(name = "android")]
    unsafe extern "C" {
        fn AHardwareBuffer_fromHardwareBuffer(
            env: *mut jni::sys::JNIEnv,
            buffer: jni::sys::jobject,
        ) -> *mut c_void;
        fn AHardwareBuffer_sendHandleToUnixSocket(buffer: *const c_void, socket: jint) -> jint;
    }

    const EINVAL: jint = 22;
    if socket < 0 || buffer.is_null() {
        return -EINVAL;
    }
    // SAFETY: The caller keeps the Java HardwareBuffer and socket open through
    // this synchronous call. The NDK borrows both; no acquire/release or close.
    unsafe {
        let handle = AHardwareBuffer_fromHardwareBuffer(env.get_raw(), buffer.as_raw());
        if handle.is_null() {
            return -EINVAL;
        }
        AHardwareBuffer_sendHandleToUnixSocket(handle, socket)
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeResolveQuirksJson(
    mut env: JNIEnv,
    _class: JClass,
    capabilities_json: JString,
) -> jstring {
    let out = match read_jstring(&mut env, capabilities_json) {
        Ok(raw) => resolve_quirks_json(&raw),
        Err(e) => to_json_envelope::<()>(Err(e)),
    };
    write_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeBuildAvfLaunchSpecJson(
    mut env: JNIEnv,
    _class: JClass,
    request_json: JString,
    quirks_json: JString,
) -> jstring {
    let out = match (
        read_jstring(&mut env, request_json),
        read_jstring(&mut env, quirks_json),
    ) {
        (Ok(req), Ok(quirks)) => build_avf_spec_json(&req, &quirks),
        (Err(e), _) | (_, Err(e)) => to_json_envelope::<()>(Err(e)),
    };
    write_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeInspectImagePathJson(
    mut env: JNIEnv,
    _class: JClass,
    image_path: JString,
) -> jstring {
    let out = match read_jstring(&mut env, image_path) {
        Ok(p) => inspect_image_path_json(&p),
        Err(e) => to_json_envelope::<()>(Err(e)),
    };
    write_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeInspectGsiFdJson(
    mut env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jstring {
    #[cfg(unix)]
    let result = (|| {
        use std::os::fd::BorrowedFd;
        if fd < 0 {
            return Err("无效镜像句柄".to_string());
        }
        // SAFETY: 隔离服务在 ParcelFileDescriptor.use 内同步调用，借用范围仅到 dup 完成。
        let owned = unsafe { BorrowedFd::borrow_raw(fd) }
            .try_clone_to_owned()
            .map_err(|e| e.to_string())?;
        openavm_userspace::inspect(owned.into()).map_err(|e| e.to_string())
    })();
    #[cfg(not(unix))]
    let result = Err::<(), _>(format!("此平台不支持 Android 文件描述符 {fd}"));
    write_jstring(&mut env, &to_json_envelope(result))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativePrepareGuestJson(
    mut env: JNIEnv,
    _class: JClass,
    image_path: JString,
    root: JString,
    apex_diagnostics: jboolean,
) -> jstring {
    let result = (|| {
        let image = read_jstring(&mut env, image_path)?;
        let directory = read_jstring(&mut env, root)?;
        let file = std::fs::File::open(image).map_err(|e| e.to_string())?;
        let prepare = if apex_diagnostics == jni::sys::JNI_TRUE {
            openavm_userspace::prepare_for_apexd_diagnostics
        } else {
            openavm_userspace::prepare
        };
        prepare(file, Path::new(&directory)).map_err(|e| e.to_string())
    })();
    write_jstring(&mut env, &to_json_envelope(result))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeStageArtJson(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
) -> jstring {
    let result = read_jstring(&mut env, root).and_then(|directory| {
        openavm_userspace::stage_art(Path::new(&directory)).map_err(|e| e.to_string())
    });
    write_jstring(&mut env, &to_json_envelope(result))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeExpandSparseImageJson(
    mut env: JNIEnv,
    _class: JClass,
    src_path: JString,
    dst_path: JString,
) -> jstring {
    let out = match (read_jstring(&mut env, src_path), read_jstring(&mut env, dst_path)) {
        (Ok(s), Ok(d)) => expand_sparse_image_json(&s, &d),
        (Err(e), _) | (_, Err(e)) => to_json_envelope::<()>(Err(e)),
    };
    write_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeResolveGpuPolicyJson(
    mut env: JNIEnv,
    _class: JClass,
    gpu_vendor: JString,
) -> jstring {
    let out = match read_jstring(&mut env, gpu_vendor) {
        Ok(v) => resolve_gpu_policy_json(&v),
        Err(e) => to_json_envelope::<()>(Err(e)),
    };
    write_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeEvaluateMemorySlopeJson(
    mut env: JNIEnv,
    _class: JClass,
    prev_meminfo: JString,
    prev_ts_ms: jlong,
    curr_meminfo: JString,
    curr_ts_ms: jlong,
) -> jstring {
    let out = match (
        read_jstring(&mut env, prev_meminfo),
        read_jstring(&mut env, curr_meminfo),
    ) {
        (Ok(p), Ok(c)) => evaluate_memory_slope_json(
            &p,
            prev_ts_ms.max(0) as u64,
            &c,
            curr_ts_ms.max(0) as u64,
        ),
        (Err(e), _) | (_, Err(e)) => to_json_envelope::<()>(Err(e)),
    };
    write_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeEncodeVsockFrame(
    mut env: JNIEnv,
    _class: JClass,
    channel_id: jint,
    flags: jint,
    seq: jint,
    payload: JByteArray,
) -> jbyteArray {
    let Ok(raw_payload) = env.convert_byte_array(&payload) else {
        return std::ptr::null_mut();
    };
    let Ok(ch) = u8::try_from(channel_id) else {
        return std::ptr::null_mut();
    };
    let Ok(fl) = u16::try_from(flags) else {
        return std::ptr::null_mut();
    };
    match encode_vsock_frame_bytes(ch, fl, seq as u32, raw_payload) {
        Ok(bytes) => write_jbyte_array(&mut env, &bytes),
        Err(_) => std::ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeEncodeLmkTrimFrame(
    mut env: JNIEnv,
    _class: JClass,
    seq: jint,
    min_oom_adj: jint,
) -> jbyteArray {
    match encode_lmk_trim_frame_bytes(seq as u32, min_oom_adj) {
        Ok(bytes) => write_jbyte_array(&mut env, &bytes),
        Err(_) => std::ptr::null_mut(),
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    #[test]
    fn jni_json_roundtrip_and_control_frames_work_without_panicking() {
        let bad = resolve_quirks_json("{not-json");
        assert!(bad.contains(r#""ok":"false""#));

        let gpu = resolve_gpu_policy_json("ARM Immortalis-G925");
        assert!(gpu.contains(r#""ok":"true""#));
        assert!(gpu.contains(r#""gfxstream-vulkan""#));
        assert!(gpu.contains(r#""afbc""#));

        let trim = encode_lmk_trim_frame_bytes(5, 500).unwrap();
        let (decoded, consumed) = VsockFrame::decode(&trim).unwrap();
        assert_eq!(consumed, trim.len());
        assert_eq!(decoded.header.channel, ChannelId::Control);
        assert_eq!(decoded.payload.len(), 16);
    }
}
