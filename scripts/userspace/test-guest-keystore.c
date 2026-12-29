/* SPDX-License-Identifier: AGPL-3.0-only */
#include "guest-keystore-log.h"
#include "guest-service-log.h"
#include "guest-zygote.h"
#include "binder-status.h"
#include <assert.h>
#include <stdio.h>

struct status_buffer {
    const int32_t *words;
    size_t size;
    uint64_t fail_at;
    int check_skips;
};

static int32_t scalar(void *opaque, uint64_t address, uint8_t *dst, size_t size) {
    struct status_buffer *source = opaque;
    uint64_t offset = address - 4096;
    assert(offset <= source->size && size <= source->size - offset);
    assert(size == 4 || size == 2);
    if (source->check_skips) {
        // Even on a malformed read, never fetch opaque header, message or stack data.
        assert(offset + size <= 8 || offset >= 12);
        assert(offset + size <= 20 || offset >= 24);
        assert(offset + size <= 32 || offset >= 36);
    }
    if (offset == source->fail_at) return -1;
    memcpy(dst, (const uint8_t *)source->words + offset, size);
    return 0;
}

struct allocation_parcel {
    uint8_t data[292];
    uint64_t fail_at;
};

static int32_t allocation_part(void *opaque, uint64_t address, uint8_t *dst, size_t size) {
    struct allocation_parcel *parcel = opaque;
    const uint64_t at = address - 4096;
    // The untrusted name occupies [124, 252) and must never be fetched.
    assert((at == 8 && size == 116) || (at == 252 && size == 40));
    if (at == parcel->fail_at) return -1;
    memcpy(dst, parcel->data + at, size);
    return 0;
}

static void test_graphics_allocation(void) {
    struct allocation_parcel p = {.data = {
        [8] = 'T', [9] = 'S', [10] = 'Y', [11] = 'S', [12] = 46,
        [112] = 1, [116] = 172, [120] = 128,
        [252] = 128, [253] = 2, [256] = 224, [257] = 1, [260] = 1, [264] = 5,
        [268] = 7, [275] = 128, [276] = 8, [280] = 1, [288] = 2
    }};
    memcpy(p.data + 16, u"android.hardware.graphics.allocator.IAllocator", 94);
    memset(p.data + 124, 'x', 128);
    struct avm_allocation_fields f;
    const size_t n = sizeof p.data;
    assert(avm_allocation_fields_read(&p, allocation_part, 4096, n, &f));
    assert(f.width == 640 && f.height == 480 && f.layer_count == 1 && f.format == 5 && f.count == 2);
    assert(f.usage == UINT64_C(0x8000000000000007) && f.reserved_size == UINT64_C(0x100000008));
    assert(!avm_allocation_fields_read(&p, allocation_part, 0, n, &f));
    assert(!avm_allocation_fields_read(&p, allocation_part, UINT64_MAX - n + 1, n, &f));
    assert(!avm_allocation_fields_read(&p, allocation_part, 4096, n - 1, &f));
    assert(!avm_allocation_fields_read(&p, allocation_part, 4096, n + 1, &f));
    const unsigned corrupt[] = {8, 12, 16, 109, 110, 111, 112, 116, 120, 284};
    for (size_t i = 0; i < sizeof corrupt / sizeof corrupt[0]; ++i) {
        p.data[corrupt[i]] ^= 1;
        assert(!avm_allocation_fields_read(&p, allocation_part, 4096, n, &f));
        p.data[corrupt[i]] ^= 1;
    }
    p.fail_at = 8;
    assert(!avm_allocation_fields_read(&p, allocation_part, 4096, n, &f));
    p.fail_at = 252;
    assert(!avm_allocation_fields_read(&p, allocation_part, 4096, n, &f));

    const char output[] = "output buffer not gpu writeable";
    const char suffix[] = "output buffer not gpu writeable with details";
    assert(!strcmp(avm_flinger_error(output, sizeof output - 1), "output_buffer_not_gpu_writable"));
    assert(!strcmp(avm_flinger_error(output, sizeof output - 2), "other"));
    assert(!strcmp(avm_flinger_error(output, sizeof output), "other"));
    assert(!strcmp(avm_flinger_error(suffix, sizeof suffix - 1), "other"));
}

struct allocation_reply {
    int32_t status;
    uint64_t offsets[3], cookies[2], fail_at;
    uint32_t types[2];
};

