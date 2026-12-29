/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_ZYGOTE_JAVA_H
#define OPENAVM_GUEST_ZYGOTE_JAVA_H
#include <stddef.h>
#include <stdint.h>
#include <string.h>

/* logdw sends tag and message in different iovecs. No embedded terminator,
 * no reliance on any byte beyond the supplied length. */
static inline int avm_java_text(const char *s, size_t *n, size_t max) {
    if (!s || !*n || *n > max) return 0;
    if (!s[*n - 1]) --*n;
    return *n && !memchr(s, 0, *n);
}

/* Recognize only explicit service startup milestones and the pinned
 * LocalDisplayAdapter failure. No formatted log text is exported. */
static inline const char *avm_server_display_stage(const char *tag, size_t n,
                                                    const char *msg, size_t bytes) {
    if (!avm_java_text(tag, &n, 64) || !avm_java_text(msg, &bytes, 4096)) return NULL;
    static const struct { const char *tag, *text, *stage; } known[] = {
        {"LocalDisplayAdapter", "Desired display mode specs from SurfaceFlinger are null", "mode_specs_missing"},
        {"SystemServer", "WaitForDisplay", "display_wait"},
        {"SystemServer", "StartDomainVerificationService", "domain_verification_start"},
        {"SystemServer", "StartPackageManagerService", "package_manager_start"},
    };
    for (size_t i = 0; i < sizeof known / sizeof *known; ++i) {
        if (strlen(known[i].tag) == n && !memcmp(known[i].tag, tag, n) &&
            strlen(known[i].text) == bytes && !memcmp(known[i].text, msg, bytes)) return known[i].stage;
    }
    return NULL;
}

/* Return only a line number from a complete, fixed framework stack frame.
 * Do not emit messages, arbitrary class names or stack contents. */
static inline unsigned avm_framework_line(const char *msg, size_t n, const char *frame) {
    size_t frame_len = strlen(frame);
    if (!avm_java_text(msg, &n, 4096)) return 0;
    const char *end = msg + n;
    while (msg < end) {
        const char *next = memchr(msg, '\n', (size_t)(end - msg));
        const char *stop = next ? next : end;
        if (stop > msg && stop[-1] == '\r') --stop;
        while (msg < stop && (*msg == ' ' || *msg == '\t')) ++msg;
        if ((size_t)(stop - msg) > frame_len + 1 && !memcmp(msg, frame, frame_len)) {
            const char *p = msg + frame_len;
            unsigned line = 0;
            if (stop - p <= 6 && *p != '0') {
                while (p < stop && *p >= '0' && *p <= '9')
                    line = 10 * line + (unsigned)(*p++ - '0');
                if (stop - p == 1 && *p == ')') return line;
            }
        }
        if (!next) break;
        msg = next + 1;
    }
    return 0;
}

static inline unsigned avm_server_frame_line(const char *msg, size_t n, int bootstrap) {
    return avm_framework_line(msg, n, bootstrap
        ? "at com.android.server.SystemServer.startBootstrapServices(SystemServer.java:"
        : "at com.android.server.SystemServer.run(SystemServer.java:");
}

static inline unsigned avm_server_run_line(const char *msg, size_t n) {
    return avm_server_frame_line(msg, n, 0);
}

/* Hash only a qualified binary class name from a known preload or stack record.
 * This is a diagnostic lookup key, never an identity or authorization. */
static inline int avm_java_class(const char *s, size_t n, uint32_t *out) {
    if (!n || n > 255) return 0;
    uint32_t hash = UINT32_C(2166136261);
    int start = 1, qualified = 0;
    for (size_t i = 0; i < n; ++i) {
        unsigned char c = (unsigned char)s[i];
        if (c == '.' && !start) {
            qualified = start = 1;
        } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                   c == '_' || c == '$' || (!start && c >= '0' && c <= '9')) {
            start = 0;
        } else return 0;
        hash = (hash ^ c) * UINT32_C(16777619);
    }
    if (!qualified || start) return 0;
    if (out) *out = hash;
    return 1;
}

