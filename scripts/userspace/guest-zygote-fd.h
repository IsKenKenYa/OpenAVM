/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_ZYGOTE_FD_H
#define OPENAVM_GUEST_ZYGOTE_FD_H
#include <inttypes.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>

/* The caller separately checks that this descriptor belongs to the Guest.
 * Accept only the canonical spelling used by Zygote, with no proc aliases. */
static inline int avm_zygote_fd_number(const char *path) {
    static const char prefix[] = "/proc/self/fd/";
    if (!path || strncmp(path, prefix, sizeof prefix - 1)) return -1;
    const char *p = path + sizeof prefix - 1;
    if (!*p || (*p == '0' && p[1])) return -1;
    uint32_t fd = 0;
    for (; *p; ++p) {
        if (*p < '0' || *p > '9') return -1;
        uint32_t digit = (uint32_t)(*p - '0');
        if (fd > (INT32_MAX - digit) / 10u) return -1;
        fd = fd * 10u + digit;
    }
    return (int)fd;
}

/* linux_dirent64 is little-endian on the ARM64 Guest. As in the runner's
 * getdents64, the name begins at byte 19. The cursor is the next FD to scan. */
static inline size_t avm_zygote_dirent(uint8_t *buffer, size_t available,
                                     uint32_t fd, uint64_t inode) {
    if (!buffer || fd > INT32_MAX) return 0;
    char name[11];
    int n = snprintf(name, sizeof name, "%" PRIu32, fd);
    if (n < 1 || (size_t)n >= sizeof name) return 0;
    size_t length = (19 + (size_t)n + 1 + 7) & ~(size_t)7;
    if (length > available) return 0;
    uint64_t next = (uint64_t)fd + 1;
    for (unsigned i = 0; i < 8; ++i) {
        buffer[i] = (uint8_t)(inode >> (8 * i));
        buffer[8 + i] = (uint8_t)(next >> (8 * i));
    }
    buffer[16] = (uint8_t)length;
    buffer[17] = 0; /* d_reclen is at most 32 */
    buffer[18] = 10; /* DT_LNK */
    memcpy(buffer + 19, name, (size_t)n);
    memset(buffer + 19 + n, 0, length - 19 - (size_t)n);
    return length;
}
#endif
