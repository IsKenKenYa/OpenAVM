/* SPDX-License-Identifier: AGPL-3.0-only */
/* Linear buffers for the Guest allocator, SF Mapper and isolated diagnostics. The driver
 * selector "vkms" routes minigbm to its upstream dumb-buffer backend.
 * No host DRM node, host DRM ioctl, KMS display, fence or hardware DMA. */
#include "openavm_binder.h"
#include "guest-exec.h"
#include "guest-policy.h"
#include <drm/drm.h>
#include <drm/drm_mode.h>
#include <linux/memfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <fcntl.h>
#include <stdio.h>
#include <pthread.h>

enum { CARDS = 4, HANDLES = 16, EXPORTS = 16, ALIGNMENT = 16384 };
/* The pinned AIDL NativeHandle carries pixels first, then the minigbm
 * reserved region. Allow room for Parcel duplicates, still bounded. */
enum { PIXELS = 0, METADATA = 1, METADATA_BYTES = 11372, MAX_PIXELS = 1024 * 1024 * 4,
       SERVICE_EXPORTS = 4 * HANDLES };
struct backing {
    int fd;
    dev_t dev;
    ino_t ino;
    uint64_t size;
};
struct exported {
    struct backing store;
    unsigned index;
    pid_t receiver; /* only the exact installed fd can be rolled back */
};
struct buffer {
    struct backing store;
    int card;
    uint32_t handle;
    int mappable;
};

static pid_t owner;
/* Set once before any Binder worker exists. Diagnostics stay single-threaded.
 * For ioctls, take the address space lock before this lock, never the reverse.
 * No Guest access while holding an fd window. */
enum drm_role { DIAGNOSTIC, ALLOCATOR, SF_MAPPER, COMPOSER_MAPPER };
static enum drm_role role;
static pthread_mutex_t drm_lock = PTHREAD_MUTEX_INITIALIZER;
static struct stat marker;
static int cards[CARDS];
static struct buffer buffers[HANDLES];
static struct exported exports[SERVICE_EXPORTS];
static struct backing incoming;
static uint32_t serial;

static int service_identity(enum drm_role service) {
    if (service == ALLOCATOR) return avm_is_allocator();
    if (service == COMPOSER_MAPPER) return avm_is_composer() && avm_has_mapper();
    return service == SF_MAPPER && avm_is_surfaceflinger() && avm_has_mapper();
}

static int active(void) {
    return owner && owner == getpid() &&
        (role == DIAGNOSTIC ? owner == gettid() : service_identity(role));
}

static void event(const char *name) {
    int log = openavm_trace_fd();
    if (log >= 0) dprintf(log, "OPENAVM_DRM pid=%d event=%s\n", getpid(), name);
}

static int start(const char *rootfs, enum drm_role service) {
    if (owner || !rootfs) return -1;
    const int flags = O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_DIRECTORY;
    int root = open(rootfs, flags);
    if (root < 0) return -1;
    int dev = openat(root, "dev", flags);
    if (dev < 0) { close(root); return -1; }
    int dri = openat(dev, "dri", flags);
    close(dev);
    if (dri < 0) { close(root); return -1; }
    int r = fstatat(dri, "card0", &marker, AT_SYMLINK_NOFOLLOW);
    struct stat directory;
    if (!r && service != DIAGNOSTIC && (fstat(dri, &directory) || directory.st_uid != getuid() ||
        avm_check_gpu_label(root, &directory) || avm_check_gpu_label(root, &marker))) r = -1;
    close(dri);
    close(root);
    if (r || !S_ISREG(marker.st_mode) || marker.st_nlink != 1 || marker.st_size ||
        marker.st_uid != getuid() || (marker.st_mode & 07777) != 0600) return -1;
    role = service;
    owner = getpid();
    return 0;
}

int avm_drm_start(const char *rootfs) {
    return start(rootfs, DIAGNOSTIC);
}

/* Each verified Guest executable owns an independent handle table. No
 * service may use the isolated diagnostics' Binder FD exchange. */
