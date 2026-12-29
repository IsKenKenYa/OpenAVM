/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_SOCKET_LABEL_H
#define OPENAVM_GUEST_SOCKET_LABEL_H
#include <stddef.h>
#include <string.h>
#include <errno.h>

#define ZYGOTE_DOMAIN "u:r:zygote:s0"
#define ZYGOTE_SOCKET "u:object_r:zygote_socket:s0"

/* Android's setprocattr writes strlen(context)+1, or zero bytes to reset.
 * Neither the requested domain nor a sockaddr may contain a second string. */
static inline int avm_socket_label_value(int fs, const char *text, size_t size) {
    if (!size) return 0;
    const char *expected = fs ? ZYGOTE_SOCKET : ZYGOTE_DOMAIN;
    size_t n = strlen(expected);
    if ((size != n && size != n + 1) || memcmp(text, expected, size)) return -EACCES;
    return 1;
}

static inline int avm_zygote_endpoint(const char *path, size_t size) {
    static const char *const allowed[] = {"/dev/socket/zygote", "/dev/socket/usap_pool_primary"};
    for (unsigned i = 0; i < sizeof allowed / sizeof allowed[0]; ++i) {
        size_t n = strlen(allowed[i]);
        if (size < n || memcmp(path, allowed[i], n)) continue;
        while (n < size && !path[n]) ++n;
        if (n == size) return (int)i;
    }
    return -EACCES;
}
#endif