static int32_t reply_part(void *opaque, uint64_t address, uint8_t *dst, size_t size) {
    struct allocation_reply *r = opaque;
    if (address == r->fail_at) return -1;
    if (address == 4096 && size == 4) memcpy(dst, &r->status, 4);
    else if (address >= 8192 && address <= 8208 && !(address & 7) && size == 8)
        memcpy(dst, &r->offsets[(address - 8192) / 8], 8);
    else if ((address == 4116 || address == 4140) && size == 4)
        memcpy(dst, &r->types[address == 4140], 4);
    else if ((address == 4132 || address == 4156) && size == 8)
        memcpy(dst, &r->cookies[address == 4156], 8);
    else assert(0); // No FD number, opaque payload, or third object read.
    return 0;
}

static void test_allocation_reply(void) {
    assert(avm_allocation_sender(42, 42, 1000, 2, 0));
    assert(!avm_allocation_sender(42, 41, 1000, 2, 0));
    assert(!avm_allocation_sender(0, 0, 1000, 2, 0));
    assert(!avm_allocation_sender(42, 42, 0, 2, 0));
    assert(!avm_allocation_sender(42, 42, 1000, 3, 0));
    assert(!avm_allocation_sender(42, 42, 1000, 2, 8));
    const uint32_t fd = UINT32_C(0x66642a85);
    struct allocation_reply r = {.offsets = {20, 44, 68}, .cookies = {0, 1}, .types = {fd, fd}};
    struct avm_allocation_shape s;
    assert(avm_allocation_shape_read(&r, reply_part, 4096, 92, 8192, 24, fd, &s));
    assert(s.objects == 3 && s.status == 0 && s.first[0].offset == 20 && s.first[1].offset == 44);
    assert(s.first[0].is_fd && !strcmp(s.first[0].cookie, "zero"));
    assert(s.first[1].is_fd && !strcmp(s.first[1].cookie, "one"));
    r.cookies[0] = UINT64_MAX;
    r.types[1] = 0;
    r.fail_at = 4156;
    assert(avm_allocation_shape_read(&r, reply_part, 4096, 68, 8192, 16, fd, &s));
    assert(s.first[0].is_fd && !strcmp(s.first[0].cookie, "other"));
    assert(!s.first[1].is_fd && !strcmp(s.first[1].cookie, "na"));
    r.fail_at = 4132;
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 68, 8192, 16, fd, &s));
    r.fail_at = 0;
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 64, 8192, 16, fd, &s));
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 4100, 8192, 16, fd, &s));
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 68, 8192, 15, fd, &s));
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 68, 8192, 136, fd, &s));
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 68, 4104, 16, fd, &s));
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 68, UINT64_MAX - 8, 16, fd, &s));
    assert(!avm_allocation_shape_read(&r, reply_part, UINT64_MAX - 8, 68, 8192, 16, fd, &s));
    r.offsets[2] = 64;
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 92, 8192, 24, fd, &s));
    r.offsets[1] = UINT64_MAX;
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 92, 8192, 16, fd, &s));
    r.offsets[1] = 45;
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 92, 8192, 16, fd, &s));
    r.status = -8;
    assert(avm_allocation_shape_read(&r, reply_part, 4096, 16, 0, 0, fd, &s));
    assert(s.status == -8 && !s.objects && s.first[0].offset == -1);
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 92, 8192, 16, fd, &s));
    r.status = 1;
    assert(!avm_allocation_shape_read(&r, reply_part, 4096, 16, 0, 0, fd, &s));
}

