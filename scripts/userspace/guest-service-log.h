/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_SERVICE_LOG_H
#define OPENAVM_GUEST_SERVICE_LOG_H
#include <stdint.h>
#include <string.h>

/* Fixed prefixes from the pinned GSI. Match length-delimited logdw data.
 * Never return a substring or infer availability from a successful lookup. */
static inline const char *avm_flinger_error(const char *msg, size_t n) {
    static const struct { const char *prefix, *code; } errors[] = {
        {"failed to get hwcomposer service", "composer_unavailable"},
        {"failed to initialize EGL", "egl_init_failed"},
        {"no suitable EGLConfig found, giving up (format: ", "egl_config_missing"},
        {"couldn't find an OpenGL ES implementation", "gles_unavailable"},
        {"Failed to load ANGLE.", "angle_load_failed"},
        {"Failed to load mapper.", "mapper_load_failed"},
        {"Failed to load matching allocator for mapper version ", "allocator_load_failed"},
    };
    if (!msg || !n || n > 4096 || memchr(msg, 0, n)) return "other";
    static const char missing[] = "gralloc-mapper is missing";
    static const char mode[] = "gralloc-mapper must be in passthrough mode";
    static const char output[] = "output buffer not gpu writeable";
    if (n == sizeof missing - 1 && !memcmp(msg, missing, n)) return "mapper_missing";
    if (n == sizeof mode - 1 && !memcmp(msg, mode, n)) return "mapper_not_passthrough";
    if (n == sizeof output - 1 && !memcmp(msg, output, n)) return "output_buffer_not_gpu_writable";
    for (size_t i = 0; i < sizeof errors / sizeof *errors; ++i) {
        size_t len = strlen(errors[i].prefix);
        if (n >= len && !memcmp(msg, errors[i].prefix, len)) return errors[i].code;
    }
    return "other";
}

/* Match the exact successful AIDL void reply required by the AppOS
 * publication hook. Never accept a zero prefix or an object-bearing reply. */
static inline int avm_service_publication_ok(int32_t status, uint64_t size, uint64_t offsets) {
    return !status && size == sizeof(int32_t) && !offsets;
}

static inline int avm_allocator_publication_ok(const char *request, uint32_t method, int32_t status,
                                                uint64_t size, uint64_t offsets) {
    return request && method == 5 && !strcmp(request, "allocator_add") &&
           avm_service_publication_ok(status, size, offsets);
}

struct avm_allocation_fields {
    int32_t width, height, layer_count, format, count;
    uint64_t usage, reserved_size;
};

/* IAllocator V3 allocate2, no extensions. Observe the checked request only,
 * independently of whether AppOS delivered it. Never read the fixed 128-byte
 * name or store Guest addresses. Unaligned AIDL int64s need memcpy. */
static inline int avm_allocation_fields_read(void *opaque,
        int32_t (*copy)(void *, uint64_t, uint8_t *, size_t), uint64_t base,
        uint64_t size, struct avm_allocation_fields *fields) {
    static const uint16_t iface[] = u"android.hardware.graphics.allocator.IAllocator";
    enum { ARGS = 112, NAME = ARGS + 12, NUMBERS = NAME + 128, END = ARGS + 180 };
    _Static_assert(sizeof iface == 94, "IAllocator String16 layout");
    if (!copy || !fields || !base || size != END || base > UINT64_MAX - size) return 0;
    uint8_t header[NAME - 8], tail[END - NUMBERS];
    if (copy(opaque, base + 8, header, sizeof header)) return 0;
    const uint32_t token[] = {UINT32_C(0x53595354), sizeof iface / 2 - 1};
    const uint32_t descriptor[] = {1, 172, 128};
    if (memcmp(header, token, sizeof token) ||
        memcmp(header + 8, iface, sizeof iface) ||
        header[ARGS - 8 - 2] || header[ARGS - 8 - 1] ||
        memcmp(header + ARGS - 8, descriptor, sizeof descriptor)) return 0;
    if (copy(opaque, base + NUMBERS, tail, sizeof tail) ||
        memcmp(tail + 32, (uint8_t[4]){0}, 4)) return 0;
    memcpy(&fields->width, tail, 4);
    memcpy(&fields->height, tail + 4, 4);
    memcpy(&fields->layer_count, tail + 8, 4);
    memcpy(&fields->format, tail + 12, 4);
    memcpy(&fields->usage, tail + 16, 8);
    memcpy(&fields->reserved_size, tail + 24, 8);
    memcpy(&fields->count, tail + 36, 4);
    return 1;
}

