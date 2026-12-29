/* SPDX-License-Identifier: AGPL-3.0-only */
/* Included once by sys_file.c. The read end of an anonymous pipe identifies
 * a Guest mount table. Never open or join a kernel namespace. Only an
 * original token within this process or its forked copy is supported. */
#define AVM_MOUNT_PATH "/proc/self/ns/mnt"

static struct {
    int fd;
    dev_t dev;
    ino_t ino;
    struct BindTab *table;
} avm_tokens[32];

static int avm_mount_open(int flags) {
    if (flags & G_O_NOFOLLOW) return -ELOOP;
    if (flags & ~(O_CLOEXEC | G_O_LARGEFILE)) return -EOPNOTSUPP;
    int result = -EMFILE;
    as_lock();
    for (unsigned i = 0; i < sizeof avm_tokens / sizeof *avm_tokens; i++) {
        if (avm_tokens[i].table) continue;
        int fds[2];
        struct stat st;
        fdwin_enter();
        if (pipe2(fds, flags & O_CLOEXEC) < 0) {
            result = -errno;
        } else {
            close(fds[1]);
            if (fstat(fds[0], &st) < 0) {
                result = -errno;
                close(fds[0]);
            } else {
                avm_tokens[i].dev = st.st_dev;
                avm_tokens[i].ino = st.st_ino;
                avm_tokens[i].table = avm_mount_get();
                avm_tokens[i].fd = result = fds[0];
            }
        }
        fdwin_leave();
        break;
    }
    as_unlock();
    return result;
}

static struct BindTab *avm_mount_token(int fd, int forget) {
    struct BindTab *table = NULL;
    as_lock();
    for (unsigned i = 0; i < sizeof avm_tokens / sizeof *avm_tokens; i++) {
        if (!avm_tokens[i].table || avm_tokens[i].fd != fd) continue;
        struct stat st;
        if (!forget && !fstat(fd, &st) && st.st_dev == avm_tokens[i].dev &&
            st.st_ino == avm_tokens[i].ino) table = avm_tokens[i].table;
        else avm_tokens[i].table = NULL;
        break;
    }
    as_unlock();
    return table;
}

int avm_mount_select(int fd) {
    struct BindTab *table = avm_mount_token(fd, 0);
    if (!table) return fcntl(fd, F_GETFD) < 0 ? -EBADF : -EINVAL;
    avm_mount_enter(table);
    return 0;
}
