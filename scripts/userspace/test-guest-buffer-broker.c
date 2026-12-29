/* SPDX-License-Identifier: AGPL-3.0-only */
/* Exercise the broker protocol independently of the Rust driver. */
#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "guest-file-pair.h"
#ifndef EPROTO
#define EPROTO 71
#endif

typedef struct { uint64_t op, a, b; } PeerFrame;
struct service_call { int socket; };
enum { SERVICE_MANAGER = 1, SERVICE_SYSTEM_SERVER = 7, SERVICE_FLINGER = 9, SERVICE_ALLOCATOR = 10,
       PEER_TAKE_BUFFER = 8, PEER_INSTALL_BUFFER, PEER_REVOKE_BUFFER, SHUT_RDWR = 2 };
typedef unsigned dev_t;
typedef unsigned ino_t;
struct stat { dev_t st_dev; ino_t st_ino; };
static int manager = 1, received = 30, response, held, depth, sent, fault, shutdowns, closed;
static PeerFrame last;
static unsigned inode[128];

enum { SOL_SOCKET = 1, SO_PEERCRED = 17 };
typedef unsigned socklen_t;
struct ucred { int pid; };
static struct { int pids[11]; } mock_registry, *registry = &mock_registry;
static int getsockopt(int fd, int level, int opt, struct ucred *id, socklen_t *len) {
    assert(level == SOL_SOCKET && opt == SO_PEERCRED && *len == sizeof *id);
    assert(fd >= 40 && fd <= 43);
    id->pid = 971;
    return 0;
}

static int is_service(int role) { return manager && role == SERVICE_MANAGER; }
static int avm_display_shared(int fd) { return fd >= 40 && fd <= 43; }
static int fstat(int fd, struct stat *out) {
    assert(fd >= 3 && fd < 128);
    *out = (struct stat){ 42, inode[fd] };
    return 0;
}
static int avm_drm_shared_buffer(int fd, unsigned index, uint64_t bytes) {
    assert(bytes != DISPLAY_CHANNEL_MARKER);
    return fd == 30 + (int)index && service_buffer_size(index, bytes);
}
static int receive_buffer_on(int socket) {
    assert(depth && socket == 11 && last.op == PEER_TAKE_BUFFER);
    return received;
}
static int send_buffer_on(int socket, int fd) {
    assert(socket == 12 && last.op == PEER_INSTALL_BUFFER && last.a == 0);
    if ((last.b >> 1) == DISPLAY_CHANNEL_MARKER) {
        assert(avm_display_shared(fd) && (fd & 1) == (int)(last.b & 1));
    } else assert(fd == 30 + (int)(last.b & 1));
    ++sent;
    return fault == 2 ? -1 : 0;
}
static int transfer_stream(int socket, void *frame, size_t len, int write) {
    assert((socket == 11 || socket == 12) && len == sizeof last);
    if (write) last = *(PeerFrame *)frame;
    else *(PeerFrame *)frame = (PeerFrame){fault == 1, (uint64_t)response, 0};
    return 0;
}
static void shutdown(int socket, int how) { assert(socket > 0 && how == SHUT_RDWR); ++shutdowns; }
static void service_log(const char *step, int status) {
    assert(step && status <= 1);
    assert(!strncmp(step, (last.b >> 1) == DISPLAY_CHANNEL_MARKER ? "display_fd_" : "buffer_", 7));
}
static void fdwin_enter(void) { assert(!depth); ++depth; }
static void fdwin_leave(void) { assert(depth == 1); --depth; }
static void close(int fd) { assert(depth && fd == received); ++closed; }
static int fdheld_add(int fd) { assert(depth); ++held; return fd; }
static void fdheld_close(int fd) { assert(held && (fd == 30 || fd == 31 || avm_display_shared(fd))); --held; }
#include "guest-buffer-broker.h"