/* Observation only. The service role and driver-supplied sender PID
 * distinguish the expected SurfaceFlinger from other AID_SYSTEM clients. */
static inline int avm_allocation_sender(int32_t expected_pid, int32_t sender_pid,
                                        uint32_t uid, uint32_t method, uint64_t offsets) {
    return expected_pid > 0 && sender_pid == expected_pid && uid == 1000 &&
           method == 2 && !offsets;
}

struct avm_allocation_shape {
    int32_t status;
    unsigned objects;
    struct { int offset, is_fd; const char *cookie; } first[2];
};

/* Validate the entire offsets table. Only inspect the first two object
 * types and the cookies of actual FD objects. Never fetch an FD number,
 * pointer field, native handle payload, or exception message. */
static inline int avm_allocation_shape_read(void *opaque,
        int32_t (*copy)(void *, uint64_t, uint8_t *, size_t), uint64_t base,
        uint64_t size, uint64_t table, uint64_t bytes, uint32_t fd_type,
        struct avm_allocation_shape *out) {
    enum { OBJECT_BYTES = 24, MAX_OBJECTS = 16 };
    if (!copy || !out || !base || size < 4 || size > 4096 || (size & 3) ||
        base > UINT64_MAX - size || bytes > MAX_OBJECTS * 8 || (bytes & 7) ||
        (bytes && (!table || table > UINT64_MAX - bytes ||
                   (table < base + size && base < table + bytes)))) return 0;
    struct avm_allocation_shape s = {
        .objects = (unsigned)(bytes / 8), .first = {{-1, 0, "na"}, {-1, 0, "na"}}
    };
    if (copy(opaque, base, (uint8_t *)&s.status, 4) ||
        s.status > 0 || s.status < -129 || (s.status && bytes)) return 0;
    uint64_t end = 4;
    for (unsigned i = 0; i < s.objects; ++i) {
        uint64_t off;
        if (copy(opaque, table + i * 8, (uint8_t *)&off, 8) || off < end ||
            (off & 3) || off > size || size - off < OBJECT_BYTES) return 0;
        end = off + OBJECT_BYTES;
        if (i >= 2) continue;
        uint32_t type;
        if (copy(opaque, base + off, (uint8_t *)&type, 4)) return 0;
        s.first[i].offset = (int)off;
        if (type == fd_type) {
            uint64_t cookie;
            if (copy(opaque, base + off + 16, (uint8_t *)&cookie, 8)) return 0;
            s.first[i].is_fd = 1;
            s.first[i].cookie = !cookie ? "zero" : cookie == 1 ? "one" : "other";
        }
    }
    *out = s;
    return 1;
}

/* NDK IComposer.createClient returns EX_NONE, a strong binder and the
 * stability word. The caller separately verifies its translated object type. */
static inline int avm_composer_client_reply(int32_t status, uint64_t size, uint64_t offset) {
    return !status && offset == 4 && size == 4 + 24 + 4;
}

/* Match a known proxy and its interface token before labelling a synchronous
 * client request. This never authorizes dispatch. The broker checks the
 * resolved node and the complete arguments independently. */
static inline const char *avm_display_method(const uint8_t *data, size_t size,
                                              uint32_t code, int connection) {
    static const uint16_t sf[] = u"android.gui.ISurfaceComposer";
    static const uint16_t events[] = u"android.gui.IDisplayEventConnection";
    size_t bytes = connection ? sizeof events : sizeof sf;
    size_t header = 16 + ((bytes + 3) & ~(size_t)3);
    uint32_t marker, chars;
    if (!data || size < header || size > 128) return NULL;
    memcpy(&marker, data + 8, 4);
    memcpy(&chars, data + 12, 4);
    if (marker != UINT32_C(0x53595354) || chars != bytes / 2 - 1 ||
        memcmp(data + 16, connection ? events : sf, bytes)) return NULL;
    for (size_t i = 16 + bytes; i < header; ++i)
        if (data[i]) return NULL;
    if (connection) return code == 1 && size == header ? "display_channel" : NULL;
    if (code == 2) return size == header + 32 ? "display_connection" : NULL;
    if (size == header + 8) {
        switch (code) {
            case 7: return "display_token";
            case 12: return "display_static_info";
            case 13: return "display_dynamic_info";
            default: return NULL;
        }
    }
    if (size != header) return NULL;
    switch (code) {
        case 6: return "physical_displays";
        case 19: return "boot_display_mode";
        case 34: return "composition_preference";
        case 50: return "desired_mode_specs"; /* header only, token checked by caller */
        case 54: return "display_brightness_support"; /* same token, query only */
        case 78: return "overlay_support";
        default: return NULL;
    }
}

