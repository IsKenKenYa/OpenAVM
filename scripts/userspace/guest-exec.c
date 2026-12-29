/* SPDX-License-Identifier: AGPL-3.0-only */
/* Limited transitions for the pinned GSI and its optional debug HALs.
 * Only the Guest policy and its private inode labels
 * participate. Host credentials, attributes and contexts never change. */
#include "guest-exec.h"
#include "guest-caps.h"
#include "guest-policy.h"
#include "guest-security.h"
#include "guest-peer.h"
#include "guest-server.h"
#ifdef OPENAVM_GUEST_LOOP
#include "openavm_binder.h"
#endif
#include <limits.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

static const char vendor[] = "u:r:vendor_init:s0";
static const char ueventd[] = "u:r:ueventd:s0";
static const char init_domain[] = "u:r:init:s0";
static const char init_label[] = "u:object_r:init_exec:s0";
static pid_t init_pid, diagnostic_pid, domain_pid;
static int authorized_transitions;
static struct stat init_image;
static int has_image;
static _Atomic(const char *) active;
static pid_t server_parent, server_pid;
static struct BindTab *zygote_origin;
static _Atomic(struct BindTab *) zygote_mount, child_mount;
static _Thread_local int attr_current;
/* Explicit setexeccon survives a failed exec. Implicit type transitions are
 * recomputed for the executable on every attempt and committed only once. */
static _Thread_local const char *pending;
static _Thread_local const char *candidate;
static _Thread_local int attr_fd = -1;
static _Thread_local struct stat attr_identity;

struct service {
    const char *path, *label, *domain;
    u32 uid;
    struct stat image;
};
static struct service manager = {
    .path = "/system/bin/servicemanager", .label = "u:object_r:servicemanager_exec:s0",
    .domain = "u:r:servicemanager:s0", .uid = 1000, /* AID_SYSTEM */
};
static struct service casefold = {
    .path = "/system/bin/casefolding_remover", .label = "u:object_r:casefolding_remover_exec:s0",
    .domain = "u:r:casefolding_remover:s0", .uid = 1023, /* AID_MEDIA_RW */
};
static struct service linker_config = {
    .path = "/apex/com.android.runtime/bin/linkerconfig",
    .label = "u:object_r:linkerconfig_exec:s0", .domain = "u:r:linkerconfig:s0", .uid = 0,
};
static struct service payload_linker;
static int has_payload;
static struct service apexd = {
    .path = "/system/bin/apexd", .label = "u:object_r:apexd_exec:s0",
    .domain = "u:r:apexd:s0", .uid = 0,
};
static struct service keystore = {
    .path = "/system/bin/keystore2", .label = "u:object_r:keystore_exec:s0",
    .domain = "u:r:keystore:s0", .uid = 1017, /* AID_KEYSTORE */
};
static struct service keymint = {
    .path = "/system/bin/openavm-keymint", .label = "u:object_r:hal_keymint_system_exec:s0",
    .domain = "u:r:hal_keymint_system:s0", .uid = 9999, /* AID_NOBODY */
};
static int has_keymint;
static struct service system_suspend = {
    .path = "/system/bin/hw/android.system.suspend-service",
    .label = "u:object_r:system_suspend_exec:s0",
    .domain = "u:r:system_suspend:s0", .uid = 1000,
};
static int has_suspend;
static struct service surfaceflinger = {
    .path = "/system/bin/surfaceflinger", .label = "u:object_r:surfaceflinger_exec:s0",
    .domain = "u:r:surfaceflinger:s0", .uid = 1000,
};
static int has_surfaceflinger;
static struct stat flinger_images[FLINGER_DRIVER_COUNT];
#define ALLOCATOR_PATH "/vendor/bin/hw/android.hardware.graphics.allocator-service.minigbm"
static struct service allocator = {
    .path = ALLOCATOR_PATH, .label = "u:object_r:hal_graphics_allocator_default_exec:s0",
    .domain = "u:r:hal_graphics_allocator_default:s0", .uid = 1000,
};
static int has_allocator;
#define COMPOSER_PATH "/vendor/bin/hw/android.hardware.composer.hwc3-service.drm"
static struct service composer = {
    .path = COMPOSER_PATH, .label = "u:object_r:hal_graphics_composer_default_exec:s0",
    .domain = "u:r:hal_graphics_composer_default:s0", .uid = 1000,
};
static int has_composer;
/* Cuttlefish 17174557. The APK verifies the bytes before publishing the
 * private vendor tree. Besides these DSOs the vendor namespace reuses
 * libbase, libc++ and libcutils from the byte-identical SwiftShader set. */
static const struct graphics_dso {
    const char *path;
    off_t size;
} allocator_libraries[] = {
    { FLINGER_VENDOR "libminigbm_gralloc.so", 135064 },
    { FLINGER_VENDOR "libdrm.so", 133744 },
    { FLINGER_VENDOR "libminigbm_gralloc4_utils.so", 68632 },
    { FLINGER_VENDOR "android.hardware.graphics.allocator-V3-ndk.so", 85504 },
    { FLINGER_VENDOR "android.hardware.common-V2-ndk.so", 51624 },
    { FLINGER_VENDOR "android.hardware.graphics.common-V7-ndk.so", 51992 },
    { FLINGER_VENDOR "android.hardware.graphics.common@1.0.so", 35296 },
    { FLINGER_VENDOR "android.hardware.graphics.common@1.1.so", 35312 },
    { FLINGER_VENDOR "android.hardware.graphics.common@1.2.so", 35344 },
    { FLINGER_VENDOR "android.hardware.graphics.mapper@4.0.so", 169432 },
    { FLINGER_VENDOR "libdmabufheap.so", 102088 },
    { FLINGER_VENDOR "libgralloctypes.so", 101592 },
    { FLINGER_VENDOR "libhidlbase.so", 728944 },
    { FLINGER_VENDOR "libutils.so", 168872 },
};
#define ALLOCATOR_LIBRARY_COUNT (sizeof allocator_libraries / sizeof *allocator_libraries)
static struct stat allocator_images[ALLOCATOR_LIBRARY_COUNT];
#define MAPPER_HAL FLINGER_VENDOR "hw/mapper.minigbm.so"
#define MAPPER_AIDL FLINGER_VENDOR "android.hardware.graphics.allocator-V2-ndk.so"
#define MAPPER_CONTEXT_LABEL "u:object_r:vendor_service_contexts_file:s0"
static struct stat mapper_image, mapper_aidl_image;
static struct stat mapper_context_image;
static int has_mapper;
int avm_has_mapper(void) { return has_mapper; }

/* Pin the complete Cuttlefish 17174557 drm_hwcomposer DT_NEEDED closure
 * separately. It shares 14 DSOs with the other graphics services and the
 * GSI's mapper V2 interface. No implicit access to unrelated vendor DSOs. */
static const struct graphics_dso composer_libraries[] = {
    { FLINGER_VENDOR "libc++.so", 1154016 },
    { FLINGER_VENDOR "libutils.so", 168872 },
    { FLINGER_VENDOR "libcutils.so", 118352 },
    { FLINGER_VENDOR "libbase.so", 251296 },
    { FLINGER_VENDOR "android.hardware.graphics.composer3-V5-ndk.so", 252440 },
    { FLINGER_VENDOR "android.hardware.drm.common-V1-ndk.so", 51312 },
    { FLINGER_VENDOR "android.hardware.common-V2-ndk.so", 51624 },
    { FLINGER_VENDOR "android.hardware.graphics.common-V7-ndk.so", 51992 },
    { FLINGER_VENDOR "libui.so", 460632 },
    { MAPPER_AIDL, 69152 },
    { FLINGER_VENDOR "libaconfig_storage_read_api_cc.so", 190760 },
    { FLINGER_VENDOR "libhidlbase.so", 728944 },
    { FLINGER_VENDOR "libgralloctypes.so", 101592 },
    { FLINGER_VENDOR "android.hardware.graphics.mapper@4.0.so", 169432 },
    { FLINGER_VENDOR "android.hardware.graphics.common@1.2.so", 35344 },
    { FLINGER_VENDOR "android.hardware.graphics.common@1.1.so", 35312 },
    { FLINGER_VENDOR "android.hardware.graphics.common@1.0.so", 35296 },
    { FLINGER_VENDOR "android.hardware.graphics.mapper@3.0.so", 135952 },
    { FLINGER_VENDOR "android.hardware.graphics.mapper@2.1.so", 119424 },
    { FLINGER_VENDOR "android.hardware.graphics.mapper@2.0.so", 119312 },
    { FLINGER_VENDOR "android.hardware.graphics.allocator@4.0.so", 118968 },
    { FLINGER_VENDOR "android.hardware.graphics.allocator@3.0.so", 119096 },
    { FLINGER_VENDOR "android.hardware.graphics.allocator@2.0.so", 119096 },
    { FLINGER_VENDOR "liblz4.so", 183640 },
    { FLINGER_VENDOR "libhardware.so", 51416 },
    { FLINGER_VENDOR "libdrm.so", 133744 },
    { FLINGER_VENDOR "drm_hwcomposer_atom_reporter.so", 35928 },
};
#define COMPOSER_LIBRARY_COUNT (sizeof composer_libraries / sizeof *composer_libraries)
static struct stat composer_images[COMPOSER_LIBRARY_COUNT];

