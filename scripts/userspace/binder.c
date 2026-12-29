/* SPDX-License-Identifier: AGPL-3.0-only */
/* arm64emu-user guest syscall adapter. No host Binder device or host ioctl. */
#include "openavm_binder.h"
#include "guest-exec.h"
#include <linux/android/binder.h>
#include <poll.h>
#include <stdio.h>
#include <sys/epoll.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>

/* ABI of scripts/userspace/binder/lib.rs. Memory callbacks are synchronous. */
extern int64_t openavm_binder_open(uint32_t, int32_t, int32_t, uint32_t);
extern int64_t openavm_hwbinder_open(uint32_t, int32_t, int32_t, uint32_t);
extern int64_t openavm_flinger_hwbinder_open(uint32_t, int32_t, int32_t, uint32_t);
extern int64_t openavm_server_hwbinder_open(uint32_t, int32_t, int32_t, uint32_t);
extern int64_t openavm_binder_subscribe(int64_t, int32_t (*)(int64_t, int32_t));
extern int64_t openavm_binder_close(int64_t);
extern int64_t openavm_binder_mmap(int64_t, uint64_t, uint64_t, int32_t);
extern int64_t openavm_binder_ioctl(int64_t, uint32_t, uint64_t, void *,
    int32_t (*)(void *, uint64_t, uint8_t *, size_t),
    int32_t (*)(void *, uint64_t, const uint8_t *, size_t));
SYSDEF(mmap);
static int32_t read_mem(void *, uint64_t, uint8_t *, size_t);
static int32_t write_mem(void *, uint64_t, const uint8_t *, size_t);
#include "binder-peer-channel.h"
static struct BinderFd *fds;
#include "binder-services.h"

static int hardware_node_allowed(const struct stat *node) {
    return (is_service(SERVICE_KEYSTORE) && avm_keystore_hwbinder(node)) ||
           (is_service(SERVICE_SYSTEM_SERVER) && avm_server_hwbinder(node)) ||
           (is_service(SERVICE_FLINGER) && avm_surfaceflinger_hwbinder(node));
}

/* Only a private, empty file in a pinned guest directory can name this device.
 * Check it before openat and check that the opened description still matches. */
int avm_binder_check(CPU *cpu, const PathPin *pin, int flags, struct stat *node) {
    const char *root = cpu->m->rootfs;
    size_t n = strlen(root);
    if (!cpu->m->no_dev || !cpu->m->no_proc || !pin->pinned || n <= 1 ||
        strncmp(pin->host, root, n))
        return -EACCES;
    int hw = !strcmp(pin->host + n, "/dev/hwbinder");
    if (!hw && strcmp(pin->host + n, "/dev/binder")) return -EACCES;
    if ((flags & O_ACCMODE) != O_RDWR || flags & (O_CREAT | O_TRUNC | O_PATH))
        return -EACCES;
    if (fstatat(pin->dfd, pin->name, node, AT_SYMLINK_NOFOLLOW) < 0) return -errno;
    if (!server_node_allowed(node)) return -EACCES;
    if (hw) return hardware_node_allowed(node) ? 0 : -EACCES;
    if (avm_is_hwbinder_node(node)) return -EACCES;
    if (is_service(SERVICE_KEYSTORE) && !avm_keystore_binder(node)) return -EACCES;
    if (is_service(SERVICE_KEYMINT) && !avm_keymint_binder(node)) return -EACCES;
    if (service_role == SERVICE_ODSIGN &&
        (!is_service(SERVICE_ODSIGN) || !avm_odsign_binder(node))) return -EACCES;
    if (service_role == SERVICE_SNAPSHOTDE &&
        (!is_service(SERVICE_SNAPSHOTDE) || !avm_snapshotde_binder(node))) return -EACCES;
    return S_ISREG(node->st_mode) && !node->st_size && node->st_nlink == 1 &&
           node->st_uid == geteuid() ? 0 : -ENODEV;
}

/* Reuse the emulator's recursive address-space lock. Never wait with it held.
 * The Guest listens to the actual AppOS PollLevel, not the regular placeholder.
 * A socketpair gives both endpoints a verifiable inode, unlike anon-inodes. */
typedef struct {
    int fd;
    dev_t dev;
    ino_t ino;
} PollFd;

typedef struct BinderFd {
    int fd;
    pid_t owner;
    dev_t dev;
    ino_t ino;
    int64_t handle;
    PollFd rx, tx;
    struct BinderFd *next;
    int hw;
} BinderFd;

/* Each HIDL client has its own managerless Guest Binder device. A stale
 * hwbinder handle must never fall back to a framework Binder operation. */
