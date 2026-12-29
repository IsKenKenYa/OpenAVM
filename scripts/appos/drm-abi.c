// SPDX-License-Identifier: AGPL-3.0-only
// Compile to LLVM IR only. Check the Guest LP64 wire layout before extracting ioctls.
#include <fcntl.h>
#include <stddef.h>
#include <stdint.h>
#include <drm/drm.h>
#include <drm/drm_mode.h>
#include <linux/dma-buf.h>

#define SIZE(type, bytes) _Static_assert(sizeof(struct type) == (bytes), #type)
#define FIELD(type, name, pos) _Static_assert(offsetof(struct type, name) == (pos), #type "." #name)

SIZE(drm_version, 64);
FIELD(drm_version, version_major, 0);
FIELD(drm_version, version_minor, 4);
FIELD(drm_version, version_patchlevel, 8);
FIELD(drm_version, name_len, 16);
FIELD(drm_version, name, 24);
FIELD(drm_version, date_len, 32);
FIELD(drm_version, date, 40);
FIELD(drm_version, desc_len, 48);
FIELD(drm_version, desc, 56);

SIZE(drm_mode_create_dumb, 32);
FIELD(drm_mode_create_dumb, height, 0);
FIELD(drm_mode_create_dumb, width, 4);
FIELD(drm_mode_create_dumb, bpp, 8);
FIELD(drm_mode_create_dumb, flags, 12);
FIELD(drm_mode_create_dumb, handle, 16);
FIELD(drm_mode_create_dumb, pitch, 20);
FIELD(drm_mode_create_dumb, size, 24);
SIZE(drm_mode_map_dumb, 16);
FIELD(drm_mode_map_dumb, handle, 0);
FIELD(drm_mode_map_dumb, pad, 4);
FIELD(drm_mode_map_dumb, offset, 8);
SIZE(drm_mode_destroy_dumb, 4);
FIELD(drm_mode_destroy_dumb, handle, 0);

SIZE(drm_prime_handle, 12);
FIELD(drm_prime_handle, handle, 0);
FIELD(drm_prime_handle, flags, 4);
FIELD(drm_prime_handle, fd, 8);
SIZE(drm_gem_close, 8);
FIELD(drm_gem_close, handle, 0);
FIELD(drm_gem_close, pad, 4);
SIZE(drm_get_cap, 16);
FIELD(drm_get_cap, capability, 0);
FIELD(drm_get_cap, value, 8);
SIZE(dma_buf_sync, 8);
FIELD(dma_buf_sync, flags, 0);

#define EXPORT(name) const uint32_t openavm_##name = (name)
EXPORT(DRM_IOCTL_VERSION);
EXPORT(DRM_IOCTL_GET_CAP);
EXPORT(DRM_IOCTL_MODE_CREATE_DUMB);
EXPORT(DRM_IOCTL_MODE_MAP_DUMB);
EXPORT(DRM_IOCTL_MODE_DESTROY_DUMB);
EXPORT(DRM_IOCTL_GEM_CLOSE);
EXPORT(DRM_IOCTL_PRIME_HANDLE_TO_FD);
EXPORT(DRM_IOCTL_PRIME_FD_TO_HANDLE);
EXPORT(DMA_BUF_IOCTL_SYNC);
EXPORT(DRM_CLOEXEC);
EXPORT(DRM_RDWR);
EXPORT(DRM_CAP_DUMB_BUFFER);
EXPORT(DRM_CAP_PRIME);
EXPORT(DRM_PRIME_CAP_IMPORT);
EXPORT(DRM_PRIME_CAP_EXPORT);
EXPORT(DMA_BUF_SYNC_RW);
EXPORT(DMA_BUF_SYNC_VALID_FLAGS_MASK);
