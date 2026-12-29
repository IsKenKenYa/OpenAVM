/* SPDX-License-Identifier: AGPL-3.0-only */
/* Only called under as_lock by AppOS. The Guest cannot select the
 * operation, peer, index or expected size through the parcel. */
#include "guest-file-pair.h"
enum { FILE_TAKE = 1, FILE_INSTALL, FILE_ROLLBACK, FILE_DROP };
struct allocation_call {
    struct service_call base;  /* shared with remote_read and remote_write */
    int role, broken;
    unsigned next;
    uint64_t display_pair;
    struct { int fd; uint64_t bytes; } installed[2];
};

/* A queued GuestFile can outlive its sending ioctl. Keep only the broker
 * duplicate. Recheck identity on every use, including delayed Drop. */
struct buffer_loan {
    int fd;
    unsigned index;
    uint64_t bytes;
    dev_t device;
    ino_t inode;
    uint64_t display_pair;
    int delivered;
};
static struct buffer_loan loans[64];
static uint64_t next_display_pair;

static struct buffer_loan *lookup_loan(int fd, unsigned index, uint64_t bytes) {
    struct stat st;
    for (size_t i = 0; i < sizeof loans / sizeof *loans; ++i) {
        struct buffer_loan *item = &loans[i];
        if (item->fd == fd && item->index == index && item->bytes == bytes &&
            !fstat(fd, &st) && st.st_dev == item->device && st.st_ino == item->inode) return item;
    }
    return NULL;
}

/* The sender has verified both endpoints against its socketpair registry.
 * Bind their independently received duplicates to one broker identity.
 * Descriptor numbers may be reused between the sending and reading ioctls. */
static struct buffer_loan *display_member(uint64_t pair, unsigned index) {
    if (!pair) return NULL;
    for (size_t i = 0; i < sizeof loans / sizeof *loans; ++i) {
        struct buffer_loan *item = &loans[i];
        if (item->display_pair == pair && item->index == index)
            return lookup_loan(item->fd, index, DISPLAY_CHANNEL_MARKER);
    }
    return NULL;
}

/* For an unnamed socketpair the peer credential records its creator.
 * Same-UID alone cannot distinguish any of the emulated services. */
static int display_source(int fd) {
    struct ucred id;
    socklen_t len = sizeof id;
    return registry && !getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &id, &len) &&
        len == sizeof id && id.pid > 0 && id.pid == registry->pids[SERVICE_FLINGER];
}

static int shared_file(int fd, unsigned index, uint64_t bytes) {
    if (bytes == DISPLAY_CHANNEL_MARKER) return avm_display_shared(fd) && display_source(fd);
    return avm_drm_shared_buffer(fd, index, bytes);
}

static int broker_receive(struct allocation_call *call, unsigned index, uint64_t bytes) {
    int result = -EMFILE;
    fdwin_enter();
    int fd = receive_buffer_on(call->base.socket);
    if (fd < 0) {
        fdwin_leave();
        return fd;
    }
    struct stat st;
    struct buffer_loan *first = display_member(call->display_pair, 0);
    if (fd < 3 || fstat(fd, &st) || !shared_file(fd, index, bytes) ||
        (bytes == DISPLAY_CHANNEL_MARKER && index &&
         (!first || (first->device == st.st_dev && first->inode == st.st_ino)))) {
        result = -EACCES;
    } else if (bytes == DISPLAY_CHANNEL_MARKER && !index && next_display_pair == UINT64_MAX) {
        result = -EMFILE;
    } else {
        for (size_t i = 0; i < sizeof loans / sizeof *loans; ++i) {
            if (loans[i].fd) continue;
            result = fdheld_add(fd);
            if (result < 0) break;
            if (bytes == DISPLAY_CHANNEL_MARKER && !index)
                call->display_pair = ++next_display_pair;
            loans[i] = (struct buffer_loan){
                fd, index, bytes, st.st_dev, st.st_ino, call->display_pair, 0
            };
            break;
        }
    }
    if (result < 0) close(fd);
    fdwin_leave();
    return result;
}

