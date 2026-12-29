/* SPDX-License-Identifier: AGPL-3.0-only */
/* Compile the production implementation. Replace only the runner's credential
 * snapshot, memory copies, and trace sink. Never change host credentials. */
#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define OPENAVM_GUEST_EXEC_H
typedef uint64_t u64;
typedef uint32_t u32;
typedef struct {
    u32 ruid, euid, suid, fsuid, rgid, egid, sgid, fsgid;
    u32 groups[64];
    int ngroups;
} Cred;
typedef struct { int fake_id; Cred cred; } Machine;
typedef struct { int tid; } CPU;
static Machine g_machine = { .fake_id = 1 };
static CPU g_tls = { .tid = 123 };
static void cred_get(Machine *m, Cred *cr) { *cr = m->cred; }
static int copy_from_guest(CPU *c, void *dst, u64 src, size_t n) {
    if (!src || c != &g_tls) return -1;
    memcpy(dst, (void *)(uintptr_t)src, n);
    return 0;
}
static int copy_to_guest(CPU *c, u64 dst, const void *src, size_t n) {
    if (!dst || c != &g_tls) return -1;
    memcpy((void *)(uintptr_t)dst, src, n);
    return 0;
}
int openavm_trace_fd(void) { return -1; }
static const char *domain;
static const char *avm_current_context(void) { return domain; }
static int snapshot;
static int avm_is_apexd_snapshotde(void) { return snapshot; }
static int server;
static int avm_server_child(void) { return server; }
static int preparing_suspend;
static int avm_suspend_preparing(void) { return preparing_suspend; }
static int preparing_surfaceflinger;
static int avm_surfaceflinger_preparing(void) { return preparing_surfaceflinger; }
static int avm_is_surfaceflinger(void) { return domain && !strcmp(domain, "u:r:surfaceflinger:s0"); }
static int preparing_allocator;
static int avm_allocator_preparing(void) { return preparing_allocator; }
static int avm_is_allocator(void) { return domain && !strcmp(domain, "u:r:hal_graphics_allocator_default:s0"); }
static int preparing_composer;
static int avm_composer_preparing(void) { return preparing_composer; }
static int avm_is_composer(void) { return domain && !strcmp(domain, "u:r:hal_graphics_composer_default:s0"); }
#ifdef _WIN32
#define dprintf(fd, ...) fprintf(stderr, __VA_ARGS__)
#endif
#include "guest-caps.c"

typedef struct __user_cap_data_struct Caps;
static struct __user_cap_header_struct hdr = { .version = _LINUX_CAPABILITY_VERSION_3 };
static const unsigned media = (1u << CAP_CHOWN) | (1u << CAP_DAC_OVERRIDE);
static const unsigned setpcap = 1u << CAP_SETPCAP;
static const unsigned keep_locked = SECBIT_KEEP_CAPS | SECBIT_KEEP_CAPS_LOCKED;

static int control(int op, u64 arg, u64 cap) {
    int result = -999;
    assert(avm_caps_prctl(op, arg, cap, 0, 0, &result) == 1);
    return result;
}

static int change(unsigned effective, unsigned permitted, unsigned inheritable) {
    Caps d[2] = {{effective, permitted, inheritable}, {0}};
    return avm_caps_set(&g_tls, (u64)&hdr, (u64)d);
}

static void verify_caps(unsigned effective, unsigned permitted, unsigned inheritable) {
    Caps d[2];
    assert(avm_caps_get(&g_tls, 0, (u64)d, 2) == 0);
    assert(d[0].effective == effective && d[0].permitted == permitted);
    assert(d[0].inheritable == inheritable);
    assert(!(d[1].effective | d[1].permitted | d[1].inheritable));
}