static void test_display_pair(void) {
    const uint64_t tag = DISPLAY_CHANNEL_MARKER;
    struct allocation_call sf = {.base.socket = 11, .role = SERVICE_FLINGER};
    struct allocation_call server = {.base.socket = 12, .role = SERVICE_SYSTEM_SERVER};
    struct allocation_call other = sf, replay = server;
    struct allocation_call allocator = {.base.socket = 11, .role = SERVICE_ALLOCATOR};
    int start = sent;
    registry->pids[SERVICE_FLINGER] = 971;
    response = 0;
    assert(remote_buffer(&allocator, FILE_TAKE, 8, 0, tag) == -EACCES);
    assert(remote_buffer(&sf, FILE_TAKE, 8, 2, tag) == -EINVAL);
    assert(remote_buffer(&sf, FILE_TAKE, 8, 1, tag) == -EACCES);
    assert(remote_buffer(&sf, FILE_TAKE, 8, 0, 2) == -EINVAL);
    assert(remote_buffer(&server, FILE_INSTALL, 40, 0, 16384) == -EACCES);
    for (int i = 40; i < 44; ++i) inode[i] = (unsigned)i;
    received = 40;
    assert(remote_buffer(&sf, FILE_TAKE, 8, 0, tag) == 40);
    assert(last.a == 8 && last.b == 2);
    assert(remote_buffer(&sf, FILE_INSTALL, 31, 1, 11372) == -EACCES);
    assert(remote_buffer(&server, FILE_INSTALL, 40, 0, tag) == -EBADF);
    received = 41;
    assert(remote_buffer(&sf, FILE_TAKE, 9, 1, tag) == 41);
    assert(last.a == 9 && last.b == 3);
    received = 42;
    assert(remote_buffer(&other, FILE_TAKE, 10, 0, tag) == 42);
    received = 43;
    assert(remote_buffer(&other, FILE_TAKE, 11, 1, tag) == 43);
    assert(held == 4 && sf.display_pair && sf.display_pair != other.display_pair);
    registry->pids[SERVICE_FLINGER]++;
    assert(remote_buffer(&server, FILE_INSTALL, 40, 0, tag) == -EBADF && sent == start);
    registry->pids[SERVICE_FLINGER]--;
    assert(remote_buffer(&server, FILE_INSTALL, 41, 1, tag) == -EACCES);
    assert(remote_buffer(&server, FILE_INSTALL, 41, 0, tag) == -EBADF);
    inode[41]++;
    assert(remote_buffer(&server, FILE_INSTALL, 40, 0, tag) == -EBADF);
    inode[41]--;
    response = 20;
    assert(remote_buffer(&server, FILE_INSTALL, 40, 0, tag) == 20);
    assert(remote_buffer(&replay, FILE_INSTALL, 40, 0, tag) == -EBADF);
    assert(remote_buffer(&server, FILE_INSTALL, 43, 1, tag) == -EBADF);
    response = 21;
    assert(remote_buffer(&server, FILE_INSTALL, 41, 1, tag) == 21);
    assert(sent == start + 2);
    response = 0;
    assert(remote_buffer(&server, FILE_ROLLBACK, 21, 0, tag) == -EBADF);
    assert(remote_buffer(&server, FILE_ROLLBACK, 21, 1, tag) == 0);
    assert(remote_buffer(&server, FILE_ROLLBACK, 20, 0, tag) == 0);
    assert(remote_buffer(&server, FILE_ROLLBACK, 20, 0, tag) == -EBADF);
    assert(remote_buffer(&replay, FILE_INSTALL, 40, 0, tag) == -EBADF);
    response = 23;
    assert(remote_buffer(&replay, FILE_INSTALL, 42, 0, tag) == 23);
    response = -EACCES;
    assert(remote_buffer(&replay, FILE_INSTALL, 43, 1, tag) == -EACCES);
    response = 0;
    assert(remote_buffer(&replay, FILE_ROLLBACK, 23, 0, tag) == 0);
    for (int i = 40; i < 44; ++i)
        assert(remote_buffer(NULL, FILE_DROP, i, i & 1, tag) == 0);
    assert(!held && !depth);

    /* Two copies of one socket are never a BitTube. A real allocation
     * descriptor cannot be relabelled as a socket either. */
    sf = (struct allocation_call){.base.socket = 11, .role = SERVICE_FLINGER};
    received = 40;
    assert(remote_buffer(&sf, FILE_TAKE, 8, 0, tag) == 40);
    received = 41;
    inode[41] = inode[40];
    assert(remote_buffer(&sf, FILE_TAKE, 9, 1, tag) == -EPROTO && sf.broken);
    assert(remote_buffer(NULL, FILE_DROP, 40, 0, tag) == 0);
    sf = (struct allocation_call){.base.socket = 11, .role = SERVICE_FLINGER};
    received = 30;
    assert(remote_buffer(&sf, FILE_TAKE, 8, 0, tag) == -EPROTO && sf.broken);
    assert(!depth && !held && closed == 3 && shutdowns == 5);
}

