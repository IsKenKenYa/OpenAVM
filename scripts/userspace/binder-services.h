/* SPDX-License-Identifier: AGPL-3.0-only */
/* Included in binder.c. Share one AppOS Driver between init's checked SM,
 * apexd, keystore2, software KeyMint, odsign, apexd --snapshotde and the
 * specialized system_server child of Zygote, SystemSuspend, SurfaceFlinger
 * and the graphics allocator and composer.
 * Clients exchange bounded memory-copy requests with it, never host pointers
 * or raw descriptor numbers across processes. Only a matching allocation
 * or display event connection may pass its own verified pair via SCM_RIGHTS. */
#include "guest-policy.h"
#include "guest-server.h"
#include "guest-service-log.h"
#include "binder-status.h"
#include <stdatomic.h>
#include <stddef.h>
#include <limits.h>
#include <stdlib.h>
#include <sys/un.h>
#include <pthread.h>
#include <semaphore.h>
#include <time.h>

extern int64_t openavm_binder_service_open(uint32_t, int32_t, int32_t, uint32_t, int32_t);
extern int64_t openavm_binder_service_mmap(int64_t, uint64_t, uint64_t, int32_t);
extern int32_t openavm_binder_take_display_diagnostic(void);
extern int64_t openavm_binder_service_ioctl(int64_t, int32_t, uint32_t, uint64_t, void *,
    int32_t (*)(void *, uint64_t, uint8_t *, size_t),
    int32_t (*)(void *, uint64_t, const uint8_t *, size_t));

extern int64_t openavm_binder_graphics_ioctl(int64_t, int32_t, uint32_t, uint64_t, void *,
    int32_t (*)(void *, uint64_t, uint8_t *, size_t),
    int32_t (*)(void *, uint64_t, const uint8_t *, size_t),
    int32_t (*)(void *, int32_t, int32_t, uint32_t, uint64_t));

enum {
    SERVICE_MANAGER = 1, SERVICE_APEX = 2, SERVICE_KEYSTORE = 3, SERVICE_KEYMINT = 4,
    SERVICE_ODSIGN = 5, SERVICE_SNAPSHOTDE = 6, SERVICE_SYSTEM_SERVER = 7,
    SERVICE_SUSPEND = 8, SERVICE_FLINGER = 9, SERVICE_ALLOCATOR = 10, SERVICE_COMPOSER = 11,
    SERVICE_COUNT
};
// Interpreted ART startup can exceed 25s without a new connection or
// transaction. Keep an idle bound, distinct from the 2s frame timeout.
enum { SERVICE_IDLE_MS = 300000 };
static const char *const domains[SERVICE_COUNT] = {
    [SERVICE_MANAGER] = "u:r:servicemanager:s0",
    [SERVICE_APEX] = "u:r:apexd:s0",
    [SERVICE_KEYSTORE] = "u:r:keystore:s0",
    [SERVICE_KEYMINT] = "u:r:hal_keymint_system:s0",
    [SERVICE_ODSIGN] = "u:r:odsign:s0",
    [SERVICE_SNAPSHOTDE] = "u:r:apexd:s0",
    [SERVICE_SYSTEM_SERVER] = server_domain,
    [SERVICE_SUSPEND] = "u:r:system_suspend:s0",
    [SERVICE_FLINGER] = "u:r:surfaceflinger:s0",
    [SERVICE_ALLOCATOR] = "u:r:hal_graphics_allocator_default:s0",
    [SERVICE_COMPOSER] = "u:r:hal_graphics_composer_default:s0",
};
static const uint32_t client_uid[SERVICE_COUNT] = {
    [SERVICE_APEX] = 0, [SERVICE_KEYSTORE] = 1017, [SERVICE_KEYMINT] = 9999,
    [SERVICE_ODSIGN] = 0, [SERVICE_SNAPSHOTDE] = 0,
    [SERVICE_SYSTEM_SERVER] = 1000,
    [SERVICE_SUSPEND] = 1000,
    [SERVICE_FLINGER] = 1000,
    [SERVICE_ALLOCATOR] = 1000,
    [SERVICE_COMPOSER] = 1000,
};
static int service_role;
// Private to this init tree. A new run cannot consume a previous
// allocator's notification. Guest code cannot access this host mapping.
static struct service_registry {
    _Atomic pid_t pids[SERVICE_COUNT];
    _Atomic pid_t published_allocator;
    sem_t allocator_event;
} *registry;
static struct sockaddr_un endpoint;
static pthread_mutex_t client_lock = PTHREAD_MUTEX_INITIALIZER;
static int manager_listener = -1;
static int service_wake = -1; // client process only

// A Guest exec is emulated. O_CLOEXEC alone won't remove a client's channel
// from a forked helper. Close only the child copies, never shutdown the
// parent's connection. Keep service_role for the PID guard.
static void service_fork_child(void) {
    if (!peer.owner) return;
    close(peer.channel);
    if (service_wake >= 0) close(service_wake);
    service_wake = peer.channel = -1;
    peer.owner = 0;
}

static void service_log(const char *step, int64_t rc) {
    int out = openavm_trace_fd();
    if (out >= 0)
        dprintf(out, "OPENAVM_IPC pid=%d role=%d step=%s result=%lld\n",
                getpid(), service_role, step, (long long)rc);
}

int avm_binder_services_prepare(void) {
    if (!avm_init_tree() || registry || !g_machine.no_dev || !g_machine.no_proc) return -EPERM;
    endpoint.sun_family = AF_UNIX;
    int n = snprintf(endpoint.sun_path, sizeof endpoint.sun_path, "%s/.avm-binder", g_machine.rootfs);
    if (n < 1 || (size_t)n >= sizeof endpoint.sun_path) return -ENAMETOOLONG;
    struct service_registry *page = mmap(NULL, sizeof *page, PROT_READ | PROT_WRITE,
                                         MAP_ANONYMOUS | MAP_SHARED, -1, 0);
    if (page == MAP_FAILED) return -errno;
    if (sem_init(&page->allocator_event, 1, 0)) {
        int err = errno;
        munmap(page, sizeof *page);
        return -err;
    }
    registry = page;
    return 0;
}

// avm_is_system_server checks the completed transition, the designated
// child PID and all six Guest uid/gid fields. Never consult Binder from it.
static int server_identity(void) {
    const char *context = avm_current_context();
    return context && !strcmp(context, server_domain) && avm_is_system_server();
}

int avm_binder_service_commit(int role) {
    if (!registry || service_role || role < SERVICE_MANAGER || role >= SERVICE_COUNT) return -EPERM;
    const char *src = domains[role], *sm = domains[SERVICE_MANAGER];
    if (!avm_current_context() || strcmp(avm_current_context(), src)) return -EACCES;
    if (role == SERVICE_SYSTEM_SERVER) {
        const char *apex = domains[SERVICE_APEX];
        if (avm_policy_permits(src, "u:object_r:apex_service:s0", "service_manager", "find") ||
            avm_policy_permits(src, sm, "service_manager", "list") ||
            avm_policy_permits(src, apex, "binder", "call") ||
            avm_policy_permits(apex, src, "binder", "transfer")) return -EACCES;
        if (!server_identity()) return -EACCES;
    }
    if (role == SERVICE_SUSPEND) {
        // Both processes have AID_SYSTEM. Only the verified Guest service
        // publishes these objects. No callback or host power API is needed.
        const char *server = domains[SERVICE_SYSTEM_SERVER];
        const char *const services[] = {
            "u:object_r:hal_system_suspend_service:s0",
            "u:object_r:system_suspend_control_service:s0",
            "u:object_r:system_suspend_control_internal_service:s0",
        };
        for (size_t i = 0; i < sizeof services / sizeof *services; ++i)
            if (avm_policy_permits(src, services[i], "service_manager", "add") ||
                avm_policy_permits(server, services[i], "service_manager", "find")) return -EACCES;
        if (avm_policy_permits(server, src, "binder", "call") ||
            avm_policy_permits(src, server, "binder", "transfer")) return -EACCES;
    }
    if (role == SERVICE_FLINGER) {
        const char *server = domains[SERVICE_SYSTEM_SERVER];
        const char *service = "u:object_r:surfaceflinger_service:s0";
        if (!avm_is_surfaceflinger() ||
            avm_policy_permits(src, service, "service_manager", "add") ||
            avm_policy_permits(server, service, "service_manager", "find") ||
            avm_policy_permits(server, src, "binder", "call") ||
            avm_policy_permits(server, src, "fd", "use") ||
            avm_policy_permits(src, server, "binder", "transfer") ||
            avm_policy_permits(src, "u:object_r:hal_graphics_composer_service:s0", "service_manager", "find") ||
            avm_policy_permits(src, "u:object_r:hal_graphics_allocator_service:s0", "service_manager", "find"))
            return -EACCES;
    }
    if (role == SERVICE_ALLOCATOR || role == SERVICE_COMPOSER) {
        const char *sf = domains[SERVICE_FLINGER];
        const char *service = role == SERVICE_ALLOCATOR ? "u:object_r:hal_graphics_allocator_service:s0"
                                                        : "u:object_r:hal_graphics_composer_service:s0";
        if (!(role == SERVICE_ALLOCATOR ? avm_is_allocator() : avm_is_composer()) ||
            avm_policy_permits(src, service, "service_manager", "add") ||
            avm_policy_permits(sf, service, "service_manager", "find") ||
            (role == SERVICE_ALLOCATOR && avm_policy_permits(sf, src, "fd", "use")) ||
            avm_policy_permits(sf, src, "binder", "call") ||
            avm_policy_permits(src, sf, "binder", "transfer")) return -EACCES;
        // Only the composer has an SF callback. The resolved AppOS node
        // and method still have to match for each individual transaction.
        if (role == SERVICE_COMPOSER &&
            (avm_policy_permits(sf, src, "binder", "transfer") ||
             avm_policy_permits(src, sf, "binder", "call"))) return -EACCES;
        // The original composer initializes its mapper before addService.
        // Require the caller's own allocator client permissions independently
        // of SurfaceFlinger, even though both have the same Guest UID.
        if (role == SERVICE_COMPOSER) {
            const char *allocator = domains[SERVICE_ALLOCATOR];
            if (avm_policy_permits(src, "u:object_r:hal_graphics_allocator_service:s0", "service_manager", "find") ||
                avm_policy_permits(src, "u:object_r:hal_graphics_mapper_service:s0", "service_manager", "find") ||
                avm_policy_permits(src, allocator, "binder", "call") ||
                avm_policy_permits(src, allocator, "binder", "transfer") ||
                avm_policy_permits(allocator, src, "binder", "transfer")) return -EACCES;
        }
    }
    if (role == SERVICE_SYSTEM_SERVER || role == SERVICE_SUSPEND ||
        role == SERVICE_FLINGER || role == SERVICE_ALLOCATOR || role == SERVICE_COMPOSER) {
        if (!avm_init_tree() || !g_machine.fake_id ||
            !g_machine.no_dev || !g_machine.no_proc || peer.owner ||
            manager_listener >= 0 || service_wake >= 0) return -EACCES;
        as_lock();
        int inherited = fds != NULL;
        as_unlock();
        if (inherited) return -EACCES;
        const char *const perms[] = {"open", "read", "write", "ioctl", "map"};
        for (size_t i = 0; i < sizeof perms / sizeof *perms; ++i)
            if (avm_policy_permits(src, "u:object_r:binder_device:s0", "chr_file", perms[i]))
                return -EACCES;
    }
    // The short-lived snapshot helper can only query vold. No callbacks
    // or Binder objects are authorized, even from the manager.
    if (role == SERVICE_SNAPSHOTDE &&
        (avm_policy_permits(src, sm, "binder", "call") ||
         avm_policy_permits(src, "u:object_r:vold_service:s0", "service_manager", "find")))
        return -EACCES;
    // Graphics HAL vendor policy permits replies/transfer, not reverse
    // calls from servicemanager. The AppOS role rejects every such call.
    if (role != SERVICE_MANAGER && role != SERVICE_SNAPSHOTDE &&
        (avm_policy_permits(src, sm, "binder", "call") ||
         avm_policy_permits(src, sm, "binder", "transfer") ||
         (role != SERVICE_ALLOCATOR && role != SERVICE_COMPOSER &&
          avm_policy_permits(sm, src, "binder", "call")) ||
         avm_policy_permits(sm, src, "binder", "transfer"))) return -EACCES;
    if (role == SERVICE_KEYSTORE &&
        avm_policy_permits(src, domains[SERVICE_APEX], "binder", "call")) return -EACCES;
    if (role == SERVICE_KEYMINT &&
        (avm_policy_permits(domains[SERVICE_KEYSTORE], src, "binder", "call") ||
         avm_policy_permits(src, domains[SERVICE_KEYSTORE], "binder", "transfer"))) return -EACCES;
    if (role == SERVICE_ODSIGN) {
        const char *ks = domains[SERVICE_KEYSTORE];
        if (avm_policy_permits(src, ks, "binder", "call") ||
            avm_policy_permits(ks, src, "binder", "transfer") ||
            avm_policy_permits(src, "u:object_r:keystore_service:s0", "service_manager", "find"))
            return -EACCES;
    }
    if (role == SERVICE_ODSIGN || role == SERVICE_SYSTEM_SERVER || role == SERVICE_SUSPEND ||
        role == SERVICE_FLINGER || role == SERVICE_ALLOCATOR || role == SERVICE_COMPOSER) {
        int rc = pthread_atfork(NULL, NULL, service_fork_child);
        if (rc) return -rc;
    }
    pid_t empty = 0;
    if (!atomic_compare_exchange_strong(&registry->pids[role], &empty, getpid())) return -EEXIST;
    service_role = role;
    return 0;
}

