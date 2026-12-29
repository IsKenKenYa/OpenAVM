#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Apply only to the pinned arm64emu-user tree. The A64 backend and the
# private D-TLB layout are one contract. No guest access is hoisted.
set -euo pipefail
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/mem.c
+++ b/src/mem.c
@@ -61,1 +61,8 @@
-typedef struct { u64 page; uintptr_t pte; A64_HOST_PTRPAD } DTlbEntry;
+typedef struct { u64 page; uintptr_t pte; A64_HOST_PTRPAD } DTlbEntry;
+#ifdef __aarch64__
+/* Modified by OpenAVM. LDP reads both fields of this thread's own slot. */
+_Static_assert(DTLB_SIZE == A64_DTLB_ENTRIES && sizeof(DTlbEntry) == 16 &&
+               offsetof(DTlbEntry, page) == 0 && offsetof(DTlbEntry, pte) == 8 &&
+               sizeof(uintptr_t) == 8 && GUEST_PAGE_SIZE == 4096,
+               "A64 D-TLB probe layout changed");
+#endif
--- a/src/jit/backend_a64.c
+++ b/src/jit/backend_a64.c
@@ -568,12 +568,19 @@
-    ei(e, enc_ubfm(1, 17, 1, 8, 63));             /* lsr x17, x1, #8 */
-    ei(e, enc_andi64(17, 17,                      /* and x17,x17,#(idxmask<<4):
-                                                   * ROR(ones(idxbits), 60) */
-                     (64 - 4) & 63,
-                     (unsigned)__builtin_ctz(A64_DTLB_ENTRIES) - 1));
+    /* Modified by OpenAVM. Extract the page index and scale it in ADD.
+     * x3 is outside the allocator pool and gets defined anew on either
+     * helper path. Keep x1 (fault VA) and x16 (last page) untouched. */
+    enum { index_bits = __builtin_ctz(A64_DTLB_ENTRIES), stride_shift = 4,
+           base_reg = 3, tag_reg = 17, pte_reg = 2 };
+    _Static_assert(A64_DTLB_ENTRIES == (1u << index_bits) && index_bits > 0 &&
+                   12 + index_bits <= 64 && stride_shift < 64,
+                   "invalid A64 UBFX or ADD shift");
+    _Static_assert(tag_reg != pte_reg && base_reg != tag_reg && base_reg != pte_reg,
+                   "invalid A64 LDP registers");
+    ei(e, enc_ubfm(1, 17, 1, 12, 12 + index_bits - 1));
     ei(e, enc_ldr(3, 2, 27, (unsigned)offsetof(JitEnv, dtlb)));
-    ei(e, enc_addr(17, 2, 17));                   /* x17 = &dtlb[idx] */
-    ei(e, enc_ldr(3, 2, 17, 0));                  /* tag = ent->page */
-    ei(e, enc_cmp(2, 16));
+    ei(e, enc_addr(base_reg, 2, 17) | (stride_shift << 10));
+    /* Offset form, no writeback. The PTE is local metadata only. Neither
+     * a tag miss nor a permission failure can reach the guest access. */
+    ei(e, enc_ldstp64(1, 0, tag_reg, pte_reg, base_reg, 0));
+    ei(e, enc_cmp(tag_reg, 16));
     slow1 = bcond_fwd(e, 1);                      /* b.ne slow */
-    ei(e, enc_ldr(3, 2, 17, 8));                  /* pte -> x2 */
     slow2 = tbz_fwd(e, 2, need == 2 ? 1 : 0);     /* perm bit clear -> slow */
PATCH
