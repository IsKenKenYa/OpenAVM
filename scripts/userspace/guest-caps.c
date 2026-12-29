/* SPDX-License-Identifier: AGPL-3.0-only */
/* Guest-only subset for AOSP init and Zygote specialization.
 * These bits never authorize host operations. The media_rw helper and
 * apexd phases have explicit virtual capability sets in their rc. */
#include "guest-caps.h"
#include <limits.h>
#include <linux/capability.h>
#include <linux/securebits.h>
#include <string.h>
#include <sys/prctl.h>
#include <unistd.h>

#define BIT_CAP(n) (1ULL << (n))
#define ALL_CAPS (BIT_CAP(CAP_CHECKPOINT_RESTORE + 1) - 1)
#define MEDIA_CAPS (BIT_CAP(CAP_CHOWN) | BIT_CAP(CAP_DAC_OVERRIDE))
#define SUSPEND_CAPS BIT_CAP(CAP_BLOCK_SUSPEND)
#define GRAPHICS_CAPS BIT_CAP(CAP_SYS_NICE)
#define KEEP (SECBIT_KEEP_CAPS | SECBIT_KEEP_CAPS_LOCKED)
static _Thread_local struct {
    u64 effective, permitted, inheritable, ambient, bound;
    unsigned bits;
    int started, dropped;
    int nice_value, timer_slack;
} state;
extern int openavm_trace_fd(void);

/* DP11.261030.003 ZygoteInit.forkSystemServer. Keep arm64emu-user's
 * fake_id setters and their proctab updates, checking the actual copied
 * group list before it is committed. No second read of Guest memory. */
static int server_groups(const u32 *groups, int count) {
    static const u32 expected[] = {
        1001, 1002, 1003, 1004, 1005, 1006, 1007, 1008, 1009, 1010,
        1018, 1021, 1023, 1024, 1032, 1065, 3001, 3002, 3003, 3005,
        3006, 3007, 3009, 3010, 3011, 3012
    };
    return count == (int)(sizeof expected / sizeof expected[0]) &&
           !memcmp(groups, expected, sizeof expected);
}
static int user_is(const Cred *cr, u32 id) {
    return cr->ruid == id && cr->euid == id && cr->suid == id && cr->fsuid == id;
}
static int group_is(const Cred *cr, u32 id) {
    return cr->rgid == id && cr->egid == id && cr->sgid == id && cr->fsgid == id;
}
/* DP11.261030.003 system_suspend runs as system:system with only wakelock.
 * servicemanager and system_server also use UID 1000, with different groups. */
static int suspend_ids(const Cred *cr) {
    return user_is(cr, 1000) && group_is(cr, 1000) &&
           cr->ngroups == 1 && cr->groups[0] == 3010;
}
int avm_suspend_credentials(void) {
    if (!g_machine.fake_id || avm_server_child()) return 0;
    Cred cr;
    cred_get(&g_machine, &cr);
    return suspend_ids(&cr);
}
/* Both run as system:graphics with drmrpc. Only DP11.261030.003's
 * surfaceflinger.rc lists readproc. Cuttlefish 17174557's allocator does not. */