static const char *driver_label(const char *path) {
    return !strncmp(path, FLINGER_VENDOR, sizeof FLINGER_VENDOR - 1)
        ? "u:object_r:same_process_hal_file:s0" : "u:object_r:system_lib_file:s0";
}
static unsigned post_apex_count;
static struct service odsign = {
    .path = "/system/bin/odsign", .label = "u:object_r:odsign_exec:s0",
    .domain = "u:r:odsign:s0", .uid = 0,
};
static struct service odrefresh = {
    .path = "/apex/com.android.art/bin/odrefresh", .label = "u:object_r:odrefresh_exec:s0",
    .domain = "u:r:odrefresh:s0", .uid = 0,
};
static struct service zygote = {
    .path = "/system/bin/app_process64", .label = "u:object_r:zygote_exec:s0",
    .domain = "u:r:zygote:s0", .uid = 0,
};
static int has_odsign, has_snapshotde, has_zygote;
/* MAP_SHARED, initialized before the first Guest instruction. */
enum { FORK_INIT, FORK_COLDPLUG, FORK_REFRESH, EXEC_ODSIGN, EXEC_SNAPSHOTDE, EXEC_SUSPEND,
       SNAPSHOTDE_COMMITTED, FORK_ZYGOTE, EXEC_ZYGOTE, FORK_SERVER,
       FORK_ALLOCATOR, EXEC_ALLOCATOR, FORK_COMPOSER, EXEC_COMPOSER,
       FORK_SURFACEFLINGER, EXEC_SURFACEFLINGER, COUNT_SLOTS };
static unsigned *budget;
static _Thread_local int forked_by_init, forked_for_zygote;
static _Thread_local const struct service *graphics_child;
static int post_apex_namespace(void);
#ifdef OPENAVM_GUEST_LOOP
/* Only the three oneshot programs in the pinned sdkext and ART rc files.
 * All use argv[0] only. Their primary GID equals their UID. */
static struct service post_apex[] = {
    { .path = "/apex/com.android.sdkext/bin/derive_sdk",
      .label = "u:object_r:derive_sdk_exec:s0", .domain = "u:r:derive_sdk:s0", .uid = 9999 },
    { .path = "/apex/com.android.sdkext/bin/derive_classpath",
      .label = "u:object_r:derive_classpath_exec:s0", .domain = "u:r:derive_classpath:s0", .uid = 1000 },
    { .path = "/apex/com.android.art/bin/art_boot",
      .label = "u:object_r:art_boot_exec:s0", .domain = "u:r:art_boot:s0", .uid = 0 },
};
#endif
enum apex_mode { APEX_DAEMON, APEX_BOOTSTRAP, APEX_SNAPSHOTDE };
static _Thread_local enum apex_mode candidate_mode;
static enum apex_mode active_mode;

static int credentials_match(u32 expected, u32 group) {
    if (!g_machine.fake_id) return 0;
    Cred cr;
    cred_get(&g_machine, &cr);
    return cr.ruid == expected && cr.euid == expected && cr.suid == expected &&
           cr.rgid == group && cr.egid == group && cr.sgid == group;
}

static int identity_matches(u32 expected) {
    return credentials_match(expected, expected);
}

/* Take identities before executing any Guest instruction. The checked
 * stat of execve's pinned image must match this snapshot. 1 means no
 * private inode label. Only an old, wholly unlabelled APEX set permits it. */
