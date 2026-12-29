/* SPDX-License-Identifier: AGPL-3.0-only */
/* Deterministic host fixture for the real peer registry. No process, socket
 * or host /proc access is needed for the simulated lifecycle below. */
#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define OPENAVM_PEER_FIXTURE 1
#define pid_t int
#define id_t unsigned
typedef uint64_t u64;
typedef unsigned socklen_t;
typedef struct { int si_pid; } siginfo_t;
typedef struct { unsigned char data[128]; } CPU;
typedef struct { uint32_t euid, egid; } Cred;
static struct {
    int fake_id, no_dev, no_proc;
    Cred cred;
} g_machine = {1, 1, 1, {0, 0}};
#define cred_get(machine, out) (*(out) = (machine)->cred)
enum { INIT = 21, ZYGOTE = 22, SERVER = 23, HOST_UID = 10140 };
static int pid, ppid, tid, verified, child_status, missing, zombie;
static int parent[32];
static uint64_t start[32];
static const char *domain;
static int fixture_pid(void) { return pid; }
#define getpid() fixture_pid()
#define getppid() ppid
#define gettid() tid
#define geteuid() HOST_UID
#define MAP_FAILED ((void *)-1)
#define mmap(addr, len, prot, flags, fd, offset) calloc(1, len)
#define munmap(addr, len) free(addr)
#define openavm_trace_fd() (-1)
#define dprintf(...) assert(0)
static const char *avm_current_context(void) { return domain; }
static int avm_init_tree(void) { return 1; }
static int avm_is_system_server(void) { return verified && pid == SERVER; }
static int proctab_has(int p) { return missing != p; }
static int proctab_zombie(int p) { return zombie == p; }
static int avm_peer_parent(int p) { return parent[p]; }
static uint64_t proctab_starttime(int p) { return start[p]; }

#ifndef WNOWAIT
#define WNOWAIT 0x01000000
#endif
#ifndef WEXITED
#define WEXITED 4
#endif
#ifndef WNOHANG
#define WNOHANG 1
#endif
#define P_PID 1
static int waitid(int type, unsigned p, siginfo_t *info, int flags) {
    assert(type == P_PID && p == ZYGOTE && pid == INIT);
    assert(flags == (WNOHANG | WEXITED | WNOWAIT));
    if (child_status < 0) { errno = ECHILD; return -1; }
    info->si_pid = child_status;
    return 0;
}

enum { AF_UNIX = 1, SOL_SOCKET = 1, SO_PEERCRED = 17, SO_PEERSEC = 31 };
struct ucred { int pid; unsigned uid, gid; };
struct sockaddr { unsigned short family; };
struct sockaddr_un { unsigned short sun_family; char sun_path[108]; };
static struct ucred remote = {SERVER, HOST_UID, HOST_UID};
static const char *address;
static int getsockname(int fd, struct sockaddr *sa, socklen_t *size) {
    struct sockaddr_un *un = (struct sockaddr_un *)sa;
    assert(fd == 5 && *size == sizeof *un);
    if (!address) return -1;
    un->sun_family = AF_UNIX;
    size_t n = strlen(address) + 1;
    assert(n <= sizeof un->sun_path);
    memcpy(un->sun_path, address, n);
    *size = (socklen_t)(sizeof un->sun_family + n);
    return 0;
}
static int getsockopt(int fd, int level, int opt, void *data, socklen_t *size) {
    assert(fd == 5 && level == SOL_SOCKET && opt == SO_PEERCRED && *size == sizeof remote);
    memcpy(data, &remote, sizeof remote);
    return 0;
}
static int copy_to_guest(CPU *cpu, u64 dst, const void *src, size_t len) {
    assert(dst + len <= sizeof cpu->data);
    memcpy(cpu->data + dst, src, len);
    return 0;
}

#include "guest-peer.c"