static int is_service(int role) {
    return service_role == role && registry && registry->pids[role] == getpid();
}

static int service_buffer_role(void) {
    if (is_service(SERVICE_ALLOCATOR) && avm_is_allocator()) return BUFFER_ALLOCATOR;
    if (is_service(SERVICE_FLINGER) && avm_is_surfaceflinger()) return BUFFER_FLINGER;
    if (is_service(SERVICE_SYSTEM_SERVER) && server_identity()) return BUFFER_SERVER;
    return 0;
}

// Only the original allocator's addService reply can publish its PID.
// Disconnect is terminal, including when it races a delayed reply.
static void allocator_notify(int disconnect) {
    pid_t old = 0;
    if (disconnect) {
        if (!is_service(SERVICE_MANAGER)) return;
        old = atomic_exchange(&registry->published_allocator, -EPIPE);
        if (old) return;
    } else if (!is_service(SERVICE_ALLOCATOR) || !avm_is_allocator() ||
               peer.owner != getpid() ||
               !atomic_compare_exchange_strong(&registry->published_allocator, &old, getpid())) {
        return;
    }
    if (sem_post(&registry->allocator_event)) service_log("allocator_notify_error", -errno);
}

int avm_wait_allocator_publication(void) {
    if (!is_service(SERVICE_COMPOSER) || !avm_is_composer() || peer.owner ||
        manager_listener >= 0 || service_wake >= 0) return -EACCES;
    // A process-shared semaphore retains a publication that preceded fork.
    // Never sleep or wait inside init, servicemanager or the allocator.
    struct timespec until;
    if (clock_gettime(CLOCK_MONOTONIC, &until)) return -errno;
    until.tv_sec += 5;
    int rc;
    do rc = sem_clockwait(&registry->allocator_event, CLOCK_MONOTONIC, &until);
    while (rc && errno == EINTR);
    if (rc) rc = -errno;
    else {
        pid_t published = registry->published_allocator;
        if (published <= 0 || published != registry->pids[SERVICE_ALLOCATOR]) rc = -EPIPE;
    }
    service_log("wait_allocator", rc);
    return rc;
}

static int is_service_client(void) {
    return is_service(SERVICE_APEX) || is_service(SERVICE_KEYSTORE) ||
        is_service(SERVICE_KEYMINT) || is_service(SERVICE_ODSIGN) ||
        is_service(SERVICE_SNAPSHOTDE) || is_service(SERVICE_SYSTEM_SERVER) ||
        is_service(SERVICE_SUSPEND) || is_service(SERVICE_FLINGER) || is_service(SERVICE_ALLOCATOR) ||
        is_service(SERVICE_COMPOSER);
}

// Never let the parent, startup domain or a failed commit fall through to
// the local diagnostic driver. The direct peer is also disallowed here.
static int server_node_allowed(const struct stat *node) {
    if (service_role == SERVICE_SYSTEM_SERVER)
        return is_service(SERVICE_SYSTEM_SERVER) && server_identity() &&
            (avm_is_hwbinder_node(node) ? avm_server_hwbinder(node) : avm_is_binder_node(node));
    const char *context = avm_current_context();
    if (service_role == SERVICE_COMPOSER || (context && !strcmp(context, domains[SERVICE_COMPOSER])))
        return is_service(SERVICE_COMPOSER) && !avm_is_hwbinder_node(node) && avm_composer_binder(node);
    if (service_role == SERVICE_ALLOCATOR || (context && !strcmp(context, domains[SERVICE_ALLOCATOR])))
        return is_service(SERVICE_ALLOCATOR) && !avm_is_hwbinder_node(node) && avm_allocator_binder(node);
    if (service_role == SERVICE_FLINGER || (context && !strcmp(context, domains[SERVICE_FLINGER])))
        return is_service(SERVICE_FLINGER) && (avm_is_hwbinder_node(node)
            ? avm_surfaceflinger_hwbinder(node) : avm_surfaceflinger_binder(node));
    if (service_role == SERVICE_SUSPEND || (context && !strcmp(context, domains[SERVICE_SUSPEND])))
        return is_service(SERVICE_SUSPEND) && avm_suspend_binder(node);
    return !avm_server_child() && (!context || (strcmp(context, "u:r:zygote:s0") &&
        strcmp(context, server_startup) && strcmp(context, server_domain)));
}

static int authenticate(int fd, int remote) {
    struct ucred id;
    socklen_t len = sizeof id;
    struct timeval timeout = { .tv_sec = 2 };
    return !getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &id, &len) && len == sizeof id &&
        id.uid == geteuid() && id.pid > 0 && id.pid == registry->pids[remote] &&
        !setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout) &&
        !setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout);
}

/* Make an unlinked, strictly separate receive file per process. The driver
 * has the sole write end. Only its O_RDONLY twin enters the Guest MMU. */
