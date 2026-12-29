#!/usr/bin/env bash
# Apply to the pinned arm64emu-user source after guest-metadata.sh.
# Single-thread probes keep stderr open. process_exit calls jit_stats_flush
# before _exit, after timing ends. No per-instruction profiling is enabled.
# Blocks are the exiting thread's current cache entries, not a lifetime
# instruction count. A missing report (e.g. timeout) is not evidence of JIT.
set -euo pipefail
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/main.c
+++ b/src/main.c
@@ -815 +815,4 @@
-    if (argc - i < 2) usage();
+    if (argc - i < 2) usage();
+    /* Modified by OpenAVM. Capture the request before any JIT fallback. */
+    extern int openavm_jit_requested;
+    openavm_jit_requested = g_jit;
--- a/src/jit/jit.c
+++ b/src/jit/jit.c
@@ -51 +51,3 @@
-__thread JitEnv g_jit_env;
+__thread JitEnv g_jit_env;
+/* Modified by OpenAVM. Report --jit once on a normal Guest exit. */
+int openavm_jit_requested;
@@ -624 +626,7 @@
-void jit_stats_flush(void) {
+void jit_stats_flush(void) {
+    if (__atomic_exchange_n(&openavm_jit_requested, 0, __ATOMIC_RELAXED)) {
+        unsigned blocks = g_jit_env.nblocks;
+        int active = jit_on() && g_jit_env.active && blocks > 0;
+        dprintf(STDERR_FILENO, "OPENAVM_JIT active=%d blocks=%u\n",
+                active, active ? blocks : 0u);
+    }
PATCH