int main(void) {
    struct allocation_call producer = {.base.socket = 11, .role = SERVICE_ALLOCATOR};
    struct allocation_call reader = {.base.socket = 12, .role = SERVICE_FLINGER};
    manager = 0;
    assert(remote_buffer(&producer, FILE_TAKE, 4, 0, 16384) == -EACCES);
    manager = 1;
    assert(remote_buffer(&reader, FILE_TAKE, 4, 0, 16384) == -EACCES);
    assert(remote_buffer(&producer, FILE_TAKE, 4, 1, 11372) == -EACCES);
    assert(remote_buffer(&producer, FILE_TAKE, 4, 1, 11371) == -EINVAL);
    assert(remote_buffer(&producer, FILE_TAKE, 4, 0, 16384) == 30);
    assert(last.a == 4 && last.b == 32768 && held == 1);
    received = 31;
    assert(remote_buffer(&producer, FILE_TAKE, 7, 1, 11372) == 31);
    assert(last.a == 7 && last.b == 22745 && held == 2);
    assert(remote_buffer(&reader, FILE_INSTALL, 31, 1, 11372) == -EACCES);
    assert(remote_buffer(&reader, FILE_INSTALL, 31, 0, 16384) == -EBADF);
    assert(remote_buffer(&reader, FILE_INSTALL, 98, 0, 16384) == -EBADF);
    inode[30]++;
    assert(remote_buffer(&reader, FILE_INSTALL, 30, 0, 16384) == -EBADF);
    assert(remote_buffer(NULL, FILE_DROP, 30, 0, 16384) == -EBADF);
    inode[30]--;
    response = 20;
    assert(remote_buffer(&reader, FILE_INSTALL, 30, 0, 16384) == 20);
    response = 21;
    assert(remote_buffer(&reader, FILE_INSTALL, 31, 1, 11372) == 21 && sent == 2);
    response = 0;
    assert(remote_buffer(&reader, FILE_ROLLBACK, 21, 0, 16384) == -EBADF);
    assert(remote_buffer(&reader, FILE_ROLLBACK, 20, 0, 16384) == 0);
    assert(remote_buffer(&reader, FILE_ROLLBACK, 20, 0, 16384) == -EBADF);
    assert(remote_buffer(&reader, FILE_ROLLBACK, 21, 1, 11372) == 0);
    assert(last.a == 21 && last.op == PEER_REVOKE_BUFFER);
    fault = 2;
    reader = (struct allocation_call){.base.socket = 12, .role = SERVICE_FLINGER};
    assert(remote_buffer(&reader, FILE_INSTALL, 30, 0, 16384) == -EPROTO);
    assert(reader.broken && shutdowns == 1);
    assert(remote_buffer(NULL, FILE_DROP, 30, 0, 16384) == 0);
    assert(remote_buffer(NULL, FILE_DROP, 30, 0, 16384) == -EBADF);
    assert(remote_buffer(NULL, FILE_DROP, 31, 1, 11372) == 0 && !held);
    fault = 1;
    producer = (struct allocation_call){.base.socket = 11, .role = SERVICE_ALLOCATOR};
    assert(remote_buffer(&producer, FILE_TAKE, 4, 0, 16384) == -EPROTO);
    assert(producer.broken && shutdowns == 2);
    fault = 0;
    received = 54;
    producer = (struct allocation_call){.base.socket = 11, .role = SERVICE_ALLOCATOR};
    assert(remote_buffer(&producer, FILE_TAKE, 4, 0, 16384) == -EPROTO);
    assert(producer.broken && shutdowns == 3 && closed == 1 && !depth && !held);
    test_display_pair();
    puts("Guest private graphics and display event broker lifecycle checks passed");
    return 0;
}