static int graphics_ids(const Cred *cr, int readproc) {
    return user_is(cr, 1000) && group_is(cr, 1003) &&
           cr->ngroups == (readproc ? 2 : 1) && cr->groups[0] == 1026 &&
           (!readproc || cr->groups[1] == 3009);
}
static int graphics_credentials(int readproc) {
    if (!g_machine.fake_id || avm_server_child()) return 0;
    Cred cr;
    cred_get(&g_machine, &cr);
    return graphics_ids(&cr, readproc);
}
int avm_surfaceflinger_credentials(void) { return graphics_credentials(1); }
int avm_allocator_credentials(void) { return graphics_credentials(0); }
int avm_composer_credentials(void) { return graphics_credentials(0); }
static int specializing(Cred *cr) {
    if (!avm_server_child() || !g_machine.fake_id || g_tls.tid != getpid()) return 0;
    const char *context = avm_current_context();
    if (!context || strcmp(context, "u:r:zygote:s0")) return 0;
    cred_get(&g_machine, cr);
    return user_is(cr, 0);
}
int avm_server_groups_ok(const u32 *groups, int count) {
    Cred cr;
    return specializing(&cr) && group_is(&cr, 0) && server_groups(groups, count);
}
int avm_server_ids_ok(int uid, u32 real, u32 effective, u32 saved) {
    Cred cr;
    return real == 1000 && effective == 1000 && saved == 1000 &&
           specializing(&cr) && group_is(&cr, uid ? 1000 : 0) &&
           server_groups(cr.groups, cr.ngroups);
}
int avm_server_credentials(void) {
    if (!avm_server_child() || !g_machine.fake_id) return 0;
    Cred cr;
    cred_get(&g_machine, &cr);
    return user_is(&cr, 1000) && group_is(&cr, 1000) && server_groups(cr.groups, cr.ngroups);
}

/* Only the calling Guest thread has a simulated nice value. Do not
 * propagate priority changes, affinity or real-time policy to the host. */
int avm_server_priority(int set, int which, u32 tid, int value) {
    if ((!avm_server_child() && !avm_graphics_service()) || !g_machine.fake_id || which != 0)
        return -EPERM;
    if (tid && tid != (u32)g_tls.tid) return -ESRCH;
    if (!set) return 20 - state.nice_value; /* Linux syscall encoding. */
    state.nice_value = value < -20 ? -20 : value > 19 ? 19 : value;
    return 0;
}

/* Only retain ambient Guest bits granted by init. In particular UID 0
 * must not give odrefresh the signing service's capabilities, or a new
 * thread in either process a new set of root capabilities. */
static void restrict_service_caps(void) {
    const char *domain = avm_current_context();
    if (!domain) return;
    u64 allowed;
    if (avm_server_child()) allowed = 0;
    else if (avm_is_apexd_snapshotde()) allowed = BIT_CAP(CAP_CHOWN) | BIT_CAP(CAP_DAC_OVERRIDE) |
        BIT_CAP(CAP_DAC_READ_SEARCH) | BIT_CAP(CAP_FOWNER);
    else if (!strcmp(domain, "u:r:odsign:s0")) allowed = BIT_CAP(CAP_SYS_NICE);
    else if (!strcmp(domain, "u:r:system_suspend:s0"))
        allowed = avm_suspend_credentials() ? SUSPEND_CAPS : 0;
    else if (!strcmp(domain, "u:r:surfaceflinger:s0"))
        allowed = avm_surfaceflinger_credentials() ? GRAPHICS_CAPS : 0;
    else if (!strcmp(domain, "u:r:hal_graphics_allocator_default:s0"))
        allowed = avm_allocator_credentials() ? GRAPHICS_CAPS : 0;
    else if (!strcmp(domain, "u:r:hal_graphics_composer_default:s0"))
        allowed = avm_composer_credentials() ? GRAPHICS_CAPS : 0;
    else if (!strcmp(domain, "u:r:odrefresh:s0") || !strcmp(domain, "u:r:zygote:s0")) allowed = 0;
    else return;
    state.bound &= allowed;
    state.ambient &= state.bound & state.inheritable & state.permitted;
    state.effective = state.permitted = state.inheritable = state.ambient;
}

static void sync_uid(void) {
    Cred cr;
    cred_get(&g_machine, &cr);
    if (!state.started) {
        state.started = 1;
        state.bound = ALL_CAPS;
        if (g_machine.fake_id && !cr.euid)
            state.effective = state.permitted = ALL_CAPS;
        restrict_service_caps();
    }
    if (cr.euid && !state.dropped) {
        state.dropped = 1;
        state.effective = state.ambient = 0;
        u64 retained = 0;
        if (state.bits & SECBIT_KEEP_CAPS) {
            if (cr.euid == 1023) retained = MEDIA_CAPS;
            else if (g_machine.fake_id && suspend_ids(&cr) && !avm_server_child() &&
                     avm_suspend_preparing()) retained = SUSPEND_CAPS;
            else if (g_machine.fake_id && !avm_server_child() &&
                     ((graphics_ids(&cr, 1) && avm_surfaceflinger_preparing()) ||
                      (graphics_ids(&cr, 0) && (avm_allocator_preparing() || avm_composer_preparing()))))
                retained = GRAPHICS_CAPS;
        }
        state.permitted &= retained ? retained | BIT_CAP(CAP_SETPCAP) : 0;
        state.inheritable &= state.permitted & retained;
    }
}

