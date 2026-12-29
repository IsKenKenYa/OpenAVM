/* SPDX-License-Identifier: AGPL-3.0-only */
/* Host-only, deterministic descriptor fixture. Exercise the real view, not
 * Android's syscalls. No host file, process or socket is opened by this test. */
#include "guest-zygote-fd.h"
#include "guest-socket-label.h"
#include <assert.h>

#ifdef _WIN32
/* The production translation unit supplies pthread.h. Make accidental
 * re-entry and missing unlocks visible in the single-threaded fixture. */
typedef int pthread_mutex_t;
#define PTHREAD_MUTEX_INITIALIZER 0
static void pthread_mutex_lock(int *lock) { assert(!*lock); *lock = 1; }
static void pthread_mutex_unlock(int *lock) { assert(*lock); *lock = 0; }
#else
#include <pthread.h>
#endif

typedef uint64_t u64;
typedef int64_t s64;
typedef struct {
    int no_proc, no_dev, cap;
    const char *rootfs;
    struct { int nthreads; } as;
} Machine;
typedef struct { Machine *m; } CPU;
static Machine machine = {1, 1, 256, "/guest", {1}};
static CPU cpu = {&machine};
static int tid = 42, authorized = 1;
static const char *avm_current_context(void) { return authorized ? ZYGOTE_DOMAIN : NULL; }
static int avm_init_tree(void) { return 1; }
static int avm_security_loaded(void) { return 1; }
static int fd_nofile_cap(Machine *m) { return m->cap; }
static int openavm_trace_fd(void) { return -1; }
static int openavm_trace_protected(int fd) { return fd == 5; }
static void fixture_log(int fd, const char *fmt, ...) { (void)fd; (void)fmt; assert(0); }
#define dprintf fixture_log
#define getpid() 42
#define gettid() tid
#define geteuid() 10140

/* Linux ABI subset consumed by the view. Keep the CRT's stat types separate. */
#define dev_t uint64_t
#define ino_t uint64_t
#define stat fixture_stat
struct stat { dev_t st_dev; ino_t st_ino; unsigned st_mode, st_uid, st_nlink; };
enum { ROOT = 10, VIEW = 11, DIRECTORY = 0040000 };
static struct stat table[256];
static int exists(int fd) { return fd >= 0 && fd < 256 && table[fd].st_ino; }
static int fixture_fstat(int fd, struct stat *out) {
    if (!exists(fd)) return -1;
    *out = table[fd];
    return 0;
}
static int matches(int fd, const struct stat *id) {
    return exists(fd) && table[fd].st_dev == id->st_dev && table[fd].st_ino == id->st_ino;
}
#define fstat fixture_fstat
#define fcntl(fd, cmd) (exists(fd) ? 0 : -1)
#define S_ISDIR(mode) ((mode) == DIRECTORY)
#define G_O_DIRECTORY 0x4000
#define G_O_NOFOLLOW 0x8000
#define G_O_LARGEFILE 0x20000
#define O_RDONLY 0
#define O_CLOEXEC 0x80000
#define O_DIRECTORY G_O_DIRECTORY
#define O_NOFOLLOW G_O_NOFOLLOW
#define AT_REMOVEDIR 0x200

static int fixture_open(const char *path, int flags) {
    assert(!strcmp(path, "/guest") && (flags & O_DIRECTORY) && (flags & O_NOFOLLOW));
    assert(!exists(ROOT));
    table[ROOT] = (struct stat){7, 91, DIRECTORY, geteuid(), 1};
    return ROOT;
}
static int mkdirat(int root, const char *path, int mode) {
    assert(root == ROOT && exists(root) && !strcmp(path, ".openavm-zfd") && mode == 0700);
    return 0;
}
static int openat(int root, const char *path, int flags) {
    assert(root == ROOT && exists(root) && !strcmp(path, ".openavm-zfd"));
    assert((flags & O_NOFOLLOW) && (flags & O_CLOEXEC) && !exists(VIEW));
    table[VIEW] = (struct stat){7, 92, DIRECTORY, geteuid(), 1};
    return VIEW;
}
static int unlinkat(int root, const char *path, int flags) {
    assert(root == ROOT && exists(root) && !strcmp(path, ".openavm-zfd"));
    assert(flags == AT_REMOVEDIR && exists(VIEW));
    table[VIEW].st_nlink = 0;
    return 0;
}
static int fixture_close(int fd) {
    assert(exists(fd));
    table[fd].st_ino = 0;
    return 0;
}
#define open fixture_open
#define close fixture_close

