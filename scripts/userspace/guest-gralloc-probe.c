/* SPDX-License-Identifier: AGPL-3.0-only */
/* Guest only. The pinned Cuttlefish library exposes upstream minigbm's
 * drv.h C interface (android-vts-17.0_r1), not a general Android NDK ABI.
 * Two independent DRM opens in one process, no Android Binder or display. */
#include <dlfcn.h>
#include <drm/drm.h>
#include <drm/drm_fourcc.h>
#include <fcntl.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

enum { SIDE = 4, PLANES = 4, MAP_READ_WRITE = 3 };
static const uint64_t cpu_usage = (1ull << 9) | (1ull << 11);  /* SW_READ_OFTEN | SW_WRITE_OFTEN */
struct driver;
struct backend;
struct bo;
union bo_handle { void *ptr; uint32_t u32; uint64_t u64; };
struct mapping;
struct rectangle { uint32_t x, y, width, height; };
struct drv_import_fd_data {
    int fds[PLANES];
    uint32_t strides[PLANES], offsets[PLANES];
    uint64_t format_modifier;
    uint32_t width, height, format, tiling;
    uint64_t use_flags;
};
_Static_assert(sizeof(struct drv_import_fd_data) == 80 &&
               offsetof(struct drv_import_fd_data, width) == 56, "LP64 minigbm import ABI");

struct api {
    struct driver *(*create)(int, const struct backend *);
    void (*destroy)(struct driver *);
    const char *(*get_name)(struct driver *);
    struct bo *(*bo_create)(struct driver *, uint32_t, uint32_t, uint32_t, uint64_t);
    struct bo *(*bo_import)(struct driver *, struct drv_import_fd_data *);
    void (*bo_destroy)(struct bo *);
    size_t (*bo_get_num_planes)(struct bo *);
    uint32_t (*bo_get_plane_stride)(struct bo *, size_t);
    uint32_t (*bo_get_plane_offset)(struct bo *, size_t);
    union bo_handle (*bo_get_plane_handle)(struct bo *, size_t);
    size_t (*bo_get_total_size)(struct bo *);
    int (*bo_get_plane_fd)(struct bo *, size_t);
    void *(*bo_map)(struct bo *, const struct rectangle *, uint32_t, struct mapping **, size_t);
    int (*bo_unmap)(struct bo *, struct mapping *);
};

static int resolve(struct api *api, void *lib) {
#define LOAD(name) do { api->name = dlsym(lib, "drv_" #name); if (!api->name) return 0; } while (0)
    LOAD(create);
    LOAD(destroy);
    LOAD(get_name);
    LOAD(bo_create);
    LOAD(bo_import);
    LOAD(bo_destroy);
    LOAD(bo_get_num_planes);
    LOAD(bo_get_plane_stride);
    LOAD(bo_get_plane_offset);
    LOAD(bo_get_plane_handle);
    LOAD(bo_get_total_size);
    LOAD(bo_get_plane_fd);
    LOAD(bo_map);
    LOAD(bo_unmap);
#undef LOAD
    return 1;
}

struct endpoint {
    int card;
    struct driver *driver;
    struct bo *bo;
    int prime;
    struct mapping *mapping;
    volatile uint32_t *pixels;
};

static int release(const struct api *api, struct endpoint *ep) {
    int ok = 1;
    if (ep->mapping && api->bo_unmap(ep->bo, ep->mapping)) ok = 0;
    if (ep->prime >= 0 && close(ep->prime)) ok = 0;
    if (ep->bo) api->bo_destroy(ep->bo);
    if (ep->driver) api->destroy(ep->driver);
    if (ep->card >= 0 && close(ep->card)) ok = 0;
    return ok;
}

/* Exercise UAPI rejection on the second open before its first import.
 * A numerical GEM handle alone must not transfer a buffer between opens. */
static int isolated(int fd, uint32_t foreign) {
    struct drm_mode_map_dumb map = {.handle = foreign};
    struct drm_prime_handle exp = {.handle = foreign, .flags = DRM_CLOEXEC | DRM_RDWR, .fd = -1};
    struct drm_prime_handle imp = {.fd = fd};
    if (!foreign || ioctl(fd, DRM_IOCTL_MODE_MAP_DUMB, &map) >= 0) return 0;
    if (ioctl(fd, DRM_IOCTL_PRIME_HANDLE_TO_FD, &exp) >= 0) {
        if (exp.fd >= 0) close(exp.fd);
        return 0;
    }
    if (ioctl(fd, DRM_IOCTL_PRIME_FD_TO_HANDLE, &imp) >= 0) return 0;
    struct drm_mode_create_dumb invalid = {.width = UINT32_MAX, .height = SIDE, .bpp = 32};
    if (ioctl(fd, DRM_IOCTL_MODE_CREATE_DUMB, &invalid) >= 0) return 0;
    invalid.width = 0;
    return ioctl(fd, DRM_IOCTL_MODE_CREATE_DUMB, &invalid) < 0;
}

