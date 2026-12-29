/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_MOUNT_WATCH_H
#define OPENAVM_MOUNT_WATCH_H
#include <signal.h>
#include <sys/epoll.h>
#include "sys.h"

int avm_is_mounts(struct Machine *m, int fd);
int avm_mount_watched(int fd);
void avm_mount_close(int fd);
void avm_mount_changed(void);
int avm_mount_ctl(int epfd, int op, int fd, const struct epoll_event *ev);
int avm_mount_wait(int epfd, struct epoll_event *events, int count, int ms, const sigset_t *mask);
#endif