static int service_start(const char *rootfs, enum drm_role service) {
    const char *domain = avm_current_context();
    const char *expected = service == ALLOCATOR ? "u:r:hal_graphics_allocator_default:s0" :
                           service == COMPOSER_MAPPER ? "u:r:hal_graphics_composer_default:s0" :
                           "u:r:surfaceflinger:s0";
    const char *gpu = "u:object_r:gpu_device:s0";
    static const char *const perms[] = {"open", "read", "write", "getattr", "ioctl", "map"};
    if (!service_identity(service) || !domain || strcmp(domain, expected) ||
        !g_machine.no_dev || !g_machine.no_proc || !rootfs || strcmp(rootfs, g_machine.rootfs) ||
        getpid() != gettid()) {
        event("identity_denied");
        return -1;
    }
    if (avm_policy_permits(domain, gpu, "dir", "search")) {
        event("directory_denied");
        return -1;
    }
    for (size_t i = 0; i < sizeof perms / sizeof *perms; ++i) {
        if (avm_policy_permits(domain, gpu, "chr_file", perms[i])) {
            event("device_denied");
            return -1;
        }
    }
    if (start(rootfs, service)) {
        event("invalid_marker");
        return -1;
    }
    event("ready");
    return 0;
}

int avm_drm_allocator_start(const char *rootfs) {
    return service_start(rootfs, ALLOCATOR);
}

int avm_drm_mapper_start(const char *rootfs) {
    return service_start(rootfs, SF_MAPPER);
}

int avm_drm_composer_start(const char *rootfs) {
    return service_start(rootfs, COMPOSER_MAPPER);
}

static int card(int fd) {
    if (fd < 3) return 0;
    for (int i = 0; i < CARDS; ++i) if (cards[i] == fd) return 1;
    return 0;
}

static int same_node(int fd) {
    struct stat st;
    return !fstat(fd, &st) && st.st_dev == marker.st_dev && st.st_ino == marker.st_ino &&
        st.st_nlink == 1 && st.st_size == 0 && st.st_mode == marker.st_mode && st.st_uid == getuid();
}

int avm_drm_open(int fd, const char *path) {
    if (strcmp(path, "/dev/dri/card0")) return 0;
    if (!active() || fd < 3 || !same_node(fd) || (fcntl(fd, F_GETFL) & O_ACCMODE) != O_RDWR)
        return -EACCES;
    int result = -EMFILE;
    pthread_mutex_lock(&drm_lock);
    for (int i = 0; i < CARDS; ++i) if (!cards[i]) {
        cards[i] = fd;
        result = 0;
        break;
    }
    pthread_mutex_unlock(&drm_lock);
    if (!result && role != DIAGNOSTIC) event("card_open");
    return result;
}

static int live(const struct backing *s) {
    struct stat st;
    return s->fd >= 3 && !fstat(s->fd, &st) && S_ISREG(st.st_mode) && !st.st_nlink &&
        st.st_dev == s->dev && st.st_ino == s->ino && st.st_size == (off_t)s->size;
}

/* Under drm_lock, or on the sole thread of an isolated diagnostic. */
static struct exported *find_export(int fd) {
    int limit = (role == ALLOCATOR || role == SF_MAPPER) ? SERVICE_EXPORTS : EXPORTS;
    for (int i = 0; i < limit; ++i)
        if (exports[i].store.fd == fd) return &exports[i];
    return NULL;
}

static int track_export(struct backing store, unsigned index, pid_t receiver) {
    if (store.fd < 3 || find_export(store.fd)) return -EBADF;
    struct exported *slot = find_export(0);
    if (!slot) return -ENOSPC;
    *slot = (struct exported){store, index, receiver};
    return 0;
}

static void release_buffer(struct buffer *b) {
    if (live(&b->store)) fdheld_close(b->store.fd);
    *b = (struct buffer){0};
}

void avm_drm_close(int fd) {
    if (!active() || fd < 3) return;
    pthread_mutex_lock(&drm_lock);
    if (incoming.fd == fd) incoming = (struct backing){0};
    struct exported *slot = find_export(fd);
    if (slot) *slot = (struct exported){0};
    for (int i = 0; i < CARDS; ++i) if (cards[i] == fd) {
        cards[i] = 0;
        for (int j = 0; j < HANDLES; ++j) if (buffers[j].card == fd) release_buffer(&buffers[j]);
    }
    pthread_mutex_unlock(&drm_lock);
}

