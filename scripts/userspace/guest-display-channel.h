/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_DISPLAY_CHANNEL_H
#define OPENAVM_GUEST_DISPLAY_CHANNEL_H

#include <stdint.h>
#ifndef AVM_DISPLAY_TEST
#include "sys.h"
#endif

/* These hooks never create a socket. The only possible source is the
 * existing socketpair syscall in the verified SurfaceFlinger process. */
int avm_display_pair(int domain, int type, int protocol, const int sv[2]);
int avm_display_dup(int oldfd, int newfd);
void avm_display_close(int fd);
/* TAKE returns a held copy. Start with a zero token, then use the same
 * token for the other end of that pair. INSTALL consumes fd on all paths.
 * REVOKE is for the receiving thread's pending Binder read only. */
int avm_display_take(int fd, unsigned index, uint64_t *pair);
int avm_display_shared(int fd);
int avm_display_install(CPU *cpu, int fd, unsigned index);
int avm_display_revoke(int fd, unsigned index);

#ifdef AVM_DISPLAY_IMPLEMENTATION
/* DP11.261030.003 BitTube moves the receive endpoint, duplicates the
 * send endpoint, then duplicates both into the Parcel. SO_COOKIE follows
 * the socket through dup and SCM_RIGHTS, unlike the reusable fd number. */
struct display_endpoint {
    int fd;
    unsigned index;
    uint64_t cookie, peer;
    pid_t receiver;
};
static struct display_endpoint display_slots[128];
static pthread_mutex_t display_lock = PTHREAD_MUTEX_INITIALIZER;
static _Atomic pid_t display_owner;

static uint64_t display_cookie(int fd) {
    uint64_t value;
    socklen_t len = sizeof value;
    return fd >= 3 && !getsockopt(fd, SOL_SOCKET, SO_COOKIE, &value, &len) &&
        len == sizeof value ? value : 0;
}

/* No Guest access, policy lookup or emulation locks here. The broker
 * rechecks this inside its fd window, independently of sender tracking. */
static uint64_t display_socket(int fd, int local, int transfer) {
    struct stat st;
    struct sockaddr_un addr;
    struct ucred cred;
    int type;
    socklen_t len = sizeof type;
    if (fd < 3 || fstat(fd, &st) || !S_ISSOCK(st.st_mode) || st.st_uid != geteuid() ||
        fcntl(fd, F_GETFD) != FD_CLOEXEC ||
        getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &len) || len != sizeof type ||
        type != SOCK_SEQPACKET) return 0;
    int flags = fcntl(fd, F_GETFL);
    if (flags < 0 || (flags & O_ACCMODE) != O_RDWR || (transfer && !(flags & O_NONBLOCK))) return 0;
    len = sizeof cred;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) || len != sizeof cred ||
        cred.pid <= 0 || cred.uid != geteuid() || (cred.pid == getpid()) != local) return 0;
    len = sizeof addr;
    if (getsockname(fd, (struct sockaddr *)&addr, &len) ||
        len != offsetof(struct sockaddr_un, sun_path) || addr.sun_family != AF_UNIX) return 0;
    len = sizeof addr;
    if (getpeername(fd, (struct sockaddr *)&addr, &len) ||
        len != offsetof(struct sockaddr_un, sun_path) || addr.sun_family != AF_UNIX) return 0;
    return display_cookie(fd);
}

int avm_display_shared(int fd) {
    return display_socket(fd, 0, 1) != 0;
}

/* Under display_lock. A zero fd denotes a free slot. */
static struct display_endpoint *display_find(int fd) {
    for (size_t i = 0; i < sizeof display_slots / sizeof *display_slots; ++i)
        if (display_slots[i].fd == fd) return &display_slots[i];
    return NULL;
}

static int display_track(struct display_endpoint ep) {
    struct display_endpoint *slot = display_find(ep.fd);
    if (!slot) slot = display_find(0);
    if (!slot) return -EMFILE;
    *slot = ep;
    display_owner = getpid();
    return 0;
}