#define AF_UNIX 1
typedef uint16_t sa_family_t;
typedef uint32_t socklen_t;
struct sockaddr_storage { sa_family_t ss_family; char padding[126]; };
struct sockaddr_un { sa_family_t sun_family; char sun_path[108]; };
struct labelled_socket { struct stat id; int endpoint; };
static struct labelled_socket labels[2];
static struct labelled_socket *socket_label(int fd) {
    for (unsigned i = 0; i < 2; ++i)
        if (matches(fd, &labels[i].id)) return labels + i;
    return NULL;
}

static unsigned char image[256];
static int copy_to_guest(CPU *c, u64 dest, const void *src, size_t count) {
    assert(c == &cpu);
    if (dest > sizeof image || count > sizeof image - dest) return -EFAULT;
    memcpy(image + dest, src, count);
    return 0;
}

#include "guest-zygote-view.inc"

static s64 seek_view(s64 offset, int whence) {
    s64 result = -999;
    assert(avm_zfd_seek(&cpu, VIEW, offset, whence, &result));
    return result;
}
static s64 read_view(u64 dest, size_t size) {
    s64 result = -999;
    assert(avm_zfd_dents(&cpu, VIEW, dest, size, &result));
    return result;
}
static void check_socket(int fd, const char *expected) {
    union { struct sockaddr_storage ss; struct sockaddr_un un; } addr, original;
    memset(&addr, 0, sizeof addr);
    addr.un.sun_family = AF_UNIX;
    static const char backing[] = "/proc/self/fd/77/private";
    memcpy(addr.un.sun_path, backing, sizeof backing);
    original = addr;
    socklen_t len = sizeof addr;
    if (expected) {
        assert(avm_zfd_sockname(fd, &addr.ss, &len));
        assert(addr.un.sun_family == AF_UNIX && !strcmp(addr.un.sun_path, expected));
        assert(len == offsetof(struct sockaddr_un, sun_path) + strlen(expected) + 1);
    } else {
        assert(!avm_zfd_sockname(fd, &addr.ss, &len));
        assert(len == sizeof addr && !memcmp(&addr, &original, sizeof addr));
    }
    addr.ss.ss_family = 2;
    assert(!avm_zfd_sockname(fd, &addr.ss, &len));
    addr.ss.ss_family = AF_UNIX;
    len = 1;
    assert(!avm_zfd_sockname(fd, &addr.ss, &len));
}