static void test_graphics_composer(void) {
    static const uint16_t name[] = u"android.hardware.graphics.composer3.IComposer/default";
    uint8_t parcel[256] = {[12] = 26, [72] = sizeof name / 2 - 1};
    memcpy(parcel + 16, u"android.os.IServiceManager", 54);
    memcpy(parcel + 76, name, sizeof name);
    const size_t off = 76 + ((sizeof name + 3) & ~(size_t)3);
    assert(!strcmp(avm_server_request(parcel, off, 9, 0), "composer_declared"));
    assert(!strcmp(avm_server_request(parcel, off, 2, 0), "composer_find"));
    assert(!strcmp(avm_server_request(parcel, off + 36, 5, off), "composer_add"));
    assert(!avm_server_request(parcel, off + 36, 5, off - 4));
    assert(!avm_server_request(parcel, off + 35, 5, off));
    assert(!avm_server_request(parcel, off, 9, off));
    parcel[76] ^= 1;
    assert(!avm_server_request(parcel, off + 36, 5, off));

    const char *src = "u:r:hal_graphics_composer_default:s0";
    const char *target = "u:object_r:hal_graphics_composer_service:s0";
    assert(!strcmp(avm_service_event(src, target, 2, 2, 1), "allow_composer_add"));
    assert(!strcmp(avm_service_event("u:r:surfaceflinger:s0", target, 1, 2, 1),
                   "allow_flinger_find_composer"));
    assert(!avm_service_event(src, target, 1, 2, 1));
    assert(!avm_service_event("u:r:hal_graphics_allocator_default:s0", target, 2, 2, 1));
    assert(!avm_service_event("u:r:surfaceflinger:s0", target, 2, 2, 1));
    assert(!avm_service_event(src, "u:object_r:hal_graphics_allocator_service:s0", 2, 2, 1));
    assert(!strcmp(avm_service_event(src, "u:object_r:hal_graphics_allocator_service:s0", 1, 2, 1),
                   "allow_composer_find_allocator"));
    assert(!strcmp(avm_service_event(src, "u:object_r:hal_graphics_mapper_service:s0", 1, 2, 1),
                   "allow_composer_find_mapper"));
    assert(!avm_service_event(src, "u:object_r:hal_graphics_mapper_service:s0", 2, 2, 1));
    assert(!avm_service_event(src, "u:object_r:default_android_service:s0", 1, 2, 1));

    uint8_t mapper[108] = {[8] = 'T', [9] = 'S', [10] = 'Y', [11] = 'S', [12] = 26, [72] = 14};
    memcpy(mapper + 16, u"android.os.IServiceManager", 54);
    memcpy(mapper + 76, u"mapper/minigbm", 30);
    assert(!strcmp(avm_server_request(mapper, sizeof mapper, 9, 0), "mapper_declared"));
    assert(!strcmp(avm_server_request(mapper, sizeof mapper, 11, 0), "mapper_apex"));
    assert(!avm_server_request(mapper, sizeof mapper, 2, 0));
    assert(!avm_server_request(mapper, sizeof mapper, 9, 4));
    assert(!avm_server_request(mapper, sizeof mapper - 1, 11, 0));
    mapper[107] = 1;
    assert(!avm_server_request(mapper, sizeof mapper, 9, 0));
    mapper[107] = 0;
    mapper[8] = 0;
    assert(!avm_server_request(mapper, sizeof mapper, 11, 0));
    mapper[8] = 'T';
    mapper[76] ^= 1;
    assert(!avm_server_request(mapper, sizeof mapper, 11, 0));

    assert(avm_composer_client_reply(0, 32, 4));
    assert(!avm_composer_client_reply(1, 32, 4));
    assert(!avm_composer_client_reply(0, 32, 8));
    assert(!avm_composer_client_reply(0, 28, 4));
    assert(!avm_composer_client_reply(0, 36, 4));

    static const uint16_t iface[] = u"android.hardware.graphics.composer3.IComposerCallback";
    uint8_t callback[160] = {[8] = 'T', [9] = 'S', [10] = 'Y', [11] = 'S', [12] = sizeof iface / 2 - 1};
    memcpy(callback + 16, iface, sizeof iface);
    const size_t n = 16 + ((sizeof iface + 3) & ~(size_t)3) + 12;
    assert(avm_composer_hotplug(callback, n, 1));
    callback[n - 4] = 1;
    assert(avm_composer_hotplug(callback, n, 8));
    assert(!avm_composer_hotplug(callback, n - 1, 8));
    assert(!avm_composer_hotplug(callback, n + 4, 8));
    assert(!avm_composer_hotplug(callback, n, 2));
    callback[n - 4] = 2;
    assert(!avm_composer_hotplug(callback, n, 1));
    callback[8] = 0;
    assert(!avm_composer_hotplug(callback, n, 8));
    callback[8] = 'T';
    callback[16] ^= 1;
    assert(!avm_composer_hotplug(callback, n, 8));
}

static void test_service_error(void) {
    const int32_t empty[] = {-8, 0, 0, 0, 7};
    const int32_t absent[] = {-8, -1, 0, -68};
    const int32_t odd[] = {-8, 1, 65, 0, 4};
    const int32_t rich[] = {-127, 8, 91, -8, 2, 0x420041, 0, 8, 92, -33};
    struct status_buffer buf = {empty, sizeof empty, UINT64_MAX, 0};
    int32_t error = 0;
    assert(avm_service_error(&buf, scalar, 4096, buf.size, &error) && error == 7);
    buf = (struct status_buffer){absent, sizeof absent, UINT64_MAX, 0};
    assert(avm_service_error(&buf, scalar, 4096, buf.size, &error) && error == -68);
    buf = (struct status_buffer){odd, sizeof odd, UINT64_MAX, 0};
    assert(avm_service_error(&buf, scalar, 4096, buf.size, &error) && error == 4);
    buf = (struct status_buffer){rich, sizeof rich, UINT64_MAX, 1};
    assert(avm_service_error(&buf, scalar, 4096, buf.size, &error) && error == -33);
    for (size_t size = 0; size < sizeof rich; ++size) {
        buf.size = size;
        assert(!avm_service_error(&buf, scalar, 4096, size, &error));
    }
    buf.size = sizeof rich;
    for (size_t i = 0; i < buf.size; i += 4) {
        if (i == 8 || i == 20 || i == 32) continue;
        buf.fail_at = i;
        assert(!avm_service_error(&buf, scalar, 4096, buf.size, &error));
    }
    assert(!avm_service_error(&buf, scalar, UINT64_MAX - 8, sizeof rich, &error));
    const int32_t invalid[][5] = {
        {0, 0, 0, 0, 7}, {-128, 0, 0, 0, 7}, {-8, INT32_MAX, 0, 0, 7},
        {-8, -2, 0, 0, 7}, {-8, 0, 1, 0, 7}, {-8, 0, 0, -4, 7},
        {-8, 0, 0, 8, 7}, {-8, -1, 0, 7, 8}, {-127, 1, -8, 0, 7},
        {-127, -4, -8, 0, 7}, {-127, INT32_MAX, -8, 0, 7},
    };
    for (size_t i = 0; i < sizeof invalid / sizeof invalid[0]; ++i) {
        buf = (struct status_buffer){invalid[i], sizeof invalid[i], UINT64_MAX, 0};
        assert(!avm_service_error(&buf, scalar, 4096, buf.size, &error));
    }
    assert(error == -33);
    puts("Guest Binder service-specific status checks passed");
}