static int32_t remote_buffer(void *opaque, int32_t op, int32_t fd,
                             uint32_t index, uint64_t bytes) {
    if (fd < 3 || !service_buffer_size(index, bytes)) return -EINVAL;
    if (op == FILE_DROP) {
        if (opaque) return -EINVAL;
        struct buffer_loan *item = lookup_loan(fd, index, bytes);
        if (!item) return -EBADF;
        *item = (struct buffer_loan){0};
        fdheld_close(fd);
        return 0;
    }

    struct allocation_call *call = opaque;
    if (!call || call->broken || !is_service(SERVICE_MANAGER)) return -EACCES;
    int display = bytes == DISPLAY_CHANNEL_MARKER;
    int sender = display ? SERVICE_FLINGER : SERVICE_ALLOCATOR;
    int recipient = display ? SERVICE_SYSTEM_SERVER : SERVICE_FLINGER;
    if (call->next && !!call->display_pair != display) return -EACCES;
    PeerFrame msg = {.b = (bytes << 1) | index}, ack;
    if (op == FILE_ROLLBACK) {
        if (call->role != recipient || call->installed[index].fd != fd ||
            call->installed[index].bytes != bytes) return -EBADF;
        msg.op = PEER_REVOKE_BUFFER;
        msg.a = fd;
    } else if (op == FILE_TAKE && call->role == sender && index == call->next) {
        msg.op = PEER_TAKE_BUFFER;
        msg.a = fd;
    } else if (op == FILE_INSTALL && call->role == recipient && index == call->next) {
        struct buffer_loan *loan = lookup_loan(fd, index, bytes);
        if (!loan || !shared_file(fd, index, bytes)) return -EBADF;
        if (display) {
            if (loan->delivered || (index ? call->display_pair != loan->display_pair
                                          : !display_member(loan->display_pair, 1)))
                return -EBADF;
            call->display_pair = loan->display_pair;
            loan->delivered = 1;
        }
        msg.op = PEER_INSTALL_BUFFER;
    } else return -EACCES;

    int64_t status;
    int socket = call->base.socket;
    if (transfer_stream(socket, &msg, sizeof msg, 1) ||
        (op == FILE_INSTALL && send_buffer_on(socket, fd)) ||
        transfer_stream(socket, &ack, sizeof ack, 0) || ack.op || ack.b) goto broken;
    status = (int64_t)ack.a;
    if (status < -4095 || status > INT32_MAX) goto broken;
    if (status < 0) {
        if (display) service_log(op == FILE_TAKE ? "display_fd_take_failed" :
                                 op == FILE_INSTALL ? "display_fd_install_failed" :
                                 "display_fd_revoke_failed", status);
        return (int32_t)status;
    }
    if (op == FILE_INSTALL) {
        if (status < 3 || (index && status == call->installed[0].fd)) goto broken;
        call->installed[index].fd = (int)status;
        call->installed[index].bytes = bytes;
    } else {
        if (status) goto broken;
        if (op == FILE_ROLLBACK) {
            call->installed[index].fd = 0;
            service_log(display ? "display_fd_revoked" : "buffer_revoked", index);
            return 0;
        }
        status = broker_receive(call, index, bytes);
        if (status < 0) goto broken;
    }
    ++call->next;
    if (display) service_log(op == FILE_INSTALL ? "display_fd_installed" : "display_fd_taken", index);
    else service_log(op == FILE_INSTALL ? "buffer_installed" : "buffer_taken", index);
    return (int32_t)status;

broken:
    /* A short ancillary message invalidates framing. The client cancels
     * any partial installation when its peer goes away. */
    call->broken = 1;
    shutdown(socket, SHUT_RDWR);
    service_log(display ? "display_fd_stream_failed" : "buffer_stream_failed", -EPROTO);
    return -EPROTO;
}
