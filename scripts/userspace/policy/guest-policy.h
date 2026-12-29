/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_POLICY_H
#define OPENAVM_GUEST_POLICY_H
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Pass host-owned, NUL-terminated strings (max 4096 bytes) only. Never pass
 * a Guest virtual address. Output buffers must be writable, aligned and
 * disjoint from other arguments. Every negative return is a failure.
 * Errors: -EINVAL for unknown/invalid inputs or no policy, -EACCES for a
 * denied permission, -EBUSY for reload, -ERANGE for a short output buffer.
 */

/* Load trusted bytes before threads/forks. Returns 0 on success. Caller can
 * release data after return. The validated policy is immutable until exit. */
int avm_policy_load(const void *data, size_t len);
int avm_policy_version(void);
int avm_policy_mls(void);

/* Only return value 0 is a valid context / granted permission. */
int avm_policy_valid(const char *context);
int avm_policy_permits(const char *src, const char *dst, const char *kind, const char *perm);

/* One-based identifiers from this policy. A permission ID is not a mask. */
int avm_policy_class(const char *kind);
int avm_policy_perm(const char *kind, const char *perm);
/* Returns 0 and a NUL-terminated permission name, including common ones. */
int avm_policy_perm_name(const char *kind, int id, char *out, size_t cap);

/* Returns 0 for a valid decision, including a zero allowed mask. The caller
 * must check requested bits against allowed. All outputs zero on failure. */
int avm_policy_access(const char *src, const char *dst, int class_id,
                      uint32_t *allowed, uint32_t *auditallow, uint32_t *auditdeny);

/* Nameless context calculation only. Output includes trailing NUL on success.
 * Does not authorize the transition, file execution, or entry point. */
int avm_policy_create(const char *src, const char *dst, const char *kind,
                      char *out, size_t cap);
int avm_policy_create_id(const char *src, const char *dst, int class_id,
                         char *out, size_t cap);

#ifdef __cplusplus
}
#endif
#endif