static void test_display_calls(void) {
    uint32_t parcel[27] = {0, 0, 0x53595354, 28};
    const uint8_t *data = (const uint8_t *)parcel;
    memcpy(parcel + 4, u"android.gui.ISurfaceComposer", sizeof u"android.gui.ISurfaceComposer");
    assert(!strcmp(avm_display_method(data, 108, 2, 0), "display_connection"));
    assert(!strcmp(avm_display_method(data, 76, 34, 0), "composition_preference"));
    assert(!strcmp(avm_display_method(data, 76, 19, 0), "boot_display_mode"));
    assert(!strcmp(avm_display_method(data, 76, 78, 0), "overlay_support"));
    assert(!strcmp(avm_display_method(data, 76, 6, 0), "physical_displays"));
    assert(!strcmp(avm_display_method(data, 84, 7, 0), "display_token"));
    assert(!strcmp(avm_display_method(data, 84, 12, 0), "display_static_info"));
    assert(!strcmp(avm_display_method(data, 84, 13, 0), "display_dynamic_info"));
    assert(!strcmp(avm_display_method(data, 76, 50, 0), "desired_mode_specs"));
    assert(!strcmp(avm_display_method(data, 76, 54, 0), "display_brightness_support"));
    assert(!avm_display_method(data, 84, 54, 0));
    assert(!avm_display_method(data, 76, 54, 1));
    assert(!avm_display_method(data, 76, 55, 0));
    int32_t support[] = {0, 0};
    assert(avm_display_brightness_support(support, 8, 0) == 0);
    support[1] = 1;
    assert(avm_display_brightness_support(support, 8, 0) == 1);
    assert(avm_display_brightness_support(support, 8, 8) == -1);
    assert(avm_display_brightness_support(support, 4, 0) == -1);
    assert(avm_display_brightness_support(support, 12, 0) == -1);
    support[0] = -1;
    assert(avm_display_brightness_support(support, 8, 0) == -1);
    support[0] = 0;
    support[1] = 2;
    assert(avm_display_brightness_support(support, 8, 0) == -1);
    assert(!avm_display_method(data, 76, 7, 0));
    assert(!avm_display_method(data, 84, 6, 0));
    assert(avm_display_count(0, 8, 0) == 0 && avm_display_count(1, 16, 0) == 1);
    assert(avm_display_count(1, 8, 0) == -1 && avm_display_count(1, 16, 8) == -1);
    assert(avm_display_count(-1, 0, 0) == -1 && avm_display_count(17, 144, 0) == -1);
    assert(!avm_display_method(data, 107, 2, 0));
    assert(!avm_display_method(data, 76, 2, 0));
    assert(!avm_display_method(data, 76, 34, 1));
    assert(!avm_display_method(data, 108, 78, 0));
    parcel[18] = 0x10000;
    assert(!avm_display_method(data, 76, 34, 0));
    parcel[3] = 35;
    memcpy(parcel + 4, u"android.gui.IDisplayEventConnection", sizeof u"android.gui.IDisplayEventConnection");
    assert(!strcmp(avm_display_method(data, 88, 1, 1), "display_channel"));
    assert(!avm_display_method(data, 88, 1, 0));
    assert(!avm_display_method(data, 88, 2, 1));
    assert(!avm_display_method(data, 84, 1, 1));
    parcel[2] = 0;
    assert(!avm_display_method(data, 88, 1, 1));
    struct avm_allocation_shape pair = {.objects = 2, .first = {{8, 1, "one"}, {32, 1, "one"}}};
    assert(avm_display_channel_pair(&pair, 56, 1));
    assert(!avm_display_channel_pair(&pair, 56, 0));
    assert(!avm_display_channel_pair(&pair, 60, 1));
    pair.first[1].offset = 36;
    assert(!avm_display_channel_pair(&pair, 56, 1));
    pair.first[1].offset = 32;
    pair.first[0].is_fd = 0;
    assert(!avm_display_channel_pair(&pair, 56, 1));
}

