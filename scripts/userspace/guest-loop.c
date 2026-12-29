/* SPDX-License-Identifier: AGPL-3.0-only */
/* Restricted bridge to AppOS LoopTable. The standalone bootstrap or an
 * authorized apexd child owns its controller. No host block device or ioctl. */
#include "openavm_binder.h"
#include "guest-exec.h"
#include <linux/loop.h>
#include <linux/fs.h>
#include <limits.h>
#include <stdio.h>
#include <sys/ioctl.h>

extern int avm_loop_ctl(uint32_t, int32_t);
extern int avm_loop_exists(uint32_t);
extern int avm_loop_open(uint32_t);
extern int avm_loop_close(uint32_t);
extern int avm_loop_ioctl(uint32_t, uint32_t, uint64_t, uint8_t *, size_t, int);

/* Match the trusted read-only snapshots produced by the stager. Slot assignment
 * belongs to apexd and is independent of directory or enumeration order. */
struct package {
    const char *module, *file, *mount, *fs;
    int extended, early;
    off_t length;
    uint64_t offset, size;
    struct stat archive, payload;
    int mounted;
};
#define APEX(name, version, ext, length, offset, size, fs, early) \
    { name, name ".apex", "/apex/" name "@" version, fs, ext, early, length, offset, size, {0}, {0}, 0 }
static struct package packages[] = {
#include "apex-packages.inc"
};
#undef APEX
#define PACKAGE_COUNT (sizeof packages / sizeof *packages)
enum { CONTROL = 2 * PACKAGE_COUNT, MAX_LOOP_FDS = 256 };
_Static_assert(PACKAGE_COUNT == 44 && CONTROL < UINT8_MAX, "Guest APEX inventory");
static char paths[CONTROL + 1][32] = { [CONTROL] = "/dev/loop-control" };
static struct stat nodes[CONTROL + 1];
static pid_t owner;
static int control(uint32_t cmd, int32_t arg);
static uint32_t readahead_sectors[CONTROL];
static uint8_t tracked[MAX_LOOP_FDS]; /* zero = no device, otherwise index + 1 */

static int loop_dir(void) {
    int flags = O_RDONLY | O_CLOEXEC | O_DIRECTORY | O_NOFOLLOW;
    int root = open(g_machine.rootfs, flags);
    if (root < 0) return -errno;
    int dev = openat(root, "dev", flags);
    int err = errno;
    close(root);
    if (dev < 0) return -err;
    if (mkdirat(dev, "block", 0700) && errno != EEXIST) {
        err = errno;
        close(dev);
        return -err;
    }
    int block = openat(dev, "block", flags);
    err = errno;
    close(dev);
    return block < 0 ? -err : block;
}

static int create_private(int dir, const char *leaf, struct stat *identity) {
    int fd = openat(dir, leaf, O_CREAT | O_EXCL | O_RDONLY | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) return -errno;
    int result = fstat(fd, identity) ? -errno : 0;
    close(fd);
    return result;
}

static int same_file(const struct stat *a, const struct stat *b) {
    return S_ISREG(a->st_mode) && a->st_nlink == 1 && a->st_uid == geteuid() &&
        a->st_dev == b->st_dev && a->st_ino == b->st_ino && a->st_size == b->st_size;
}

static const char *payload_tree(const struct package *pkg) {
    return !strcmp(pkg->module, "com.android.runtime") ? "content" : pkg->module;
}

static int apex_dir(int root, int extended) {
    const int flags = O_RDONLY | O_CLOEXEC | O_DIRECTORY | O_NOFOLLOW;
    int system = openat(root, extended ? "system_ext" : "system", flags);
    if (system < 0) return -errno;
    int apex = openat(system, "apex", flags);
    int err = errno;
    close(system);
    return apex < 0 ? -err : apex;
}

