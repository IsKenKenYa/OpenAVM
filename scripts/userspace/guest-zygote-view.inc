/* SPDX-License-Identifier: AGPL-3.0-only */
/* Private Zygote descriptor directory. The backing directory is empty and
 * unlinked before delivery. Its contents come from actual Guest descriptor
 * operations and init's labelled endpoints, never a host proc directory. */
#include "guest-zygote-fd.h"

enum { ZFD_LIMIT = 256 };  /* fixed upstream FDNAME_N */
static pthread_mutex_t zfd_lock = PTHREAD_MUTEX_INITIALIZER;
static struct {
    dev_t dev;
    ino_t ino;
    int present;
} zfd_guest[ZFD_LIMIT];
static struct {
    struct stat inode;
    int fd, overflow;
    unsigned cursor;
    int sequential, eof, closed, sockets[2];
    unsigned named;
} zfd_view = { .fd = -1 };
static _Thread_local int zfd_closing = -1;

static int zfd_context(void) {
    const char *ctx = avm_current_context();
    return ctx && !strcmp(ctx, ZYGOTE_DOMAIN) && avm_init_tree() && avm_security_loaded();
}

void avm_zfd_acquired(int fd) {
    if (fd < 0 || !zfd_context() || openavm_trace_protected(fd)) return;
    struct stat st;
    pthread_mutex_lock(&zfd_lock);
    if (fd != zfd_view.fd) zfd_view.sequential = 0;
    if (fd >= ZFD_LIMIT || fstat(fd, &st)) {
        // No partial inventory when the fixed name table is exhausted.
        zfd_view.overflow = 1;
    } else {
        zfd_guest[fd].dev = st.st_dev;
        zfd_guest[fd].ino = st.st_ino;
        zfd_guest[fd].present = 1;
    }
    pthread_mutex_unlock(&zfd_lock);
}

static void zfd_forget(int fd) {
    zfd_closing = -1;
    if (fd < 0 || fd >= ZFD_LIMIT || !zfd_context()) return;
    pthread_mutex_lock(&zfd_lock);
    zfd_guest[fd].present = 0;
    if (fd == zfd_view.fd) {
        if (zfd_view.eof && matches(fd, &zfd_view.inode)) zfd_closing = fd;
        zfd_view.fd = -1;
    } else zfd_view.sequential = 0;
    pthread_mutex_unlock(&zfd_lock);
}

/* Bookkeeping also runs on replacement/dup. Only a successful close(2)
 * on the actual directory may complete the inventory. */
void avm_zfd_closed(int fd) {
    if (fd < 0 || fd != zfd_closing) return;
    zfd_closing = -1;
    pthread_mutex_lock(&zfd_lock);
    if (zfd_view.fd == -1 && zfd_view.sequential) zfd_view.closed = 1;
    pthread_mutex_unlock(&zfd_lock);
}

static int zfd_recorded(int fd) {
    struct stat st;
    return fd >= 0 && fd < ZFD_LIMIT && zfd_guest[fd].present && !openavm_trace_protected(fd) &&
        !fstat(fd, &st) &&
        zfd_guest[fd].dev == st.st_dev && zfd_guest[fd].ino == st.st_ino;
}

int avm_zfd_named(int fd) {
    if (!zfd_context()) return 0;
    pthread_mutex_lock(&zfd_lock);
    int owned = zfd_recorded(fd);
    pthread_mutex_unlock(&zfd_lock);
    return owned;
}

/* Match by socket identity, not the temporary directory number in the
 * translated AF_UNIX name from bind(). The parent has already closed it. */
int avm_zfd_sockname(int fd, struct sockaddr_storage *ss, socklen_t *len) {
    if (!zfd_context() || *len < sizeof(sa_family_t) || ss->ss_family != AF_UNIX) return 0;
    struct labelled_socket *slot = socket_label(fd);
    int which = slot ? slot->endpoint : 0;
    if (which != 1 && which != 2) return 0;
    const char *path = which == 1 ? "/dev/socket/zygote" : "/dev/socket/usap_pool_primary";
    struct sockaddr_un *un = (struct sockaddr_un *)ss;
    size_t n = strlen(path) + 1;
    memset(un, 0, sizeof *un);
    un->sun_family = AF_UNIX;
    memcpy(un->sun_path, path, n);
    *len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + n);
    pthread_mutex_lock(&zfd_lock);
    if (zfd_view.closed && zfd_view.sockets[which - 1] == fd)
        zfd_view.named |= 1u << (which - 1);
    pthread_mutex_unlock(&zfd_lock);
    return 1;
}

static int zfd_single(CPU *c) {
    return gettid() == getpid() &&
        __atomic_load_n(&c->m->as.nthreads, __ATOMIC_ACQUIRE) == 1;
}

static int zfd_ready(CPU *c) {
    if (!zfd_context() || !zfd_single(c)) return 0;
    pthread_mutex_lock(&zfd_lock);
    int ready = zfd_view.sequential && zfd_view.closed && zfd_view.named == 3 &&
                !zfd_view.overflow && zfd_view.fd == -1;
    for (int i = 0; ready && i < 2; ++i) {
        struct labelled_socket *s = socket_label(zfd_view.sockets[i]);
        ready = s && s->endpoint == i + 1;
    }
    pthread_mutex_unlock(&zfd_lock);
    return ready;
}