static void setup(void) {
    pid = tid = INIT;
    ppid = 1;
    domain = "u:r:init:s0";
    g_machine.cred.euid = g_machine.cred.egid = 0;
    assert(!avm_peer_start());
    pid = tid = ZYGOTE;
    ppid = parent[ZYGOTE] = INIT;
    start[ZYGOTE] = 900;
    avm_peer_forked();
    domain = "u:r:zygote:s0";
    avm_peer_commit(domain);
    assert(self == &registry[1] && self->published);
    pid = tid = SERVER;
    ppid = parent[SERVER] = ZYGOTE;
    start[SERVER] = 901;
    avm_peer_forked();
    assert(!self && !peers->server.published);
    verified = 1;
    domain = server_domain;
    g_machine.cred.euid = g_machine.cred.egid = 1000;
    address = "/proc/self/fd/41/property_service_for_system";
}

static void as_init(void) {
    pid = tid = INIT;
    ppid = 1;
    domain = "u:r:init:s0";
    self = registry;
}

static int query(int option) {
    CPU cpu = {0};
    int rc = avm_peer_get(&cpu, 5, option, 4, 0, 96);
    if (rc) {
        for (unsigned i = 0; i < sizeof cpu.data; i++) assert(cpu.data[i] == 0);
    } else if (option == SO_PEERCRED) {
        const uint32_t expected[] = {12, SERVER, 1000, 1000};
        assert(!memcmp(cpu.data, expected, sizeof expected));
    } else {
        assert(!memcmp(cpu.data + 4, server_domain, sizeof server_domain));
    }
    return rc;
}

int main(void) {
    assert(avm_peer_server_commit() == -EACCES);
    setup();
    domain = server_startup;
    assert(avm_peer_server_commit() == -EACCES);
    domain = server_domain;
    verified = 0;
    assert(avm_peer_server_commit() == -EACCES);
    verified = 1;
    g_machine.cred.euid = 0;
    assert(avm_peer_server_commit() == -EACCES);
    g_machine.cred.euid = 1000;
    g_machine.cred.egid = 0;
    assert(avm_peer_server_commit() == -EACCES);
    g_machine.cred.egid = 1000;
    tid++;
    assert(avm_peer_server_commit() == -EACCES);
    tid--;
    start[SERVER] = 0;
    assert(avm_peer_server_commit() == -EACCES);
    start[SERVER] = 901;
    registry[2].pid = SERVER;
    assert(avm_peer_server_commit() == -EEXIST);
    registry[2].pid = 0;
    assert(!avm_peer_server_commit());
    assert(avm_peer_server_commit() == -EEXIST);
    assert(query(SO_PEERCRED) == -EACCES); // no inherited serving role
    as_init();
    assert(!query(SO_PEERCRED) && !query(SO_PEERSEC));
    assert(resolve_peer(ZYGOTE, 5) == &registry[1]);
    remote.uid++;
    assert(query(SO_PEERSEC) == -EACCES);
    remote.uid--;
    child_status = ZYGOTE;
    assert(query(SO_PEERSEC) == -EACCES);
    child_status = -1;
    assert(query(SO_PEERSEC) == -EACCES);
    child_status = 0;
    for (int p = ZYGOTE; p <= SERVER; ++p) {
        missing = p;
        assert(query(SO_PEERSEC) == -EACCES);
        missing = 0;
        zombie = p;
        assert(query(SO_PEERCRED) == -EACCES);
        zombie = 0;
        start[p]++;
        assert(query(SO_PEERSEC) == -EACCES);
        start[p]--;
        int saved = parent[p];
        parent[p] = -1;
        assert(query(SO_PEERSEC) == -EACCES);
        parent[p] = 1;
        assert(query(SO_PEERCRED) == -EACCES);
        parent[p] = saved;
    }
    address = NULL;
    assert(query(SO_PEERSEC) == -EACCES);
    address = "/proc/self/fd/47/zygote";
    assert(query(SO_PEERSEC) == -EACCES);
    address = "/proc/self/fd/47/property_service";
    assert(!query(SO_PEERSEC));
    avm_peer_reaped(SERVER);
    assert(query(SO_PEERCRED) == -EACCES && peers->server.pid == SERVER);
    free(peers);
    registry = self = NULL;
    setup();
    assert(!avm_peer_server_commit());
    as_init();
    avm_peer_reaped(ZYGOTE);
    assert(!peers->server.published && query(SO_PEERSEC) == -EACCES);
    free(peers);
    puts("Guest system_server property peer identity, generations and retirement passed");
    return 0;
}
