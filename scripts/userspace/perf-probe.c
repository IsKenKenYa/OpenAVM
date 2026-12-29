/* SPDX-License-Identifier: AGPL-3.0-only */
/* Identical ARM64 code on the host and under the Guest interpreter. Only
 * the scalar filter is timed. This measures neither boot nor frame rate. */
#include <inttypes.h>
#include <stdint.h>
#include <stdio.h>
#include <time.h>

enum { WIDTH = 512, HEIGHT = 384, PASSES = 12, SAMPLES = 5 };
typedef uint8_t Frame[HEIGHT][WIDTH];
static Frame pixels[2];

static void reset_input(void) {
    for (unsigned y = 0; y < HEIGHT; ++y) {
        for (unsigned x = 0; x < WIDTH; ++x) {
            uint8_t v = (uint8_t)(19 * x + 31 * y + x * y + (x ^ y));
            pixels[0][y][x] = pixels[1][y][x] = v;
        }
    }
}

/* Fixed edges, 3x3 binomial Gaussian kernel, round to nearest. */
static void filter(const uint8_t src[restrict HEIGHT][WIDTH],
                   uint8_t dst[restrict HEIGHT][WIDTH]) {
    for (int y = 1; y < HEIGHT - 1; ++y) {
        const uint8_t *a = src[y - 1], *b = src[y], *c = src[y + 1];
        for (int x = 1; x < WIDTH - 1; ++x) {
            int top = a[x - 1] + 2 * a[x] + a[x + 1];
            int mid = b[x - 1] + 2 * b[x] + b[x + 1];
            int bot = c[x - 1] + 2 * c[x] + c[x + 1];
            dst[y][x] = (uint8_t)((top + 2 * mid + bot + 8) >> 4);
        }
    }
}

static uint64_t checksum(const uint8_t frame[HEIGHT][WIDTH]) {
    uint64_t sum = 0;
    for (unsigned y = 0; y < HEIGHT; ++y)
        for (unsigned x = 0; x < WIDTH; ++x)
            sum += (y * WIDTH + x + 1) * frame[y][x];
    return sum;
}

static int64_t now_ns(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t)) return -1;
    return (int64_t)t.tv_sec * INT64_C(1000000000) + t.tv_nsec;
}

int main(void) {
    int64_t times[SAMPLES];
    uint64_t sum = 0;
    for (int sample = -1; sample < SAMPLES; ++sample) {
        reset_input();
        int64_t start = now_ns();
        /* Keep the memory work entirely between the two clock reads. */
        __asm__ volatile ("" ::: "memory");
        for (int pass = 0; pass < PASSES; ++pass)
            filter(pixels[pass & 1], pixels[(pass + 1) & 1]);
        __asm__ volatile ("" ::: "memory");
        int64_t end = now_ns();
        if (start < 0 || end <= start) {
            fputs("OPENAVM_PERF_FAIL clock\n", stderr);
            return 1;
        }
        sum = checksum(pixels[PASSES & 1]);
        if (sum != UINT64_C(2446537997223)) {
            fprintf(stderr, "OPENAVM_PERF_FAIL checksum=%" PRIu64 "\n", sum);
            return 1;
        }
        if (sample >= 0) times[sample] = end - start;
    }
    if (printf("OPENAVM_PERF_V1 checksum=%" PRIu64 " ns=%" PRId64 ",%" PRId64
               ",%" PRId64 ",%" PRId64 ",%" PRId64 "\n",
               sum, times[0], times[1], times[2], times[3], times[4]) < 0) return 1;
    return fflush(stdout) == 0 ? 0 : 1;
}
