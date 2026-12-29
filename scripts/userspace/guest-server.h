/* SPDX-License-Identifier: AGPL-3.0-only */
#ifndef OPENAVM_GUEST_SERVER_H
#define OPENAVM_GUEST_SERVER_H
#include <stdint.h>
#include <string.h>

static const char server_startup[] = "u:r:system_server_startup:s0";
static const char server_domain[] = "u:r:system_server:s0";

/* Fixed paths only. A matching name still requires a verified inode and label. */
#define FLINGER_PASTEL "/vendor/lib64/hw/vulkan.pastel.so"
#define FLINGER_VENDOR "/vendor/lib64/"
static const char *const flinger_drivers[] = {
    "/system/lib64/libEGL_angle.so",
    "/system/lib64/libGLESv1_CM_angle.so",
    "/system/lib64/libGLESv2_angle.so",
    FLINGER_PASTEL,
    FLINGER_VENDOR "libhardware.so",
    FLINGER_VENDOR "libc++.so",
    FLINGER_VENDOR "libcutils.so",
    FLINGER_VENDOR "libbase.so",
};
#define FLINGER_DRIVER_COUNT (sizeof flinger_drivers / sizeof *flinger_drivers)
static inline int flinger_driver_index(const char *path) {
    if (!path) return -1;
    for (unsigned i = 0; i < FLINGER_DRIVER_COUNT; ++i)
        if (!strcmp(path, flinger_drivers[i])) return (int)i;
    return -1;
}

#define PROP_DIRECTORY "/dev/__properties__/"
static inline int server_property_path(const char *path) {
    static const char prefix[] = PROP_DIRECTORY "u:object_r:";
    return path && !strncmp(path, prefix, sizeof prefix - 1);
}

static inline const char *server_property_label(const char *path) {
    if (!server_property_path(path)) return NULL;
    const char *label = path + sizeof PROP_DIRECTORY - 1;
    const char *type = label + sizeof "u:object_r:" - 1;
    size_t n = strspn(type, "abcdefghijklmnopqrstuvwxyz0123456789_");
    return n > 5 && n <= 96 && !strcmp(type + n - 5, "_prop:s0") ? label : NULL;
}

/* Bionic fork() in DP11.261030.003 uses CHILD_SETTID | CHILD_CLEARTID | SIGCHLD.
 * Match the full request. This alone is never an identity check. */
static inline int server_clone_shape(uint64_t flags, uint64_t stack, uint64_t ptid,
                                     uint64_t tls, uint64_t ctid) {
    return flags == UINT64_C(0x1200011) && !stack && !ptid && !tls &&
           ctid && !(ctid & 3);
}

/* The pinned Bionic clone saves the old TID, puts -1 in the current
 * pthread's TID slot and asks the kernel to populate it in the child. */
static inline int server_child_tid(uint64_t self, uint64_t address, uint32_t value) {
    return self && !(self & 7) && self <= UINT64_MAX - 16 &&
           address == self + 16 && value == UINT32_MAX;
}

/* libselinux writes exactly one NUL-terminated attr/current per open. */
static inline const char *server_next_context(const char *source, const void *bytes, size_t size) {
    if (!source || !bytes) return NULL;
    const char *target = !strcmp(source, "u:r:zygote:s0") ? server_startup :
                         !strcmp(source, server_startup) ? server_domain : NULL;
    return target && size == strlen(target) + 1 && !memcmp(bytes, target, size) ? target : NULL;
}
#endif
