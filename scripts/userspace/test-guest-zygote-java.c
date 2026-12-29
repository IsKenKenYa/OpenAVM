/* SPDX-License-Identifier: AGPL-3.0-only */
#include "guest-zygote-java.h"
#include <assert.h>
#include <stdio.h>

static void check(const char *tag, const char *msg, const char *expected, uint32_t hash) {
    for (size_t i = 0; i < 4; ++i) {
        uint32_t actual = UINT32_MAX;
        const char *got = avm_zygote_java(tag, strlen(tag) + (i & 1),
                                         msg, strlen(msg) + (i >> 1), &actual);
        assert(expected ? got && !strcmp(got, expected) : !got);
        assert(actual == hash);
    }
}

int main(void) {
    const char mode[] = "Desired display mode specs from SurfaceFlinger are null";
    const char adapter[] = "LocalDisplayAdapter";
    assert(!strcmp(avm_server_display_stage(adapter, sizeof adapter, mode, sizeof mode), "mode_specs_missing"));
    assert(!avm_server_display_stage("other", 5, mode, sizeof mode));
    assert(!avm_server_display_stage(adapter, sizeof adapter, mode, sizeof mode - 2));
    assert(!strcmp(avm_server_display_stage("SystemServer", 12, "WaitForDisplay", 14), "display_wait"));
    assert(!avm_server_display_stage("SystemServer", 12, "WaitForDisplay private", 22));
    assert(!avm_server_display_stage("SystemServer", 12, "WaitForDisplay\0private", 22));
    const char nested[] = "java.lang.RuntimeException: private\n"
        " at com.android.server.SystemServer.run(SystemServer.java:1067)\n"
        "Caused by: java.lang.IllegalStateException: private\n"
        "\tat com.android.server.am.ActivityManagerService$Lifecycle.onStart(ActivityManagerService.java:2644)\r\n"
        " at com.android.server.SystemServiceManager.startService(SystemServiceManager.java:321)";
    uint32_t id, expected;
    const char ams[] = "com.android.server.am.ActivityManagerService$Lifecycle";
    assert(avm_java_class(ams, sizeof ams - 1, &expected));
    assert(avm_server_inner_site(nested, sizeof nested, &id) == 2644 && id == expected);
    const char proxy[] = "at android.os.BinderProxy.transact(BinderProxy.java:693)\n"
                         "at private.Caller.send(Caller.java:123)\n";
    assert(avm_server_inner_site(proxy, sizeof proxy, &id) == 693 && id == 0x070d8926);
    const char caller[] = "at android.os.BinderProxy.transact(BinderProxy.java:693)\n"
                          "at android.os.BinderProxy.send(BinderProxy.java:696)\n"
                          "at android.os.IServiceManager$Stub$Proxy.addService(IServiceManager.java:123)\n"
                          "at com.android.server.SystemServer.run(SystemServer.java:1023)";
    const char iface[] = "android.os.IServiceManager$Stub$Proxy";
    assert(avm_java_class(iface, sizeof iface - 1, &expected));
    assert(avm_server_inner_site(caller, sizeof caller, &id) == 123 && id == expected);
    const char *bad_frames[] = {
        "at user.secret.Foo.bar(Foo.java:233)", "at android.X.m(Y.java:9)",
        "at android.X.m(X.java:233333)", "at android.X.m(X.java:1)private",
        "at android.X.m(X.java:9)\nCaused by: private",
        "at android.os.BinderProxy.transact(BinderProxy.java:693)\nCaused by: private",
        "at com.android.server.SystemServer.run(/private/SystemServer.java:1067)",
    };
    for (size_t i = 0; i < sizeof bad_frames / sizeof bad_frames[0]; ++i)
        assert(!avm_server_inner_site(bad_frames[i], strlen(bad_frames[i]), &id) && !id);
    assert(!avm_server_inner_site(nested, 4097, &id));
    assert(!avm_server_inner_site(nested, 0, &id));
    const char frame[] = "private text\n\tat com.android.server.SystemServer.run(SystemServer.java:1023)\r\nprivate";
    assert(avm_server_run_line(frame, sizeof frame) == 1023);
    const char boot[] = "at com.android.server.SystemServer.startBootstrapServices(SystemServer.java:1241)\n"
                        "at com.android.server.SystemServer.run(SystemServer.java:1067)";
    assert(avm_server_frame_line(boot, sizeof boot, 1) == 1241);
    assert(avm_server_run_line(boot, sizeof boot) == 1067);
    assert(!avm_server_frame_line(frame, sizeof frame, 1));
    assert(avm_server_run_line(frame, sizeof frame - 1) == 1023);
    assert(!avm_server_run_line(frame, sizeof frame - 12));
    assert(!avm_server_run_line(NULL, sizeof frame));
    assert(!avm_server_run_line(frame, 4097));
    const char other[] = "data at com.android.server.SystemServer.run(SystemServer.java:1023)";
    const char suffix[] = "at com.android.server.SystemServer.run(SystemServer.java:123) more";
    const char long_line[] = "at com.android.server.SystemServer.run(SystemServer.java:123456)";
    assert(!avm_server_run_line(other, sizeof other));
    assert(!avm_server_run_line(suffix, sizeof suffix));
    assert(!avm_server_run_line(long_line, sizeof long_line));
    check("Zygote", "begin preload", "preload_begin", 0);
    check("Zygote", "Preloading classes...", "preload_classes", 0);
    check("Zygote", "...preloaded 2476 classes in 1912ms.", "preload_classes_done", 0);
    check("Zygote", "...preloaded 0 classes in 0ms.\r\n", "preload_classes_done", 0);
    check("Zygote", "Preloading compat config...", "preload_compat", 0);
    check("Zygote", "end preload", "preload_end", 0);
    check("Zygote", "Accepting command socket connections", "socket_accept", 0);
    check("Zygote", "Couldn't find /system/etc/preloaded-classes.", "preload_list_missing", 0);
    check("Zygote", "Error preloading android.graphics.Typeface.",
          "preload_error", UINT32_C(0x368aac36));
    check("Zygote", "Error preloading android.graphics.Typeface.\n"
          "java.lang.ExceptionInInitializerError\n\tat redacted\n"
          "Caused by: java.io.FileNotFoundException: /private/secret\n"
          "Caused by: android.system.ErrnoException: open failed: ENOENT",
          "preload_error_file_missing", UINT32_C(0x368aac36));
    check("Zygote", "Class not found for preloading: java.lang.String",
          "preload_missing", UINT32_C(0xfbe8aed8));
    check("Zygote", "Problem preloading android.util.Log: java.lang.UnsatisfiedLinkError: detail",
          "preload_link", UINT32_C(0xa0a91206));
    check("Zygote", "System zygote died with fatal exception", "zygote_fatal", 0);
    check("Zygote", "System zygote died with fatal exception\n"
          "java.lang.RuntimeException: detail\nCaused by: java.lang.NoClassDefFoundError: missing",
          "zygote_fatal_class_def", 0);
    check("AndroidRuntime", "Caused by: java.lang.ClassNotFoundException: missing",
          "java_class_missing", 0);
    check("System.err", "java.lang.NullPointerException: private", "java_null", 0);
    check("Zygote", "java.lang.ExceptionInInitializerError", "java_initializer", 0);
    check("Other", "Error preloading android.graphics.Typeface.", NULL, 0);
    check("Zygote", "Error preloading /private/secret.", NULL, 0);
    check("Zygote", "Error preloading java..lang.String.", NULL, 0);
    check("Zygote", "Error preloading android.graphics.Typeface", NULL, 0);
    check("Zygote", "Problem preloading : detail", NULL, 0);
    check("Zygote", "java.lang.RuntimeExceptionExtra", NULL, 0);
    check("Zygote", "...preloaded 40 classes in -1ms.", NULL, 0);
    check("Zygote", "end preload extra", NULL, 0);
    check("Zygote", "", NULL, 0);
    uint32_t h = 1;
    const char invalid[] = "end preload\0more";
    assert(!avm_zygote_java("Zygote", 6, invalid, sizeof invalid, &h) && !h);
    assert(!avm_zygote_java("Zygote\0x", 8, "end preload", 11, NULL));
    assert(!avm_zygote_java(NULL, 6, "end preload", 11, NULL));
    assert(!avm_zygote_java("Zygote", 6, NULL, 11, NULL));
    assert(!avm_zygote_java("Zygote", 6, "end preload", 4097, NULL));
    const char no_nul[] = {'e', 'n', 'd', ' ', 'p', 'r', 'e', 'l', 'o', 'a', 'd'};
    assert(!strcmp(avm_zygote_java("Zygote", 6, no_nul, sizeof no_nul, NULL), "preload_end"));
    puts("Guest Zygote Java event bounds and redaction passed");
    return 0;
}