int main(void) {
    test_display_calls();
    assert(avm_zygote_leader_stat("/proc/32165/task/32165/stat", 32165));
    assert(!avm_zygote_leader_stat("/proc/0/task/0/stat", 0));
    assert(!avm_zygote_leader_stat("/proc/32225/task/32165/stat", 32165));
    assert(!avm_zygote_leader_stat("/proc/32165/task/32225/stat", 32165));
    assert(!avm_zygote_leader_stat("/proc/032165/task/32165/stat", 32165));
    assert(!avm_zygote_leader_stat("/proc/32165/task/32165/statm", 32165));
    assert(!avm_zygote_leader_stat("/proc/32165/task/32165/../stat", 32165));
    puts("Guest Zygote leader stat path checks passed");
    unsigned line = 0;
    const char site[] = "zygote F runtime.cc:123] private";
    const char badsite[] = "runtime.cc:123456] private";
    assert(!strcmp(zygote_log_site(site, sizeof site, &line), "runtime.cc") && line == 123);
    assert(!zygote_log_site(site, sizeof site - 1, &line));
    assert(!zygote_log_site(badsite, sizeof badsite, &line));
    const char boot[] = "Boot level cache not initialized";
    const char absent[] = "Boot stage key absent";
    assert(!strcmp(keystore_startup_event(absent, sizeof absent), "boot_stage_key_absent"));
    assert(!keystore_startup_event("Boot stage key ", sizeof("Boot stage key ")));
    assert(!strcmp(keystore_startup_event(boot, sizeof boot), "boot_cache_missing"));
    assert(!keystore_startup_event(boot, sizeof boot - 1));
    test_service_error();
    test_graphics_allocation();
    test_allocation_reply();
    test_graphics_composer();
    const char panic[] = "system/security/keystore2/src/keystore2_main.rs:1: panicked at src/globals.rs:42";
    assert(!strcmp(keystore_startup_event(panic, sizeof panic), "globals_panic"));
    assert(!keystore_startup_event(panic, sizeof panic - 1));
    const char error[] = "startup: Failed to construct mandatory security level TEE: private suffix";
    assert(!strcmp(keystore_startup_event(error, sizeof error), "tee_unavailable"));
    assert(!keystore_startup_event(error, sizeof error - 1));
    assert(!keystore_startup_event(error, 4097));
    assert(!keystore_startup_event(error, 0));
    const char compound[] = "ignored\0Failed to open database";
    assert(!keystore_startup_event(compound, sizeof compound));
    const char failed[] = "Failed to register service android.system.keystore2.IKeystoreService/default";
    assert(!strcmp(keystore_startup_event(failed, sizeof failed), "register_failed"));
    const char other[] = "Failed to register service android.security.compat";
    assert(!keystore_startup_event(other, sizeof other));
    const char ok[] = "Successfully registered Keystore 2.0 service.";
    assert(!strcmp(keystore_startup_event(ok, sizeof ok), "services_registered"));
    const char globals[] = "system/security/keystore2/src/globals.rs:321: private suffix";
    assert(!strcmp(keystore_startup_event(globals, sizeof globals), "globals"));
    const char secret[] = "private unreadable message";
    assert(!keystore_startup_event(secret, sizeof secret));
    const char key_error[] = "Failed to create new key: secret details";
    assert(!strcmp(signing_startup_event(key_error, sizeof key_error), "create_failed"));
    assert(!signing_startup_event(key_error, sizeof key_error - 1));
    assert(!signing_startup_event(compound, sizeof compound));
    assert(!signing_startup_event(secret, sizeof secret));
    puts("Guest keystore diagnostic event filtering passed");
    const char *hal = "u:r:hal_keymint_system:s0", *client = "u:r:keystore:s0";
    const char *server = "u:r:system_server:s0", *dumper = "u:object_r:system_server_dumper_service:s0";
    assert(!strcmp(avm_service_event(server, dumper, 2, 2, 1), "allow_server_dumper_add"));
    assert(!avm_service_event(server, dumper, 1, 2, 1));
    assert(!avm_service_event("u:r:system_server_startup:s0", dumper, 2, 2, 1));
    assert(!avm_service_event(server, "u:object_r:default_android_service:s0", 2, 2, 1));
    uint8_t parcel[156] = {[12] = 26, [72] = 20};
    memcpy(parcel + 16, u"android.os.IServiceManager", 54);
    assert(!avm_server_request(parcel, 72, 16, 0));
    uint32_t magic = UINT32_C(0x53595354);
    memcpy(parcel + 8, &magic, 4);
    assert(!strcmp(avm_server_request(parcel, 72, 16, 0), "server_debug_info"));
    assert(!avm_server_request(parcel, 71, 16, 0));
    assert(!avm_server_request(parcel, 76, 16, 0));
    assert(!avm_server_request(parcel, 72, 16, 4));
    parcel[71] = 1;
    assert(!avm_server_request(parcel, 72, 16, 0));
    parcel[71] = 0;
    memcpy(parcel + 76, u"system_server_dumper", 42);
    assert(!strcmp(avm_server_request(parcel, sizeof parcel, 5, 120), "server_dumper_add"));
    assert(!avm_server_request(parcel, sizeof parcel - 1, 5, 120));
    assert(!avm_server_request(parcel, sizeof parcel, 5, 124));
    parcel[76] = 'z';
    assert(!avm_server_request(parcel, sizeof parcel, 5, 120));
    parcel[76] = 's';
    parcel[148] = 2;
    assert(!avm_server_request(parcel, sizeof parcel, 5, 120));
    parcel[72] = 8;
    memcpy(parcel + 76, u"protolog", 18);
    assert(!strcmp(avm_server_request(parcel, 96, 4, 0), "protolog_find"));
    assert(!strcmp(avm_server_request(parcel, 132, 5, 96), "protolog_add"));
    assert(!avm_server_request(parcel, 96, 4, 8));
    assert(!avm_server_request(parcel, 95, 4, 0));
    assert(!avm_server_request(parcel, 96, 5, 0));
    parcel[72] = 11;
    memcpy(parcel + 76, u"apexservice", 24);
    assert(!strcmp(avm_server_request(parcel, 100, 4, 0), "server_apex_find"));
    assert(!avm_server_request(parcel, 100, 7, 0));
    assert(!avm_server_request(parcel, 100, 4, 4));
    memset(parcel + 76, 0, sizeof parcel - 76);
    parcel[72] = 12;
    memcpy(parcel + 76, u"batterystats", 26);
    assert(!strcmp(avm_server_request(parcel, 140, 5, 104), "batterystats_add"));
    assert(!avm_server_request(parcel, 104, 2, 0));
    assert(!avm_server_request(parcel, 140, 5, 100));
    parcel[72] = 6;
    memcpy(parcel + 76, u"appops", 14);
    assert(!strcmp(avm_server_request(parcel, 128, 5, 92), "appops_add"));
    assert(!avm_server_request(parcel, 128, 4, 92));
    assert(!avm_server_request(parcel, 127, 5, 92));
    uint8_t suspend[256] = {[12] = 26};
    static const uint16_t svc[] = u"android.system.suspend.ISystemSuspend/default";
    memcpy(suspend + 16, u"android.os.IServiceManager", 54);
    suspend[72] = sizeof svc / 2 - 1;
    memcpy(suspend + 76, svc, sizeof svc);
    size_t base = 76 + ((sizeof svc + 3) & ~(size_t)3);
    assert(!strcmp(avm_server_request(suspend, base, 2, 0), "suspend_find"));
    assert(!strcmp(avm_server_request(suspend, base + 36, 5, base), "suspend_add"));
    assert(!avm_server_request(suspend, base, 7, 0));
    assert(!avm_server_request(suspend, base + 36, 5, base + 4));
    static const uint16_t suspend_iface[] = u"android.system.suspend.ISystemSuspend";
    static const uint16_t release[] = u"android.system.suspend.IWakeLock";
    suspend[12] = sizeof suspend_iface / 2 - 1;
    memcpy(suspend + 16, suspend_iface, sizeof suspend_iface);
    assert(avm_suspend_token(suspend, 16 + sizeof suspend_iface, 0));
    assert(!avm_suspend_token(suspend, 15 + sizeof suspend_iface, 0));
    assert(!avm_suspend_token(suspend, sizeof suspend, 1));
    suspend[12] = sizeof release / 2 - 1;
    memcpy(suspend + 16, release, sizeof release);
    assert(avm_suspend_token(suspend, 16 + sizeof release, 1));
    assert(!avm_suspend_token(suspend, sizeof suspend, 0));
    uint8_t flinger[116] = {[12] = 26, [72] = 18};
    memcpy(flinger + 16, u"android.os.IServiceManager", 54);
    memcpy(flinger + 76, u"SurfaceFlingerAIDL", 38);
    assert(!strcmp(avm_server_request(flinger, sizeof flinger, 2, 0), "flinger_find"));
    assert(!avm_server_request(flinger, sizeof flinger, 7, 0));
    uint8_t publication[152] = {0};
    memcpy(publication, flinger, sizeof flinger);
    assert(!strcmp(avm_server_request(publication, sizeof publication, 5, 116), "flinger_add"));
    assert(!avm_server_request(publication, sizeof publication, 5, 112));
    assert(!avm_server_request(publication, sizeof publication - 1, 5, 116));
    assert(avm_service_publication_ok(0, 4, 0));
    assert(!avm_service_publication_ok(-1, 4, 0));
    assert(!avm_service_publication_ok(0, 3, 0));
    assert(!avm_service_publication_ok(0, 8, 0));
    assert(!avm_service_publication_ok(0, 4, 8));
    assert(avm_allocator_publication_ok("allocator_add", 5, 0, 4, 0));
    assert(!avm_allocator_publication_ok("allocator_add", 5, -3, 4, 0));
    assert(!avm_allocator_publication_ok("allocator_add", 5, 0, 8, 0));
    assert(!avm_allocator_publication_ok("allocator_add", 5, 0, 4, 8));
    assert(!avm_allocator_publication_ok("allocator_add", 2, 0, 4, 0));
    assert(!avm_allocator_publication_ok("allocator_find", 5, 0, 4, 0));
    assert(!avm_allocator_publication_ok("composer_add", 5, 0, 4, 0));
    assert(!avm_allocator_publication_ok(NULL, 5, 0, 4, 0));
    uint8_t allocator[256] = {[12] = 26};
    static const uint16_t allocator_name[] = u"android.hardware.graphics.allocator.IAllocator/default";
    memcpy(allocator + 16, u"android.os.IServiceManager", 54);
    allocator[72] = sizeof allocator_name / 2 - 1;
    memcpy(allocator + 76, allocator_name, sizeof allocator_name);
    size_t off = 76 + ((sizeof allocator_name + 3) & ~(size_t)3);
    assert(!strcmp(avm_server_request(allocator, off, 9, 0), "allocator_declared"));
    assert(!strcmp(avm_server_request(allocator, off, 2, 0), "allocator_find"));
    assert(!strcmp(avm_server_request(allocator, off + 36, 5, off), "allocator_add"));
    assert(!avm_server_request(allocator, off + 36, 5, off - 4));
    assert(!avm_server_request(allocator, off + 35, 5, off));
    const char *allocator_ctx = "u:object_r:hal_graphics_allocator_service:s0";
    const char *allocator_src = "u:r:hal_graphics_allocator_default:s0";
    assert(!strcmp(avm_service_event(allocator_src, allocator_ctx, 2, 2, 1), "allow_allocator_add"));
    assert(!strcmp(avm_service_event("u:r:surfaceflinger:s0", allocator_ctx, 1, 2, 1),
                   "allow_flinger_find_allocator"));
    const char *mapper_ctx = "u:object_r:hal_graphics_mapper_service:s0";
    assert(!strcmp(avm_service_event("u:r:surfaceflinger:s0", mapper_ctx, 1, 2, 1),
                   "allow_flinger_find_mapper"));
    assert(!avm_service_event("u:r:surfaceflinger:s0", mapper_ctx, 2, 2, 1));
    assert(!avm_service_event(allocator_src, mapper_ctx, 1, 2, 1));
    assert(!avm_service_event(allocator_src, allocator_ctx, 1, 2, 1));
    assert(!avm_service_event(server, allocator_ctx, 2, 2, 1));
    assert(!strcmp(avm_service_event("u:r:surfaceflinger:s0", "u:object_r:surfaceflinger_service:s0",
                                     2, 2, 1), "allow_flinger_add"));
    assert(!avm_service_event(server, "u:object_r:surfaceflinger_service:s0", 2, 2, 1));
    const char missing_egl[] = "couldn't find an OpenGL ES implementation from secret";
    const char config[] = "no suitable EGLConfig found, giving up (format: 1, vendor: private)";
    assert(!strcmp(avm_flinger_error(config, sizeof config - 1), "egl_config_missing"));
    assert(!strcmp(avm_flinger_error(config + 1, sizeof config - 2), "other"));
    assert(!strcmp(avm_flinger_error(config, sizeof config), "other"));
    assert(!strcmp(avm_flinger_error(missing_egl, sizeof missing_egl - 1), "gles_unavailable"));
    assert(!strcmp(avm_flinger_error(missing_egl, 20), "other"));
    assert(!strcmp(avm_flinger_error(missing_egl, sizeof missing_egl), "other"));
    const char missing_hw[] = "failed to get hwcomposer service";
    assert(!strcmp(avm_flinger_error(missing_hw, sizeof missing_hw - 1), "composer_unavailable"));
    const char mapper[] = "gralloc-mapper is missing";
    const char passthrough[] = "gralloc-mapper must be in passthrough mode";
    const char unrelated[] = "gralloc-mapper is missing extra text";
    assert(!strcmp(avm_flinger_error(mapper, sizeof mapper - 1), "mapper_missing"));
    assert(!strcmp(avm_flinger_error(mapper, sizeof mapper - 2), "other"));
    assert(!strcmp(avm_flinger_error(mapper, sizeof mapper), "other"));
    assert(!strcmp(avm_flinger_error(passthrough, sizeof passthrough - 1), "mapper_not_passthrough"));
    assert(!strcmp(avm_flinger_error(unrelated, sizeof unrelated - 1), "other"));
    flinger[72]--;
    assert(!avm_server_request(flinger, sizeof flinger, 2, 0));
    uint8_t active[68] = {[12] = 25};
    memcpy(active + 16, u"android.apex.IApexService", 52);
    assert(avm_apex_active_request(active, sizeof active));
    assert(!avm_apex_active_request(active, sizeof active - 1));
    active[16] = 'b';
    assert(!avm_apex_active_request(active, sizeof active));
    const int32_t array[] = {0, 44};
    assert(avm_apex_array_count(array, 8192) == 44);
    assert(avm_apex_array_count(array, 12) < 0);
    assert(avm_apex_array_count(array, 8193) < 0);
    assert(avm_apex_array_count((int32_t[]){-1, 44}, 8192) < 0);
    assert(avm_apex_array_count((int32_t[]){0, -1}, 8192) < 0);
    assert(avm_apex_array_count((int32_t[]){0, 257}, 8192) < 0);
    const char *target = "u:object_r:hal_keymint_service:s0", *apex = "u:object_r:apex_service:s0";
    assert(!strcmp(avm_service_event(server, apex, 1, 2, 1), "allow_server_find_apex"));
    assert(!avm_service_event(server, apex, 2, 2, 1));
    assert(!avm_service_event("u:r:system_server_startup:s0", apex, 1, 2, 1));
    assert(!strcmp(avm_service_event(hal, target, 2, 2, 1), "allow_keymint_add"));
    assert(!strcmp(avm_service_event(client, target, 1, 2, 1), "allow_keystore_find_keymint"));
    assert(!avm_service_event(hal, target, 0, 2, 1));
    assert(!avm_service_event(hal, target, 1, 2, 1));
    assert(!avm_service_event(client, target, 2, 2, 1));
    const char *ks = "u:object_r:keystore_service:s0", *maint = "u:object_r:keystore_maintenance_service:s0";
    assert(!strcmp(avm_service_event(client, ks, 2, 2, 1), "allow_keystore_add"));
    assert(!strcmp(avm_service_event("u:r:odsign:s0", ks, 1, 2, 1), "allow_odsign_find_keystore"));
    assert(!avm_service_event("u:r:odsign:s0", ks, 2, 2, 1));
    assert(!avm_service_event("u:r:odsign:s0", ks, 1, 2, 0));
    assert(!strcmp(avm_service_event(client, maint, 2, 2, 1), "allow_maintenance_add"));
    assert(!avm_service_event(hal, ks, 2, 2, 1));
    assert(!avm_service_event(client, maint, 1, 2, 1));
    assert(!avm_service_event(client, ks, UINT32_MAX, 33, 1));
    assert(!avm_service_event(hal, target, UINT32_MAX, -1, 1));
    assert(!avm_service_event(client, target, UINT32_MAX, 2, 33));
    assert(!avm_service_event(hal, apex, 3, 2, 1));
    assert(!avm_service_event("u:r:apexd:s0", target, 3, 2, 1));
    assert(!avm_service_event("u:r:hal_keymint_default:s0", target, 3, 2, 1));
    assert(!strcmp(avm_service_event(client, apex, 1, 2, 1), "allow_keystore_find_apex"));
    assert(!strcmp(avm_service_event("u:r:apexd:s0", apex, 2, 2, 1), "allow_apex_add"));
    const char *apexd = "u:r:apexd:s0", *vold = "u:object_r:vold_service:s0";
    assert(!strcmp(avm_service_event(apexd, vold, 1, 2, 1), "allow_apex_find_vold"));
    assert(!avm_service_event(apexd, vold, 0, 2, 1));
    assert(!avm_service_event(apexd, vold, 2, 2, 1));
    assert(!avm_service_event(apexd, vold, UINT32_MAX, 2, 0));
    assert(!avm_service_event(apexd, vold, UINT32_MAX, 2, 33));
    assert(!avm_service_event(client, vold, 1, 2, 1));
    puts("Guest servicemanager policy event filtering passed");
    return 0;
}
