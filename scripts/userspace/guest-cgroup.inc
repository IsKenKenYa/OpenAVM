/* SPDX-License-Identifier: AGPL-3.0-only */
/* One Guest's post-fork cgroup v2 membership, backed by AppOS cgtree.
 * Directory iteration uses empty directories in the disposable Guest root.
 * Control files never open for writing on the filesystem. No host cgroup
 * is consulted or changed. No scheduling or memory limit is implied. */
#ifdef OPENAVM_GUEST_LOOP
#define CG_ROOT "/sys/fs/cgroup"
#define CG_UID CG_ROOT "/system/uid_1000"
int avm_cg_start(int pid);
int avm_cg_mkdir(int pid, int level);
int avm_cg_write(int pid, int level, int kind, const void *bytes, size_t len);
int avm_cg_read(int pid, int level, int kind, void *out, size_t cap);

static struct BindTab *group_ns;
static _Atomic int group_joined;
static char group_path[96];
static const char cgroup_type[] = "u:object_r:cgroup_v2:s0";

static void group_trace(const char *op, int result) {
    int fd = openavm_trace_fd();
    if (fd >= 0) dprintf(fd, "OPENAVM_SERVER pid=%d parent=%d cgroup=%s result=%d\n",
                         getpid(), getppid(), op, result);
}

static int group_owner(void) {
    return group_ns && group_ns == avm_mount_get() && avm_server_child() &&
           getpid() == gettid() && zfd_context();
}

int avm_group_member(void) {
    return group_joined && group_ns && group_ns == avm_mount_get() && avm_server_child();
}

static int group_start(void) {
    if (!avm_server_child() || group_ns || !g_machine.no_proc || !g_machine.no_dev ||
        !g_machine.rootfs[0] || getpid() != gettid() || !zfd_context()) return -EACCES;
    int n = snprintf(group_path, sizeof group_path, CG_UID "/pid_%d", getpid());
    if (n < 0 || (size_t)n >= sizeof group_path) return -EOVERFLOW;
    if (avm_policy_permits(ZYGOTE_DOMAIN, cgroup_type, "dir", "create") ||
        avm_policy_permits(ZYGOTE_DOMAIN, cgroup_type, "dir", "add_name")) return -EACCES;
    int result = avm_cg_start(getpid());
    if (result) return result;
    /* Open each fixed component relative to the previous one. Never trust
     * a pre-existing hierarchy, a symlink, or a path supplied by the Guest. */
    int flags = O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW;
    int dir = open(g_machine.rootfs, flags);
    if (dir < 0) return -errno;
    /* Pre-provision empty groups for this single approved child. Only
     * its own cgroup.procs write can move the process into the group. */
    const char *const parts[] = { "sys", "fs", "cgroup", "system", "uid_1000",
                                  strrchr(group_path, '/') + 1 };
    for (unsigned i = 0; i < sizeof parts / sizeof parts[0]; ++i) {
        if (mkdirat(dir, parts[i], 0700) && (i >= 2 || errno != EEXIST)) {
            result = -errno;
            break;
        }
        int next = openat(dir, parts[i], flags);
        if (next < 0) { result = -errno; break; }
        close(dir);
        dir = next;
        struct stat st;
        if (fstat(dir, &st) || st.st_uid != geteuid() || !S_ISDIR(st.st_mode)) {
            result = -EACCES;
            break;
        }
        if (i >= 4 && (result = avm_cg_mkdir(getpid(), (int)i - 3))) break;
    }
    close(dir);
    if (!result) group_ns = avm_mount_get();
    return result;
}

void avm_group_start(void) {
    group_trace("setup", group_start());
}

static int group_open(const char *path, int flags, int *out) {
    if (!avm_server_child()) return 0;
    int proc = !strcmp(path, "/proc/self/cgroup");
    if (!proc && strncmp(path, CG_ROOT "/", sizeof CG_ROOT)) return 0;
    int mode = flags & ~(O_CLOEXEC | G_O_LARGEFILE | G_O_NOFOLLOW);
    const char *leaf = strrchr(path, '/');
    size_t size = (size_t)(leaf - path);
    int level = size == sizeof CG_UID - 1 && !memcmp(path, CG_UID, size) ? 1 :
                size == strlen(group_path) && !memcmp(path, group_path, size) ? 2 : 0;
    int procs = !strcmp(leaf, "/cgroup.procs");
    int subtree = !strcmp(leaf, "/cgroup.subtree_control");
    if (!proc && !procs && !subtree && !(mode & (O_CREAT | O_TRUNC | O_ACCMODE))) return 0;
    *out = -EACCES;
    if (!group_ns || group_ns != avm_mount_get() || (!proc && (!level || (!procs && !subtree)))) return 1;
    const char *ctx = avm_current_context();
    if (!ctx || (!group_owner() && !avm_is_system_server())) return 1;
    if (!proc && avm_policy_permits(ctx, cgroup_type, "file", "open")) return 1;
    if (mode == O_RDONLY) {
        if (!proc && avm_policy_permits(ctx, cgroup_type, "file", "read")) return 1;
        char buf[256];
        int n = avm_cg_read(getpid(), level, proc ? 3 : procs ? 1 : 2, buf, sizeof buf);
        *out = n < 0 ? n : (size_t)n <= sizeof buf ? snapshot(buf, n, n) : -EOVERFLOW;
    } else if (!proc && group_owner() && (mode == (O_WRONLY | O_CREAT | O_TRUNC) || mode == O_WRONLY) &&
               ((procs && level == 2) || (subtree && level == 1)) &&
               !avm_policy_permits(ctx, cgroup_type, "file", "write")) {
        *out = transaction(procs ? CG_PROCS : CG_SUBTREE);
    }
    return 1;
}

static int group_write(const char *input, size_t len) {
    if (!group_owner() || len > 64 || avm_policy_permits(ZYGOTE_DOMAIN, cgroup_type, "file", "write"))
        return -EACCES;
    int procs = query.kind == CG_PROCS;
    if (procs && group_joined) return -EALREADY;
    int rc = avm_cg_write(getpid(), procs ? 2 : 1, procs ? 1 : 2, input, len);
    if (procs && rc > 0) {
        char actual[128], expected[128];
        int n = snprintf(expected, sizeof expected, "0::%s\n", group_path + strlen(CG_ROOT));
        int got = avm_cg_read(getpid(), 2, 3, actual, sizeof actual);
        if (rc != (int)len || n <= 0 || (size_t)n >= sizeof expected || got != n ||
            memcmp(actual, expected, n)) rc = -EIO;
        else group_joined = 1;
    }
    group_trace(procs ? "membership" : "subtree", rc);
    return rc;
}
#else
void avm_group_start(void) {}
int avm_group_member(void) { return 0; }
#endif
