//! 面向 Android 宿主（Kotlin / Jetpack Compose）的薄 JNI 桥接层。
//! 所有内部核心逻辑均位于 `openavm-core` / `openavm-storage` / `openavm-protocol`，
//! 本层仅负责无 Panic 的结构化 JSON 编解码与 JNI 字符串转换。

use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::jstring;
use openavm_core::{
    AvfLaunchSpecBuilder, DeviceCapabilities, GpuPipelineConfig, MemInfoSnapshot,
    MemPressureMonitor, QuirkDecision, resolve_backend_and_quirks,
};
use openavm_storage::inspect_image_file;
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

#[derive(Deserialize)]
struct AvfBuildRequest {
    vm_name: String,
    kernel_path: String,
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

/// 纯 Rust 业务入口（可直接被宿主单元测试调用，无需 JVM 环境）。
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

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_openavm_nativebridge_OpenAvmNativeBridge_nativeCoreVersion(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    write_jstring(&mut env, env!("CARGO_PKG_VERSION"))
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
    prev_ts_ms: i64,
    curr_meminfo: JString,
    curr_ts_ms: i64,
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

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    #[test]
    fn jni_json_roundtrip_handles_valid_and_invalid_inputs_without_panicking() {
        let bad = resolve_quirks_json("{not-json");
        assert!(bad.contains(r#""ok":"false""#));

        let gpu = resolve_gpu_policy_json("ARM Immortalis-G925");
        assert!(gpu.contains(r#""ok":"true""#));
        assert!(gpu.contains(r#""gfxstream-vulkan""#));
        assert!(gpu.contains(r#""afbc""#));
    }
}
