/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_ZYGOTE_H
#define OPENAVM_GUEST_ZYGOTE_H
#include <stdio.h>
#include <string.h>

/* ART GetOsThreadStat(getpid()) uses the leader's own task path. Exact
 * decimal spelling only. The caller still checks the domain and flags. */
static inline int avm_zygote_leader_stat(const char *path, int pid) {
    if (!path || pid <= 0 || strncmp(path, "/proc/", 6)) return 0;
    char expected[64];
    int n = snprintf(expected, sizeof expected, "/proc/%d/task/%d/stat", pid, pid);
    return n > 0 && (size_t)n < sizeof expected && !strcmp(path, expected);
}
#endif