/* AIDL getDisplayBrightnessSupport returns EX_NONE followed by a single
 * bool. An unsupported feature is a successful query, not a failed IPC. */
static inline int avm_display_brightness_support(const int32_t reply[2], uint64_t bytes, uint64_t offsets) {
    if (!reply || bytes != 8 || offsets || reply[0] || (reply[1] != 0 && reply[1] != 1)) return -1;
    return reply[1];
}

/* Keep the vector length only. Never log a physical display ID. */
static inline int avm_display_count(int32_t count, uint64_t bytes, uint64_t offsets) {
    return count >= 0 && count <= 16 && !offsets && bytes == 8 + (uint64_t)count * 8 ? count : -1;
}

/* AIDL Status, non-null BitTube and exactly two translated descriptor
 * objects. Never inspect the descriptor numbers or report a frame. */
static inline int avm_display_channel_pair(const struct avm_allocation_shape *s,
                                            uint64_t size, uint32_t present) {
    return s && !s->status && size == 56 && present == 1 && s->objects == 2 &&
           s->first[0].is_fd && s->first[0].offset == 8 &&
           s->first[1].is_fd && s->first[1].offset == 32;
}

/* IComposerCallback V5 onHotplug / onHotplugEvent. Recognize delivery
 * only. Neither a connected display nor a rendered frame is implied. */
static inline int avm_composer_hotplug(const uint8_t *data, size_t size, uint32_t method) {
    static const uint16_t iface[] = u"android.hardware.graphics.composer3.IComposerCallback";
    const size_t args = 16 + ((sizeof iface + 3) & ~(size_t)3);
    if (!data || (method != 1 && method != 8) || size != args + 12) return 0;
    uint32_t header, chars, event;
    memcpy(&header, data + 8, 4);
    memcpy(&chars, data + 12, 4);
    memcpy(&event, data + args + 8, 4);
    return header == UINT32_C(0x53595354) && chars == sizeof iface / 2 - 1 &&
           !memcmp(data + 16, iface, sizeof iface) && (method != 1 || event <= 1);
}

/* Android 17 IServiceManager. Match the two String16 fields at
 * their ABI offsets, never a name embedded in another argument. */