static int receive_area(uint64_t len, int *writer) {
    if (!len || len > (4u << 20) || (len & GUEST_PAGE_MASK) || *writer >= 0) return -EINVAL;
    char name[PATH_MAX];
    int n = snprintf(name, sizeof name, "%s/.avm-area-XXXXXX", g_machine.rootfs);
    if (n < 0 || (size_t)n >= sizeof name) return -ENAMETOOLONG;
    int wr = mkostemp(name, O_CLOEXEC);
    if (wr < 0) return -errno;
    int rd = open(name, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    struct stat a, b;
    if (unlink(name) || rd < 0 || fstat(wr, &a) || fstat(rd, &b) ||
        !S_ISREG(a.st_mode) || a.st_uid != geteuid() || a.st_nlink ||
        a.st_dev != b.st_dev || a.st_ino != b.st_ino || ftruncate(wr, len)) {
        if (rd >= 0) close(rd);
        close(wr);
        return -EIO;
    }
    *writer = wr;
    return rd;
}

/* One descriptor, one direction, once per connection. This is the driver
 * mapping protocol and never accepts a Binder parcel file descriptor. */
static int share_reader(int channel, int reader) {
    char marker = 1;
    struct iovec iov = { &marker, 1 };
    union { struct cmsghdr align; char buf[CMSG_SPACE(sizeof(int))]; } control = {0};
    struct msghdr msg = { .msg_iov=&iov, .msg_iovlen=1,
                          .msg_control=control.buf, .msg_controllen=sizeof control.buf };
    struct cmsghdr *h = CMSG_FIRSTHDR(&msg);
    if (reader >= 0) {
        h->cmsg_level = SOL_SOCKET;
        h->cmsg_type = SCM_RIGHTS;
        h->cmsg_len = CMSG_LEN(sizeof reader);
        memcpy(CMSG_DATA(h), &reader, sizeof reader);
        return sendmsg(channel, &msg, MSG_NOSIGNAL) == 1 ? 0 : -EIO;
    }
    if (recvmsg(channel, &msg, MSG_CMSG_CLOEXEC) != 1 || marker != 1 ||
        (msg.msg_flags & MSG_CTRUNC) || !(h = CMSG_FIRSTHDR(&msg)) ||
        h->cmsg_level != SOL_SOCKET || h->cmsg_type != SCM_RIGHTS ||
        h->cmsg_len != CMSG_LEN(sizeof reader)) return -EIO;
    memcpy(&reader, CMSG_DATA(h), sizeof reader);
    return reader;
}

/* AppOS maps a failed memory callback to EFAULT. Preserve the first cause
 * per synchronous ioctl, even if a later copy or reply also fails. */
enum copy_fault { COPY_OK, COPY_CLOSED, COPY_TIMEOUT, COPY_STREAM, COPY_RANGE,
                  COPY_GUEST, COPY_ACK, COPY_DRIVER };
struct service_call {
    int socket;
    enum copy_fault fault;
    const char *phase;
    uint64_t op;
    int error;
};

static int32_t service_copy(struct service_call *call, uint64_t op, uint64_t addr,
                            void *data, size_t len) {
    int socket = call->socket;
    const char *phase = "bounds";
    enum copy_fault fault = COPY_RANGE;
    int error = -EFAULT, result = -EFAULT;
    PeerFrame req = {op, addr, len}, ack;
    if (len > PEER_AREA || addr > UINT64_MAX - len) goto failed;
    phase = "request";
    error = transfer_stream(socket, &req, sizeof req, 1);
    if (error) goto stream;
    if (op == PEER_WRITE) {
        phase = "data";
        error = transfer_stream(socket, data, len, 1);
        if (error) goto stream;
    }
    phase = "ack";
    error = transfer_stream(socket, &ack, sizeof ack, 0);
    if (error) goto stream;
    if (ack.op || ack.b || (ack.a && ack.a != (uint64_t)-EFAULT)) {
        fault = COPY_ACK;
        error = -EPROTO;
        goto failed;
    }
    if (ack.a) {
        fault = COPY_GUEST;
        error = -EFAULT;
        goto failed;
    }
    if (op == PEER_WRITE) return 0;
    phase = "data";
    error = transfer_stream(socket, data, len, 0);
    if (!error) return 0;
    result = -EIO; // preserve the existing callback ABI on a truncated read
stream:
    if (error == -EPIPE || error == -ECONNRESET || error == -ENOTCONN) fault = COPY_CLOSED;
    else if (error == -EAGAIN || error == -ETIMEDOUT) fault = COPY_TIMEOUT;
    else fault = COPY_STREAM;
failed:
    if (!call->fault) *call = (struct service_call){socket, fault, phase, op, error};
    return result;
}
static int32_t remote_read(void *p, uint64_t addr, uint8_t *data, size_t len) {
    return service_copy(p, PEER_READ, addr, data, len);
}
static int32_t remote_write(void *p, uint64_t addr, const uint8_t *data, size_t len) {
    return service_copy(p, PEER_WRITE, addr, (void *)data, len);
}

#include "guest-buffer-broker.h"

/* Outside as_lock. Never print the guest pointer, raw ack or parcel bytes.
 * "driver" includes adapter validation before the first memory callback. */
static void report_ioctl_fault(int role, PeerFrame request, int64_t result,
                               const struct service_call *call, unsigned *seen) {
    static const char *const names[] = {
        [COPY_CLOSED]="closed", [COPY_TIMEOUT]="timeout", [COPY_STREAM]="stream",
        [COPY_RANGE]="range", [COPY_GUEST]="guest", [COPY_ACK]="ack", [COPY_DRIVER]="driver",
    };
    if (!call->fault && (result >= 0 || result == -EAGAIN)) return;
    enum copy_fault fault = call->fault ? call->fault : COPY_DRIVER;
    // One marker pair per cause per client. Reserve driver EFAULT separately.
    unsigned bit = 1u << (fault + (fault == COPY_DRIVER && result == -EFAULT));
    if (*seen & bit) return;
    *seen |= bit;
    if (result < 0 && result != -EAGAIN) service_log("remote_ioctl", result);
    int fd = openavm_trace_fd();
    if (fd >= 0)
        dprintf(fd, "OPENAVM_IPC pid=%d role=%d step=ioctl_fault peer=%d tid=%d cmd=%x "
                    "kind=%s phase=%s op=%s error=%d result=%lld\n",
                getpid(), service_role, role, (int)(request.op >> 8), (unsigned)request.a,
                names[fault], call->phase ? call->phase : "ioctl",
                call->op == PEER_READ ? "read" : call->op == PEER_WRITE ? "write" : "none",
                call->fault ? call->error : (int)result, (long long)result);
}

// The broker starts at most one worker per authorized PID. All AppOS
// callbacks, including cross-client notifications, run under as_lock().
#include <sys/eventfd.h>
struct service_peer {
    int role, socket, wake;
    int64_t handle;
};
static struct service_peer clients[SERVICE_COUNT];

static int32_t notify_client(int64_t handle, int32_t action) {
    if (handle < 1 || (action != 0 && action != 1)) return -EINVAL;
    int wake = -1;
    for (int role = SERVICE_APEX; role < SERVICE_COUNT; ++role)
        if (clients[role].handle == handle) wake = clients[role].wake;
    if (wake < 0) return -EBADF;
    uint64_t one = 1;
    ssize_t n;
    do n = action ? write(wake, &one, sizeof one) : read(wake, &one, sizeof one);
    while (n < 0 && errno == EINTR);
    return n == sizeof one || (n < 0 && errno == EAGAIN) ? 0 : -EIO;
}

static void *serve_client(void *arg) {
    struct service_peer *client = arg;
    int role = client->role, socket = client->socket;
    pid_t pid = registry->pids[role];
    int wake = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    if (wake < 0) { service_log("wake", -errno); close(socket); return NULL; }
    as_lock();
    int64_t handle = openavm_binder_service_open(GUEST_PAGE_SIZE, pid, pid, client_uid[role], role);
    if (handle < 1) {
        as_unlock();
        service_log("open", handle);
        close(wake);
        close(socket);
        return NULL;
    }
    client->wake = wake;
    client->handle = handle;
    int64_t rc = openavm_binder_subscribe(handle, notify_client);
    as_unlock();
    if (rc || share_reader(socket, wake)) {
        service_log("subscribe", rc ? rc : -EIO);
        goto end;
    }
    service_log("connected", pid);
    unsigned reported_faults = 0;
    for (;;) {
        struct pollfd waiting = {.fd=socket, .events=POLLIN};
        int ready = poll(&waiting, 1, SERVICE_IDLE_MS);
        if (ready < 0 && errno == EINTR) continue;
        if (ready != 1) { service_log("client_poll", ready ? -errno : -ETIMEDOUT); break; }
        PeerFrame request;
        if (transfer_stream(socket, &request, sizeof request, 0)) break;
        int64_t result;
        int reader = -1;
        if (request.op == PEER_MAP) {
            int writer = -1;
            reader = receive_area(request.b, &writer);
            as_lock();
            result = reader < 0 ? reader :
                openavm_binder_service_mmap(handle, request.a, request.b, writer);
            as_unlock();
            if (writer >= 0) close(writer);
            service_log("remote_map", result);
        } else if ((request.op & 255) == PEER_IOCTL && request.a <= UINT32_MAX &&
                   (request.op >> 8) > 0 && (request.op >> 8) <= INT32_MAX) {
            // Same address-space lock as local ioctls, protecting the manager's
            // poll records. The remote callbacks touch only the other process.
            struct allocation_call call = {.base.socket = socket, .role = role};
            as_lock();
            if ((role == SERVICE_ALLOCATOR || role == SERVICE_FLINGER || role == SERVICE_SYSTEM_SERVER) &&
                request.a == BINDER_WRITE_READ) {
                result = openavm_binder_graphics_ioctl(handle, request.op >> 8, request.a,
                    request.b, &call, remote_read, remote_write, remote_buffer);
            } else {
                result = openavm_binder_service_ioctl(handle, request.op >> 8, request.a,
                    request.b, &call.base, remote_read, remote_write);
            }
            as_unlock();
            if ((role == SERVICE_FLINGER || role == SERVICE_SYSTEM_SERVER) && request.a == BINDER_WRITE_READ) {
                static _Atomic unsigned reports;
                int code = openavm_binder_take_display_diagnostic();
                if (code >= 1 && code <= 14 && atomic_fetch_add(&reports, 1u) < 12)
                    service_log("mode_policy", code);
            }
            report_ioctl_fault(role, request, result, &call.base, &reported_faults);
            if (call.broken) break;
        } else break;
        PeerFrame reply = {0, (uint64_t)result, 0};
        int error = transfer_stream(socket, &reply, sizeof reply, 1);
        if (reader >= 0) {
            if (!result && !error) error = share_reader(socket, reader);
            close(reader);
        }
        if (error) break;
    }
end:
    if (role == SERVICE_ALLOCATOR) allocator_notify(1);
    as_lock();
    int64_t ret = openavm_binder_close(handle);
    client->handle = 0;
    as_unlock();
    service_log(role == SERVICE_KEYSTORE ? "keystore_disconnect" :
                role == SERVICE_SYSTEM_SERVER ? "system_server_disconnect" :
                role == SERVICE_SUSPEND ? "suspend_disconnect" :
                role == SERVICE_FLINGER ? "flinger_disconnect" :
                role == SERVICE_ALLOCATOR ? "allocator_disconnect" :
                role == SERVICE_COMPOSER ? "composer_disconnect" :
                role == SERVICE_SNAPSHOTDE ? "snapshotde_disconnect" :
                role == SERVICE_ODSIGN ? "odsign_disconnect" :
                role == SERVICE_KEYMINT ? "keymint_disconnect" : "apex_disconnect", ret);
    close(wake);
    close(socket);
    return NULL;
}

static void *serve_connection(void *unused) {
    int listener = manager_listener;
    struct pollfd wait = {.fd=listener, .events=POLLIN};
    // A role stays reserved even if its process exits before the other
    // connects. Reconnecting with a reused PID must not revive a session.
    int pending = SERVICE_COUNT - SERVICE_APEX;
    while (pending) {
        int ready = poll(&wait, 1, SERVICE_IDLE_MS);
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0 || !(wait.revents & POLLIN)) {
            service_log("accept", ready == 0 ? -ETIMEDOUT : ready < 0 ? -errno : -EIO);
            break;
        }
        int sock = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
        if (sock < 0) {
            if (errno == EINTR) continue;
            service_log("accept", -errno);
            break;
        }
        int role = SERVICE_APEX;
        while (role < SERVICE_COUNT && (clients[role].role || !authenticate(sock, role))) ++role;
        if (role == SERVICE_COUNT) {
            service_log("peer_rejected", -EACCES);
            close(sock);
            continue;
        }
        --pending;
        clients[role].role = role;
        clients[role].socket = sock;
        pthread_t worker;
        int rc = pthread_create(&worker, NULL, serve_client, &clients[role]);
        if (!rc) pthread_detach(worker);
        else {
            service_log("worker", -rc);
            close(sock);
        }
    }
    close(listener);
    unlink(endpoint.sun_path);
    return NULL;
}

