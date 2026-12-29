// SPDX-License-Identifier: AGPL-3.0-only
// Compile Guest programs into ordinary data. Never invoke the generated code,
// map an executable page, use ubpf_compile or issue a host bpf syscall.
#include <ubpf.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

// This import reads only the trusted linear packet provided by the runtime.
// No Guest address is dereferenced. A packet execution path is not enabled.
#include "packet-read.h"
static uint64_t dispatch(uint64_t a, uint64_t b, uint64_t c, uint64_t d, uint64_t e,
                           unsigned id, void *cookie) {
    (void)d; (void)e;
    if (id == 4096 && a == (uintptr_t)cookie) return packet_read(cookie, b, c);
    return (uint64_t)-ENOSYS;
}
static bool guest_helper(unsigned id, const struct ubpf_vm *vm) {
    (void)vm;
    return (id > 0 && id <= 209) || id == 4096;
}
int openavm_ubpf_translate(const uint8_t *program, uint32_t bytes, uint8_t *data, size_t *size) {
    struct ubpf_vm *vm = ubpf_create();
    if (!vm) return ENOMEM;
    char *message = NULL;
    int status = EINVAL;
    if (!ubpf_register_external_dispatcher(vm, dispatch, guest_helper) &&
        !ubpf_load(vm, program, bytes, &message) &&
        !ubpf_translate(vm, data, size, &message)) {
        status = 0;
    }
    if (message) {
        fprintf(stderr, "appos-kernel: ubpf: %.180s\n", message);
        free(message);
    }
    ubpf_destroy(vm);
    return status;
}
