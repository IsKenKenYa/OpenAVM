// SPDX-License-Identifier: AGPL-3.0-only
// Interpret only the digest-checked netd programs selected by openavm_sockops.rs.
// All pointers visible to the interpreter refer to the private frame or its BPF stack.
#include <ubpf.h>
#include <errno.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

// The CP2A socket programs share a 128-byte sk_storage. Additional Guest
// map lookups use snapshots, never pointers to AppOS map memory.
struct create_maps {
    uint32_t ids[8];
    int32_t scope, migration, legacy;
    uint64_t lost;
    const void *creator;
    int32_t (*record)(const void *, uint64_t, uint64_t, uint64_t);
};
struct inputs {
    uint64_t netns, pid_tid, gid_uid, cookie;
    uint32_t storage_id, permission_id, family, type, protocol;
    uint32_t level, pid_map, netd_pid, state;
    struct create_maps *extra;
};
struct sock {
    uint32_t bound_dev_if, family, type, protocol;
    uint32_t reserved[14], state;
};
struct sockopt {
    struct sock *sk;
    uint8_t *value, *end;
    int32_t level, name, length, retval;
};
struct frame {
    union { struct sock create; struct sockopt get; } ctx;
    struct sock sk;
    uint64_t value;
    uint64_t storage[24];
    uint64_t permission[128];
    uint32_t pid_entry;
    uint8_t scope, migration, legacy;
    uint64_t lost;
    struct inputs input;
    int error;
    bool create, stored, has_permission, local_set;
    uint64_t stack[64];
};
_Static_assert(sizeof(struct sockopt) == 40, "64-bit bpf_sockopt layout");
_Static_assert(offsetof(struct sock, state) == 72, "bpf_sock state field");
_Static_assert(sizeof(struct inputs) == 80 && offsetof(struct inputs, extra) == 72, "Rust socket ABI");
_Static_assert(sizeof(struct create_maps) == 72 && offsetof(struct create_maps, lost) == 48, "Guest maps ABI");
_Static_assert(UBPF_EBPF_LOCAL_FUNCTION_STACK_SIZE + sizeof(uint32_t) <= 512, "netd local key");

static bool valid(unsigned id, const struct ubpf_vm *vm) {
    (void)vm;
    switch (id) {
    case 1: case 2: case 14: case 15: case 46: case 107: case 122: case 187: return true;
    // Referenced only by unrelated SOL_SOCKET options. Dispatch rejects them.
    case 131: case 132: return true;
    default: return false;
    }
}

static uint64_t helper(uint64_t a, uint64_t b, uint64_t c, uint64_t d, uint64_t e,
                       unsigned id, void *cookie) {
    (void)e;
    struct frame *f = cookie;
    const struct inputs *in = &f->input;
    const struct create_maps *extra = in->extra;
    const uintptr_t ctx = (uintptr_t)&f->ctx;
    const uint8_t *end = (const uint8_t *)f->stack + sizeof(f->stack);
    switch (id) {
    case 1: { // map_lookup_elem, caller's permission chunk or Guest netd PID
        // netd@funcs.o looks up the PID inside setsockopt_tcp_android_l4s.
        // Accept only that exact key slot in its uBPF local stack frame.
        if (f->local_set) end -= UBPF_EBPF_LOCAL_FUNCTION_STACK_SIZE;
        if (extra) {
            // Validate the key address before reading from the uBPF stack.
            if (b != (uintptr_t)(end - 4) && b != (uintptr_t)(end - 16) &&
                b != (uintptr_t)(end - 32) && b != (uintptr_t)(end - 36)) break;
        } else if (b != (uintptr_t)(end - sizeof(uint32_t))) break;
        uint32_t key;
        memcpy(&key, (const void *)(uintptr_t)b, sizeof(key));
        if (!f->create) {
            if (a != in->pid_map || key || in->level != 6) break;
            return in->netd_pid ? (uintptr_t)&f->pid_entry : 0;
        }
        if (extra) {
            const uint32_t uid = (uint32_t)in->gid_uid;
            if (a == extra->ids[1] && key == uid)
                return extra->scope < 0 ? 0 : (uintptr_t)&f->scope;
            if (a == extra->ids[4] && key == 0) return (uintptr_t)&f->lost;
            if (a == extra->ids[5] && key == 0)
                return extra->migration < 0 ? 0 : (uintptr_t)&f->migration;
            if (a == extra->ids[7] && key == uid % 100000)
                return extra->legacy < 0 ? 0 : (uintptr_t)&f->legacy;
        }
        if (a != in->permission_id || key != (uint32_t)in->gid_uid / 1152) break;
        return f->has_permission ? (uintptr_t)f->permission : 0;
    }
    case 2: { // map_update_elem for the per-socket creator record
        if (!extra || a != extra->ids[3] || b != (uintptr_t)(end - 16) ||
            c != (uintptr_t)(end - 32) || d || !extra->record) break;
        uint64_t key, value[2];
        memcpy(&key, end - 16, sizeof(key));
        memcpy(value, end - 32, sizeof(value));
        if (!key || key != in->cookie) break;
        return (uint64_t)(int64_t)extra->record(extra->creator, key, value[0], value[1]);
    }
    case 14: return in->pid_tid;
    case 15: return in->gid_uid;
    case 46:
        if (f->create && a == ctx) return in->cookie;
        break;
    case 107: // sk_storage_get
        if (extra && a == extra->ids[2] && b == ctx && !c && d == 1)
            return (uintptr_t)&f->storage[16];
        if (a != in->storage_id || c || d != (uint64_t)f->create ||
            b != (f->create ? ctx : (uintptr_t)&f->sk)) break;
        if (f->create) f->stored = true;
        return f->stored ? (uintptr_t)f->storage : 0;
    case 122:
        if (!a || a == ctx) return in->netns;
        break;
    case 187: // set_retval
        if (!f->create && (int32_t)a < 0 && (int32_t)a >= -4095) {
            f->error = -(int32_t)a;
            return 0;
        }
        break;
    }
    f->error = EOPNOTSUPP;
    return 0;
}

