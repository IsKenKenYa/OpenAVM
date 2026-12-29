#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Apply only to the pinned interpreter after mount-watch.sh.
set -euo pipefail
cp "$(dirname "$0")"/guest-namespace.h src/
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/machine.h
+++ b/src/machine.h
@@ -46 +46 @@
- * 64 slots is ~0.5 MB of demand-zero shared memory for the whole session.
+ * OpenAVM: 128 slots (~1 MB) cover 44 versioned APEX mounts, aliases and bootstrap.
@@ -50 +50 @@
-#define BIND_MAX 64
+#define BIND_MAX 128
@@ -1387,1 +1387,6 @@
-void bindtab_unshare(void);
+/* Modified by OpenAVM: Guest-only mount table selection. */
+int bindtab_unshare(void);
+struct BindTab *avm_mount_get(void);
+void avm_mount_enter(struct BindTab *table);
+unsigned long long avm_mount_id(void);
+int avm_mount_select(int fd);
--- a/src/path.c
+++ b/src/path.c
@@ -845,1 +845,2 @@
-static struct BindTab {
+static struct BindTab {
+    unsigned long long namespace_id;
@@ -850,3 +851,10 @@
-static struct Bind *g_binds = g_bindtab_fallback.e;
-static int *g_nbinds = &g_bindtab_fallback.n;
-static unsigned *g_bindseq = &g_bindtab_fallback.nextseq;
+/* Modified by OpenAVM: a thread inherits its creator's Guest table. */
+static __thread struct BindTab *avm_table = &g_bindtab_fallback;
+#define g_binds (avm_table->e)
+#define g_nbinds (&avm_table->n)
+#define g_bindseq (&avm_table->nextseq)
+struct BindTab *avm_mount_get(void) { return avm_table; }
+void avm_mount_enter(struct BindTab *table) { avm_table = table; }
+unsigned long long avm_mount_id(void) {
+    return avm_table->namespace_id ? avm_table->namespace_id : 1;
+}
@@ -862,3 +870,1 @@
-    g_binds = t->e;
-    g_nbinds = &t->n;
-    g_bindseq = &t->nextseq;
+    avm_table = t;
@@ -878,1 +884,8 @@
-void bindtab_unshare(void) {
+int bindtab_unshare(void) {
+    /* Retained mappings must stay valid for tokens and sibling threads. */
+    static unsigned copies;
+    unsigned seq = __atomic_load_n(&copies, __ATOMIC_RELAXED);
+    do {
+        if (seq >= 32) return -ENOSPC;
+    } while (!__atomic_compare_exchange_n(&copies, &seq, seq + 1, 0,
+                                          __ATOMIC_RELAXED, __ATOMIC_RELAXED));
@@ -881,1 +894,1 @@
-    if (p == MAP_FAILED) return;   /* keep sharing rather than fail the guest */
+    if (p == MAP_FAILED) return -errno;
@@ -897,3 +910,3 @@
-    g_binds = t->e;
-    g_nbinds = &t->n;
-    g_bindseq = &t->nextseq;
+    t->namespace_id = ((unsigned long long)getpid() << 32) | (seq + 1);
+    avm_table = t;
+    return 0;
--- a/src/sys_proc.c
+++ b/src/sys_proc.c
@@ -804,1 +804,2 @@
-    pthread_t host;
+    pthread_t host;
+    struct BindTab *avm_mount; /* Modified by OpenAVM. */
@@ -826,1 +827,2 @@
-    GThread *t = arg;
+    GThread *t = arg;
+    avm_mount_enter(t->avm_mount);
@@ -1987,1 +1989,2 @@
-        int e = pthread_create(&t->host, &at, thread_entry, t);
+        t->avm_mount = avm_mount_get();
+        int e = pthread_create(&t->host, &at, thread_entry, t);
@@ -2223,1 +2226,1 @@
-        if (flags & G_CLONE_NEWNS) bindtab_unshare();
+        if ((flags & G_CLONE_NEWNS) && bindtab_unshare() < 0) _exit(125);
@@ -4322,1 +4325,7 @@
-    if (a0 & G_CLONE_NEWNS) bindtab_unshare();
+    if (a0 & G_CLONE_NEWNS) {
+        if (a0 != G_CLONE_NEWNS) return (u64)(s64)-EOPNOTSUPP;
+        struct BindTab *source = avm_mount_get();
+        int result = bindtab_unshare();
+        if (!result) avm_zygote_unshared(source);
+        return (u64)(s64)result;
+    }
@@ -4338,4 +4344,5 @@
-SYSDEF(setns) {
-    (void)c; (void)a0; (void)a1; (void)a2; (void)a3; (void)a4; (void)a5;
-    return 0;
-}
+SYSDEF(setns) {
+    (void)a2; (void)a3; (void)a4; (void)a5;
+    if (!c->m->no_proc || (a1 && a1 != G_CLONE_NEWNS)) return (u64)(s64)-EINVAL;
+    return (u64)(s64)avm_mount_select((int)a0);
+}
--- a/src/sys_file.c
+++ b/src/sys_file.c
@@ -37,1 +37,3 @@
-#include "ptrace.h"
+#include "ptrace.h"
+/* Modified by OpenAVM: private Guest mount tokens. */
+#include "guest-namespace.h"
@@ -2067,1 +2069,6 @@
-    int gflags = (int)a2;
+    int gflags = (int)a2;
+    if (c->m->no_proc) {
+        char key[sizeof AVM_MOUNT_PATH];
+        if (copy_str_from_guest(c, key, a1, sizeof key) >= 0 && !strcmp(key, AVM_MOUNT_PATH))
+            return (u64)(s64)avm_mount_open(gflags);
+    }
@@ -2223,1 +2230,2 @@
-    if (avm_mount_watched(oldfd)) return -EOPNOTSUPP;
+    if (avm_mount_watched(oldfd)) return -EOPNOTSUPP;
+    if (avm_mount_token(oldfd, 0)) return -EOPNOTSUPP;
@@ -2236,1 +2244,2 @@
-    nl_unmark_fd(m, fd);
+    nl_unmark_fd(m, fd);
+    avm_mount_token(fd, 1);
@@ -2713,1 +2722,8 @@
-    if (gn < 0) return (u64)(s64)gn;
+    if (gn < 0) return (u64)(s64)gn;
+    if (c->m->no_proc && !strcmp(gpath, AVM_MOUNT_PATH)) {
+        char name[48];
+        int n = snprintf(name, sizeof name, "mnt:[%llu]", avm_mount_id());
+        if (n < 0 || (size_t)n >= sizeof name) return (u64)(s64)-EOVERFLOW;
+        size_t out = (size_t)n < cap ? (size_t)n : cap;
+        return copy_to_guest(c, a2, name, out) < 0 ? (u64)(s64)-EFAULT : out;
+    }
PATCH