/* Prefer the first framework caller over a generic BinderProxy frame.
 * Keep only one site from the deepest cause, never exception text. */
static inline unsigned avm_server_inner_site(const char *msg, size_t n, uint32_t *id) {
    *id = 0;
    if (!avm_java_text(msg, &n, 4096)) return 0;
    char text[4097];
    memcpy(text, msg, n);
    text[n] = 0;
    char *next = text;
    unsigned found = 0;
    int proxy = 0;
    while (next) {
        char *s = next;
        next = strchr(s, '\n');
        if (next) *next++ = 0;
        s += strspn(s, " \t");
        if (!strncmp(s, "Caused by: ", 11)) {
            found = 0;
            *id = 0;
            proxy = 0;
            continue;
        }
        if ((found && !proxy) || strncmp(s, "at ", 3)) continue;
        s += 3;
        if (strncmp(s, "com.android.", 12) && strncmp(s, "android.", 8)) continue;
        char *file = strchr(s, '(');
        if (!file) continue;
        *file++ = 0;
        char *method = strrchr(s, '.');
        if (!method || !method[1]) continue;
        *method = 0;
        uint32_t key;
        if (!avm_java_class(s, strlen(s), &key)) continue;
        const char *leaf = strrchr(s, '.') + 1;
        size_t stem = strcspn(leaf, "$");
        if (!stem || strncmp(file, leaf, stem) || strncmp(file + stem, ".java:", 6)) continue;
        const char *p = file + stem + 6;
        size_t len = strspn(p, "0123456789");
        if (!len || len > 5 || *p == '0' || (strcmp(p + len, ")") && strcmp(p + len, ")\r"))) continue;
        int is_proxy = !strcmp(s, "android.os.BinderProxy");
        if (found && is_proxy) continue;
        proxy = is_proxy;
        found = 0;
        for (size_t i = 0; i < len; ++i) found = 10 * found + (unsigned)(p[i] - '0');
        *id = key;
    }
    return found;
}

/* Classify the exact ZygoteInit stages and the deepest recognized Java
 * cause. Neither the message, exception detail, paths nor stack are output. */