/* init must have completed its real capset/ambient sequence on the Guest
 * thread before exec. Never synthesize a missing grant from the UID. */
static int ambient_grant_ready(u64 grant) {
    return state.dropped && !state.effective && state.permitted == grant &&
           state.inheritable == grant && state.ambient == grant && state.bound == grant;
}

int avm_suspend_caps_ready(void) {
    return avm_suspend_preparing() && avm_suspend_credentials() && ambient_grant_ready(SUSPEND_CAPS);
}

int avm_surfaceflinger_caps_ready(void) {
    return avm_surfaceflinger_preparing() && avm_surfaceflinger_credentials() &&
           ambient_grant_ready(GRAPHICS_CAPS);
}

int avm_allocator_caps_ready(void) {
    return avm_allocator_preparing() && avm_allocator_credentials() &&
           ambient_grant_ready(GRAPHICS_CAPS);
}

int avm_composer_caps_ready(void) {
    return avm_composer_preparing() && avm_composer_credentials() &&
           ambient_grant_ready(GRAPHICS_CAPS);
}

void avm_caps_exec(void) {
    sync_uid();
    restrict_service_caps();
    state.bits &= ~SECBIT_KEEP_CAPS;
    if (state.dropped) {
        const char *domain = avm_current_context();
        state.ambient &= domain && !strcmp(domain, "u:r:system_suspend:s0") ? SUSPEND_CAPS :
                         avm_graphics_service() ? GRAPHICS_CAPS :
                         MEDIA_CAPS;
        state.effective = state.permitted = state.ambient;
        state.inheritable &= state.permitted;
    }
}

int avm_caps_get(CPU *c, int pid, u64 data, unsigned words) {
    if (words != 1 && words != 2) return -EINVAL;
    if (pid && pid != getpid() && pid != g_tls.tid) return -EPERM;
    sync_uid();
    struct __user_cap_data_struct d[2];
    for (unsigned i = 0; i < 2; i++) {
        d[i].effective = state.effective >> (32 * i);
        d[i].permitted = state.permitted >> (32 * i);
        d[i].inheritable = state.inheritable >> (32 * i);
    }
    return copy_to_guest(c, data, d, words * sizeof d[0]) < 0 ? -EFAULT : 0;
}

int avm_caps_set(CPU *c, u64 header, u64 data) {
    struct __user_cap_header_struct h;
    struct __user_cap_data_struct d[2] = {0};
    if (copy_from_guest(c, &h, header, sizeof h) < 0) return -EFAULT;
    if (h.pid && h.pid != getpid() && h.pid != g_tls.tid) return -EPERM;
    if (h.version != _LINUX_CAPABILITY_VERSION_3 && h.version != _LINUX_CAPABILITY_VERSION_2 &&
        h.version != _LINUX_CAPABILITY_VERSION_1) return -EINVAL;
    size_t bytes = h.version == _LINUX_CAPABILITY_VERSION_1 ? sizeof d[0] : sizeof d;
    if (copy_from_guest(c, d, data, bytes) < 0) return -EFAULT;
    sync_uid();
    u64 eff = d[0].effective | ((u64)d[1].effective << 32);
    u64 perm = d[0].permitted | ((u64)d[1].permitted << 32);
    u64 inh = d[0].inheritable | ((u64)d[1].inheritable << 32);
    if ((perm & ~state.permitted) || (eff & ~perm) ||
        (inh & ~(state.inheritable | (state.permitted & state.bound)))) return -EPERM;
    state.permitted = perm;
    state.effective = eff;
    state.inheritable = inh;
    state.ambient &= inh & perm;
    int fd = openavm_trace_fd();
    if (fd >= 0)
        dprintf(fd, "OPENAVM_SECURITY pid=%d effective=%llx permitted=%llx inheritable=%llx\n",
                getpid(), (unsigned long long)eff, (unsigned long long)perm, (unsigned long long)inh);
    return 0;
}