/* The broker also runs this check. Never rely on a guest-visible number,
 * name or expected length alone. Only the two pinned NativeHandle fields
 * are eligible. A freshly created metadata file is checked before resize. */
static int describe(int fd, unsigned index, uint64_t size, struct backing *out) {
    static const char *const names[] = {
        [PIXELS] = "/memfd:openavm-linear (deleted)",
        [METADATA] = "/memfd:openavm-gralloc-metadata (deleted)",
    };
    struct stat st;
    char path[48], name[64];
    if (index > METADATA || fd < 3 || fstat(fd, &st) || !S_ISREG(st.st_mode) ||
        st.st_nlink || st.st_uid != geteuid() || st.st_size != (off_t)size ||
        (fcntl(fd, F_GETFL) & O_ACCMODE) != O_RDWR || fcntl(fd, F_GETFD) != FD_CLOEXEC)
        return 0;
    snprintf(path, sizeof path, "/proc/self/fd/%d", fd);
    size_t n = strlen(names[index]);
    if (readlink(path, name, sizeof name) != (ssize_t)n || memcmp(name, names[index], n)) return 0;
    *out = (struct backing){fd, st.st_dev, st.st_ino, size};
    return 1;
}

static int valid_size(unsigned index, uint64_t size) {
    if (index == PIXELS) return size >= ALIGNMENT && size <= MAX_PIXELS && !(size % ALIGNMENT);
    return index == METADATA && size == METADATA_BYTES;
}

enum { SIZE_SEALS = F_SEAL_SEAL | F_SEAL_GROW | F_SEAL_SHRINK };

static int sealed_buffer(int fd, unsigned index, uint64_t size, struct backing *file) {
    /* Read the immutable size only after verifying the size seals. */
    return valid_size(index, size) && (fcntl(fd, F_GET_SEALS) & ~F_SEAL_EXEC) == SIZE_SEALS &&
        describe(fd, index, size, file);
}

int avm_drm_shared_buffer(int fd, unsigned index, uint64_t size) {
    struct backing file;
    return sealed_buffer(fd, index, size, &file);
}

int avm_drm_register_metadata(int fd) {
    struct backing file;
    if (role != ALLOCATOR || !active() || !describe(fd, METADATA, 0, &file) ||
        (fcntl(fd, F_GET_SEALS) & ~F_SEAL_EXEC) != 0) return -EACCES;
    /* minigbm's next ftruncate establishes the final length. live() rejects
     * transfers until it exactly matches the pinned metadata layout. */
    file.size = METADATA_BYTES;
    pthread_mutex_lock(&drm_lock);
    int result = track_export(file, METADATA, 0);
    pthread_mutex_unlock(&drm_lock);
    return result;
}

static int matches(const struct exported *slot, unsigned index, uint64_t size) {
    return slot && slot->index == index && slot->store.size == size && live(&slot->store);
}

static int take_locked(int fd, unsigned index, uint64_t size) {
    const struct exported *slot = find_export(fd);
    if (!matches(slot, index, size)) return -EBADF;
    int copy = fcntl(fd, F_DUPFD_CLOEXEC, 3);
    if (copy < 0) return -errno;
    struct backing snapshot = slot->store;
    snapshot.fd = copy;
    int error = 0;
    /* Check identity before applying irreversible seals. The original fd
     * can be a plain dup from the Parcel, the transmitted copy is CLOEXEC. */
    if (!live(&snapshot)) error = EBADF;
    else if (index == METADATA && (fcntl(copy, F_GET_SEALS) & ~F_SEAL_EXEC) == 0 &&
             fcntl(copy, F_ADD_SEALS, SIZE_SEALS) < 0) error = errno;
    if (!error && !avm_drm_shared_buffer(copy, index, size)) error = EACCES;
    if (error) {
        close(copy);
        return -error;
    }
    return fdheld_add(copy);
}

int avm_drm_take_buffer(int fd, unsigned index, uint64_t size) {
    if (role != ALLOCATOR || !active() || fd < 3 || !valid_size(index, size)) return -EACCES;
    pthread_mutex_lock(&drm_lock);
    fdwin_enter();
    int result = take_locked(fd, index, size);
    fdwin_leave();
    pthread_mutex_unlock(&drm_lock);
    return result;
}