int avm_guest_loop_start(const char *rootfs) {
    int flags = O_RDONLY | O_CLOEXEC | O_DIRECTORY | O_NOFOLLOW;
    int root = open(rootfs, flags);
    if (root < 0) return -errno;
    int apex = apex_dir(root, 0);
    int ext = apex_dir(root, 1);
    int parent = openat(root, "openavm-runtime-payload", flags);
    int ok = apex >= 0 && parent >= 0 && (ext >= 0 || ext == -ENOENT);
    unsigned count = 0;
    for (unsigned i = 0; ok && i < PACKAGE_COUNT; ++i) {
        struct package *pkg = &packages[i];
        struct stat *file = &pkg->archive, *dir = &pkg->payload;
        int partition = pkg->extended ? ext : apex;
        if (partition < 0 || fstatat(partition, pkg->file, file, AT_SYMLINK_NOFOLLOW)) {
            if (pkg->early || (partition >= 0 && errno != ENOENT)) ok = 0;
            memset(file, 0, sizeof *file);
            continue;
        }
        ++count;
        ok = file->st_ino && same_file(file, file) && !(file->st_mode & 0222) &&
             file->st_size == pkg->length &&
             !fstatat(parent, payload_tree(pkg), dir, AT_SYMLINK_NOFOLLOW) &&
             S_ISDIR(dir->st_mode) && dir->st_uid == geteuid() && !(dir->st_mode & 0022);
    }
    if (apex >= 0) close(apex);
    if (ext >= 0) close(ext);
    if (parent >= 0) close(parent);
    /* Standalone bootstrap uses the six original packages. A partially
     * populated full inventory is never interpreted as a smaller image. */
    if (count != 6 && count != PACKAGE_COUNT) ok = 0;
    int dev = ok ? openat(root, "dev", flags) : -1;
    close(root);
    if (dev < 0) return -EACCES;
    int result = create_private(dev, "loop-control", &nodes[CONTROL]);
    close(dev);
    /* Preallocate a private node for every available AppOS slot. */
    for (int id = 0; !result && id < CONTROL; id++) {
        int n = snprintf(paths[id], sizeof paths[id], "/dev/block/loop%d", id);
        if (n < 0 || (size_t)n >= sizeof paths[id]) return -ENAMETOOLONG;
        int added = control(LOOP_CTL_ADD, id);
        if (added != id) result = added < 0 ? added : -EIO;
    }
    /* Allocate the nodes once. Each child inherits an unbound private
     * copy of the table. Mounts use the interpreter's shared BindTab. */
    if (!result && !avm_init_tree()) owner = getpid();
    return result;
}

void avm_guest_loop_claim(void) {
    if (!avm_init_tree() || owner || !nodes[CONTROL].st_ino) _exit(126);
    owner = getpid();
}

static int device(const char *name) {
    if (strncmp(name, "/dev/", 5)) return -1;
    for (int i = 0; i <= CONTROL; i++) if (!strcmp(paths[i], name)) return i;
    return -1;
}

int avm_guest_loop_check(const char *name) { return owner && device(name) >= 0; }

static struct package *bound_package(const struct loop_info64 *info) {
    for (unsigned i = 0; i < PACKAGE_COUNT; ++i) {
        const struct stat *st = &packages[i].archive;
        if (st->st_ino && st->st_dev == info->lo_device && st->st_ino == info->lo_inode)
            return &packages[i];
    }
    return NULL;
}

/* Pin the archive identity, exact read-only range, directory and versioned
 * destination as one unit. Never accept the caller's filename as identity. */
int avm_guest_loop_mount(CPU *cpu, const char *source, const char *target, const char *fstype,
                         unsigned long flags, const char *data) {
    int id = device(source);
    if (owner != getpid() || id < 0 || id >= CONTROL) return -EPERM;
    struct Machine *m = cpu->m;
    as_lock();
    struct loop_info64 info = {0};
    int status = avm_loop_ioctl(id, LOOP_GET_STATUS64, 0, (uint8_t *)&info, sizeof info, -1);
    struct package *pkg = bound_package(&info);
    if (!status && (flags != 1157 || *data)) status = -EPERM;
    if (!status && (!pkg || !(info.lo_flags & LO_FLAGS_READ_ONLY) ||
        strcmp(fstype, pkg->fs) || info.lo_offset != pkg->offset ||
        info.lo_sizelimit != pkg->size || strcmp(target, pkg->mount))) status = -EINVAL;
    char host[PATH_MAX];
    if (!status) {
        int n = snprintf(host, sizeof host, "%s/openavm-runtime-payload/%s", m->rootfs, payload_tree(pkg));
        struct stat dir;
        const struct stat *expected = &pkg->payload;
        if (n < 0 || (size_t)n >= sizeof host) status = -ENAMETOOLONG;
        else if (lstat(host, &dir) || dir.st_mode != expected->st_mode || dir.st_uid != expected->st_uid ||
                 dir.st_dev != expected->st_dev || dir.st_ino != expected->st_ino) status = -EACCES;
        else if (pkg->mounted) status = -EBUSY;
    }
    if (!status) status = avm_loop_open(id);
    if (!status) {
        status = bind_add(m, target, host, (unsigned)strlen(m->rootfs), 1, BIND_LOCK_RO | BIND_LOCKED);
        if (status >= 0) { pkg->mounted = 1; status = 0; }
        else if (avm_loop_close(id) < 0) status = -EIO;
    }
    int trace = openavm_trace_fd();
    if (trace >= 0) dprintf(trace, "OPENAVM_LOOP pid=%d device=%d offset=%llu size=%llu mount=%d module=%s\n",
        getpid(), id, (unsigned long long)info.lo_offset, (unsigned long long)info.lo_sizelimit,
        status, pkg ? pkg->module : "unknown");
    as_unlock();
    return status;
}

