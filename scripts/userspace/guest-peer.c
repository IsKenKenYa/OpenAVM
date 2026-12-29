/* SPDX-License-Identifier: AGPL-3.0-only */
/* SO_PEERSEC and SO_PEERCRED for the private property service. The interpreter owns this
 * table, never mapped into Guest memory. No host security labels or Guest
 * supplied process IDs, contexts or messages are used as credentials. */
#ifndef OPENAVM_PEER_FIXTURE
#include "guest-peer.h"
#include "guest-exec.h"
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>
#endif
#include "guest-server.h"
#include <stddef.h>
#include <stdatomic.h>

/* Entries are single-use for one diagnostic lifetime. Keep old PIDs as
 * tombstones: a recycled PID must never acquire a previous identity. */
enum { PEER_MAX = 32, CONTEXT_MAX = 96 };
struct peer_identity {
    _Atomic int pid;
    _Atomic int published;
    uint32_t uid, gid;
    char label[CONTEXT_MAX];
};
struct peer_table {
    struct peer_identity direct[PEER_MAX], server;
    _Atomic int parent_slot;
    uint64_t parent_start, server_start;
};
static struct peer_table *peers;
static struct peer_identity *registry;
static struct peer_identity *self;
static int zygote_slot;
_Static_assert(ATOMIC_INT_LOCK_FREE == 2, "shared process identity needs atomic int");

static int publish(const char *context) {
    const char *assigned = avm_current_context();
    if (!self || !assigned || !context || !*context || strcmp(context, assigned) ||
        !strcmp(context, server_startup) || !strcmp(context, server_domain) || !g_machine.fake_id ||
        self->pid != getpid() || self->published) return -EACCES;
    size_t n = strnlen(context, CONTEXT_MAX);
    if (n >= CONTEXT_MAX) return -EOVERFLOW;
    /* Both launch and the post-exec commit are single-threaded. Associate
     * the checked Guest identity with its domain, never the receiver's UID. */
    self->uid = g_machine.cred.euid;
    self->gid = g_machine.cred.egid;
    memcpy(self->label, context, n + 1);
    self->published = 1;
    return 0;
}

int avm_peer_start(void) {
    if (registry) return -EALREADY;
    size_t size = sizeof *peers;
    void *table = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_ANONYMOUS | MAP_SHARED, -1, 0);
    if (table == MAP_FAILED) return -errno;
    peers = table;
    registry = self = peers->direct;
    self->pid = getpid();
    int error = publish(avm_current_context());
    if (error) {
        registry = self = NULL;
        peers = NULL;
        munmap(table, size);
    }
    return error;
}

static int zygote_peer(const struct peer_identity *entry, int pid) {
    return entry && entry != registry && entry->pid == pid && entry->published &&
        !entry->uid && !entry->gid && !strcmp(entry->label, "u:r:zygote:s0");
}

void avm_peer_forked(void) {
    // Preserve the exact parent's slot, never its authority. This hook runs
    // before the child adopts its proctab slot and before either setcon.
    zygote_slot = registry && zygote_peer(self, getppid()) ? (int)(self - registry) : 0;
    self = NULL;
    if (!registry || registry->pid != getppid()) return;
    int pid = getpid();
    if (peers->server.pid == pid) {
        peers->server.published = 0;
        return;
    }
    for (int i = 1; i < PEER_MAX; i++) {
        int empty = 0;
        if (atomic_compare_exchange_strong(&registry[i].pid, &empty, pid)) {
            self = &registry[i];
            return;
        }
        if (empty == pid) {
            registry[i].published = 0;
            return;
        }
    }
}

// proctab_ident includes reaped PIDs. proctab_has alone also accepts the
// zero/zero starttime case. Require a live, readable, unchanged generation.
static int same_task(int pid, uint64_t start, int parent) {
    return pid > 0 && start && proctab_has(pid) && !proctab_zombie(pid) &&
           avm_peer_parent(pid) == parent && proctab_starttime(pid) == start;
}

int avm_peer_server_commit(void) {
    if (!registry || self || zygote_slot <= 0 || zygote_slot >= PEER_MAX ||
        !registry->published || !avm_init_tree() || !g_machine.fake_id ||
        !g_machine.no_proc || !g_machine.no_dev || !avm_is_system_server()) return -EACCES;
    const int pid = getpid(), parent = getppid();
    const char *domain = avm_current_context();
    const struct peer_identity *origin = &registry[zygote_slot];
    Cred credentials;
    cred_get(&g_machine, &credentials);
    if (!domain || strcmp(domain, server_domain) || gettid() != pid ||
        credentials.euid != 1000 || credentials.egid != 1000 ||
        !zygote_peer(origin, parent)) return -EACCES;
    for (int i = 0; i < PEER_MAX; ++i)
        if (registry[i].pid == pid) return -EEXIST; // including tombstones
    const uint64_t start = proctab_starttime(pid), parent_start = proctab_starttime(parent);
    if (!same_task(parent, parent_start, registry->pid) || !same_task(pid, start, parent) ||
        !origin->published || !avm_is_system_server()) return -EACCES;
    struct peer_identity *server = &peers->server;
    int empty = 0;
    if (!atomic_compare_exchange_strong(&server->pid, &empty, pid)) return -EEXIST;
    peers->parent_slot = zygote_slot;
    peers->parent_start = parent_start;
    peers->server_start = start;
    // The identity verifier checked real/effective/saved IDs and groups.
    server->uid = credentials.euid;
    server->gid = credentials.egid;
    memcpy(server->label, server_domain, sizeof server_domain);
    server->published = 1;
    return 0;
}

