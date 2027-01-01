// SPDX-License-Identifier: AGPL-3.0-only
//! A single pinned Android 17 policy for this instance of the native kernel.
//! The Starnix adapter holds a process-wide, immutable database. Only the
//! successful load returns a token, and selinuxfs must publish it last.
//! This covers libselinux queries, not mediation of every kernel operation.

use super::{sepolicy, ClassTable, Txn};
use openavm_policy::ffi::*;
use sha2::{Digest, Sha256};
use std::ffi::{c_char, CStr, CString};
use std::path::Path;

// secilc -m -M true -G -c 33 with neverallow, the platform's own 202604
// mappings and the same restricted Cuttlefish 17174557 vendor inputs.
pub(crate) struct Profile {
    pub(crate) size: usize,
    pub(crate) sha256: &'static str,
    plat_cil: &'static str,
    // Store directory, split-policy prefix, SHA-256 of the digest file.
    pub(crate) mappings: [(&'static str, &'static str, &'static str); 3],
}

const DP11: Profile = Profile {
    size: 889_797,
    sha256: "16bf6d878ddb15a939f6de4e9d641c4fdf353b16441f9d783677f60803ebae6e",
    plat_cil: "dd966c565fc854e58bd8f70b47e06cb0cb2aedbf7457b07255dfa3719ca64d1e",
    mappings: [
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
    ],
};

const CP2A: Profile = Profile {
    size: 1_172_152,
    sha256: "8b1c3cc59a32be73751d82639244e36a01ae52693e10c9612ee3c631eab2ef55",
    plat_cil: "8be91bf28cbefad3fc4bf556f5baa6de3d027a8cd86247b9317411b056b1e6df",
    mappings: [
        (
            "system",
            "plat",
            "9024741580ae907533924cad7da5f0929534e3286a0387bef1e0d9a8061fc81d",
        ),
        (
            "system_ext",
            "system_ext",
            "b28fc2241c9e377d15cf982c05b6e0928593dce19fb85742dcabb3591ea8412e",
        ),
        (
            "product",
            "product",
            "3d01473f29991f5010d47e7f02dd239cb061885ef00873adbd9d48942e56ceb9",
        ),
    ],
};

pub(crate) fn profile(guest: &Path, build: &str) -> Result<&'static Profile, i32> {
    match build {
        "DP11.261030.003"
            if guest.ends_with("no_backup/appos-guest")
                || guest.ends_with("no_backup/appos-ota") =>
        {
            Ok(&DP11)
        }
        "CP2A.260605.016" if guest.ends_with("no_backup/appos-framework") => Ok(&CP2A),
        _ => Err(libc::EACCES),
    }
}

pub(super) struct Policy(());

fn field(s: &str) -> Result<CString, i32> {
    CString::new(s).map_err(|_| libc::EINVAL)
}

/// SELinux adds AT_SECURE on an exec domain transition unless the policy
/// explicitly grants process:noatsecure. The shim checks set-id separately.
/// Identity calls this once per exec, after resolving any explicit exec SID.
pub(crate) fn secure_exec(src: &str, dst: &str) -> bool {
    if src == dst {
        return false;
    }
    let (Ok(src), Ok(dst)) = (field(src), field(dst)) else {
        return true;
    };
    // SAFETY: both contexts are owned, NUL-terminated strings for this call.
    // Missing policy, an unknown context or a failed query must fail secure.
    unsafe {
        avm_policy_permits(
            src.as_ptr(),
            dst.as_ptr(),
            c"process".as_ptr(),
            c"noatsecure".as_ptr(),
        ) != 0
    }
}

fn check_classes(classes: &ClassTable) -> Result<(), i32> {
    for name in ["file", "process", "service_manager", "binder", "security"] {
        if classes.by_name(name).is_none() {
            return Err(libc::EINVAL);
        }
    }
    for class in classes.classes() {
        let name = field(&class.name)?;
        // SAFETY: pointers are to owned, NUL-terminated host strings.
        if unsafe { avm_policy_class(name.as_ptr()) } != i32::from(class.index) {
            return Err(libc::EINVAL);
        }
        for (perm, id) in &class.perms {
            let perm = field(perm)?;
            // SAFETY: both strings are alive for this synchronous call.
            if !(1..=32).contains(id)
                || unsafe { avm_policy_perm(name.as_ptr(), perm.as_ptr()) } != *id as i32
            {
                return Err(libc::EINVAL);
            }
        }
    }
    Ok(())
}

impl Policy {
    pub(super) fn load(
        bytes: &[u8],
        classes: &ClassTable,
        cil: &[u8],
        storage: &crate::storage::Storage,
    ) -> Result<Self, i32> {
        let selected = storage.openavm_policy()?;
        if bytes.len() != selected.size || format!("{:x}", Sha256::digest(cil)) != selected.plat_cil
        {
            return Err(libc::EACCES);
        }
        Self::check(bytes, classes, selected.sha256)
    }

