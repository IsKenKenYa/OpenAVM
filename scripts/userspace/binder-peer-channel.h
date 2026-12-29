/* SPDX-License-Identifier: AGPL-3.0-only */
/* Internal to binder.c. Shared by the single-threaded debug peer and
 * serialized service clients. Never dereference another process's addresses. */
#include <sys/socket.h>
#include <sys/time.h>

static struct {
    pid_t owner;
    int channel, area, graphics_role;
} peer;

enum { PEER_AREA = 16384, PEER_MAP = 1, PEER_IOCTL, PEER_READ, PEER_WRITE };
typedef struct { uint64_t op, a, b; } PeerFrame;
_Static_assert(sizeof(PeerFrame) == 24, "arm64 little endian wire format");

int avm_binder_peer_init(int graphics_role) {
    struct stat area;
    struct ucred broker;
    socklen_t len = sizeof broker;
    struct timeval timeout = { .tv_sec = 3 };
    if (getsockopt(0, SOL_SOCKET, SO_PEERCRED, &broker, &len) < 0 ||
        len != sizeof broker || broker.uid != geteuid() || broker.pid != getppid() ||
        setsockopt(0, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout) < 0 ||
        setsockopt(0, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout) < 0 ||
        fstat(1, &area) < 0 || !S_ISREG(area.st_mode) || area.st_nlink ||
        area.st_uid != geteuid() || area.st_size != PEER_AREA ||
        (fcntl(1, F_GETFL) & O_ACCMODE) != O_RDONLY) return -1;

    /* Only the interpreter can use these fd numbers. No inherited transport
     * on Guest stdin/stdout, no named sockets or writable Guest mapping. */
    fdwin_enter();
    peer.channel = fdheld_add(fcntl(0, F_DUPFD_CLOEXEC, 128));
    peer.area = fdheld_add(fcntl(1, F_DUPFD_CLOEXEC, 128));
    fdwin_leave();
    /* Keep stdio valid for Bionic even though the private Guest /dev
     * intentionally has no device nodes. */
    int empty = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (peer.channel < 0 || peer.area < 0 || empty < 0 ||
        dup2(empty, 0) < 0 || dup2(empty, 1) < 0 || close(empty)) return -1;
    peer.graphics_role = graphics_role;
    peer.owner = getpid();
    return 0;
}

/* Preserve the failure for broker diagnostics. peer_exchange still reports
 * transport errors as EIO to the Guest, regardless of host socket errno. */
static int transfer_stream(int socket, void *data, size_t len, int output) {
    uint8_t *bytes = data;
    while (len) {
        ssize_t n = output ? send(socket, bytes, len, MSG_NOSIGNAL)
                           : recv(socket, bytes, len, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return -errno;
        if (!n) return output ? -EIO : -EPIPE;
        bytes += n;
        len -= n;
    }
    return 0;
}

static int transfer_peer(void *data, size_t len, int output) {
    return transfer_stream(peer.channel, data, len, output);
}

#include "guest-buffer-channel.h"

/* One outstanding request per channel. The terminal frame is distinct
 * from a transport error, including when the driver itself returns EIO. */
static int peer_frames(CPU *cpu, PeerFrame request, struct buffer_exchange *pair,
                       int64_t *result) {
    if (transfer_peer(&request, sizeof request, 1)) return -EIO;
    for (unsigned step = 0; step < 128; ++step) {
        PeerFrame msg;
        if (transfer_peer(&msg, sizeof msg, 0)) return -EIO;
        if (!msg.op && !msg.b) {
            *result = (int64_t)msg.a;
            return 0;
        }
        if (request.op == PEER_IOCTL && request.a == BINDER_WRITE_READ &&
            peer.graphics_role && msg.op >= PEER_TAKE && msg.op <= PEER_REVOKE) {
            int error = buffer_callback(cpu, msg);
            if (error) return error;
            continue;
        }
        if (msg.op >= PEER_TAKE_BUFFER && msg.op <= PEER_REVOKE_BUFFER) {
            int error = service_buffer_callback(cpu, request, msg, pair);
            if (error) return error;
            continue;
        }
        if ((request.op & 255) != PEER_IOCTL || msg.b > PEER_AREA ||
            (msg.op != PEER_READ && msg.op != PEER_WRITE)) return -EPROTO;
        uint8_t data[PEER_AREA];
        if (msg.op == PEER_WRITE && transfer_peer(data, msg.b, 0)) return -EIO;
        as_lock();
        int64_t status = msg.op == PEER_READ ? read_mem(cpu, msg.a, data, msg.b)
                                             : write_mem(cpu, msg.a, data, msg.b);
        as_unlock();
        PeerFrame ack = {0, (uint64_t)status, 0};
        if (transfer_peer(&ack, sizeof ack, 1)) return -EIO;
        if (!status && msg.op == PEER_READ && transfer_peer(data, msg.b, 1)) return -EIO;
    }
    return -E2BIG;
}

static int64_t peer_exchange(CPU *cpu, PeerFrame request) {
    if (peer.owner != getpid()) return -EIO;
    struct buffer_exchange pair = {0};
    int64_t result = 0;
    int error = peer_frames(cpu, request, &pair, &result);
    /* A successful return must either commit both installations or finish
     * rolling them back before the end of this ioctl. */
    if (!error && !result && (pair.size[0] || pair.size[1]) &&
        (pair.failed || !pair.size[0] || !pair.size[1])) error = -EPROTO;
    if (error || result) {
        for (unsigned i = 0; i < 2; ++i) {
            if (pair.size[i] && revoke_pair_member(&pair, i))
                error = -EIO;
        }
    }
    /* A broken stream cannot be resumed: a trailing rights message must
     * never be interpreted as part of the next peer frame. */
    if (error) shutdown(peer.channel, SHUT_RDWR);
    return error ? error : result;
}

static u64 peer_map(CPU *cpu, u64 size) {
    if (size != PEER_AREA || peer.area < 0 || getpid() != peer.owner)
        return (u64)(s64)-EINVAL;
    AddrSpace *as = &cpu->m->as;
    as_lock();
    u64 base = as_find_free(as, size);
    int r = base ? guest_map_file(as, base, size, PTE_R, peer.area, 0, 1, NULL) : -ENOMEM;
    as_unlock();
    fdheld_close(peer.area);
    peer.area = -1;
    if (r < 0) return (u64)(s64)r;
    int64_t status = peer_exchange(cpu, (PeerFrame){PEER_MAP, base, size});
    if (!status) return base;
    guest_unmap(as, base, size);
    return status < 0 ? (u64)status : (u64)(s64)-EPROTO;
}