static int binder_domain(int64_t handle) {
    if (service_role == SERVICE_COMPOSER &&
        (!is_service(SERVICE_COMPOSER) || !avm_is_composer() || peer.owner != getpid())) return -EACCES;
    if (service_role == SERVICE_ALLOCATOR &&
        (!is_service(SERVICE_ALLOCATOR) || !avm_is_allocator() || peer.owner != getpid())) return -EACCES;
    if (service_role == SERVICE_SUSPEND &&
        (!is_service(SERVICE_SUSPEND) || peer.owner != getpid())) return -EACCES;
    if (service_role == SERVICE_SYSTEM_SERVER &&
        (!is_service(SERVICE_SYSTEM_SERVER) || !server_identity() || peer.owner != getpid()))
        return -EACCES;
    as_lock();
    BinderFd *b = fds;
    while (b && b->handle != handle) b = b->next;
    int hw = b && b->owner == getpid() ? b->hw : -EBADF;
    as_unlock();
    // The HIDL thread pool is configured before connecting to servicemanager.
    if (service_role == SERVICE_FLINGER &&
        (!is_service(SERVICE_FLINGER) || !avm_is_surfaceflinger() ||
         (!hw && peer.owner != getpid()))) return -EACCES;
    return hw;
}

static int matches(int fd, dev_t dev, ino_t ino) {
    struct stat st;
    return fstat(fd, &st) == 0 && S_ISREG(st.st_mode) &&
           st.st_dev == dev && st.st_ino == ino;
}

static BinderFd *lookup(int fd) {
    for (BinderFd *b = fds; b; b = b->next)
        if (b->fd == fd && matches(fd, b->dev, b->ino)) return b;
    return NULL;
}

static int poll_live(PollFd end) {
    struct stat st;
    return end.fd >= 0 && fstat(end.fd, &st) == 0 && S_ISSOCK(st.st_mode) &&
        st.st_dev == end.dev && st.st_ino == end.ino;
}

static void close_poll(BinderFd *b) {
    if (poll_live(b->rx)) fdheld_close(b->rx.fd);
    if (poll_live(b->tx)) fdheld_close(b->tx.fd);
}

static int new_poll(BinderFd *b) {
    int sv[2], ret = 0;
    struct stat rx, tx;
    fdwin_enter();
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, sv) < 0) {
        ret = -errno;
    } else if (fstat(sv[0], &rx) || fstat(sv[1], &tx)) {
        ret = -errno;
        close(sv[0]);
        close(sv[1]);
    } else {
        b->rx = (PollFd){fdheld_add(sv[0]), rx.st_dev, rx.st_ino};
        b->tx = (PollFd){fdheld_add(sv[1]), tx.st_dev, tx.st_ino};
    }
    fdwin_leave();
    return ret;
}

static void binder_event(int64_t handle, const char *event) {
    int fd = openavm_trace_fd();
    if (fd >= 0)
        dprintf(fd, "OPENAVM_BINDER pid=%d handle=%lld event=%s\n",
                getpid(), (long long)handle, event);
}

/* Called synchronously from Rust, with as_lock already held. No Guest data
 * passes through these sockets. An unread byte represents pending work. */
static BinderFd *by_handle(int64_t handle) {
    BinderFd *b = fds;
    while (b && b->handle != handle) b = b->next;
    if (!b || b->owner != getpid() || !poll_live(b->rx) || !poll_live(b->tx)) return NULL;
    return b;
}

static int32_t binder_notify(int64_t handle, int32_t action) {
    BinderFd *b = by_handle(handle);
    if (!b) return -EBADF;
    if (action == 2) {
        binder_event(handle, "looper");
        return 0;
    }
    if (action != 0 && action != 1) return -EINVAL;
    char byte = 1;
    ssize_t n;
    do n = recv(b->rx.fd, &byte, 1, MSG_DONTWAIT | (action ? MSG_PEEK : 0));
    while (n < 0 && errno == EINTR);
    if (n == 1 || (!action && n < 0 && errno == EAGAIN)) return 0;
    if (n >= 0 || errno != EAGAIN) return -EIO;
    do n = send(b->tx.fd, &byte, 1, MSG_DONTWAIT | MSG_NOSIGNAL);
    while (n < 0 && errno == EINTR);
    return n == 1 ? 0 : -EIO;
}

int avm_binder_poll_ctl(int epfd, int op, int fd, struct epoll_event *ev) {
    as_lock();
    BinderFd *b = lookup(fd);
    int ret = -EBADF;
    if (b && b->owner == getpid() && poll_live(b->rx) && poll_live(b->tx)) {
        if (op != EPOLL_CTL_DEL && (!ev || !(ev->events & EPOLLIN) || (ev->events & EPOLLOUT)))
            ret = -EOPNOTSUPP;
        else {
            ret = epoll_ctl(epfd, op, b->rx.fd, ev) < 0 ? -errno : 0;
            if (!ret && op == EPOLL_CTL_ADD) {
                binder_event(b->handle, "poll_add");
                if (is_service(SERVICE_MANAGER) && manager_listener < 0) {
                    ret = serve_services();
                    service_log("listen", ret);
                }
            }
        }
    }
    as_unlock();
    return ret;
}

