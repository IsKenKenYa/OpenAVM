/* SPDX-License-Identifier: AGPL-3.0-only */
/* Interpreter-only debug peer. Exercise the AppOS service lookup from
 * binder/probe.rs or a separate one-FD transaction using the Binder UAPI. */
#include <drm/drm.h>
#include <drm/drm_fourcc.h>
#include <drm/drm_mode.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/android/binder.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <uchar.h>
#include <unistd.h>

enum { AREA = 16384, CLIENT_UID = 18001, MANAGER_UID = 18002, CHECK_SERVICE = 2 };
typedef struct binder_transaction_data Tx;

/* String16 includes its terminator and pads to a four-byte boundary. */
#define INTERFACE u"android.os.IServiceManager"
#define SERVICE u"openavm.test.lookup"
#define UNITS(s) (sizeof(s) / sizeof(char16_t))
static const struct {
    uint32_t header[3];
    uint32_t interface_length;
    char16_t interface_name[(UNITS(INTERFACE) + 1) & ~1u];
    uint32_t service_length;
    char16_t service[(UNITS(SERVICE) + 1) & ~1u];
} request = {
    {0x80000000u, UINT32_MAX, 0x53595354}, UNITS(INTERFACE) - 1, INTERFACE,
    UNITS(SERVICE) - 1, SERVICE
};

/* The object and the arguments following Binder command words are not
 * naturally aligned. Keep each encoded field at its exact wire offset. */
struct __attribute__((packed)) Reply {
    int32_t status;
    struct flat_binder_object object;
    int32_t stability;
};
struct __attribute__((packed)) Release {
    uint32_t command;
    binder_uintptr_t buffer;
};
struct __attribute__((packed)) Send {
    uint32_t command;
    Tx tx;
};
_Static_assert(sizeof(Tx) == 64 && sizeof(struct Send) == 68, "64-bit transaction");
_Static_assert(sizeof(struct Reply) == 32 && sizeof(struct Release) == 12, "wire format");
static const binder_size_t object_offset = offsetof(struct Reply, object);

#define CHECK(step, cond) do { if (!(cond)) { \
    dprintf(STDERR_FILENO, "OPENAVM_BINDER_PEER_FAIL %s errno=%d\n", step, errno); \
    return 1; \
} } while (0)

static int submit(int fd, const void *commands, size_t size) {
    struct binder_write_read io = {.write_size = size, .write_buffer = (uintptr_t)commands};
    return ioctl(fd, BINDER_WRITE_READ, &io) == 0 && io.write_consumed == size &&
           io.read_consumed == 0;
}

static int receive(int fd, const uint32_t *prefix, size_t size, Tx *tx) {
    uint8_t bytes[256];
    struct binder_write_read io = {.read_size = sizeof bytes, .read_buffer = (uintptr_t)bytes};
    if (ioctl(fd, BINDER_WRITE_READ, &io) || io.write_consumed ||
        io.read_consumed != size + sizeof *tx || memcmp(bytes, prefix, size)) return 0;
    memcpy(tx, bytes + size, sizeof *tx);
    return 1;
}

static int mapped(const void *area, binder_uintptr_t ptr, binder_size_t size) {
    return ptr >= (uintptr_t)area && size <= AREA && ptr - (uintptr_t)area <= AREA - size;
}

