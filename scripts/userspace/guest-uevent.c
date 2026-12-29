/* SPDX-License-Identifier: AGPL-3.0-only */
/* Separate private listeners for Binder discovery and display hotplug.
 * No host netlink connection, /sys mount, device numbers or device nodes. */
#include "guest-exec.h"
#include "guest-policy.h"
#include "guest-uevent-buffer.h"
#include <limits.h>
#include <linux/netlink.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#define DEVICE "/devices/virtual/misc/binder"
static const char event[] =
    "add@" DEVICE "\0ACTION=add\0DEVPATH=" DEVICE "\0SUBSYSTEM=misc\0DEVNAME=binder\0SEQNUM=1";
static struct stat trigger, binder_node, hw_node;
static int provisioned, hw_provisioned;

struct channel {
    int rx, tx;
    struct stat receiver, sender;
    pid_t owner;
    int bound, sent, rcvbuf, composer;
};
/* Only the verified service's main thread creates and binds its endpoint. */
static _Thread_local struct channel channel = {.rx = -1, .tx = -1};

static int identify(const char *root, const char *relative, struct stat *out) {
    char name[PATH_MAX];
    int n = snprintf(name, sizeof name, "%s%s", root, relative);
    return n >= 0 && (size_t)n < sizeof name && !lstat(name, out) &&
        S_ISREG(out->st_mode) && out->st_nlink == 1 && out->st_uid == getuid();
}

int avm_uevent_prepare(const char *root) {
    provisioned = identify(root, "/dev/binder", &binder_node) && !binder_node.st_size &&
        identify(root, "/sys" DEVICE "/uevent", &trigger);
    /* A separate AppOS endpoint. It never generates a /dev/binder event. */
    hw_provisioned = provisioned && identify(root, "/dev/hwbinder", &hw_node) &&
        !hw_node.st_size && (hw_node.st_dev != binder_node.st_dev || hw_node.st_ino != binder_node.st_ino);
    return provisioned;
}

int avm_is_hwbinder_node(const struct stat *st) {
    return hw_provisioned && S_ISREG(st->st_mode) && !st->st_size && st->st_nlink == 1 &&
        st->st_uid == geteuid() && st->st_dev == hw_node.st_dev && st->st_ino == hw_node.st_ino;
}

int avm_is_binder_node(const struct stat *st) {
    return provisioned && S_ISREG(st->st_mode) && !st->st_size && st->st_nlink == 1 &&
        st->st_uid == geteuid() && st->st_dev == binder_node.st_dev && st->st_ino == binder_node.st_ino;
}

static int same(int fd, const struct stat *source) {
    struct stat st;
    return fd >= 0 && !fstat(fd, &st) &&
        st.st_dev == source->st_dev && st.st_ino == source->st_ino;
}

int avm_uevent_receiver(int fd) {
    return fd >= 0 && fd == channel.rx && channel.owner == getpid() &&
        same(fd, &channel.receiver);
}

static int composer_permitted(const char *permission) {
    static const char domain[] = "u:r:hal_graphics_composer_default:s0";
    return avm_composer_uevent() &&
        !avm_policy_permits(domain, domain, "netlink_kobject_uevent_socket", permission);
}

int avm_uevent_socket(CPU *c, int type) {
    if (!provisioned || channel.rx >= 0 ||
        (type & ~(SOCK_CLOEXEC | SOCK_NONBLOCK)) != SOCK_DGRAM) return -EOPNOTSUPP;
    int composer = !avm_is_ueventd();
    if (composer && (type != (SOCK_DGRAM | SOCK_CLOEXEC) ||
        !composer_permitted("create") || !composer_permitted("read"))) return -EOPNOTSUPP;
    int fds[2];
    if (socketpair(AF_UNIX, type | SOCK_CLOEXEC, 0, fds)) return -errno;
    if (!fd_pair_within_limit(c, fds[0], fds[1])) return -EMFILE;
    /* No display hotplug source exists yet. Keep the listener pollable
     * with both write paths disabled, including via a guessed peer fd. */
    if ((composer && (shutdown(fds[0], SHUT_WR) || shutdown(fds[1], SHUT_WR))) ||
        fstat(fds[0], &channel.receiver) || fstat(fds[1], &channel.sender)) {
        int error = errno;
        close(fds[0]);
        close(fds[1]);
        return -error;
    }
    channel.owner = getpid();
    channel.composer = composer;
    channel.tx = fds[1];
    channel.rx = fds[0];
    channel.bound = channel.sent = channel.rcvbuf = 0;
    return channel.rx;
}

/* The virtual KOBJECT_UEVENT socket is fed exclusively by this adapter.
 * Host AF_UNIX receive limits differ from netlink limits and can cause
 * libcutils to retry with SO_RCVBUFFORCE on unprivileged devices. Keep
 * the Guest queue limit here. Never forward a privileged socket option.
 * The backing pair still performs real nonblocking sends and reports errors. */
