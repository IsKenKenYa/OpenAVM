// SPDX-License-Identifier: AGPL-3.0-only
//! C bridge for a single immutable, validated Guest policy.
//! No file access, host policy access or writable policy state.
use super::{
    Database,
    policy::{Class, ClassId, HasPolicyId, PolicyId},
};
use std::{
    ffi::{CStr, c_char, c_int, c_void},
    panic::{UnwindSafe, catch_unwind},
    ptr,
    sync::OnceLock,
};

struct Loaded {
    db: Database,
    version: c_int,
    mls: c_int,
}

static POLICY: OnceLock<Loaded> = OnceLock::new();
const INVALID: c_int = -22;
const DENIED: c_int = -13;
const BUSY: c_int = -16;
const RANGE: c_int = -34;

fn query(f: impl FnOnce(&Database) -> Option<c_int> + UnwindSafe) -> c_int {
    match catch_unwind(|| f(&POLICY.get()?.db)) {
        Ok(Some(result)) => result,
        _ => INVALID,
    }
}

// SAFETY: The C interface requires a host-owned, NUL-terminated string alive
// for the entire call. Never dereference an address from Guest memory here.
unsafe fn field<'a>(text: *const c_char) -> Option<&'a str> {
    if text.is_null() {
        return None;
    }
    let text = unsafe { CStr::from_ptr(text) }.to_str().ok()?;
    (1..=4096).contains(&text.len()).then_some(text)
}

/// # Safety
/// data must address len readable bytes of trusted, digest-verified policydb.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_policy_load(data: *const c_void, len: usize) -> c_int {
    if POLICY.get().is_some() {
        return BUSY;
    }
    if data.is_null() || !(24..(1 << 24)).contains(&len) {
        return INVALID;
    }
    let bytes = unsafe { std::slice::from_raw_parts(data.cast::<u8>(), len) };
    let Ok(Ok(db)) = catch_unwind(|| Database::parse(bytes)) else {
        return INVALID;
    };
    // Starnix validates the fixed eight-byte signature, version and MLS
    // configuration before we read these two little-endian header fields.
    let version = c_int::from_le_bytes([bytes[16], bytes[17], bytes[18], bytes[19]]);
    let mls = c_int::from(bytes[20] & 1);
    match POLICY.set(Loaded { db, version, mls }) {
        Ok(()) => 0,
        Err(_) => BUSY,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn avm_policy_version() -> c_int {
    POLICY.get().map_or(INVALID, |p| p.version)
}

#[unsafe(no_mangle)]
pub extern "C" fn avm_policy_mls() -> c_int {
    POLICY.get().map_or(INVALID, |p| p.mls)
}

/// # Safety
/// context must be a valid NUL-terminated host string.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_policy_valid(context: *const c_char) -> c_int {
    query(|db| {
        db.context(unsafe { field(context) }?).ok()?;
        Some(0)
    })
}

/// # Safety
/// Inputs must be valid NUL-terminated host strings.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_policy_permits(
    src: *const c_char,
    dst: *const c_char,
    kind: *const c_char,
    perm: *const c_char,
) -> c_int {
    query(|db| {
        let granted =
            unsafe { db.permits(field(src)?, field(dst)?, field(kind)?, field(perm)?) }.ok()?;
        Some(if granted { 0 } else { DENIED })
    })
}

/// # Safety
/// kind must be a valid NUL-terminated host string.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_policy_class(kind: *const c_char) -> c_int {
    query(|db| {
        let kind = unsafe { field(kind) }?;
        let id = db.0.classes().get_by_name(kind.as_bytes())?.id();
        Some(id.as_u32() as c_int)
    })
}

/// # Safety
/// kind and perm must be valid NUL-terminated host strings.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_policy_perm(kind: *const c_char, perm: *const c_char) -> c_int {
    query(|db| {
        let kind = unsafe { field(kind) }?;
        let class = db.0.classes().get_by_name(kind.as_bytes())?;
        let permission =
            db.0.find_permission_id_by_name(class, unsafe { field(perm) }?)?;
        Some(permission.as_u32() as c_int)
    })
}

