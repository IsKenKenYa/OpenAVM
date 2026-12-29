/* SPDX-License-Identifier: AGPL-3.0-only */
/* Private to sys_misc.c, after the interpreter's native memfd bookkeeping. */
#ifndef OPENAVM_GUEST_GRALLOC_MEMFD_H
#define OPENAVM_GUEST_GRALLOC_MEMFD_H
#include <linux/memfd.h>
#include "guest-caps.h"
#include "openavm_binder.h"

/* Cuttlefish 17174557 minigbm uses the system heap first. On failure it
 * appends this suffix to the buffer name and requests MFD_CLOEXEC. Return
 * zero to leave unrelated calls with the interpreter, otherwise fd or -errno.
 * copy_str_from_guest supplies a checked name, with len excluding the NUL. */
static int avm_gralloc_memfd(CPU *c, const char *name, size_t len, u64 flags) {
    static const char reserved[] = " reserved region";
    static const char private_name[] = "openavm-gralloc-metadata";
    /* A Guest-selected name alone must never create a transport candidate. */
    if (!strcmp(name, private_name)) return -EACCES;
    if (len < sizeof reserved - 1 || memcmp(name + len - (sizeof reserved - 1),
                                             reserved, sizeof reserved - 1) ||
        !avm_is_allocator()) return 0;
    if (len > 249 || flags != MFD_CLOEXEC) return -EINVAL;
    if (c->m != &g_machine || !c->m->no_dev || !c->m->no_proc || c->m->keep_fds ||
        !avm_allocator_credentials()) return -EACCES;
    if (getenv("A64_MEMFD_FORCE_FILE")) return -EOPNOTSUPP;

    /* Never fall back to a named file, device or the emulated seal tier.
     * Older Android kernels do not implement MFD_NOEXEC_SEAL. */
    const unsigned create = MFD_CLOEXEC | MFD_ALLOW_SEALING;
    int fd = (int)syscall(SYS_memfd_create, private_name, create | MFD_NOEXEC_SEAL);
    if (fd < 0 && errno == EINVAL)
        fd = (int)syscall(SYS_memfd_create, private_name, create);
    if (fd < 0) return -errno;
    if (!fd_within_limit(c, fd)) return -EMFILE; /* closes on refusal */
    struct stat st;
    if (fd < 3 || fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_nlink ||
        st.st_uid != geteuid() || st.st_size) {
        close(fd);
        return -EACCES;
    }
    /* Register provenance before giving this fd to minigbm. Its own
     * ftruncate sets metadata bytes + client bytes. The exporter accepts
     * only the fixed metadata size, seals it and checks the same inode. */
    int result = avm_drm_register_metadata(fd);
    if (result) {
        close(fd);
        return result < 0 ? result : -EIO;
    }
    mfd_track_native(fd, (u64)st.st_dev, (u64)st.st_ino);
    return fd;
}
#endif
