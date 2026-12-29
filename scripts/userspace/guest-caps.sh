#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
set -euo pipefail
cp "$(dirname "$0")"/guest-caps.{h,c} src/
patch --batch --forward -p1 --fuzz=0 <<'PATCH'
--- a/src/sys_misc.c
+++ b/src/sys_misc.c
@@ -898 +898,3 @@
-SYSDEF(capget) {
+/* Modified by OpenAVM. Isolate Guest service credentials. */
+#include "guest-caps.h"
+SYSDEF(capget) {
@@ -930 +932,2 @@
-        struct { u32 eff, perm, inh; } d[2];
+        if (avm_init_tree()) return (u64)(s64)avm_caps_get(c, hdr.pid, a1, nsets);
+        struct { u32 eff, perm, inh; } d[2];
@@ -940 +943,2 @@
-SYSDEF(capset) {
+SYSDEF(capset) {
+    if (avm_init_tree()) return (u64)(s64)avm_caps_set(c, a0, a1);
--- a/src/sys_proc.c
+++ b/src/sys_proc.c
@@ -4343 +4343,6 @@
-SYSDEF(prctl) {
+/* Modified by OpenAVM. Never forward the Guest capability ABI to the host. */
+#include "guest-caps.h"
+SYSDEF(prctl) {
+    int guest_result;
+    if (avm_init_tree() && avm_caps_prctl((int)a0, a1, a2, a3, a4, &guest_result))
+        return (u64)(s64)guest_result;
@@ -4587,2 +4592,3 @@
-        if (n && copy_from_guest(c, g, a1, sizeof(u32) * (size_t)n) < 0)
-            return (u64)(s64)-EFAULT;
+        if (n && copy_from_guest(c, g, a1, sizeof(u32) * (size_t)n) < 0)
+            return (u64)(s64)-EFAULT;
+        if (avm_graphics_service() || (avm_server_child() && !avm_server_groups_ok(g, n))) return (u64)(s64)-EPERM;
@@ -4615 +4621,2 @@
-SYSDEF(setuid) {
+SYSDEF(setuid) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)-EPERM;
@@ -4625 +4632,2 @@
-SYSDEF(setgid) {
+SYSDEF(setgid) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)-EPERM;
@@ -4636 +4644,2 @@
-SYSDEF(setreuid) {
+SYSDEF(setreuid) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)-EPERM;
@@ -4654 +4663,2 @@
-SYSDEF(setregid) {
+SYSDEF(setregid) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)-EPERM;
@@ -4673 +4683,2 @@
-SYSDEF(setresuid) {
+SYSDEF(setresuid) {
+    if (avm_graphics_service() || (avm_server_child() && !avm_server_ids_ok(1, a0, a1, a2))) return (u64)(s64)-EPERM;
@@ -4689 +4700,2 @@
-SYSDEF(setresgid) {
+SYSDEF(setresgid) {
+    if (avm_graphics_service() || (avm_server_child() && !avm_server_ids_ok(0, a0, a1, a2))) return (u64)(s64)-EPERM;
@@ -4707 +4719,2 @@
-SYSDEF(setfsuid) {
+SYSDEF(setfsuid) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)-EPERM;
@@ -4721 +4734,2 @@
-SYSDEF(setfsgid) {
+SYSDEF(setfsgid) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)-EPERM;
@@ -4804 +4818,2 @@
-SYSDEF(getpriority) {
+SYSDEF(getpriority) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)avm_server_priority(0, (int)a0, a1, 0);
@@ -4835 +4850,2 @@
-SYSDEF(setpriority) {
+SYSDEF(setpriority) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)avm_server_priority(1, (int)a0, a1, (int)a2);
@@ -4883 +4899,2 @@
-SYSDEF(sched_setparam) {
+SYSDEF(sched_setparam) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)-EPERM;
@@ -4895 +4912,2 @@
-SYSDEF(sched_setscheduler) {
+SYSDEF(sched_setscheduler) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)-EPERM;
@@ -4944 +4962,2 @@
-SYSDEF(sched_setaffinity) {
+SYSDEF(sched_setaffinity) {
+    if (avm_server_child() || avm_graphics_service()) return (u64)(s64)-EPERM;
PATCH