static inline const char *avm_server_request(const uint8_t *data, size_t size, uint32_t code,
                                             uint64_t offset) {
    static const uint16_t token[] = u"android.os.IServiceManager";
    static const struct {
        const uint16_t *name;
        const char *add, *find;
        size_t bytes;
    } known[] = {
        {u"system_server_dumper", "server_dumper_add", NULL, sizeof u"system_server_dumper"},
        {u"apexservice", NULL, "server_apex_find", sizeof u"apexservice"},
        {u"protolog", "protolog_add", "protolog_find", sizeof u"protolog"},
        {u"protolog_configuration", "protolog_config_add", "protolog_config_find", sizeof u"protolog_configuration"},
        {u"platform_compat", "compat_add", "compat_find", sizeof u"platform_compat"},
        {u"platform_compat_native", "native_compat_add", "native_compat_find", sizeof u"platform_compat_native"},
        /* Binder publications in ActivityManagerService.start(). LocalServices
         * registrations have no transaction and must not be inferred here. */
        {u"batterystats", "batterystats_add", NULL, sizeof u"batterystats"},
        {u"appops", "appops_add", NULL, sizeof u"appops"},
        {u"dataloader_manager", "dataloader_add", NULL, sizeof u"dataloader_manager"},
        {u"power", "power_add", NULL, sizeof u"power"},
        {u"display", "display_add", NULL, sizeof u"display"},
        {u"SurfaceFlingerAIDL", "flinger_add", "flinger_find", sizeof u"SurfaceFlingerAIDL"},
        {u"SurfaceFlinger", "flinger_legacy_add", "flinger_legacy_find", sizeof u"SurfaceFlinger"},
        {u"android.hardware.graphics.composer3.IComposer/default", "composer_add", "composer_find",
         sizeof u"android.hardware.graphics.composer3.IComposer/default"},
        {u"android.hardware.graphics.allocator.IAllocator/default", "allocator_add", "allocator_find",
         sizeof u"android.hardware.graphics.allocator.IAllocator/default"},
        {u"android.system.suspend.ISystemSuspend/default", "suspend_add", "suspend_find",
         sizeof u"android.system.suspend.ISystemSuspend/default"},
        {u"suspend_control", "suspend_ctl_add", "suspend_ctl_find", sizeof u"suspend_control"},
        {u"suspend_control_internal", "suspend_internal_add", "suspend_internal_find",
         sizeof u"suspend_control_internal"},
    };
    const size_t second = 16 + ((sizeof token + 3) & ~(size_t)3);
    if (!data || size < second) return NULL;
    uint32_t n1, n2, isolated;
    memcpy(&n1, data + 12, 4);
    if (n1 != sizeof token / 2 - 1 || memcmp(data + 16, token, sizeof token)) return NULL;
    if (code == 16) {
        uint32_t header;
        memcpy(&header, data + 8, 4);
        return size == second && !offset && header == UINT32_C(0x53595354) &&
            !data[second - 1] && !data[second - 2] ? "server_debug_info" : NULL;
    }
    if (size < second + 4) return NULL;
    memcpy(&n2, data + second, 4);
    // This native HAL has no remote service object. libbinder asks for its
    // declaration and optional APEX name before opening the local driver.
    static const uint16_t mapper[] = u"mapper/minigbm";
    if ((code == 9 || code == 11) && !offset && n2 == sizeof mapper / 2 - 1 &&
        size == second + 4 + ((sizeof mapper + 3) & ~(size_t)3) &&
        !memcmp(data + second + 4, mapper, sizeof mapper)) {
        uint32_t header;
        memcpy(&header, data + 8, 4);
        if (header != UINT32_C(0x53595354) || data[second - 1] || data[second - 2] ||
            data[size - 1] || data[size - 2]) return NULL;
        return code == 9 ? "mapper_declared" : "mapper_apex";
    }
    for (size_t i = 0; i < sizeof known / sizeof known[0]; ++i) {
        size_t bytes = known[i].bytes;
        size_t object = second + 4 + ((bytes + 3) & ~(size_t)3);
        if (n2 != bytes / 2 - 1 || size < object || memcmp(data + second + 4, known[i].name, bytes))
            continue;
        if (code >= 1 && code <= 4 && !offset && size == object) return known[i].find;
        if (code == 9 && !offset && size == object && known[i].find) {
            if (!strcmp(known[i].find, "composer_find")) return "composer_declared";
            if (!strcmp(known[i].find, "allocator_find")) return "allocator_declared";
            return NULL;
        }
        if (code != 5 || offset != object || size != object + 24 + 12) return NULL;
        memcpy(&isolated, data + object + 28, 4);
        return isolated <= 1 ? known[i].add : NULL;
    }
    return NULL;
}

static inline int avm_apex_active_request(const uint8_t *data, size_t size) {
    static const uint16_t iface[] = u"android.apex.IApexService";
    uint32_t chars;
    if (!data || size != 16 + ((sizeof iface + 3) & ~(size_t)3)) return 0;
    memcpy(&chars, data + 12, 4);
    return chars == sizeof iface / 2 - 1 && !memcmp(data + 16, iface, sizeof iface);
}

/* The driver authorizes the real node. Recognize the fixed NDK interface
 * token for diagnostics without reading or retaining the wake lock name. */
static inline int avm_suspend_token(const uint8_t *header, size_t bytes, int release) {
    static const uint16_t acquire[] = u"android.system.suspend.ISystemSuspend";
    static const uint16_t drop[] = u"android.system.suspend.IWakeLock";
    size_t token = release ? sizeof drop : sizeof acquire;
    if (!header || bytes < 16 + token) return 0;
    uint32_t chars;
    memcpy(&chars, header + 12, 4);
    return chars == token / 2 - 1 && !memcmp(header + 16, release ? drop : acquire, token);
}