static int serve_services(void) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -errno;
    if (bind(fd, (struct sockaddr *)&endpoint, sizeof endpoint) || listen(fd, SERVICE_COUNT - SERVICE_APEX)) {
        int error = errno;
        close(fd);
        return -error;
    }
    manager_listener = fd;
    pthread_t thread;
    int rc = pthread_create(&thread, NULL, serve_connection, NULL);
    if (!rc) {
        pthread_detach(thread);
        return 0;
    }
    close(fd);
    unlink(endpoint.sun_path);
    return -rc;
}

static int connect_manager(void) {
    if (peer.owner) return -EALREADY;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -errno;
    int rc = -ETIMEDOUT;
    for (int i = 0; i < 200; i++) {
        if (!connect(fd, (struct sockaddr *)&endpoint, sizeof endpoint)) {
            if (!authenticate(fd, SERVICE_MANAGER)) { rc = -EACCES; break; }
            int signal = share_reader(fd, -1);
            if (signal < 0) { rc = signal; break; }
            peer.channel = fd;
            peer.area = -1;
            service_wake = signal;
            peer.owner = getpid();
            return 0;
        }
        if (errno != ENOENT && errno != ECONNREFUSED && errno != EINTR) { rc = -errno; break; }
        usleep(5000);
    }
    close(fd);
    return rc;
}

/* Observe only fixed public service names and the no-argument KeyMint
 * getHardwareInfo call. Never print parcel contents or object handles.
 * A reply may arrive in a later ioctl on the same thread. */
static _Thread_local uint32_t observed_method;
static _Thread_local const char *observed_service;
static _Thread_local const char *server_request_kind;
static _Atomic uint32_t keymint_handle;
/* Diagnostic correlation only. Authorization uses AppOS's resolved owner. */
static _Atomic uint32_t server_apex_handle;
static _Atomic uint32_t server_suspend_handle;
static _Atomic uint32_t server_control_handle;
static _Atomic uint32_t server_flinger_handle;
static _Atomic uint32_t server_display_connection;
static _Atomic uint32_t server_display_token;
// Each Guest process owns a separate Binder handle namespace.
static _Atomic uint32_t graphics_allocator_handle;
static _Atomic uint32_t flinger_composer_handle;
static _Atomic uint32_t flinger_composer_client_handle;

static int suspend_call(CPU *cpu, const struct binder_transaction_data *txn, int release) {
    uint8_t header[16 + sizeof u"android.system.suspend.ISystemSuspend"];
    size_t bytes = release ? 16 + sizeof u"android.system.suspend.IWakeLock" : sizeof header;
    if (txn->code != 1 || !!(txn->flags & TF_ONE_WAY) != release || txn->offsets_size ||
        txn->data_size > 4096 || txn->data_size < bytes ||
        read_mem(cpu, txn->data.ptr.buffer, header, bytes)) return 0;
    return avm_suspend_token(header, bytes, release);
}

// Match a single object through the transaction offset table, never by
// searching the parcel for byte patterns that resemble an object.
static int one_object_offset(CPU *cpu, const struct binder_transaction_data *txn,
                             struct flat_binder_object *obj, binder_size_t *offset) {
    binder_size_t off;
    if (txn->offsets_size != sizeof off || txn->data_size < sizeof *obj ||
        txn->data_size > PEER_AREA || txn->data.ptr.buffer > UINT64_MAX - txn->data_size ||
        read_mem(cpu, txn->data.ptr.offsets, (uint8_t *)&off, sizeof off) ||
        off % 4 || off > txn->data_size - sizeof *obj) return 0;
    if (read_mem(cpu, txn->data.ptr.buffer + off, (uint8_t *)obj, sizeof *obj)) return 0;
    if (offset) *offset = off;
    return 1;
}

static int one_object(CPU *cpu, const struct binder_transaction_data *txn,
                      struct flat_binder_object *obj) {
    return one_object_offset(cpu, txn, obj, NULL);
}

static const uint16_t keymint_device[] = u"android.hardware.security.keymint.IKeyMintDevice";
static const char *public_service(CPU *cpu, const struct binder_transaction_data *txn,
                                  const unsigned char *data, size_t size) {
    static const uint16_t manager[] = u"android.os.IServiceManager";
    static const uint16_t vold[] = u"vold";
    static const uint16_t apex[] = u"apexservice";
    static const uint16_t keymint[] = u"android.hardware.security.keymint.IKeyMintDevice/default";
    static const uint16_t compat[] = u"android.security.compat";
    static const uint16_t keystore[] = u"android.system.keystore2.IKeystoreService/default";
    static const uint16_t maintenance[] = u"android.security.maintenance";
    if (service_role == SERVICE_SYSTEM_SERVER || service_role == SERVICE_SUSPEND ||
        service_role == SERVICE_FLINGER || service_role == SERVICE_ALLOCATOR ||
        service_role == SERVICE_COMPOSER) {
        binder_size_t off;
        struct flat_binder_object obj;
        if (txn->data_size != size) return NULL;
        if (!txn->offsets_size) return avm_server_request(data, size, txn->code, 0);
        if (txn->code != 5 || txn->offsets_size != sizeof off ||
            read_mem(cpu, txn->data.ptr.offsets, (uint8_t *)&off, sizeof off)) return NULL;
        const char *name = avm_server_request(data, size, txn->code, off);
        if (!name) return NULL;
        _Static_assert(sizeof obj == 24, "64-bit flat_binder_object required");
        memcpy(&obj, data + off, sizeof obj);
        return obj.hdr.type == BINDER_TYPE_BINDER && obj.binder ? name : NULL;
    }
    int token = 0;
    for (size_t i = 4; i + sizeof vold <= size; i += 4) {
        uint32_t count;
        memcpy(&count, data + i - 4, sizeof count);
        size_t bytes = ((size_t)count + 1) * sizeof(uint16_t);
        if (bytes > size - i) continue;
        if (bytes == sizeof manager && !memcmp(data + i, manager, bytes)) {
            token = 1;
            continue;
        }
        if (!token) continue;
        if (service_role == SERVICE_SNAPSHOTDE && txn->code >= 1 && txn->code <= 4 &&
            bytes == sizeof vold && !memcmp(data + i, vold, bytes)) return "snapshotde_vold";
        if (service_role == SERVICE_ODSIGN && txn->code >= 1 && txn->code <= 4 &&
            bytes == sizeof keystore && !memcmp(data + i, keystore, bytes))
            return "odsign_lookup";
        if (bytes == sizeof apex && !memcmp(data + i, apex, bytes)) return "apex";
        if (bytes == sizeof keymint && !memcmp(data + i, keymint, bytes)) {
            struct flat_binder_object obj;
            if (service_role == SERVICE_KEYMINT && txn->code == 5 &&
                one_object(cpu, txn, &obj) && obj.hdr.type == BINDER_TYPE_BINDER && obj.binder)
                return "keymint_add";
            if (service_role == SERVICE_KEYSTORE)
                return txn->code <= 4 ? "keymint_lookup" : "keymint";
        }
        if (service_role != SERVICE_KEYSTORE) continue;
        if (txn->code == 5 && ((bytes == sizeof keystore && !memcmp(data + i, keystore, bytes)) ||
                              (bytes == sizeof maintenance && !memcmp(data + i, maintenance, bytes)))) {
            struct flat_binder_object obj;
            if (one_object(cpu, txn, &obj) && obj.hdr.type == BINDER_TYPE_BINDER && obj.binder)
                return bytes == sizeof keystore ? "keystore_add" : "maintenance_add";
        }
        if (bytes == sizeof keymint_device && !memcmp(data + i, keymint_device, bytes)) return "keymint_instances";
        if (bytes == sizeof compat && !memcmp(data + i, compat, bytes)) return "compat";
    }
    return NULL;
}

// Only inspect the fixed AIDL interface header. Never parse or trace any
// signing inputs, operation buffers, object identifiers, or returned keys.
static const char *signing_interface(CPU *cpu, const struct binder_transaction_data *txn, int keymint) {
    static const uint16_t service[] = u"android.system.keystore2.IKeystoreService";
    static const uint16_t security[] = u"android.system.keystore2.IKeystoreSecurityLevel";
    static const uint16_t operation[] = u"android.system.keystore2.IKeystoreOperation";
    static const uint16_t km_op[] = u"android.hardware.security.keymint.IKeyMintOperation";
    uint16_t value[sizeof km_op / sizeof(uint16_t)];
    binder_uintptr_t base = txn->data.ptr.buffer;
    uint32_t length;
    if (txn->data_size < 16 || base > UINT64_MAX - txn->data_size ||
        read_mem(cpu, base + 12, (uint8_t *)&length, sizeof length) ||
        length >= sizeof value / sizeof value[0]) return NULL;
    size_t size = (length + 1) * sizeof(uint16_t);
    if (size > txn->data_size - 16 || read_mem(cpu, base + 16, (uint8_t *)value, size)) return NULL;
    if (keymint)
        return size == sizeof km_op && !memcmp(value, km_op, size) ? "keymint_operation" : NULL;
    if (size == sizeof service && !memcmp(value, service, size)) return "odsign_service";
    if (size == sizeof security && !memcmp(value, security, size)) return "odsign_security";
    if (size == sizeof operation && !memcmp(value, operation, size)) return "odsign_operation";
    return NULL;
}

