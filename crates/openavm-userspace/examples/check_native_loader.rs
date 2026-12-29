//! Offline layout check for a host executable launched from an APK by linker64.
//! The input is never executed. Passing says nothing about its runtime isolation.
use elf::{
    ElfBytes, abi, dynamic::DynamicTable, endian::LittleEndian, file::Class, segment::ProgramHeader,
};
use std::{error::Error, fs::File, io::Read};

const PAGE: u64 = 16 * 1024;
const MAX_BYTES: u64 = 64 * 1024 * 1024;

// Segments sorted by virtual address must not map the same host page twice.
// Account for the BSS tail, not just the data backed by the file.
fn check_loads(loads: &[ProgramHeader], entry: u64) -> Result<(), &'static str> {
    let mut previous_end_page = 0;
    let mut entry_in_text = false;
    for load in loads {
        if load.p_memsz == 0 || load.p_filesz > load.p_memsz {
            return Err("invalid PT_LOAD size");
        }
        if load.p_align < PAGE
            || !load.p_align.is_power_of_two()
            || load.p_offset % load.p_align != load.p_vaddr % load.p_align
        {
            return Err("invalid PT_LOAD alignment for 16 KiB");
        }
        let end = load
            .p_vaddr
            .checked_add(load.p_memsz)
            .ok_or("address overflow")?;
        if load.p_vaddr / PAGE < previous_end_page {
            return Err("unordered PT_LOAD or shared 16 KiB page");
        }
        previous_end_page = end.div_ceil(PAGE);
        if load.p_flags & abi::PF_X != 0 {
            if load.p_flags & abi::PF_W != 0 {
                return Err("writable executable PT_LOAD");
            }
            entry_in_text |= entry >= load.p_vaddr
                && entry
                    .checked_add(4)
                    .is_some_and(|end| end <= load.p_vaddr + load.p_filesz);
        }
    }
    if entry == 0 || !entry.is_multiple_of(4) || !entry_in_text {
        return Err("entry outside file-backed AArch64 code");
    }
    Ok(())
}

fn check_pie(bytes: &[u8]) -> Result<(), &'static str> {
    let mut pie = false;
    for tag in DynamicTable::new(LittleEndian, Class::ELF64, bytes) {
        match tag.d_tag {
            abi::DT_NULL => return if pie { Ok(()) } else { Err("missing DF_1_PIE") },
            abi::DT_FLAGS_1 => pie = tag.d_val() & abi::DF_1_PIE as u64 != 0,
            abi::DT_TEXTREL => return Err("text relocations"),
            abi::DT_FLAGS if tag.d_val() & abi::DF_TEXTREL as u64 != 0 => {
                return Err("text relocations");
            }
            _ => {}
        }
    }
    Err("unterminated PT_DYNAMIC")
}

fn check(data: &[u8]) -> Result<usize, Box<dyn Error>> {
    let elf = ElfBytes::<LittleEndian>::minimal_parse(data)?;
    if elf.ehdr.class != Class::ELF64
        || elf.ehdr.e_machine != abi::EM_AARCH64
        || elf.ehdr.e_type != abi::ET_DYN
    {
        return Err("expected AArch64 ELF64 ET_DYN".into());
    }
    let headers = elf.segments().ok_or("missing program headers")?;
    let mut loads = Vec::new();
    let mut interpreter = None;
    let mut dynamic = None;
    for header in headers {
        match header.p_type {
            abi::PT_LOAD => {
                elf.segment_data(&header)?;
                loads.push(header);
            }
            abi::PT_INTERP => {
                if interpreter.replace(elf.segment_data(&header)?).is_some() {
                    return Err("duplicate PT_INTERP".into());
                }
            }
            abi::PT_DYNAMIC => {
                if dynamic.replace(elf.segment_data(&header)?).is_some() {
                    return Err("duplicate PT_DYNAMIC".into());
                }
            }
            abi::PT_GNU_STACK if header.p_flags & abi::PF_X != 0 => {
                return Err("executable stack".into());
            }
            _ => {}
        }
    }
    check_loads(&loads, elf.ehdr.e_entry)?;
    if interpreter != Some(b"/system/bin/linker64\0".as_slice()) {
        return Err("expected PT_INTERP /system/bin/linker64".into());
    }
    check_pie(dynamic.ok_or("missing PT_DYNAMIC")?)?;
    Ok(loads.len())
}

