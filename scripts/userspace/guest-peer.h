/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_PEER_H
#define OPENAVM_GUEST_PEER_H

#include "sys.h"

int avm_peer_start(void);
void avm_peer_forked(void);
void avm_peer_commit(const char *context);
/* Guest system_server only, after its final domain and Binder commit. */
int avm_peer_server_commit(void);
int avm_peer_parent(int pid);
void avm_peer_reaped(int pid);
int avm_peer_enabled(void);
int avm_peer_get(CPU *cpu, int fd, int option, u64 value, u64 length, unsigned capacity);

#endif
