/* SPDX-License-Identifier: AGPL-3.0-only */
/* Private view of one immutable platform policy for the fixed boot tests.
 * Only the supported exec, Binder and libselinux access decisions are
 * enforced. There is no host selinuxfs access, reload or permissive mode. */
#include "guest-security.h"
#include "guest-exec.h"
#include "guest-peer.h"
#include "guest-policy.h"
#include "guest-keystore-log.h"
#include "guest-service-log.h"
#include "guest-server.h"
#include "guest-socket-label.h"
#include "guest-zygote.h"
#include "guest-zygote-java.h"
#include <sys/un.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/memfd.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

static struct {
    uint32_t version, sequence, enforcing, policyload, deny_unknown;
} status;
static const char *const classes[] = {
    "process", "file", "dir", "binder", "service_manager", "property_service", "security",
    "keystore2", "keystore2_key",
};

int avm_security_loaded(void) { return status.policyload == 1 && status.enforcing == 1; }

/* MAP_PRIVATE DSOs can be nameless in the interpreter. Tie frame offsets
 * to the private files actually opened, never to a guessed address range.
 * Ignore ambiguous basenames (e.g. independent ART and system libbase). */
static struct {
    const char *name;
    _Atomic int state;
    u64 dev, ino;
} runtime_images[] = {
    { .name = "libart.so" }, { .name = "libartbase.so" }, { .name = "libdexfile.so" },
    { .name = "libandroid_runtime.so" }, { .name = "libnativehelper.so" },
    { .name = "libc.so" }, { .name = "liblog.so" }, { .name = "libsigchain.so" },
    { .name = "libartpalette.so" }, { .name = "libart-compiler.so" }, { .name = "libhwui.so" },
    { .name = "libEGL.so" }, { .name = "libEGL_angle.so" }, { .name = "libGLESv2_angle.so" },
    { .name = "libGLESv1_CM_angle.so" }, { .name = "libunwindstack.so" },
    { .name = "libandroid_servers.so" }, { .name = "libselinux.so" },
    { .name = "libgui.so" }, { .name = "libbinder.so" }, { .name = "libvulkan.so" },
    { .name = "vulkan.pastel.so" },
    { .name = "libui.so" }, { .name = "libnativewindow.so" },
    { .name = "libdrm.so" }, { .name = "mapper.minigbm.so" },
    { .name = "libminigbm_gralloc.so" }, { .name = "libc++.so" },
    { .name = "android.hardware.graphics.composer3-V5-ndk.so" },
    { .name = "libbinder_ndk.so" }, { .name = "libhardware.so" }, { .name = "libhidlbase.so" },
    { .name = "libbase.so" }, { .name = "libutils.so" },
};

static void remember_runtime_image(int fd, const char *path) {
    if (strncmp(path, "/apex/", 6) && strncmp(path, "/system/lib64/", 14) &&
        strcmp(path, FLINGER_PASTEL) &&
        !(avm_is_composer() && !strncmp(path, "/vendor/lib64/", sizeof "/vendor/lib64/" - 1))) return;
    const char *base = strrchr(path, '/') + 1;
    for (size_t i = 0; i < sizeof runtime_images / sizeof runtime_images[0]; ++i) {
        if (strcmp(base, runtime_images[i].name)) continue;
        struct stat st;
        if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_uid != geteuid() ||
            st.st_size <= 0 || (st.st_mode & 0222)) return;
        int initial = 0;
        if (atomic_compare_exchange_strong(&runtime_images[i].state, &initial, 1)) {
            runtime_images[i].dev = st.st_dev;
            runtime_images[i].ino = st.st_ino;
            int pending = 1;
            atomic_compare_exchange_strong(&runtime_images[i].state, &pending, 2);
        } else if (initial == 1 || (initial == 2 &&
                   (runtime_images[i].dev != st.st_dev || runtime_images[i].ino != st.st_ino))) {
            atomic_store(&runtime_images[i].state, -1);
        }
        break;
    }
}

/* Called by the emulator loop before building a Guest signal frame, never
 * from the host's signal handler. No raw registers, paths or fault addresses. */
static void keystore_frame(CPU *c, int fd, unsigned frame, u64 pc) {
    static const char *const modules[] = {
        "keystore2", "linker64", "libc.so", "libc++.so", "libutils.so", "libbase.so",
        "liblog.so", "libbinder.so", "libbinder_ndk.so", "libhidlbase.so", "libselinux.so",
        "libcrypto.so", "libsqlite.so", "libkeystore2_crypto_rust.so", "libvintf.so",
        "app_process64", "libandroid_runtime.so", "libart.so", "libnativehelper.so",
        "libhwui.so", "libperfetto_c.so", "libsigchain.so", "libartbase.so",
        "surfaceflinger", "libgui.so", "libui.so", "libEGL.so", "libGLESv2.so",
        "libEGL_angle.so", "libGLESv1_CM_angle.so", "libGLESv2_angle.so",
        "libvulkan.so", "libhardware.so", "libgraphicsenv.so", "libnativewindow.so",
        "vulkan.pastel.so", "android.hardware.composer.hwc3-service.drm",
        "android.hardware.graphics.composer3-V5-ndk.so", "mapper.minigbm.so",
        "libminigbm_gralloc.so", "libdrm.so",
    };
    const char *id = "unknown";
    u64 offset = 0;
    AddrSpace *as = &c->m->as;
    as_lock();
    const Region *r = as_find_region(as, pc);
    if (r && (as_page_prot(as, pc) & (PTE_X | PTE_W)) == PTE_X) {
        const char *leaf = r->path ? strrchr(r->path, '/') : NULL;
        leaf = leaf ? leaf + 1 : r->path;
        for (size_t i = 0; i < sizeof modules / sizeof modules[0]; ++i) {
            if (!leaf || strcmp(leaf, modules[i])) continue;
            id = modules[i];
            offset = pc - r->start + r->file_off;
            break;
        }
        if (r->file && r->ino) {
            for (size_t i = 0; i < sizeof runtime_images / sizeof runtime_images[0]; ++i) {
                if (runtime_images[i].state != 2 || r->ino != runtime_images[i].ino ||
                    r->dev != runtime_images[i].dev) continue;
                id = runtime_images[i].name;
                offset = pc - r->start + r->file_off;
                break;
            }
        }
    }
    as_unlock();
    dprintf(fd, "OPENAVM_%s pid=%d frame=%u module=%s offset=%llx\n",
            avm_is_composer() ? "COMPOSER" : avm_is_surfaceflinger() ? "FLINGER" : avm_server_child() ? "SERVER" :
                !strcmp(avm_current_context(), ZYGOTE_DOMAIN) ? "ZYGOTE" : "KEYSTORE",
            getpid(), frame, id, (unsigned long long)offset);
}