fn class_by_id(db: &Database, id: c_int) -> Option<&Class> {
    db.0.classes()
        .get_by_id(ClassId::from_u32(id.try_into().ok()?)?)
}

// SAFETY: Caller provides cap writable bytes, disjoint from query inputs.
unsafe fn write_string(out: *mut c_char, cap: usize, bytes: &[u8]) -> c_int {
    if bytes.is_empty() || bytes.contains(&0) {
        return INVALID;
    }
    if bytes.len() >= cap {
        return RANGE;
    }
    unsafe {
        ptr::copy_nonoverlapping(bytes.as_ptr(), out.cast(), bytes.len());
        *out.add(bytes.len()) = 0;
    }
    0
}

/// # Safety
/// kind must be a host C string. out must address cap writable bytes
/// distinct from the input.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_policy_perm_name(
    kind: *const c_char,
    id: c_int,
    out: *mut c_char,
    cap: usize,
) -> c_int {
    if out.is_null() || cap == 0 {
        return INVALID;
    }
    unsafe { *out = 0 };
    query(|db| {
        let kind = unsafe { field(kind) }?;
        let id = u32::try_from(id).ok()?;
        let permissions = db.0.find_class_permissions_by_name(kind).ok()?;
        let (_, name) = permissions.iter().find(|(perm, _)| perm.as_u32() == id)?;
        if !name.iter().all(|b| b.is_ascii_alphanumeric() || *b == b'_') {
            return None;
        }
        Some(unsafe { write_string(out, cap, name) })
    })
}

/// # Safety
/// src and dst must be host C strings. Output pointers must be aligned,
/// disjoint, writable u32 locations, never Guest pointers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_policy_access(
    src: *const c_char,
    dst: *const c_char,
    class_id: c_int,
    allowed: *mut u32,
    auditallow: *mut u32,
    auditdeny: *mut u32,
) -> c_int {
    for output in [allowed, auditallow, auditdeny] {
        if !output.is_null() {
            unsafe { *output = 0 };
        }
    }
    if allowed.is_null()
        || auditallow.is_null()
        || auditdeny.is_null()
        || allowed == auditallow
        || allowed == auditdeny
        || auditallow == auditdeny
    {
        return INVALID;
    }
    query(|db| {
        let source = db.context(unsafe { field(src) }?).ok()?;
        let target = db.context(unsafe { field(dst) }?).ok()?;
        let class = class_by_id(db, class_id)?;
        let decision = db.0.compute_access_decision(&source, &target, class);
        unsafe {
            *auditallow = decision.auditallow.value();
            *auditdeny = decision.auditdeny.value();
            *allowed = decision.allow.value();
        }
        Some(0)
    })
}

/// # Safety
/// Inputs must be host C strings. out must address cap writable bytes
/// distinct from the inputs.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_policy_create(
    src: *const c_char,
    dst: *const c_char,
    kind: *const c_char,
    out: *mut c_char,
    cap: usize,
) -> c_int {
    let class_id = unsafe { avm_policy_class(kind) };
    unsafe { avm_policy_create_id(src, dst, class_id, out, cap) }
}

/// # Safety
/// src and dst must be host C strings. out must address cap writable
/// bytes distinct from the inputs. No filename transitions are applied.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn avm_policy_create_id(
    src: *const c_char,
    dst: *const c_char,
    class_id: c_int,
    out: *mut c_char,
    cap: usize,
) -> c_int {
    if out.is_null() || cap == 0 {
        return INVALID;
    }
    unsafe { *out = 0 };
    query(|db| {
        let source = db.context(unsafe { field(src) }?).ok()?;
        let target = db.context(unsafe { field(dst) }?).ok()?;
        let class = class_by_id(db, class_id)?;
        let created =
            db.0.compute_create_context(&source, &target, Some(class), &[]);
        db.0.validate_security_context(&created).ok()?;
        let label = db.0.serialize_security_context(&created);
        Some(unsafe { write_string(out, cap, &label) })
    })
}
