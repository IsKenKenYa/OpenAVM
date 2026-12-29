#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Apply to the verified runner after guest-exec.sh.
set -euo pipefail
cp "$(dirname "$0")"/guest-security.{h,c} src/
cp "$(dirname "$0")"/guest-cgroup.inc src/
cp "$(dirname "$0")"/{guest-keystore-log.h,guest-service-log.h,guest-socket-label.h,guest-zygote.h} src/
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/sys_net.c
+++ b/src/sys_net.c
@@ -43 +43,4 @@
-SYSDEF(socket) {
+#include "guest-security.h"
+SYSDEF(socket) {
+    int labelled_fd;
+    if (avm_socket_create(c, (int)a0, (int)a1, (int)a2, &labelled_fd)) return (u64)(s64)labelled_fd;
@@ -266,2 +269,5 @@
+    int endpoint = avm_socket_bind_check((int)a0, &ss, sl);
+    if (endpoint < 0) return (u64)(s64)endpoint;
     if ((r = unix_path_in(c, &ss, &sl, 0, &dfd)) < 0) return (u64)(s64)r;
     u64 ret = bind((int)a0, (struct sockaddr *)&ss, sl) < 0 ? host_err() : 0;
+    if (endpoint && !ret) avm_socket_bound((int)a0, endpoint);
@@ -289 +295,2 @@
+    if (avm_socket_listen_check((int)a0)) return (u64)(s64)-EACCES;
     return listen((int)a0, (int)a1) < 0 ? host_err() : 0;
--- a/src/strace.c
+++ b/src/strace.c
@@ -996 +996,13 @@
-    if (nr < G_NR_MAX && g_described[nr]) {
+    /* Modified by OpenAVM. Do not format key-bearing syscall arguments. */
+    extern const char *avm_current_context(void);
+    extern int avm_server_child(void);
+    const char *ctx = avm_current_context();
+    int redact = ctx && (avm_server_child() || !strcmp(ctx, "u:r:keystore:s0") ||
+                         !strcmp(ctx, "u:r:hal_keymint_system:s0") || !strcmp(ctx, "u:r:system_suspend:s0") ||
+                         !strcmp(ctx, "u:r:surfaceflinger:s0") || !strcmp(ctx, "u:r:hal_graphics_allocator_default:s0") ||
+                         !strcmp(ctx, "u:r:hal_graphics_composer_default:s0") ||
+                         (nr == G_NR_read && !strcmp(ctx, "u:r:zygote:s0")) ||
+                         !strcmp(ctx, "u:r:odsign:s0") || !strcmp(ctx, "u:r:odrefresh:s0"));
+    if (redact) {
+        sb_puts(&s, "redacted");
+    } else if (nr < G_NR_MAX && g_described[nr]) {
@@ -1020 +1029,3 @@
-    } else if (nr < G_NR_MAX && g_rettab[nr] == AT_HEX) {
+    } else if (redact) {
+        sb_puts(&s, "ok");
+    } else if (nr < G_NR_MAX && g_rettab[nr] == AT_HEX) {
--- a/src/signal.c
+++ b/src/signal.c
@@ -4069 +4069,4 @@
-    u64 frame = (sp - FRAME_SIZE) & ~15ULL;
+    u64 frame = (sp - FRAME_SIZE) & ~15ULL;
+    /* Modified by OpenAVM. Observe Guest handler delivery, never intercept. */
+    extern void avm_keystore_signal(CPU *, int, int, u64, u64, u64);
+    avm_keystore_signal(c, sig, info->code, info->addr, frame, act->handler);
@@ -4177,2 +4180,3 @@
 void sig_return(CPU *c) {
+    extern void avm_zygote_sigreturn(CPU *, u64, int);
     u64 frame = *cpu_cur_sp(c);
@@ -4239,3 +4243,5 @@
-    c->excl_valid = false;
+    c->excl_valid = false;
+    avm_zygote_sigreturn(c, frame, 1);
     return;
 bad:
+    avm_zygote_sigreturn(c, frame, 0);
--- a/src/sys_proc.c
+++ b/src/sys_proc.c
@@ -190 +190,3 @@
-SYSDEF(exit_group) {
+SYSDEF(exit_group) {
+    extern void avm_zygote_exit(int);
+    avm_zygote_exit((int)a0 & 0xff);
--- a/src/sys_file.c
+++ b/src/sys_file.c
@@ -2069 +2069,3 @@
-#include "guest-exec.h"
+#include "guest-exec.h"
+/* Modified by OpenAVM. Isolated, policy-backed Guest selinuxfs. */
+#include "guest-security.h"
@@ -2073 +2075,2 @@
-    if (avm_attr_open(c, a1, (int)a2, &attr_result)) return (u64)(s64)attr_result;
+    if (avm_attr_open(c, a1, (int)a2, &attr_result)) return (u64)(s64)attr_result;
+    if (avm_security_open(c, a1, (int)a2, &attr_result)) return (u64)(s64)attr_result;
@@ -2112 +2115,17 @@
-    if (pin.pinned && pin.lowfd >= 0 && pin.lowfd >= fd_nofile_cap(c->m)) {
+    /* Check the resolved Guest name and pinned area before opening it. */
+    int checked_area = 0;
+    struct stat area;
+    if (avm_is_surfaceflinger() || avm_is_allocator() || avm_is_composer() || (avm_has_mapper() && !strcmp(canon, AVM_VENDOR_SERVICE_CONTEXTS)) ||
+        (avm_server_child() && !strncmp(canon, "/dev/__properties__/", sizeof "/dev/__properties__/" - 1))) {
+        int found = pin.pinned && !fstatat(pin.dfd, pin.name, &area, AT_SYMLINK_NOFOLLOW);
+        int decision = avm_service_input(canon, found ? &area : NULL);
+        if (decision < 0 || (decision > 0 &&
+            (gflags & ~(O_CLOEXEC | G_O_NOFOLLOW | G_O_LARGEFILE)) != O_RDONLY)) {
+            path_unpin(&pin);
+            return (u64)(s64)-EACCES;
+        }
+        /* Retain nofollow even on a concurrent final-component change. */
+        if (decision > 0) { gflags |= G_O_NOFOLLOW; checked_area = 1; }
+    }
+
+    if (pin.pinned && pin.lowfd >= 0 && pin.lowfd >= fd_nofile_cap(c->m)) {
@@ -2190 +2209 @@
-    if (fd < 0 && errno == ELOOP && (gflags & G_O_NOFOLLOW) &&
+    if (!checked_area && fd < 0 && errno == ELOOP && (gflags & G_O_NOFOLLOW) &&
@@ -2209 +2228,10 @@
-    if (fd >= 0 && !fd_within_limit(c, fd)) return (u64)(s64)-EMFILE;
+    if (fd >= 0 && checked_area) {
+        struct stat actual;
+        if (fstat(fd, &actual) || actual.st_dev != area.st_dev ||
+            actual.st_ino != area.st_ino || avm_service_input(canon, &actual) != 1) {
+            close(fd);
+            return (u64)(s64)-EACCES;
+        }
+    }
+
+    if (fd >= 0 && !fd_within_limit(c, fd)) return (u64)(s64)-EMFILE;
@@ -2222 +2250,2 @@
-        fdname_note(fd, snap_tiered || proc_fd_link_path(host) ? NULL : canon);
+        fdname_note(fd, snap_tiered || proc_fd_link_path(host) ? NULL : canon);
+        if (!snap_tiered && (gflags & O_ACCMODE) == O_RDONLY) avm_zygote_file(fd, canon);
@@ -2249 +2253,2 @@
-    if (avm_attr_is_exec(oldfd)) return -EOPNOTSUPP;
+    if (avm_attr_is_exec(oldfd)) return -EOPNOTSUPP;
+    if (avm_security_query_fd(oldfd)) return -EOPNOTSUPP;
@@ -2267 +2271,2 @@
-    avm_attr_close(fd);
+    avm_attr_close(fd);
+    avm_security_close(fd);
@@ -2280 +2285,3 @@
-    return close((int)a0) < 0 ? host_err() : 0;
+    if (close((int)a0) < 0) return host_err();
+    avm_zfd_closed((int)a0);
+    return 0;
@@ -2326 +2331,3 @@
-    if (avm_attr_is_exec((int)a0)) return (u64)(s64)avm_attr_write(c, a1, a2);
+    if (avm_attr_is_exec((int)a0)) return (u64)(s64)avm_attr_write(c, a1, a2);
+    if (avm_security_query_fd((int)a0))
+        return (u64)(s64)avm_security_write(c, (int)a0, a1, a2);
@@ -2399 +2406,3 @@
-    if (procfs_write_hook(c, (int)a0, g, cnt, tot, -1, &pr)) return (u64)pr;
+    if (procfs_write_hook(c, (int)a0, g, cnt, tot, -1, &pr)) return (u64)pr;
+    /* Observe the checked Guest only. Preserve the real writev and its result. */
+    if (cnt == 4 && a2 == 4) avm_keystore_log(c, g);
@@ -2599 +2622,2 @@
-static u64 access_faked(struct Machine *m, const PathPin *p, int mode, int eff) {
+static u64 access_faked(struct Machine *m, const PathPin *p, int mode, int eff,
+                        const char *canon) {
@@ -2606 +2630,24 @@
-    mfd_stat_fixup(m, proc_own_fd_path(p->host), &st);
+    mfd_stat_fixup(m, proc_own_fd_path(p->host), &st);
+    int area = avm_service_input(canon, p->pinned ? &st : NULL);
+    if (area != 0) {
+        if (area < 0 || (mode & ~R_OK)) return (u64)(s64)-EACCES;
+        return access_pinned(p, mode) ? host_err() : 0;
+    }
+    /* The host's 0400/0600 staging modes do not describe the Guest.
+     * Checked service domains can discover only the original Guest Binder node. */
+    if (p->pinned && S_ISREG(st.st_mode) && st.st_nlink == 1 &&
+        st.st_uid == geteuid() && m->rootfs[0] && !strncmp(p->host, m->rootfs, strlen(m->rootfs))) {
+        const char *leaf = p->host + strlen(m->rootfs);
+        if (!strcmp(leaf, "/dev/hwbinder") && mode) {
+            if ((mode & ~(R_OK | W_OK)) || (!avm_keystore_hwbinder(&st) &&
+                !avm_surfaceflinger_hwbinder(&st) && !avm_server_hwbinder(&st))) return (u64)(s64)-EACCES;
+            st.st_mode |= S_IROTH | S_IWOTH;
+        }
+        if (mode == R_OK &&
+            (avm_keystore_context_file(leaf, &st) ||
+             (!strcmp(leaf, "/system/etc/selinux/plat_service_contexts") && avm_allow_manager()) ||
+            (!strcmp(leaf, "/dev/binder") && !st.st_size &&
+             (avm_allow_manager() || avm_keystore_binder(&st) || avm_keymint_binder(&st) ||
+              avm_odsign_binder(&st) || avm_snapshotde_binder(&st) || avm_server_binder(&st) ||
+              avm_suspend_binder(&st) || avm_surfaceflinger_binder(&st) || avm_allocator_binder(&st) || avm_composer_binder(&st))))) st.st_mode |= S_IROTH;
+    }
@@ -2657 +2701 @@
-    u64 ret = c->m->fake_id ? access_faked(c->m, &pin, (int)a2, 0)
+    u64 ret = c->m->fake_id ? access_faked(c->m, &pin, (int)a2, 0, canon)
@@ -2690 +2734 @@
-                  ? access_faked(c->m, &pin, (int)a2, (gf & G_AT_EACCESS) != 0)
+                  ? access_faked(c->m, &pin, (int)a2, (gf & G_AT_EACCESS) != 0, canon)
@@ -5384 +5428,3 @@
-    return sr < 0 ? e : statfs_out(c, a1, &h);
+    if (sr == 0 && avm_security_loaded() && !strcmp(canon, AVM_SELINUX))
+        h.f_type = 0xf97cff8c;
+    return sr < 0 ? e : statfs_out(c, a1, &h);
PATCH