// Classify only the Guest mapping. Never record addresses, mapping names,
// register contents or bytes from generated code in the signal trace.
static const char *guest_region_kind(AddrSpace *as, u64 pc) {
    if (pc < 4096) return "low";
    as_lock();
    const Region *r = as_find_region(as, pc);
    const char *kind = "unmapped";
    if (r) {
        u32 prot = as_page_prot(as, pc);
        if (!(prot & PTE_X)) kind = "nonexec";
        else if (prot & PTE_W) kind = "writable_exec";
        else if (r->special) kind = "special_exec";
        else if (r->file) kind = "file_exec";
        else kind = "anonymous_exec";
    }
    as_unlock();
    return kind;
}

// A handled ART fault can resume. Pair by emulated stack frame on this
// thread only, including when a different signal interrupted the handler.
static _Thread_local struct {
    u64 frame, pc;
    unsigned id;
} zygote_signals[5];

void avm_zygote_sigreturn(CPU *c, u64 frame, int restored) {
    for (int i = 4; i >= 0; --i) {
        if (!zygote_signals[i].id || frame != zygote_signals[i].frame) continue;
        unsigned id = zygote_signals[i].id;
        zygote_signals[i].id = 0;
        const char *ctx = avm_current_context();
        if (!ctx || strcmp(ctx, ZYGOTE_DOMAIN) || !avm_init_tree()) return;
        int fd = openavm_trace_fd();
        if (fd >= 0)
            dprintf(fd, "OPENAVM_ZYGOTE pid=%d delivery=%u sigreturn=%s\n", getpid(), id,
                    !restored ? "bad_frame" : c->pc == zygote_signals[i].pc ? "same_pc" : "redirected");
        return;
    }
}

void avm_zygote_exit(int status_code) {
    if (avm_is_composer()) {
        int log = openavm_trace_fd();
        if (log >= 0) dprintf(log, "OPENAVM_COMPOSER pid=%d exit_group=%d\n", getpid(), status_code);
        return;
    }
    if (avm_is_allocator()) {
        int log = openavm_trace_fd();
        if (log >= 0) dprintf(log, "OPENAVM_ALLOCATOR pid=%d exit_group=%d\n", getpid(), status_code);
        return;
    }
    if (avm_is_surfaceflinger()) {
        int log = openavm_trace_fd();
        if (log >= 0) dprintf(log, "OPENAVM_FLINGER pid=%d exit_group=%d\n", getpid(), status_code);
        return;
    }
    if (avm_server_child()) {
        avm_server_event("exit");
        int log = openavm_trace_fd();
        if (log >= 0) dprintf(log, "OPENAVM_SERVER pid=%d parent=%d exit_group=%d\n",
                              getpid(), getppid(), status_code);
        return;
    }
    const char *ctx = avm_current_context();
    if (!ctx || strcmp(ctx, ZYGOTE_DOMAIN) || !avm_init_tree()) return;
    int fd = openavm_trace_fd();
    if (fd >= 0)
        dprintf(fd, "OPENAVM_ZYGOTE pid=%d exit_group=%d thread=%s\n", getpid(),
                status_code, gettid() == getpid() ? "main" : "worker");
}

/* ART may consume the regular sample budget on handled faults. Reserve one
 * native crash sample for the JNI, display or Binder path, by inode. */
static int server_native_pc(CPU *c) {
    int match = 0;
    AddrSpace *as = &c->m->as;
    as_lock();
    const Region *r = as_find_region(as, c->pc);
    if (r && r->file && r->ino && (as_page_prot(as, c->pc) & (PTE_X | PTE_W)) == PTE_X) {
        for (size_t i = 0; i < sizeof runtime_images / sizeof *runtime_images; ++i) {
            const char *name = runtime_images[i].name;
            if (runtime_images[i].state == 2 && r->dev == runtime_images[i].dev &&
                r->ino == runtime_images[i].ino && (!strcmp(name, "libandroid_servers.so") ||
                !strcmp(name, "libgui.so") || !strcmp(name, "libbinder.so"))) {
                match = 1;
                break;
            }
        }
    }
    as_unlock();
    return match;
}

void avm_keystore_signal(CPU *c, int sig, int code, u64 addr, u64 frame, u64 handler) {
    if (sig != SIGABRT && sig != SIGSEGV && sig != SIGBUS && sig != SIGILL &&
        sig != SIGFPE && sig != SIGSYS && sig != SIGTRAP) return;
    const char *ctx = avm_current_context();
    if (!ctx || !avm_init_tree()) return;
    int server = avm_server_child();
    int zygote = !server && !strcmp(ctx, ZYGOTE_DOMAIN);
    int flinger = avm_is_surfaceflinger();
    int composer = avm_is_composer();
    if (avm_is_allocator()) {
        int log = openavm_trace_fd();
        if (log >= 0) dprintf(log, "OPENAVM_ALLOCATOR pid=%d signal=%d code=%d\n", getpid(), sig, code);
        return;
    }
    if (!server && !zygote && !flinger && !composer && strcmp(ctx, "u:r:keystore:s0")) return;
    static _Atomic unsigned seen[2], abort_seen[2], server_native_seen;
    unsigned slot;
    if (server && sig == SIGSEGV && code > 0 && !atomic_load(&server_native_seen) &&
        server_native_pc(c) && !atomic_exchange(&server_native_seen, 1)) {
        slot = 4;
    } else if ((zygote || server) && sig == SIGABRT) {
        // Reserve one full backtrace even after repeated handled ART faults.
        if (atomic_exchange(&abort_seen[server], 1)) return;
        slot = 4;
    } else {
        slot = atomic_load(&seen[server]);
        do {
            if (slot >= (zygote || server ? 4u : 1u)) return;
        } while (!atomic_compare_exchange_weak(&seen[server], &slot, slot + 1));
    }
    int fd = openavm_trace_fd();
    if (fd < 0) return;
    dprintf(fd, "OPENAVM_%s pid=%d signal=%d code=%d\n", composer ? "COMPOSER" : flinger ? "FLINGER" : server ? "SERVER" :
            zygote ? "ZYGOTE" : "KEYSTORE", getpid(), sig, code);
    if (composer && code > 0 && (sig == SIGSEGV || sig == SIGBUS))
        dprintf(fd, "OPENAVM_COMPOSER pid=%d thread=%s pc=%s fault=%s\n", getpid(),
                gettid() == getpid() ? "main" : "worker",
                guest_region_kind(&c->m->as, c->pc), guest_region_kind(&c->m->as, addr));
    if (zygote) {
        zygote_signals[slot].frame = frame;
        zygote_signals[slot].pc = c->pc;
        zygote_signals[slot].id = slot + 1;
        dprintf(fd, "OPENAVM_ZYGOTE pid=%d delivery=%u sig=%d thread=%s pc=%s fault=%s handler=%s\n",
                getpid(), slot + 1, sig, gettid() == getpid() ? "main" : "worker",
                guest_region_kind(&c->m->as, c->pc),
                code > 0 && (sig == SIGSEGV || sig == SIGBUS) ?
                    guest_region_kind(&c->m->as, addr) : "none",
                guest_region_kind(&c->m->as, handler));
    }
    keystore_frame(c, fd, 0, c->pc);
    keystore_frame(c, fd, 1, c->x[30]);
    if (slot && slot != 4) return;
    u64 fp = c->x[29], sp = *cpu_cur_sp(c);
    /* The Rust panic runtime alone can use the first twelve frames. */
    for (unsigned i = 2; i < 32 && fp >= sp && fp - sp < 1048576 && !(fp & 15); ++i) {
        u64 record[2];
        if (!guest_access_ok(fp, sizeof record) || copy_from_guest(c, record, fp, sizeof record)) break;
        keystore_frame(c, fd, i, record[1]);
        if (record[0] <= fp) break;
        fp = record[0];
    }
}

