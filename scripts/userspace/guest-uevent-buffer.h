/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_UEVENT_BUFFER_H
#define OPENAVM_GUEST_UEVENT_BUFFER_H
#include <errno.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

/* The pinned HWC3 service requests all groups with kernel-assigned port.
 * Only this exact subscription is supported on its private endpoint. */
static inline int composer_subscription(uint16_t pad, uint32_t port, uint32_t groups) {
    return pad == 0 && port == 0 && groups == UINT32_MAX;
}

/* The pinned GSI requests 16 MiB. Linux doubles SO_RCVBUF for accounting.
 * This is a virtual high-water mark, never an allocation or a host sysctl. */
static inline int uevent_limit(int request) {
    if (request <= 0 || request > 16 * 1024 * 1024) return -EINVAL;
    return request < 1152 ? 2304 : request * 2;
}

static inline int uevent_budget_ok(int limit, unsigned sent, size_t packet) {
    return sent < 9 && limit > 0 && packet <= (size_t)limit / (sent + 1);
}
#endif
