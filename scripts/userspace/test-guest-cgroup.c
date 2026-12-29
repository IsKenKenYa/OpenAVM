/* SPDX-License-Identifier: AGPL-3.0-only */
/* Test the C bridge with deterministic directory and AppOS call fixtures.
 * The Rust suite separately exercises membership in upstream cgtree. */
#include <assert.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>

#define OPENAVM_GUEST_LOOP 1
#define ZYGOTE_DOMAIN "u:r:zygote:s0"
#define O_RDONLY 0
#define O_WRONLY 1
#define O_ACCMODE 3
#define O_CREAT 64
#define O_TRUNC 512
#define G_O_LARGEFILE 0x20000
#define G_O_NOFOLLOW 0x8000
#define O_NOFOLLOW 0x8000
#define O_CLOEXEC 0x80000
#define O_DIRECTORY 0x4000
#define S_ISDIR(mode) ((mode) == 1)
#define stat fixture_stat
#define getpid() 42
#define getppid() 21
#define gettid() tid
#define geteuid() 10140
#define open fixture_open
#define close fixture_close
#define dprintf fixture_trace

struct stat { int st_uid, st_mode; };
static struct { int no_dev, no_proc; const char *rootfs; } g_machine = {1, 1, "/guest"};
static struct BindTab { int id; } tables[2];
static int index_ns, tid = 42, reject, mismatch, collision, closed, level;
static struct BindTab *avm_mount_get(void) { return tables + index_ns; }
static int avm_server_child(void) { return 1; }
static int avm_is_system_server(void) { return 0; }
static int zfd_context(void) { return 1; }
static const char *avm_current_context(void) { return ZYGOTE_DOMAIN; }
static int openavm_trace_fd(void) { return -1; }
static void fixture_trace(int fd, const char *format, ...) { (void)fd; (void)format; assert(0); }
static int avm_policy_permits(const char *ctx, const char *obj, const char *kind, const char *op) {
    assert(!strcmp(ctx, ZYGOTE_DOMAIN) && !strcmp(obj, "u:object_r:cgroup_v2:s0"));
    assert(kind && op);
    return reject;
}
static int fixture_open(const char *path, int flags) {
    assert(!strcmp(path, "/guest") && (flags & O_DIRECTORY) && (flags & O_NOFOLLOW));
    return 10;
}
static int mkdirat(int dir, const char *name, int mode) {
    static const char *const parts[] = {"sys", "fs", "cgroup", "system", "uid_1000", "pid_42"};
    assert(dir >= 10 && dir < 16 && !strcmp(parts[dir - 10], name) && mode == 0700);
    if (dir == collision || dir < 12) { errno = EEXIST; return -1; }
    return 0;
}
static int openat(int dir, const char *name, int flags) {
    assert(name && (flags & O_DIRECTORY) && (flags & O_NOFOLLOW));
    return dir + 1;
}
static void fixture_close(int fd) { assert(fd >= 10 && fd <= 16); ++closed; }
static int fstat(int fd, struct stat *st) {
    assert(fd > 10 && fd <= 16);
    *st = (struct stat){10140, 1};
    return 0;
}

enum { CG_SUBTREE, CG_PROCS };
static struct { int kind; } query;
static int transaction(int kind) { query.kind = kind; return 18; }
static int snapshot(const void *data, size_t size, size_t extent) {
    assert(data && size && size == extent); return 19;
}
#include "guest-cgroup.inc"

int avm_cg_start(int pid) { assert(pid == 42); return 0; }
int avm_cg_mkdir(int pid, int n) { assert(pid == 42 && n == level + 1); level = n; return 0; }
int avm_cg_write(int pid, int dir, int kind, const void *data, size_t len) {
    assert(pid == 42);
    if (kind == 2) { assert(dir == 1); return -EINVAL; }
    assert(kind == 1 && dir == 2);
    return len == 2 && !memcmp(data, "42", 2) ? 2 : -EPERM;
}
int avm_cg_read(int pid, int dir, int kind, void *out, size_t cap) {
    assert(pid == 42 && (dir == 0 || dir == 2) && kind == 3);
    return snprintf(out, cap, "0::/system/uid_1000/pid_%d\n", mismatch ? 43 : 42);
}
int main(void) {
    const char file[] = CG_UID "/pid_42/cgroup.procs";
    const int flags = O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | G_O_NOFOLLOW;
    int fd;
    collision = 12;
    assert(group_start() == -EEXIST && !group_ns && closed == 3);
    collision = 0;
    avm_group_start();
    assert(group_ns == &tables[0] && level == 2 && closed == 10);
    assert(group_start() == -EACCES);
    assert(!avm_group_member());
    assert(group_open(CG_UID "/pid_43/cgroup.procs", flags, &fd) && fd == -EACCES);
    assert(group_open(CG_UID "/pid_42/cgroup.kill", flags, &fd) && fd == -EACCES);
    assert(group_open(CG_UID "/cgroup.subtree_control", flags, &fd) && fd == 18);
    assert(group_write("+memory", 7) == -EINVAL);
    assert(group_open(file, flags, &fd) && fd == 18);
    assert(group_write("43", 2) == -EPERM);
    mismatch = 1;
    assert(group_write("42", 2) == -EIO);
    assert(!avm_group_member());
    mismatch = 0;
    assert(group_write("42", 2) == 2);
    assert(avm_group_member());
    assert(group_write("42", 2) == -EALREADY);
    assert(group_open("/proc/self/cgroup", O_RDONLY, &fd) && fd == 19);
    assert(!group_open("/proc/21/cgroup", O_RDONLY, &fd));
    tid = 43;
    assert(group_write("42", 2) == -EACCES);
    tid = 42;
    reject = 1;
    assert(group_open(file, flags, &fd) && fd == -EACCES);
    reject = 0;
    index_ns = 1;
    assert(!avm_group_member());
    assert(group_write("42", 2) == -EACCES);
    puts("Guest cgroup bridge checks passed");
    return 0;
}
