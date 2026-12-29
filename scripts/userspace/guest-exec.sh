#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Apply only to the verified interpreter after guest-metadata.sh.
set -euo pipefail
cp "$(dirname "$0")"/{guest-exec.c,guest-exec.h,guest-server.h,guest-uevent.c,guest-uevent-buffer.h,guest-gralloc-memfd.h,guest-display-channel.h} src/
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/main.c
+++ b/src/main.c
@@ -844 +844,17 @@
-    char **gargv_in = &argv[i + 1];
+    char **gargv_in = &argv[i + 1];
+    /* Modified by OpenAVM. Only the launcher, never the Guest envp, may
+     * request the fixed transition after validating the platform policy. */
+    const char *permit = getenv("OPENAVM_GUEST_POLICY");
+    int fixed_init = m->no_dev && m->no_proc && !strcmp(prog, "/system/bin/init") &&
+                     argc - i == 3 && !strcmp(gargv_in[1], "second_stage");
+    int fixed_manager = m->no_dev && m->no_proc && !strcmp(prog, "/system/bin/servicemanager") &&
+                        argc - i == 2;
+    extern int avm_security_start(const char *, int);
+    int authorized = permit != NULL;
+    if (permit && ((!fixed_init && !fixed_manager) || strcmp(permit, "1") ||
+        unsetenv("OPENAVM_GUEST_POLICY"))) return 126;
+    if (fixed_init && !authorized) {
+        extern int avm_init_identity(const char *, int);
+        if (avm_init_identity(rootfs, authorized)) return 126;
+    }
+    if (authorized && avm_security_start(rootfs, fixed_manager)) return 126;
--- a/src/sys_misc.c
+++ b/src/sys_misc.c
@@ -733 +733,5 @@
-SYSDEF(memfd_create) {
+/* Modified by OpenAVM. Keep gralloc metadata separate from ordinary memfds. */
+#ifdef OPENAVM_GUEST_LOOP
+#include "guest-gralloc-memfd.h"
+#endif
+SYSDEF(memfd_create) {
@@ -741,2 +745,6 @@
     if (n < 0) return (u64)(s64)n;
+#ifdef OPENAVM_GUEST_LOOP
+    int metadata = avm_gralloc_memfd(c, name, (size_t)n, a1);
+    if (metadata) return (u64)(s64)metadata;
+#endif
     int r = -1;
--- a/src/sys_file.c
+++ b/src/sys_file.c
@@ -2064 +2064,6 @@
-SYSDEF(openat) {
+/* Modified by OpenAVM. Only pre-authorized Guest attributes. */
+#include "guest-exec.h"
+#include "guest-display-channel.h"
+SYSDEF(openat) {
+    int attr_result;
+    if (avm_attr_open(c, a1, (int)a2, &attr_result)) return (u64)(s64)attr_result;
@@ -2105 +2109,3 @@
-    int hflags = oflags_g2h(gflags);
+    int hflags = oflags_g2h(gflags);
+    if (avm_init_tree() && !strcmp(canon, "/dev/kmsg") && (hflags & O_ACCMODE) == O_WRONLY)
+        hflags = (hflags & ~O_TRUNC) | O_APPEND;
@@ -2222 +2228,3 @@
-int fd_track_dup(struct Machine *m, int oldfd, int newfd) {
+int fd_track_dup(struct Machine *m, int oldfd, int newfd) {
+    if (avm_attr_is_exec(oldfd)) return -EOPNOTSUPP;
+    if (avm_uevent_receiver(oldfd)) return -EOPNOTSUPP;
@@ -2230 +2238,7 @@
-    mfd_track_dup(oldfd, newfd);
+#ifdef OPENAVM_GUEST_LOOP
+    if ((r = avm_display_dup(oldfd, newfd)) < 0) {
+        fd_track_close(m, newfd);
+        return r;
+    }
+#endif
+    mfd_track_dup(oldfd, newfd);
@@ -2235 +2249,6 @@
-void fd_track_close(struct Machine *m, int fd) {
+void fd_track_close(struct Machine *m, int fd) {
+    avm_attr_close(fd);
+    avm_uevent_close(fd);
+#ifdef OPENAVM_GUEST_LOOP
+    avm_display_close(fd);
+#endif
@@ -2288 +2298,4 @@
-SYSDEF(write) {
+SYSDEF(write) {
+    if (avm_attr_is_exec((int)a0)) return (u64)(s64)avm_attr_write(c, a1, a2);
+    int result;
+    if (avm_uevent_write(c, (int)a0, a1, a2, &result)) return (u64)(s64)result;
@@ -2723 +2730,14 @@
-    if (c->m->no_proc && !strcmp(gpath, AVM_MOUNT_PATH)) {
+    if (c->m->no_proc && !strncmp(gpath, "/proc/self/fd/", 14)) {
+        int fd = proc_own_fd_path(gpath);
+        extern int avm_guest_fd_name(struct Machine *, int, char *);
+        char name[PATH_MAX];
+        if (!avm_guest_fd_name(c->m, fd, name)) return (u64)(s64)-ENOENT;
+        size_t out = strnlen(name, cap);
+        return copy_to_guest(c, a2, name, out) < 0 ? (u64)(s64)-EFAULT : out;
+    }
+    if (c->m->no_proc && avm_init_tree() && !strcmp(gpath, "/proc/self/exe")) {
+        const char *path = c->m->exec_path;
+        size_t out = strnlen(path, cap);
+        return copy_to_guest(c, a2, path, out) < 0 ? (u64)(s64)-EFAULT : out;
+    }
+    if (c->m->no_proc && !strcmp(gpath, AVM_MOUNT_PATH)) {
--- a/src/path.c
+++ b/src/path.c
@@ -156 +156 @@
-    if (!canon || !canon[0] || strlen(canon) >= PATH_MAX || bind_count() == 0) {
+    if (!canon || !canon[0] || strlen(canon) >= PATH_MAX || (bind_count() == 0 && !g_machine.no_proc)) {
@@ -191 +191,21 @@
-int fdname_get(struct Machine *m, int fd, const char *host_target, char *canon_out) {
+/* Modified by OpenAVM. Bionic realpath uses an O_PATH fd. Only resolve a
+ * remembered Guest name whose pinned inode is still the open file. Never
+ * expose or open the host's procfs, or translate an inherited descriptor. */
+int avm_guest_fd_name(struct Machine *m, int fd, char *name) {
+    struct stat open_st, path_st;
+    if (fd < 0 || fd >= FDNAME_N || !m->no_proc || !m->no_dev ||
+        !fdname_read(fd, name) || name[0] != '/' || fstat(fd, &open_st) ||
+        !(S_ISDIR(open_st.st_mode) || S_ISREG(open_st.st_mode))) return 0;
+    int flags = fcntl(fd, F_GETFL);
+    if (flags < 0 || !(flags & O_PATH)) return 0;
+    PathPin pin;
+    size_t n = strlen(m->rootfs);
+    if (n <= 1 || canon_to_host(m, name, pin.host, NULL, NULL) ||
+        strncmp(pin.host, m->rootfs, n) || (pin.host[n] && pin.host[n] != '/') ||
+        path_pin(m, name, pin.host, &pin) < 0) return 0;
+    int valid = pin.pinned && !fstatat(pin.dfd, pin.name, &path_st, AT_SYMLINK_NOFOLLOW) &&
+        path_st.st_dev == open_st.st_dev && path_st.st_ino == open_st.st_ino;
+    path_unpin(&pin);
+    return valid;
+}
+int fdname_get(struct Machine *m, int fd, const char *host_target, char *canon_out) {
--- a/src/sys_proc.c
+++ b/src/sys_proc.c
@@ -28 +28,3 @@
-#include "sys.h"
+#include "sys.h"
+/* Modified by OpenAVM. Authorize a transition on the checked image fd. */
+#include "guest-exec.h"
@@ -2120 +2122,4 @@
-    pid_t pid = fork();
+    pid_t avm_parent = getpid();
+    pid_t pid = fork();
+    if (pid == 0 && avm_init_tree() &&
+        (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != avm_parent)) _exit(125);
@@ -2140 +2145,2 @@
-        g_tls.tid = getpid();             /* new process: tid == pid */
+        g_tls.tid = getpid();             /* new process: tid == pid */
+        avm_child_forked(avm_parent);
@@ -3313 +3318,2 @@
-        r = exec_arg_limit(m, gpath, argv, envp);
+        r = avm_check_exec(canon, argv, &img_st);
+        if (!r) r = exec_arg_limit(m, gpath, argv, envp);
@@ -3518 +3524,2 @@
-    int r = load_elf(m, imgfd, ifd, shown, gpath, argv, envp);
+    int r = load_elf(m, imgfd, ifd, shown, gpath, argv, envp);
+    if (r == 0) avm_commit_exec();
@@ -4391 +4398,2 @@
-        case PR_SET_PDEATHSIG:
+        case PR_SET_PDEATHSIG:
+            if (avm_init_tree() && a1 != SIGKILL) return (u64)(s64)-EOPNOTSUPP;
--- a/src/elf.c
+++ b/src/elf.c
@@ -563 +563,3 @@
-    u64 at_secure = (at_uid != at_euid || at_gid != at_egid) ? 1 : 0;
+    /* Modified by OpenAVM. SELinux transition without noatsecure. */
+    extern int avm_secure_exec(void);
+    u64 at_secure = (at_uid != at_euid || at_gid != at_egid || avm_secure_exec()) ? 1 : 0;
--- a/src/strace.c
+++ b/src/strace.c
@@ -30 +30,9 @@
-static int openavm_sink = -1;
+static int openavm_sink = -1;
+/* Modified by OpenAVM. Only after the new ELF and aux vector are live. */
+void avm_trace_transition(const char *context) {
+    extern void avm_peer_commit(const char *);
+    avm_peer_commit(context);
+    extern int openavm_trace_fd(void);
+    int fd = openavm_trace_fd();
+    if (fd >= 0) dprintf(fd, "OPENAVM_EXEC pid=%d context=%s secure=1\n", getpid(), context);
+}
--- a/src/sys_net.c
+++ b/src/sys_net.c
@@ -39 +39,3 @@
-#include "sys_netlink.h"
+#include "sys_netlink.h"
+#include "guest-exec.h"
+#include "guest-display-channel.h"
@@ -43 +44,5 @@
-    int domain = (int)a0, type = (int)a1, protocol = (int)a2;
+    int domain = (int)a0, type = (int)a1, protocol = (int)a2;
+    /* Modified by OpenAVM. A private Guest device monitor must never
+     * subscribe to the phone's device events. */
+    if (avm_init_tree() && domain == AF_NETLINK && protocol == NETLINK_KOBJECT_UEVENT)
+        return (u64)(s64)avm_uevent_socket(c, type);
@@ -80 +86,10 @@
-    s32 g[2] = { sv[0], sv[1] };
+#ifdef OPENAVM_GUEST_LOOP
+    /* Track the exact pair before publishing either end to the Guest. */
+    int tracked = avm_display_pair((int)a0, (int)a1, (int)a2, sv);
+    if (tracked < 0) {
+        close(sv[0]);
+        close(sv[1]);
+        return (u64)(s64)tracked;
+    }
+#endif
+    s32 g[2] = { sv[0], sv[1] };
@@ -81 +96,5 @@
-    if (copy_to_guest(c, a3, g, sizeof g) < 0) {
+    if (copy_to_guest(c, a3, g, sizeof g) < 0) {
+#ifdef OPENAVM_GUEST_LOOP
+        avm_display_close(sv[0]);
+        avm_display_close(sv[1]);
+#endif
@@ -250 +269,2 @@
-SYSDEF(bind) {
+SYSDEF(bind) {
+    if (avm_uevent_receiver((int)a0)) return (u64)(s64)avm_uevent_bind(c, a1, a2);
@@ -626 +632,5 @@
-SYSDEF(setsockopt) {
+SYSDEF(setsockopt) {
+    if ((int)a1 == SOL_SOCKET && ((int)a2 == SO_RCVBUF || (int)a2 == SO_RCVBUFFORCE) &&
+        avm_uevent_receiver((int)a0))
+        return (u64)(s64)avm_uevent_setbuf(c, (int)a0, (int)a2, a3, (int)a4);
+
@@ -713 +723,4 @@
-    if (glen < 0) return (u64)(s64)-EINVAL;
+    if (glen < 0) return (u64)(s64)-EINVAL;
+    if ((int)a1 == SOL_SOCKET && (int)a2 == SO_RCVBUF && avm_uevent_receiver((int)a0))
+        return (u64)(s64)avm_uevent_getbuf(c, (int)a0, a3, a4, glen);
+
@@ -1546 +1559,3 @@
-    int wb = recvmsg_writeback(c, (int)a0, a1, &g, &h, &mi, &ss, n, (int)a2 & MSG_PEEK);
+    if (g.msg_name) avm_uevent_source((int)a0, &ss, &h.msg_namelen, n);
+    int wb = recvmsg_writeback(c, (int)a0, a1, &g, &h, &mi, &ss, n, (int)a2 & MSG_PEEK);
+    if (!wb && !(a2 & MSG_PEEK)) avm_uevent_received((int)a0, n);
--- a/src/mem.c
+++ b/src/mem.c
@@ -479 +479,11 @@
-    as->mmap_next = MMAP_FLOOR;
+    /* Modified by OpenAVM. Use Bionic's random source at address-space
+     * creation and every Guest exec. Keep the existing wrap/conflict scan. */
+    extern unsigned avm_mmap_bits(const char *);
+    unsigned bits = avm_mmap_bits(g_machine.rootfs);
+    u64 random_pages;
+    arc4random_buf(&random_pages, sizeof random_pages);
+    random_pages &= (1ull << bits) - 1;
+    _Static_assert((1ull << 40) + (1ull << 33) * GUEST_PAGE_SIZE < GUEST_TASK_SIZE,
+                   "Guest mmap randomization must fit in the Guest VA range");
+    /* Begin above the interpreter's fixed stack. */
+    as->mmap_next = (1ull << 40) + random_pages * GUEST_PAGE_SIZE;
PATCH