static int manager(int fd, const void *area, pid_t pid) {
    struct flat_binder_object context = {0};
    CHECK("context", ioctl(fd, BINDER_SET_CONTEXT_MGR_EXT, &context) == 0);
    const uint32_t enter = BC_ENTER_LOOPER;
    CHECK("enter", submit(fd, &enter, sizeof enter));
    const uint32_t prefix[] = {BR_NOOP, BR_TRANSACTION};
    Tx tx;
    CHECK("transaction", receive(fd, prefix, sizeof prefix, &tx));
    CHECK("sender", !tx.target.ptr && tx.code == CHECK_SERVICE &&
          tx.sender_pid == pid && tx.sender_euid == CLIENT_UID && !tx.offsets_size);
    CHECK("parcel", tx.data_size == sizeof request &&
          mapped(area, tx.data.ptr.buffer, tx.data_size) &&
          !memcmp((const void *)tx.data.ptr.buffer, &request, sizeof request));
    const struct Reply reply = {
        .object = {.hdr.type = BINDER_TYPE_BINDER, .binder = 0x1a00, .cookie = 0x1b00}
    };
    const struct {
        struct Release release;
        struct Send send;
    } commands = {
        .release = {BC_FREE_BUFFER, tx.data.ptr.buffer},
        .send = {BC_REPLY, {
            .data_size = sizeof reply, .offsets_size = sizeof object_offset,
            .data.ptr = {(uintptr_t)&reply, (uintptr_t)&object_offset}
        }}
    };
    CHECK("free-and-reply", submit(fd, &commands, sizeof commands));
    /* The broker services this final query only after the client arms its
     * death recipient, so the service really is still alive at registration. */
    struct binder_version version = {0};
    CHECK("lifetime", ioctl(fd, BINDER_VERSION, &version) == 0 &&
          version.protocol_version == BINDER_CURRENT_PROTOCOL_VERSION);
    return 0;
}

static int check_death(int fd, uint32_t handle, binder_uintptr_t buffer) {
    const binder_uintptr_t cookie = UINT64_C(0x50726f6265000001);
    const struct __attribute__((packed)) {
        uint32_t enter, acquire, handle, subscribe;
        struct binder_handle_cookie recipient;
        struct Release release;
    } watch = {
        BC_ENTER_LOOPER, BC_ACQUIRE, handle, BC_REQUEST_DEATH_NOTIFICATION,
        {handle, cookie}, {BC_FREE_BUFFER, buffer}
    };
    CHECK("subscribe", submit(fd, &watch, sizeof watch));
    uint32_t response[64];
    struct binder_write_read io = {.read_size = sizeof response, .read_buffer = (uintptr_t)response};
    CHECK("death", !ioctl(fd, BINDER_WRITE_READ, &io) && io.read_consumed == 16 &&
          response[0] == BR_NOOP && response[1] == BR_DEAD_BINDER &&
          !memcmp(&response[2], &cookie, sizeof cookie));
    const struct __attribute__((packed)) {
        struct Release done;
        struct Send stale;
    } ack = {
        {BC_DEAD_BINDER_DONE, cookie},
        {BC_TRANSACTION, {.target.handle = handle, .code = CHECK_SERVICE}}
    };
    io = (struct binder_write_read){
        .write_size = sizeof ack, .write_buffer = (uintptr_t)&ack,
        .read_size = sizeof response, .read_buffer = (uintptr_t)response,
    };
    CHECK("stale", !ioctl(fd, BINDER_WRITE_READ, &io) && io.write_consumed == sizeof ack &&
          io.read_consumed == 8 && response[0] == BR_NOOP && response[1] == BR_DEAD_REPLY);
    return 0;
}

static int client(int fd, const void *area) {
    const struct Send call = {BC_TRANSACTION, {
        .code = CHECK_SERVICE, .flags = TF_ACCEPT_FDS,
        .data_size = sizeof request, .data.ptr.buffer = (uintptr_t)&request
    }};
    CHECK("call", submit(fd, &call, sizeof call));
    const uint32_t prefix[] = {BR_NOOP, BR_TRANSACTION_COMPLETE, BR_REPLY};
    Tx tx;
    CHECK("reply", receive(fd, prefix, sizeof prefix, &tx));
    struct Reply reply;
    CHECK("metadata", tx.sender_pid == 0 && tx.sender_euid == MANAGER_UID &&
          tx.data_size == sizeof reply && tx.offsets_size == sizeof object_offset);
    CHECK("offsets", mapped(area, tx.data.ptr.offsets, tx.offsets_size) &&
          !memcmp((const void *)tx.data.ptr.offsets, &object_offset, sizeof object_offset));
    CHECK("buffer", mapped(area, tx.data.ptr.buffer, tx.data_size));
    memcpy(&reply, (const void *)tx.data.ptr.buffer, sizeof reply);
    CHECK("handle", !reply.status && reply.object.hdr.type == BINDER_TYPE_HANDLE &&
          reply.object.binder == 1 && !reply.object.cookie && !reply.stability);
    return check_death(fd, reply.object.handle, tx.data.ptr.buffer);
}

