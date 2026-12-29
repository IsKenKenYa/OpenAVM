/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_KEYSTORE_LOG_H
#define OPENAVM_GUEST_KEYSTORE_LOG_H
#include <stddef.h>
#include <string.h>

/* A location in the original platform source is sufficient to identify
 * many ART errors. Don't forward message text, paths, tags or backtraces. */
static inline const char *zygote_log_site(const char *message, size_t n, unsigned *line) {
    static const char *const names[] = {
        "runtime.cc", "heap.cc", "java_vm_ext.cc", "class_linker.cc", "thread.cc",
        "thread_list.cc", "jni_internal.cc", "mem_map.cc", "image_space.cc",
        "dex_file_loader.cc", "thread_pool.cc", "oat_file_manager.cc", "fault_handler.cc",
        "jit_code_cache.cc", "jit.cc", "AndroidRuntime.cpp",
        "app_main.cpp", "zygote.cc", "gc_cause.cc", "mark_compact.cc", "monitor.cc",
        "linear_alloc.cc", "check_jni.cc", "dalvik_system_VMRuntime.cc",
    };
    if (!n || n > 4096 || message[n-1] || memchr(message, 0, n-1)) return NULL;
    for (size_t i = 0; i < sizeof names / sizeof names[0]; ++i) {
        const char *p = strstr(message, names[i]);
        if (!p || (p != message && p[-1] != ' ' && p[-1] != '/')) continue;
        p += strlen(names[i]);
        if (*p != ':') continue;
        ++p;
        unsigned value = 0;
        while (*p >= '0' && *p <= '9') {
            value = value * 10 + (unsigned)(*p++ - '0');
            if (value > 99999) return NULL;
        }
        if (!value || *p != ']') continue;
        *line = value;
        return names[i];
    }
    return NULL;
}

/* No logd is running. Recognise a few startup errors from the pinned
 * keystore2's liblog SYSTEM writes. Never emit Guest text or key material. */
static inline const char *keystore_startup_event(const char *message, size_t n) {
    if (!n || n > 4096 || message[n-1] || memchr(message, 0, n-1)) return NULL;
    /* Android's Rust panic hook includes keystore2_main.rs even for errors
     * in other modules. Classify these before generic startup events. */
    if (strstr(message, "panicked at ") || strstr(message, "called `Result::unwrap()`")) {
        if (strstr(message, "/database.rs:")) return "database_panic";
        if (strstr(message, "/globals.rs:")) return "globals_panic";
        if (strstr(message, "/permission.rs:")) return "permission_panic";
        if (strstr(message, "/legacy_importer.rs:")) return "legacy_panic";
        if (strstr(message, "/security_level.rs:")) return "level_panic";
        if (strstr(message, "/service.rs:")) return "service_panic";
        return "panic";
    }
    if (strstr(message, "Boot level cache not initialized")) return "boot_cache_missing";
    if (strstr(message, "set_up_boot_level_cache failed")) return "boot_cache_failed";
    if (strstr(message, "Starting boot level watcher.")) return "boot_watcher";
    if (strstr(message, "In early_boot_ended.")) return "early_boot_ended";
    if (strstr(message, "Boot stage key absent")) return "boot_stage_key_absent";
    if (strstr(message, "Failed to handle super encryption.")) return "super_encryption_failed";
    if (strstr(message, "Failed to construct mandatory security level TEE"))
        return "tee_unavailable";
    if (strstr(message, "/default Keymaster or KeyMint instance"))
        return "no_default_hal";
    if (strstr(message, "Failed to create service android.system.keystore2.IKeystoreService/default"))
        return "create_failed";
    if (strstr(message, "Failed to register service android.system.keystore2.IKeystoreService/default"))
        return "register_failed";
    if (strstr(message, "Failed to open database")) return "database_failed";
    if (strstr(message, "Successfully registered Keystore 2.0 service")) return "services_registered";
    if (strstr(message, "Trying to get KeyMint device") || strstr(message, "Trying to connect to Keymint"))
        return "connect_keymint";
    if (strstr(message, "Trying to initialize the legacy migrator")) return "legacy_migrator_failed";
    if (strstr(message, "system/security/keystore2/src/globals.rs:")) return "globals";
    if (strstr(message, "system/security/keystore2/src/shared_secret_negotiation.rs:")) return "shared_secret";
    if (strstr(message, "system/security/keystore2/src/keystore2_main.rs:")) return "startup";
    if (strstr(message, "Starting thread pool now")) return "threadpool_start";
    if (strstr(message, "Keystore2 is starting")) return "starting";
    return NULL;
}

static inline const char *signing_startup_event(const char *message, size_t n) {
    if (!n || n > 4096 || message[n-1] || memchr(message, 0, n-1)) return NULL;
    if (strstr(message, "Failed to initialize keystore key.")) return "key_init_failed";
    if (strstr(message, "Initialized Keystore key.")) return "key_initialized";
    if (strstr(message, "Failed to find keystore key...")) return "lookup_failed";
    if (strstr(message, "Existing keystore key not found or invalid")) return "new_key";
    if (strstr(message, "Failed to create new HMAC key: ")) return "hmac_failed";
    if (strstr(message, "Failed to create new key: ")) return "create_failed";
    if (strstr(message, "Could not create keystore key: ")) return "create_error";
    if (strstr(message, "Found invalid keystore key with security level: ")) return "invalid_level";
    if (strstr(message, "without MAX_BOOT_LEVEL tag")) return "missing_boot_level";
    if (strstr(message, "Failed to create keystore signing operation")) return "operation_failed";
    if (strstr(message, "Failed to call keystore finish operation")) return "finish_failed";
    if (strstr(message, "Failed to create X509 certificate")) return "cert_failed";
    if (strstr(message, "Falling back to full verification.")) return "full_verification";
    if (strstr(message, "odrefresh said artifacts are VALID")) return "refresh_valid";
    if (strstr(message, "odrefresh exited unexpectedly")) return "refresh_failed";
    if (strstr(message, "odrefresh failed cleaning up")) return "cleanup_failed";
    if (strstr(message, "Failed to verify integrity of current artifacts")) return "integrity_failed";
    return NULL;
}
#endif
