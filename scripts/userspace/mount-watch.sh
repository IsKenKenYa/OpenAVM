#!/usr/bin/env bash
# Applied after guest-metadata.sh to the pinned arm64emu-user source only.
set -euo pipefail
cp "$(dirname "$0")"/mount-watch.{c,h} src/
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/path.c
+++ b/src/path.c
@@ -21 +21,3 @@
-#include "machine.h"
+#include "machine.h"
+/* Modified by OpenAVM. Notify only after publishing a Guest mount change. */
+void avm_mount_changed(void);
@@ -1314 +1316,2 @@
-        return i;
+        avm_mount_changed();
+        return i;
@@ -1345 +1348,2 @@
-    __atomic_store_n(&g_binds[i].ro, ro, __ATOMIC_SEQ_CST);
+    if (__atomic_exchange_n(&g_binds[i].ro, ro, __ATOMIC_SEQ_CST) != ro)
+        avm_mount_changed();
@@ -1357,3 +1361,4 @@
-    if (!__atomic_compare_exchange_n(&g_binds[i].active, &expect, 0,
-                                     0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST))
-        return -EINVAL;
+    if (!__atomic_compare_exchange_n(&g_binds[i].active, &expect, 0,
+                                     0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST))
+        return -EINVAL;
+    avm_mount_changed();
--- a/src/sys_procfs.c
+++ b/src/sys_procfs.c
@@ -1065,2 +1065,4 @@
-static int pf_refreshes(int kind) {
-    switch (kind) {
+/* Modified by OpenAVM. Rewind renders the current Guest mount table. */
+static int pf_refreshes(int kind) {
+    switch (kind) {
+    case PF_MOUNTS:
@@ -1093 +1095,9 @@
-int procfs_fd_synth(struct Machine *m, int fd, int *acc) {
+int avm_is_mounts(struct Machine *m, int fd) {
+    EMU_LOCK(&pf_lock, EMU_LK_PF);
+    int i = pf_find_locked(m, fd);
+    int mounts = i >= 0 && m->pf_fds[i].kind == PF_MOUNTS;
+    EMU_UNLOCK(&pf_lock, EMU_LK_PF);
+    return mounts;
+}
+
+int procfs_fd_synth(struct Machine *m, int fd, int *acc) {
@@ -1288 +1298,2 @@
-    case PF_LOADAVG: put_loadavg(fd);   break;
+    case PF_MOUNTS: put_mounts(fd, m, MNT_MOUNTS); break;
+    case PF_LOADAVG: put_loadavg(fd);   break;
--- a/src/sys_file.c
+++ b/src/sys_file.c
@@ -35 +35,3 @@
-#include "sys.h"
+#include "sys.h"
+/* Modified by OpenAVM. Route the Guest mount watcher only. */
+#include "mount-watch.h"
@@ -2222 +2224,2 @@
-int fd_track_dup(struct Machine *m, int oldfd, int newfd) {
+int fd_track_dup(struct Machine *m, int oldfd, int newfd) {
+    if (avm_mount_watched(oldfd)) return -EOPNOTSUPP;
@@ -2235 +2238,2 @@
-void fd_track_close(struct Machine *m, int fd) {
+void fd_track_close(struct Machine *m, int fd) {
+    avm_mount_close(fd);
@@ -5988 +5992,3 @@
-    return epoll_ctl((int)a0, (int)a1, (int)a2, evp) < 0 ? host_err() : 0;
+    if (avm_is_mounts(c->m, (int)a2))
+        return (u64)avm_mount_ctl((int)a0, (int)a1, (int)a2, evp);
+    return epoll_ctl((int)a0, (int)a1, (int)a2, evp) < 0 ? host_err() : 0;
@@ -6020 +6026 @@
-    int r = epoll_pwait((int)a0, evs, maxevents, tmo, ssp);
+    int r = avm_mount_wait((int)a0, evs, maxevents, tmo, ssp);
PATCH
