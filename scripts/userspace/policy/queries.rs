// SPDX-License-Identifier: AGPL-3.0-only
use openavm_policy::Database;
use openavm_policy::ffi::*;
use std::ffi::{CStr, c_char};
use std::process::Command;
use std::ptr;

const REFERENCE: &str = "testdata/policies/aosp_sepolicy";
const ACTIVITY: &str = "u:object_r:activity_service:s0";
const SYSTEM: &str = "u:r:system_server:s0";
const SHELL: &str = "u:r:shell:s0";
const CLASS: &str = "service_manager";

type TestResult = Result<(), Box<dyn std::error::Error>>;

#[test]
fn interpreter_api_loads_once_and_rejects_unknowns() -> TestResult {
    let platform = std::env::var_os("OPENAVM_POLICY_TEST_V33");
    let bytes = std::fs::read(platform.clone().unwrap_or_else(|| REFERENCE.into()))?;
    let init = c"u:r:init:s0".as_ptr();
    let manager = c"u:r:servicemanager:s0".as_ptr();
    let file = c"u:object_r:servicemanager_exec:s0".as_ptr();
    let process = c"process".as_ptr();
    let service = c"service_manager".as_ptr();
    let find = c"find".as_ptr();
    let activity = c"u:object_r:activity_service:s0".as_ptr();
    let shell = c"u:r:shell:s0".as_ptr();
    let unknown = c"unknown".as_ptr();
    let mut out = [0 as c_char; 128];
    let buf = out.as_mut_ptr();
    let cap = out.len();
    let (mut allow, mut yes, mut no) = (1u32, 2u32, 3u32);
    // All strings are static C literals. The buffers are private to this
    // single test, which also owns the process-lifetime policy instance.
    unsafe {
        assert_eq!(avm_policy_version(), -22);
        assert_eq!(avm_policy_mls(), -22);
        assert_eq!(avm_policy_permits(shell, activity, service, find), -22);
        assert_eq!(avm_policy_load(ptr::null(), bytes.len()), -22);
        assert_eq!(avm_policy_load(bytes.as_ptr().cast(), bytes.len() - 1), -22);
        assert_eq!(avm_policy_load(bytes.as_ptr().cast(), bytes.len()), 0);
        assert_eq!(avm_policy_load(bytes.as_ptr().cast(), bytes.len()), -16);
        drop(bytes);
        assert_eq!(
            avm_policy_version(),
            if platform.is_some() { 33 } else { 30 }
        );
        assert_eq!(avm_policy_mls(), 1);
        assert_eq!(avm_policy_valid(ptr::null()), -22);
        assert_eq!(avm_policy_valid(unknown), -22);
        assert_eq!(avm_policy_valid(manager), 0);
        assert_eq!(avm_policy_class(unknown), -22);
        assert_eq!(avm_policy_perm(service, unknown), -22);
        assert_eq!(avm_policy_permits(shell, activity, service, unknown), -22);
        assert_eq!(
            avm_policy_permits(shell, activity, service, c"add".as_ptr()),
            -13
        );
        assert_eq!(avm_policy_permits(shell, activity, service, find), 0);

        let sid = avm_policy_class(service);
        let add_id = avm_policy_perm(service, c"add".as_ptr());
        let find_id = avm_policy_perm(service, find);
        assert!(sid > 0 && (1..=32).contains(&find_id) && (1..=32).contains(&add_id));
        assert_eq!(avm_policy_perm_name(service, find_id, buf, cap), 0);
        assert_eq!(CStr::from_ptr(buf), c"find");
        assert_eq!(avm_policy_perm_name(service, find_id, buf, 4), -34);
        assert_eq!(*buf, 0);
        assert_eq!(avm_policy_perm_name(service, 0, buf, cap), -22);
        let file_id = avm_policy_perm(c"file".as_ptr(), c"read".as_ptr());
        assert_eq!(avm_policy_perm_name(c"file".as_ptr(), file_id, buf, cap), 0);
        assert_eq!(CStr::from_ptr(buf), c"read");
        // The interpreter publishes this subset as class/<kind>/perms/*
        // for libselinux, including names inherited from common symbols.
        for kind in [
            c"process",
            c"file",
            c"dir",
            c"binder",
            c"service_manager",
            c"property_service",
            c"security",
        ] {
            assert!(avm_policy_class(kind.as_ptr()) > 0);
            let mut found = 0;
            for id in 1..=32 {
                match avm_policy_perm_name(kind.as_ptr(), id, buf, cap) {
                    0 => {
                        assert_eq!(avm_policy_perm(kind.as_ptr(), buf), id);
                        found += 1;
                    }
                    -22 => assert_eq!(*buf, 0),
                    code => panic!("unexpected permission result {kind:?}/{id}: {code}"),
                }
            }
            assert!(found > 0);
        }
        assert_eq!(
            avm_policy_access(shell, activity, sid, &mut allow, &mut yes, &mut no),
            0
        );
        assert_ne!(allow & (1u32 << (find_id - 1)), 0);
        assert_eq!(allow & (1u32 << (add_id - 1)), 0);
        for invalid in [-1, 0, 65536, i32::MAX] {
            assert_eq!(
                avm_policy_access(shell, activity, invalid, &mut allow, &mut yes, &mut no),
                -22
            );
            assert_eq!((allow, yes, no), (0, 0, 0));
        }
        assert_eq!(
            avm_policy_access(unknown, activity, sid, &mut allow, &mut yes, &mut no),
            -22
        );
        assert_eq!(
            avm_policy_access(shell, activity, sid, &mut allow, ptr::null_mut(), &mut no),
            -22
        );
        assert_eq!(avm_policy_create(init, file, process, buf, cap), 0);
        assert_eq!(CStr::from_ptr(buf), c"u:r:servicemanager:s0");
        assert_eq!(avm_policy_create(init, file, process, buf, 2), -34);
        assert_eq!(*buf, 0);
        assert_eq!(avm_policy_create(init, file, unknown, buf, cap), -22);
        assert_eq!(avm_policy_create(init, unknown, process, buf, cap), -22);
        assert_eq!(
            avm_policy_create(init, file, process, ptr::null_mut(), cap),
            -22
        );

        if platform.is_some() {
            let exe = c"u:object_r:casefolding_remover_exec:s0".as_ptr();
            let process_id = avm_policy_class(process);
            let manager_service = c"u:object_r:service_manager_service:s0".as_ptr();
            assert_eq!(avm_policy_create_id(init, exe, process_id, buf, cap), 0);
            assert_eq!(CStr::from_ptr(buf), c"u:r:casefolding_remover:s0");
            // Keep the post-APEX programs on the same secure-exec path as
            // linkerconfig. A malformed noatsecure query cannot stand in for DENY.
            let odsign = c"u:r:odsign:s0";
            let refresh = c"u:object_r:odrefresh_exec:s0";
            for (parent, label, domain) in [
                (
                    init,
                    c"u:object_r:linkerconfig_exec:s0",
                    c"u:r:linkerconfig:s0",
                ),
                (init, c"u:object_r:derive_sdk_exec:s0", c"u:r:derive_sdk:s0"),
                (
                    init,
                    c"u:object_r:derive_classpath_exec:s0",
                    c"u:r:derive_classpath:s0",
                ),
                (init, c"u:object_r:art_boot_exec:s0", c"u:r:art_boot:s0"),
                (init, c"u:object_r:apexd_exec:s0", c"u:r:apexd:s0"),
                (init, c"u:object_r:odsign_exec:s0", odsign),
                (init, c"u:object_r:zygote_exec:s0", c"u:r:zygote:s0"),
                (
                    init,
                    c"u:object_r:surfaceflinger_exec:s0",
                    c"u:r:surfaceflinger:s0",
                ),
                (odsign.as_ptr(), refresh, c"u:r:odrefresh:s0"),
            ] {
                let image = label.as_ptr();
                let target = domain.as_ptr();
                let kind = c"file".as_ptr();
                assert_eq!(avm_policy_create(parent, image, process, buf, cap), 0);
                assert_eq!(CStr::from_ptr(buf), domain);
                for (source, object, class, permission, expected) in [
                    (parent, parent, process, c"fork", 0),
                    (parent, image, kind, c"execute", 0),
                    (target, image, kind, c"entrypoint", 0),
                    (parent, target, process, c"transition", 0),
                    (parent, target, process, c"noatsecure", -13),
                ] {
                    assert_eq!(
                        avm_policy_permits(source, object, class, permission.as_ptr()),
                        expected,
                        "{domain:?}/{permission:?}"
                    );
                }
            }
            assert_eq!(
                avm_policy_permits(
                    init,
                    refresh.as_ptr(),
                    c"file".as_ptr(),
                    c"execute".as_ptr()
                ),
                -13
            );
            assert_eq!(
                avm_policy_permits(
                    manager,
                    manager,
                    c"binder".as_ptr(),
                    c"set_context_mgr".as_ptr()
                ),
                0
            );
            assert_eq!(
                avm_policy_permits(manager, manager_service, service, c"add".as_ptr()),
                0
            );
            assert_eq!(
                avm_policy_permits(manager, manager_service, service, find),
                0
            );
            // A platform compositor can discover graphics HALs. It cannot
            // publish them or stand in for the framework display service.
            let compositor = c"u:r:surfaceflinger:s0".as_ptr();
            let server = c"u:r:system_server:s0".as_ptr();
            let flinger = c"u:object_r:surfaceflinger_service:s0".as_ptr();
            let add = c"add".as_ptr();
            assert_eq!(avm_policy_permits(compositor, flinger, service, add), 0);
            assert_eq!(avm_policy_permits(server, flinger, service, find), 0);
            assert_eq!(avm_policy_permits(server, flinger, service, add), -13);
            for hal in [
                c"u:object_r:hal_graphics_composer_service:s0",
                c"u:object_r:hal_graphics_allocator_service:s0",
            ] {
                assert_eq!(
                    avm_policy_permits(compositor, hal.as_ptr(), service, find),
                    0
                );
                assert_eq!(
                    avm_policy_permits(compositor, hal.as_ptr(), service, add),
                    -13
                );
            }
            let display = c"u:object_r:display_service:s0".as_ptr();
            assert_eq!(avm_policy_permits(compositor, display, service, add), -13);
            for (sender, receiver) in [(compositor, server), (server, compositor)] {
                for (class, permission) in [
                    (c"binder", c"call"),
                    (c"binder", c"transfer"),
                    (c"fd", c"use"),
                ] {
                    assert_eq!(
                        avm_policy_permits(sender, receiver, class.as_ptr(), permission.as_ptr()),
                        0
                    );
                }
            }
        }
    }
    Ok(())
}