static void guest_abi(void) {
    Caps d[2] = {{0}, {0}};
    int other_pid = getpid() + 1000;
    assert(avm_caps_get(&g_tls, other_pid, (u64)d, 2) == -EPERM);
    assert(avm_caps_get(&g_tls, 0, (u64)d, 0) == -EINVAL);
    assert(avm_caps_get(&g_tls, 0, (u64)d, 3) == -EINVAL);
    assert(avm_caps_get(&g_tls, 0, 0, 2) == -EFAULT);
    assert(avm_caps_set(&g_tls, 0, (u64)d) == -EFAULT);
    assert(avm_caps_set(&g_tls, (u64)&hdr, 0) == -EFAULT);
    hdr.pid = other_pid;
    assert(change(0, 0, 0) == -EPERM);
    hdr.pid = 0;
    hdr.version = 0;
    assert(change(0, 0, 0) == -EINVAL);
    hdr.version = _LINUX_CAPABILITY_VERSION_1;
    assert(avm_caps_get(&g_tls, g_tls.tid, (u64)d, 1) == 0);
    assert(d[0].effective == UINT32_MAX && d[1].effective == 0);
    assert(avm_caps_get(&g_tls, getpid(), (u64)d, 2) == 0);
    assert(d[1].effective == 0x1ff && d[1].permitted == 0x1ff);
    hdr.version = _LINUX_CAPABILITY_VERSION_2;
    d[1].permitted |= 1u << 31;
    assert(avm_caps_set(&g_tls, (u64)&hdr, (u64)d) == -EPERM);
    hdr.version = _LINUX_CAPABILITY_VERSION_1;
    assert(change(0, 0, 0) == 0);
    verify_caps(0, 0, 0);
}

static void servicemanager(void) {
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    assert(change(0, media, media) == 0);
    g_machine.cred.euid = 1000;
    verify_caps(0, 0, 0);
    assert(change(0, 0, 0) == 0);
    assert(change(0, media, 0) == -EPERM);
    assert(change(media, 0, 0) == -EPERM);
    assert(change(0, 0, media) == -EPERM);
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == -EPERM);
    avm_caps_exec();
    verify_caps(0, 0, 0);
}

static void media_service(void) {
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    assert(control(PR_GET_SECUREBITS, 0, 0) == (int)keep_locked);
    assert(control(PR_SET_SECUREBITS, 0, 0) == -EPERM);
    assert(control(PR_SET_KEEPCAPS, 0, 0) == -EPERM);
    g_machine.cred.euid = 1023;
    verify_caps(0, media | setpcap, 0);
    assert(change(setpcap, media | setpcap, media) == 0);
    for (unsigned i = 2; i <= CAP_CHECKPOINT_RESTORE; ++i) {
        assert(control(PR_CAPBSET_READ, i, 0) == 1);
        assert(control(PR_CAPBSET_DROP, i, 0) == 0);
        assert(control(PR_CAPBSET_READ, i, 0) == 0);
    }
    assert(change(0, media, media) == 0);
    assert(control(PR_CAPBSET_DROP, CAP_CHOWN, 0) == -EPERM);
    assert(change(setpcap, media | setpcap, media) == -EPERM);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_SETPCAP) == -EPERM);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_CHOWN) == 0);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_DAC_OVERRIDE) == 0);
    verify_caps(0, media, media);
    avm_caps_exec();
    verify_caps(media, media, media);
    assert(control(PR_GET_SECUREBITS, 0, 0) == SECBIT_KEEP_CAPS_LOCKED);
    assert(control(PR_SET_KEEPCAPS, 1, 0) == -EPERM);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_IS_SET, CAP_CHOWN) == 1);
    assert(change(0, 0, 0) == 0);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_IS_SET, CAP_CHOWN) == 0);
    avm_caps_exec();
    verify_caps(0, 0, 0);
}

static void suspend_uid(void) {
    Cred *cr = &g_machine.cred;
    cr->ruid = cr->euid = cr->suid = cr->fsuid = 1000;
    cr->rgid = cr->egid = cr->sgid = cr->fsgid = 1000;
    cr->ngroups = 1;
    cr->groups[0] = 3010;
}

