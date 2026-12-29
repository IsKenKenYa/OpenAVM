/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_CAPS_H
#define OPENAVM_GUEST_CAPS_H
#include "guest-exec.h"
int avm_caps_get(CPU *cpu, int pid, u64 data, unsigned words);
int avm_caps_set(CPU *cpu, u64 header, u64 data);
int avm_caps_prctl(int op, u64 arg, u64 cap, u64 extra, u64 last, int *result);
void avm_caps_exec(void);
int avm_suspend_credentials(void);
int avm_suspend_caps_ready(void);
int avm_surfaceflinger_credentials(void);
int avm_surfaceflinger_caps_ready(void);
int avm_allocator_credentials(void);
int avm_allocator_caps_ready(void);
int avm_composer_credentials(void);
int avm_composer_caps_ready(void);
/* Fixed credentials after exec and virtual scheduling only. The two
 * vendor HALs share a group list but have independent launch checks. */
static inline int avm_graphics_service(void) {
    return avm_is_surfaceflinger() || avm_is_allocator() || avm_is_composer();
}
int avm_server_credentials(void);
int avm_server_groups_ok(const u32 *groups, int count);
int avm_server_ids_ok(int uid, u32 real, u32 effective, u32 saved);
int avm_server_priority(int set, int which, u32 tid, int value);
#endif
