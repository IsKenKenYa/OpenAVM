// SPDX-License-Identifier: AGPL-3.0-only
//! Adapt the deprecated packet-class LD ABS/IND encodings used by Android's
//! netd.o to uBPF. All normal opcodes and native codegen stay upstream.
//! https://docs.kernel.org/bpf/standardization/instruction-set.html#legacy-bpf-packet-access-instructions
const READ_PACKET: i32 = 4096;
const INVALID: i64 = -(libc::EINVAL as i64);

fn word(op: u8, regs: u8, off: i16, imm: i32) -> [u8; 8] {
    let mut w = [op, regs, 0, 0, 0, 0, 0, 0];
    w[2..4].copy_from_slice(&off.to_le_bytes());
    w[4..].copy_from_slice(&imm.to_le_bytes());
    w
}

fn imm(w: &[u8]) -> i32 {
    i32::from_le_bytes([w[4], w[5], w[6], w[7]])
}

pub(super) fn lower(input: Vec<u8>) -> Result<Vec<u8>, i64> {
    if input.len() % 8 != 0 || input.is_empty() {
        return Err(INVALID);
    }
    let is_packet = |op| matches!(op, 0x20 | 0x28 | 0x30 | 0x40 | 0x48 | 0x50);
    let is_func = |w: &[u8]| w[0] == 0x18 && w[1] >> 4 == 4;
    if !input.chunks_exact(8).any(|w| is_packet(w[0]) || is_func(w)) {
        return Ok(input);
    }
    let mut positions = Vec::with_capacity(input.len() / 8);
    let mut branches = Vec::new();
    let mut out = Vec::new();
    for (pc, w) in input.chunks_exact(8).enumerate() {
        let start = out.len() / 8;
        positions.push(start);
        if is_packet(w[0]) {
            let indirect = w[0] & 0x40 != 0;
            let src = w[1] >> 4;
            if w[1] & 15 != 0 || src > 10 || (!indirect && src != 0) || w[2..4] != [0, 0] {
                return Err(INVALID);
            }
            // r6 is the packet context. A load, like a call, clobbers r1-r5.
            // Preserve the index first, even when it was held in r1.
            if indirect {
                out.extend(word(0xbc, (src << 4) | 2, 0, 0));
                out.extend(word(0x04, 2, 0, imm(w)));
            } else {
                out.extend(word(0xb4, 2, 0, imm(w)));
            }
            out.extend(word(0xbf, 0x61, 0, 0));
            out.extend(word(0xb4, 3, 0, 4 >> ((w[0] >> 3) & 3)));
            out.extend(word(0x85, 0, 0, READ_PACKET));
            // An out-of-bounds read terminates this filter with zero.
            out.extend(word(0x75, 0, 2, 0));
            out.extend(word(0xb4, 0, 0, 0));
            out.extend(word(0x95, 0, 0, 0));
        } else {
            if is_func(w)
                || (matches!(w[0] & 7, 5 | 6) && w[0] != 0x95 && !(w[0] == 0x85 && w[1] == 0))
            {
                let wide = is_func(w) || matches!(w[0], 0x06 | 0x85);
                let displacement = if wide {
                    imm(w)
                } else {
                    i16::from_le_bytes([w[2], w[3]]) as i32
                };
                let target = (pc + 1)
                    .checked_add_signed(displacement as isize)
                    .ok_or(INVALID)?;
                branches.push((start, target, wide));
            }
            out.extend_from_slice(w);
        }
        if out.len() > 16384 * 8 {
            return Err(-(libc::E2BIG as i64));
        }
    }
    for (pc, target, wide) in branches {
        let dest = *positions.get(target).ok_or(INVALID)?;
        let delta = dest as i32 - pc as i32 - 1;
        let i = pc * 8;
        if is_func(&out[i..]) {
            // A non-executable image carries an instruction index, never a
            // pointer. The upper half of an LDDW is not a valid entry point.
            if out[dest * 8] == 0 {
                return Err(INVALID);
            }
            out[i + 1] &= 15;
            out[i + 4..i + 8].copy_from_slice(&(dest as u32).to_le_bytes());
        } else if wide {
            out[i + 4..i + 8].copy_from_slice(&delta.to_le_bytes());
        } else {
            out[i + 2..i + 4]
                .copy_from_slice(&i16::try_from(delta).map_err(|_| INVALID)?.to_le_bytes());
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn function_reference_uses_relocated_instruction_index() -> Result<(), i64> {
        let code = |offset| {
            [
                word(0x18, 0x42, 0, offset),
                [0; 8],
                word(0x30, 0, 0, 0),
                word(0x95, 0, 0, 0),
            ]
            .concat()
        };
        let out = lower(code(2))?;
        // Two LDDW words and seven instructions for the absolute packet read.
        assert_eq!(out[..8], word(0x18, 2, 0, 9));
        for invalid in [0, 3, -2, i32::MAX] {
            assert_eq!(lower(code(invalid)), Err(INVALID));
        }
        Ok(())
    }

    #[test]
    fn abs_and_ind_fix_forward_backward_and_local_calls() -> Result<(), i64> {
        let out = lower(
            [
                word(0x15, 1, 1, 0),
                word(0x48, 0x70, 0, 0),
                word(0x85, 0x10, 0, 1),
                word(0x30, 0, 0, 15),
                word(0x05, 0, -5, 0),
            ]
            .concat(),
        )?;
        let w: Vec<_> = out.chunks_exact(8).collect();
        assert_eq!(w[0], word(0x15, 1, 8, 0));
        assert_eq!(w[1], word(0xbc, 0x72, 0, 0));
        assert_eq!(w[4], word(0xb4, 3, 0, 2));
        assert_eq!(w[5], word(0x85, 0, 0, READ_PACKET));
        assert_eq!(w[9], word(0x85, 0x10, 0, 7));
        assert_eq!(w[10], word(0xb4, 2, 0, 15));
        assert_eq!(w[12], word(0xb4, 3, 0, 1));
        assert_eq!(w[17], word(0x05, 0, -18, 0));
        Ok(())
    }

    #[test]
    fn rejects_malformed_loads_and_out_of_range_targets() {
        for w in [
            word(0x20, 0x10, 0, 0),
            word(0x48, 1, 0, 0),
            word(0x50, 0xb0, 0, 0),
        ] {
            assert_eq!(lower(w.to_vec()), Err(INVALID));
        }
        assert_eq!(
            lower([word(0x05, 0, 1, 0), word(0x28, 0, 0, 9)].concat()),
            Err(INVALID)
        );
    }
}