int avm_guest_loop_attach(int fd, const char *name) {
    if (fd < 0 || fd >= MAX_LOOP_FDS) return -EMFILE;
    int id = device(name);
    struct stat st;
    if (id < 0 || owner != getpid() || fstat(fd, &st)) return -ENODEV;
    as_lock();
    int error = -ENODEV;
    if (same_file(&st, &nodes[id]) && !tracked[fd]) {
        error = id == CONTROL ? 0 : avm_loop_open(id);
        if (!error) tracked[fd] = id + 1;
    }
    as_unlock();
    return error;
}

int avm_guest_loop_dup(int fd) {
    if (!owner || fd < 0 || fd >= MAX_LOOP_FDS) return 0;
    as_lock();
    int result = tracked[fd] ? -EOPNOTSUPP : 0;
    as_unlock();
    return result;
}

void avm_guest_loop_close(int fd) {
    if (!owner || fd < 0 || fd >= MAX_LOOP_FDS) return;
    as_lock();
    int id = (int)tracked[fd] - 1;
    tracked[fd] = 0;
    if (id >= 0 && id != CONTROL && avm_loop_close(id) < 0)
        fprintf(stderr, "OpenAVM: Guest loop close failed for %d\n", id);
    as_unlock();
}

/* The app's private placeholders mirror only devices that really exist in
 * the AppOS table. A placeholder cannot be used as a device backing. */
static int control(uint32_t cmd, int32_t arg) {
    if (cmd != LOOP_CTL_ADD && cmd != LOOP_CTL_GET_FREE && cmd != LOOP_CTL_REMOVE) return -ENOTTY;
    int dir = loop_dir();
    if (dir < 0) return dir;
    int result = avm_loop_ctl(cmd, arg);
    if (result >= 0) {
        int id = cmd == LOOP_CTL_REMOVE ? arg : result;
        if (id < 0 || id >= CONTROL) result = -EIO;
        else if (cmd == LOOP_CTL_REMOVE) {
            if (unlinkat(dir, paths[id] + strlen("/dev/block/"), 0)) result = -errno;
            memset(&nodes[id], 0, sizeof nodes[id]);
        } else if (!nodes[id].st_ino && avm_loop_exists(id) == 1) {
            int error = create_private(dir, paths[id] + strlen("/dev/block/"), &nodes[id]);
            if (error) {
                if (avm_loop_ctl(LOOP_CTL_REMOVE, id) < 0) error = -EIO;
                result = error;
            }
        }
    }
    close(dir);
    return result;
}

static int backing(int fd) {
    if (fd < 0 || fd >= fd_nofile_cap(&g_machine)) return -EBADF;
    int copy = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (copy < 0) return -errno;
    struct stat st;
    int flags = fcntl(copy, F_GETFL);
    if (flags >= 0 && (flags & (O_ACCMODE | O_PATH)) == O_RDONLY && !fstat(copy, &st)) {
        for (unsigned i = 0; i < PACKAGE_COUNT; ++i) {
            const struct stat *base = &packages[i].archive;
            if (same_file(&st, base) && st.st_mode == base->st_mode &&
                st.st_mtim.tv_sec == base->st_mtim.tv_sec && st.st_mtim.tv_nsec == base->st_mtim.tv_nsec)
                return copy;
        }
    }
    close(copy);
    return -EACCES;
}

