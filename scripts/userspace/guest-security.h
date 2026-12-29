/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_SECURITY_H
#define OPENAVM_GUEST_SECURITY_H
#include "sys.h"

#define AVM_SELINUX "/sys/fs/selinux"
int avm_security_start(const char *rootfs, int manager);
int avm_security_loaded(void);
int avm_zygote_proc(const char *path);
void avm_zygote_file(int fd, const char *path);
int avm_security_open(CPU *c, u64 pathname, int flags, int *out);
int avm_security_query_fd(int fd);
int avm_security_write(CPU *c, int fd, u64 data, u64 len);
void avm_security_close(int fd);
int avm_socket_create(CPU *c, int domain, int type, int protocol, int *out);
int avm_socket_bind_check(int fd, const struct sockaddr_storage *ss, socklen_t len);
void avm_socket_bound(int fd, int endpoint);
int avm_socket_listen_check(int fd);
void avm_zfd_acquired(int fd);
void avm_zfd_closed(int fd);
int avm_server_fork_ready(CPU *c);
#ifdef OPENAVM_GUEST_LOOP
void avm_server_memory_init(void);
#endif
void avm_group_start(void);
int avm_group_member(void);
int avm_zfd_named(int fd);
int avm_zfd_sockname(int fd, struct sockaddr_storage *ss, socklen_t *len);
int avm_zfd_directory(int fd);
int avm_zygote_trace_context(void);
void avm_zygote_read(int fd, s64 count, u64 request);
int avm_zfd_seek(CPU *c, int fd, s64 offset, int whence, s64 *result);
int avm_zfd_dents(CPU *c, int fd, u64 dest, size_t len, s64 *result);
void avm_keystore_log(CPU *c, const GIovec *g);
void avm_keystore_signal(CPU *c, int sig, int code, u64 addr, u64 frame, u64 handler);
void avm_zygote_sigreturn(CPU *c, u64 frame, int restored);
void avm_zygote_exit(int status);
#endif