// A service-specific error and a Binder transport status are different
// fields. Keep the original exception marker, then append only a verified
// service code. The observer cannot alter Guest buffers or return values.
static void observe_service_error(CPU *cpu, const struct binder_transaction_data *txn,
                                  const char *name, uint32_t method, int32_t exception) {
    if ((exception != -8 && exception != -127) || (txn->flags & TF_STATUS_CODE)) return;
    int32_t code;
    int valid = !txn->offsets_size && avm_service_error(cpu, read_mem, txn->data.ptr.buffer,
                                                       txn->data_size, &code);
    if (!valid && exception != -8) return;
    int fd = openavm_trace_fd();
    if (fd >= 0)
        dprintf(fd, "OPENAVM_IPC pid=%d role=%d step=%s_%s method=%u result=%d\n",
                getpid(), service_role, name, valid ? "error" : "invalid_status",
                method, valid ? code : -EPROTO);
}

// Interface descriptor only. Even an erroneous request cannot cause us
// to trace a key, operation parameter, or hardware information string.
static int keymint_no_args(CPU *cpu, const struct binder_transaction_data *txn) {
    if (txn->offsets_size || (txn->flags & TF_ONE_WAY) ||
        txn->data_size < sizeof keymint_device + 4 || txn->data_size > sizeof keymint_device + 32)
        return 0;
    unsigned char data[sizeof keymint_device + 32];
    if (read_mem(cpu, txn->data.ptr.buffer, data, txn->data_size)) return 0;
    for (size_t i = 4; i + sizeof keymint_device <= txn->data_size; i += 4) {
        uint32_t count;
        memcpy(&count, data + i - 4, sizeof count);
        if (count == sizeof keymint_device / sizeof(uint16_t) - 1 &&
            !memcmp(data + i, keymint_device, sizeof keymint_device)) return 1;
    }
    return 0;
}

// These markers describe transport only. A Binder descriptor reply is a
// String16, not an AIDL status. For a version reply record the scalar only
// after validating the exact EX_NONE + int32 shape. Never dump a parcel.
enum {
    KM_INFO = 1, KM_GENERATE = 3, KM_ADDITIONAL_INFO = 18, KM_VERSION = 0xffffff, KM_HASH = 0xfffffe,
    KM_DESCRIPTOR = 0x5f4e5446, KM_PING = 0x5f504e47
};
static _Thread_local uint32_t keymint_method;
static void keymint_ipc(const char *step, uint32_t method, int32_t result) {
    int fd = openavm_trace_fd();
    if (fd >= 0)
        dprintf(fd, "OPENAVM_IPC pid=%d role=%d step=keymint_%s method=%u result=%d\n",
                getpid(), service_role, step, method, result);
}
static void observe_keymint_reply(CPU *cpu, const struct binder_transaction_data *txn) {
    uint32_t method = keymint_method;
    keymint_method = 0;
    if (!method) return;
    int32_t words[2];
    if (txn->flags & TF_STATUS_CODE) {
        if (txn->data_size == 4 && !read_mem(cpu, txn->data.ptr.buffer, (uint8_t *)words, 4))
            keymint_ipc("transport_status", method, words[0]);
        else keymint_ipc("invalid_reply", method, -EPROTO);
    } else if (method == KM_DESCRIPTOR) {
        keymint_ipc("descriptor_reply", method, keymint_no_args(cpu, txn) ? 0 : -EPROTO);
    } else if (method == KM_VERSION || method == KM_HASH ||
               (method >= KM_INFO && method <= KM_ADDITIONAL_INFO)) {
        if (txn->data_size < 4 || read_mem(cpu, txn->data.ptr.buffer, (uint8_t *)words, 4)) {
            keymint_ipc("invalid_reply", method, -EPROTO);
            return;
        }
        if (method == KM_ADDITIONAL_INFO &&
            (txn->offsets_size || (!words[0] && txn->data_size != 4))) {
            keymint_ipc("invalid_reply", method, -EPROTO);
            return;
        }
        if (method != KM_INFO) {
            const char *step = method == KM_VERSION ? "version_reply" :
                               method == KM_HASH ? "hash_reply" :
                               method == KM_ADDITIONAL_INFO ? "additional_info_reply" :
                               method == KM_GENERATE ? "generate_reply" : "aidl_reply";
            keymint_ipc(step, method, words[0]);
        }
        observe_service_error(cpu, txn, "keymint_service", method, words[0]);
        if (!words[0] && method == KM_VERSION) {
            if (txn->offsets_size || txn->data_size != sizeof words ||
                read_mem(cpu, txn->data.ptr.buffer, (uint8_t *)words, sizeof words) ||
                words[0] || words[1] < 1 || words[1] > 128)
                keymint_ipc("invalid_reply", method, -EPROTO);
            else keymint_ipc("version", method, words[1]);
        }
    } else if (method == KM_PING) {
        keymint_ipc("ping_reply", method, 0);
    } else {
        // Unknown operation: log neither the payload nor an inferred status.
        keymint_ipc("transport_reply", method, 0);
    }
}

static void instance_list(CPU *cpu, const struct binder_transaction_data *txn) {
    // Pinned IServiceManager.getDeclaredInstances returns EX_NONE followed
    // by a String[]. Only the exact empty and single-default forms matter.
    static const struct {
        int32_t status, count, length;
        uint16_t value[8];
    } expected = {0, 1, 7, u"default"};
    unsigned char data[sizeof expected] = {0};
    if (txn->offsets_size || (txn->data_size != 8 && txn->data_size != sizeof data) ||
        read_mem(cpu, txn->data.ptr.buffer, data, txn->data_size)) return;
    if (txn->data_size == 8 && !memcmp(data, (uint8_t[8]){0}, 8))
        service_log("keymint_instances_empty", 0);
    if (txn->data_size == sizeof data && !memcmp(data, &expected, sizeof data))
        service_log("keymint_instances_default", 0);
}
static int allocation_sample(_Atomic unsigned *samples) {
    unsigned seen = atomic_load(samples);
    do {
        if (seen >= 3) return 0;
    } while (!atomic_compare_exchange_weak(samples, &seen, seen + 1));
    return 1;
}

/* Called only for an outgoing synchronous object-free request to the
 * allocator handle actually obtained by this SurfaceFlinger. Never record
 * an allocation result here or change the driver's transaction policy. */
static void observe_allocation(CPU *cpu, const struct binder_transaction_data *txn,
                               uint32_t op, uint64_t position) {
    if (service_role != SERVICE_FLINGER || txn->code != 2 || (txn->flags & TF_STATUS_CODE)) return;
    static _Atomic unsigned samples;
    if (!allocation_sample(&samples)) return;
    int fd = openavm_trace_fd();
    if (fd < 0) return;
    struct avm_allocation_fields fields;
    binder_size_t extra = 0;
    if ((op == BC_TRANSACTION_SG &&
         (read_mem(cpu, position + sizeof *txn, (uint8_t *)&extra, sizeof extra) || extra)) ||
        !avm_allocation_fields_read(cpu, read_mem, txn->data.ptr.buffer, txn->data_size, &fields)) {
        dprintf(fd, "OPENAVM_IPC pid=%d role=9 step=allocator_request method=2 bytes=%llu layout=unrecognized\n",
                getpid(), (unsigned long long)txn->data_size);
        return;
    }
    dprintf(fd, "OPENAVM_IPC pid=%d role=9 step=allocator_request method=2 bytes=%llu "
            "width=%d height=%d layerCount=%d format=%d usage=0x%llx reservedSize=%llu count=%d\n",
            getpid(), (unsigned long long)txn->data_size, fields.width, fields.height, fields.layer_count,
            fields.format, (unsigned long long)fields.usage, (unsigned long long)fields.reserved_size, fields.count);
}

/* Keep only a pending bit on the allocator worker that actually received
 * the call. Any intervening transaction invalidates the association. This
 * describes an attempted reply, never its delivery to the other process. */
static _Thread_local int allocation_pending;
static void observe_allocator_worker(CPU *cpu, uint32_t op, uint64_t position, int incoming) {
    if (incoming && (op == BR_TRANSACTION || op == BR_TRANSACTION_SEC_CTX)) {
        struct binder_transaction_data txn;
        struct avm_allocation_fields fields;
        allocation_pending = !read_mem(cpu, position, (uint8_t *)&txn, sizeof txn) &&
            !(txn.flags & (TF_ONE_WAY | TF_STATUS_CODE)) && (txn.flags & TF_ACCEPT_FDS) &&
            avm_allocation_sender(registry->pids[SERVICE_FLINGER], txn.sender_pid,
                                  txn.sender_euid, txn.code, txn.offsets_size) &&
            avm_allocation_fields_read(cpu, read_mem, txn.data.ptr.buffer, txn.data_size, &fields);
        return;
    }
    if (!allocation_pending) return;
    if (incoming) {
        if (op == BR_REPLY || op == BR_DEAD_REPLY || op == BR_FAILED_REPLY || op == BR_ERROR)
            allocation_pending = 0;
        return;
    }
    if (op == BC_TRANSACTION || op == BC_TRANSACTION_SG) allocation_pending = 0;
    if (op != BC_REPLY && op != BC_REPLY_SG) return;
    allocation_pending = 0;
    static _Atomic unsigned samples;
    if (!allocation_sample(&samples)) return;
    _Static_assert(sizeof(struct binder_fd_object) == 24 &&
                   offsetof(struct binder_fd_object, cookie) == 16, "arm64 FD object layout");
    struct binder_transaction_data txn;
    struct avm_allocation_shape s;
    binder_size_t extra = 0;
    if (read_mem(cpu, position, (uint8_t *)&txn, sizeof txn) ||
        (txn.flags & (TF_STATUS_CODE | TF_ONE_WAY)) ||
        (op == BC_REPLY_SG && (read_mem(cpu, position + sizeof txn, (uint8_t *)&extra, sizeof extra) || extra)) ||
        !avm_allocation_shape_read(cpu, read_mem, txn.data.ptr.buffer, txn.data_size,
                                   txn.data.ptr.offsets, txn.offsets_size, BINDER_TYPE_FD, &s)) return;
    int fd = openavm_trace_fd();
    if (fd >= 0)
        dprintf(fd, "OPENAVM_IPC pid=%d role=10 step=allocator_reply_shape method=2 bytes=%llu "
                "status=%d offsets=%u off0=%d isFd0=%d cookie0=%s off1=%d isFd1=%d cookie1=%s\n",
                getpid(), (unsigned long long)txn.data_size, s.status, s.objects,
                s.first[0].offset, s.first[0].is_fd, s.first[0].cookie,
                s.first[1].offset, s.first[1].is_fd, s.first[1].cookie);
}