fn main() -> Result<(), Box<dyn Error>> {
    let mut args = std::env::args_os().skip(1);
    let Some(path) = args.next().filter(|_| args.next().is_none()) else {
        return Err("usage: check_native_loader <host-executable>".into());
    };
    let file = File::open(path)?;
    if !file.metadata()?.is_file() {
        return Err("expected a regular file".into());
    }
    let mut data = Vec::new();
    file.take(MAX_BYTES + 1).read_to_end(&mut data)?;
    if data.len() as u64 > MAX_BYTES {
        return Err("file larger than 64 MiB".into());
    }
    let count = check(&data)?;
    println!("AArch64 PIE, linker64, {count} separate 16 KiB PT_LOAD ranges (layout only)");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const TEXT: ProgramHeader = ProgramHeader {
        p_type: abi::PT_LOAD,
        p_flags: abi::PF_R | abi::PF_X,
        p_offset: 0,
        p_vaddr: 0,
        p_paddr: 0,
        p_filesz: 0x1234,
        p_memsz: 0x1234,
        p_align: PAGE,
    };

    #[test]
    fn nonzero_offsets_are_valid_when_congruent() {
        let ro = ProgramHeader {
            p_flags: abi::PF_R,
            p_offset: 0x1234,
            p_vaddr: PAGE + 0x1234,
            ..TEXT
        };
        assert!(check_loads(&[TEXT, ro], 4).is_ok());
        for bad in [
            ProgramHeader {
                p_align: 4096,
                ..ro
            },
            ProgramHeader { p_offset: 0, ..ro },
            ProgramHeader {
                p_vaddr: 0x1234,
                ..ro
            },
        ] {
            assert!(check_loads(&[TEXT, bad], 4).is_err());
        }
    }

    #[test]
    fn rejects_overlapping_bss_or_overflow() {
        let data = ProgramHeader {
            p_flags: abi::PF_R | abi::PF_W,
            p_vaddr: PAGE,
            ..TEXT
        };
        let bss = ProgramHeader {
            p_memsz: PAGE + 1,
            ..TEXT
        };
        let overflow = ProgramHeader {
            p_memsz: u64::MAX,
            ..data
        };
        assert!(check_loads(&[bss, data], 4).is_err());
        assert!(check_loads(&[TEXT, overflow], 4).is_err());
    }

    #[test]
    fn rejects_writable_code_and_invalid_entry_points() {
        let writable = ProgramHeader {
            p_flags: abi::PF_W | abi::PF_X,
            ..TEXT
        };
        let short = ProgramHeader {
            p_filesz: 6,
            ..TEXT
        };
        let bss = ProgramHeader {
            p_memsz: PAGE,
            ..TEXT
        };
        assert!(check_loads(&[writable], 4).is_err());
        assert!(check_loads(&[short], 4).is_err());
        for entry in [0, 1, TEXT.p_filesz, PAGE] {
            assert!(check_loads(&[bss], entry).is_err());
        }
    }

    #[test]
    fn requires_pie_flag_before_dynamic_terminator() {
        let tags = [abi::DT_FLAGS_1, abi::DF_1_PIE, abi::DT_NULL, 0];
        let bytes = tags.map(i64::to_le_bytes).concat();
        assert!(check_pie(&bytes).is_ok());
        assert!(check_pie(&bytes[16..]).is_err());
        assert!(check_pie(&bytes[..31]).is_err());
        assert!(check_pie(&[&bytes[16..], &bytes].concat()).is_err());
        assert!(check(&bytes).is_err());
    }

    #[test]
    fn rejects_text_relocations_in_both_abi_forms() {
        for (tag, value) in [(abi::DT_TEXTREL, 0), (abi::DT_FLAGS, abi::DF_TEXTREL)] {
            let tags = [abi::DT_FLAGS_1, abi::DF_1_PIE, tag, value, abi::DT_NULL, 0];
            assert!(check_pie(&tags.map(i64::to_le_bytes).concat()).is_err());
        }
    }
}