int avm_uevent_setbuf(CPU *c, int fd, int opt, u64 addr, int len) {
    if (!avm_uevent_receiver(fd) || !avm_is_ueventd()) return -EBADF;
    if (opt != SO_RCVBUF) return -EPERM;
    int request;
    if (len != sizeof request) return -EINVAL;
    if (copy_from_guest(c, &request, addr, sizeof request)) return -EFAULT;
    int limit = uevent_limit(request);
    if (limit < 0) return limit;
    if (setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &request, sizeof request)) return -errno;
    int backing;
    socklen_t size = sizeof backing;
    if (getsockopt(fd, SOL_SOCKET, SO_RCVBUF, &backing, &size)) return -errno;
    if (size != sizeof backing || !uevent_budget_ok(backing, 8, sizeof event)) return -ENOBUFS;
    channel.rcvbuf = limit;
    int sink = openavm_trace_fd();
    if (sink >= 0) dprintf(sink, "OPENAVM_UEVENT pid=%d request=%d limit=%d backing=%d\n",
                           getpid(), request, limit, backing);
    return 0;
}

int avm_uevent_getbuf(CPU *c, int fd, u64 addr, u64 size_addr, int len) {
    if (!avm_uevent_receiver(fd) || channel.composer || len < 0) return -EINVAL;
    int value = channel.rcvbuf;
    socklen_t size = sizeof value;
    if (!value && getsockopt(fd, SOL_SOCKET, SO_RCVBUF, &value, &size)) return -errno;
    if (len > (int)sizeof value) len = sizeof value;
    if (len && copy_to_guest(c, addr, &value, len)) return -EFAULT;
    return copy_to_guest(c, size_addr, &len, sizeof len) ? -EFAULT : 0;
}

int avm_uevent_bind(CPU *c, u64 addr, u64 len) {
    struct sockaddr_nl local;
    if (len != sizeof local || channel.bound) return -EINVAL;
    if (copy_from_guest(c, &local, addr, sizeof local)) return -EFAULT;
    if (local.nl_family != AF_NETLINK || !avm_uevent_receiver(channel.rx)) return -EINVAL;
    if (channel.composer) {
        if (!composer_subscription(local.nl_pad, local.nl_pid, local.nl_groups)) return -EINVAL;
        if (!composer_permitted("bind") || !same(channel.tx, &channel.sender)) return -EACCES;
        int sink = openavm_trace_fd();
        if (sink >= 0) dprintf(sink, "OPENAVM_UEVENT pid=%d listener=composer bound=1\n", getpid());
    } else if (!avm_is_ueventd() || (local.nl_pid && local.nl_pid != (unsigned)getpid()) ||
               !(local.nl_groups & 1)) return -EINVAL;
    channel.bound = 1;
    return 0;
}

void avm_uevent_close(int fd) {
    if (fd < 0 || fd != channel.rx) return;
    if (same(channel.tx, &channel.sender)) close(channel.tx);
    channel.tx = channel.rx = -1;
}

int avm_uevent_write(CPU *c, int fd, u64 buf, u64 len, int *out) {
    if (channel.rx < 0 || !same(fd, &trigger)) return 0;
    if (channel.composer || !avm_is_ueventd()) { *out = -EPERM; return 1; }
    char command[4];
    *out = -EINVAL;
    if (len != sizeof command) return 1;
    if (copy_from_guest(c, command, buf, len)) { *out = -EFAULT; return 1; }
    if (memcmp(command, "add\n", sizeof command)) return 1;
    if (!channel.bound || !avm_uevent_receiver(channel.rx) ||
        !same(channel.tx, &channel.sender)) { *out = -ENOTCONN; return 1; }
    if (!uevent_budget_ok(channel.rcvbuf, channel.sent, sizeof event)) {
        *out = -EAGAIN;
        return 1;
    }
    char packet[sizeof event];
    memcpy(packet, event, sizeof packet);
    packet[sizeof packet - 2] = (char)('1' + channel.sent);
    ssize_t size = send(channel.tx, packet, sizeof packet, MSG_DONTWAIT | MSG_NOSIGNAL);
    if (size < 0) { *out = -errno; return 1; }
    if ((size_t)size != sizeof event) { *out = -EIO; return 1; }
    ++channel.sent;
    *out = sizeof command;
    return 1;
}

void avm_uevent_source(int fd, struct sockaddr_storage *ss, socklen_t *len, ssize_t size) {
    if (!avm_uevent_receiver(fd) || !channel.sent || size != sizeof event) return;
    struct sockaddr_nl origin = {.nl_family = AF_NETLINK, .nl_groups = 1};
    memcpy(ss, &origin, sizeof origin);
    *len = sizeof origin;
}

void avm_uevent_received(int fd, ssize_t size) {
    if (!avm_uevent_receiver(fd) || !channel.sent || size != sizeof event) return;
    int sink = openavm_trace_fd();
    if (sink >= 0) dprintf(sink, "OPENAVM_UEVENT pid=%d device=binder bytes=%zd\n", getpid(), size);
}