static int zfd_open(CPU *c, int flags) {
    if (!zfd_context() || !c->m->no_proc || !c->m->no_dev || gettid() != getpid() ||
        !c->m->rootfs[0] || !(flags & G_O_DIRECTORY) ||
        (flags & ~(O_CLOEXEC | G_O_DIRECTORY | G_O_LARGEFILE | G_O_NOFOLLOW)) != O_RDONLY)
        return -EACCES;
    if (!zfd_single(c)) return -EBUSY;
    pthread_mutex_lock(&zfd_lock);
    int fd = -1, error = EBUSY;
    int root;
    const char *dir = ".openavm-zfd";
    zfd_view.sequential = 0;
    if (zfd_view.overflow) { error = EOVERFLOW; goto done; }
    if (zfd_view.fd >= 0 && matches(zfd_view.fd, &zfd_view.inode)) goto done;
    root = open(c->m->rootfs, O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC | O_RDONLY);
    if (root < 0) { error = errno; goto done; }
    if (mkdirat(root, dir, 0700)) { error = errno; close(root); goto done; }
    fd = openat(root, dir, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    error = fd < 0 ? errno : 0;
    if (unlinkat(root, dir, AT_REMOVEDIR)) error = errno;
    close(root);
    if (fd < 0) goto done;
    if (fd >= ZFD_LIMIT || fd >= fd_nofile_cap(c->m)) error = EMFILE;
    if (error || fstat(fd, &zfd_view.inode) || !S_ISDIR(zfd_view.inode.st_mode) ||
        zfd_view.inode.st_uid != geteuid() || zfd_view.inode.st_nlink) {
        close(fd);
        if (!error) error = EIO;
        goto done;
    }
    zfd_view.fd = fd;
    zfd_view.cursor = 0;
    zfd_view.sequential = 1;
    zfd_view.closed = zfd_view.eof = zfd_view.named = 0;
    zfd_view.sockets[0] = zfd_view.sockets[1] = -1;
done:
    pthread_mutex_unlock(&zfd_lock);
    int log = openavm_trace_fd();
    if (log >= 0) dprintf(log, "OPENAVM_ZYGOTE pid=%d proc=fd result=%d\n", getpid(), -error);
    return error ? -error : fd;
}

static int zfd_valid(int fd) {
    return fd >= 0 && fd == zfd_view.fd && matches(fd, &zfd_view.inode);
}

int avm_zfd_directory(int fd) {
    if (!zfd_context()) return 0;
    pthread_mutex_lock(&zfd_lock);
    int hit = zfd_valid(fd);
    pthread_mutex_unlock(&zfd_lock);
    return hit;
}

int avm_zfd_seek(CPU *c, int fd, s64 offset, int whence, s64 *result) {
    if (!zfd_context()) return 0;
    pthread_mutex_lock(&zfd_lock);
    int hit = zfd_valid(fd);
    if (hit) {
        zfd_view.sequential = 0;
        if (!zfd_single(c)) *result = -EBUSY;
        else if (whence == SEEK_SET && offset >= 0 && offset <= ZFD_LIMIT)
            *result = zfd_view.cursor = (unsigned)offset;
        else if (whence == SEEK_CUR && offset == 0) *result = zfd_view.cursor;
        else *result = -EINVAL;
    }
    pthread_mutex_unlock(&zfd_lock);
    return hit;
}

int avm_zfd_dents(CPU *c, int fd, u64 dest, size_t len, s64 *result) {
    if (!zfd_context()) return 0;
    pthread_mutex_lock(&zfd_lock);
    if (!zfd_valid(fd)) { pthread_mutex_unlock(&zfd_lock); return 0; }
    if (zfd_view.overflow || !zfd_single(c)) {
        zfd_view.sequential = 0;
        *result = zfd_view.overflow ? -EOVERFLOW : -EBUSY;
        pthread_mutex_unlock(&zfd_lock);
        return 1;
    }
    unsigned sockets = 0, entries = 0;
    size_t used = 0;
    *result = 0;
    for (unsigned i = zfd_view.cursor; i < ZFD_LIMIT; ++i) {
        struct labelled_socket *slot = socket_label((int)i);
        int bound = slot && (slot->endpoint == 1 || slot->endpoint == 2);
        if (i > 2 && (int)i != fd && !bound && !zfd_recorded((int)i)) continue;
        if (i <= 2 && fcntl((int)i, F_GETFD) < 0) continue;
        uint8_t row[32];
        size_t n = avm_zygote_dirent(row, sizeof row, i, 1u + i);
        if (!n || n > len - used) { if (!used) *result = -EINVAL; break; }
        if (copy_to_guest(c, dest + used, row, n) < 0) {
            zfd_view.sequential = 0;
            if (!used) *result = -EFAULT;
            break;
        }
        used += n;
        ++entries;
        if (bound) {
            ++sockets;
            int *endpoint = &zfd_view.sockets[slot->endpoint - 1];
            if (*endpoint != -1 || i <= 2) zfd_view.sequential = 0;
            *endpoint = (int)i;
        }
        zfd_view.cursor = i + 1;
    }
    if (used) *result = (s64)used;
    else if (*result < 0 || !len) zfd_view.sequential = 0;
    else if (zfd_view.sockets[0] > 2 && zfd_view.sockets[1] > 2) zfd_view.eof = 1;
    pthread_mutex_unlock(&zfd_lock);
    int log = openavm_trace_fd();
    if (entries && log >= 0)
        dprintf(log, "OPENAVM_ZYGOTE pid=%d fd_entries=%u bound_sockets=%u\n",
                getpid(), entries, sockets);
    return 1;
}