    fn check(bytes: &[u8], classes: &ClassTable, pinned: &str) -> Result<Self, i32> {
        if !(24..(1 << 24)).contains(&bytes.len())
            || !bytes.starts_with(&super::SELINUX_MAGIC.to_le_bytes())
        {
            return Err(libc::EINVAL);
        }
        let hash = format!("{:x}", Sha256::digest(bytes));
        if hash != pinned {
            eprintln!(
                "appos-kernel: selinux: untrusted policy sha256={hash} bytes={}",
                bytes.len()
            );
            return Err(libc::EACCES);
        }
        // SAFETY: selinuxfs owns the bounded, digest-verified byte slice.
        // Starnix parses and validates the entire policy before returning.
        if unsafe { avm_policy_load(bytes.as_ptr().cast(), bytes.len()) } != 0
            || avm_policy_version() != 33
            || avm_policy_mls() != 1
        {
            return Err(libc::EINVAL);
        }
        check_classes(classes)?;
        // Check a real allow and a real deny. Errors are not denials.
        // SAFETY: these are static NUL-terminated strings.
        unsafe {
            let src = c"u:r:shell:s0".as_ptr();
            let dst = c"u:object_r:activity_service:s0".as_ptr();
            let class = c"service_manager".as_ptr();
            if avm_policy_permits(src, dst, class, c"find".as_ptr()) != 0
                || avm_policy_permits(src, dst, class, c"add".as_ptr()) != -libc::EACCES
            {
                return Err(libc::EACCES);
            }
        }
        Ok(Self(()))
    }

