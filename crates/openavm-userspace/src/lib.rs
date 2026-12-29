//! 后端 B 的只读 GSI 检查与受限启动准备，不挂载镜像，不向 APK 中嵌入 GSI 内容。
use elf::{ElfBytes, abi, endian::LittleEndian, file::Class};
use ext4_view::Ext4;
use serde::Serialize;
use std::collections::BTreeSet;
use std::fs::File;
use std::io::{Cursor, Read, Seek, SeekFrom};
use std::path::Path;

mod stage;
mod stream_digest;
pub use stage::{StageReport, prepare, prepare_for_apexd_diagnostics, stage_art};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const MIB: u64 = 1024 * 1024;
const PROP: &str = "/system/build.prop";
const INIT: &str = "/system/bin/init";
const BOOT_LINKER: &str = "/system/bin/bootstrap/linker64";
const RUNTIME_APEX: &str = "/system/apex/com.android.runtime.apex";

#[derive(Debug, Serialize)]
pub struct Inspection {
    pub release: String,
    pub sdk: u32,
    pub build_id: String,
    pub init_needed: usize,
    pub apex_count: usize,
    pub init_interpreter: String,
    pub system_image_bytes: u64,
}

// ext4-view 分配块组表之前限定工作量。尾部 AVB 元数据不属于文件系统。
fn check_budget(sb: &[u8; 1024], file_size: u64) -> Result<()> {
    let value = |i: usize| u64::from(u32::from_le_bytes([sb[i], sb[i + 1], sb[i + 2], sb[i + 3]]));
    if sb[56..58] != [0x53, 0xef] {
        return Err("后端 B 当前需要未压缩的 ext4 系统镜像".into());
    }
    let log = value(24);
    if log > 6 {
        return Err("ext4 块大小无效".into());
    }
    let blocks = value(4) | (value(336) << 32);
    let per_group = value(32);
    let first = value(20);
    if blocks <= first
        || blocks > file_size / (1024 << log)
        || per_group == 0
        || (blocks - first).div_ceil(per_group) > 32768
    {
        return Err("ext4 块数、块组超限或文件不完整".into());
    }
    Ok(())
}

fn open_gsi(mut image: File) -> Result<Ext4> {
    let mut sb = [0; 1024];
    image.seek(SeekFrom::Start(1024))?;
    image.read_exact(&mut sb)?;
    check_budget(&sb, image.metadata()?.len())?;
    Ok(Ext4::load(Box::new(image))?)
}

fn read_file(fs: &Ext4, path: &str, limit: u64) -> Result<Vec<u8>> {
    let file = fs
        .open(path)
        .map_err(|e| format!("读取 {path} 失败 · {e}"))?;
    let size = file.metadata().len();
    if size == 0 || size > limit {
        return Err(format!("文件长度超出限制 · {path}").into());
    }
    let mut data = Vec::with_capacity(size as usize);
    file.take(size).read_to_end(&mut data)?;
    if data.len() as u64 != size {
        return Err(format!("未完整读取 {path}").into());
    }
    Ok(data)
}

fn property(text: &str, key: &str) -> Result<String> {
    let v = text
        .lines()
        .filter_map(|line| line.split_once('='))
        .find_map(|(k, v)| (k == key).then_some(v.trim()))
        .ok_or_else(|| format!("GSI 未声明 {key}"))?;
    if v.is_empty()
        || v.len() > 80
        || !v
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-+".contains(&b))
    {
        return Err(format!("镜像属性格式无效 · {key}").into());
    }
    Ok(v.to_owned())
}

#[derive(Debug)]
struct ElfInfo {
    interp: Option<String>,
    needed: BTreeSet<String>,
}

fn library_name(name: &str) -> bool {
    name.len() <= 180
        && name.ends_with(".so")
        && !name.starts_with('.')
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b".-_+@".contains(&b))
}