int main(void) {
    const int flags = G_O_DIRECTORY | O_CLOEXEC | G_O_LARGEFILE;
    for (int i = 0; i < ROOT; ++i) table[i] = (struct stat){7, 100u + i, 0, geteuid(), 1};
    table[255] = table[3]; /* independent descriptor referring to the same inode */
    labels[0] = (struct labelled_socket){table[6], 1};
    labels[1] = (struct labelled_socket){table[7], 2};
    authorized = 0;
    avm_zfd_acquired(4);
    assert(zfd_open(&cpu, flags) == -EACCES);
    check_socket(6, NULL);
    authorized = 1;
    assert(zfd_open(&cpu, flags | 1) == -EACCES);
    assert(zfd_open(&cpu, O_RDONLY) == -EACCES);
    ++tid;
    assert(zfd_open(&cpu, flags) == -EACCES);
    --tid;
    machine.as.nthreads = 2;
    assert(zfd_open(&cpu, flags) == -EBUSY);
    machine.as.nthreads = 1;
    machine.cap = VIEW;
    assert(zfd_open(&cpu, flags) == -EMFILE && !exists(ROOT) && !exists(VIEW));
    machine.cap = 256;
    assert(zfd_open(&cpu, flags) == VIEW && !exists(ROOT) && !table[VIEW].st_nlink);
    assert(avm_zfd_directory(VIEW) && !avm_zfd_directory(4));
    assert(zfd_open(&cpu, flags) == -EBUSY);

    avm_zfd_acquired(3);
    avm_zfd_acquired(5); /* protected trace, even if reported as acquired */
    avm_zfd_acquired(8);
    avm_zfd_acquired(9);
    avm_zfd_acquired(255);
    assert(avm_zfd_named(3) && avm_zfd_named(255));
    assert(!avm_zfd_named(4) && !avm_zfd_named(5));
    table[8].st_dev++;
    table[9].st_ino++;
    assert(!avm_zfd_named(8) && !avm_zfd_named(9));
    check_socket(6, "/dev/socket/zygote");
    check_socket(7, "/dev/socket/usap_pool_primary");
    check_socket(4, NULL);
    labels[1].endpoint = 0;
    check_socket(7, NULL);
    labels[1].endpoint = 2;
    table[7].st_dev++;
    check_socket(7, NULL);
    table[7].st_dev--;

    s64 untouched = -999;
    assert(!avm_zfd_dents(&cpu, 4, 0, sizeof image, &untouched) && untouched == -999);
    machine.as.nthreads = 2;
    assert(read_view(0, sizeof image) == -EBUSY && seek_view(0, SEEK_CUR) == -EBUSY);
    machine.as.nthreads = 1;
    ++tid;
    assert(read_view(0, sizeof image) == -EBUSY && seek_view(1, SEEK_SET) == -EBUSY);
    --tid;
    assert(read_view(0, 23) == -EINVAL && seek_view(0, SEEK_CUR) == 0);
    assert(read_view(sizeof image, 24) == -EFAULT && seek_view(0, SEEK_CUR) == 0);
    assert(read_view(sizeof image - 24, 48) == 24 && seek_view(0, SEEK_CUR) == 1);
    assert(seek_view(0, SEEK_SET) == 0);
    const char *names[] = {"0", "1", "2", "3", "6", "7", "11", "255"};
    const size_t count = sizeof names / sizeof names[0];
    assert(read_view(0, sizeof image) == (s64)(count * 24));
    for (size_t i = 0; i < count; ++i) {
        unsigned char *row = image + 24 * i;
        assert(row[16] == 24 && !row[17] && row[18] == 10);
        assert(!strcmp((char *)row + 19, names[i]));
    }
    assert(read_view(0, sizeof image) == 0 && seek_view(0, SEEK_CUR) == 256);
    assert(seek_view(-1, SEEK_SET) == -EINVAL && seek_view(257, SEEK_SET) == -EINVAL);
    assert(seek_view(3, SEEK_SET) == 3);
    zfd_forget(3);
    assert(!avm_zfd_named(3) && avm_zfd_named(255));
    assert(read_view(0, 24) == 24 && !strcmp((char *)image + 19, "6"));
    assert(seek_view(0, SEEK_CUR) == 7);
    zfd_forget(VIEW);
    close(VIEW);
    avm_zfd_closed(VIEW);
    assert(!zfd_ready(&cpu));
    for (int pass = 0; pass < 5; pass++) {
        assert(zfd_open(&cpu, flags) == VIEW);
        avm_zfd_acquired(VIEW);
        if (pass == 0) assert(seek_view(5, SEEK_SET) == 5);
        if (pass == 1) assert(read_view(0, 1) == -EINVAL);
        if (pass == 2) assert(read_view(0, sizeof image) > 0); /* no EOF */
        else while (read_view(0, 24) > 0) {}
        assert(!zfd_ready(&cpu));
        zfd_forget(VIEW);
        close(VIEW);
        if (pass != 3) avm_zfd_closed(VIEW);
        check_socket(6, "/dev/socket/zygote");
        assert(!zfd_ready(&cpu));
        check_socket(7, "/dev/socket/usap_pool_primary");
        assert(zfd_ready(&cpu) == (pass == 4));
    }
    machine.as.nthreads = 2;
    assert(!zfd_ready(&cpu));
    machine.as.nthreads = 1;
    table[7].st_dev++;
    assert(!zfd_ready(&cpu));
    table[7].st_dev--;
    assert(zfd_ready(&cpu));
    avm_zfd_acquired(3);
    assert(!zfd_ready(&cpu));
    assert(zfd_open(&cpu, flags) == VIEW);
    avm_zfd_acquired(ZFD_LIMIT);
    assert(!avm_zfd_named(ZFD_LIMIT) && read_view(0, sizeof image) == -EOVERFLOW);
    zfd_forget(VIEW);
    assert(!avm_zfd_directory(VIEW));
    close(VIEW);
    assert(zfd_open(&cpu, flags) == -EOVERFLOW);
    puts("Guest Zygote descriptor ownership, directory cursor and socket fixture passed");
    return 0;
}