static const char *prepare(const struct api *api, struct endpoint *ep, struct drv_import_fd_data *data,
                           uint32_t foreign) {
    ep->card = open("/dev/dri/card0", O_RDWR | O_CLOEXEC | O_NOFOLLOW);
    if (ep->card < 0) return "open";
    /* No forced backend. Require the library to select vkms via drmGetVersion. */
    ep->driver = api->create(ep->card, NULL);
    if (!ep->driver) return "driver";
    const char *name = api->get_name(ep->driver);
    if (!name || strcmp(name, "vkms")) return "backend";
    if (data && !isolated(ep->card, foreign)) return "import";
    ep->bo = data ? api->bo_import(ep->driver, data) :
                    api->bo_create(ep->driver, SIDE, SIDE, DRM_FORMAT_ABGR8888, cpu_usage);
    if (!ep->bo) return data ? "import" : "create";
    if (api->bo_get_num_planes(ep->bo) != 1 || api->bo_get_plane_offset(ep->bo, 0) != 0)
        return "layout";
    const uint32_t stride = api->bo_get_plane_stride(ep->bo, 0);
    const size_t bytes = api->bo_get_total_size(ep->bo);
    if (stride < SIDE * 4 || stride > 4096 || stride % 4 ||
        bytes < stride * SIDE || bytes > 65536 || (data && data->strides[0] != stride))
        return "layout";
    ep->prime = api->bo_get_plane_fd(ep->bo, 0);
    if (ep->prime < 0) return data ? "reexport" : "export";
    const struct rectangle rect = {0, 0, SIDE, SIDE};
    ep->pixels = api->bo_map(ep->bo, &rect, MAP_READ_WRITE, &ep->mapping, 0);
    if (!ep->pixels || ep->pixels == MAP_FAILED || !ep->mapping) return "map";
    return NULL;
}

static const char *exercise(const struct api *api, struct endpoint *a, struct endpoint *b) {
    const char *failure = prepare(api, a, NULL, 0);
    if (failure) return failure;
    const uint32_t stride = api->bo_get_plane_stride(a->bo, 0);
    struct drv_import_fd_data data = {
        .fds = {a->prime, -1, -1, -1}, .strides = {stride},
        .width = SIDE, .height = SIDE, .format = DRM_FORMAT_ABGR8888, .use_flags = cpu_usage,
    };
    failure = prepare(api, b, &data, api->bo_get_plane_handle(a->bo, 0).u32);
    if (failure) return failure;
    if (a->card == b->card || a->prime == b->prime || a->pixels == b->pixels) return "import";
    const size_t length = SIDE * stride;
    void *view = mmap(NULL, length, PROT_READ | PROT_WRITE, MAP_SHARED, b->prime, 0);
    if (view == MAP_FAILED) return "map";
    volatile uint32_t *shared = view;
    /* Distinct patterns detect stale pages and incorrect pitch in either view. */
    int matches = 1;
    for (unsigned y = 0; y < SIDE; ++y) {
        for (unsigned x = 0; x < SIDE; ++x) {
            size_t i = y * (stride / 4) + x;
            uint32_t color = 0xff004080u | (x << 16) | (y << 8);
            a->pixels[i] = color;
            matches &= b->pixels[i] == color && shared[i] == color;
            shared[i] = color ^ 0x00ffffffu;
            matches &= a->pixels[i] == (color ^ 0x00ffffffu) && b->pixels[i] == (color ^ 0x00ffffffu);
        }
    }
    if (munmap(view, length)) return "cleanup";
    return matches ? "ok" : "mismatch";
}

int main(void) {
    void *lib = dlopen("libminigbm_gralloc.so", RTLD_NOW | RTLD_LOCAL);
    const char *result = "load";
    if (lib) {
        struct api api;
        result = "abi";
        if (resolve(&api, lib)) {
            struct endpoint a = {.card = -1, .prime = -1}, b = {.card = -1, .prime = -1};
            result = exercise(&api, &a, &b);
            int released = release(&api, &b);
            if (!release(&api, &a) || !released) result = "cleanup";
        }
        if (dlclose(lib)) result = "cleanup";
    }
    if (printf("OPENAVM_GRALLOC_V1 result=%s\n", result) < 0) return EXIT_FAILURE;
    return fflush(stdout) ? EXIT_FAILURE : EXIT_SUCCESS;
}