static void suspend_service(void) {
    const u64 bit = BIT_CAP(CAP_BLOCK_SUSPEND);
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    preparing_suspend = 1;
    suspend_uid();
    assert(avm_suspend_credentials() && !avm_suspend_caps_ready());
    Caps grant[2] = {{setpcap, setpcap, 0}, {0, bit >> 32, bit >> 32}};
    assert(avm_caps_set(&g_tls, (u64)&hdr, (u64)grant) == 0);
    assert(state.permitted == (bit | setpcap) && state.effective == setpcap);
    assert(change(0, media, media) == -EPERM);
    for (int i = 0; i <= CAP_CHECKPOINT_RESTORE; ++i)
        if (i != CAP_BLOCK_SUSPEND) assert(control(PR_CAPBSET_DROP, i, 0) == 0);
    grant[0] = (Caps){0};
    assert(avm_caps_set(&g_tls, (u64)&hdr, (u64)grant) == 0);
    assert(!avm_suspend_caps_ready());
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_BLOCK_SUSPEND) == 0);
    assert(avm_suspend_caps_ready());
    g_machine.cred.ngroups = 2;
    assert(!avm_suspend_caps_ready());
    g_machine.cred.ngroups = 1;
    server = 1;
    assert(!avm_suspend_caps_ready());
    server = preparing_suspend = 0;
    assert(!avm_suspend_caps_ready());
    domain = "u:r:system_suspend:s0";
    avm_caps_exec();
    Caps result[2];
    assert(avm_caps_get(&g_tls, 0, (u64)result, 2) == 0);
    assert(!(result[0].effective | result[0].permitted | result[0].inheritable));
    assert(result[1].effective == bit >> 32 && result[1].permitted == bit >> 32 &&
           result[1].inheritable == bit >> 32);
    assert(control(PR_CAPBSET_READ, CAP_SETPCAP, 0) == 0);
    assert(change(setpcap, setpcap, 0) == -EPERM);
    assert(change(0, 0, 0) == 0);
    avm_caps_exec();
    verify_caps(0, 0, 0);
}

static void suspend_wrong_identity(void) {
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    preparing_suspend = 1;
    suspend_uid();
    g_machine.cred.fsuid = 0;
    assert(!avm_suspend_credentials());
    g_machine.cred.fsuid = 1000;
    g_machine.cred.groups[0] = 3009;
    assert(!avm_suspend_credentials());
    verify_caps(0, 0, 0);
    g_machine.cred.groups[0] = 3010;
    assert(!avm_suspend_caps_ready());
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_BLOCK_SUSPEND) == -EPERM);
}

static void suspend_no_launch(void) {
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    suspend_uid();
    verify_caps(0, 0, 0);
    domain = "u:r:system_suspend:s0";
    avm_caps_exec();
    verify_caps(0, 0, 0);
}

static void surfaceflinger_uid(void) {
    Cred *cr = &g_machine.cred;
    cr->ruid = cr->euid = cr->suid = cr->fsuid = 1000;
    cr->rgid = cr->egid = cr->sgid = cr->fsgid = 1003;
    cr->ngroups = 2;
    cr->groups[0] = 1026;
    cr->groups[1] = 3009;
}

static void graphics_service(int role) {
    int (*credentials)(void) = role == 2 ? avm_composer_credentials :
                               role == 1 ? avm_allocator_credentials : avm_surfaceflinger_credentials;
    int (*ready)(void) = role == 2 ? avm_composer_caps_ready :
                         role == 1 ? avm_allocator_caps_ready : avm_surfaceflinger_caps_ready;
    const unsigned bit = 1u << CAP_SYS_NICE;
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    preparing_surfaceflinger = role == 0;
    preparing_allocator = role == 1;
    preparing_composer = role == 2;
    surfaceflinger_uid();
    assert(!avm_composer_credentials());
    if (role) g_machine.cred.ngroups = 1;
    assert(credentials() && !ready());
    assert(avm_allocator_credentials() != avm_surfaceflinger_credentials());
    assert(!avm_suspend_credentials());
    assert(change(setpcap, bit | setpcap, bit) == 0);
    assert(change(0, media, media) == -EPERM);
    for (int i = 0; i <= CAP_CHECKPOINT_RESTORE; ++i)
        if (i != CAP_SYS_NICE) assert(control(PR_CAPBSET_DROP, i, 0) == 0);
    assert(change(0, bit, bit) == 0);
    assert(!ready());
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_SYS_NICE) == 0);
    assert(ready() && !avm_suspend_caps_ready());
    assert(avm_allocator_caps_ready() + avm_surfaceflinger_caps_ready() + avm_composer_caps_ready() == 1);
    server = 1;
    assert(!ready());
    server = preparing_surfaceflinger = preparing_allocator = preparing_composer = 0;
    assert(!ready());
    domain = role == 2 ? "u:r:hal_graphics_composer_default:s0" :
             role == 1 ? "u:r:hal_graphics_allocator_default:s0" : "u:r:surfaceflinger:s0";
    avm_caps_exec();
    verify_caps(bit, bit, bit);
    assert(control(PR_CAPBSET_READ, CAP_SETPCAP, 0) == 0);
    assert(change(setpcap, setpcap, 0) == -EPERM);
    assert(avm_server_priority(1, 0, 0, -8) == 0);
    assert(avm_server_priority(0, 0, g_tls.tid, 0) == 28);
    assert(avm_server_priority(1, 0, g_tls.tid + 1, 0) == -ESRCH);
    assert(control(PR_SET_TIMERSLACK, 40000, 0) == 0);
    assert(control(PR_GET_TIMERSLACK, 0, 0) == 40000);
    assert(change(0, 0, 0) == 0);
    avm_caps_exec();
    verify_caps(0, 0, 0);
}