void avm_keystore_log(CPU *c, const GIovec *g) {
    const char *ctx = avm_current_context();
    if (!ctx || !avm_init_tree()) return;
    if (avm_server_child() || avm_is_surfaceflinger() || avm_is_composer() || !strcmp(ctx, ZYGOTE_DOMAIN)) {
        unsigned char head[12];
        if (g[0].iov_len != 11 || g[1].iov_len != 1 || g[2].iov_len > 64 ||
            !g[3].iov_len || g[3].iov_len > 4096 ||
            gvec_head(c, g, 2, head, sizeof head) != sizeof head ||
            (head[0] != 0 && head[0] != 3 && head[0] != 4) || head[11] < 3 || head[11] > 7) return;
        char logline[4096];
        size_t size = gvec_head(c, g + 3, 1, logline, sizeof logline);
        if (size != g[3].iov_len) return;
        char tag[64];
        size_t n = gvec_head(c, g + 2, 1, tag, sizeof tag);
        if (!n || n != g[2].iov_len) return;
        if (avm_is_composer()) {
            /* Do not record layer names, buffer contents or arbitrary log data. */
            static const char empty[] = "No pipelines available. Creating null-display for headless mode";
            static _Atomic unsigned events;
            if (!avm_java_text(logline, &size, sizeof logline)) return;
            int headless = size == sizeof empty - 1 && !memcmp(logline, empty, size);
            if (!headless && (head[11] < 5 || atomic_fetch_add(&events, 1u) >= 12)) return;
            int log = openavm_trace_fd();
            if (log >= 0) dprintf(log, "OPENAVM_COMPOSER pid=%d priority=%u event=%s\n",
                                  getpid(), head[11], headless ? "headless" : "other");
            return;
        }
        if (avm_is_surfaceflinger()) {
            // Limit output to the fixed component name, severity and a
            // recognized failure category. No layer names, buffers or log text.
            static _Atomic unsigned events, fatal;
            if (head[11] < 5 || !avm_java_text(logline, &size, sizeof logline)) return;
            if (head[11] == 7 ? atomic_exchange(&fatal, 1u) :
                atomic_fetch_add(&events, 1u) >= 24) return;
            const char *event = avm_flinger_error(logline, size);
            int log = openavm_trace_fd();
            if (log >= 0) dprintf(log, "OPENAVM_FLINGER pid=%d priority=%u event=%s\n",
                                  getpid(), head[11], event);
            return;
        }
        if (avm_server_child()) {
            static _Atomic unsigned errors, events;
            static const char *const tags[] = { "SystemServer", "AndroidRuntime", "libc", "zygote64", "Zygote", "system_server" };
            const char *tag_id = "other";
            for (size_t i = 0; i < sizeof tags / sizeof tags[0]; ++i)
                if (n == strlen(tags[i]) + 1 && !memcmp(tag, tags[i], n)) tag_id = tags[i];
            int log = openavm_trace_fd();
            const char *stage = avm_server_display_stage(tag, n, logline, size);
            static _Atomic unsigned display_stages;
            if (log >= 0 && stage && atomic_fetch_add(&display_stages, 1u) < 12)
                dprintf(log, "OPENAVM_SERVER pid=%d parent=%d stage=%s\n", getpid(), getppid(), stage);
            if (log >= 0 && head[11] >= 5) {
                static _Atomic unsigned causes;
                const char *reason = avm_zygote_java(tag, n, logline, size, NULL);
                unsigned line = avm_server_run_line(logline, size);
                unsigned bootstrap = avm_server_frame_line(logline, size, 1);
                unsigned manager = avm_framework_line(logline, size,
                    "at com.android.server.SystemServiceManager.startService(SystemServiceManager.java:");
                unsigned ctor = avm_framework_line(logline, size,
                    "at com.android.server.am.ActivityManagerService.<init>(ActivityManagerService.java:");
                unsigned start = avm_framework_line(logline, size,
                    "at com.android.server.am.ActivityManagerService.start(ActivityManagerService.java:");
                uint32_t key;
                unsigned inner = avm_server_inner_site(logline, size, &key);
                if ((line || bootstrap || reason || manager || ctor || start || inner) &&
                    atomic_fetch_add(&causes, 1u) < 24)
                    dprintf(log, "OPENAVM_SERVER pid=%d parent=%d cause=%s run_line=%u bootstrap_line=%u "
                                 "manager=%u ams_ctor=%u ams_start=%u class_id=%08x site=%u\n",
                            getpid(), getppid(), reason ? reason : "unknown", line, bootstrap,
                            manager, ctor, start, key, inner);
            }
            if (head[11] < 6 && !strcmp(tag_id, "other")) return;
            if (log >= 0 && atomic_fetch_add(head[11] >= 6 ? &errors : &events, 1u) < 16)
                dprintf(log, "OPENAVM_SERVER pid=%d parent=%d tag=%s priority=%u\n",
                        getpid(), getppid(), tag_id, head[11]);
            return;
        }
        uint32_t hash = 0;
        const char *stage = avm_zygote_java(tag, n, logline, size, &hash);
        int trace = openavm_trace_fd();
        if (stage && trace >= 0) {
            static _Atomic unsigned notices, failures, warnings;
            int warning = !strcmp(stage, "preload_missing") || !strcmp(stage, "preload_link");
            _Atomic unsigned *counter = warning ? &warnings : head[11] >= 6 ? &failures : &notices;
            if (atomic_fetch_add(counter, 1u) < (warning ? 3u : 12u))
                dprintf(trace, "OPENAVM_ZYGOTE pid=%d java=%s class_id=%08x\n", getpid(), stage, hash);
        }
        if (head[11] < 6) return;
        unsigned line = 0;
        const char *module = zygote_log_site(logline, size, &line);
        static unsigned sites;
        if (module && trace >= 0 && __atomic_fetch_add(&sites, 1u, __ATOMIC_RELAXED) < 8)
            dprintf(trace, "OPENAVM_ZYGOTE pid=%d severity=%u source=%s line=%u\n",
                    getpid(), (unsigned)head[11], module, line);
        return;
    }
    int signing = !strcmp(ctx, "u:r:odsign:s0");
    if (!signing && strcmp(ctx, "u:r:keystore:s0")) return;
    const char *tag = signing ? "odsign" : "keystore2";
    size_t size = strlen(tag) + 1;
    if (g[0].iov_len != 11 || g[1].iov_len != 1 || g[2].iov_len != size ||
        !g[3].iov_len || g[3].iov_len > 4096) return;
    unsigned char header[12 + sizeof("keystore2")];
    if (gvec_head(c, g, 3, header, sizeof header) != 12 + size ||
        (header[0] != 3 && header[0] != 0) || header[11] < 4 || header[11] > 7 ||
        memcmp(header + 12, tag, size)) return;
    char message[4096];
    size_t n = gvec_head(c, g + 3, 1, message, sizeof message);
    if (n != g[3].iov_len) return;
    const char *event = signing ? signing_startup_event(message, n) : keystore_startup_event(message, n);
    int fd = openavm_trace_fd();
    if (event && fd >= 0)
        dprintf(fd, "OPENAVM_%s pid=%d event=%s\n", signing ? "ODSIGN" : "KEYSTORE", getpid(), event);
}

