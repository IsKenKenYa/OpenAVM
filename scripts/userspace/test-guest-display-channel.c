/* SPDX-License-Identifier: AGPL-3.0-only */
/* Deterministic FD reuse and failed transfer tests on non-Linux hosts. */
#include <assert.h>
#include <errno.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>

typedef int CPU;
typedef int pid_t;
typedef unsigned socklen_t;
struct sockaddr { int family; };
struct sockaddr_un { short sun_family; char sun_path[108]; };
struct ucred { int pid, uid; };
struct stat { int st_mode, st_uid; };
enum { AF_UNIX = 1, SOCK_SEQPACKET = 5, SOCK_CLOEXEC = 0x80000,
       SOL_SOCKET = 1, SO_TYPE = 3, SO_PEERCRED = 17, SO_COOKIE = 57,
       F_GETFD = 1, F_GETFL = 3, F_DUPFD_CLOEXEC = 1030, FD_CLOEXEC = 1,
       O_ACCMODE = 3, O_RDWR = 2, O_NONBLOCK = 0x800 };
#define S_ISSOCK(mode) ((mode) == 1)
#define pthread_mutex_t int
#define PTHREAD_MUTEX_INITIALIZER 0
static int depth, current = 101, thread = 111, denied, next = 80;
static void pthread_mutex_lock(int *lock) { assert(!depth && !*lock); *lock = 1; }
static void pthread_mutex_unlock(int *lock) { assert(!depth && *lock); *lock = 0; }
static void fdwin_enter(void) { assert(!depth); depth = 1; }
static void fdwin_leave(void) { assert(depth); depth = 0; }
static int fdheld_add(int fd) { assert(depth && fd >= 80); return fd; }
static int getpid(void) { return current; }
static int gettid(void) { return thread; }
static int geteuid(void) { return 11031; }
static int avm_is_surfaceflinger(void) { return current == 101; }
static int surfaceflinger_identity(void) { return avm_is_surfaceflinger() && denied != 1; }
static int avm_is_system_server(void) { return current == 202; }
static int avm_policy_permits(const char *s, const char *t, const char *kind, const char *op) {
    assert(!depth && s && t && kind && op);
    return denied == 2;
}
static struct file {
    uint64_t cookie;
    int cloexec, nonblock, type, named;
} files[128];
static int fstat(int fd, struct stat *st) {
    *st = (struct stat){1, geteuid()};
    return files[fd].cookie ? 0 : -1;
}
static int fcntl(int fd, int op, ...) {
    if (op == F_GETFD) return files[fd].cloexec;
    if (op == F_GETFL) return O_RDWR | files[fd].nonblock;
    assert(depth && op == F_DUPFD_CLOEXEC && next < 128);
    files[next] = files[fd];
    files[next].cloexec = 1;
    return next++;
}
static int getsockopt(int fd, int level, int opt, void *buf, socklen_t *n) {
    assert(level == SOL_SOCKET && n);
    if (opt == SO_COOKIE) *(uint64_t *)buf = files[fd].cookie;
    else if (opt == SO_PEERCRED) *(struct ucred *)buf = (struct ucred){101, geteuid()};
    else { assert(opt == SO_TYPE); *(int *)buf = files[fd].type; }
    return 0;
}
static int getsockname(int fd, struct sockaddr *addr, socklen_t *n) {
    *n = offsetof(struct sockaddr_un, sun_path) + files[fd].named;
    ((struct sockaddr_un *)addr)->sun_family = AF_UNIX;
    return 0;
}
#define getpeername getsockname
static int close(int fd) { assert(files[fd].cookie); files[fd].cookie = 0; return 0; }
static int fd_within_limit(CPU *cpu, int fd) {
    if (fd < *cpu) return 1;
    close(fd);
    return 0;
}
#define AVM_DISPLAY_TEST
#define AVM_DISPLAY_IMPLEMENTATION
#include "guest-display-channel.h"

int main(void) {
    const int type = SOCK_SEQPACKET | SOCK_CLOEXEC;
    int sv[2] = {3, 4}, other[2] = {5, 6};
    uint64_t pair = 0;
    for (int i = 3; i <= 6; ++i) files[i] = (struct file){1000u + i, 1, 0, SOCK_SEQPACKET, 0};
    assert(!avm_display_pair(AF_UNIX, SOCK_SEQPACKET, 0, sv));
    assert(avm_display_take(3, 0, &pair) < 0);
    denied = 1;
    assert(avm_display_pair(AF_UNIX, type, 0, sv) == -EACCES);
    denied = 2;
    assert(avm_display_pair(AF_UNIX, type, 0, sv) == -EACCES);
    denied = 0;
    files[3].named = 1;
    assert(avm_display_pair(AF_UNIX, type, 0, sv) == -EBADF);
    files[3].named = 0;
    assert(!avm_display_pair(AF_UNIX, type, 0, sv));
    assert(!avm_display_pair(AF_UNIX, type, 0, other));
    assert(avm_display_take(3, 0, &pair) < 0 && !pair);
    for (int i = 3; i <= 6; ++i) files[i].nonblock = O_NONBLOCK;
    files[7] = files[4];
    files[7].cloexec = 0;
    assert(!avm_display_dup(4, 7));
    files[8] = files[3];
    files[9] = files[4];
    assert(!avm_display_dup(3, 8) && !avm_display_dup(7, 9));
    avm_display_close(3);
    avm_display_close(7);
    assert(avm_display_take(3, 0, &pair) < 0 && avm_display_take(9, 0, &pair) < 0);
    files[8].cookie++;
    assert(avm_display_take(8, 0, &pair) < 0 && !pair);
    files[8].cookie--;
    int rx = avm_display_take(8, 0, &pair);
    assert(rx >= 80 && pair && !avm_display_shared(rx));
    assert(avm_display_take(6, 1, &pair) < 0);
    int tx = avm_display_take(9, 1, &pair);
    assert(tx > rx && !pair && avm_display_take(8, 0, &pair) < 0);
    pair = files[4].cookie;
    assert(avm_display_take(4, 1, &pair) < 0);
    current = 202;
    CPU cpu = 128;
    assert(avm_display_shared(rx) && avm_display_shared(tx));
    files[10] = files[rx];
    denied = 2;
    assert(avm_display_install(&cpu, 10, 0) == -EACCES && !files[10].cookie);
    denied = 0;
    assert(avm_display_install(&cpu, rx, 0) == rx);
    assert(avm_display_install(&cpu, tx, 1) == tx);
    files[11] = files[rx];
    assert(!avm_display_dup(rx, 11) && avm_display_revoke(11, 0) < 0);
    ++thread;
    assert(avm_display_revoke(rx, 0) < 0);
    --thread;
    assert(avm_display_revoke(rx, 1) < 0);
    assert(!avm_display_revoke(rx, 0) && !files[rx].cookie);
    files[tx].cookie++;
    assert(avm_display_revoke(tx, 1) < 0 && files[tx].cookie);
    avm_display_close(tx);
    assert(!depth && !display_lock);
    puts("Guest BitTube pair, dup, ownership and rollback checks passed");
    return 0;
}