static void surfaceflinger_service(void) { graphics_service(0); }
static void allocator_service(void) { graphics_service(1); }
static void composer_service(void) { graphics_service(2); }

static void allocator_wrong_identity(void) {
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    preparing_allocator = 1;
    surfaceflinger_uid();
    /* readproc must not be inherited from SurfaceFlinger. */
    assert(!avm_allocator_credentials());
    verify_caps(0, 0, 0);
    g_machine.cred.ngroups = 1;
    assert(avm_allocator_credentials());
    g_machine.cred.groups[0] = 3009;
    assert(!avm_allocator_credentials());
    g_machine.cred.groups[0] = 1026;
    g_machine.cred.fsgid = 1000;
    assert(!avm_allocator_credentials());
    g_machine.cred.fsgid = 1003;
    g_machine.cred.fsuid = 0;
    assert(!avm_allocator_credentials());
    g_machine.cred.fsuid = 1000;
    assert(!avm_allocator_caps_ready());
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_SYS_NICE) == -EPERM);
}

static void allocator_wrong_launch(void) {
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    preparing_surfaceflinger = 1;
    surfaceflinger_uid();
    g_machine.cred.ngroups = 1;
    verify_caps(0, 0, 0);
    domain = "u:r:hal_graphics_allocator_default:s0";
    avm_caps_exec();
    verify_caps(0, 0, 0);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_SYS_NICE) == -EPERM);
    assert(change(0, 1u << CAP_SYS_NICE, 0) == -EPERM);
}

static void surfaceflinger_wrong_identity(void) {
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    preparing_surfaceflinger = 1;
    surfaceflinger_uid();
    g_machine.fake_id = 0;
    assert(!avm_surfaceflinger_credentials());
    g_machine.fake_id = 1;
    g_machine.cred.suid = 0;
    assert(!avm_surfaceflinger_credentials());
    g_machine.cred.suid = 1000;
    g_machine.cred.fsgid = 1000;
    assert(!avm_surfaceflinger_credentials());
    g_machine.cred.fsgid = 1003;
    g_machine.cred.ngroups = 3;
    assert(!avm_surfaceflinger_credentials());
    g_machine.cred.ngroups = 2;
    g_machine.cred.groups[0] = 3010;
    assert(!avm_surfaceflinger_credentials());
    verify_caps(0, 0, 0);
    g_machine.cred.groups[0] = 1026;
    assert(!avm_surfaceflinger_caps_ready());
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_SYS_NICE) == -EPERM);
}

static void surfaceflinger_no_launch(void) {
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == 0);
    surfaceflinger_uid();
    verify_caps(0, 0, 0);
    domain = "u:r:surfaceflinger:s0";
    avm_caps_exec();
    verify_caps(0, 0, 0);
    assert(change(0, 1u << CAP_SYS_NICE, 0) == -EPERM);
}

static void no_retention(void) {
    assert(control(PR_GET_KEEPCAPS, 0, 0) == 0);
    g_machine.cred.euid = 1023;
    assert(change(setpcap, media | setpcap, media) == -EPERM);
    avm_caps_exec();
    verify_caps(0, 0, 0);
}