/* A real getDesiredDisplayModeSpecs reply includes the display token.
 * Observe only the envelope and whether the owner got its own object back.
 * The flags, node, enumeration and parcel are authorized by AppOS, never here. */
static void observe_mode_worker(CPU *cpu, uint32_t op, uint64_t position, int incoming) {
    static _Thread_local struct flat_binder_object expected;
    struct binder_transaction_data txn;
    struct flat_binder_object token;
    binder_size_t offset;
    if (incoming && (op == BR_TRANSACTION || op == BR_TRANSACTION_SEC_CTX)) {
        uint8_t header[76];
        expected.binder = 0;
        if (!read_mem(cpu, position, (uint8_t *)&txn, sizeof txn) && txn.sender_pid > 0 &&
            txn.sender_pid == registry->pids[SERVICE_SYSTEM_SERVER] &&
            txn.sender_euid == client_uid[SERVICE_SYSTEM_SERVER] && txn.code == 50 &&
            !(txn.flags & (TF_ONE_WAY | TF_STATUS_CODE)) && txn.data_size == 104 &&
            one_object_offset(cpu, &txn, &token, &offset) && offset == sizeof header &&
            token.hdr.type == BINDER_TYPE_BINDER && token.binder &&
            !read_mem(cpu, txn.data.ptr.buffer, header, sizeof header) &&
            avm_display_method(header, sizeof header, txn.code, 0)) expected = token;
        return;
    }
    if (!expected.binder || incoming || (op != BC_REPLY && op != BC_REPLY_SG)) return;
    struct flat_binder_object request = expected;
    expected = (struct flat_binder_object){0};
    static _Atomic unsigned samples;
    if (atomic_fetch_add(&samples, 1u) >= 3 ||
        read_mem(cpu, position, (uint8_t *)&txn, sizeof txn) ||
        txn.data_size > 512 || txn.flags & TF_STATUS_CODE) return;
    int matched = one_object_offset(cpu, &txn, &token, &offset) && offset == 12 &&
                  token.hdr.type == BINDER_TYPE_BINDER && token.binder == request.binder &&
                  token.cookie == request.cookie;
    int fd = openavm_trace_fd();
    if (fd >= 0)
        dprintf(fd, "OPENAVM_IPC pid=%d role=9 step=mode_reply_shape method=50 bytes=%llu same=%d\n",
                getpid(), (unsigned long long)txn.data_size, matched);
}