    pub(super) fn answer(&self, txn: Txn, data: &[u8], seq: u32) -> Result<Vec<u8>, i32> {
        let data = data.strip_suffix(&[0]).unwrap_or(data);
        if data.contains(&0) {
            return Err(libc::EINVAL);
        }
        match txn {
            Txn::Context => {
                let label = field(sepolicy::strip_value(data)?)?;
                // SAFETY: owned host string.
                if unsafe { avm_policy_valid(label.as_ptr()) } != 0 {
                    return Err(libc::EINVAL);
                }
                Ok(label.into_bytes_with_nul())
            }
            Txn::Access => {
                let req = sepolicy::parse_access(data)?;
                let src = field(&req.scon)?;
                let dst = field(&req.tcon)?;
                let (mut allow, mut yes, mut no) = (0u32, 0u32, 0u32);
                // SAFETY: owned host strings and distinct, aligned stack values.
                let rc = unsafe {
                    avm_policy_access(
                        src.as_ptr(),
                        dst.as_ptr(),
                        req.tclass.into(),
                        &mut allow,
                        &mut yes,
                        &mut no,
                    )
                };
                if rc != 0 {
                    return Err(libc::EINVAL);
                }
                // libselinux caches the full decision. The second field is
                // the decided mask, *not* the allowed permissions.
                Ok(format!("{allow:x} ffffffff {yes:x} {no:x} {seq} 0").into_bytes())
            }
            Txn::Create => {
                // The current adapter supports only unnamed transitions.
                if data
                    .split(u8::is_ascii_whitespace)
                    .filter(|s| !s.is_empty())
                    .count()
                    != 3
                {
                    return Err(libc::EOPNOTSUPP);
                }
                let req = sepolicy::parse_compute(data)?;
                let src = field(&req.scon)?;
                let dst = field(&req.tcon)?;
                let mut out = [0 as c_char; 4096];
                // SAFETY: host strings and disjoint writable output storage.
                let rc = unsafe {
                    avm_policy_create_id(
                        src.as_ptr(),
                        dst.as_ptr(),
                        req.tclass.into(),
                        out.as_mut_ptr(),
                        out.len(),
                    )
                };
                if rc != 0 {
                    return Err(libc::EINVAL);
                }
                // SAFETY: success guarantees a NUL within the output buffer.
                Ok(unsafe { CStr::from_ptr(out.as_ptr()) }
                    .to_bytes_with_nul()
                    .to_vec())
            }
            Txn::Relabel | Txn::Member | Txn::User => Err(libc::EOPNOTSUPP),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn each_verified_build_is_bound_to_its_guest_directory() -> Result<(), i32> {
        let dp = "DP11.261030.003";
        let cp = "CP2A.260605.016";
        for root in ["no_backup/appos-guest", "no_backup/appos-ota"] {
            let guest = Path::new("/private").join(root);
            let pin = profile(&guest, dp)?;
            assert_eq!(pin.size, 889_797);
            assert_eq!(pin.mappings[1].0, "system/system_ext");
            assert_eq!(pin.mappings[2].0, "system/product");
            assert!(matches!(profile(&guest, cp), Err(libc::EACCES)));
        }
        let guest = Path::new("/private/no_backup/appos-framework");
        let pin = profile(guest, cp)?;
        assert_eq!(pin.size, 1_172_152);
        assert_eq!(pin.mappings[1].0, "system_ext");
        assert_eq!(pin.mappings[2].0, "product");
        assert_ne!(pin.plat_cil, DP11.plat_cil);
        assert_ne!(pin.sha256, DP11.sha256);
        for (mapping, other) in pin.mappings.iter().zip(DP11.mappings) {
            assert_eq!(mapping.1, other.1);
            assert_ne!(mapping.2, other.2);
        }
        for build in [dp, "", "CP2A.260605.016.1"] {
            assert!(matches!(profile(guest, build), Err(libc::EACCES)));
        }
        for root in ["files/appos-framework", "no_backup/appos-framework-old"] {
            assert!(matches!(profile(Path::new(root), cp), Err(libc::EACCES)));
        }
        Ok(())
    }

    #[test]
    fn secure_exec_checks_transitions_and_fails_closed() {
        let init = "u:r:init:s0";
        assert!(!secure_exec(init, init));
        assert!(secure_exec(init, "u:r:no_such_type:s0"));
        assert!(secure_exec("u:r:init:s0\0junk", init));
    }

    // The FFI registry is process-wide. Exercise all successful operations
    // in one test and use only the fixed offline Android 17 platform fixture.
    #[test]
    #[ignore = "requires OPENAVM_POLICY_TEST_V33 and OPENAVM_POLICY_TEST_CIL"]
    fn pinned_platform_transactions() -> Result<(), Box<dyn std::error::Error>> {
        let bytes = std::fs::read(std::env::var("OPENAVM_POLICY_TEST_V33")?)?;
        let text = std::fs::read_to_string(std::env::var("OPENAVM_POLICY_TEST_CIL")?)?;
        let hash = "4f1095256f49c1f93023bb3fa8c290cb6f9f34825d9be370c1dac2b5dc22b34e";
        let classes = ClassTable::from_cil(&[&text]);
        let mut corrupt = bytes.clone();
        corrupt[20] ^= 1;
        assert!(matches!(
            Policy::check(&corrupt, &classes, hash),
            Err(libc::EACCES)
        ));
        assert_eq!(avm_policy_version(), -libc::EINVAL);
        let db =
            Policy::check(&bytes, &classes, hash).map_err(std::io::Error::from_raw_os_error)?;
        let keymint = "u:r:hal_keymint_system:s0";
        assert!(secure_exec("u:r:init:s0", keymint));
        assert!(!secure_exec(keymint, keymint));
        let ask = |txn, data: &[u8]| {
            db.answer(txn, data, 1)
                .map_err(std::io::Error::from_raw_os_error)
        };
        assert_eq!(ask(Txn::Context, b"u:r:init:s0")?, b"u:r:init:s0\0");
        assert!(ask(Txn::Context, b"u:r:no_such_type:s0").is_err());
        assert!(ask(Txn::Context, b"u:r:init:s0\0junk").is_err());
        let class = classes.by_name("service_manager").ok_or("missing class")?;
        let req = format!(
            "u:r:shell:s0 u:object_r:activity_service:s0 {}",
            class.index
        );
        let answer = String::from_utf8(ask(Txn::Access, req.as_bytes())?)?;
        let columns: Vec<_> = answer.split_whitespace().collect();
        assert_eq!(columns.len(), 6);
        assert_eq!(columns[1], "ffffffff");
        assert_eq!(&columns[4..], ["1", "0"]);
        let allow = u32::from_str_radix(columns[0], 16)?;
        for (name, allowed) in [("find", true), ("add", false)] {
            let (_, id) = class
                .perms
                .iter()
                .find(|(n, _)| n == name)
                .ok_or("missing perm")?;
            assert_eq!(allow & (1 << (id - 1)) != 0, allowed);
        }
        assert!(ask(Txn::Access, b"u:r:init:s0 u:r:init:s0 65535").is_err());
        let process = classes.by_name("process").ok_or("missing process")?;
        let req = format!(
            "u:r:init:s0 u:object_r:servicemanager_exec:s0 {}",
            process.index
        );
        assert_eq!(
            ask(Txn::Create, req.as_bytes())?,
            b"u:r:servicemanager:s0\0"
        );
        assert!(ask(Txn::Create, format!("{req} named").as_bytes()).is_err());
        for op in [Txn::Relabel, Txn::Member, Txn::User] {
            assert!(ask(op, req.as_bytes()).is_err());
        }
        assert!(Policy::check(&bytes, &classes, hash).is_err());
        Ok(())
    }
}