static int directory(int parent, const char *name) {
    if (mkdirat(parent, name, 0700) && errno != EEXIST) return -1;
    return openat(parent, name, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
}

/* Expose the real 1-based class and permission numbers, including common
 * permissions. Android's libselinux enumerates each perms/ directory. */
static int number(int dir, const char *name, int value) {
    char text[24];
    int n = snprintf(text, sizeof text, "%d", value);
    if (n < 1 || (size_t)n >= sizeof text || value <= 0 || !name[0] ||
        strspn(name, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ_0123456789") != strlen(name))
        return -1;
    int fd = openat(dir, name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0400);
    if (fd >= 0) {
        int ok = write(fd, text, n) == n;
        return !close(fd) && ok ? 0 : -1;
    }
    if (errno != EEXIST) return -1;
    fd = openat(dir, name, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return -1;
    struct stat st;
    char buf[sizeof text];
    int ok = !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_nlink == 1 &&
             st.st_uid == getuid() && read(fd, buf, sizeof buf) == n && !memcmp(text, buf, n);
    return !close(fd) && ok ? 0 : -1;
}

static int publish(int base) {
    for (size_t i = 0; i < sizeof classes / sizeof *classes; ++i) {
        const char *kind = classes[i];
        int dir = directory(base, kind);
        if (dir < 0) return -1;
        int perms = directory(dir, "perms");
        int ok = perms >= 0 && !number(dir, "index", avm_policy_class(kind));
        close(dir);
        if (perms < 0) return -1;
        int count = 0;
        for (int id = 1; ok && id <= 32; ++id) {
            char name[128];
            int ret = avm_policy_perm_name(kind, id, name, sizeof name);
            if (ret == -EINVAL) continue;
            if (ret || avm_policy_perm(kind, name) != id || number(perms, name, id)) ok = 0;
            else count++;
        }
        close(perms);
        if (!ok || !count) return -1;
    }
    return 0;
}

static int load_platform(int root, int allocator, int composer) {
    /* Kotlin copied the digest-verified bytes immediately before launch.
     * Consume and unlink before running ANY instruction of the Guest. */
    const char *name = "openavm-platform.policy";
    int fd = openat(root, name, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return -1;
    struct stat st;
    const size_t size = composer ? 727539 : allocator ? 725548 : 721079;
    int ok = !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_uid == getuid() &&
             st.st_size == (off_t)size && st.st_nlink == 1 && !unlinkat(root, name, 0);
    void *bytes = ok ? mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0) : MAP_FAILED;
    close(fd);
    if (bytes == MAP_FAILED) return -1;
    int result = avm_policy_load(bytes, size);
    munmap(bytes, size);
    if (result || avm_policy_version() != 33 || avm_policy_mls() != 1) return -1;
    if (allocator) {
        const char *domain = "u:r:hal_graphics_allocator_default:s0";
        const char *service = "u:object_r:hal_graphics_allocator_service:s0";
        if (avm_policy_permits("u:r:init:s0", domain, "process", "transition") ||
            avm_policy_permits(domain, service, "service_manager", "add") ||
            avm_policy_permits("u:r:surfaceflinger:s0", service, "service_manager", "find") ||
            avm_policy_permits("u:r:shell:s0", service, "service_manager", "add") != -EACCES) return -1;
    }
    if (composer) {
        const char *domain = "u:r:hal_graphics_composer_default:s0";
        const char *service = "u:object_r:hal_graphics_composer_service:s0";
        const char *flinger = "u:r:surfaceflinger:s0";
        if (avm_policy_permits("u:r:init:s0", domain, "process", "transition") ||
            avm_policy_permits(domain, service, "service_manager", "add") ||
            avm_policy_permits(flinger, service, "service_manager", "find") ||
            avm_policy_permits(flinger, domain, "binder", "call") ||
            avm_policy_permits(domain, flinger, "binder", "call") ||
            avm_policy_permits("u:r:shell:s0", service, "service_manager", "add") != -EACCES) return -1;
    }
    /* Refuse a broken or all-allow engine even when policy parsing succeeds. */
    const char *service = "u:object_r:service_manager_service:s0";
    return avm_policy_permits("u:r:servicemanager:s0", service, "service_manager", "add") ||
           avm_policy_permits("u:r:shell:s0", "u:object_r:activity_service:s0", "service_manager", "add") != -EACCES ||
           avm_policy_valid("invalid") != -EINVAL ? -1 : 0;
}

int avm_security_start(const char *rootfs, int manager) {
    int dir = open(rootfs, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_DIRECTORY);
    if (dir < 0) return -1;
    const char *graphics = getenv("OPENAVM_ALLOCATOR_POLICY");
    int allocator = graphics != NULL;
    int composer = graphics && !strcmp(graphics, "composer");
    if ((allocator && (manager || (!composer && strcmp(graphics, "1")) || unsetenv("OPENAVM_ALLOCATOR_POLICY"))) ||
        load_platform(dir, allocator, composer)) {
        close(dir);
        fputs("Guest platform policy load failed\n", stderr);
        return -1;
    }
    const char *const nodes[] = {"sys", "fs", "selinux", "class"};
    for (unsigned i = 0; i < sizeof nodes / sizeof *nodes; ++i) {
        int child = directory(dir, nodes[i]);
        close(dir);
        if (child < 0) return -1;
        dir = child;
    }
    int ret = publish(dir);
    close(dir);
    if (ret || (manager ? avm_manager_identity(rootfs) : avm_init_identity(rootfs, 1)) ||
        (!manager && avm_peer_start())) {
        fputs("Guest policy identity or class publication failed\n", stderr);
        return -1;
    }
    /* A single immutable generation. Unsupported controls stay closed. */
    status.version = 1;
    status.sequence = 2;
    status.enforcing = 1;
    status.deny_unknown = 1;
    status.policyload = 1;
    fprintf(stderr, "OPENAVM_POLICY pid=%d version=33 generation=1\n", getpid());
    return 0;
}

static int snapshot(const void *data, size_t size, size_t extent) {
    int fd = (int)syscall(SYS_memfd_create, "openavm-selinux", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (fd < 0) return -errno;
    if (ftruncate(fd, (off_t)extent) || pwrite(fd, data, size, 0) != (ssize_t)size ||
        fcntl(fd, F_ADD_SEALS, F_SEAL_SEAL | F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_WRITE)) {
        close(fd);
        return -EIO;
    }
    return fd;
}

enum query_type { ACCESS, CREATE, CONTEXT, SOCKET_CREATE, FS_CREATE, CG_SUBTREE, CG_PROCS };
/* libselinux issues one write/read exchange at a time per thread. A real
 * read-only pipe prevents any other write path from creating a response. */
static _Thread_local struct {
    enum query_type kind;
    int fd, writer;
    struct stat input, output;
} query = {.fd = -1, .writer = -1};

static int matches(int fd, const struct stat *id) {
    struct stat st;
    return fd >= 0 && !fstat(fd, &st) && st.st_dev == id->st_dev && st.st_ino == id->st_ino;
}

/* Guest init labels two real pathname sockets, bound by unix_path_in under
 * the private root. Keep the socket identity across fork/exec, independently
 * of the temporary proc attributes. Never touch a host proc attribute. */
static _Thread_local int create_socket, create_path;
static struct labelled_socket {
    struct stat id;
    _Atomic int endpoint;
} labelled[2];
static _Atomic unsigned nlabelled;

static struct labelled_socket *socket_label(int fd) {
    for (unsigned i = 0; i < nlabelled; ++i)
        if (matches(fd, &labelled[i].id)) return &labelled[i];
    return NULL;
}

static int set_label(int fs, const char *input, size_t len) {
    const char *init = "u:r:init:s0";
    if (!avm_zygote_socket_init() ||
        avm_policy_permits(init, init, "process", fs ? "setfscreate" : "setsockcreate"))
        return -EACCES;
    int on = avm_socket_label_value(fs, input, len);
    if (on < 0) return on;
    if (fs) create_path = on;
    else create_socket = on;
    return (int)len;
}

int avm_socket_create(CPU *c, int domain, int type, int protocol, int *out) {
    if (!create_socket) return 0;
    *out = -EACCES;
    if (!avm_zygote_socket_init() || domain != AF_UNIX || protocol ||
        (type & ~(SOCK_CLOEXEC | SOCK_NONBLOCK)) != SOCK_STREAM ||
        nlabelled >= sizeof labelled / sizeof labelled[0] ||
        avm_policy_permits("u:r:init:s0", ZYGOTE_DOMAIN, "unix_stream_socket", "create")) return 1;
    int fd = socket(domain, type, protocol);
    if (fd < 0) { *out = -errno; return 1; }
    if (!fd_within_limit(c, fd)) { *out = -EMFILE; return 1; }
    if (fstat(fd, &labelled[nlabelled].id)) {
        *out = -errno;
        close(fd);
        return 1;
    }
    ++nlabelled;
    *out = fd;
    return 1;
}

int avm_socket_bind_check(int fd, const struct sockaddr_storage *ss, socklen_t len) {
    struct labelled_socket *slot = socket_label(fd);
    if (!slot) return create_path ? -EACCES : 0;
    const char *init = "u:r:init:s0", *dir = "u:object_r:socket_device:s0";
    const size_t off = offsetof(struct sockaddr_un, sun_path);
    if (!avm_zygote_socket_init() || slot->endpoint || ss->ss_family != AF_UNIX ||
        len <= off || len > sizeof(struct sockaddr_un)) return -EACCES;
    int i = avm_zygote_endpoint(((const struct sockaddr_un *)ss)->sun_path, len - off);
    if (i < 0 || avm_policy_permits(init, ZYGOTE_DOMAIN, "unix_stream_socket", "bind") ||
        avm_policy_permits(init, dir, "dir", "search") || avm_policy_permits(init, dir, "dir", "add_name") ||
        avm_policy_permits(init, ZYGOTE_SOCKET, "sock_file", "create")) return -EACCES;
    for (unsigned j = 0; j < nlabelled; ++j)
        if (labelled[j].endpoint == i + 1) return -EADDRINUSE;
    return i + 1;
}

void avm_socket_bound(int fd, int endpoint) {
    struct labelled_socket *slot = socket_label(fd);
    if (!slot) return;
    slot->endpoint = endpoint;
    int trace = openavm_trace_fd();
    if (trace >= 0) dprintf(trace, "OPENAVM_ZYGOTE pid=%d bound=%s\n", getpid(),
                             endpoint == 1 ? "zygote" : "usap_pool_primary");
}

int avm_socket_listen_check(int fd) {
    struct labelled_socket *slot = socket_label(fd);
    if (!slot) return 0;
    const char *ctx = avm_current_context();
    if (!slot->endpoint || !ctx || strcmp(ctx, ZYGOTE_DOMAIN)) return -EACCES;
    return avm_policy_permits(ctx, ctx, "unix_stream_socket", "listen");
}

#include "guest-zygote-view.inc"

int avm_zygote_trace_context(void) {
    return avm_server_child() || zfd_context();
}

/* Zygote's BufferedReader can read ahead. A position or EOF only describes
 * the input stream, never the number of classes initialized by ART. */
static _Thread_local struct {
    struct stat inode;
    int fd;
    unsigned part;
    off_t bytes;
    int complete;
} preload_stream = { .fd = -1 };

int avm_server_fork_ready(CPU *c) {
    return preload_stream.complete && zfd_ready(c);
}

void avm_zygote_read(int fd, s64 count, u64 request) {
    if (preload_stream.fd != fd || fd < 0 || count < 0 || !request ||
        getpid() != gettid() || !zfd_context() || !matches(fd, &preload_stream.inode)) return;
    off_t at = lseek(fd, 0, SEEK_CUR);
    off_t size = preload_stream.inode.st_size;
    if (at < 0 || at > size || size <= 0 || size > 4 * 1024 * 1024) return;
    if (at - count != preload_stream.bytes) { preload_stream.fd = -1; return; }
    preload_stream.bytes = at;
    unsigned part = (unsigned)(at * 16 / size);
    int eof = !count && at == size;
    if (!eof && part <= preload_stream.part) return;
    preload_stream.part = part;
    if (eof) {
        preload_stream.fd = -1;
        preload_stream.complete = size == 859812; /* pinned DP11.261030.003 */
    }
    int trace = openavm_trace_fd();
    if (trace >= 0)
        dprintf(trace, "OPENAVM_ZYGOTE pid=%d class_offset=%lld bytes=%lld eof=%d\n",
                getpid(), (long long)at, (long long)size, eof);
}

void avm_security_close(int fd) {
    if (fd == preload_stream.fd) preload_stream.fd = -1;
    zfd_forget(fd);
    if (fd < 0 || query.fd != fd) return;
    if (matches(query.writer, &query.output)) close(query.writer);
    query.fd = query.writer = -1;
}

int avm_security_query_fd(int fd) {
    if (fd < 0 || fd != query.fd) return 0;
    if (matches(fd, &query.input)) return 1;
    avm_security_close(fd);
    return 0;
}

static int transaction(enum query_type kind) {
    if (avm_security_query_fd(query.fd)) return -EBUSY;
    int pair[2];
    if (pipe2(pair, O_CLOEXEC | O_NONBLOCK)) return -errno;
    if (fstat(pair[0], &query.input) || fstat(pair[1], &query.output)) {
        close(pair[0]); close(pair[1]);
        return -EIO;
    }
    query.fd = pair[0];
    query.writer = pair[1];
    query.kind = kind;
    return pair[0];
}

#include "guest-cgroup.inc"

int avm_zygote_proc(const char *path) {
    if (strcmp(path, "/proc/self/stat") && strcmp(path, "/proc/self/maps") &&
        !avm_zygote_leader_stat(path, getpid())) return 0;
    const char *ctx = avm_current_context();
    return avm_security_loaded() && avm_init_tree() && ctx && !strcmp(ctx, ZYGOTE_DOMAIN);
}

/* An open proves neither successful DEX verification nor Java execution.
 * Keep only the first successful, regular-file open of each fixed input. */
void avm_zygote_file(int fd, const char *path) {
    const char *ctx = avm_current_context();
    if (fd < 0 || !path || !ctx || !avm_init_tree()) return;
    if (avm_is_composer()) {
        remember_runtime_image(fd, path);
        static const char *const deps[] = {
            "/vendor/lib64/android.hardware.graphics.composer3-V5-ndk.so",
            "/vendor/lib64/libui.so",
            "/vendor/lib64/android.hardware.graphics.allocator-V2-ndk.so",
            "/vendor/lib64/libdrm.so",
            "/vendor/lib64/drm_hwcomposer_atom_reporter.so",
            "/vendor/lib64/hw/mapper.minigbm.so",
            "/vendor/lib64/libminigbm_gralloc.so",
        };
        static _Atomic unsigned seen;
        for (unsigned i = 0; i < sizeof deps / sizeof deps[0]; ++i) {
            if (strcmp(path, deps[i])) continue;
            int log = openavm_trace_fd();
            if (log >= 0 && !(atomic_fetch_or(&seen, 1u << i) & (1u << i)))
                dprintf(log, "OPENAVM_COMPOSER pid=%d opened=%s\n", getpid(), strrchr(deps[i], '/') + 1);
            break;
        }
        return;
    }
    if (avm_is_allocator()) {
        static const char *const deps[] = {
            "libdrm.so", "libminigbm_gralloc.so", "libminigbm_gralloc4_utils.so",
            "android.hardware.graphics.allocator-V3-ndk.so"
        };
        static _Atomic unsigned seen;
        if (strncmp(path, "/vendor/lib64/", sizeof "/vendor/lib64/" - 1)) return;
        for (unsigned i = 0; i < sizeof deps / sizeof deps[0]; ++i) {
            if (strcmp(path + sizeof "/vendor/lib64/" - 1, deps[i])) continue;
            unsigned bit = 1u << i;
            int log = openavm_trace_fd();
            if (log >= 0 && !(atomic_fetch_or(&seen, bit) & bit))
                dprintf(log, "OPENAVM_ALLOCATOR pid=%d opened=%s\n", getpid(), deps[i]);
            break;
        }
        return;
    }
    if (avm_is_surfaceflinger()) {
        remember_runtime_image(fd, path);
        /* A successful open is useful linker evidence, not proof that the
         * mapper linked, instantiated its driver or imported a buffer. */
        if (avm_has_mapper() && !strncmp(path, "/vendor/lib64/", sizeof "/vendor/lib64/" - 1)) {
            static const char *const mapper_deps[] = {
                "/vendor/lib64/hw/mapper.minigbm.so",
                "/vendor/lib64/android.hardware.graphics.allocator-V2-ndk.so",
                "/vendor/lib64/libminigbm_gralloc.so",
                "/vendor/lib64/libdrm.so"
            };
            static _Atomic unsigned mapper_seen;
            for (unsigned i = 0; i < sizeof mapper_deps / sizeof mapper_deps[0]; ++i) {
                if (strcmp(path, mapper_deps[i])) continue;
                struct stat st;
                if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_uid != geteuid() ||
                    st.st_size < 1 || (st.st_mode & 07777) != 0400 || st.st_nlink != 1) return;
                int log = openavm_trace_fd();
                if (log >= 0 && !(atomic_fetch_or(&mapper_seen, 1u << i) & (1u << i)))
                    dprintf(log, "OPENAVM_FLINGER pid=%d opened=%s\n", getpid(), strrchr(mapper_deps[i], '/') + 1);
                return;
            }
        }
        static _Atomic unsigned seen;
        int index = flinger_driver_index(path);
        if (!strcmp(path, "/system/lib64/libvulkan.so")) index = FLINGER_DRIVER_COUNT;
        if (index < 0) return;
        struct stat st;
        if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_uid != geteuid() ||
            st.st_size <= 0 || st.st_mode & 0222) return;
        unsigned bit = 1u << index;
        if (atomic_fetch_or(&seen, bit) & bit) return;
        int log = openavm_trace_fd();
        const char *name = (unsigned)index == FLINGER_DRIVER_COUNT ? "libvulkan.so" :
                           strrchr(flinger_drivers[index], '/') + 1;
        if (log >= 0) dprintf(log, "OPENAVM_FLINGER pid=%d opened=%s\n", getpid(), name);
        return;
    }
    if (avm_server_child()) {
        static _Atomic int opened;
        struct stat st;
        if ((!strcmp(path, "/system/lib64/libgui.so") || !strcmp(path, "/system/lib64/libbinder.so")) &&
            avm_is_system_server()) remember_runtime_image(fd, path);
        if (!strcmp(path, "/system/lib64/libandroid_servers.so") && avm_is_system_server() &&
            !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_size > 0 &&
            st.st_uid == geteuid() && !(st.st_mode & 0222) && !atomic_exchange(&opened, 1)) {
            remember_runtime_image(fd, path);
            avm_server_event("library");
        }
        return;
    }
    if (strcmp(ctx, ZYGOTE_DOMAIN)) return;
    remember_runtime_image(fd, path);
    static const char *const files[] = {
        "/apex/com.android.art/lib64/libart.so",
        "/apex/com.android.art/javalib/core-oj.jar",
        "/apex/com.android.art/javalib/core-libart.jar",
        "/system/framework/framework.jar", "/system/framework/services.jar",
        "/system/lib64/libEGL_angle.so", "/system/lib64/libGLESv1_CM_angle.so",
        "/system/lib64/libGLESv2_angle.so", "/system/lib64/libvulkan.so",
        "/system/etc/preloaded-classes", "/system/etc/boot-image.prof",
        "/system/framework/framework-res.apk", "/system/lib64/libcompiler_rt.so",
        "/system/etc/selinux/plat_seapp_contexts", "/etc/cgroups.json", "/etc/task_profiles.json",
        "/system/etc/fonts.xml", "/system/etc/font_fallback.xml",
    };
    static unsigned marked;
    for (unsigned i = 0; i < sizeof files / sizeof files[0]; ++i) {
        if (strcmp(path, files[i])) continue;
        struct stat st;
        if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_size <= 0 || st.st_uid != geteuid()) return;
        if (!strcmp(path, "/system/etc/preloaded-classes") && getpid() == gettid()) {
            preload_stream.inode = st;
            preload_stream.fd = fd;
            preload_stream.part = 0;
            preload_stream.bytes = 0;
            preload_stream.complete = 0;
        }
        int trace = openavm_trace_fd();
        if (trace >= 0 && !(__atomic_fetch_or(&marked, 1u << i, __ATOMIC_RELAXED) & (1u << i)))
            dprintf(trace, "OPENAVM_ZYGOTE pid=%d opened=%s\n", getpid(), strrchr(files[i], '/') + 1);
        break;
    }
}

#ifdef OPENAVM_GUEST_LOOP
/* Capture once while the child is single-threaded. The host proc file is
 * closed before resuming Guest code. Only a scaled, bounded view survives. */
static unsigned char server_memory[512];
static int server_memory_len;

void avm_server_memory_init(void) {
    extern int avm_server_memory_sample(unsigned char *, size_t);
    server_memory_len = avm_server_memory_sample(server_memory, sizeof server_memory);
}

static int server_memory_open(CPU *c, int flags) {
    if (!avm_is_system_server() ||
        (flags & ~(O_CLOEXEC | G_O_LARGEFILE | G_O_NOFOLLOW)) != O_RDONLY)
        return -EACCES;
    const char *label = "u:object_r:proc_meminfo:s0";
    const char *ctx = avm_current_context();
    if (!ctx || avm_policy_permits(ctx, label, "file", "open") ||
        avm_policy_permits(ctx, label, "file", "read")) return -EACCES;
    if (server_memory_len <= 0 || (size_t)server_memory_len > sizeof server_memory) return -EIO;
    int fd = snapshot(server_memory, server_memory_len, server_memory_len);
    if (fd >= fd_nofile_cap(c->m)) {
        close(fd);
        return -EMFILE;
    }
    return fd;
}
#endif

int avm_security_open(CPU *c, u64 pathname, int flags, int *out) {
    if (!avm_security_loaded()) return 0;
    char path[128];
    if (copy_str_from_guest(c, path, pathname, sizeof path) < 0) return 0;
#ifdef OPENAVM_GUEST_LOOP
    if (c->m->no_proc && !strcmp(path, "/proc/meminfo") && avm_server_child()) {
        *out = server_memory_open(c, flags);
        static unsigned reported;
        unsigned bit = *out < 0 ? 1u : 2u;
        if (!(__atomic_fetch_or(&reported, bit, __ATOMIC_RELAXED) & bit))
            avm_server_event(*out < 0 ? "meminfo_failed" : "meminfo_open");
        return 1;
    }
    if (group_open(path, flags, out)) return 1;
#endif
    if (c->m->no_proc && !strcmp(path, "/proc/self/fd") && zfd_context()) {
        *out = zfd_open(c, flags);
        return 1;
    }
    if (c->m->no_proc && avm_zygote_proc(path)) {
        /* No host fd or pathname fallback. Use the interpreter's private
         * address space and rewritten start_stack, even with an empty /proc. */
        *out = -EACCES;
        if ((flags & ~(O_CLOEXEC | G_O_LARGEFILE | G_O_NOFOLLOW)) != O_RDONLY) return 1;
        s64 value = -ENOENT;
        if (!procfs_open(c, path, flags, &value)) value = -ENOENT;
        if (value >= fd_nofile_cap(c->m)) {
            procfs_unmark_fd(c->m, (int)value);
            close((int)value);
            value = -EMFILE;
        }
        *out = (int)value;
        static unsigned reported;
        unsigned bit = !strcmp(path, "/proc/self/stat") ? 1u :
                       !strcmp(path, "/proc/self/maps") ? 2u : 4u;
        int fd = openavm_trace_fd();
        if (fd >= 0 && !(__atomic_fetch_or(&reported, bit, __ATOMIC_RELAXED) & bit))
            dprintf(fd, "OPENAVM_ZYGOTE pid=%d proc=%s result=%d\n",
                    getpid(), bit == 1 ? "stat" : bit == 2 ? "maps" : "leader_stat",
                    value < 0 ? (int)value : 0);
        return 1;
    }
    if ((!strcmp(path, "/proc/thread-self/attr/sockcreate") ||
         !strcmp(path, "/proc/thread-self/attr/fscreate")) && avm_zygote_socket_init()) {
        *out = (flags & ~G_O_LARGEFILE) == (O_RDWR | O_CLOEXEC) ?
            transaction(strstr(path, "/fscreate") ? FS_CREATE : SOCKET_CREATE) : -EACCES;
        return 1;
    }
    if (strncmp(path, AVM_SELINUX "/", sizeof AVM_SELINUX)) return 0;
    const char *key = path + sizeof AVM_SELINUX;
    int rw = (flags & O_ACCMODE) == O_RDWR;
    if (!strcmp(key, "class") || !strncmp(key, "class/", 6)) {
        if ((flags & O_ACCMODE) == O_RDONLY && !(flags & (O_TRUNC | O_CREAT))) return 0;
        *out = -EACCES;
    } else if (flags & (O_CREAT | O_TRUNC)) *out = -EACCES;
    else if (rw && !strcmp(key, "access")) *out = transaction(ACCESS);
    else if (rw && !strcmp(key, "create")) *out = transaction(CREATE);
    else if (rw && !strcmp(key, "context")) *out = transaction(CONTEXT);
    else if ((flags & O_ACCMODE) != O_RDONLY) *out = -EACCES;
    else if (!strcmp(key, "status")) *out = snapshot(&status, sizeof status, GUEST_PAGE_SIZE);
    else if (!strcmp(key, "enforce") || !strcmp(key, "deny_unknown") || !strcmp(key, "mls"))
        *out = snapshot("1", 1, 1);
    else if (!strcmp(key, "policyvers")) *out = snapshot("33", 2, 2);
    else *out = -ENOENT;
    return 1;
}

static int field_num(const char *s, int base, uint32_t *value) {
    if (!s || !*s || strspn(s, base == 16 ? "0123456789abcdefABCDEF" : "0123456789") != strlen(s)) return -1;
    char *end;
    unsigned long n = strtoul(s, &end, base);
    if (*end || n > UINT32_MAX) return -1;
    *value = (uint32_t)n;
    return 0;
}

static int evaluate(char *input, char *buf, size_t cap) {
    if (query.kind == CONTEXT) {
        if (avm_policy_valid(input)) return -EINVAL;
        return snprintf(buf, cap, "%s", input) + 1;
    }
    char *next = NULL;
    char *src = strtok_r(input, " ", &next);
    char *dst = strtok_r(NULL, " ", &next);
    char *kind = strtok_r(NULL, " ", &next);
    char *mask = strtok_r(NULL, " ", &next);
    uint32_t id;
    if (!src || !dst || field_num(kind, 10, &id) || !id || id > 65535) return -EINVAL;
    if (query.kind == CREATE) {
        if (mask || avm_policy_create_id(src, dst, (int)id, buf, cap)) return -EINVAL;
        return (int)strlen(buf) + 1;
    }
    uint32_t requested, allow, auditallow, auditdeny;
    if (field_num(mask, 16, &requested) || strtok_r(NULL, " ", &next) ||
        avm_policy_access(src, dst, (int)id, &allow, &auditallow, &auditdeny)) return -EINVAL;
    if ((int)id == avm_policy_class("service_manager") &&
        !strcmp(src, "u:r:servicemanager:s0") && !strcmp(dst, "u:object_r:service_manager_service:s0")) {
        int add = avm_policy_perm("service_manager", "add");
        int fd = openavm_trace_fd();
        if (fd >= 0 && avm_allow_manager() && add > 0 && add <= 32 &&
            (requested & allow & (1u << (add - 1))))
            dprintf(fd, "OPENAVM_ACCESS pid=%d class=service_manager target=manager add=allow\n", getpid());
    }
    if ((int)id == avm_policy_class("service_manager") && avm_allow_manager()) {
        const char *event = avm_service_event(src, dst, requested & allow,
            avm_policy_perm("service_manager", "add"), avm_policy_perm("service_manager", "find"));
        int fd = openavm_trace_fd();
        if (fd >= 0 && event)
            dprintf(fd, "OPENAVM_IPC pid=%d role=1 step=%s result=0\n", getpid(), event);
    }
    return snprintf(buf, cap, "%x %x %x %x %u 0", allow, UINT32_MAX, auditallow, auditdeny, status.policyload);
}

int avm_security_write(CPU *c, int fd, u64 data, u64 len) {
    if (!avm_security_query_fd(fd) || !matches(query.writer, &query.output)) return -EBADF;
    char input[4097], buf[4097];
    if (query.kind == SOCKET_CREATE || query.kind == FS_CREATE) {
        if (len > sizeof ZYGOTE_SOCKET) return -EINVAL;
        if (len && (!guest_access_ok(data, len) || copy_from_guest(c, input, data, len))) return -EFAULT;
        return set_label(query.kind == FS_CREATE, input, (size_t)len);
    }
    if (!len || len >= sizeof input) return -EINVAL;
    if (!guest_access_ok(data, len) || copy_from_guest(c, input, data, len)) return -EFAULT;
    if (memchr(input, 0, len - 1)) return -EINVAL;
#ifdef OPENAVM_GUEST_LOOP
    if (query.kind == CG_PROCS || query.kind == CG_SUBTREE) return group_write(input, len);
#endif
    input[len] = 0;
    int size = evaluate(input, buf, sizeof buf);
    if (size < 0 || (size_t)size >= sizeof buf) return -EINVAL;
    ssize_t written = write(query.writer, buf, size);
    close(query.writer);
    query.writer = -1;
    return written == size ? (int)len : -EIO;
}