int avm_binder_open(CPU *cpu, int fd, const struct stat *node) {
    if (!matches(fd, node->st_dev, node->st_ino)) return -ENODEV;
    if (!server_node_allowed(node)) return -EACCES;
    if (service_role == SERVICE_ODSIGN &&
        (!is_service(SERVICE_ODSIGN) || !avm_odsign_binder(node))) return -EACCES;
    if (service_role == SERVICE_SNAPSHOTDE &&
        (!is_service(SERVICE_SNAPSHOTDE) || !avm_snapshotde_binder(node))) return -EACCES;
    int hw = avm_is_hwbinder_node(node);
    if (hw && !hardware_node_allowed(node)) return -EACCES;
    BinderFd *b = malloc(sizeof *b);
    if (!b) return -ENOMEM;
    pid_t pid = getpid();
    u32 uid = cpu->m->fake_id ? cred_euid(cpu->m) : geteuid();
    as_lock();
    if (!hw && is_service_client()) {
        int rc = uid == client_uid[service_role] ? connect_manager() : -EACCES;
        service_log("connect", rc);
        if (rc) { as_unlock(); free(b); return rc; }
    }
    int64_t handle = hw && is_service(SERVICE_SYSTEM_SERVER)
        ? openavm_server_hwbinder_open(GUEST_PAGE_SIZE, pid, g_tls.tid, uid)
        : hw && is_service(SERVICE_FLINGER)
        ? openavm_flinger_hwbinder_open(GUEST_PAGE_SIZE, pid, g_tls.tid, uid)
        : hw ? openavm_hwbinder_open(GUEST_PAGE_SIZE, pid, g_tls.tid, uid)
        : is_service(SERVICE_MANAGER)
        ? openavm_binder_service_open(GUEST_PAGE_SIZE, pid, g_tls.tid, uid, SERVICE_MANAGER)
        : openavm_binder_open(GUEST_PAGE_SIZE, pid, g_tls.tid, uid);
    if (handle > 0) {
        *b = (BinderFd){fd, pid, node->st_dev, node->st_ino, handle, {.fd=-1}, {.fd=-1}, fds, hw};
        if (hw || !peer.owner) {
            int r = new_poll(b);
            if (!r) r = (int)openavm_binder_subscribe(handle, binder_notify);
            if (r) {
                if (openavm_binder_close(handle) < 0)
                    fprintf(stderr, "OpenAVM: guest Binder rollback failed for fd %d\n", fd);
                close_poll(b);
                free(b);
                as_unlock();
                return r;
            }
        }
        fds = b;
    } else {
        free(b);
    }
    as_unlock();
    if (hw && (is_service(SERVICE_FLINGER) || is_service(SERVICE_SYSTEM_SERVER)))
        service_log("hw_open", handle > 0 ? 0 : handle < 0 ? handle : -EIO);
    return handle > 0 ? 0 : handle < 0 ? (int)handle : -EIO;
}

int avm_binder_dup(int oldfd, int newfd) {
    as_lock();
    BinderFd *b = lookup(oldfd);
    int ret = 0;
    if (b) {
        BinderFd *copy = malloc(sizeof *copy);
        if (copy) {
            *copy = *b;
            copy->fd = newfd;
            copy->next = fds;
            fds = copy;
        } else ret = -ENOMEM;
    }
    as_unlock();
    return ret;
}

void avm_binder_close(int fd) {
    as_lock();
    BinderFd **link = &fds;
    while (*link && (*link)->fd != fd) link = &(*link)->next;
    if (*link) {
        BinderFd *b = *link;
        *link = b->next;
        int64_t handle = b->handle;
        BinderFd *alias = fds;
        while (alias && alias->handle != handle) alias = alias->next;
        if (!alias && b->owner == getpid()) {
            if (openavm_binder_close(handle) < 0)
                fprintf(stderr, "OpenAVM: guest Binder close failed for fd %d\n", fd);
            if (!b->hw && is_service_client()) shutdown(peer.channel, SHUT_RDWR);
            close_poll(b);
        }
        free(b);
    }
    as_unlock();
}

int64_t avm_binder_handle(int fd) {
    as_lock();
    BinderFd *b = lookup(fd);
    int64_t handle = !b ? 0 : b->owner == getpid() ? b->handle : -EBADF;
    as_unlock();
    return handle;
}

static int32_t read_mem(void *cpu, uint64_t addr, uint8_t *out, size_t size) {
    return guest_access_ok(addr, size) && !copy_from_guest(cpu, out, addr, size)
        ? 0 : -EFAULT;
}