void avm_peer_commit(const char *context) {
    if (!registry) return;
    if (publish(context) < 0) {
        if (self) self->published = 0;
        int sink = openavm_trace_fd();
        if (sink >= 0) dprintf(sink, "OPENAVM_PEER pid=%d publish=denied\n", getpid());
    }
}

/* Also called by the interpreter's signal handler: atomic operations only. */
void avm_peer_reaped(int pid) {
    if (!registry || pid <= 0) return;
    for (int i = 1; i < PEER_MAX; ++i)
        if (registry[i].pid == pid) registry[i].published = 0;
    if (peers->server.published &&
        (peers->server.pid == pid || registry[peers->parent_slot].pid == pid))
        peers->server.published = 0;
}

static int live_child(pid_t pid) {
    // WNOWAIT leaves init's child-reaping semantics intact. Only direct
    // children can be checked this way, including the original Zygote.
    siginfo_t info = {0};
    int rc;
    do {
        rc = waitid(P_PID, (id_t)pid, &info, WEXITED | WNOHANG | WNOWAIT);
    } while (rc < 0 && errno == EINTR);
    return !rc && !info.si_pid;
}

static int property_endpoint(int fd) {
    // arm64emu's unix_path_in binds through a pinned directory descriptor.
    // Its number is no longer open. Check the name, never follow the path.
    struct sockaddr_un local = {0};
    socklen_t size = sizeof local;
    static const char prefix[] = "/proc/self/fd/";
    size_t off = offsetof(struct sockaddr_un, sun_path);
    if (getsockname(fd, (struct sockaddr *)&local, &size) || local.sun_family != AF_UNIX ||
        size > sizeof local || size <= off + sizeof prefix ||
        strnlen(local.sun_path, sizeof local.sun_path) + 1 != size - off ||
        strncmp(local.sun_path, prefix, sizeof prefix - 1)) return 0;
    const char *path = local.sun_path + sizeof prefix - 1;
    size_t digits = strspn(path, "0123456789");
    return digits && (!strcmp(path + digits, "/property_service_for_system") ||
                      !strcmp(path + digits, "/property_service"));
}

static const struct peer_identity *resolve_peer(pid_t pid, int fd) {
    if (!registry || !self || self->pid != getpid() || !self->published) return NULL;
    if (pid == getpid()) return self;
    if (pid == registry->pid && getppid() == pid && registry->published) return registry;
    if (self != registry) return NULL; /* only the founding process serves properties */
    const struct peer_identity *server = &peers->server;
    if (server->pid == pid) {
        const char *domain = avm_current_context();
        if (!server->published || !domain || strcmp(domain, "u:r:init:s0") ||
            !property_endpoint(fd)) return NULL;
        const struct peer_identity *origin = &registry[peers->parent_slot];
        int parent = origin->pid;
        if (!zygote_peer(origin, parent) || !live_child(parent) ||
            !same_task(parent, peers->parent_start, registry->pid) ||
            !same_task(pid, peers->server_start, parent) ||
            !origin->published || !server->published) return NULL;
        return server;
    }
    for (int i = 1; i < PEER_MAX; i++) {
        if (registry[i].pid != pid || !registry[i].published) continue;
        if (!live_child(pid) || !registry[i].published) return NULL;
        return &registry[i];
    }
    return NULL;
}

int avm_peer_enabled(void) { return registry != NULL; }

int avm_peer_get(CPU *cpu, int fd, int option, u64 value, u64 length, unsigned capacity) {
    if (!registry) return -ENOPROTOOPT;
    struct ucred peer = {0};
    socklen_t size = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size)) return -errno;
    const struct peer_identity *identity = size == sizeof peer && peer.pid > 0 && peer.uid == geteuid()
        ? resolve_peer(peer.pid, fd) : NULL;
    int sink = openavm_trace_fd();
    if (sink >= 0 && (!identity || option == SO_PEERSEC))
        dprintf(sink, "OPENAVM_PEER pid=%d peer=%d context=%s\n",
                getpid(), peer.pid, identity ? identity->label : "denied");
    if (!identity) return -EACCES;
    if (option == SO_PEERCRED) {
        uint32_t guest[3] = {(uint32_t)peer.pid, identity->uid, identity->gid};
        uint32_t n = capacity < sizeof guest ? capacity : sizeof guest;
        if (n && copy_to_guest(cpu, value, guest, n) < 0) return -EFAULT;
        return copy_to_guest(cpu, length, &n, sizeof n) < 0 ? -EFAULT : 0;
    }
    if (option != SO_PEERSEC) return -ENOPROTOOPT;
    const char *context = identity->label;
    uint32_t needed = (uint32_t)strlen(context) + 1;
    if (capacity >= needed && copy_to_guest(cpu, value, context, needed) < 0) return -EFAULT;
    if (copy_to_guest(cpu, length, &needed, sizeof needed) < 0) return -EFAULT;
    return capacity < needed ? -ERANGE : 0;
}