static const char display_sf[] = "u:r:surfaceflinger:s0";
int avm_display_pair(int domain, int type, int protocol, const int sv[2]) {
    if (domain != AF_UNIX || type != (SOCK_SEQPACKET | SOCK_CLOEXEC) ||
        protocol || !avm_is_surfaceflinger()) return 0;
    if (!surfaceflinger_identity() ||
        avm_policy_permits(display_sf, display_sf, "unix_stream_socket", "create") ||
        avm_policy_permits(display_sf, display_sf, "unix_stream_socket", "read") ||
        avm_policy_permits(display_sf, display_sf, "unix_stream_socket", "write")) return -EACCES;
    uint64_t rx = display_socket(sv[0], 1, 0), tx = display_socket(sv[1], 1, 0);
    if (!rx || !tx || rx == tx) return -EBADF;
    pthread_mutex_lock(&display_lock);
    int err = display_track((struct display_endpoint){sv[0], 0, rx, tx, 0});
    if (!err) {
        err = display_track((struct display_endpoint){sv[1], 1, tx, rx, 0});
        if (err) *display_find(sv[0]) = (struct display_endpoint){0};
    }
    pthread_mutex_unlock(&display_lock);
    return err;
}

void avm_display_close(int fd) {
    if (fd < 3 || !display_owner || display_owner != getpid()) return;
    pthread_mutex_lock(&display_lock);
    struct display_endpoint *slot = display_find(fd);
    if (slot) *slot = (struct display_endpoint){0};
    pthread_mutex_unlock(&display_lock);
}

int avm_display_dup(int oldfd, int newfd) {
    if (oldfd < 3 || !display_owner || display_owner != getpid()) return 0;
    int err = 0;
    pthread_mutex_lock(&display_lock);
    struct display_endpoint *slot = display_find(oldfd);
    /* A received clone must never inherit rollback authority. Ordinary
     * dup is legal internally, but only the final CLOEXEC fd is eligible. */
    if (slot && !slot->receiver) {
        struct display_endpoint alias = *slot;
        alias.fd = newfd;
        err = display_cookie(newfd) == slot->cookie ? display_track(alias) : -EBADF;
    }
    pthread_mutex_unlock(&display_lock);
    return err;
}

int avm_display_take(int fd, unsigned index, uint64_t *pair) {
    if (fd < 3 || index > 1 || !pair || !surfaceflinger_identity() ||
        display_owner != getpid()) return -EACCES;
    int result = -EBADF;
    pthread_mutex_lock(&display_lock);
    struct display_endpoint *slot = display_find(fd);
    if (slot && !slot->receiver && slot->index == index &&
        *pair == (index ? slot->cookie : 0) && fcntl(fd, F_GETFD) == FD_CLOEXEC) {
        fdwin_enter();
        int copy = fcntl(fd, F_DUPFD_CLOEXEC, 3);
        if (copy < 0) result = -errno;
        else if (display_socket(copy, 1, 1) != slot->cookie) close(copy);
        else {
            result = fdheld_add(copy);
            *pair = index ? 0 : slot->peer;
            /* Consume this endpoint across all aliases. SF keeps its own
             * send end for actual events, without a second export grant. */
            uint64_t cookie = slot->cookie;
            for (size_t i = 0; i < sizeof display_slots / sizeof *display_slots; ++i)
                if (display_slots[i].cookie == cookie)
                    display_slots[i] = (struct display_endpoint){0};
        }
        fdwin_leave();
    }
    pthread_mutex_unlock(&display_lock);
    return result;
}

int avm_display_install(CPU *cpu, int fd, unsigned index) {
    static const char server[] = "u:r:system_server:s0";
    uint64_t cookie = display_socket(fd, 0, 1);
    if (!cookie || !cpu || index > 1 || !avm_is_system_server() ||
        avm_policy_permits(server, display_sf, "fd", "use") ||
        avm_policy_permits(server, display_sf, "unix_stream_socket", "read") ||
        avm_policy_permits(server, display_sf, "unix_stream_socket", "write")) {
        if (fd >= 0) close(fd);
        return -EACCES;
    }
    if (!fd_within_limit(cpu, fd)) return -EMFILE;
    pthread_mutex_lock(&display_lock);
    int err = display_track((struct display_endpoint){fd, index, cookie, 0, gettid()});
    pthread_mutex_unlock(&display_lock);
    if (err) close(fd);
    return err ? err : fd;
}

int avm_display_revoke(int fd, unsigned index) {
    if (fd < 3 || index > 1 || !avm_is_system_server() || display_owner != getpid()) return -EACCES;
    int result = -EBADF;
    pthread_mutex_lock(&display_lock);
    struct display_endpoint *slot = display_find(fd);
    if (slot && slot->receiver == gettid() && slot->index == index &&
        slot->cookie == display_cookie(fd)) {
        *slot = (struct display_endpoint){0};
        result = close(fd) ? -errno : 0;
    }
    pthread_mutex_unlock(&display_lock);
    return result;
}
#endif
#endif