static inline const char *avm_zygote_java(const char *tag, size_t tag_n, const char *msg,
                                        size_t msg_n, uint32_t *class_hash) {
    if (class_hash) *class_hash = 0;
    if (!avm_java_text(tag, &tag_n, 64) || !avm_java_text(msg, &msg_n, 4096)) return NULL;
    int zygote = tag_n == 6 && !memcmp(tag, "Zygote", 6);
    if (!zygote && !(tag_n == 14 && !memcmp(tag, "AndroidRuntime", 14)) &&
        !(tag_n == 10 && !memcmp(tag, "System.err", 10))) return NULL;

    char text[4097];
    memcpy(text, msg, msg_n);
    text[msg_n] = 0;
    char *next = strchr(text, '\n');
    if (next) *next++ = 0;
    size_t len = strlen(text);
    if (len && text[len - 1] == '\r') text[--len] = 0;
    if (!len) return NULL;
    enum { JAVA, PRELOAD, FATAL } kind = JAVA;
    if (zygote) {
        static const struct { const char *message, *event; } stages[] = {
            {"begin preload", "preload_begin"},
            {"Preloading classes...", "preload_classes"},
            {"Preloading compat config...", "preload_compat"},
            {"Called ZygoteHooks.endPreload()", "preload_hooks_done"},
            {"end preload", "preload_end"},
            {"Accepting command socket connections", "socket_accept"},
            {"Couldn't find /system/etc/preloaded-classes.", "preload_list_missing"},
            {"Error reading /system/etc/preloaded-classes.", "preload_list_io"},
        };
        for (size_t i = 0; i < sizeof stages / sizeof stages[0]; ++i)
            if (!strcmp(text, stages[i].message)) return stages[i].event;
        if (!strncmp(text, "...preloaded ", 13)) {
            const char *count = text + 13;
            size_t n = strspn(count, "0123456789");
            if (!n || strncmp(count + n, " classes in ", 12)) return NULL;
            const char *ms = count + n + 12;
            n = strspn(ms, "0123456789");
            return n && !strcmp(ms + n, "ms.") ? "preload_classes_done" : NULL;
        }
        static const char error[] = "Error preloading ";
        static const char missing[] = "Class not found for preloading: ";
        static const char link[] = "Problem preloading ";
        if (!strncmp(text, error, sizeof error - 1)) {
            if (len <= sizeof error || text[len - 1] != '.' ||
                !avm_java_class(text + sizeof error - 1, len - sizeof error, class_hash))
                return NULL;
            kind = PRELOAD;
        } else if (!strncmp(text, missing, sizeof missing - 1)) {
            return avm_java_class(text + sizeof missing - 1, len - (sizeof missing - 1),
                                  class_hash) ? "preload_missing" : NULL;
        } else if (!strncmp(text, link, sizeof link - 1)) {
            const char *name = text + sizeof link - 1;
            const char *end = strstr(name, ": ");
            return end && avm_java_class(name, (size_t)(end - name), class_hash)
                ? "preload_link" : NULL;
        } else if (!strcmp(text, "System zygote died with fatal exception")) {
            kind = FATAL;
        }
    }
    const char *event = kind == PRELOAD ? "preload_error" : kind == FATAL ? "zygote_fatal" : NULL;
    static const struct { const char *type, *labels[3]; } causes[] = {
#define AVM_JAVA_REASON(type, label) {type, {"java_" label, "preload_error_" label, "zygote_fatal_" label}}
        AVM_JAVA_REASON("java.lang.ExceptionInInitializerError", "initializer"),
        AVM_JAVA_REASON("java.lang.NoClassDefFoundError", "class_def"),
        AVM_JAVA_REASON("java.lang.ClassNotFoundException", "class_missing"),
        AVM_JAVA_REASON("java.lang.UnsatisfiedLinkError", "link"),
        AVM_JAVA_REASON("java.lang.NoSuchMethodError", "method"),
        AVM_JAVA_REASON("java.lang.NoSuchFieldError", "field"),
        AVM_JAVA_REASON("java.lang.VerifyError", "verify"),
        AVM_JAVA_REASON("java.lang.NullPointerException", "null"),
        AVM_JAVA_REASON("java.lang.IllegalStateException", "state"),
        AVM_JAVA_REASON("java.lang.IllegalArgumentException", "argument"),
        AVM_JAVA_REASON("java.lang.SecurityException", "security"),
        AVM_JAVA_REASON("java.lang.OutOfMemoryError", "oom"),
        AVM_JAVA_REASON("java.lang.RuntimeException", "runtime"),
        AVM_JAVA_REASON("android.content.res.Resources$NotFoundException", "resource"),
        AVM_JAVA_REASON("android.system.ErrnoException", "errno"),
        AVM_JAVA_REASON("java.io.IOException", "io"),
        AVM_JAVA_REASON("java.io.FileNotFoundException", "file_missing"),
        AVM_JAVA_REASON("java.nio.file.NoSuchFileException", "file_missing"),
#undef AVM_JAVA_REASON
    };
    /* A log message can be split at a newline by the framework. */
    char *line = kind == JAVA ? text : next;
    while (line) {
        if (line != text) {
            next = strchr(line, '\n');
            if (next) *next++ = 0;
        }
        if (!strncmp(line, "Caused by: ", 11)) line += 11;
        for (size_t i = 0; i < sizeof causes / sizeof causes[0]; ++i) {
            size_t n = strlen(causes[i].type);
            if (strncmp(line, causes[i].type, n) ||
                (line[n] && line[n] != ':' && line[n] != '\r')) continue;
            event = causes[i].labels[kind];
            if (strstr(line + n, "ENOENT") || strstr(line + n, "No such file or directory"))
                event = kind == PRELOAD ? "preload_error_file_missing" :
                        kind == FATAL ? "zygote_fatal_file_missing" : "java_file_missing";
            break;
        }
        line = next;
    }
    return event;
}
#endif
