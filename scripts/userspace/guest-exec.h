/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_EXEC_H
#define OPENAVM_GUEST_EXEC_H
#include "sys.h"

int avm_init_identity(const char *rootfs, int authorized);
int avm_manager_identity(const char *rootfs);
const char *avm_current_context(void);
int avm_allow_manager(void);
int avm_data_label_init(void);
int avm_zygote_socket_init(void);
int avm_keystore_binder(const struct stat *st);
int avm_keystore_context_file(const char *path, const struct stat *st);
int avm_keystore_hwbinder(const struct stat *st);
int avm_is_hwbinder_node(const struct stat *st);
int avm_keymint_binder(const struct stat *st);
int avm_suspend_preparing(void);
int avm_suspend_binder(const struct stat *st);
int avm_allocator_preparing(void);
int avm_is_allocator(void);
int avm_allocator_binder(const struct stat *st);
int avm_composer_preparing(void);
int avm_is_composer(void);
int avm_composer_binder(const struct stat *st);
int avm_composer_uevent(void);
int avm_check_gpu_label(int root, const struct stat *st);
/* The original mapper and private allocator V2 dependency were both pinned.
 * This alone does not imply the Guest loaded or initialized the mapper. */
int avm_has_mapper(void);
#define AVM_VENDOR_SERVICE_CONTEXTS "/vendor/etc/selinux/vendor_service_contexts"
int avm_surfaceflinger_preparing(void);
int avm_is_surfaceflinger(void);
int avm_surfaceflinger_binder(const struct stat *st);
int avm_surfaceflinger_hwbinder(const struct stat *st);
int avm_odsign_binder(const struct stat *st);
int avm_snapshotde_binder(const struct stat *st);
int avm_start_fork_budget(void);
/* Positive grants one fork, zero stops the diagnostic, negative is Guest errno. */
int avm_take_fork(CPU *c, u64 flags, u64 stack, u64 ptid, u64 tls, u64 ctid);
void avm_child_forked(pid_t parent);
void avm_zygote_unshared(struct BindTab *source);
int avm_server_child(void);
int avm_is_system_server(void);
int avm_server_binder(const struct stat *st);
int avm_server_hwbinder(const struct stat *st);
int avm_service_input(const char *path, const struct stat *st);
void avm_server_event(const char *event);
int avm_is_binder_node(const struct stat *st);
int avm_init_tree(void);
int avm_attr_open(CPU *cpu, u64 address, int flags, int *out);
int avm_attr_is_exec(int fd);
int avm_attr_write(CPU *cpu, u64 address, u64 len);
void avm_attr_close(int fd);
int avm_check_exec(const char *path, char **argv, const struct stat *st);
int avm_secure_exec(void);
void avm_commit_exec(void);
void avm_trace_transition(const char *context);
int avm_is_ueventd(void);
int avm_is_apexd_snapshotde(void);
int avm_uevent_prepare(const char *root);
int avm_uevent_receiver(int fd);
int avm_uevent_socket(CPU *c, int type);
int avm_uevent_setbuf(CPU *c, int fd, int opt, u64 addr, int len);
int avm_uevent_getbuf(CPU *c, int fd, u64 addr, u64 size_addr, int len);
int avm_uevent_bind(CPU *c, u64 addr, u64 len);
void avm_uevent_close(int fd);
int avm_uevent_write(CPU *c, int fd, u64 buf, u64 len, int *out);
void avm_uevent_source(int fd, struct sockaddr_storage *ss, socklen_t *len, ssize_t size);
void avm_uevent_received(int fd, ssize_t size);

#endif
