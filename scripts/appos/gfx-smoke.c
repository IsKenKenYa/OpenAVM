// SPDX-License-Identifier: AGPL-3.0-only
// Private debug APK only. Run from the app's data directory with the VM stopped.
// Host ABI and sample fixture adapted from Apache-2.0 AppOS 534fd482,
// gfx/entry/appos_gfx.cpp and loader/tests/cases/m3_06_backend.c.
#define _GNU_SOURCE
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <media/NdkImageReader.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/random.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

enum { W = 480, H = 800 };
struct appos_gfx_host {
    const char *socket_name;
    ANativeWindow *window;
    int width, height;
    int (*readback)(void *, const int32_t *, int, uint32_t *);
    void *cookie;
    int density;
    int (*gesture)(void *, const int32_t *, int);
};
static int (*start)(const struct appos_gfx_host *);
static int (*set_window)(ANativeWindow *);
static int (*status)(char *, size_t);
static volatile sig_atomic_t child;

static void timeout(int sig) {
    if (child > 0) kill(child, SIGKILL);
    _exit(sig == SIGALRM ? 124 : 128 + sig);
}

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

// Only a pinned probe. Never invoke init, bind to an existing VM or inherit network flags.
static int launch(char *exec, char *loader, char *env_host) {
    char *args[] = {exec, loader, "@boot", "/vendor/bin/hw/m3_06_probe", NULL};
    char *env[] = {"PATH=/system/bin", "APPOS_GUEST_DIR=no_backup/appos-guest",
                   "APPOS_EXPECT_BUILD=DP11.261030.003", env_host,
                   "LD_LIBRARY_PATH=/system/lib64/bootstrap:/vendor/lib64/egl:/vendor/lib64:/system/lib64", NULL};
    int p[2];
    if (pipe2(p, O_CLOEXEC)) return -errno;
    pid_t pid;
    posix_spawn_file_actions_t actions;
    int rc = posix_spawn_file_actions_init(&actions);
    if (!rc) {
        rc = posix_spawn_file_actions_adddup2(&actions, p[1], STDOUT_FILENO);
        if (!rc) rc = posix_spawn_file_actions_adddup2(&actions, p[1], STDERR_FILENO);
        if (!rc) rc = posix_spawn(&pid, exec, &actions, NULL, args, env);
        posix_spawn_file_actions_destroy(&actions);
    }
    close(p[1]);
    if (rc) { close(p[0]); return -rc; }
    child = pid;
    return p[0];
}

// AImageReader owns the window. gfxstream acquires its own reference.
static int surface(AImageReader **reader, ANativeWindow **window) {
    int rc = AImageReader_new(W, H, AIMAGE_FORMAT_RGBA_8888, 3, reader);
    return rc ? rc : AImageReader_getWindow(*reader, window);
}

// Only inspect six fixed points of this synthetic frame. No full-frame CPU copy.
static int sample(AImage *image) {
    static const int xy[][2] = {{120,200},{360,200},{120,520},{360,520},{240,740},{60,780}};
    static const uint8_t rgb[][3] = {{230,40,40},{40,200,60},{230,40,40},{40,200,60},{32,64,191},{32,64,191}};
    AHardwareBuffer *buf = NULL;
    int rc = AImage_getHardwareBuffer(image, &buf);
    if (rc || !buf) return -1;
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(buf, &desc);
    printf("surface %ux%u format=%u stride=%u\n", desc.width, desc.height, desc.format, desc.stride);
    if (desc.width != W || desc.height != H || desc.stride < W ||
        (desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM &&
         desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM)) return -1;
    void *map = NULL;
    rc = AHardwareBuffer_lock(buf, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, NULL, &map);
    if (rc) { printf("lock error=%d\n", rc); return -1; }
    int ok = 1;
    for (int i = 0; i < 6; i++) {
        const uint8_t *p = (const uint8_t *)map + 4 * ((size_t)xy[i][1] * desc.stride + xy[i][0]);
        printf(" %02x%02x%02x", p[0], p[1], p[2]);
        for (int j = 0; j < 3; j++) if (abs(p[j] - rgb[i][j]) > 4) ok = 0;
    }
    printf(" match=%d\n", ok);
    return AHardwareBuffer_unlock(buf, NULL) ? -1 : ok;
}

static int frame(AImageReader *reader) {
    int64_t deadline = now_ms() + 3000;
    do {
        AImage *image = NULL;
        int rc = AImageReader_acquireLatestImage(reader, &image);
        if (rc == AMEDIA_OK && image) {
            int match = sample(image);
            AImage_delete(image);
            if (match) return match == 1;
        } else if (rc != AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE) {
            printf("acquire error=%d\n", rc);
            break;
        }
        usleep(50000);
    } while (now_ms() < deadline);
    return 0;
}

