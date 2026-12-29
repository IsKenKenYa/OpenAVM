/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_BINDER_H
#define OPENAVM_BINDER_H

#include <stdint.h>
#include "sys.h"

int avm_drm_allocator_start(const char *rootfs);
int avm_drm_mapper_start(const char *rootfs);
int avm_drm_composer_start(const char *rootfs);
int avm_drm_open(int fd, const char *path);
void avm_drm_close(int fd);
int avm_drm_dup(int oldfd, int newfd);
int avm_drm_ioctl(CPU *cpu, int fd, u32 cmd, u64 arg, int *result);
/* A positive result gives mmap a temporary held fd to close after mapping. */
int avm_drm_map(u64 *fd, u64 *offset, u64 size, int prot, int flags);
int avm_drm_exportable(int fd);
int avm_drm_install(CPU *cpu, int fd);
int avm_drm_revoke(int fd);
/* Caller holds no fd window or DRM lock. Registration leaves ownership
 * with the caller. Take returns a held copy (release with fdheld_close).
 * Install consumes one unheld SCM_RIGHTS fd, including on failure. */
int avm_drm_register_metadata(int fd);
int avm_drm_shared_buffer(int fd, unsigned index, uint64_t size);
int avm_drm_take_buffer(int fd, unsigned index, uint64_t size);
int avm_drm_install_buffer(CPU *cpu, int fd, unsigned index, uint64_t size);
int avm_drm_revoke_buffer(int fd, unsigned index, uint64_t size);

int avm_guest_loop_start(const char *rootfs);
void avm_guest_loop_claim(void);
int avm_binder_services_prepare(void);
int avm_binder_service_commit(int role);
/* Only the committed Composer child, before its first Binder connection. */
int avm_wait_allocator_publication(void);
int avm_guest_loop_mount(CPU *cpu, const char *source, const char *target, const char *fstype,
                         unsigned long flags, const char *data);
int avm_guest_loop_attach(int fd, const char *path);
int avm_guest_loop_check(const char *path);
void avm_guest_loop_close(int fd);
int avm_guest_loop_dup(int fd);
int avm_guest_loop_ioctl(CPU *cpu, int fd, u32 command, u64 arg, int *result);

int avm_binder_check(CPU *cpu, const PathPin *pin, int flags, struct stat *node);
int avm_binder_open(CPU *cpu, int fd, const struct stat *node);
int avm_binder_dup(int oldfd, int newfd);
void avm_binder_close(int fd);
int64_t avm_binder_handle(int fd);
u64 avm_binder_ioctl(CPU *cpu, int64_t handle, u32 cmd, u64 arg);
u64 avm_binder_mmap(CPU *cpu, int64_t handle, u64 hint, u64 size,
                    u64 prot, u64 flags, u64 offset);

#endif