/* AIDL typed array after EX_NONE. This is only the reported element count.
 * Do not decode package contents or equate this with the activation XML. */
static inline int avm_apex_array_count(const int32_t header[2], size_t size) {
    if (!header || size < 8 || (size & 3) || header[0] || header[1] < 0 ||
        header[1] > 256 || (size_t)header[1] > (size - 8) / 4) return -1;
    return header[1];
}

/* Observe a granted SELinux check in servicemanager. Never infer that an
 * add or lookup transaction succeeded, and never log caller-supplied text. */
static inline const char *avm_service_event(const char *src, const char *dst,
                                            uint32_t granted, int add, int find) {
    if (find >= 1 && find <= 32 && (granted & (1u << (find - 1)))) {
        if (!strcmp(src, "u:r:hal_graphics_composer_default:s0")) {
            if (!strcmp(dst, "u:object_r:hal_graphics_allocator_service:s0"))
                return "allow_composer_find_allocator";
            if (!strcmp(dst, "u:object_r:hal_graphics_mapper_service:s0"))
                return "allow_composer_find_mapper";
        }
        if (!strcmp(src, "u:r:surfaceflinger:s0") && !strcmp(dst, "u:object_r:hal_graphics_composer_service:s0"))
            return "allow_flinger_find_composer";
        if (!strcmp(src, "u:r:surfaceflinger:s0") && !strcmp(dst, "u:object_r:hal_graphics_allocator_service:s0"))
            return "allow_flinger_find_allocator";
        if (!strcmp(src, "u:r:surfaceflinger:s0") && !strcmp(dst, "u:object_r:hal_graphics_mapper_service:s0"))
            return "allow_flinger_find_mapper";
        if (!strcmp(src, "u:r:odsign:s0") && !strcmp(dst, "u:object_r:keystore_service:s0"))
            return "allow_odsign_find_keystore";
        /* apexd and its snapshot helper share the same SELinux domain. */
        if (!strcmp(src, "u:r:apexd:s0") && !strcmp(dst, "u:object_r:vold_service:s0"))
            return "allow_apex_find_vold";
        if (!strcmp(src, "u:r:system_server:s0") && !strcmp(dst, "u:object_r:apex_service:s0"))
            return "allow_server_find_apex";
    }
    int lookup = !strcmp(src, "u:r:keystore:s0");
    if (lookup && add >= 1 && add <= 32 && (granted & (1u << (add - 1)))) {
        if (!strcmp(dst, "u:object_r:keystore_service:s0")) return "allow_keystore_add";
        if (!strcmp(dst, "u:object_r:keystore_maintenance_service:s0")) return "allow_maintenance_add";
    }
    int bit = lookup ? find : add;
    if (bit < 1 || bit > 32 || !(granted & (1u << (bit - 1)))) return NULL;
    if (!strcmp(src, "u:r:hal_graphics_composer_default:s0") &&
        !strcmp(dst, "u:object_r:hal_graphics_composer_service:s0"))
        return "allow_composer_add";
    if (!strcmp(src, "u:r:hal_graphics_allocator_default:s0") &&
        !strcmp(dst, "u:object_r:hal_graphics_allocator_service:s0"))
        return "allow_allocator_add";
    if (!strcmp(src, "u:r:system_server:s0") && !strcmp(dst, "u:object_r:system_server_dumper_service:s0"))
        return "allow_server_dumper_add";
    if (!strcmp(src, "u:r:surfaceflinger:s0") && !strcmp(dst, "u:object_r:surfaceflinger_service:s0"))
        return "allow_flinger_add";
    if (!strcmp(dst, "u:object_r:apex_service:s0")) {
        if (lookup) return "allow_keystore_find_apex";
        if (!strcmp(src, "u:r:apexd:s0")) return "allow_apex_add";
    }
    if (!strcmp(dst, "u:object_r:hal_keymint_service:s0")) {
        if (lookup) return "allow_keystore_find_keymint";
        if (!strcmp(src, "u:r:hal_keymint_system:s0")) return "allow_keymint_add";
    }
    return NULL;
}
#endif