// Keep boot diagnostics in memory only. Never echo the address_space address or raw stderr.
static int observe(int fd) {
    static char logbuf[1 << 20];
    size_t used = 0;
    int64_t deadline = now_ms() + 20000;
    while (used < sizeof(logbuf) - 1 && now_ms() < deadline) {
        struct pollfd ready = {fd, POLLIN, 0};
        int n = poll(&ready, 1, 100);
        if (!n || (n < 0 && errno == EINTR)) continue;
        if (n < 0) break;
        ssize_t got = read(fd, logbuf + used, sizeof(logbuf) - 1 - used);
        if (got < 0 && errno == EINTR) continue;
        if (got <= 0) break;
        char *tail = logbuf + (used > 32 ? used - 32 : 0);
        used += got;
        logbuf[used] = 0;
        if (strstr(tail, "m306 probe done frames=1\n") || strstr(tail, "m306 probe done frames=0\n")) break;
    }
    int dma = 0, fence = 0, present = 0, posted = 0, done = 0;
    int fatal = strstr(logbuf, "CANNOT LINK") || strstr(logbuf, "FATAL");
    char *save = NULL;
    for (char *s = strtok_r(logbuf, "\n", &save); s; s = strtok_r(NULL, "\n", &save)) {
        if (strncmp(s, "m306 ", 5)) continue;
        if (!strncmp(s, "m306 dma cb=", 12)) {
            dma = strstr(s, " updated=0 read=0 match=1") != NULL;
            printf("m306 dma match=%d\n", dma);
            continue;
        }
        printf("%.256s\n", s);
        fence |= strstr(s, "native_fence fd=1 signaled=1") != NULL;
        present |= strstr(s, "swap queued=1 fence=1 signaled=1") != NULL;
        posted |= strstr(s, "posted cb=") && strstr(s, " result=0");
        done |= !strcmp(s, "m306 probe done frames=1");
    }
    printf("probe dma=%d fence=%d present=%d posted=%d done=%d fatal=%d\n", dma, fence, present, posted, done, fatal);
    return dma && fence && present && posted && done && !fatal;
}

static int report(const char *stage) {
    char json[4096];
    int n = status(json, sizeof(json));
    if (n <= 0 || (size_t)n >= sizeof(json)) return 0;
    printf("%s %s\n", stage, json);
    return strstr(json, "\"renderer\":true") && strstr(json, "\"has_gl\":true") &&
           strstr(json, "\"subwindow\":true") && strstr(json, "\"posted\":true");
}

int main(int argc, char **argv) {
    (void)argv;
    setvbuf(stdout, NULL, _IOLBF, 0);
    if (argc != 1 || getuid() < 10000 || sysconf(_SC_PAGESIZE) != 4096 ||
        access("no_backup/appos-guest/store.current", R_OK) ||
        access("cache/openavm-gfxstream-17174557/m3_06_probe", R_OK)) {
        puts("Requires app UID, 4 KiB pages, prepared DP11 store and graphics test bundle");
        return 2;
    }
    signal(SIGPIPE, SIG_IGN);
    signal(SIGINT, timeout); signal(SIGTERM, timeout); signal(SIGHUP, timeout);
    signal(SIGALRM, timeout); alarm(35);
    char dir[PATH_MAX], backend[PATH_MAX], exec[PATH_MAX], loader[PATH_MAX];
    ssize_t len = readlink("/proc/self/exe", dir, sizeof(dir) - 1);
    if (len <= 0 || (size_t)len >= sizeof(dir) - 40) return 2;
    dir[len] = 0;
    char *slash = strrchr(dir, '/');
    if (!slash) return 2;
    *slash = 0;
    snprintf(backend, sizeof(backend), "%s/libgfxstream_backend.so", dir);
    snprintf(exec, sizeof(exec), "%s/libapposexec.so", dir);
    snprintf(loader, sizeof(loader), "%s/libapposloader.so", dir);
    void *lib = dlopen(backend, RTLD_NOW | RTLD_LOCAL);
    if (!lib) { printf("backend: %s\n", dlerror()); return 3; }
    start = dlsym(lib, "appos_gfx_start");
    set_window = dlsym(lib, "appos_gfx_set_window");
    status = dlsym(lib, "appos_gfx_status");
    if (!start || !status || !set_window) { puts("backend missing AppOS entry points"); return 3; }
    uint8_t nonce[16];
    if (getrandom(nonce, sizeof(nonce), 0) != sizeof(nonce)) return 3;
    char env_host[] = "APPOS_GFX_HOST=openavm.gfxprobe.00000000000000000000000000000000";
    for (size_t i = 0; i < sizeof(nonce); ++i)
        snprintf(env_host + sizeof(env_host) - 33 + 2 * i, 3, "%02x", nonce[i]);
    AImageReader *first = NULL, *next = NULL;
    struct appos_gfx_host host = {.socket_name = strchr(env_host, '=') + 1, .width = W, .height = H, .density = 240};
    int rc = surface(&first, &host.window);
    if (!rc) rc = start(&host);
    if (rc) { printf("surface/start error=%d\n", rc); _exit(4); }
    int fd = launch(exec, loader, env_host);
    if (fd < 0) { printf("spawn error=%d\n", fd); _exit(5); }
    int probe = observe(fd);
    int renderer = report("backend");
    int first_ok = frame(first), rebound = 0;
    if (first_ok) {
        ANativeWindow *replacement = NULL;
        rc = surface(&next, &replacement);
        if (!rc) rc = set_window(replacement);
        if (!rc) rebound = frame(next);
        else printf("rebind error=%d\n", rc);
    }
    // Upstream deliberately retains the frame for 600 s. End only our own unreaped child.
    pid_t pid = child;
    kill(pid, SIGKILL);
    child = 0;
    int w = 0;
    pid_t reaped;
    do reaped = waitpid(pid, &w, 0); while (reaped < 0 && errno == EINTR);
    close(fd);
    usleep(300000);
    report("after");
    printf("smoke probe=%d renderer=%d frame=%d rebind=%d reaped=%d status=%d\n",
           probe, renderer, first_ok, rebound, reaped == pid, w);
    if (next) AImageReader_delete(next);
    AImageReader_delete(first);
    // No appos_gfx_stop API. End the dedicated process without dlclose on active workers.
    _exit(probe && renderer && first_ok && rebound && reaped == pid ? 0 : 6);
}
