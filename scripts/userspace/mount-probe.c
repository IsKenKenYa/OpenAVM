/* SPDX-License-Identifier: AGPL-3.0-only */
/* Debug-only Guest fixture for the OpenAVM mount watcher. Do not run on a
 * host. The upstream mountargs fixture checks arguments, not notifications. */
#include <errno.h>
#include <fcntl.h>
#include <linux/sched.h>
#include <stdio.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define TARGET "/dev/.openavm-mount-probe"
#define MOUNT_EVENTS (EPOLLERR | EPOLLPRI)
#define CHECK(step, expr) do { \
    errno = 0; \
    if (!(expr)) { \
        fprintf(stderr, "OPENAVM_MOUNT_PROBE_FAIL %s errno=%d\n", step, errno); \
        return 1; \
    } \
} while (0)

static int snapshot(int fd, const char *mode) {
    char table[8192];
    size_t used = 0;
    if (lseek(fd, 0, SEEK_SET) != 0) return 0;
    for (;;) {
        if (used == sizeof table - 1) { errno = EOVERFLOW; return 0; }
        ssize_t n = read(fd, table + used, sizeof table - 1 - used);
        if (n < 0) return 0;
        if (!n) break;
        used += n;
    }
    table[used] = 0;
    if (strncmp(table, "/dev/root / ", sizeof("/dev/root / ") - 1)) return 0;
    const char *entry = strstr(table, " " TARGET " ");
    if (!mode) return !entry;
    if (!entry) return 0;
    const char *opts = strchr(entry + sizeof(" " TARGET " ") - 1, ' ');
    return opts && !strncmp(opts + 1, mode, 2) && opts[3] == ',';
}

static int quiet(int ep) {
    struct epoll_event event;
    return epoll_wait(ep, &event, 1, 0) == 0;
}

static int event_is(int ep, uint64_t data, uint32_t flags) {
    struct epoll_event event;
    return epoll_wait(ep, &event, 1, 500) == 1 &&
           event.data.u64 == data && event.events == flags;
}

