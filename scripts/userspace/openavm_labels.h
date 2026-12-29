/* SPDX-License-Identifier: AGPL-3.0-only */
/* Modified arm64emu-user xattr adapter for one disposable Guest root.
 * Property areas are created 0444. Store their labels separately, never
 * on the phone's security xattrs. Only immutable bootstrap labels are
 * supported. This does not implement general SELinux enforcement. */
#include "guest-dir-labels.h"
#include <stdatomic.h>

/* One reference per listed directory, retained until this short-lived init exits.
 * Prevent inode reuse even on devices where statx omits birth times. */
static _Atomic int label_refs[sizeof avm_data_dirs / sizeof *avm_data_dirs];
static _Atomic pid_t label_owner;

int openavm_label_protected(int fd) {
    if (fd < 128 || label_owner != getpid()) return 0;
    for (size_t i = 0; i < sizeof label_refs / sizeof *label_refs; ++i)
        if (label_refs[i] == fd) return 1;
    return 0;
}

static int openavm_dir_identity(struct avm_data_dir *dir, int fd, int created) {
    size_t i = dir - avm_data_dirs;
    unsigned mask = STATX_BASIC_STATS | STATX_BTIME;
    struct statx st = {0};
    if (syscall(SYS_statx, fd, "", AT_EMPTY_PATH, mask, &st) < 0) return -errno;
    if (created) {
        int ref = fcntl(fd, F_DUPFD_CLOEXEC, 128);
        if (ref < 0) return -errno;
        int result = avm_data_dir_check(dir, &st, geteuid(), 1);
        if (result) close(ref);
        else {
            label_owner = getpid();
            label_refs[i] = ref;
        }
        return result;
    }
    int ref = label_refs[i];
    if (!openavm_label_protected(ref)) return -ENODATA;
    struct statx held = {0};
    if (syscall(SYS_statx, ref, "", AT_EMPTY_PATH, mask, &held) < 0) return -errno;
    int result = avm_data_dir_check(dir, &held, geteuid(), 0);
    return result ? result : avm_data_dir_check(dir, &st, geteuid(), 0);
}

/* Called after a successful Guest mkdirat and on path-based getfilecon.
 * Use the interpreter's pinned parent. Never follow a substituted symlink,
 * relabel a pre-existing directory, or accept Guest-provided labels. */
static int openavm_data_label(CPU *c, const PathPin *pin, int created,
                              u64 value, u64 size, u64 *out) {
    struct avm_data_dir *dir = avm_data_dir_for(c->m->rootfs, pin->host, pin->name, pin->pinned);
    if (!dir || !avm_data_label_init()) return 0;
    int result = 0;
    if (dir->parent) {
        /* Verify the pinned parent is still the directory created by init. */
        result = openavm_dir_identity(dir->parent, pin->dfd, 0);
    }
    if (!result) {
        int fd = openat(pin->dfd, pin->name, O_DIRECTORY | O_NOFOLLOW | O_PATH | O_CLOEXEC);
        if (fd < 0) result = -errno;
        else {
            result = openavm_dir_identity(dir, fd, created);
            close(fd);
        }
    }
    if (!created) {
        size_t len = strlen(dir->label) + 1;
        if (!result && size && size < len) result = -ERANGE;
        if (!result && size && copy_to_guest(c, value, dir->label, len) < 0) result = -EFAULT;
        *out = result ? (u64)(s64)result : (u64)len;
    }
    int trace = openavm_trace_fd();
    if (trace >= 0) dprintf(trace, "OPENAVM_LABEL pid=%d path=%s op=%s result=%d\n",
                            getpid(), dir->path, created ? "create" : "read", result);
    return 1;
}

static ssize_t openavm_label(CPU *c, const char *host, int fd, int follow,
                             void *buf, size_t size, int writing, int flags) {
    struct stat st;
    if ((host ? (follow ? stat(host, &st) : lstat(host, &st)) : fstat(fd, &st)) < 0)
        return -1;
    if (!S_ISREG(st.st_mode) || st.st_uid != geteuid() || st.st_nlink != 1 ||
        (writing && (host || flags || !size || size > 4096 || st.st_size != 0))) {
        errno = writing ? EOPNOTSUPP : ENODATA;
        return -1;
    }
    char leaf[80];
    snprintf(leaf, sizeof leaf, ".label-%llx-%llx",
             (unsigned long long)st.st_dev, (unsigned long long)st.st_ino);
    int dir = open(c->m->rootfs, O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC | O_RDONLY);
    if (dir < 0) return -1;
    int mode = writing ? O_WRONLY | O_CREAT | O_EXCL : O_RDONLY | O_NONBLOCK;
    int file = openat(dir, leaf, mode | O_CLOEXEC | O_NOFOLLOW, 0600);
    int err = errno;
    close(dir);
    if (file < 0) {
        errno = !writing && err == ENOENT ? ENODATA : err;
        return -1;
    }
    ssize_t result = -1;
    if (writing) {
        ssize_t count = write(file, buf, size);
        if (count == (ssize_t)size) result = 0;
        else if (count >= 0) errno = EIO;
    } else if (fstat(file, &st) == 0) {
        if (!S_ISREG(st.st_mode) || st.st_size > 4096) errno = ENODATA;
        else if (!size) result = st.st_size;
        else if (size < (size_t)st.st_size) errno = ERANGE;
        else result = read(file, buf, st.st_size);
    }
    err = errno;
    if (close(file) < 0 && result >= 0) return -1;
    errno = err;
    return result;
}
