#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Only the pinned private runner after guest-security.sh.
set -euo pipefail
cp "$(dirname "$0")"/{guest-zygote-fd.h,guest-zygote-java.h,guest-zygote-view.inc} src/
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/path.c
+++ b/src/path.c
@@ -202,1 +202,2 @@
-    if (flags < 0 || !(flags & O_PATH)) return 0;
+    extern int avm_zfd_named(int);
+    if (flags < 0 || (!(flags & O_PATH) && !avm_zfd_named(fd))) return 0;
--- a/src/sys_file.c
+++ b/src/sys_file.c
@@ -2073,1 +2073,2 @@
-#include "guest-security.h"
+#include "guest-security.h"
+#include "guest-zygote-fd.h"
@@ -2259,1 +2259,2 @@
-int fd_track_dup(struct Machine *m, int oldfd, int newfd) {
+int fd_track_dup(struct Machine *m, int oldfd, int newfd) {
+    if (avm_zfd_directory(oldfd)) return -EOPNOTSUPP;
@@ -2274,1 +2274,2 @@
-    mfd_track_dup(oldfd, newfd);
+    mfd_track_dup(oldfd, newfd);
+    if (avm_zfd_named(oldfd)) avm_zfd_acquired(newfd);
@@ -2551,1 +2551,3 @@
-SYSDEF(lseek) {
+SYSDEF(lseek) {
+    s64 virtual_pos;
+    if (avm_zfd_seek(c, (int)a0, (s64)a1, (int)a2, &virtual_pos)) return (u64)virtual_pos;
@@ -2788,1 +2788,1 @@
-        int fd = proc_own_fd_path(gpath);
+        int fd = avm_zygote_fd_number(gpath);
@@ -3061,1 +3061,3 @@
-    if (len && !room) return (u64)(s64)-EFAULT;
+    if (len && !room) return (u64)(s64)-EFAULT;
+    s64 virtual_bytes;
+    if (avm_zfd_dents(c, (int)a0, a1, room, &virtual_bytes)) return (u64)virtual_bytes;
@@ -4425,4 +4425,6 @@
-        close(fds[0]); close(fds[1]);
-        return (u64)(s64)-EFAULT;
-    }
-    return 0;
+        close(fds[0]); close(fds[1]);
+        return (u64)(s64)-EFAULT;
+    }
+    avm_zfd_acquired(fds[0]);
+    avm_zfd_acquired(fds[1]);
+    return 0;
--- a/src/sys_net.c
+++ b/src/sys_net.c
@@ -96,5 +96,7 @@
-        close(sv[0]);
-        close(sv[1]);
-        return (u64)(s64)-EFAULT;
-    }
-    return 0;
+        close(sv[0]);
+        close(sv[1]);
+        return (u64)(s64)-EFAULT;
+    }
+    avm_zfd_acquired(sv[0]);
+    avm_zfd_acquired(sv[1]);
+    return 0;
@@ -371,1 +371,3 @@
-    if (getsockname((int)a0, (struct sockaddr *)&ss, &sl) < 0) return host_err();
+    if (getsockname((int)a0, (struct sockaddr *)&ss, &sl) < 0) return host_err();
+    if (avm_zfd_sockname((int)a0, &ss, &sl))
+        return (u64)(s64)sock_addr_out(c, a1, a2, &ss, sl, 0);
--- a/src/syscall.c
+++ b/src/syscall.c
@@ -654,3 +654,14 @@
-        ret = fn(c, a0, a1, a2, a3, a4, a5);
-        g_tls.uaccess = 0;
-        as_tlb_block_end();
+        ret = fn(c, a0, a1, a2, a3, a4, a5);
+        g_tls.uaccess = 0;
+        as_tlb_block_end();
+        if (nr == G_NR_read) {
+            extern void avm_zygote_read(int, s64, u64);
+            avm_zygote_read((int)a0, (s64)ret, a2);
+        }
+        if ((s64)ret >= 0 && (nr == G_NR_openat || nr == G_NR_socket ||
+            nr == G_NR_eventfd2 || nr == G_NR_epoll_create1 || nr == G_NR_memfd_create ||
+            (nr == G_NR_signalfd4 && (int)a0 == -1) || nr == G_NR_accept ||
+            nr == G_NR_accept4 || nr == G_NR_timerfd_create || nr == G_NR_inotify_init1)) {
+            extern void avm_zfd_acquired(int);
+            avm_zfd_acquired((int)ret);
+        }
@@ -697,1 +697,6 @@
-    if (m->strace) {
+    /* Hundreds of successive successful ART page flips otherwise fill the
+     * entire bounded diagnostic window. Keep every failure and other role. */
+    extern int avm_zygote_trace_context(void);
+    if (m->strace && !(m->strace_full && ret == 0 &&
+        (nr == G_NR_mprotect || nr == G_NR_clock_gettime || nr == G_NR_madvise) &&
+        avm_zygote_trace_context())) {
PATCH