static void observe_bwr(CPU *cpu, uint64_t address, int reply) {
    struct binder_write_read bwr;
    if (read_mem(cpu, address, (uint8_t *)&bwr, sizeof bwr)) { allocation_pending = 0; return; }
    uint64_t pos = reply ? bwr.read_buffer : bwr.write_buffer;
    uint64_t bytes = reply ? bwr.read_consumed : bwr.write_consumed;
    if (!bytes) return;
    if (!pos || bytes > 16384 || pos > UINT64_MAX - bytes || (bytes & 3)) {
        allocation_pending = 0;
        return;
    }
    while (bytes >= sizeof(uint32_t)) {
        uint32_t op;
        if (read_mem(cpu, pos, (uint8_t *)&op, sizeof op)) { allocation_pending = 0; return; }
        pos += sizeof op;
        bytes -= sizeof op;
        unsigned len = _IOC_SIZE(op);
        if (len > bytes) { allocation_pending = 0; return; }
        if (service_role == SERVICE_ALLOCATOR) observe_allocator_worker(cpu, op, pos, reply);
        if (service_role == SERVICE_FLINGER) observe_mode_worker(cpu, op, pos, reply);
        if (reply && service_role == SERVICE_KEYSTORE &&
            (op == BR_TRANSACTION || op == BR_TRANSACTION_SEC_CTX)) {
            struct binder_transaction_data txn;
            if (len < sizeof txn || read_mem(cpu, pos, (uint8_t *)&txn, sizeof txn)) return;
            if (txn.sender_pid == registry->pids[SERVICE_ODSIGN] && txn.sender_pid > 0 &&
                txn.sender_euid == client_uid[SERVICE_ODSIGN] && signing_interface(cpu, &txn, 0)) {
                int fd = openavm_trace_fd();
                if (fd >= 0)
                    dprintf(fd, "OPENAVM_IPC pid=%d role=%d step=odsign_receive method=%u result=0\n",
                            getpid(), service_role, txn.code);
            }
        } else if (reply && service_role == SERVICE_FLINGER &&
                   (op == BR_TRANSACTION || op == BR_TRANSACTION_SEC_CTX)) {
            struct binder_transaction_data txn;
            uint8_t data[160];
            if (len < sizeof txn || read_mem(cpu, pos, (uint8_t *)&txn, sizeof txn)) return;
            if (txn.sender_pid > 0 && txn.sender_pid == registry->pids[SERVICE_COMPOSER] &&
                txn.sender_euid == client_uid[SERVICE_COMPOSER] && !(txn.flags & TF_ONE_WAY) &&
                !txn.offsets_size && txn.data_size <= sizeof data &&
                !read_mem(cpu, txn.data.ptr.buffer, data, txn.data_size) &&
                avm_composer_hotplug(data, txn.data_size, txn.code)) {
                static _Atomic unsigned hotplugs;
                if (atomic_fetch_add(&hotplugs, 1u) < 4)
                    service_log("composer_hotplug_receive", 0);
            }
        } else if (reply && service_role == SERVICE_SUSPEND &&
                   (op == BR_TRANSACTION || op == BR_TRANSACTION_SEC_CTX)) {
            struct binder_transaction_data txn;
            if (len < sizeof txn || read_mem(cpu, pos, (uint8_t *)&txn, sizeof txn)) return;
            static _Atomic unsigned seen[2];
            int release = !!(txn.flags & TF_ONE_WAY);
            // The kernel ABI can clear sender_pid on one-way transactions.
            // Do not claim a sender identity that was not delivered.
            if (txn.sender_pid > 0 && txn.sender_pid == registry->pids[SERVICE_SYSTEM_SERVER] &&
                txn.sender_euid == client_uid[SERVICE_SYSTEM_SERVER] &&
                suspend_call(cpu, &txn, release) && atomic_fetch_add(&seen[release], 1) < 4)
                service_log(release ? "wakelock_release_receive" : "wakelock_acquire_receive", 0);
        } else if (reply && service_role == SERVICE_APEX &&
                   (op == BR_TRANSACTION || op == BR_TRANSACTION_SEC_CTX)) {
            struct binder_transaction_data txn;
            uint8_t data[96];
            if (len < sizeof txn || read_mem(cpu, pos, (uint8_t *)&txn, sizeof txn)) return;
            if (txn.sender_pid > 0 && txn.sender_pid == registry->pids[SERVICE_SYSTEM_SERVER] &&
                txn.sender_euid == client_uid[SERVICE_SYSTEM_SERVER] && txn.code == 7 &&
                !(txn.flags & TF_ONE_WAY) && !txn.offsets_size && txn.data_size <= sizeof data &&
                !read_mem(cpu, txn.data.ptr.buffer, data, txn.data_size) &&
                avm_apex_active_request(data, txn.data_size))
                service_log("server_apex_active_receive", 0);
        } else if (reply && service_role == SERVICE_KEYMINT &&
            (op == BR_TRANSACTION || op == BR_TRANSACTION_SEC_CTX)) {
            struct binder_transaction_data txn;
            if (len < sizeof txn || read_mem(cpu, pos, (uint8_t *)&txn, sizeof txn)) return;
            if (txn.sender_pid == registry->pids[SERVICE_KEYSTORE] && txn.sender_pid > 0 &&
                txn.sender_euid == client_uid[SERVICE_KEYSTORE]) {
                keymint_ipc("receive", txn.code, 0);
                if (txn.code == KM_INFO && keymint_no_args(cpu, &txn))
                    keymint_ipc("request", txn.code, 0);
            }
        } else if ((!reply && (op == BC_TRANSACTION || op == BC_TRANSACTION_SG)) || (reply && op == BR_REPLY)) {
            struct binder_transaction_data txn;
            if (len < sizeof txn || read_mem(cpu, pos, (uint8_t *)&txn, sizeof txn)) return;
            if (reply && keymint_method) observe_keymint_reply(cpu, &txn);
            if (!reply && !(txn.flags & TF_ONE_WAY)) {
                observed_service = NULL;
                keymint_method = 0;
                observed_method = txn.code;
                if (service_role == SERVICE_SYSTEM_SERVER)
                    server_request_kind = txn.target.handle ? "remote" : "manager";
                if (!txn.target.handle && txn.code && txn.data_size >= 32 && txn.data_size <= 1024) {
                    unsigned char data[256];
                    size_t n = txn.data_size < sizeof data ? txn.data_size : sizeof data;
                    if (!read_mem(cpu, txn.data.ptr.buffer, data, n)) {
                        observed_service = public_service(cpu, &txn, data, n);
                        // An unsupported manager notification is distinct
                        // from a failed transaction with an existing service.
                        if (!observed_service && (service_role == SERVICE_SYSTEM_SERVER ||
                            service_role == SERVICE_FLINGER) && txn.code == 7)
                            observed_service = "manager_notify";
                    }
                } else if ((service_role == SERVICE_FLINGER || service_role == SERVICE_COMPOSER) &&
                           txn.target.handle && txn.target.handle == graphics_allocator_handle && !txn.offsets_size) {
                    observed_service = "allocator_query";
                    observe_allocation(cpu, &txn, op, pos);
                } else if (service_role == SERVICE_FLINGER && txn.target.handle &&
                           txn.target.handle == flinger_composer_handle && !txn.offsets_size) {
                    observed_service = "composer_query";
                } else if (service_role == SERVICE_FLINGER && txn.target.handle &&
                           txn.target.handle == flinger_composer_client_handle) {
                    observed_service = "composer_client";
                } else if (service_role == SERVICE_SYSTEM_SERVER && txn.target.handle &&
                           txn.target.handle == server_flinger_handle && (txn.code == 50 || txn.code == 54) &&
                           txn.data_size == 104) {
                    struct flat_binder_object token;
                    binder_size_t offset;
                    uint8_t header[76];
                    if (one_object_offset(cpu, &txn, &token, &offset) && offset == sizeof header &&
                        token.hdr.type == BINDER_TYPE_HANDLE && token.handle &&
                        token.handle == server_display_token &&
                        !read_mem(cpu, txn.data.ptr.buffer, header, sizeof header) &&
                        avm_display_method(header, sizeof header, txn.code, 0)) {
                        observed_service = txn.code == 50 ? "desired_mode_specs" : "display_brightness_support";
                        // Diagnostics only. Never emit the raw handle, cookie,
                        // pointer, or an unrecognized field's contents.
                        static _Atomic unsigned samples;
                        uint32_t stability;
                        int log = openavm_trace_fd();
                        if (txn.code == 50 && log >= 0 && atomic_fetch_add(&samples, 1) < 3 &&
                            !read_mem(cpu, txn.data.ptr.buffer + 100, (uint8_t *)&stability, 4)) {
                            const char *flags = !token.flags ? "zero" : token.flags == 0x13 ? "priority" :
                                token.flags == 0x100 ? "accept" : token.flags == 0x113 ? "both" : "other";
                            dprintf(log, "OPENAVM_IPC pid=%d role=7 step=mode_request method=50 "
                                    "flags=%s upper=%u cookie=%u stability=%s basic=%d\n",
                                    getpid(), flags, (unsigned)!!(token.binder >> 32), (unsigned)!!token.cookie,
                                    stability == 12 ? "system" : stability == 0 ? "zero" : "other",
                                    !(txn.flags & ~(TF_ACCEPT_FDS | TF_CLEAR_BUF)));
                        }
                    }
                } else if (service_role == SERVICE_SYSTEM_SERVER && txn.target.handle &&
                           (txn.target.handle == server_flinger_handle ||
                            txn.target.handle == server_display_connection) && !txn.offsets_size &&
                           txn.code != 50 && txn.code != 54) {
                    uint8_t data[128];
                    if (txn.data_size <= sizeof data &&
                        !read_mem(cpu, txn.data.ptr.buffer, data, txn.data_size))
                        observed_service = avm_display_method(data, txn.data_size, txn.code,
                            txn.target.handle == server_display_connection);
                } else if (service_role == SERVICE_SYSTEM_SERVER && txn.target.handle &&
                           txn.target.handle == server_control_handle) {
                    observed_service = "suspend_ctl_call";
                } else if (service_role == SERVICE_SYSTEM_SERVER && txn.target.handle &&
                           txn.target.handle == server_suspend_handle && suspend_call(cpu, &txn, 0)) {
                    static _Atomic unsigned requests;
                    if (atomic_fetch_add(&requests, 1) < 4) {
                        observed_service = "wakelock_acquire";
                        observed_method = txn.code;
                    }
                } else if (service_role == SERVICE_SYSTEM_SERVER && txn.target.handle &&
                           txn.target.handle == server_apex_handle && txn.code == 7 && !txn.offsets_size) {
                    uint8_t data[96];
                    if (txn.data_size <= sizeof data && !read_mem(cpu, txn.data.ptr.buffer, data, txn.data_size) &&
                        avm_apex_active_request(data, txn.data_size)) {
                        observed_service = "server_apex_active";
                        observed_method = txn.code;
                    }
                } else if (service_role == SERVICE_ODSIGN && txn.target.handle) {
                    observed_service = signing_interface(cpu, &txn, 0);
                    observed_method = txn.code;
                } else if (service_role == SERVICE_KEYSTORE && txn.target.handle &&
                           txn.target.handle == keymint_handle) {
                    keymint_method = txn.code;
                    keymint_ipc("submitted", txn.code, 0);
                    if (txn.code == KM_INFO && keymint_no_args(cpu, &txn)) {
                        observed_service = "keymint_call";
                        observed_method = txn.code;
                    }
                } else if (service_role == SERVICE_KEYSTORE && txn.target.handle) {
                    observed_service = signing_interface(cpu, &txn, 1);
                    observed_method = txn.code;
                }
            } else if (reply && observed_service) {
                int32_t status;
                int publication = observed_method == 5 &&
                    ((service_role == SERVICE_FLINGER && (!strcmp(observed_service, "flinger_add") ||
                                                         !strcmp(observed_service, "flinger_legacy_add"))) ||
                     (service_role == SERVICE_ALLOCATOR && !strcmp(observed_service, "allocator_add")) ||
                     (service_role == SERVICE_COMPOSER && !strcmp(observed_service, "composer_add")));
                if (!(txn.flags & TF_STATUS_CODE) && txn.data_size >= sizeof status &&
                    !read_mem(cpu, txn.data.ptr.buffer, (uint8_t *)&status, sizeof status)) {
                    if (publication && !status &&
                        !avm_service_publication_ok(status, txn.data_size, txn.offsets_size)) status = -EPROTO;
                    int fd = openavm_trace_fd();
                    // A missing vold causes repeated polling. Keep the first
                    // status of each kind; EX_NONE does not imply a service.
                    static unsigned snapshot_status;
                    unsigned bit = status ? 2u : 1u;
                    if (fd >= 0 && (service_role != SERVICE_SNAPSHOTDE ||
                                   !(snapshot_status & bit))) {
                        if (service_role == SERVICE_SNAPSHOTDE) snapshot_status |= bit;
                        dprintf(fd, "OPENAVM_IPC pid=%d role=%d step=%s_reply method=%u result=%d\n",
                                getpid(), service_role, observed_service, observed_method, status);
                        if (!status && !strcmp(observed_service, "server_apex_active") &&
                            !txn.offsets_size && txn.data_size >= 8 && txn.data_size <= PEER_AREA) {
                            int32_t header[2];
                            if (!read_mem(cpu, txn.data.ptr.buffer, (uint8_t *)header, sizeof header)) {
                                int count = avm_apex_array_count(header, txn.data_size);
                                if (count >= 0) service_log("server_apex_reported_count", count);
                            }
                        }
                        if (!strncmp(observed_service, "odsign_", 7) ||
                            (!strncmp(observed_service, "keymint", 7) && strcmp(observed_service, "keymint_call")))
                            observe_service_error(cpu, &txn, observed_service, observed_method, status);
                        if (!status && observed_method == 10 && !strcmp(observed_service, "keymint_instances"))
                            instance_list(cpu, &txn);
                        if (!status && ((service_role == SERVICE_FLINGER && !strcmp(observed_service, "composer_find")) ||
                            ((service_role == SERVICE_FLINGER || service_role == SERVICE_COMPOSER) &&
                             !strcmp(observed_service, "allocator_find")))) {
                            struct flat_binder_object obj;
                            if (one_object(cpu, &txn, &obj) && obj.hdr.type == BINDER_TYPE_HANDLE && obj.handle) {
                                if (!strcmp(observed_service, "composer_find")) {
                                    flinger_composer_handle = obj.handle;
                                    service_log("composer_handle", 0);
                                } else {
                                    graphics_allocator_handle = obj.handle;
                                    service_log("allocator_handle", 0);
                                }
                            }
                        }
                        if (!status && service_role == SERVICE_FLINGER &&
                            !strcmp(observed_service, "composer_query") && observed_method == 1) {
                            struct flat_binder_object obj;
                            binder_size_t off;
                            if (one_object_offset(cpu, &txn, &obj, &off) &&
                                avm_composer_client_reply(status, txn.data_size, off) &&
                                obj.hdr.type == BINDER_TYPE_HANDLE && obj.handle &&
                                obj.handle != flinger_composer_handle && obj.handle != graphics_allocator_handle) {
                                flinger_composer_client_handle = obj.handle;
                                service_log("composer_client_handle", 0);
                            }
                        }
                        if (!status && service_role == SERVICE_SYSTEM_SERVER &&
                            !strcmp(observed_service, "desired_mode_specs") && observed_method == 50) {
                            struct flat_binder_object obj;
                            binder_size_t off;
                            if (one_object_offset(cpu, &txn, &obj, &off) && off == 12 &&
                                obj.hdr.type == BINDER_TYPE_HANDLE && obj.handle &&
                                obj.handle == server_display_token) service_log("mode_token_returned", 0);
                        }
                        if (!status && service_role == SERVICE_SYSTEM_SERVER &&
                            !strcmp(observed_service, "display_brightness_support") && observed_method == 54 &&
                            txn.data_size == 8 && !txn.offsets_size) {
                            int32_t answer[2];
                            if (!read_mem(cpu, txn.data.ptr.buffer, (uint8_t *)answer, sizeof answer)) {
                                int support = avm_display_brightness_support(answer, txn.data_size, txn.offsets_size);
                                if (support >= 0) service_log("display_brightness_supported", support);
                            }
                        }
                        if (!status && service_role == SERVICE_SYSTEM_SERVER &&
                            !strcmp(observed_service, "physical_displays") && observed_method == 6 &&
                            txn.data_size >= 8 && txn.data_size <= 136 &&
                            txn.data.ptr.buffer <= UINT64_MAX - txn.data_size) {
                            int32_t count;
                            if (!read_mem(cpu, txn.data.ptr.buffer + 4, (uint8_t *)&count, sizeof count) &&
                                avm_display_count(count, txn.data_size, txn.offsets_size) >= 0)
                                service_log("physical_display_count", count);
                        }
                        if (!status && service_role == SERVICE_SYSTEM_SERVER &&
                            !strcmp(observed_service, "display_channel") && observed_method == 1) {
                            struct avm_allocation_shape s;
                            uint32_t present;
                            if (txn.data_size == 56 && txn.offsets_size == 16 &&
                                avm_allocation_shape_read(cpu, read_mem, txn.data.ptr.buffer, txn.data_size,
                                    txn.data.ptr.offsets, txn.offsets_size, BINDER_TYPE_FD, &s) &&
                                !read_mem(cpu, txn.data.ptr.buffer + 4, (uint8_t *)&present, sizeof present) &&
                                avm_display_channel_pair(&s, txn.data_size, present))
                                service_log("display_channel_pair", 0);
                        }
                        if (!status && service_role == SERVICE_SYSTEM_SERVER &&
                            ((!strcmp(observed_service, "display_connection") && observed_method == 2) ||
                             (!strcmp(observed_service, "display_token") && observed_method == 7))) {
                            struct flat_binder_object obj;
                            binder_size_t off;
                            if (one_object_offset(cpu, &txn, &obj, &off) &&
                                avm_composer_client_reply(status, txn.data_size, off) &&
                                obj.hdr.type == BINDER_TYPE_HANDLE && obj.handle &&
                                obj.handle != server_flinger_handle) {
                                if (observed_method == 2) {
                                    server_display_connection = obj.handle;
                                    service_log("display_connection_handle", 0);
                                } else {
                                    server_display_token = obj.handle;
                                    service_log("display_token_handle", 0);
                                }
                            }
                        }
                        if (!status && service_role == SERVICE_SYSTEM_SERVER &&
                            (!strcmp(observed_service, "suspend_find") ||
                             !strcmp(observed_service, "flinger_find") ||
                             !strcmp(observed_service, "suspend_ctl_find") ||
                             !strcmp(observed_service, "wakelock_acquire"))) {
                            struct flat_binder_object obj;
                            if (one_object(cpu, &txn, &obj) && obj.hdr.type == BINDER_TYPE_HANDLE && obj.handle) {
                                if (!strcmp(observed_service, "flinger_find")) {
                                    server_flinger_handle = obj.handle;
                                    service_log("flinger_handle", 0);
                                } else if (!strcmp(observed_service, "suspend_find")) {
                                    server_suspend_handle = obj.handle;
                                    service_log("suspend_handle", 0);
                                } else if (!strcmp(observed_service, "suspend_ctl_find")) {
                                    server_control_handle = obj.handle;
                                    service_log("suspend_ctl_handle", 0);
                                } else service_log("wakelock_handle", 0);
                            }
                        }
                        if (!status && (!strcmp(observed_service, "server_apex_find") ||
                                        !strcmp(observed_service, "keymint_lookup") ||
                                        !strcmp(observed_service, "odsign_lookup"))) {
                            struct flat_binder_object obj;
                            if (one_object(cpu, &txn, &obj) && obj.hdr.type == BINDER_TYPE_HANDLE && obj.handle) {
                                if (service_role == SERVICE_SYSTEM_SERVER) {
                                    server_apex_handle = obj.handle;
                                    service_log("server_apex_handle", 0);
                                } else if (service_role == SERVICE_ODSIGN) {
                                    service_log("odsign_handle", 0);
                                } else {
                                    keymint_handle = obj.handle;
                                    service_log("keymint_handle", 0);
                                }
                            }
                        }
                    }
                    // Independent of the trace sink. Never use a successful
                    // SELinux check or a zero prefix on its own as readiness.
                    if (service_role == SERVICE_ALLOCATOR && !(txn.flags & TF_ONE_WAY) &&
                        avm_allocator_publication_ok(observed_service, observed_method, status,
                                                     txn.data_size, txn.offsets_size))
                        allocator_notify(0);
                } else if (publication) {
                    int fd = openavm_trace_fd();
                    if (fd >= 0) dprintf(fd, "OPENAVM_IPC pid=%d role=%d step=%s_failed method=5 result=%d\n",
                                         getpid(), service_role, observed_service, -EPROTO);
                }
                observed_service = NULL;
            }
            if (reply) server_request_kind = NULL;
        } else if (reply && (op == BR_DEAD_REPLY || op == BR_FAILED_REPLY || op == BR_ERROR)) {
            if (service_role == SERVICE_SNAPSHOTDE) {
                static int reported;
                if (!reported) {
                    reported = 1;
                    service_log("snapshotde_driver_error", -EIO);
                }
            }
            if (service_role == SERVICE_ODSIGN)
                service_log(op == BR_DEAD_REPLY ? "odsign_dead_reply" :
                            op == BR_FAILED_REPLY ? "odsign_failed_reply" : "odsign_driver_error", -EIO);
            if (service_role == SERVICE_FLINGER || service_role == SERVICE_ALLOCATOR ||
                service_role == SERVICE_COMPOSER) {
                static _Atomic unsigned faults;
                int fd = openavm_trace_fd();
                if (fd >= 0 && atomic_fetch_add(&faults, 1u) < 12)
                    dprintf(fd, "OPENAVM_IPC pid=%d role=%d step=%s_failed method=%u result=%d\n",
                            getpid(), service_role, observed_service ? observed_service :
                            service_role == SERVICE_COMPOSER ? "composer_request" :
                            service_role == SERVICE_ALLOCATOR ? "allocator_request" : "flinger_request",
                            observed_method, -EIO);
            }
            if (service_role == SERVICE_SYSTEM_SERVER) {
                static _Atomic int reported;
                if (!atomic_exchange(&reported, 1))
                    service_log(op == BR_DEAD_REPLY ? "server_dead_reply" :
                                op == BR_FAILED_REPLY ? "server_failed_reply" : "server_driver_error", -EIO);
                if (observed_service) {
                    int fd = openavm_trace_fd();
                    if (fd >= 0)
                        dprintf(fd, "OPENAVM_IPC pid=%d role=7 step=%s_failed method=%u result=%d\n",
                                getpid(), observed_service, observed_method, -EIO);
                } else if (server_request_kind) {
                    // Only classify a pending synchronous request on this thread.
                    // Never trace an unknown interface, handle, or parcel.
                    static _Atomic unsigned unnamed;
                    int fd = openavm_trace_fd();
                    if (fd >= 0 && atomic_fetch_add(&unnamed, 1u) < 8)
                        dprintf(fd, "OPENAVM_IPC pid=%d role=7 step=unidentified_%s_failed method=%u result=%d\n",
                                getpid(), server_request_kind, observed_method, -EIO);
                }
                server_request_kind = NULL;
            }
            if (keymint_method) {
                keymint_ipc(op == BR_DEAD_REPLY ? "dead_reply" : op == BR_FAILED_REPLY ?
                            "failed_reply" : "driver_error", keymint_method, -EIO);
                keymint_method = 0;
            }
            observed_service = NULL;
        }
        pos += len;
        bytes -= len;
    }
}

