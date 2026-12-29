/* SPDX-License-Identifier: AGPL-3.0-only */
/* Private to authenticated Binder peers. The wire carries a single file
 * reference per SCM_RIGHTS message, never a host fd number in a frame. */
#include <limits.h>
#include "guest-display-channel.h"
#include "guest-file-pair.h"
enum { PEER_TAKE = 5, PEER_INSTALL, PEER_REVOKE };
enum { PEER_TAKE_BUFFER = 8, PEER_INSTALL_BUFFER, PEER_REVOKE_BUFFER };
enum { BUFFER_CLIENT = 1, BUFFER_MANAGER };
enum { BUFFER_SERVER = 7, BUFFER_FLINGER = 9, BUFFER_ALLOCATOR = 10 };
static int service_buffer_role(void);
static int display_source(int fd);
static int transferred;

static int send_buffer_on(int socket, int fd) {
    char tag = 'G';
    struct iovec io = { &tag, 1 };
    union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(sizeof(int))]; } control = {0};
    struct msghdr hdr = { .msg_iov = &io, .msg_iovlen = 1,
                          .msg_control = control.bytes, .msg_controllen = sizeof control.bytes };
    struct cmsghdr *c = CMSG_FIRSTHDR(&hdr);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof fd);
    memcpy(CMSG_DATA(c), &fd, sizeof fd);
    ssize_t sent;
    do sent = sendmsg(socket, &hdr, MSG_NOSIGNAL); while (sent < 0 && errno == EINTR);
    return sent == 1 ? 0 : -EIO;
}

/* Caller supplies the fd window if needed and owns the returned descriptor.
 * In particular, close every descriptor delivered even on MSG_CTRUNC. */
static int receive_buffer_on(int socket) {
    char tag = 0;
    struct iovec io = { &tag, 1 };
    union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(4 * sizeof(int))]; } control = {0};
    struct msghdr hdr = { .msg_iov = &io, .msg_iovlen = 1,
                          .msg_control = control.bytes, .msg_controllen = sizeof control.bytes };
    ssize_t n;
    do {
        hdr.msg_controllen = sizeof control.bytes;
        hdr.msg_flags = 0;
        n = recvmsg(socket, &hdr, MSG_CMSG_CLOEXEC);
    } while (n < 0 && errno == EINTR);
    if (n != 1) return -EIO;
    int invalid = tag != 'G' || (hdr.msg_flags & (MSG_CTRUNC | MSG_TRUNC));
    int fd = -1;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&hdr); c; c = CMSG_NXTHDR(&hdr, c)) {
        if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS ||
            c->cmsg_len < CMSG_LEN(0)) {
            invalid = 1;
            continue;
        }
        if (c->cmsg_len != CMSG_LEN(sizeof(int))) invalid = 1;
        size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
        for (size_t i = 0; i < count; ++i) {
            int next;
            memcpy(&next, (unsigned char *)CMSG_DATA(c) + i * sizeof next, sizeof next);
            if (fd < 0) fd = next;
            else { close(next); invalid = 1; }
        }
    }
    if (!invalid && fd >= 0) return fd;
    if (fd >= 0) close(fd);
    return -EPROTO;
}

static int buffer_callback(CPU *cpu, PeerFrame msg) {
    if (msg.b || msg.a > INT_MAX || gettid() != peer.owner) return -EPROTO;
    int status;
    if (msg.op == PEER_TAKE && peer.graphics_role == BUFFER_MANAGER && !transferred) {
        status = avm_drm_exportable((int)msg.a) ? 0 : -EBADF;
        if (!status) transferred = 1;
    } else if (msg.op == PEER_INSTALL && peer.graphics_role == BUFFER_CLIENT &&
               !msg.a && !transferred) {
        int fd = receive_buffer_on(peer.channel);
        status = fd < 0 ? fd : avm_drm_install(cpu, fd);
        if (status >= 0) transferred = 1;
    } else if (msg.op == PEER_REVOKE && peer.graphics_role == BUFFER_CLIENT && transferred) {
        status = avm_drm_revoke((int)msg.a);
    } else return -EPROTO;
    PeerFrame ack = {0, (uint64_t)(int64_t)status, 0};
    if (transfer_peer(&ack, sizeof ack, 1)) return -EIO;
    return !status && msg.op == PEER_TAKE ? send_buffer_on(peer.channel, (int)msg.a) : 0;
}

/* Exactly one ordered pair per BINDER_WRITE_READ. Rollbacks may arrive in
 * either order but cannot reach a previous exchange or a duplicate fd. */
struct buffer_exchange {
    unsigned next;
    int failed, display;
    uint64_t source_pair;
    int fd[2];
    uint64_t size[2]; /* nonzero only while the installation is revocable */
};

static int revoke_pair_member(struct buffer_exchange *pair, unsigned index) {
    int fd = pair->fd[index];
    int status = pair->display ? avm_display_revoke(fd, index)
                               : avm_drm_revoke_buffer(fd, index, pair->size[index]);
    if (!status) pair->size[index] = 0;
    return status;
}

static int service_buffer_callback(CPU *cpu, PeerFrame request, PeerFrame msg,
                                   struct buffer_exchange *pair) {
    unsigned index = msg.b & 1;
    uint64_t size = msg.b >> 1;
    if (peer.graphics_role || request.a != BINDER_WRITE_READ ||
        (request.op & 255) != PEER_IOCTL || (request.op >> 8) != (uint64_t)gettid() ||
        !service_buffer_size(index, size) || msg.a > INT_MAX) return -EPROTO;
    int role = service_buffer_role();
    int display = size == DISPLAY_CHANNEL_MARKER;
    int sender = display ? BUFFER_FLINGER : BUFFER_ALLOCATOR;
    int recipient = display ? BUFFER_SERVER : BUFFER_FLINGER;
    if (pair->next && pair->display != display) return -EPROTO;
    pair->display = display;
    int held = -1, status, error = 0;
    if (msg.op == PEER_REVOKE_BUFFER) {
        if (role != recipient || pair->size[index] != size ||
            pair->fd[index] != (int)msg.a) return -EPROTO;
        pair->failed = 1;
        status = revoke_pair_member(pair, index);
    } else if (pair->failed || pair->next != index) {
        return -EPROTO;
    } else if (msg.op == PEER_TAKE_BUFFER && role == sender && msg.a >= 3) {
        held = display ? avm_display_take((int)msg.a, index, &pair->source_pair)
                       : avm_drm_take_buffer((int)msg.a, index, size);
        status = held < 0 ? held : 0;
    } else if (msg.op == PEER_INSTALL_BUFFER && role == recipient && !msg.a) {
        fdwin_enter();
        int fd = receive_buffer_on(peer.channel);
        fdwin_leave();
        /* Each adapter consumes this unheld fd on all paths. No emulator
         * lock may be acquired in the fd window. */
        if (fd < 0) status = error = fd;
        else if (display && !display_source(fd)) {
            close(fd);
            status = -EACCES;
        } else if (display) status = avm_display_install(cpu, fd, index);
        else status = avm_drm_install_buffer(cpu, fd, index, size);
        if (status >= 0) {
            pair->fd[index] = status;
            pair->size[index] = size;
        }
    } else return -EPROTO;
    if (status < 0) pair->failed = 1;
    else if (msg.op != PEER_REVOKE_BUFFER) pair->next++;
    PeerFrame ack = {0, (uint64_t)(int64_t)status, 0};
    if (transfer_peer(&ack, sizeof ack, 1)) error = -EIO;
    if (held >= 0) {
        if (!error) error = send_buffer_on(peer.channel, held);
        fdheld_close(held);
    }
    return error;
}
