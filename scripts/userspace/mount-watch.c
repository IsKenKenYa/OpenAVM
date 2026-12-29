/* SPDX-License-Identifier: AGPL-3.0-only */
/* One init mount listener and one waiting thread in this runner process.
 * Keep the ordinary Guest epoll untouched: Guest data is arbitrary, so no
 * cookie value could safely identify our event in the Guest's own queue. */
#include "mount-watch.h"
#include <sys/eventfd.h>
#include <stdio.h>

static struct {
    _Atomic pid_t owner;
    int epfd, mounts, wake, queue;
    int waiting, closing;
    uint64_t data;
} watch;

static int active(void) {
    return watch.owner == getpid() && !watch.closing;
}

static void signal_change(void) {
    int r;
    do r = eventfd_write(watch.wake, 1); while (r < 0 && errno == EINTR);
    /* A saturated counter already has a pending change. */
    if (r < 0 && errno != EAGAIN) perror("OpenAVM mount notification");
}

void avm_mount_changed(void) {
    /* Early command-line bindings precede initialization of the address space. */
    if (!watch.owner) return;
    as_lock();
    if (active()) signal_change();
    as_unlock();
}

static void release_watch(void) {
    fdheld_close(watch.queue);
    fdheld_close(watch.wake);
    watch.owner = 0;
}

static void stop_watch(void) {
    if (watch.waiting) {
        watch.closing = 1;
        signal_change();
    } else release_watch();
}

int avm_mount_watched(int fd) {
    as_lock();
    int r = active() && (fd == watch.epfd || fd == watch.mounts);
    as_unlock();
    return r;
}

void avm_mount_close(int fd) {
    as_lock();
    if (active() && (fd == watch.epfd || fd == watch.mounts)) stop_watch();
    as_unlock();
}

static int add_watch(int epfd, int fd, uint64_t data) {
    fdwin_enter();
    int wake = fdheld_add(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK));
    int queue = wake < 0 ? -1 : fdheld_add(epoll_create1(EPOLL_CLOEXEC));
    int err = errno;
    fdwin_leave();
    if (queue < 0) goto fail;
    /* Validate the target as an actual epoll instance without consuming any
     * Guest events. The fresh eventfd has never been registered with it. */
    if (epoll_ctl(epfd, EPOLL_CTL_DEL, wake, NULL) == 0 || errno != ENOENT) {
        err = errno ? errno : EINVAL;
        goto fail;
    }
    struct epoll_event ev = { .events = EPOLLIN, .data.fd = epfd };
    if (epoll_ctl(queue, EPOLL_CTL_ADD, epfd, &ev) < 0) { err = errno; goto fail; }
    ev.data.fd = wake;
    if (epoll_ctl(queue, EPOLL_CTL_ADD, wake, &ev) < 0) { err = errno; goto fail; }
    watch.epfd = epfd;
    watch.mounts = fd;
    watch.data = data;
    watch.queue = queue;
    watch.wake = wake;
    watch.waiting = watch.closing = 0;
    watch.owner = getpid();
    return 0;
fail:
    fdheld_close(queue);
    fdheld_close(wake);
    return -err;
}

int avm_mount_ctl(int epfd, int op, int fd, const struct epoll_event *ev) {
    if (op != EPOLL_CTL_ADD && op != EPOLL_CTL_MOD && op != EPOLL_CTL_DEL) return -EINVAL;
    if (op != EPOLL_CTL_DEL && !ev) return -EFAULT;
    if (op != EPOLL_CTL_DEL && ev->events != (EPOLLPRI | EPOLLERR)) return -EOPNOTSUPP;
    as_lock();
    int same = active() && epfd == watch.epfd && fd == watch.mounts;
    int ret = 0;
    if (op == EPOLL_CTL_ADD) {
        if (same) ret = -EEXIST;
        else if (watch.owner) ret = -EOPNOTSUPP;
        else ret = add_watch(epfd, fd, ev->data.u64);
    } else if (!same) ret = -ENOENT;
    else if (op == EPOLL_CTL_MOD) watch.data = ev->data.u64;
    else stop_watch();
    as_unlock();
    return ret;
}

int avm_mount_wait(int epfd, struct epoll_event *events, int count, int ms, const sigset_t *mask) {
    as_lock();
    if (!active() || epfd != watch.epfd) {
        as_unlock();
        return epoll_pwait(epfd, events, count, ms, mask);
    }
    if (watch.waiting) { as_unlock(); errno = EOPNOTSUPP; return -1; }
    watch.waiting = 1;
    int queue = watch.queue;
    as_unlock();

    struct epoll_event ready;
    int r = epoll_pwait(queue, &ready, 1, ms, mask);
    int err = errno;
    as_lock();
    watch.waiting = 0;
    if (watch.closing) {
        release_watch();
        r = -1;
        err = EINTR;
    } else if (r > 0 && ready.data.fd == watch.wake) {
        eventfd_t changes;
        if (eventfd_read(watch.wake, &changes) < 0) {
            r = -1;
            err = errno;
        } else {
            events[0].events = EPOLLPRI | EPOLLERR;
            events[0].data.u64 = watch.data;
        }
    } else if (r > 0) {
        /* The inner epoll is ready. Drain it once without waiting again. */
        as_unlock();
        return epoll_pwait(epfd, events, count, 0, mask);
    }
    as_unlock();
    errno = err;
    return r;
}
