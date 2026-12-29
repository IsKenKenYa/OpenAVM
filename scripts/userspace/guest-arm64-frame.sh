#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Apply to the verified arm64emu-user 90fe88ca build tree.
set -euo pipefail
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/signal.c
+++ b/src/signal.c
@@ -3818 +3818,11 @@
-#define FRAME_SIZE    ((MC_RESERVED + 544 + 15) & ~15)
+/* Modified by OpenAVM. AArch64 unwinders copy the entire mcontext_t,
+ * including unused space after the FPSIMD record and its terminator. */
+#define FRAME_SIZE    (MC_RESERVED + 4096)
+_Static_assert(FRAME_SIZE % 16 == 0, "unaligned Guest signal frame");
+#if defined(__ANDROID__) && defined(__aarch64__)
+_Static_assert(UC_OFF == sizeof(siginfo_t), "Guest siginfo size");
+_Static_assert(MCTX_OFF == UC_OFF + offsetof(ucontext_t, uc_mcontext), "Guest mcontext offset");
+_Static_assert(MC_RESERVED == MCTX_OFF + offsetof(mcontext_t, __reserved), "Guest extension offset");
+_Static_assert(FRAME_SIZE == MCTX_OFF + sizeof(mcontext_t), "Guest mcontext size");
+_Static_assert(FRAME_SIZE == UC_OFF + sizeof(ucontext_t), "Guest ucontext size");
+#endif
PATCH