/* The buffer test uses its own code and layout, never a service lookup.
 * Match the 64x64 allocation behind minigbm's logical 4x4 linear image. */
enum { BUFFER_CALL = 0x47424644, SIDE = 4, PADDED = 64, PITCH = PADDED * 4,
       BUFFER_BYTES = PADDED * PITCH };
struct Layout { uint32_t width, height, format, pitch; };
static const struct Layout layout = {SIDE, SIDE, DRM_FORMAT_ABGR8888, PITCH};
struct BufferReply {
    struct Layout layout;
    struct binder_fd_object object;
};
static const binder_size_t fd_offset = offsetof(struct BufferReply, object);
_Static_assert(sizeof(struct Layout) == 16 && sizeof(struct BufferReply) == 40, "buffer parcel");

struct Buffer {
    int card, prime;
    uint32_t handle;
    void *view;
};

static int open_card(struct Buffer *b) {
    const char *path = "/dev/dri/card0";
    struct stat node, opened;
    CHECK("card-marker", !lstat(path, &node) && S_ISREG(node.st_mode) &&
          node.st_nlink == 1 && !node.st_size && (node.st_mode & 07777) == 0600);
    b->card = open(path, O_RDWR | O_CLOEXEC | O_NOFOLLOW);
    CHECK("card", b->card >= 3 && fcntl(b->card, F_GETFD) == FD_CLOEXEC &&
          !fstat(b->card, &opened) && opened.st_dev == node.st_dev &&
          opened.st_ino == node.st_ino && opened.st_mode == node.st_mode &&
          opened.st_nlink == 1 && !opened.st_size);
    char name[4];
    struct drm_version version = {.name = name, .name_len = sizeof name};
    CHECK("vkms", !ioctl(b->card, DRM_IOCTL_VERSION, &version) && version.version_major == 1 &&
          version.name_len == sizeof name && !memcmp(name, "vkms", sizeof name));
    return 0;
}

static int map_buffer(struct Buffer *b) {
    struct drm_mode_map_dumb map = {.handle = b->handle};
    CHECK("map-dumb", !ioctl(b->card, DRM_IOCTL_MODE_MAP_DUMB, &map) &&
          map.handle == b->handle && map.offset && map.offset <= INT64_MAX &&
          !(map.offset % 16384));
    b->view = mmap(NULL, BUFFER_BYTES, PROT_READ | PROT_WRITE, MAP_SHARED, b->card, map.offset);
    CHECK("shared-map", b->view != MAP_FAILED);
    return 0;
}

static int valid_prime(int fd) {
    struct stat st;
    return fd >= 3 && fcntl(fd, F_GETFD) == FD_CLOEXEC &&
           (fcntl(fd, F_GETFL) & O_ACCMODE) == O_RDWR &&
           !fstat(fd, &st) && S_ISREG(st.st_mode) && !st.st_nlink && st.st_size == BUFFER_BYTES;
}

/* Start from zeroed storage, then require each peer's distinct pattern.
 * Use volatile accesses across the broker rendezvous and check row padding. */
enum Phase { PRODUCE, TRANSFORM, VERIFY };
static int pixels(const struct Buffer *b, enum Phase phase) {
    volatile uint32_t *view = b->view;
    for (unsigned y = 0; y < SIDE; ++y) {
        for (unsigned x = 0; x < SIDE; ++x) {
            size_t i = y * (PITCH / 4) + x;
            uint32_t first = 0xff306090u | (x << 16) | (y << 8);
            uint32_t second = first ^ 0x00ffffffu;
            uint32_t expected = phase == PRODUCE ? 0 : phase == TRANSFORM ? first : second;
            if (view[i] != expected) return 0;
            if (phase != VERIFY) view[i] = phase == PRODUCE ? first : second;
        }
        if (view[y * (PITCH / 4) + SIDE]) return 0;
    }
    return 1;
}