static void malformed_controls(void) {
    int result = 123;
    assert(avm_caps_prctl(PR_GET_NAME, 0, 0, 0, 0, &result) == 0 && result == 123);
    assert(control(PR_SET_SECUREBITS, SECBIT_NOROOT, 0) == -EPERM);
    assert(control(PR_SET_KEEPCAPS, 2, 0) == -EINVAL);
    assert(control(PR_CAPBSET_DROP, UINT64_MAX, 0) == -EINVAL);
    assert(control(PR_CAPBSET_READ, CAP_CHECKPOINT_RESTORE + 1, 0) == -EINVAL);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, 64) == -EINVAL);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 1) == -EINVAL);
    assert(avm_caps_prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, 0, 1, 0, &result) == 1);
    assert(result == -EINVAL);
}

static void signing_domains(void) {
    const unsigned nice_bit = 1u << CAP_SYS_NICE;
    assert(change(0, nice_bit | media, nice_bit | media) == 0);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_SYS_NICE) == 0);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_CHOWN) == 0);
    domain = "u:r:odsign:s0";
    avm_caps_exec();
    verify_caps(nice_bit, nice_bit, nice_bit);
    assert(control(PR_CAPBSET_READ, CAP_CHOWN, 0) == 0);
    assert(change(media, media, 0) == -EPERM);
    domain = "u:r:odrefresh:s0";
    avm_caps_exec();
    verify_caps(0, 0, 0);
    assert(control(PR_CAPBSET_READ, CAP_SYS_NICE, 0) == 0);
    assert(change(nice_bit, nice_bit, 0) == -EPERM);
}

static void no_signing_grant_by_uid(void) {
    domain = "u:r:odsign:s0";
    verify_caps(0, 0, 0);
    avm_caps_exec();
    verify_caps(0, 0, 0);
    assert(change(0, 1u << CAP_SYS_NICE, 0) == -EPERM);
}

static void zygote_domain(void) {
    assert(change(0, media, media) == 0);
    assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, CAP_CHOWN) == 0);
    domain = "u:r:zygote:s0";
    avm_caps_exec();
    verify_caps(0, 0, 0);
    assert(control(PR_CAPBSET_READ, CAP_CHOWN, 0) == 0);
    assert(change(media, media, 0) == -EPERM);
}

static void snapshot_domains(void) {
    unsigned mask = media | (1u << CAP_DAC_READ_SEARCH) | (1u << CAP_FOWNER);
    unsigned full = mask | (1u << CAP_SYS_ADMIN);
    assert(change(0, full, full) == 0);
    for (unsigned i = 0; i < 32; i++)
        if (full & (1u << i)) assert(control(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, i) == 0);
    domain = "u:r:apexd:s0";
    snapshot = 1;
    avm_caps_exec();
    verify_caps(mask, mask, mask);
    assert(control(PR_CAPBSET_READ, CAP_SYS_ADMIN, 0) == 0);
}

static void server_specialization(void) {
    const u32 groups[] = {
        1001, 1002, 1003, 1004, 1005, 1006, 1007, 1008, 1009, 1010, 1018, 1021, 1023,
        1024, 1032, 1065, 3001, 3002, 3003, 3005, 3006, 3007, 3009, 3010, 3011, 3012
    };
    Cred *cr = &g_machine.cred;
    g_tls.tid = getpid();
    domain = "u:r:zygote:s0";
    avm_caps_exec();
    verify_caps(0, 0, 0);
    assert(control(PR_CAPBSET_DROP, 0, 0) == -EPERM);
    assert(!avm_server_groups_ok(groups, 26));
    server = 1;
    assert(control(PR_SET_KEEPCAPS, 1, 0) == 0);
    assert(change(0, 0, 0) == 0);
    for (int i = 0; i <= CAP_CHECKPOINT_RESTORE; ++i) {
        assert(control(PR_CAPBSET_READ, i, 0) == 0);
        assert(control(PR_CAPBSET_DROP, i, 0) == 0);
    }
    assert(control(PR_CAPBSET_READ, CAP_CHECKPOINT_RESTORE + 1, 0) == -EINVAL);
    assert(change(setpcap, setpcap, 0) == -EPERM);
    assert(control(PR_SET_SECUREBITS, keep_locked, 0) == -EPERM);
    assert(!avm_server_credentials());
    assert(!avm_server_groups_ok(groups, 25));
    assert(!avm_server_groups_ok(groups, 27));
    assert(!avm_server_ids_ok(0, 1000, 1000, 1000));
    g_tls.tid++;
    assert(!avm_server_groups_ok(groups, 26));
    assert(control(PR_CAPBSET_DROP, 0, 0) == -EPERM);
    g_tls.tid = getpid();
    assert(avm_server_groups_ok(groups, 26));
    cr->ngroups = 26;
    memcpy(cr->groups, groups, sizeof groups);
    assert(!avm_server_ids_ok(1, 1000, 1000, 1000));
    assert(!avm_server_ids_ok(0, 1000, 0, 1000));
    assert(avm_server_ids_ok(0, 1000, 1000, 1000));
    cr->rgid = cr->egid = cr->sgid = cr->fsgid = 1000;
    assert(!avm_server_groups_ok(groups, 26));
    assert(!avm_server_ids_ok(1, 1000, 1000, UINT32_MAX));
    assert(avm_server_ids_ok(1, 1000, 1000, 1000));
    cr->ruid = cr->euid = cr->suid = cr->fsuid = 1000;
    assert(avm_server_credentials());
    assert(!avm_server_ids_ok(1, 1000, 1000, 1000));
    assert(control(PR_CAPBSET_DROP, 0, 0) == -EPERM);
    assert(change(0, 0, 0) == 0);
    assert(change(media, media, media) == -EPERM);
    domain = "u:r:system_server_startup:s0";
    assert(avm_server_credentials());
    domain = "u:r:system_server:s0";
    g_tls.tid++;
    assert(avm_server_credentials());
    cr->fsuid = 0;
    assert(!avm_server_credentials());
    cr->fsuid = 1000;
    cr->groups[25] = 0;
    assert(!avm_server_credentials());
    cr->groups[25] = groups[25];
    g_machine.fake_id = 0;
    assert(!avm_server_credentials());
    g_machine.fake_id = 1;
    server = 0;
    assert(!avm_server_credentials());
}