int avm_drm_install_buffer(CPU *cpu, int fd, unsigned index, uint64_t size) {
    struct backing file;
    if (role != SF_MAPPER || !active() || !cpu || !sealed_buffer(fd, index, size, &file)) {
        if (fd >= 0) close(fd);
        return -EACCES;
    }
    if (!fd_within_limit(cpu, fd)) return -EMFILE;
    pthread_mutex_lock(&drm_lock);
    int result = track_export(file, index, gettid());
    pthread_mutex_unlock(&drm_lock);
    if (result) {
        close(fd);
        return result;
    }
    return fd;
}

int avm_drm_revoke_buffer(int fd, unsigned index, uint64_t size) {
    if (role != SF_MAPPER || !active() || fd < 3 || !valid_size(index, size)) return -EACCES;
    /* The caller records only this BINDER_WRITE_READ's pending installs.
     * A clone, reused number, unrelated thread or earlier close cannot match. */
    int result = -EBADF;
    pthread_mutex_lock(&drm_lock);
    struct exported *slot = find_export(fd);
    if (matches(slot, index, size) && slot->receiver == gettid()) {
        *slot = (struct exported){0};
        result = close(fd) ? -errno : 0;
    }
    pthread_mutex_unlock(&drm_lock);
    return result;
}

/* The private Binder diagnostic transports one size-sealed page only. */
int avm_drm_exportable(int fd) {
    return role == DIAGNOSTIC && active() && matches(find_export(fd), PIXELS, ALIGNMENT) &&
        avm_drm_shared_buffer(fd, PIXELS, ALIGNMENT);
}

int avm_drm_install(CPU *cpu, int fd) {
    struct backing file;
    if (role != DIAGNOSTIC || !active() || incoming.fd || !sealed_buffer(fd, PIXELS, ALIGNMENT, &file)) {
        close(fd);
        return -EACCES;
    }
    if (!fd_within_limit(cpu, fd)) return -EMFILE;
    int result = track_export(file, PIXELS, 0);
    if (result) {
        close(fd);
        return result;
    }
    incoming = file;
    return fd;
}

int avm_drm_revoke(int fd) {
    if (role != DIAGNOSTIC || !active() || fd != incoming.fd || !live(&incoming)) return -EBADF;
    avm_drm_close(fd);
    return close(fd) ? -errno : 0;
}

int avm_drm_dup(int oldfd, int newfd) {
    if (!active() || oldfd < 3) return 0;
    pthread_mutex_lock(&drm_lock);
    int result = card(oldfd) ? -EOPNOTSUPP : 0;
    /* AIDL and the mapper duplicate NativeHandle members independently.
     * Only a checked alias of the same inode inherits a file's index.
     * No duplicate inherits the broker's right to revoke the original. */
    if (!result && (role == ALLOCATOR || role == SF_MAPPER)) {
        const struct exported *source = find_export(oldfd);
        if (source) {
            struct backing alias = source->store;
            alias.fd = newfd;
            result = live(&source->store) && live(&alias) ?
                track_export(alias, source->index, 0) : -EBADF;
        }
    }
    pthread_mutex_unlock(&drm_lock);
    return result;
}

static struct buffer *find_buffer(int fd, uint32_t handle) {
    for (int i = 0; i < HANDLES; ++i) {
        struct buffer *b = &buffers[i];
        if (b->card == fd && b->handle == handle && handle && live(&b->store)) return b;
    }
    return NULL;
}

/* A handle owns a reference to a sealed-size memfd, independent of every
 * exported fd. Re-importing on the same open file returns the existing GEM
 * handle. New opens have separate namespaces and lifetime. */