static int32_t write_mem(void *cpu, uint64_t addr, const uint8_t *data, size_t size) {
    return guest_access_ok(addr, size) && !copy_to_guest(cpu, addr, data, size)
        ? 0 : -EFAULT;
}

/* A direct read without O_NONBLOCK must sleep when AppOS returns EAGAIN.
 * Keep a separate reference while asleep: closing the final alias closes
 * the peer and wakes poll with HUP. Neither the driver nor the Guest MMU
 * lock may be held while blocked. Called with as_lock, returns with it. */
static int wait_readable(int64_t handle) {
    BinderFd *b = by_handle(handle);
    if (!b) return -EBADF;
    int flags = fcntl(b->fd, F_GETFL);
    if (flags < 0) return -errno;
    if (flags & O_NONBLOCK) return -EAGAIN;
    fdwin_enter();
    int waitfd = fdheld_add(fcntl(b->rx.fd, F_DUPFD_CLOEXEC, 0));
    int error = errno;
    fdwin_leave();
    if (waitfd < 0) return -error;
    as_unlock();
    struct pollfd waiter = {.fd = waitfd, .events = POLLIN};
    syscall_wait_begin(NULL);
    int status = poll(&waiter, 1, -1);
    error = errno;
    fdheld_close(waitfd);
    as_lock();
    if (status < 0) return -error;
    if (!by_handle(handle) || !(waiter.revents & POLLIN)) return -EBADF;
    return 0;
}

u64 avm_binder_ioctl(CPU *cpu, int64_t handle, u32 cmd, u64 arg) {
    if (handle < 0) return (u64)handle;
    int hw = binder_domain(handle);
    if (hw < 0) return (u64)(s64)hw;
    if (!hw && is_service_client()) return (u64)client_ioctl(cpu, cmd, arg);
    if (!hw && peer.owner) return (u64)peer_exchange(cpu, (PeerFrame){PEER_IOCTL, cmd, arg});
    int manager = cmd == BINDER_SET_CONTEXT_MGR_EXT || cmd == BINDER_SET_CONTEXT_MGR;
    if (manager && avm_allow_manager() != 1) return (u64)(s64)-EACCES;
    as_lock();
    int64_t ret;
    for (;;) {
        ret = is_service(SERVICE_MANAGER)
            ? openavm_binder_service_ioctl(handle, g_tls.tid, cmd, arg, cpu, read_mem, write_mem)
            : openavm_binder_ioctl(handle, cmd, arg, cpu, read_mem, write_mem);
        if (cmd != BINDER_WRITE_READ || ret != -EAGAIN) break;
        ret = wait_readable(handle);
        if (ret) break;
    }
    if (!ret && manager)
        binder_event(handle, cmd == BINDER_SET_CONTEXT_MGR_EXT ? "manager_ext" : "manager");
    as_unlock();
    if (hw && (is_service(SERVICE_FLINGER) || is_service(SERVICE_SYSTEM_SERVER)) &&
        cmd == BINDER_SET_MAX_THREADS)
        service_log("hw_max_threads", ret);
    return (u64)ret;
}

u64 avm_binder_mmap(CPU *cpu, int64_t handle, u64 hint, u64 size,
                    u64 prot, u64 flags, u64 offset) {
    if (handle < 0) return (u64)handle;
    if (!size || size > (4u << 20) || offset || prot != PROT_READ ||
        (flags & ~((u64)MAP_NORESERVE)) != MAP_PRIVATE)
        return (u64)(s64)-EINVAL;
    int hw = binder_domain(handle);
    if (hw < 0) return (u64)(s64)hw;
    if (!hw && (is_service(SERVICE_MANAGER) || is_service_client()))
        return hint ? (u64)(s64)-EINVAL : service_map(cpu, handle, size);
    if (!hw && peer.owner) return hint ? (u64)(s64)-EINVAL : peer_map(cpu, size);
    /* Use the guest MMU for a read-only bootstrap range. MAP_ANONYMOUS skips
     * this hook and avoids mapping beyond the end of the empty placeholder.
     * AppOS rejects transactions until buffer delivery has shared backing. */
    as_lock();
    u64 base = sys_mmap(cpu, hint, size, prot, flags | MAP_ANONYMOUS, (u64)-1, 0);
    if ((s64)base >= 0) {
        int64_t ret = openavm_binder_mmap(handle, base, size, (int32_t)prot);
        if (ret < 0) {
            guest_unmap(&cpu->m->as, base, (size + GUEST_PAGE_MASK) & ~GUEST_PAGE_MASK);
            base = (u64)ret;
        }
    }
    as_unlock();
    if (hw && (is_service(SERVICE_FLINGER) || is_service(SERVICE_SYSTEM_SERVER)))
        service_log("hw_map", (s64)base < 0 ? (s64)base : 0);
    return base;
}