fn parse_elf(data: &[u8]) -> Result<ElfInfo> {
    let elf = ElfBytes::<LittleEndian>::minimal_parse(data)?;
    if elf.ehdr.class != Class::ELF64
        || elf.ehdr.e_machine != abi::EM_AARCH64
        || elf.ehdr.e_type != abi::ET_DYN
    {
        return Err("需要 64 位 ARM 动态 ELF".into());
    }
    let segments = elf.segments().ok_or("缺少 ELF 程序头")?;
    let interp = match segments.iter().find(|p| p.p_type == abi::PT_INTERP) {
        None => None,
        Some(ph) => {
            let path = std::ffi::CStr::from_bytes_with_nul(elf.segment_data(&ph)?)?.to_str()?;
            if !matches!(
                path,
                BOOT_LINKER | "/system/bin/linker64" | "/apex/com.android.runtime/bin/linker64"
            ) {
                return Err("GSI 指定的链接器路径不支持".into());
            }
            Some(path.to_owned())
        }
    };
    let mut needed = BTreeSet::new();
    let common = elf.find_common_data()?;
    if let Some(dynamic) = common.dynamic {
        for dep in dynamic.iter().filter(|d| d.d_tag == abi::DT_NEEDED) {
            let strings = common
                .dynsyms_strs
                .as_ref()
                .ok_or("缺少 ELF 动态字符串表")?;
            let lib = strings.get(usize::try_from(dep.d_val())?)?;
            if !library_name(lib) || needed.len() >= 128 {
                return Err("不支持的 ELF 库名或依赖过多".into());
            }
            needed.insert(lib.to_owned());
        }
    }
    Ok(ElfInfo { interp, needed })
}

pub fn inspect(image: File) -> Result<Inspection> {
    let system_image_bytes = image.metadata()?.len();
    let fs = open_gsi(image)?;
    let props = read_file(&fs, PROP, 256 * 1024)?;
    let props = std::str::from_utf8(&props)?;
    let sdk: u32 = property(props, "ro.build.version.sdk")?.parse()?;
    if !(35..=37).contains(&sdk) || property(props, "ro.product.cpu.abi")? != "arm64-v8a" {
        return Err("仅支持 Android 15–17 ARM64 GSI".into());
    }
    let mut apex_count = 0;
    for entry in fs.read_dir("/system/apex")?.take(1025) {
        let item = entry?;
        let name = item.file_name();
        let name = name.as_str()?;
        if name.ends_with(".apex") || name.ends_with(".capex") {
            apex_count += 1;
        }
    }
    let init = parse_elf(&read_file(&fs, INIT, 16 * MIB)?)?;
    for path in [
        BOOT_LINKER,
        "/system/bin/servicemanager",
        "/system/bin/app_process64",
        "/system/bin/surfaceflinger",
    ] {
        parse_elf(&read_file(&fs, path, 32 * MIB)?).map_err(|e| format!("{path} · {e}"))?;
    }
    for path in [
        RUNTIME_APEX,
        "/system/etc/init/hw/init.rc",
        "/system/framework/services.jar",
    ] {
        if fs
            .metadata(path)
            .map_err(|e| format!("{path} · {e}"))?
            .len()
            == 0
        {
            return Err(format!("空文件 · {path}").into());
        }
    }
    Ok(Inspection {
        release: property(props, "ro.build.version.release")?,
        build_id: property(props, "ro.build.id")?,
        sdk,
        init_needed: init.needed.len(),
        init_interpreter: init.interp.ok_or("init 未指定动态链接器")?,
        apex_count,
        system_image_bytes,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_avb_tail_but_rejects_truncation_and_unbounded_groups() {
        let mut sb = [0; 1024];
        sb[56..58].copy_from_slice(&[0x53, 0xef]);
        sb[4..8].copy_from_slice(&100_000u32.to_le_bytes());
        sb[24] = 2;
        sb[32..36].copy_from_slice(&32768u32.to_le_bytes());
        assert!(check_budget(&sb, 409_600_512).is_ok());
        assert!(check_budget(&sb, 409_599_999).is_err());
        sb[32..36].copy_from_slice(&1u32.to_le_bytes());
        assert!(check_budget(&sb, 409_600_512).is_err());
        sb[32] = 0;
        assert!(check_budget(&sb, u64::MAX).is_err());
    }

    #[test]
    fn rejects_paths_in_dependencies_and_untrusted_display_fields() {
        for v in [
            "libc.so",
            "libc++.so",
            "libfoo-V2_ndk.so",
            "android.hardware.graphics.common@1.2.so",
        ] {
            assert!(library_name(v));
        }
        for v in [
            "../a.so",
            "/system/lib.so",
            "a\\b.so",
            "x.so.1",
            ".so",
            "lib.so\0",
        ] {
            assert!(!library_name(v));
        }
        assert!(property("x=\u{202e}untrusted", "x").is_err());
        assert_eq!(
            property("# x=bad\nx=DP11.261030.003\n", "x")
                .ok()
                .as_deref(),
            Some("DP11.261030.003")
        );
        assert!(parse_elf(&[0; 1024]).is_err());
    }
}