static int acquire(int card_fd, uint64_t size, const struct backing *source,
                   struct buffer **out, int *fresh) {
    struct buffer *slot = NULL;
    for (int i = 0; i < HANDLES; ++i) {
        struct buffer *b = &buffers[i];
        if (!b->handle) slot = b;
        if (source && b->card == card_fd && b->store.dev == source->dev &&
            b->store.ino == source->ino && live(&b->store)) {
            *out = b;
            *fresh = 0;
            return 0;
        }
    }
    if (!slot || serial == UINT32_MAX) return -ENOSPC;
    struct stat st;
    fdwin_enter();
    const unsigned flags = MFD_CLOEXEC | MFD_ALLOW_SEALING;
    int fd = source ? fcntl(source->fd, F_DUPFD_CLOEXEC, 3) :
        (int)syscall(SYS_memfd_create, "openavm-linear", flags | MFD_NOEXEC_SEAL);
    if (!source && fd < 0 && errno == EINVAL)
        fd = (int)syscall(SYS_memfd_create, "openavm-linear", flags);
    int err = 0;
    if (fd < 0) err = errno;
    else if ((!source && (ftruncate(fd, (off_t)size) ||
                 fcntl(fd, F_ADD_SEALS, SIZE_SEALS))) ||
             fstat(fd, &st)) err = errno;
    else if (fd < 3 || st.st_nlink || st.st_size != (off_t)size ||
             (source && (source->ino != st.st_ino || source->dev != st.st_dev))) err = EACCES;
    if (err) {
        if (fd >= 0) close(fd);
    } else fdheld_add(fd);
    fdwin_leave();
    if (err) return -err;
    *slot = (struct buffer){ .store = { fd, st.st_dev, st.st_ino, size },
                             .card = card_fd, .handle = ++serial };
    *out = slot;
    *fresh = 1;
    return 0;
}

static int copyout(CPU *cpu, u64 arg, const void *src, size_t len) {
    return !guest_access_ok(arg, len) || copy_to_guest(cpu, arg, src, len) ? -EFAULT : 0;
}

/* libdrm calls VERSION twice. Return all three lengths even on a short
 * query and leave room for the terminators allocated by libdrm. */
static int version_field(CPU *cpu, char *dest, size_t *capacity, const char *text) {
    size_t len = strlen(text);
    size_t available = *capacity < len ? *capacity : len;
    *capacity = len;
    return dest && available ? copyout(cpu, (uintptr_t)dest, text, available) : 0;
}

#define INPUT(type, v) struct type v; \
    if (!guest_access_ok(arg, sizeof v) || copy_from_guest(cpu, &v, arg, sizeof v)) return -EFAULT