#[test]
fn validates_the_complete_aosp_reference() -> TestResult {
    let bytes = std::fs::read(REFERENCE)?;
    let db = Database::parse(&bytes)?;
    assert!(db.permits(SYSTEM, ACTIVITY, CLASS, "add")?);
    assert!(!db.permits(SHELL, ACTIVITY, CLASS, "add")?);
    assert!(db.permits(SHELL, ACTIVITY, CLASS, "find")?);
    Ok(())
}

#[test]
fn rejects_truncated_or_extended_input() -> TestResult {
    let mut bytes = std::fs::read(REFERENCE)?;
    for size in [0, 20, 1024, bytes.len() - 1] {
        assert!(Database::parse(&bytes[..size]).is_err());
    }
    bytes.push(0);
    assert!(Database::parse(&bytes).is_err());
    Ok(())
}

#[test]
fn malformed_and_unknown_inputs_never_grant_access() -> TestResult {
    let db = Database::parse(&std::fs::read(REFERENCE)?)?;
    for invalid in [
        "",
        "u:r:does_not_exist:s0",
        "u:r:system_server:s0\0x",
        "u:r:system_server",
    ] {
        assert!(db.permits(invalid, ACTIVITY, CLASS, "add").is_err());
        assert!(db.permits(SYSTEM, invalid, CLASS, "add").is_err());
    }
    assert!(
        db.permits(SYSTEM, ACTIVITY, CLASS, "no_such_permission")
            .is_err()
    );
    assert!(
        db.permits(SYSTEM, ACTIVITY, "no_such_class", "add")
            .is_err()
    );
    Ok(())
}

#[test]
fn cli_distinguishes_validation_allow_deny_and_errors() -> TestResult {
    for (args, code, reply) in [
        (vec![REFERENCE], 0, "VALID\n"),
        (
            vec![REFERENCE, SYSTEM, ACTIVITY, CLASS, "add"],
            0,
            "ALLOW\n",
        ),
        (vec![REFERENCE, SHELL, ACTIVITY, CLASS, "add"], 1, "DENY\n"),
        (vec![REFERENCE, "", ACTIVITY, CLASS, "add"], 2, "INVALID\n"),
        (vec![REFERENCE, SYSTEM], 2, "INVALID\n"),
        (vec!["missing.policy"], 2, "INVALID\n"),
    ] {
        let result = Command::new(env!("CARGO_BIN_EXE_openavm-policy-query"))
            .args(args)
            .output()?;
        assert_eq!(result.status.code(), Some(code));
        assert_eq!(result.stdout, reply.as_bytes());
    }
    Ok(())
}