static void server_scheduling(void) {
    int result = 0;
    assert(!avm_caps_prctl(PR_SET_TIMERSLACK, 50000, 0, 0, 0, &result));
    assert(avm_server_priority(1, 0, 0, -8) == -EPERM);
    server = 1;
    assert(control(PR_GET_TIMERSLACK, 0, 0) == 50000);
    assert(control(PR_SET_TIMERSLACK, 40000, 0) == 0);
    assert(control(PR_GET_TIMERSLACK, 0, 0) == 40000);
    assert(control(PR_SET_TIMERSLACK, UINT64_MAX, 0) == -EINVAL);
    assert(control(PR_SET_TIMERSLACK, 0, 0) == 0);
    assert(control(PR_GET_TIMERSLACK, 0, 0) == 50000);
    assert(avm_server_priority(1, 0, 0, -8) == 0);
    assert(avm_server_priority(0, 0, g_tls.tid, 0) == 28);
    assert(avm_server_priority(1, 0, g_tls.tid + 1, 0) == -ESRCH);
    assert(avm_server_priority(1, 1, 0, 0) == -EPERM);
    assert(avm_server_priority(1, 0, 0, -30) == 0);
    assert(avm_server_priority(0, 0, 0, 0) == 40);
    assert(avm_server_priority(1, 0, 0, 20) == 0);
    assert(avm_server_priority(0, 0, 0, 0) == 1);
}

int main(void) {
    void (*tests[])(void) = {guest_abi, servicemanager, media_service, no_retention,
                             suspend_service, suspend_wrong_identity, suspend_no_launch,
                             surfaceflinger_service, surfaceflinger_wrong_identity, surfaceflinger_no_launch,
                             allocator_service, allocator_wrong_identity, allocator_wrong_launch, composer_service,
                             malformed_controls, signing_domains, no_signing_grant_by_uid,
                             zygote_domain, snapshot_domains, server_specialization, server_scheduling};
    for (size_t i = 0; i < sizeof tests / sizeof tests[0]; ++i) {
        domain = "u:r:init:s0";
        memset(&state, 0, sizeof state);
        memset(&g_machine.cred, 0, sizeof g_machine.cred);
        server = snapshot = preparing_suspend = preparing_surfaceflinger = preparing_allocator = preparing_composer = 0;
        g_tls.tid = 123;
        hdr.version = _LINUX_CAPABILITY_VERSION_3;
        tests[i]();
    }
    printf("Guest capability tests passed (%zu/%zu)\n",
           sizeof tests / sizeof tests[0], sizeof tests / sizeof tests[0]);
    return 0;
}