static int buffer_manager(int fd, const void *area, pid_t pid, struct Buffer *b) {
    struct flat_binder_object context = {0};
    CHECK("context", !ioctl(fd, BINDER_SET_CONTEXT_MGR_EXT, &context));
    const uint32_t enter = BC_ENTER_LOOPER;
    CHECK("enter", submit(fd, &enter, sizeof enter));
    const uint32_t prefix[] = {BR_NOOP, BR_TRANSACTION};
    Tx tx;
    CHECK("buffer-call", receive(fd, prefix, sizeof prefix, &tx));
    CHECK("buffer-sender", !tx.target.ptr && !tx.cookie && tx.code == BUFFER_CALL &&
          tx.flags == TF_ACCEPT_FDS && tx.sender_pid == pid && tx.sender_euid == CLIENT_UID);
    CHECK("buffer-request", !tx.offsets_size && tx.data_size == sizeof layout &&
          mapped(area, tx.data.ptr.buffer, tx.data_size) &&
          !memcmp((const void *)tx.data.ptr.buffer, &layout, sizeof layout));

    struct drm_mode_create_dumb create = {.width = PADDED, .height = PADDED, .bpp = 32};
    CHECK("create", !ioctl(b->card, DRM_IOCTL_MODE_CREATE_DUMB, &create));
    b->handle = create.handle;
    CHECK("layout", b->handle && create.width == PADDED && create.height == PADDED &&
          create.bpp == 32 && !create.flags && create.pitch == PITCH && create.size == BUFFER_BYTES);
    if (map_buffer(b)) return 1;
    CHECK("produce", pixels(b, PRODUCE));
    struct drm_prime_handle exp = {.handle = b->handle, .flags = DRM_CLOEXEC | DRM_RDWR, .fd = -1};
    CHECK("export", !ioctl(b->card, DRM_IOCTL_PRIME_HANDLE_TO_FD, &exp));
    b->prime = exp.fd;
    CHECK("export-fd", exp.handle == b->handle && valid_prime(b->prime));
    const struct BufferReply reply = {
        .layout = layout, .object = {.hdr.type = BINDER_TYPE_FD, .fd = b->prime}
    };
    const struct {
        struct Release release;
        struct Send send;
    } commands = {
        .release = {BC_FREE_BUFFER, tx.data.ptr.buffer},
        .send = {BC_REPLY, {
            .data_size = sizeof reply, .offsets_size = sizeof fd_offset,
            .data.ptr = {(uintptr_t)&reply, (uintptr_t)&fd_offset}
        }}
    };
    CHECK("send-buffer", submit(fd, &commands, sizeof commands));
    /* The broker serves this query only after the client exits. */
    struct binder_version version = {0};
    CHECK("buffer-lifetime", !ioctl(fd, BINDER_VERSION, &version) &&
          version.protocol_version == BINDER_CURRENT_PROTOCOL_VERSION);
    CHECK("verify-client", pixels(b, VERIFY));
    return 0;
}

static int buffer_client(int fd, const void *area, struct Buffer *b) {
    const struct Send call = {BC_TRANSACTION, {
        .code = BUFFER_CALL, .flags = TF_ACCEPT_FDS,
        .data_size = sizeof layout, .data.ptr.buffer = (uintptr_t)&layout
    }};
    CHECK("request-buffer", submit(fd, &call, sizeof call));
    const uint32_t prefix[] = {BR_NOOP, BR_TRANSACTION_COMPLETE, BR_REPLY};
    Tx tx;
    CHECK("buffer-reply", receive(fd, prefix, sizeof prefix, &tx));
    struct BufferReply reply;
    CHECK("buffer-metadata", !tx.target.ptr && !tx.cookie && !tx.code && !tx.flags &&
          !tx.sender_pid && tx.sender_euid == MANAGER_UID &&
          tx.data_size == sizeof reply && tx.offsets_size == sizeof fd_offset);
    CHECK("buffer-offset", mapped(area, tx.data.ptr.buffer, sizeof reply + sizeof fd_offset) &&
          tx.data.ptr.offsets == tx.data.ptr.buffer + sizeof reply &&
          !memcmp((const void *)tx.data.ptr.offsets, &fd_offset, sizeof fd_offset));
    memcpy(&reply, (const void *)tx.data.ptr.buffer, sizeof reply);
    CHECK("buffer-object", !memcmp(&reply.layout, &layout, sizeof layout) &&
          reply.object.hdr.type == BINDER_TYPE_FD && !reply.object.pad_flags &&
          !reply.object.cookie && reply.object.pad_binder == reply.object.fd &&
          reply.object.fd <= INT_MAX && reply.object.fd != (unsigned)b->card &&
          reply.object.fd != (unsigned)fd);
    b->prime = (int)reply.object.fd;
    CHECK("received-fd", valid_prime(b->prime));
    struct drm_prime_handle imp = {.fd = b->prime};
    CHECK("import", !ioctl(b->card, DRM_IOCTL_PRIME_FD_TO_HANDLE, &imp));
    b->handle = imp.handle;
    CHECK("import-handle", b->handle && imp.fd == b->prime && !imp.flags);
    /* The imported handle must outlive the received descriptor. */
    int prime = b->prime;
    b->prime = -1;
    CHECK("close-received", !close(prime));
    if (map_buffer(b)) return 1;
    CHECK("verify-manager", pixels(b, TRANSFORM));
    const struct Release release = {BC_FREE_BUFFER, tx.data.ptr.buffer};
    CHECK("free-reply", submit(fd, &release, sizeof release));
    return 0;
}

