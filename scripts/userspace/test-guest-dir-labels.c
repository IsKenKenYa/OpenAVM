/* SPDX-License-Identifier: AGPL-3.0-only */
#include "guest-dir-labels.h"
#include <assert.h>
#include <stdio.h>

static const char *deny;
int avm_policy_permits(const char *src, const char *dst, const char *kind, const char *perm) {
    assert(!strcmp(src, "u:r:init:s0") && !strcmp(kind, "dir"));
    assert(!strcmp(dst, "u:object_r:keystore_data_file:s0") ||
           !strcmp(dst, "u:object_r:environ_system_data_file:s0") ||
           !strcmp(dst, "u:object_r:odsign_data_file:s0") ||
           !strcmp(dst, "u:object_r:odsign_metrics_file:s0") ||
           !strcmp(dst, "u:object_r:system_data_root_file:s0") ||
           !strcmp(dst, "u:object_r:system_data_file:s0"));
    return deny && !strcmp(deny, perm) ? -EACCES : 0;
}

int main(void) {
    const char *path = "/guest/data/misc/keystore";
    struct avm_data_dir *dir = avm_data_dir_for("/guest", path, "keystore", 1);
    assert(dir && !strcmp(dir->label, "u:object_r:keystore_data_file:s0"));
    assert(avm_data_dir_for("/guest", "/guest/data/misc", "misc", 1) == &avm_data_dirs[0]);
    assert(!avm_data_dir_for("/guest", path, "keystore", 0));
    assert(!avm_data_dir_for("/guest", path, "other", 1));
    assert(!avm_data_dir_for("/other", path, "keystore", 1));
    assert(!avm_data_dir_for("/guest", "/guest/data/misc/keystore/a", "a", 1));
    struct avm_data_dir *env = avm_data_dir_for("/guest", "/guest/data/system/environ", "environ", 1);
    struct avm_data_dir *metrics = avm_data_dir_for("/guest", "/guest/data/misc/odsign/metrics", "metrics", 1);
    assert(env && env->parent && !strcmp(env->parent->path, "/data/system"));
    assert(metrics && metrics->parent && !strcmp(metrics->parent->path, "/data/misc/odsign"));
    assert(metrics->parent->parent == dir->parent && dir->parent == &avm_data_dirs[0]);
    assert(!avm_data_dir_for("/guest", "/guest/data/misc/metrics", "metrics", 1));
    struct statx st = {
        .stx_mask = STATX_BASIC_STATS | STATX_BTIME, .stx_mode = S_IFDIR | 0700,
        .stx_uid = 123, .stx_ino = 987, .stx_nlink = 2, .stx_btime.tv_sec = 456,
    };
    assert(avm_data_dir_check(dir, &st, 123, 0) == -ENODATA);
    const char *permissions[] = {"getattr", "search", "add_name", "create"};
    for (size_t i = 0; i < sizeof permissions / sizeof *permissions; ++i) {
        deny = permissions[i];
        assert(avm_data_dir_check(dir, &st, 123, 1) == -EACCES);
        assert(!dir->stamp.stx_ino);
    }
    deny = NULL;
    assert(avm_data_dir_check(env, &st, 123, 1) == 0);
    assert(avm_data_dir_check(metrics, &st, 123, 1) == 0);
    assert(avm_data_dir_check(dir, &st, 123, 1) == 0);
    assert(avm_data_dir_check(dir, &st, 123, 1) == -EACCES);
    assert(avm_data_dir_check(dir, &st, 123, 0) == 0);
    assert(avm_data_dir_check(dir, &st, 456, 0) == -ENODATA);
    struct statx other = st;
    other.stx_ino++;
    assert(avm_data_dir_check(dir, &other, 123, 0) == -ENODATA);
    other = st;
    other.stx_dev_minor++;
    assert(avm_data_dir_check(dir, &other, 123, 0) == -ENODATA);
    other = st;
    other.stx_btime.tv_nsec++;
    assert(avm_data_dir_check(dir, &other, 123, 0) == -ENODATA);
    other = st;
    other.stx_mode = S_IFLNK;
    assert(avm_data_dir_check(dir, &other, 123, 0) == -ENODATA);
    st.stx_mask &= ~STATX_BTIME;
    assert(avm_data_dir_check(dir, &st, 123, 0) == -ENODATA);
    dir = &avm_data_dirs[0];
    assert(avm_data_dir_check(dir, &st, 123, 1) == 0);
    assert(avm_data_dir_check(dir, &st, 123, 0) == 0);
    st.stx_nlink = 0;
    assert(avm_data_dir_check(dir, &st, 123, 0) == -ENODATA);
    st.stx_nlink = 1;
    ++st.stx_ino;
    assert(avm_data_dir_check(dir, &st, 123, 0) == -ENODATA);
    puts("Guest init directory labels passed");
    return 0;
}
