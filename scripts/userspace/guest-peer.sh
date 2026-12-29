#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Applied to the pinned Guest interpreter after guest-exec.sh.
set -euo pipefail
cp "$(dirname "$0")"/guest-peer.{c,h} src/
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/sys_net.c
+++ b/src/sys_net.c
@@ -40 +40,2 @@
-#include "guest-exec.h"
+#include "guest-exec.h"
+#include "guest-peer.h"
@@ -719 +720,5 @@
-    if (glen < 0) return (u64)(s64)-EINVAL;
+    if (glen < 0) return (u64)(s64)-EINVAL;
+    /* Modified by OpenAVM. Never forward SO_PEERSEC to the host. */
+    if ((int)a1 == SOL_SOCKET &&
+        ((int)a2 == SO_PEERSEC || ((int)a2 == SO_PEERCRED && avm_peer_enabled())))
+        return (u64)(s64)avm_peer_get(c, (int)a0, (int)a2, a3, a4, (unsigned)glen);
--- a/src/sys_proc.c
+++ b/src/sys_proc.c
@@ -30 +30,2 @@
-#include "guest-exec.h"
+#include "guest-exec.h"
+#include "guest-peer.h"
@@ -2140 +2141,3 @@
-        clonekids_child_start(m, exitsig);   /* before anything can end us */
+        clonekids_child_start(m, exitsig);   /* before anything can end us */
+        /* Modified by OpenAVM. No inherited peer credentials before exec. */
+        avm_peer_forked();
--- a/src/proctab.c
+++ b/src/proctab.c
@@ -3001 +3001,4 @@
-void proctab_reaped(s32 pid) {
+void proctab_reaped(s32 pid) {
+    /* Modified by OpenAVM. Retire Guest peer identity with its process. */
+    extern void avm_peer_reaped(int);
+    avm_peer_reaped(pid);
@@ -3525,2 +3528,5 @@
-int proctab_jc_take(int seltype, s32 selid, int stops, int conts, int keep,
+/* Modified by OpenAVM. Reuse the private host-side parent check. */
+int avm_peer_parent(int pid) { return pid > 0 ? host_ppid(pid) : -1; }
+
+int proctab_jc_take(int seltype, s32 selid, int stops, int conts, int keep,
                     s32 *pid, int *kind, int *code) {
PATCH