static int64_t client_ioctl(CPU *cpu, uint32_t cmd, uint64_t arg) {
    int64_t rc;
    do {
        pthread_mutex_lock(&client_lock);
        rc = peer_exchange(cpu, (PeerFrame){PEER_IOCTL | ((uint64_t)g_tls.tid << 8), cmd, arg});
        pthread_mutex_unlock(&client_lock);
        if (cmd != BINDER_WRITE_READ || rc != -EAGAIN) break;
        // AppOS has already written write_consumed into this Guest's BWR.
        // Reissue on the same tid with the same arg; do not replay the write.
        struct pollfd fds[] = {{.fd=service_wake, .events=POLLIN}, {.fd=peer.channel, .events=0}};
        syscall_wait_begin(NULL);
        int status = poll(fds, 2, 200);
        int error = errno;
        if (status < 0) { rc = -error; break; }
        if (fds[1].revents || (fds[0].revents & (POLLHUP | POLLERR | POLLNVAL))) {
            rc = -EIO;
            break;
        }
    } while (1);
    if (rc && (service_role == SERVICE_KEYSTORE || service_role == SERVICE_KEYMINT ||
               service_role == SERVICE_ODSIGN || service_role == SERVICE_SNAPSHOTDE ||
               service_role == SERVICE_SYSTEM_SERVER || service_role == SERVICE_SUSPEND ||
               service_role == SERVICE_FLINGER || service_role == SERVICE_ALLOCATOR ||
               service_role == SERVICE_COMPOSER)) {
        service_log("client_ioctl_error", rc);
        observed_service = NULL;
        allocation_pending = 0;
        keymint_method = 0;
    }
    if (!rc && cmd == BINDER_WRITE_READ) {
        as_lock();
        observe_bwr(cpu, arg, 0);
        observe_bwr(cpu, arg, 1);
        as_unlock();
    }
    return rc;
}

static u64 service_map(CPU *cpu, int64_t handle, u64 len) {
    len = (len + GUEST_PAGE_MASK) & ~GUEST_PAGE_MASK;
    AddrSpace *as = &cpu->m->as;
    int client = is_service_client();
    if (client) pthread_mutex_lock(&client_lock);
    as_lock();
    u64 base = as_find_free(as, len);
    if (!base) {
        as_unlock();
        if (client) pthread_mutex_unlock(&client_lock);
        return (u64)(s64)-ENOMEM;
    }
    int reader = -1;
    if (is_service(SERVICE_MANAGER)) {
        int manager_writer = -1;
        reader = receive_area(len, &manager_writer);
        if (reader >= 0) {
            int64_t result = openavm_binder_service_mmap(handle, base, len, manager_writer);
            close(manager_writer);
            if (result) { close(reader); reader = result; }
        }
    } else {
        // AOSP maps its receive buffer once, before launching Binder threads.
        int64_t result = peer_exchange(cpu, (PeerFrame){PEER_MAP, base, len});
        reader = !result ? share_reader(peer.channel, -1) :
            (result < 0 && result >= -4095 ? (int)result : -EPROTO);
    }
    int rc = reader;
    if (reader >= 0) {
        struct stat file;
        if (fstat(reader, &file) || !S_ISREG(file.st_mode) || file.st_uid != geteuid() ||
            file.st_nlink || file.st_size != (off_t)len || (fcntl(reader, F_GETFL) & O_ACCMODE) != O_RDONLY)
            rc = -EACCES;
        else rc = guest_map_file(as, base, len, PTE_R, reader, 0, 1, NULL);
        close(reader);
    }
    as_unlock();
    if (client) pthread_mutex_unlock(&client_lock);
    service_log("map", rc);
    return rc < 0 ? (u64)(s64)rc : base;
}
