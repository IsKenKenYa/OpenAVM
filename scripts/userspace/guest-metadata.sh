#!/usr/bin/env bash
# Only run against the checked, freshly unpacked arm64emu-user source tree.
set -euo pipefail

# Keep diagnostic output when Android init redirects its own 0/1/2 to /dev/null.
# Keep Guest labels separate from the host security namespace. File ownership
# and access on the phone remain those of the app. Host policy is unchanged.
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/main.c
+++ b/src/main.c
@@ -22,1 +22,2 @@
-#include <unistd.h>
+#include <unistd.h>
+extern int avm_start_fork_budget(void);
@@ -1004,1 +1005,4 @@
-    emu_atfork_init();
+    emu_atfork_init();
+    /* Modified by OpenAVM. Bound restart storms across this diagnostic
+     * launch, including descendants. The anonymous page starts at zero. */
+    if (avm_start_fork_budget()) { perror("OpenAVM fork budget"); return 125; }
@@ -1035 +1039,5 @@
-    if (!m->keep_fds) guest_fd_close_inherited();
+    if (!m->keep_fds) guest_fd_close_inherited();
+    if (m->strace_full && openavm_trace_init() < 0) {
+        perror("OpenAVM trace sink");
+        return 125;
+    }
--- a/src/sys.h
+++ b/src/sys.h
@@ -7 +7,7 @@
-#include <errno.h>
+#include <errno.h>
+/* Modified by OpenAVM. Diagnostic fd owned by the interpreter. */
+int openavm_trace_init(void);
+int openavm_trace_fd(void);
+int openavm_trace_protected(int fd);
+int openavm_label_protected(int fd);
+
--- a/src/syscall.c
+++ b/src/syscall.c
@@ -631 +631,12 @@
-    } else if (fn) {
+    } else if (((nr == G_NR_close || nr == G_NR_dup || nr == G_NR_dup3 || nr == G_NR_fcntl) &&
+                openavm_label_protected((int)a0)) ||
+               (nr == G_NR_dup3 && openavm_label_protected((int)a1))) {
+        ret = (u64)(s64)-EBADF;
+    } else if (m->strace_full &&
+               (((nr == G_NR_close || nr == G_NR_dup || nr == G_NR_dup3 ||
+                  nr == G_NR_fcntl || nr == G_NR_ioctl || nr == G_NR_write ||
+                  nr == G_NR_writev) && openavm_trace_protected((int)a0)) ||
+                (nr == G_NR_dup3 && openavm_trace_protected((int)a1)))) {
+        /* Modified by OpenAVM. Never replace or close the runner's trace pipe. */
+        ret = (u64)(s64)-EBADF;
+    } else if (fn) {
--- a/src/sys_proc.c
+++ b/src/sys_proc.c
@@ -2005,1 +2005,6 @@
-    clone_unshareable_warn(flags, c->pc);
+    clone_unshareable_warn(flags, c->pc);
+    /* Modified by OpenAVM. Only process creation counts, never threads.
+     * Stop this diagnostic instead of letting init retry indefinitely. */
+    int avm_fork_grant = avm_take_fork(c, flags, child_stack, ptid, tls, ctid);
+    if (avm_fork_grant < 0) return (u64)(s64)avm_fork_grant;
+    if (!avm_fork_grant) _exit(125);
@@ -2633 +2638,3 @@
-        if (fd >= g_fd_ceiling) continue;   /* not reachable by the guest */
+        if (fd >= g_fd_ceiling) continue;   /* not reachable by the guest */
+        /* Modified by OpenAVM. Keep host CLOEXEC, across Guest exec only. */
+        if (openavm_trace_protected(fd)) continue;
--- a/src/jit/jit.c
+++ b/src/jit/jit.c
@@ -407,7 +407,2 @@
-    void *p = mmap(NULL, size, PROT_READ | PROT_WRITE | PROT_EXEC,
-                   MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
-    if (p != MAP_FAILED) {
-        env->cache_rw = env->cache_rx = p;
-        env->cache_size = size;
-        return 0;
-    }
+    /* Modified by OpenAVM. Skip the RWX option. Keep the upstream
+     * separate views for compilation, or the interpreter if unavailable. */
--- a/src/strace.c
+++ b/src/strace.c
@@ -23,1 +23,33 @@
-#include <unistd.h>
+#include <unistd.h>
+#include <errno.h>
+#include <fcntl.h>
+#include <sys/stat.h>
+
+/* Modified by OpenAVM. Pin stderr before the initial Guest exec, while
+ * still single threaded. The forked children inherit this immutable pair.
+ * Never fall back to a Guest-controlled stderr or a recycled fd number. */
+int openavm_trace_fd(void);
+static int openavm_sink = -1;
+static struct stat openavm_identity;
+int openavm_trace_init(void) {
+    int fd = fcntl(STDERR_FILENO, F_DUPFD_CLOEXEC, 128);
+    if (fd < 0) return -1;
+    if (fstat(fd, &openavm_identity) < 0) {
+        int err = errno;
+        close(fd);
+        errno = err;
+        return -1;
+    }
+    openavm_sink = fd;
+    return 0;
+}
+int openavm_trace_fd(void) {
+    struct stat st;
+    return openavm_sink >= 0 && !fstat(openavm_sink, &st) &&
+           st.st_dev == openavm_identity.st_dev &&
+           st.st_ino == openavm_identity.st_ino ? openavm_sink : -1;
+}
+int openavm_trace_protected(int fd) {
+    return fd >= 0 && fd == openavm_sink && fd == openavm_trace_fd();
+}
+
@@ -991,1 +1023,5 @@
-    fwrite(buf, 1, s.off, stderr);
+    const int sink = openavm_trace_fd();
+    if (sink >= 0) {
+        ssize_t n;
+        do n = write(sink, buf, s.off); while (n < 0 && errno == EINTR);
+    }
--- a/src/sys_procfs.c
+++ b/src/sys_procfs.c
@@ -2057,1 +2057,4 @@
-    if (m->no_proc) return 0;   /* --no-proc: no synthesized /proc files */
+    /* Modified by OpenAVM. Retain the Guest mount table and the emulator's
+     * own Guest stack views for bionic's main-thread stack discovery. */
+    extern int avm_zygote_proc(const char *);
+    if (m->no_proc && strcmp(canon, "/proc/mounts") && !avm_zygote_proc(canon)) return 0;
--- a/src/sys_file.c
+++ b/src/sys_file.c
@@ -3096,1 +3096,2 @@
-static u64 xattr_read(CPU *c, const char *host, int fd, int follow,
+#include "openavm_labels.h"
+static u64 xattr_read(CPU *c, const char *host, int fd, int follow,
@@ -3102,1 +3103,3 @@
-    if (host)
+    if (name && !strcmp(name, "user.openavm.label"))
+        r = openavm_label(c, host, fd, follow, buf, n, 0, 0);
+    else if (host)
@@ -3131,1 +3134,3 @@
-    if (host)
+    if (!strcmp(name, "user.openavm.label"))
+        r = (int)openavm_label(c, host, fd, follow, buf, n, 1, flags);
+    else if (host)
@@ -3143,1 +3148,7 @@
-    return copy_str_from_guest(c, dst, va, XATTR_NAME_BUF);
+    /* Modified by OpenAVM. Keep all Guest security names off host files. */
+    long n = copy_str_from_guest(c, dst, va, XATTR_NAME_BUF);
+    if (n >= 0 && !strncmp(dst, "security.", 9)) {
+        if (strcmp(dst, "security.selinux")) return -EOPNOTSUPP;
+        memcpy(dst, "user.openavm.label", sizeof("user.openavm.label"));
+    }
+    return n;
@@ -3152,2 +3163,4 @@
-    u64 ret = nn < 0 ? (u64)(s64)nn
-                     : xattr_read(c, spell, -1, !pin.pinned, name, a2, a3);
+    u64 ret;
+    if (nn < 0) ret = (u64)(s64)nn;
+    else if (strcmp(name, "user.openavm.label") || !openavm_data_label(c, &pin, 0, a2, a3, &ret))
+        ret = xattr_read(c, spell, -1, !pin.pinned, name, a2, a3);
@@ -3163 +3176,4 @@
-    u64 ret = nn < 0 ? (u64)(s64)nn : xattr_read(c, spell, -1, 0, name, a2, a3);
+    u64 ret;
+    if (nn < 0) ret = (u64)(s64)nn;
+    else if (strcmp(name, "user.openavm.label") || !openavm_data_label(c, &pin, 0, a2, a3, &ret))
+        ret = xattr_read(c, spell, -1, 0, name, a2, a3);
@@ -4725 +4741,2 @@
-            : mkdirat(pin.dfd, pin.name, (mode_t)a2) < 0 ? host_err() : 0;
+            : mkdirat(pin.dfd, pin.name, (mode_t)a2) < 0 ? host_err() : 0;
+    if (!ret) openavm_data_label(c, &pin, 1, 0, 0, NULL);
PATCH
cp "$(dirname "$0")"/{openavm_labels.h,guest-dir-labels.h} src/