static int drm_command(CPU *cpu, int fd, u32 cmd, u64 arg) {
    if (!same_node(fd)) return -EBADF;
    switch (cmd) {
    case DRM_IOCTL_VERSION: {
        INPUT(drm_version, v);
        if (version_field(cpu, v.name, &v.name_len, "vkms") ||
            version_field(cpu, v.date, &v.date_len, "20261227") ||
            version_field(cpu, v.desc, &v.desc_len, "OpenAVM Guest linear buffers")) return -EFAULT;
        v.version_major = 1;
        v.version_minor = v.version_patchlevel = 0;
        return copyout(cpu, arg, &v, sizeof v);
    }
    case DRM_IOCTL_MODE_CREATE_DUMB: {
        INPUT(drm_mode_create_dumb, req);
        if (req.flags || !req.width || !req.height || req.width > 1024 || req.height > 1024 ||
            (req.bpp != 16 && req.bpp != 32)) return -EINVAL;
        req.pitch = req.width * (req.bpp / 8);
        req.size = ((uint64_t)req.pitch * req.height + ALIGNMENT - 1) & ~(uint64_t)(ALIGNMENT - 1);
        struct buffer *b;
        int fresh;
        int r = acquire(fd, req.size, NULL, &b, &fresh);
        if (r) return r;
        req.handle = b->handle;
        r = copyout(cpu, arg, &req, sizeof req);
        if (r) release_buffer(b);
        return r;
    }
    case DRM_IOCTL_MODE_MAP_DUMB: {
        INPUT(drm_mode_map_dumb, req);
        struct buffer *b = find_buffer(fd, req.handle);
        if (!b || req.pad) return -EINVAL;
        req.offset = (u64)b->handle * ALIGNMENT;
        int r = copyout(cpu, arg, &req, sizeof req);
        if (!r) b->mappable = 1;
        return r;
    }
    case DRM_IOCTL_PRIME_HANDLE_TO_FD: {
        INPUT(drm_prime_handle, req);
        struct buffer *b = find_buffer(fd, req.handle);
        if (!b || (req.flags & ~(DRM_CLOEXEC | DRM_RDWR))) return -EINVAL;
        struct exported *slot = find_export(0);
        if (!slot) return -ENOSPC;
        int out = fcntl(b->store.fd, F_DUPFD_CLOEXEC, 3);
        if (out < 0) return -errno;
        if (!fd_within_limit(cpu, out)) return -EMFILE;
        req.fd = out;
        int r = copyout(cpu, arg, &req, sizeof req);
        if (r) close(out);
        else {
            *slot = (struct exported){b->store, PIXELS, 0};
            slot->store.fd = out;
        }
        return r;
    }
    case DRM_IOCTL_PRIME_FD_TO_HANDLE: {
        INPUT(drm_prime_handle, req);
        if (req.flags || req.fd < 3) return -EINVAL;
        struct exported *slot = find_export(req.fd);
        if (!slot || slot->index != PIXELS || !live(&slot->store)) return -EBADF;
        struct buffer *b;
        int fresh;
        int r = acquire(fd, slot->store.size, &slot->store, &b, &fresh);
        if (r) return r;
        req.handle = b->handle;
        r = copyout(cpu, arg, &req, sizeof req);
        if (r && fresh) release_buffer(b);
        return r;
    }
    case DRM_IOCTL_GEM_CLOSE: {
        INPUT(drm_gem_close, req);
        if (req.pad) return -EINVAL;
        struct buffer *b = find_buffer(fd, req.handle);
        if (!b) return -ENOENT;
        release_buffer(b);
        return 0;
    }
    case DRM_IOCTL_MODE_DESTROY_DUMB: {
        INPUT(drm_mode_destroy_dumb, req);
        struct buffer *b = find_buffer(fd, req.handle);
        if (!b) return -ENOENT;
        release_buffer(b);
        return 0;
    }
    default: return -ENOTTY;
    }
}
#undef INPUT

int avm_drm_ioctl(CPU *cpu, int fd, u32 cmd, u64 arg, int *result) {
    if (!active()) return 0;
    as_lock();
    pthread_mutex_lock(&drm_lock);
    int ours = card(fd);
    if (ours) *result = drm_command(cpu, fd, cmd, arg);
    pthread_mutex_unlock(&drm_lock);
    as_unlock();
    if (ours && role != DIAGNOSTIC && cmd == DRM_IOCTL_VERSION && !*result) event("version");
    return ours;
}

/* Reuse the interpreter's mmap validation, limits and MAP_SHARED handling.
 * A token is valid only for the open card that issued it. */
static int map_locked(u64 *fd, u64 *offset, u64 size, int prot, int flags) {
    int device = (int)*fd;
    if (!card(device)) return 0;
    if (!same_node(device) || (flags & MAP_TYPE) != MAP_SHARED || prot & ~(PROT_READ | PROT_WRITE) ||
        !size || !*offset || *offset % ALIGNMENT || *offset / ALIGNMENT > UINT32_MAX) return -EINVAL;
    struct buffer *b = find_buffer(device, *offset / ALIGNMENT);
    if (!b || !b->mappable || size > b->store.size) return -EINVAL;
    int mapping = b->store.fd;
    if (role != DIAGNOSTIC) {
        /* A Binder worker can destroy the handle between this lookup and
         * mmap_locked. Pin a reference until the interpreter returns. */
        fdwin_enter();
        mapping = fdheld_add(fcntl(mapping, F_DUPFD_CLOEXEC, 3));
        int error = errno;
        fdwin_leave();
        if (mapping < 0) return -error;
    }
    *fd = (u64)mapping;
    *offset = 0;
    return role != DIAGNOSTIC;
}

int avm_drm_map(u64 *fd, u64 *offset, u64 size, int prot, int flags) {
    if (!active()) return 0;
    pthread_mutex_lock(&drm_lock);
    int result = map_locked(fd, offset, size, prot, flags);
    pthread_mutex_unlock(&drm_lock);
    return result;
}