/* Guest BLKRASET is a per-device sector count. Warm the requested prefix
 * of the actual read-only payload without touching a host block queue. */
static int set_read_ahead(int id, uint64_t sectors) {
    if (sectors > 2048) return -EINVAL;
    struct loop_info64 info = {0};
    int result = avm_loop_ioctl(id, LOOP_GET_STATUS64, 0, (uint8_t *)&info, sizeof info, -1);
    if (result) return result;
    const struct package *pkg = bound_package(&info);
    if (!pkg) return -EACCES;
    int flags = O_RDONLY | O_CLOEXEC | O_DIRECTORY | O_NOFOLLOW;
    int root = open(g_machine.rootfs, flags);
    if (root < 0) return -errno;
    int apex = apex_dir(root, pkg->extended);
    close(root);
    if (apex < 0) return apex;
    int file = openat(apex, pkg->file, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    close(apex);
    if (file < 0) return -EACCES;
    int fd = backing(file);
    close(file);
    if (fd < 0) return fd;
    uint64_t size = info.lo_sizelimit ? info.lo_sizelimit : (uint64_t)pkg->length - info.lo_offset;
    uint64_t count = sectors * 512;
    if (count > size) count = size;
    if (count) result = -posix_fadvise(fd, info.lo_offset, count, POSIX_FADV_WILLNEED);
    close(fd);
    if (!result) readahead_sectors[id] = sectors;
    return result;
}

static int block(CPU *cpu, int id, uint32_t cmd, uint64_t arg) {
    union {
        struct loop_config config;
        struct loop_info64 info;
        uint8_t bytes[304];
    } data = {0};
    _Static_assert(sizeof data.config == 304 && sizeof data.info == 232, "loop ABI");
    size_t input = 0, output = 0;
    switch (cmd) {
    case BLKRASET: return set_read_ahead(id, arg);
    case BLKRAGET: {
        uint64_t sectors = readahead_sectors[id];
        return !guest_access_ok(arg, sizeof sectors) || copy_to_guest(cpu, arg, &sectors, sizeof sectors)
            ? -EFAULT : 0;
    }
    case LOOP_SET_FD: case LOOP_CLR_FD: case LOOP_SET_BLOCK_SIZE: break;
    case LOOP_CONFIGURE: input = sizeof data.config; break;
    case LOOP_SET_STATUS64: input = sizeof data.info; break;
    case LOOP_GET_STATUS64: output = sizeof data.info; break;
    case BLKGETSIZE64: case BLKGETSIZE: output = 8; break;
    case BLKSSZGET: case BLKROGET: output = 4; break;
    default: return -ENOTTY;
    }
    if (input && (!guest_access_ok(arg, input) || copy_from_guest(cpu, data.bytes, arg, input))) return -EFAULT;
    if (output && !guest_access_ok(arg, output)) return -EFAULT;
    int fd = -1;
    if (cmd == LOOP_CONFIGURE || cmd == LOOP_SET_FD) {
        fd = backing(cmd == LOOP_CONFIGURE ? (int)data.config.fd : (int)arg);
        if (fd < 0) return fd;
    }
    int result = avm_loop_ioctl(id, cmd, arg, data.bytes, input + output, fd);
    if (fd >= 0) close(fd);
    if (!result && output && copy_to_guest(cpu, arg, data.bytes, output)) return -EFAULT;
    return result;
}

int avm_guest_loop_ioctl(CPU *cpu, int fd, u32 cmd, u64 arg, int *result) {
    if (!owner || fd < 0 || fd >= MAX_LOOP_FDS) return 0;
    as_lock();
    int id = (int)tracked[fd] - 1;
    if (id < 0) { as_unlock(); return 0; }
    struct stat st;
    if (getpid() != owner || fstat(fd, &st) || !same_file(&st, &nodes[id])) *result = -EBADF;
    else if (id == CONTROL) *result = control(cmd, (int32_t)arg);
    else *result = block(cpu, id, cmd, arg);
    int trace = openavm_trace_fd();
    if (trace >= 0) dprintf(trace, "OPENAVM_LOOP pid=%d device=%d cmd=%x result=%d\n",
                            getpid(), id, cmd, *result);
    as_unlock();
    return 1;
}