int main(void) {
    /* Fail closed before any mutation, including on a privileged Android
     * host. Require an isolated --no-proc root, a populated regular file
     * with the interpreter's mount format and the adapter's exact behavior. */
    char self[32];
    CHECK("isolated-guest", geteuid() == 0 &&
          readlink("/proc/self", self, sizeof self) < 0 && errno == ENOENT);
    int fd = open("/proc/mounts", O_RDONLY | O_CLOEXEC);
    struct stat st;
    CHECK("guest-mounts", fd >= 0 && !fstat(fd, &st) && S_ISREG(st.st_mode) &&
          st.st_size > 0 && snapshot(fd, NULL));
    /* Bionic realpath uses O_PATH then /proc/self/fd. Do not disclose
     * inherited descriptors or a replacement at a remembered pathname. */
    const char *file_path = "/tmp/openavm-realpath";
    char name[64], resolved[256];
    CHECK("hide-stdio", readlink("/proc/self/fd/1", resolved, sizeof resolved) < 0 && errno == ENOENT);
    int item = open(file_path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    CHECK("create-path", item >= 0 && !close(item));
    int held = open(file_path, O_PATH | O_CLOEXEC);
    CHECK("open-path", held >= 0);
    snprintf(name, sizeof name, "/proc/self/fd/%d", held);
    CHECK("read-guest-name", readlink(name, resolved, sizeof resolved) == (ssize_t)strlen(file_path) &&
          !memcmp(resolved, file_path, strlen(file_path)));
    CHECK("truncate-name", readlink(name, resolved, 2) == 2 && !memcmp(resolved, "/t", 2));
    CHECK("retire-name", !unlink(file_path));
    item = open(file_path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    CHECK("replace-path", item >= 0 && !close(item));
    CHECK("reject-replaced", readlink(name, resolved, sizeof resolved) < 0 && errno == ENOENT);
    CHECK("close-path", !close(held) && !unlink(file_path));
    CHECK("reject-closed", readlink(name, resolved, sizeof resolved) < 0 && errno == ENOENT);
    int ep = epoll_create1(EPOLL_CLOEXEC);
    CHECK("epoll", ep >= 0);
    struct epoll_event ev = { .events = EPOLLIN, .data.u64 = 7 };
    CHECK("unsupported", epoll_ctl(ep, EPOLL_CTL_ADD, fd, &ev) < 0 && errno == EOPNOTSUPP);
    ev.events = MOUNT_EVENTS;
    CHECK("add", !epoll_ctl(ep, EPOLL_CTL_ADD, fd, &ev) && quiet(ep));
    CHECK("duplicate", epoll_ctl(ep, EPOLL_CTL_ADD, fd, &ev) < 0 && errno == EEXIST);

    /* Intentionally share the data cookie with a normal readable descriptor. */
    int ordinary = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    struct epoll_event normal = { .events = EPOLLIN, .data.u64 = 7 };
    eventfd_t value;
    CHECK("ordinary", ordinary >= 0 && !epoll_ctl(ep, EPOLL_CTL_ADD, ordinary, &normal) &&
          !eventfd_write(ordinary, 1) && event_is(ep, 7, EPOLLIN) &&
          !eventfd_read(ordinary, &value) && value == 1 && quiet(ep));

    CHECK("mkdir", !mkdir(TARGET, 0700));
    CHECK("failed-unmount", umount2(TARGET, 0) < 0 && errno == EINVAL && quiet(ep));
    CHECK("tmpfs", !mount("tmpfs", TARGET, "tmpfs", MS_NOSUID | MS_NODEV | MS_NOEXEC, "mode=0700"));
    CHECK("mount-event", event_is(ep, 7, MOUNT_EVENTS) && quiet(ep));
    CHECK("rw", snapshot(fd, "rw"));
    ev.data.u64 = 9;
    CHECK("modify", !epoll_ctl(ep, EPOLL_CTL_MOD, fd, &ev));
    CHECK("remount", !mount(NULL, TARGET, NULL, MS_REMOUNT | MS_RDONLY, NULL));
    CHECK("remount-event", event_is(ep, 9, MOUNT_EVENTS) && quiet(ep));
    CHECK("ro", snapshot(fd, "ro"));
    CHECK("unmount", !umount2(TARGET, 0));
    CHECK("unmount-event", event_is(ep, 9, MOUNT_EVENTS) && quiet(ep));
    CHECK("removed", snapshot(fd, NULL));
    CHECK("delete", !epoll_ctl(ep, EPOLL_CTL_DEL, fd, NULL) &&
          epoll_ctl(ep, EPOLL_CTL_DEL, fd, NULL) < 0 && errno == ENOENT);
    CHECK("close-epoll", !epoll_ctl(ep, EPOLL_CTL_ADD, fd, &ev) && !close(ep));
    ep = epoll_create1(EPOLL_CLOEXEC);
    CHECK("close-mounts", ep >= 0 && !epoll_ctl(ep, EPOLL_CTL_ADD, fd, &ev) && !close(fd));
    fd = open("/proc/mounts", O_RDONLY | O_CLOEXEC);
    CHECK("reopen", fd >= 0 && !epoll_ctl(ep, EPOLL_CTL_ADD, fd, &ev) && quiet(ep));
    CHECK("cleanup-watch", !close(fd) && !close(ep) && !close(ordinary));

    const char *path = "/proc/self/ns/mnt";
    char first[48] = {0}, second[48] = {0}, current[48] = {0};
    int base = open(path, O_RDONLY | O_CLOEXEC);
    CHECK("namespace-base", base >= 0 && readlink(path, first, sizeof first - 1) > 0 &&
          !strncmp(first, "mnt:[", 5));
    CHECK("namespace-flags", syscall(SYS_setns, base, CLONE_NEWNET) < 0 && errno == EINVAL);
    CHECK("namespace-unshare", syscall(SYS_unshare, CLONE_NEWNS) == 0);
    int child = open(path, O_RDONLY | O_CLOEXEC);
    CHECK("namespace-child", child >= 0 && readlink(path, second, sizeof second - 1) > 0 &&
          strcmp(first, second) && !mount("tmpfs", TARGET, "tmpfs", MS_NOSUID, "mode=0700"));
    CHECK("namespace-restore", !syscall(SYS_setns, base, CLONE_NEWNS) &&
          readlink(path, current, sizeof current - 1) > 0 && !strcmp(first, current));
    fd = open("/proc/mounts", O_RDONLY | O_CLOEXEC);
    CHECK("namespace-isolated", fd >= 0 && snapshot(fd, NULL));
    CHECK("namespace-foreign", syscall(SYS_setns, fd, 0) < 0 && errno == EINVAL && !close(fd));
    CHECK("namespace-reenter", !syscall(SYS_setns, child, 0));
    fd = open("/proc/mounts", O_RDONLY | O_CLOEXEC);
    CHECK("namespace-retained", fd >= 0 && snapshot(fd, "rw") && !close(fd));
    CHECK("namespace-closed", !close(child) && syscall(SYS_setns, child, 0) < 0 && errno == EBADF);
    CHECK("cleanup", !umount2(TARGET, 0) && !syscall(SYS_setns, base, 0) &&
          !close(base) && !rmdir(TARGET));
    puts("OPENAVM_MOUNT_PROBE_OK");
    return 0;
}