static int capability_op(int op, u64 arg, u64 cap, u64 extra, u64 last) {
    sync_uid();
    int can_set = (state.effective & BIT_CAP(CAP_SETPCAP)) != 0;
    switch (op) {
    case PR_GET_SECUREBITS: return state.bits;
    case PR_GET_KEEPCAPS: return !!(state.bits & SECBIT_KEEP_CAPS);
    case PR_SET_KEEPCAPS:
        if (arg > 1) return -EINVAL;
        if (state.bits & SECBIT_KEEP_CAPS_LOCKED) return -EPERM;
        state.bits = arg ? SECBIT_KEEP_CAPS : 0;
        return 0;
    case PR_SET_SECUREBITS:
        if (!can_set || arg & ~(u64)KEEP ||
            ((state.bits & SECBIT_KEEP_CAPS_LOCKED) && state.bits != arg)) return -EPERM;
        state.bits = arg;
        return 0;
    case PR_CAPBSET_READ:
    case PR_CAPBSET_DROP:
        if (arg > CAP_CHECKPOINT_RESTORE) return -EINVAL;
        if (op == PR_CAPBSET_READ) return !!(state.bound & BIT_CAP(arg));
        if (!can_set) {
            /* Zygote intersects the requested mask with capget() and
             * drops even absent bounding bits. Only the authenticated
             * pre-UID child may repeat a drop on an entirely empty set. */
            Cred cr;
            if (state.bound || state.effective || state.permitted || state.inheritable ||
                state.ambient || !specializing(&cr) || !group_is(&cr, 0)) return -EPERM;
        }
        state.bound &= ~BIT_CAP(arg);
        return 0;
    case PR_CAP_AMBIENT:
        if (extra || last || cap > CAP_CHECKPOINT_RESTORE) return -EINVAL;
        switch (arg) {
        case PR_CAP_AMBIENT_IS_SET: return !!(state.ambient & BIT_CAP(cap));
        case PR_CAP_AMBIENT_CLEAR_ALL:
            if (cap) return -EINVAL;
            state.ambient = 0;
            return 0;
        case PR_CAP_AMBIENT_LOWER:
            state.ambient &= ~BIT_CAP(cap);
            return 0;
        case PR_CAP_AMBIENT_RAISE:
            if (!(state.inheritable & state.permitted & BIT_CAP(cap))) return -EPERM;
            state.ambient |= BIT_CAP(cap);
            return 0;
        }
    }
    return -EINVAL;
}

int avm_caps_prctl(int op, u64 arg, u64 cap, u64 extra, u64 last, int *result) {
    switch (op) {
    case PR_GET_TIMERSLACK: case PR_SET_TIMERSLACK:
        if (!avm_server_child() && !avm_graphics_service()) return 0;
        if (!g_machine.fake_id) *result = -EPERM;
        else if (op == PR_GET_TIMERSLACK) *result = state.timer_slack ? state.timer_slack : 50000;
        else if (arg > INT_MAX) *result = -EINVAL;
        else {
            state.timer_slack = (int)arg;
            *result = 0;
        }
        return 1;
    case PR_GET_SECUREBITS: case PR_SET_SECUREBITS:
    case PR_GET_KEEPCAPS: case PR_SET_KEEPCAPS:
    case PR_CAPBSET_READ: case PR_CAPBSET_DROP: case PR_CAP_AMBIENT:
        *result = capability_op(op, arg, cap, extra, last);
        return 1;
    default: return 0;
    }
}
