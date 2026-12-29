/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_BINDER_STATUS_H
#define OPENAVM_BINDER_STATUS_H
#include <stdint.h>
#include <stddef.h>

/* AOSP frameworks/native/libs/binder/Status.cpp, readFromParcel. This
 * observer reads scalar fields only. Never copy the exception message,
 * remote stack trace, noted AppOps metadata or a method's return value.
 * The caller excludes transport errors and transactions with objects. */
typedef int32_t (*avm_status_read)(void *, uint64_t, uint8_t *, size_t);

static inline int avm_service_error(void *opaque, avm_status_read read_scalar,
                                    uint64_t base, uint64_t size, int32_t *error) {
    enum { SERVICE_SPECIFIC = -8, NOTED_APPOPS = -127 };
    if (!base || size < 16 || size > (4u << 20) || size % 4 || base > UINT64_MAX - size)
        return 0;
    int32_t ex, len, stack, code;
    uint64_t at = 4;
    if (read_scalar(opaque, base, (uint8_t *)&ex, 4)) return 0;
    if (ex == NOTED_APPOPS) {
        // Non-empty header sizes include their own size word.
        int32_t header;
        if (read_scalar(opaque, base + at, (uint8_t *)&header, 4) ||
            header < 4 || header % 4 || (uint64_t)header > size - at - 4) return 0;
        at += header;
        if (read_scalar(opaque, base + at, (uint8_t *)&ex, 4)) return 0;
        at += 4;
    }
    if (ex != SERVICE_SPECIFIC || size - at < 12 ||
        read_scalar(opaque, base + at, (uint8_t *)&len, 4) || len < -1) return 0;
    at += 4;
    if (len >= 0) {
        uint64_t bytes = ((uint64_t)len + 1) * 2;
        uint64_t padded = (bytes + 3) & ~UINT64_C(3);
        uint16_t end;
        if (padded > size - at - 8 ||
            read_scalar(opaque, base + at + bytes - 2, (uint8_t *)&end, 2) || end) return 0;
        at += padded;
    }
    if (read_scalar(opaque, base + at, (uint8_t *)&stack, 4) ||
        stack < 0 || stack % 4) return 0;
    at += stack ? (uint64_t)stack : 4;
    // Native EX_SERVICE_SPECIFIC terminates with exactly one signed int32.
    if (at != size - 4 || read_scalar(opaque, base + at, (uint8_t *)&code, 4)) return 0;
    *error = code;
    return 1;
}
#endif