static int buffer_peer(int fd, const void *area, pid_t pid) {
    struct Buffer b = {.card = -1, .prime = -1, .view = MAP_FAILED};
    int result = open_card(&b);
    if (!result) result = pid ? buffer_manager(fd, area, pid, &b) : buffer_client(fd, area, &b);
    int failed = 0;
    if (b.view != MAP_FAILED && munmap(b.view, BUFFER_BYTES)) failed = 1;
    if (b.prime >= 0 && close(b.prime)) failed = 1;
    if (b.handle) {
        struct drm_mode_destroy_dumb destroy = {.handle = b.handle};
        struct drm_gem_close gem = {.handle = b.handle};
        if (pid ? ioctl(b.card, DRM_IOCTL_MODE_DESTROY_DUMB, &destroy) :
                  ioctl(b.card, DRM_IOCTL_GEM_CLOSE, &gem)) failed = 1;
    }
    if (b.card >= 0 && close(b.card)) failed = 1;
    CHECK("buffer-cleanup", !failed);
    return result;
}

int main(int argc, char **argv) {
    pid_t pid = 0;
    int buffer = argc >= 2 && (!strcmp(argv[1], "buffer-manager") ||
                               !strcmp(argv[1], "buffer-client"));
    if (argc == 3 && !strcmp(argv[1], buffer ? "buffer-manager" : "manager")) {
        char *end;
        long value = strtol(argv[2], &end, 10);
        CHECK("client-pid", !*end && value > 0 && value <= INT_MAX && value != getpid());
        pid = (pid_t)value;
    } else {
        CHECK("role", argc == 2 && !strcmp(argv[1], buffer ? "buffer-client" : "client"));
    }
    /* Never open a host Binder device, including on a privileged host. */
    struct stat node, opened;
    CHECK("guest-only", geteuid() == (pid ? MANAGER_UID : CLIENT_UID) &&
          !lstat("/dev/binder", &node) && S_ISREG(node.st_mode) &&
          !node.st_size && node.st_nlink == 1);
    int fd = open("/dev/binder", O_RDWR | O_CLOEXEC);
    CHECK("open", fd >= 0);
    void *area = MAP_FAILED;
    if (!fstat(fd, &opened) && S_ISREG(opened.st_mode) && !opened.st_size &&
        opened.st_dev == node.st_dev && opened.st_ino == node.st_ino) {
        area = mmap(NULL, AREA, PROT_READ, MAP_PRIVATE | MAP_NORESERVE, fd, 0);
    }
    if (area == MAP_FAILED) {
        int err = errno;
        if (close(fd)) perror("OpenAVM Binder peer close");
        errno = err;
        CHECK("mapping", 0);
    }
    /* A shared receive area must stay read-only after mmap as well. */
    CHECK("read-only", mprotect(area, AREA, PROT_READ | PROT_WRITE) < 0 && errno == EACCES);
    int result = buffer ? buffer_peer(fd, area, pid) :
                 pid ? manager(fd, area, pid) : client(fd, area);
    int unmapped = munmap(area, AREA);
    int closed = close(fd);
    CHECK("cleanup", !unmapped && !closed);
    return result;
}