int openavm_ubpf_socket(const uint8_t *code, uint32_t size, const struct inputs *in,
                        const uint8_t *permissions, uint64_t *storage, uint64_t *out, int32_t len) {
    struct frame f = {0};
    f.input = *in;
    f.sk = (struct sock){0, in->family, in->type, in->protocol};
    f.sk.state = in->state;
    f.create = !out;
    f.local_set = size == 1592;
    const bool setting = size == 1632 || size == 536 || f.local_set;
    const int width = in->level == 6 ? 1 : 8;
    if (f.create) {
        if (!storage || (in->extra ? size != 1200 : (size != 576 && size != 544))) return EINVAL;
        f.ctx.create = f.sk;
        if (in->extra) {
            f.scope = (uint8_t)in->extra->scope;
            f.migration = (uint8_t)in->extra->migration;
            f.legacy = (uint8_t)in->extra->legacy;
        }
        f.has_permission = permissions != NULL;
        if (permissions) memcpy(f.permission, permissions, sizeof(f.permission));
    } else {
        if (in->extra || len < 0 ||
            (setting ? in->level != 6 : (size != 864 && size != 752 && size != 640))) return EINVAL;
        if (in->level != 1 && (in->level != 6 || in->type != 1 || in->protocol != 6))
            return ENOPROTOOPT;
        if (setting) f.value = *out;
        f.pid_entry = in->netd_pid;
        f.stored = storage != NULL;
        if (storage) memcpy(f.storage, storage, sizeof(f.storage));
        uint8_t *buf = (uint8_t *)&f.value;
        f.ctx.get = (struct sockopt){&f.sk, buf, buf + (len < width ? len : width),
                                     (int32_t)in->level, 0x0ad01d01, len, setting ? 0 : -ENOPROTOOPT};
    }
    struct ubpf_vm *vm = ubpf_create();
    if (!vm) return ENOMEM;
    char *message = NULL;
    uint64_t allow = 0;
    int failed = ubpf_register_external_dispatcher(vm, helper, valid) ||
                 ubpf_set_instruction_limit(vm, 256, NULL) ||
                 ubpf_load(vm, code, size, &message) ||
                 ubpf_exec_ex(vm, &f, offsetof(struct frame, input), &allow,
                              (uint8_t *)f.stack, sizeof(f.stack));
    free(message);
    ubpf_destroy(vm);
    if (failed) return EIO;
    if (f.error) return f.error;
    if (in->extra) in->extra->lost = f.lost;
    if (allow != 1) return EPERM;
    if (!storage || !f.stored) return EIO;
    if (setting) {
        if (f.ctx.get.length != -1 || len < 1) return EIO;
    } else if (!f.create) {
        if (f.ctx.get.retval != 0 || f.ctx.get.length != width || len < width) return EIO;
        *out = f.value;
    }
    memcpy(storage, f.storage, sizeof(f.storage));
    return 0;
}