static int check_inode_label(int root, const char *label, const struct stat *image) {
    /* Same inode-indexed format as stage.rs and openavm_labels.h. */
    char leaf[80], data[128];
    int n = snprintf(leaf, sizeof leaf, ".label-%llx-%llx",
                     (unsigned long long)image->st_dev, (unsigned long long)image->st_ino);
    if (n < 0 || (size_t)n >= sizeof leaf) return -1;
    int fd = openat(root, leaf, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return errno == ENOENT ? 1 : -1;
    struct stat st;
    size_t size = strlen(label) + 1;
    int ok = !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_uid == getuid() &&
             st.st_nlink == 1 && st.st_size == (off_t)size && size <= sizeof data &&
             read(fd, data, sizeof data) == (ssize_t)size && !memcmp(data, label, size);
    close(fd);
    return ok ? 0 : -1;
}

int avm_check_gpu_label(int root, const struct stat *st) {
    return check_inode_label(root, "u:object_r:gpu_device:s0", st);
}

static int snapshot(int root, int bin, const char *name, const char *label, struct stat *image) {
    if (fstatat(bin, name, image, AT_SYMLINK_NOFOLLOW) || !S_ISREG(image->st_mode) ||
        image->st_nlink != 1 || image->st_uid != getuid() || image->st_size <= 0 ||
        !(image->st_mode & S_IXUSR) || (image->st_mode & (S_ISUID | S_ISGID | 0222)))
        return -1;
    return check_inode_label(root, label, image);
}

#ifdef OPENAVM_GUEST_LOOP
static int snapshot_post_apex(int root, int parent) {
    const int flags = O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC;
    const unsigned count = sizeof post_apex / sizeof *post_apex;
    unsigned found = 0;
    for (unsigned i = 0; i < count; ++i) {
        struct service *tool = &post_apex[i];
        const char *module = i < 2 ? "com.android.sdkext" : "com.android.art";
        int dir = openat(parent, module, flags);
        if (dir < 0) {
            if (errno == ENOENT) continue;
            return -1;
        }
        int bin = openat(dir, "bin", flags);
        close(dir);
        if (bin < 0) return -1;
        const char *name = strrchr(tool->path, '/') + 1;
        int result = snapshot(root, bin, name, tool->label, &tool->image);
        close(bin);
        if (result < 0) return -1;
        if (result == 1) continue;
        if ((tool->image.st_mode & 07777) != (tool->uid ? 0555 : 0500)) return -1;
        ++found;
    }
    if (found && found != count) return -1;
    post_apex_count = found;
    return 0;
}

/* Old roots lack odsign. A new root must provide both original programs
 * and all post-activation labels before either transition can be enabled. */
static int snapshot_odsign(int root, int bin, int parent) {
    struct stat entry;
    if (fstatat(bin, "odsign", &entry, AT_SYMLINK_NOFOLLOW))
        return errno == ENOENT ? 0 : -1;
    if (!post_apex_count || snapshot(root, bin, "odsign", odsign.label, &odsign.image) ||
        (odsign.image.st_mode & 07777) != 0500) return -1;
    const int flags = O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC;
    int art = openat(parent, "com.android.art", flags);
    if (art < 0) return -1;
    int tools = openat(art, "bin", flags);
    close(art);
    if (tools < 0) return -1;
    int result = snapshot(root, tools, "odrefresh", odrefresh.label, &odrefresh.image);
    close(tools);
    if (result || (odrefresh.image.st_mode & 07777) != 0500) return -1;
    has_odsign = 1;
    return 0;
}

static int snapshot_zygote(int root, int bin) {
    struct stat st;
    if (fstatat(bin, "app_process64", &st, AT_SYMLINK_NOFOLLOW))
        return errno == ENOENT ? 0 : -1;
    /* A read-only inspection copy in older roots grants no extra fork. */
    if (S_ISREG(st.st_mode) && (st.st_mode & 07777) == 0400) return 0;
    if (!has_snapshotde || !has_keymint ||
        snapshot(root, bin, "app_process64", zygote.label, &zygote.image) ||
        (zygote.image.st_mode & 07777) != 0500 || zygote.image.st_size != 51856)
        return -1;
    has_zygote = 1;
    return 0;
}

/* Accept only the complete private service declaration (or the trailing
 * snapshotde stanza in openavm-apexd.rc). No Guest-selected path. */
static int service_rc(int root, const char *name, const char *expected, int suffix) {
    const char *const names[] = { "system", "etc", "init", name };
    int dir = root;
    for (size_t i = 0; i < sizeof names / sizeof names[0]; ++i) {
        int flags = O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK;
        if (i < 3) flags |= O_DIRECTORY;
        int next = openat(dir, names[i], flags);
        if (dir != root) close(dir);
        if (next < 0) return 0;
        dir = next;
    }
    char data[512];
    size_t size = strlen(expected);
    struct stat st;
    int valid = !fstat(dir, &st) && S_ISREG(st.st_mode) && st.st_nlink == 1 &&
                st.st_uid == getuid() && (st.st_mode & 07777) == 0400 &&
                size <= sizeof data && st.st_size < 4096 &&
                (suffix ? st.st_size > (off_t)size : st.st_size == (off_t)size) &&
                pread(dir, data, size, st.st_size - (off_t)size) == (ssize_t)size &&
                !memcmp(data, expected, size);
    close(dir);
    return valid;
}

static int snapshotde_present(int root) {
    return service_rc(root, "openavm-apexd.rc",
        "\nservice apexd-snapshotde /system/bin/apexd --snapshotde\n"
        "    user root\n    group system\n    oneshot\n    disabled\n"
        "    capabilities CHOWN DAC_OVERRIDE DAC_READ_SEARCH FOWNER\n", 1);
}

static int snapshot_suspend(int root, int bin) {
    int hw = openat(bin, "hw", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (hw < 0) return errno == ENOENT ? 0 : -1;
    const char *name = strrchr(system_suspend.path, '/') + 1;
    struct stat entry;
    if (fstatat(hw, name, &entry, AT_SYMLINK_NOFOLLOW)) {
        int result = errno == ENOENT ? 0 : -1;
        close(hw);
        return result;
    }
    int result = snapshot(root, hw, name, system_suspend.label, &system_suspend.image);
    close(hw);
    /* Guest UID 1000 needs X_OK on the root-owned image, like derive_classpath. */
    if (result || !has_zygote || system_suspend.image.st_size != 187176 ||
        (system_suspend.image.st_mode & 07777) != 0555 ||
        !service_rc(root, "android.system.suspend-service.rc",
            "service system_suspend /system/bin/hw/android.system.suspend-service\n"
            "    class early_hal\n    user system\n    group system wakelock\n"
            "    capabilities BLOCK_SUSPEND\n", 0)) return -1;
    has_suspend = 1;
    return 0;
}

/* The optional HAL and its private dependencies live outside /system. Never
 * follow a vendor symlink or accept a subsequently created image. A missing
 * leaf returns 1, so only an entirely absent mapper pair can be skipped. */
static int snapshot_graphics_library(int root, int system_lib, const char *path, struct stat *image) {
    int dir = system_lib;
    if (!strncmp(path, FLINGER_VENDOR, sizeof FLINGER_VENDOR - 1)) {
        static const char *const dirs[] = { "vendor", "lib64", "hw" };
        dir = root;
        unsigned depth = !strcmp(path, FLINGER_PASTEL) || !strcmp(path, MAPPER_HAL) ? 3 : 2;
        for (unsigned i = 0; i < depth; ++i) {
            int next = openat(dir, dirs[i], O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            int error = errno;
            if (dir != root) close(dir);
            if (next < 0) return i == 1 && error == ENOENT ? 0 : -1;
            dir = next;
        }
    }
    struct stat st;
    int rc = fstatat(dir, strrchr(path, '/') + 1, &st, AT_SYMLINK_NOFOLLOW);
    int error = errno;
    if (dir != system_lib) close(dir);
    if (rc) return error == ENOENT ? 1 : -1;
    if (!S_ISREG(st.st_mode) || st.st_nlink != 1 || st.st_uid != getuid() || st.st_size <= 0 ||
        (st.st_mode & 07777) != 0400 || check_inode_label(root, driver_label(path), &st)) return -1;
    *image = st;
    return 0;
}

static int snapshot_surfaceflinger(int root, int bin, int system_dir) {
    const char *name = strrchr(surfaceflinger.path, '/') + 1;
    struct stat entry;
    if (fstatat(bin, name, &entry, AT_SYMLINK_NOFOLLOW))
        return errno == ENOENT ? 0 : -1;
    if (!has_suspend || snapshot(root, bin, name, surfaceflinger.label, &surfaceflinger.image) ||
        surfaceflinger.image.st_size != 5777800 ||
        (surfaceflinger.image.st_mode & 07777) != 0555 ||
        !service_rc(root, "surfaceflinger.rc",
            "service surfaceflinger /system/bin/surfaceflinger\n"
            "    class core animation\n    user system\n    group graphics drmrpc readproc\n"
            "    capabilities SYS_NICE\n    onrestart restart --only-if-running zygote\n"
            "    task_profiles HighPerformance\n", 0)) return -1;
    int lib = openat(system_dir, "lib64", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (lib < 0) return -1;
    for (unsigned i = 0; i < FLINGER_DRIVER_COUNT; ++i) {
        if (snapshot_graphics_library(root, lib, flinger_drivers[i], &flinger_images[i])) {
            close(lib);
            return -1;
        }
    }
    close(lib);
    has_surfaceflinger = 1;
    return 0;
}

/* Each optional core class entry needs its own exact rc and ELF. Missing
 * both earns no fork. An executable without the checked declaration fails. */
static int snapshot_graphics_service(int root, struct service *service, int declared,
                                     off_t size, const struct graphics_dso *libraries,
                                     struct stat *images, unsigned count, int *enabled) {
    static const char *const dirs[] = { "vendor", "bin", "hw" };
    int dir = root;
    for (unsigned i = 0; i < sizeof dirs / sizeof *dirs; ++i) {
        int next = openat(dir, dirs[i], O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        int error = errno;
        if (dir != root) close(dir);
        if (next < 0) return !declared && error == ENOENT ? 0 : -1;
        dir = next;
    }
    const char *name = strrchr(service->path, '/') + 1;
    if (!declared) {
        struct stat st;
        int missing = fstatat(dir, name, &st, AT_SYMLINK_NOFOLLOW) && errno == ENOENT;
        close(dir);
        return missing ? 0 : -1;
    }
    int result = snapshot(root, dir, name, service->label, &service->image);
    close(dir);
    if (!has_surfaceflinger || result || service->image.st_size != size ||
        (service->image.st_mode & 07777) != 0555) return -1;
    for (unsigned i = 0; i < count; ++i) {
        if (snapshot_graphics_library(root, -1, libraries[i].path, &images[i]) ||
            images[i].st_size != libraries[i].size) return -1;
    }
    *enabled = 1;
    return 0;
}

static int snapshot_allocator(int root) {
    int declared = service_rc(root, "openavm-allocator.rc",
        "service vendor.graphics.allocator " ALLOCATOR_PATH "\n"
        "    class core animation\n    user system\n    group graphics drmrpc\n"
        "    capabilities SYS_NICE\n    onrestart restart surfaceflinger\n"
        "    task_profiles ServiceCapacityLow\n", 0);
    return snapshot_graphics_service(root, &allocator, declared, 69072, allocator_libraries,
                                     allocator_images, ALLOCATOR_LIBRARY_COUNT, &has_allocator);
}

static int snapshot_composer(int root) {
    int declared = service_rc(root, "openavm-composer.rc",
        "on early-init\n    setprop service.sf.prime_shader_cache false\n\n"
        "service vendor.hwcomposer-3 " COMPOSER_PATH "\n"
        "    class core animation\n"
        "    interface aidl android.hardware.graphics.composer3.IComposer/default\n"
        "    user system\n    group graphics drmrpc\n"
        "    capabilities SYS_NICE\n    onrestart restart surfaceflinger\n"
        "    task_profiles ServiceCapacityLow\n", 0);
    if (declared && (!has_allocator || !has_mapper)) return -1;
    return snapshot_graphics_service(root, &composer, declared, 512392, composer_libraries,
                                     composer_images, COMPOSER_LIBRARY_COUNT, &has_composer);
}

/* libselinux merges this exact Vendor entry with the unmodified platform
 * map. Pin its contents and identity before any Guest code runs. */
static int snapshot_mapper_context(int root) {
    static const char entry[] = "mapper/minigbm u:object_r:hal_graphics_mapper_service:s0\n";
    static const char *const dirs[] = {"vendor", "etc", "selinux"};
    int dir = root;
    for (unsigned i = 0; i < sizeof dirs / sizeof dirs[0]; ++i) {
        int next = openat(dir, dirs[i], O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (dir != root) close(dir);
        if (next < 0) return -1;
        dir = next;
    }
    int fd = openat(dir, "vendor_service_contexts", O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    close(dir);
    if (fd < 0) return -1;
    struct stat st;
    char data[sizeof entry];
    int ok = !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_uid == getuid() &&
             st.st_nlink == 1 && (st.st_mode & 07777) == 0400 && st.st_size == sizeof entry - 1 &&
             !check_inode_label(root, MAPPER_CONTEXT_LABEL, &st) &&
             read(fd, data, sizeof data) == sizeof entry - 1 && !memcmp(data, entry, sizeof entry - 1);
    close(fd);
    if (!ok) return -1;
    mapper_context_image = st;
    return 0;
}

/* The mapper runs in the SurfaceFlinger process. Do not confer its device
 * access on an allocator-only build, or accept an incomplete installation. */
static int snapshot_mapper(int root) {
    if (!has_allocator) return 0;
    int hal = snapshot_graphics_library(root, -1, MAPPER_HAL, &mapper_image);
    int aidl = snapshot_graphics_library(root, -1, MAPPER_AIDL, &mapper_aidl_image);
    if (hal == 1 && aidl == 1) return 0;
    if (hal || aidl || mapper_image.st_size != 170344 || mapper_aidl_image.st_size != 69152 ||
        snapshot_mapper_context(root))
        return -1;
    has_mapper = 1;
    return 0;
}
#endif

static int prepare_images(const char *rootfs, int standalone) {
    if (avm_policy_valid(init_domain)) return -1;
    int flags = O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC;
    int root = open(rootfs, flags);
    if (root < 0) return -1;
    int system = openat(root, "system", flags);
    int bin = system < 0 ? -1 : openat(system, "bin", flags);
    int ok = bin >= 0 && !snapshot(root, bin, "servicemanager", manager.label, &manager.image) &&
             (standalone || (!snapshot(root, bin, "init", init_label, &init_image) &&
                            !snapshot(root, bin, "casefolding_remover", casefold.label, &casefold.image)));
    if (ok && !standalone) {
        int apex = openat(root, "apex", flags);
        int runtime = apex < 0 ? -1 : openat(apex, "com.android.runtime", flags);
        if (apex >= 0) close(apex);
        int bin_fd = runtime < 0 ? -1 : openat(runtime, "bin", flags);
        if (runtime >= 0) close(runtime);
        ok = bin_fd >= 0 && !snapshot(root, bin_fd, "linkerconfig", linker_config.label, &linker_config.image);
        if (bin_fd >= 0) close(bin_fd);
        int parent = openat(root, "openavm-runtime-payload", flags);
        if (parent >= 0) {
#ifdef OPENAVM_GUEST_LOOP
            if (ok && (snapshot_post_apex(root, parent) || snapshot_odsign(root, bin, parent))) ok = 0;
            if (ok && has_odsign) has_snapshotde = snapshotde_present(root);
#endif
            int content = openat(parent, "content", flags);
            close(parent);
            int tools = content < 0 ? -1 : openat(content, "bin", flags);
            if (content >= 0) close(content);
            payload_linker = linker_config;
            has_payload = tools >= 0 && !snapshot(root, tools, "linkerconfig",
                                                   payload_linker.label, &payload_linker.image);
            if (tools >= 0) close(tools);
            ok = ok && has_payload && !snapshot(root, bin, "apexd", apexd.label, &apexd.image) &&
                 !snapshot(root, bin, "keystore2", keystore.label, &keystore.image);
#ifdef OPENAVM_GUEST_LOOP
            /* Optional only when absent. Never treat a missing label, symlink
             * or invalid image as a build without the debug service. */
            struct stat entry;
            if (ok && !fstatat(bin, "openavm-keymint", &entry, AT_SYMLINK_NOFOLLOW)) {
                has_keymint = !snapshot(root, bin, "openavm-keymint", keymint.label, &keymint.image);
                ok = has_keymint;
            } else if (ok && errno != ENOENT) ok = 0;
            if (ok && (snapshot_zygote(root, bin) || snapshot_suspend(root, bin) ||
                       snapshot_surfaceflinger(root, bin, system) || snapshot_allocator(root) ||
                       snapshot_mapper(root) || snapshot_composer(root))) ok = 0;
#endif
        } else if (errno != ENOENT) ok = 0;
    }
    if (bin >= 0) close(bin);
    if (system >= 0) close(system);
    close(root);
    return ok ? 0 : -1;
}

static int same_image(const struct stat *st, const struct stat *expected) {
    return S_ISREG(st->st_mode) && st->st_nlink == 1 && st->st_mode == expected->st_mode &&
           st->st_dev == expected->st_dev && st->st_ino == expected->st_ino &&
           st->st_uid == expected->st_uid && st->st_size == expected->st_size &&
           st->st_mtim.tv_sec == expected->st_mtim.tv_sec &&
           st->st_mtim.tv_nsec == expected->st_mtim.tv_nsec;
}

/* Both explicit subcontexts and implicit services use AT_SECURE. An
 * invalid noatsecure query must not be mistaken for a policy denial. */
static int transition_allowed(const char *source, const char *domain, const char *label) {
    return avm_policy_permits(source, label, "file", "execute") == 0 &&
           avm_policy_permits(domain, label, "file", "entrypoint") == 0 &&
           avm_policy_permits(source, domain, "process", "transition") == 0 &&
           avm_policy_permits(source, domain, "process", "noatsecure") == -EACCES;
}

static u32 service_gid(const struct service *service) {
    if (service == &surfaceflinger || service == &allocator || service == &composer) return 1003; /* AID_GRAPHICS */
    return service == &apexd || service == &odsign || service == &odrefresh ? 1000 : service->uid;
}

/* The pinned init.zygote64.rc defines a separate disabled 4K service
 * using the same executable. Do not let it, or another command, match. */
static int zygote_invocation(char **argv) {
    static const char *const args[] = {
        "-Xzygote", "/system/bin", "--zygote", "--start-system-server", "--socket-name=zygote"
    };
    for (unsigned i = 0; i < sizeof args / sizeof args[0]; ++i)
        if (!argv[i + 1] || strcmp(argv[i + 1], args[i])) return 0;
    if (argv[1 + sizeof args / sizeof args[0]]) return 0;
    Cred cr;
    cred_get(&g_machine, &cr);
    /* readproc and reserved_disk in this GSI's bionic group table. */
    return !cr.fsuid && !cr.fsgid && cr.ngroups == 2 &&
           ((cr.groups[0] == 3009 && cr.groups[1] == 1065) ||
            (cr.groups[0] == 1065 && cr.groups[1] == 3009));
}

static int check_service(const struct service *service, const char *path,
                         char **argv, const struct stat *st) {
    char domain[128];
    if (pending || strcmp(path, service->path) || !argv[0] || strcmp(argv[0], path))
        return -EACCES;
    int args_ok = !argv[1];
    if (service == &linker_config || service == &payload_linker)
        args_ok = argv[1] && !strcmp(argv[1], "--target") && argv[2] &&
                  !strcmp(argv[2], "/linkerconfig") && !argv[3];
    else if (service == &apexd && argv[1])
        args_ok = !argv[2] && (!strcmp(argv[1], "--bootstrap") ||
                  (!strcmp(argv[1], "--snapshotde") && has_snapshotde &&
                   forked_by_init && post_apex_namespace()));
    else if (service == &keystore)
        args_ok = argv[1] && !strcmp(argv[1], "/data/misc/keystore") && !argv[2];
    else if (service == &keymint)
        args_ok = argv[1] && !strcmp(argv[1], "--serve") && !argv[2];
    else if (service == &system_suspend)
        args_ok = !argv[1] && avm_suspend_caps_ready();
    else if (service == &surfaceflinger)
        args_ok = !argv[1] && avm_surfaceflinger_caps_ready();
    else if (service == &allocator)
        args_ok = !argv[1] && avm_allocator_caps_ready();
    else if (service == &composer)
        args_ok = !argv[1] && avm_composer_caps_ready();
    else if (service == &odrefresh)
        args_ok = argv[1] && !strcmp(argv[1], "--check") && !argv[2];
    else if (service == &zygote)
        args_ok = zygote_invocation(argv);
    const char *source = service == &odrefresh ? odsign.domain : init_domain;
    if (!args_ok || !same_image(st, &service->image) ||
        !credentials_match(service->uid, service_gid(service)) ||
        avm_policy_create(source, service->label, "process", domain, sizeof domain) ||
        strcmp(domain, service->domain) || !transition_allowed(source, domain, service->label))
        return -EACCES;
    candidate_mode = APEX_DAEMON;
    if (service == &apexd && argv[1])
        candidate_mode = !strcmp(argv[1], "--bootstrap") ? APEX_BOOTSTRAP : APEX_SNAPSHOTDE;
    if (service == &odsign || candidate_mode == APEX_SNAPSHOTDE ||
        service == &zygote || service == &system_suspend || service == &surfaceflinger ||
        service == &allocator || service == &composer) {
        unsigned slot = service == &odsign ? EXEC_ODSIGN :
                        service == &system_suspend ? EXEC_SUSPEND :
                        service == &surfaceflinger ? EXEC_SURFACEFLINGER :
                        service == &allocator ? EXEC_ALLOCATOR :
                        service == &composer ? EXEC_COMPOSER :
                        service == &zygote ? EXEC_ZYGOTE : EXEC_SNAPSHOTDE;
        if (!budget || !forked_by_init || __atomic_exchange_n(budget + slot, 1u, __ATOMIC_RELAXED))
            return -EACCES;
    }
    candidate = service->domain;
    return 0;
}

/* The fixed init writes the private Guest sysctl. Interpret its value
 * only at exec, never relocate an already active address space. */
unsigned avm_mmap_bits(const char *rootfs) {
    if (!rootfs[0]) return 33;
    char value[4];
    const char *components[] = {"proc", "sys", "vm", "mmap_rnd_bits"};
    int flags = O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK;
    int fd = open(rootfs, flags | O_DIRECTORY);
    if (fd < 0) _exit(125);
    for (unsigned i = 0; i < sizeof components / sizeof *components; i++) {
        int next = openat(fd, components[i], flags | (i < 3 ? O_DIRECTORY : 0));
        int error = errno;
        close(fd);
        if (next < 0 && error == ENOENT) return 33;
        if (next < 0) _exit(125);
        fd = next;
    }
    struct stat st;
    if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_nlink != 1 ||
        st.st_uid != getuid() || read(fd, value, sizeof value) != 3 || value[2] != '\n' ||
        value[0] < '0' || value[0] > '9' || value[1] < '0' || value[1] > '9') _exit(125);
    close(fd);
    unsigned bits = (unsigned)((value[0] - '0') * 10 + value[1] - '0');
    if (bits < 24 || bits > 33) _exit(125);
    return bits;
}

int avm_init_identity(const char *rootfs, int authorized) {
    if (init_pid || diagnostic_pid ||
        (authorized && (prepare_images(rootfs, 0) || !avm_uevent_prepare(rootfs))))
        return -1;
    init_pid = getpid();
    authorized_transitions = authorized;
    /* Initial thread snapshot for the single-threaded startup check only.
     * Never bind host task directories or their writable attributes. */
    char directory[PATH_MAX];
    int n = snprintf(directory, sizeof directory, "%s/proc/self/task/%d", rootfs, init_pid);
    return n < 0 || (size_t)n >= sizeof directory || mkdir(directory, 0700);
}
int avm_manager_identity(const char *rootfs) {
    if (init_pid || diagnostic_pid || prepare_images(rootfs, 1)) return -1;
    diagnostic_pid = getpid();
    authorized_transitions = 1;
    return 0;
}

const char *avm_current_context(void) {
    if (!authorized_transitions) return NULL;
    return active ? active : init_pid ? init_domain : NULL;
}

int avm_allow_manager(void) {
    return active == manager.domain && domain_pid == getpid() && identity_matches(manager.uid) &&
           avm_policy_permits(active, active, "binder", "set_context_mgr") == 0;
}

/* A child before exec also reports init's domain. */
static int authorized_init_thread(void) {
    return has_payload && has_image && init_pid == getpid() && init_pid == g_tls.tid &&
           avm_current_context() == init_domain && identity_matches(0);
}

int avm_data_label_init(void) { return authorized_init_thread(); }

static int service_binder(const struct service *service, const struct stat *st) {
    return active == service->domain && domain_pid == getpid() &&
           credentials_match(service->uid, service_gid(service)) &&
           avm_is_binder_node(st) &&
           avm_policy_permits(active, "u:object_r:binder_device:s0", "chr_file", "read") == 0;
}

int avm_keystore_binder(const struct stat *st) { return service_binder(&keystore, st); }

/* libselinux selects the original namespace maps via access(R_OK).
 * Stage.rs stores their 0644 contents as 0400 inside a private host tree.
 * Mirror only the read bit for this Guest identity, never chmod the host. */
int avm_keystore_context_file(const char *path, const struct stat *st) {
    if (active != keystore.domain || domain_pid != getpid() || !identity_matches(keystore.uid) ||
        !S_ISREG(st->st_mode) || st->st_nlink != 1 || st->st_uid != geteuid() ||
        (st->st_mode & 07777) != 0400) return 0;
    static const struct { const char *path; off_t size; } maps[] = {
        { "/system/etc/selinux/plat_keystore2_key_contexts", 1544 },
        { "/system_ext/etc/selinux/system_ext_keystore2_key_contexts", 185 },
        { "/product/etc/selinux/product_keystore2_key_contexts", 182 },
    };
    const char *label = "u:object_r:keystore2_key_contexts_file:s0";
    for (unsigned i = 0; i < sizeof maps / sizeof maps[0]; ++i) {
        if (st->st_size != maps[i].size || strcmp(path, maps[i].path)) continue;
        int allowed = !avm_policy_permits(active, label, "file", "getattr") &&
                      !avm_policy_permits(active, label, "file", "open") &&
                      !avm_policy_permits(active, label, "file", "read");
        int fd = openavm_trace_fd();
        if (fd >= 0) dprintf(fd, "OPENAVM_KEYSTORE pid=%d key_context=%u read=%d\n", getpid(), i, allowed);
        return allowed;
    }
    return 0;
}

static int service_hwbinder(const struct stat *st, const char *role) {
    if (!avm_is_hwbinder_node(st)) return 0;
    static const char *const perms[] = {"open", "read", "write", "ioctl", "map", "getattr"};
    for (size_t i = 0; i < sizeof perms / sizeof perms[0]; ++i)
        if (avm_policy_permits(active, "u:object_r:hwbinder_device:s0", "chr_file", perms[i]))
            return 0;
    static int reported;
    int fd = openavm_trace_fd();
    if (fd >= 0 && !__atomic_exchange_n(&reported, 1, __ATOMIC_RELAXED))
        dprintf(fd, "OPENAVM_%s pid=%d event=hwbinder_policy_allowed\n", role, getpid());
    return 1;
}

int avm_keystore_hwbinder(const struct stat *st) {
    return active == keystore.domain && domain_pid == getpid() && identity_matches(keystore.uid) &&
           service_hwbinder(st, "KEYSTORE");
}

int avm_keymint_binder(const struct stat *st) {
    return has_keymint && service_binder(&keymint, st);
}

int avm_init_tree(void) { return init_pid != 0; }
int avm_prepare_loop(void) {
#ifdef OPENAVM_GUEST_LOOP
    if (authorized_transitions && init_pid == getpid() && has_payload) {
        if (avm_guest_loop_start(g_machine.rootfs)) return -1;
        return avm_binder_services_prepare();
    }
#endif
    return 0;
}
int avm_is_ueventd(void) { return active == ueventd; }
int avm_is_apexd_snapshotde(void) {
    return active == apexd.domain && active_mode == APEX_SNAPSHOTDE;
}

static int child_of_init(void) {
    return init_pid && getppid() == init_pid && getpid() == g_tls.tid && !active;
}

/* early_hal runs in the bootstrap namespace before init enters the default
 * one. This check never confers a host capability or power-device access. */
int avm_suspend_preparing(void) {
    return has_suspend && budget && authorized_transitions && has_image &&
           g_machine.no_dev && g_machine.no_proc && child_of_init() &&
           forked_by_init && !forked_for_zygote && !pending && avm_mount_id() == 1 &&
           !__atomic_load_n(budget + EXEC_SUSPEND, __ATOMIC_ACQUIRE) &&
           !avm_policy_permits(system_suspend.domain, system_suspend.domain, "capability2", "block_suspend");
}

int avm_suspend_binder(const struct stat *st) {
    return has_suspend && budget && getppid() == init_pid && avm_mount_id() == 1 &&
           __atomic_load_n(budget + EXEC_SUSPEND, __ATOMIC_ACQUIRE) &&
           avm_suspend_credentials() && service_binder(&system_suspend, st);
}

/* init's first unshare creates the default mount namespace, distinct
 * from bootstrap (1). See guest-namespace.sh. */
static int post_apex_namespace(void) {
    return post_apex_count && avm_mount_id() == (((unsigned long long)init_pid << 32) | 1);
}

/* Each graphics child is tied to a single service before fork. Sharing UID
 * 1000 does not allow a child to exercise a sibling's capability grant. */
static int graphics_preparing(const struct service *service, unsigned fork_slot, unsigned exec_slot) {
    return graphics_child == service && budget && authorized_transitions && has_image &&
           g_machine.no_dev && g_machine.no_proc && child_of_init() &&
           forked_by_init && !forked_for_zygote && !pending && post_apex_namespace() &&
           __atomic_load_n(budget + fork_slot, __ATOMIC_ACQUIRE) == 1 &&
           !__atomic_load_n(budget + exec_slot, __ATOMIC_ACQUIRE) &&
           !avm_policy_permits(service->domain, service->domain, "capability", "sys_nice");
}

int avm_allocator_preparing(void) {
    return has_allocator && graphics_preparing(&allocator, FORK_ALLOCATOR, EXEC_ALLOCATOR);
}

int avm_composer_preparing(void) {
    return has_composer && graphics_preparing(&composer, FORK_COMPOSER, EXEC_COMPOSER);
}

int avm_surfaceflinger_preparing(void) {
    return has_surfaceflinger && graphics_preparing(&surfaceflinger, FORK_SURFACEFLINGER, EXEC_SURFACEFLINGER);
}

int avm_is_allocator(void) {
    return active == allocator.domain && domain_pid == getpid();
}

static int allocator_identity(void) {
    return avm_is_allocator() && has_allocator && budget && getppid() == init_pid &&
           post_apex_namespace() && avm_allocator_credentials() &&
           __atomic_load_n(budget + EXEC_ALLOCATOR, __ATOMIC_ACQUIRE) == 1;
}

int avm_allocator_binder(const struct stat *st) {
    return allocator_identity() && service_binder(&allocator, st);
}

int avm_is_composer(void) {
    return active == composer.domain && domain_pid == getpid();
}

static int composer_identity(void) {
    return avm_is_composer() && has_composer && budget && getppid() == init_pid &&
           post_apex_namespace() && avm_composer_credentials() &&
           __atomic_load_n(budget + EXEC_COMPOSER, __ATOMIC_ACQUIRE) == 1;
}

int avm_composer_binder(const struct stat *st) {
    return composer_identity() && service_binder(&composer, st);
}

/* Only the main thread of the pinned Vendor composer may create its
 * private Guest listener. This check never authorizes host netlink. */
int avm_composer_uevent(void) {
    return authorized_transitions && has_image && has_payload &&
           g_machine.no_dev && g_machine.no_proc &&
           getpid() == gettid() && g_tls.tid == getpid() && composer_identity();
}

int avm_is_surfaceflinger(void) {
    return active == surfaceflinger.domain && domain_pid == getpid();
}

static int surfaceflinger_identity(void) {
    return avm_is_surfaceflinger() && has_surfaceflinger && budget && getppid() == init_pid &&
           post_apex_namespace() && avm_surfaceflinger_credentials() &&
           __atomic_load_n(budget + EXEC_SURFACEFLINGER, __ATOMIC_ACQUIRE) == 1;
}

#ifdef OPENAVM_GUEST_LOOP
#include <pthread.h>
#include <sys/un.h>
#define AVM_DISPLAY_IMPLEMENTATION
#include "guest-display-channel.h"
#undef AVM_DISPLAY_IMPLEMENTATION
#endif

int avm_surfaceflinger_binder(const struct stat *st) {
    return surfaceflinger_identity() && service_binder(&surfaceflinger, st);
}

int avm_surfaceflinger_hwbinder(const struct stat *st) {
    return surfaceflinger_identity() && service_hwbinder(st, "FLINGER");
}

int avm_odsign_binder(const struct stat *st) {
    return has_odsign && post_apex_namespace() && service_binder(&odsign, st);
}

int avm_snapshotde_binder(const struct stat *st) {
    return has_snapshotde && avm_is_apexd_snapshotde() && post_apex_namespace() &&
           service_binder(&apexd, st);
}

static unsigned init_fork_limit(void) {
    /* Each optional early HAL earns one fork only after image checks. */
    return 8u + has_keymint + has_suspend + post_apex_count + (post_apex_count != 0) +
           has_odsign + has_snapshotde;
}

/* init creates the sockets before forking. The window closes permanently
 * when the dedicated fork is consumed, even if loading the ELF fails. */
int avm_zygote_socket_init(void) {
    return has_zygote && budget && authorized_init_thread() && post_apex_namespace() &&
           __atomic_load_n(budget + SNAPSHOTDE_COMMITTED, __ATOMIC_ACQUIRE) &&
           !__atomic_load_n(budget + FORK_ZYGOTE, __ATOMIC_ACQUIRE) &&
           __atomic_load_n(budget + FORK_INIT, __ATOMIC_RELAXED) == init_fork_limit() &&
           !avm_policy_permits(init_domain, init_domain, "process", "fork") &&
           transition_allowed(init_domain, zygote.domain, zygote.label);
}

int avm_start_fork_budget(void) {
    void *shared = mmap(NULL, COUNT_SLOTS * sizeof *budget, PROT_READ | PROT_WRITE,
                        MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (shared == MAP_FAILED) return -1;
    budget = shared;
    return 0;
}

/* No exec occurs between Zygote's fork and the two setcon calls. A Guest
 * string or a PID alone must never grant a Binder role to a descendant. */
int avm_server_child(void) {
    return server_parent > 0 && server_pid == getpid() && domain_pid == server_pid &&
           getppid() == server_parent && authorized_transitions && has_zygote && has_image &&
           budget && __atomic_load_n(budget + FORK_SERVER, __ATOMIC_ACQUIRE) == 1;
}

/* UnmountStorageOnInit creates a private copy of init's post-APEX table.
 * Preserve that exact lineage across fork. setns cannot register a table. */
void avm_zygote_unshared(struct BindTab *source) {
    if (!zygote_origin || !source || active != zygote.domain || !authorized_transitions ||
        getpid() != gettid() || g_tls.tid != domain_pid || domain_pid != getpid() ||
        !identity_matches(0) || source == avm_mount_get() ||
        (avm_mount_id() >> 32) != (unsigned)getpid()) return;
    struct BindTab *empty = NULL;
    if (server_pid) {
        if (!avm_server_child() || source != zygote_mount ||
            !atomic_compare_exchange_strong(&child_mount, &empty, avm_mount_get())) return;
        avm_group_start();
    } else if (init_pid != getppid() || source != zygote_origin ||
               !atomic_compare_exchange_strong(&zygote_mount, &empty, avm_mount_get())) return;
    int fd = openavm_trace_fd();
    if (fd >= 0) dprintf(fd, "OPENAVM_%s pid=%d namespace=private\n",
                         server_pid ? "SERVER" : "ZYGOTE", getpid());
}

static int server_namespace(void) {
    struct BindTab *ns = server_pid ? child_mount : zygote_mount;
    return ns && ns == avm_mount_get() && (!server_pid || avm_group_member());
}

int avm_is_system_server(void) {
    return active == server_domain && avm_server_child() &&
           server_namespace() && avm_server_credentials();
}

/* libbinder probes the device with access(R_OK) even after ProcessState has
 * mapped it. Only the original, pinned Guest endpoint can pass the probe. */
int avm_server_binder(const struct stat *st) {
    return avm_is_system_server() && avm_is_binder_node(st) &&
           !avm_policy_permits(server_domain, "u:object_r:binder_device:s0", "chr_file", "read");
}

int avm_server_hwbinder(const struct stat *st) {
    return avm_is_system_server() && service_hwbinder(st, "SERVER");
}

/* Composer's libui also loads Mapper 5 before publishing IComposer. Its
 * DT_NEEDED closure already includes all but two of the mapper's vendor
 * dependencies. Reuse those two exact allocator images and the pinned HAL. */
static const struct stat *graphics_library(const char *domain, const char *path) {
    if (!path) return NULL;
    int driver = flinger_driver_index(path);
    if (domain == composer.domain) {
        for (unsigned i = 0; i < COMPOSER_LIBRARY_COUNT; ++i)
            if (!strcmp(composer_libraries[i].path, path)) return &composer_images[i];
        if (!has_mapper || !has_allocator) return NULL;
        if (!strcmp(path, MAPPER_HAL)) return &mapper_image;
        if (strcmp(path, FLINGER_VENDOR "libdmabufheap.so") &&
            strcmp(path, FLINGER_VENDOR "libminigbm_gralloc.so")) return NULL;
    } else if (domain == surfaceflinger.domain) {
        if (driver >= 0) return &flinger_images[driver];
        if (!has_mapper) return NULL;
        if (!strcmp(path, MAPPER_HAL)) return &mapper_image;
        if (!strcmp(path, MAPPER_AIDL)) return &mapper_aidl_image;
        if (!strcmp(path, FLINGER_VENDOR "android.hardware.graphics.allocator-V3-ndk.so") ||
            !strcmp(path, FLINGER_VENDOR "libminigbm_gralloc4_utils.so")) return NULL;
    } else if (domain == allocator.domain) {
        if (driver >= 0 && (!strcmp(path, FLINGER_VENDOR "libbase.so") ||
                            !strcmp(path, FLINGER_VENDOR "libc++.so") ||
                            !strcmp(path, FLINGER_VENDOR "libcutils.so"))) return &flinger_images[driver];
    } else return NULL;
    for (unsigned i = 0; i < ALLOCATOR_LIBRARY_COUNT; ++i)
        if (!strcmp(allocator_libraries[i].path, path)) return &allocator_images[i];
    return NULL;
}

/* Bionic resets its property mappings after each setcon. A private 0400
 * staging mode is not the Guest's DAC decision. Return 0 for unrelated
 * files, +1 for a policy-approved area and a negative errno on denial. */
int avm_service_input(const char *path, const struct stat *st) {
    const char *domain = active;
    if (domain == manager.domain && has_mapper && path && !strcmp(path, AVM_VENDOR_SERVICE_CONTEXTS)) {
        if (!avm_allow_manager() || !st || !same_image(st, &mapper_context_image)) return -EACCES;
        static const char *const reads[] = {"getattr", "open", "read", "map"};
        for (unsigned i = 0; i < sizeof reads / sizeof reads[0]; ++i)
            if (avm_policy_permits(domain, MAPPER_CONTEXT_LABEL, "file", reads[i])) return -EACCES;
        return 1;
    }
    int graphics = domain == allocator.domain || domain == composer.domain || domain == surfaceflinger.domain;
    if (!graphics &&
        domain != server_startup && domain != server_domain) return 0;
    const struct stat *image = graphics_library(domain, path);
    /* Absent candidates must still fall through to the stock linker. Reject
     * present vendor files not included in this process's pinned set. */
    if (graphics && path && !image && st && S_ISREG(st->st_mode) &&
        !strncmp(path, FLINGER_VENDOR, sizeof FLINGER_VENDOR - 1)) return -EACCES;
    if (!image && !server_property_path(path)) return 0;
    if (domain == surfaceflinger.domain ? !surfaceflinger_identity() :
        domain == allocator.domain ? !allocator_identity() :
        domain == composer.domain ? !composer_identity() :
        (!avm_server_child() || !server_namespace() || !avm_server_credentials())) return -EACCES;
    if (!st || !S_ISREG(st->st_mode) || st->st_nlink != 1 || st->st_uid != geteuid() ||
        (st->st_mode & 07777) != 0400) return -EACCES;
    if (image ? !same_image(st, image) : st->st_size != 131072)
        return -EACCES;
    const char *label = image ? driver_label(path) : server_property_label(path);
    if (!label || avm_policy_valid(label)) return -EACCES;
    static const char *const perms[] = { "read", "open", "getattr", "map" };
    for (size_t i = 0; i < sizeof perms / sizeof perms[0]; ++i)
        if (avm_policy_permits(domain, label, "file", perms[i])) return -EACCES;
    if (image && avm_policy_permits(domain, label, "file", "execute")) return -EACCES;
    return 1;
}

void avm_server_event(const char *event) {
    if (!avm_server_child()) return;
    int fd = openavm_trace_fd();
    if (fd >= 0) dprintf(fd, "OPENAVM_SERVER pid=%d parent=%d event=%s\n",
                         server_pid, server_parent, event);
}

void avm_child_forked(pid_t parent) {
    if (active != zygote.domain) return;
    /* The inherited table suffices only here. Later checks require this
     * child's own copy and AppOS's verified cgroup membership. */
    if (server_pid || domain_pid != parent || g_tls.tid != getpid() ||
        !server_namespace()) _exit(125);
    server_pid = domain_pid = getpid();
    server_parent = parent;
    if (!avm_server_child() || !identity_matches(0)) _exit(125);
#ifdef OPENAVM_GUEST_LOOP
    avm_server_memory_init();
#endif
    avm_server_event("forked");
}

static int server_transition_allowed(const char *from, const char *to) {
    return !avm_policy_valid(to) && !avm_policy_permits(from, from, "process", "setcurrent") &&
           !avm_policy_permits(from, to, "process", "dyntransition");
}

/* NULL means that this request consumed the launch's one child slot.
 * Report only a fixed category for denied requests, never Guest pointers. */
static const char *server_fork_denial(CPU *c, u64 flags, u64 stack, u64 ptid, u64 tls, u64 ctid) {
    u32 tid;
    u64 self, tp = c->tpidr[0];
    if (!authorized_transitions || !has_zygote || !has_image || pending || attr_fd != -1 ||
        domain_pid != getpid() || init_pid != getppid() || g_tls.tid != getpid() ||
        !__atomic_load_n(budget + EXEC_ZYGOTE, __ATOMIC_ACQUIRE)) return "identity";
    if (!identity_matches(0)) return "credentials";
    if (!server_namespace()) return "namespace";
    if (!server_clone_shape(flags, stack, ptid, tls, ctid)) return "flags";
    if (!tp || tp > UINT64_MAX - 8 || !guest_access_ok(tp + 8, sizeof self) ||
        copy_from_guest(c, &self, tp + 8, sizeof self) ||
        !guest_access_ok(ctid, sizeof tid) || copy_from_guest(c, &tid, ctid, sizeof tid) ||
        !server_child_tid(self, ctid, tid)) return "tid";
    if (!avm_server_fork_ready(c)) return "preparation";
    if (avm_policy_permits(zygote.domain, zygote.domain, "process", "fork") ||
        !server_transition_allowed(zygote.domain, server_startup) ||
        !server_transition_allowed(server_startup, server_domain)) return "policy";
    return __atomic_exchange_n(budget + FORK_SERVER, 1u, __ATOMIC_ACQ_REL) ? "consumed" : NULL;
}

/* Only fixed stages, never paths, argv, Guest addresses or payloads. */
static void graphics_denial(const struct service *service, const char *stage) {
    if (service != &allocator && service != &composer) return;
    static unsigned reported;
    if (__atomic_fetch_add(&reported, 1u, __ATOMIC_RELAXED) >= 4) return;
    int fd = openavm_trace_fd();
    if (fd >= 0) dprintf(fd, "OPENAVM_%s pid=%d denied=%s\n",
                         service == &composer ? "COMPOSER" : "ALLOCATOR", getpid(), stage);
}

/* Independent counters are shared for the launch, including
 * across crashes. No other service may borrow the odrefresh slot. */
int avm_take_fork(CPU *c, u64 flags, u64 stack, u64 ptid, u64 tls, u64 ctid) {
    unsigned slot = FORK_INIT, limit = 8;
    if ((forked_for_zygote || graphics_child) && child_of_init()) return -EAGAIN;
    forked_by_init = 0;
    forked_for_zygote = 0;
    graphics_child = NULL;
    if (!budget) return 0;
    if (server_pid) return -EAGAIN;
    if (active == zygote.domain) {
        const char *reason = server_fork_denial(c, flags, stack, ptid, tls, ctid);
        if (!reason) return 1;
        static unsigned reported;
        int fd = openavm_trace_fd();
        if (domain_pid == getpid() && fd >= 0 && __atomic_fetch_add(&reported, 1u, __ATOMIC_RELAXED) < 8) {
            dprintf(fd, "OPENAVM_ZYGOTE pid=%d fork=blocked thread=%s\n", getpid(),
                    getpid() == g_tls.tid ? "main" : "worker");
            dprintf(fd, "OPENAVM_ZYGOTE pid=%d fork_denial=%s\n", getpid(), reason);
        }
        return -EAGAIN;
    }
    if (avm_is_ueventd()) {
        slot = FORK_COLDPLUG;
        limit = 12;
    } else if (active == odsign.domain) {
        if (!has_odsign || domain_pid != getpid() || getpid() != g_tls.tid ||
            !post_apex_namespace() || !credentials_match(odsign.uid, service_gid(&odsign)) ||
            avm_policy_permits(active, active, "process", "fork")) return 0;
        slot = FORK_REFRESH;
        limit = 1;
    } else if (active == system_suspend.domain || active == surfaceflinger.domain ||
               active == allocator.domain || active == composer.domain) {
        return -EAGAIN;
    } else if (active == odrefresh.domain || avm_is_apexd_snapshotde()) {
        return 0;
    } else if (authorized_init_thread()) {
        forked_by_init = 1;
        limit = init_fork_limit();
        if (has_zygote && post_apex_namespace()) {
            /* init parses openavm-allocator.rc, then openavm-composer.rc,
             * then surfaceflinger.rc.
             * The pinned class core entries run in declaration order after
             * zygote-start. Neither a failed fork nor a crash earns a retry. */
            if (__atomic_load_n(budget + FORK_ZYGOTE, __ATOMIC_ACQUIRE)) {
                const struct service *service = &surfaceflinger;
                slot = FORK_SURFACEFLINGER;
                if (has_allocator && !__atomic_load_n(budget + FORK_ALLOCATOR, __ATOMIC_ACQUIRE)) {
                    service = &allocator;
                    slot = FORK_ALLOCATOR;
                } else if (has_composer && !__atomic_load_n(budget + FORK_COMPOSER, __ATOMIC_ACQUIRE)) {
                    service = &composer;
                    slot = FORK_COMPOSER;
                }
                if (!has_surfaceflinger || pending || attr_fd != -1 ||
                    !server_clone_shape(flags, stack, ptid, tls, ctid) ||
                    !__atomic_load_n(budget + SNAPSHOTDE_COMMITTED, __ATOMIC_ACQUIRE))
                    return -EAGAIN;
                if (avm_policy_permits(init_domain, init_domain, "process", "fork") ||
                    !transition_allowed(init_domain, service->domain, service->label)) {
                    graphics_denial(service, "fork_policy");
                    return -EAGAIN;
                }
                if (__atomic_exchange_n(budget + slot, 1u, __ATOMIC_ACQ_REL)) return -EAGAIN;
                graphics_child = service;
                return 1;
            }
            if (avm_zygote_socket_init()) {
                if (__atomic_exchange_n(budget + FORK_ZYGOTE, 1u, __ATOMIC_ACQ_REL))
                    return -EAGAIN;
                forked_for_zygote = 1;
                return 1;
            }
        }
    }
    return __atomic_fetch_add(budget + slot, 1u, __ATOMIC_RELAXED) < limit;
}

/* init's logwrapper needs a fresh PTY for linkerconfig. Keep the upstream
 * termios/ioctl implementation. Never resolve a Guest name against host
 * devpts. TIOCGPTPEER can only return the slave of this master. */
static int pty_master = -1, pty_used;
static unsigned pty_number;
static int log_pty(CPU *cpu, const char *name, int flags) {
    if ((!child_of_init() && (getpid() != init_pid || getpid() != g_tls.tid)) ||
        !identity_matches(0) || (flags & ~(O_CLOEXEC | O_NOCTTY | G_O_LARGEFILE)) != O_RDWR)
        return -EACCES;
    int fd;
    if (!strcmp(name, "/dev/ptmx")) {
        if (getpid() != init_pid || pty_master >= 0 ||
            (pty_used && (pty_used != 1 || !post_apex_namespace() || !authorized_init_thread())))
            return -EACCES;
        fd = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
        if (fd < 0) return -errno;
        if (!fd_within_limit(cpu, fd)) return -EMFILE;
        if (ioctl(fd, TIOCGPTN, &pty_number)) {
            int error = errno;
            close(fd);
            return -error;
        }
        pty_master = fd;
        ++pty_used;
    } else {
        char own[48];
        unsigned actual;
        snprintf(own, sizeof own, "/dev/pts/%u", pty_number);
        if (pty_master < 0 || strcmp(name, own) || ioctl(pty_master, TIOCGPTN, &actual) ||
            actual != pty_number) return -EACCES;
        fd = ioctl(pty_master, TIOCGPTPEER, O_RDWR | O_NOCTTY | O_CLOEXEC);
        if (fd < 0) return -errno;
        if (!fd_within_limit(cpu, fd)) return -EMFILE;
    }
    return fd;
}

int avm_attr_open(CPU *cpu, u64 address, int flags, int *out) {
    const char *context = avm_current_context();
    if (!context) return 0;
    char name[64];
    long copied = copy_str_from_guest(cpu, name, address, sizeof name);
    if (copied < 0) return 0;
    if (!strcmp(name, "/dev/ptmx") || !strncmp(name, "/dev/pts/", 9)) {
        *out = log_pty(cpu, name, flags);
        int fd = openavm_trace_fd();
        if (fd >= 0) dprintf(fd, "OPENAVM_SECURITY pid=%d pty=%s flags=%x result=%d\n",
                             getpid(), !strcmp(name, "/dev/ptmx") ? "master" : "peer", flags, *out);
        return 1;
    }
    int exec = !strcmp(name, "/proc/thread-self/attr/exec");
    *out = -EACCES;
    if (!exec && strcmp(name, "/proc/thread-self/attr/current") &&
        strcmp(name, "/proc/self/attr/current")) {
        if (strncmp(name, "/proc/", 6) || !strstr(name, "/attr/current")) return 0;
        char own[64];
        snprintf(own, sizeof own, "/proc/%d/attr/current", getpid());
        if (strcmp(name, own)) return 1;
    }
    if (exec && (!child_of_init() || attr_fd != -1 || pending ||
                 (flags & ~G_O_LARGEFILE) != (O_RDWR | O_CLOEXEC))) return 1;
    int current = !exec && (flags & O_ACCMODE) != O_RDONLY;
    if (current) {
        if (strcmp(name, "/proc/thread-self/attr/current") ||
            (flags & ~G_O_LARGEFILE) != (O_RDWR | O_CLOEXEC) ||
            !avm_server_child() || gettid() != server_pid || g_tls.tid != server_pid ||
            !avm_server_credentials() || !server_namespace() || pending || attr_fd != -1 ||
            (active != zygote.domain && active != server_startup)) return 1;
    } else if (!exec && (flags & ~(O_CLOEXEC | G_O_LARGEFILE | G_O_NOFOLLOW)) != O_RDONLY) return 1;

    /* Give the Guest a read end, so a non-intercepted write cannot succeed.
     * A current-context read is one immutable snapshot. */
    int ends[2];
    if (pipe2(ends, O_CLOEXEC) < 0) { *out = -errno; return 1; }
    if (!exec) {
        size_t len = strlen(context) + 1;
        if (write(ends[1], context, len) != (ssize_t)len) {
            close(ends[0]); close(ends[1]); *out = -EIO; return 1;
        }
    }
    close(ends[1]);
    if (exec || current) {
        if (fstat(ends[0], &attr_identity)) {
            *out = -errno;
            close(ends[0]);
            return 1;
        }
        attr_fd = ends[0];
        attr_current = current;
    }
    *out = ends[0];
    return 1;
}

int avm_attr_is_exec(int fd) {
    if (fd < 0 || fd != attr_fd) return 0;
    struct stat st;
    if (!fstat(fd, &st) && st.st_dev == attr_identity.st_dev && st.st_ino == attr_identity.st_ino)
        return 1;
    attr_fd = -1;
    return 0;
}
void avm_attr_close(int fd) {
    if (fd == attr_fd) attr_fd = -1;
    if (fd == pty_master) pty_master = -1;
}

static int server_setcon(CPU *cpu, u64 address, u64 len) {
    char buf[sizeof server_startup];
    if (attr_current != 1 || !avm_server_child() || server_pid != gettid() ||
        server_pid != g_tls.tid || pending || !avm_server_credentials() ||
        !server_namespace() || !len || len > sizeof buf) return -EACCES;
    if (!guest_access_ok(address, len) || copy_from_guest(cpu, buf, address, len)) return -EFAULT;
    const char *from = active;
    const char *to = server_next_context(from, buf, len);
    if (!to || !server_transition_allowed(from, to)) return -EACCES;
    attr_current = 2;
    active = to;
    if (to == server_domain) {
#ifdef OPENAVM_GUEST_LOOP
        int result = avm_binder_service_commit(7);
        if (result) {
            int fd = openavm_trace_fd();
            if (fd >= 0) dprintf(fd, "OPENAVM_SERVER pid=%d parent=%d binder_commit=%d\n",
                                 server_pid, server_parent, result);
            _exit(126);
        }
        result = avm_peer_server_commit();
        if (result) {
            int fd = openavm_trace_fd();
            if (fd >= 0) dprintf(fd, "OPENAVM_SERVER pid=%d parent=%d peer_commit=%d\n",
                                 server_pid, server_parent, result);
            _exit(126);
        }
#else
        _exit(126);
#endif
    }
    avm_server_event(to == server_startup ? "startup" : "domain");
    return (int)len;
}

int avm_attr_write(CPU *cpu, u64 address, u64 len) {
    if (attr_current) return server_setcon(cpu, address, len);
    char context[sizeof vendor];
    if (!authorized_transitions || !child_of_init() || pending || !len || len > sizeof context ||
        avm_policy_permits(init_domain, init_domain, "process", "setexec"))
        return -EACCES;
    if (!guest_access_ok(address, len) || copy_from_guest(cpu, context, address, len))
        return -EFAULT;
    if ((len == sizeof vendor || len == sizeof vendor - 1) && !memcmp(context, vendor, len))
        pending = vendor;
    else if ((len == sizeof ueventd || len == sizeof ueventd - 1) && !memcmp(context, ueventd, len))
        pending = ueventd;
    else return -EACCES;
    return (int)len;
}

static int subcontext_socket(const char *arg) {
    int fd = 0;
    if (!arg || *arg < '1' || *arg > '9') return 0;
    for (; *arg; arg++) {
        int digit = *arg - '0';
        if (digit < 0 || digit > 9 || fd > (INT_MAX - digit) / 10) return 0;
        fd = fd * 10 + digit;
    }
    int type;
    struct sockaddr_storage peer;
    socklen_t size = sizeof type, len = sizeof peer;
    return fd > 2 && fcntl(fd, F_GETFD) == 0 &&
        !getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &size) && type == SOCK_SEQPACKET &&
        !getpeername(fd, (struct sockaddr *)&peer, &len) && peer.ss_family == AF_UNIX;
}

int avm_check_exec(const char *path, char **argv, const struct stat *st) {
    candidate = NULL;
    if (server_pid) return -EACCES;
    if (diagnostic_pid) {
        if (active || diagnostic_pid != getpid() || getpid() != g_tls.tid) return -EACCES;
        return check_service(&manager, path, argv, st);
    }
    if (!init_pid) return 0;
    if (!has_image && getpid() == init_pid) {
        if (strcmp(path, "/system/bin/init") || !S_ISREG(st->st_mode) ||
            (authorized_transitions && (!same_image(st, &init_image) || !identity_matches(0))))
            return -EACCES;
        has_image = 1;
        return 0;
    }
    if (!authorized_transitions || !has_image) return -EACCES;
#ifdef OPENAVM_GUEST_LOOP
    /* Only the registered odsign process may spawn one direct child.
     * The fork inherits its parent's domain, never its Binder identity. */
    if (has_odsign && active == odsign.domain && domain_pid == getppid() &&
        getpid() == g_tls.tid && post_apex_namespace() && !strcmp(path, odrefresh.path))
        return check_service(&odrefresh, path, argv, st);
#endif
    if (!child_of_init()) return -EACCES;
#ifdef OPENAVM_GUEST_LOOP
    if (graphics_child) {
        int err = check_service(graphics_child, path, argv, st);
        if (err) graphics_denial(graphics_child, "exec");
        return err;
    }
    if (forked_for_zygote) {
        if (!has_zygote || !forked_by_init || !post_apex_namespace()) return -EACCES;
        return check_service(&zygote, path, argv, st);
    }
#endif
    if (!strcmp(path, manager.path)) return check_service(&manager, path, argv, st);
    if (!strcmp(path, casefold.path)) return check_service(&casefold, path, argv, st);
#ifdef OPENAVM_GUEST_LOOP
    if (has_payload && !strcmp(path, keystore.path))
        return check_service(&keystore, path, argv, st);
    if (has_payload && has_keymint && !strcmp(path, keymint.path))
        return check_service(&keymint, path, argv, st);
    if (has_payload && has_suspend && !strcmp(path, system_suspend.path))
        return check_service(&system_suspend, path, argv, st);
    if (post_apex_namespace()) {
        if (has_odsign && !strcmp(path, odsign.path))
            return check_service(&odsign, path, argv, st);
        for (unsigned i = 0; i < post_apex_count; ++i)
            if (!strcmp(path, post_apex[i].path)) return check_service(&post_apex[i], path, argv, st);
    }
    if (has_payload && !strcmp(path, apexd.path)) {
        int err = check_service(&apexd, path, argv, st);
        const char *mode = !argv[0] || !argv[1] ? "daemon" :
                           !strcmp(argv[1], "--snapshotde") ? "snapshotde" :
                           !strcmp(argv[1], "--bootstrap") ? "bootstrap" : "unknown";
        int fd = openavm_trace_fd();
        if (fd >= 0) dprintf(fd, "OPENAVM_APEX pid=%d mode=%s check=%d ns=%llu\n",
                            getpid(), mode, err, avm_mount_id());
        return err;
    }
#endif
    if (!strcmp(path, linker_config.path)) {
        const struct service *image = has_payload && same_image(st, &payload_linker.image)
            ? &payload_linker : &linker_config;
        if (pty_used > 1 && (image != &payload_linker || !post_apex_namespace())) return -EACCES;
        return check_service(image, path, argv, st);
    }
    if (!pending || strcmp(path, "/system/bin/init") || !same_image(st, &init_image) ||
        !argv[0] || !identity_matches(0) || !transition_allowed(init_domain, pending, init_label))
        return -EACCES;
    if (pending == ueventd) {
        if (strcmp(argv[0], "/system/bin/ueventd") || argv[1]) return -EACCES;
    } else if (pending != vendor || strcmp(argv[0], path) || !argv[1] ||
               strcmp(argv[1], "subcontext") || !argv[2] || strcmp(argv[2], vendor) ||
               !subcontext_socket(argv[3]) || argv[4]) return -EACCES;
    candidate = pending;
    return 0;
}

int avm_secure_exec(void) { return candidate != NULL; }
void avm_commit_exec(void) {
    if (candidate) {
        /* Binder verifies this PID and domain during service commit. A
         * failed commit terminates the process before Guest code resumes. */
        domain_pid = getpid();
        active = candidate;
        if (candidate == zygote.domain && post_apex_namespace()) zygote_origin = avm_mount_get();
        active_mode = candidate_mode;
        if (avm_init_tree()) avm_caps_exec();
#ifdef OPENAVM_GUEST_LOOP
        if (has_payload) {
            if (active == manager.domain && avm_binder_service_commit(1)) _exit(126);
            if (active == apexd.domain && active_mode == APEX_DAEMON && avm_binder_service_commit(2)) _exit(126);
            if (active == keystore.domain && avm_binder_service_commit(3)) _exit(126);
            if (active == keymint.domain && avm_binder_service_commit(4)) _exit(126);
            if (active == system_suspend.domain && avm_binder_service_commit(8)) _exit(126);
            if (active == surfaceflinger.domain) {
                if (has_mapper && (!surfaceflinger_identity() ||
                                   avm_drm_mapper_start(g_machine.rootfs))) _exit(126);
                if (avm_binder_service_commit(9)) _exit(126);
            }
            if (active == allocator.domain) {
                const char *failure = !allocator_identity() ? "identity" :
                    avm_drm_allocator_start(g_machine.rootfs) ? "drm" :
                    avm_binder_service_commit(10) ? "binder" : NULL;
                if (failure) {
                    graphics_denial(&allocator, failure);
                    _exit(126);
                }
            }
            if (active == composer.domain) {
                /* libui queries IAllocator before publishing IComposer.
                 * Fork order alone cannot guarantee registration. Only this
                 * exec child waits, bounded by the Guest Binder deadline. */
                const char *failure = !composer_identity() ? "identity" :
                    avm_drm_composer_start(g_machine.rootfs) ? "drm" :
                    avm_binder_service_commit(11) ? "binder" :
                    avm_wait_allocator_publication() ? "allocator_publication" : NULL;
                if (failure) {
                    graphics_denial(&composer, failure);
                    _exit(126);
                }
            }
            if (active == odsign.domain && avm_binder_service_commit(5)) _exit(126);
            /* Same Guest domain, different process. The snapshot helper
             * may only look up vold and never owns activation or mounts. */
            if (avm_is_apexd_snapshotde() && avm_binder_service_commit(6)) _exit(126);
        }
        if (active == apexd.domain && active_mode != APEX_SNAPSHOTDE) {
            avm_guest_loop_claim();
            int fd = openavm_trace_fd();
            if (fd >= 0) dprintf(fd, "OPENAVM_APEX pid=%d mode=%s claimed=1\n",
                                 getpid(), active_mode == APEX_BOOTSTRAP ? "bootstrap" : "daemon");
        }
#endif
        candidate = NULL;
        pending = NULL;
        attr_fd = -1;
        avm_trace_transition(active);
        if (avm_is_apexd_snapshotde())
            __atomic_store_n(budget + SNAPSHOTDE_COMMITTED, 1u, __ATOMIC_RELEASE);
    }
}
