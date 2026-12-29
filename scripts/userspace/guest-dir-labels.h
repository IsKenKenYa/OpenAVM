/* SPDX-License-Identifier: AGPL-3.0-only */
/* Guest init.rc creates these trees during post-fs-data. The pinned
 * platform's plat_file_contexts supplies the initial labels.
 * The records live only in the interpreter, never as host xattrs. */
#ifndef OPENAVM_GUEST_DIR_LABELS_H
#define OPENAVM_GUEST_DIR_LABELS_H
#include "guest-policy.h"
#include <errno.h>
#ifndef _WIN32
#include <sys/stat.h>
#endif
#include <linux/stat.h>
#include <string.h>

struct avm_data_dir {
    const char *path, *label;
    struct avm_data_dir *parent;
    struct statx stamp;
};
static struct avm_data_dir avm_data_dirs[] = {
    [0] = { .path = "/data/misc", .label = "u:object_r:system_data_file:s0" },
    [1] = { .path = "/data/system", .label = "u:object_r:system_data_file:s0" },
    [2] = { .path = "/data/misc/odsign", .label = "u:object_r:odsign_data_file:s0",
            .parent = &avm_data_dirs[0] },
    { .path = "/data/misc/odsign/metrics", .label = "u:object_r:odsign_metrics_file:s0",
      .parent = &avm_data_dirs[2] },
    { .path = "/data/system/environ", .label = "u:object_r:environ_system_data_file:s0",
      .parent = &avm_data_dirs[1] },
    { .path = "/data/misc/keystore", .label = "u:object_r:keystore_data_file:s0",
      .parent = &avm_data_dirs[0] },
};

static struct avm_data_dir *avm_data_dir_for(const char *root, const char *host,
                                             const char *name, int pinned) {
    size_t n = strlen(root);
    if (!pinned || n <= 1 || strncmp(root, host, n)) return NULL;
    for (size_t i = 0; i < sizeof avm_data_dirs / sizeof *avm_data_dirs; i++) {
        struct avm_data_dir *dir = &avm_data_dirs[i];
        if (!strcmp(dir->path, host + n) && !strcmp(name, strrchr(dir->path, '/') + 1))
            return dir;
    }
    return NULL;
}

/* The caller holds an O_PATH reference for the lifetime of the stamp.
 * Filesystems need not support STATX_BTIME. Recheck it if available. */
static int avm_data_dir_check(struct avm_data_dir *dir, const struct statx *st,
                              unsigned uid, int created) {
    const char *init = "u:r:init:s0";
    const unsigned fields = STATX_TYPE | STATX_UID | STATX_INO | STATX_NLINK;
    if ((st->stx_mask & fields) != fields || (st->stx_mode & S_IFMT) != S_IFDIR ||
        st->stx_uid != uid || !st->stx_ino || !st->stx_nlink)
        return -ENODATA;
    if (avm_policy_permits(init, dir->label, "dir", "getattr")) return -EACCES;
    const struct statx *saved = &dir->stamp;
    if (created) {
        const char *parent = dir->parent ? dir->parent->label : "u:object_r:system_data_root_file:s0";
        if (saved->stx_ino || avm_policy_permits(init, parent, "dir", "search") ||
            avm_policy_permits(init, parent, "dir", "add_name") ||
            avm_policy_permits(init, dir->label, "dir", "create"))
            return -EACCES;
        dir->stamp = *st;
        return 0;
    }
    return st->stx_dev_major == saved->stx_dev_major && st->stx_dev_minor == saved->stx_dev_minor &&
           st->stx_ino == saved->stx_ino &&
           (!(saved->stx_mask & STATX_BTIME) ||
            ((st->stx_mask & STATX_BTIME) && st->stx_btime.tv_sec == saved->stx_btime.tv_sec &&
             st->stx_btime.tv_nsec == saved->stx_btime.tv_nsec)) ? 0 : -ENODATA;
}
#endif
