// SPDX-License-Identifier: AGPL-3.0-only
// Host-side checks for the shared-AHardwareBuffer readback helpers and the
// CPU-usage metadata / AHB fallback / deferred-layout key policies.
// Build with the patched gfxstream include path:
//   clang++ -std=c++17 -Wall -Wextra -Werror -I <patched-gfxstream>/host/common/include \
//       scripts/appos/ahb-read-test.cpp -o /tmp/ahb-read-test && /tmp/ahb-read-test
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

#include "gfxstream/host/ahb_read.h"

namespace {
int checks = 0;
int failures = 0;
void check(bool value, const char* what) {
    ++checks;
    if (!value) {
        ++failures;
        std::fprintf(stderr, "FAIL: %s\n", what);
    }
}
}  // namespace

int main() {
    using namespace gfxstream::host::ahb;
    constexpr uint32_t kRgba = 10;
    constexpr uint32_t kRgb565 = 12;

    check(CpuReadUsage(0x100 | 0x3 | 0x30) == 3, "CPU_READ_OFTEN maps to 3");
    check(CpuReadUsage(0x100 | 0x2) == 2, "CPU_READ_RARELY maps to 2");
    check(CpuReadUsage(0x100 | 0x30) == 0, "CPU write-only stays GPU-only");
    check(CpuReadUsage(0) == 0, "GPU-only stays GPU-only");
    uint64_t parsed = 0;
    const uint64_t usage = 0x100 | 0x3 | 0x30;
    check(ParseColorBufferUsageMetadata(kColorBufferUsageKey, &usage, sizeof(usage), &parsed) &&
              parsed == usage,
          "usage metadata parses");
    check(!ParseColorBufferUsageMetadata("process_name", &usage, sizeof(usage), &parsed),
          "other metadata keys are ignored");
    check(!ParseColorBufferUsageMetadata(kColorBufferUsageKey, &usage, sizeof(uint32_t), &parsed),
          "short metadata is rejected");
    check(!ParseColorBufferUsageMetadata(kColorBufferUsageKey, nullptr, sizeof(usage), &parsed),
          "null metadata is rejected");

    // openavm.cb_usage is one-shot thread-local metadata consumed before
    // rcCreateColorBufferDMA; malformed updates and failures must not leak.
    {
        PendingColorBufferUsage pending;
        const uint64_t cpuUsage = 0x100 | 0x3 | 0x30;
        check(pending.OnMetadata(kColorBufferUsageKey, &cpuUsage, sizeof(cpuUsage)),
              "cb_usage metadata is consumed");
        check(pending.Peek() == cpuUsage, "cb_usage is stored in the pending slot");
        check(pending.Take() == cpuUsage, "Take returns the pending usage");
        check(pending.Peek() == 0 && pending.Take() == 0, "Take clears the pending slot");
        check(!pending.OnMetadata("process_name", &cpuUsage, sizeof(cpuUsage)),
              "other metadata keys are not consumed");
        check(pending.Peek() == 0, "other metadata leaves the slot untouched");

        check(pending.OnMetadata(kColorBufferUsageKey, &cpuUsage, sizeof(cpuUsage)) &&
                  !pending.OnMetadata("process_name", &cpuUsage, sizeof(cpuUsage)),
              "unrelated metadata after cb_usage is ignored");
        check(pending.Peek() == cpuUsage, "unrelated metadata keeps pending cb_usage");

        check(pending.OnMetadata(kColorBufferUsageKey, &cpuUsage, sizeof(uint32_t)),
              "malformed cb_usage metadata is consumed");
        check(pending.Peek() == 0, "malformed cb_usage clears stale usage");
        pending.OnMetadata(kColorBufferUsageKey, &cpuUsage, sizeof(cpuUsage));
        check(pending.OnMetadata(kColorBufferUsageKey, nullptr, sizeof(cpuUsage)),
              "null cb_usage payload is consumed");
        check(pending.Peek() == 0, "null cb_usage payload clears stale usage");
        pending.OnMetadata(kColorBufferUsageKey, &cpuUsage, sizeof(cpuUsage));
        check(!pending.OnMetadata(nullptr, &cpuUsage, sizeof(cpuUsage)),
              "null metadata key is ignored");
        check(pending.Peek() == cpuUsage, "null metadata key keeps pending usage");
        pending.Clear();
        check(pending.Peek() == 0, "Clear drops pending usage");

        // Simulate a failed ColorBuffer creation after metadata was published.
        pending.OnMetadata(kColorBufferUsageKey, &cpuUsage, sizeof(cpuUsage));
        const uint64_t attemptUsage = pending.Take();
        const bool creationSucceeded = false;
        check(attemptUsage == cpuUsage && !creationSucceeded,
              "Take happens before the fallible ColorBuffer creation");
        check(pending.Take() == 0, "failed ColorBuffer creation does not leak usage");
        // A following GPU-only ColorBuffer starts clean.
        check(CpuReadUsage(pending.Take()) == 0, "next ColorBuffer sees GPU-only usage");
        pending.OnMetadata(kColorBufferUsageKey, &cpuUsage, sizeof(cpuUsage));
        check(CpuReadUsage(pending.Take()) == 3, "next CPU-readable ColorBuffer gets its usage");
        check(pending.Take() == 0, "usage does not repeat for a second ColorBuffer");
    }

    // Deferred-layout pool keys include the guest CPU read bits. A GPU-only
    // probe never matches a CPU-readable lookup; stash key derives from the
    // actual AHB usage.
    {
        constexpr uint64_t kBaseUsage = 0x100 | 0x200;
        const AhbShapeKeyParts gpuKey = MakeAhbShapeKeyParts(630, 1400, 1, kBaseUsage, 0);
        const AhbShapeKeyParts cpuKey = MakeAhbShapeKeyParts(630, 1400, 1, kBaseUsage, 3);
        check(!(gpuKey == cpuKey), "CPU_READ changes the AHB shape key");
        check(cpuKey.usage == (kBaseUsage | 3), "CPU_READ bits are part of the shape key");
        check(MakeAhbShapeKeyParts(630, 1400, 1, kBaseUsage, 0x30 | 3) == cpuKey,
              "non-CPU usage bits do not change the shape key");
        check(!(MakeAhbShapeKeyParts(630, 1400, 1, kBaseUsage, 2) == cpuKey),
              "CPU_READ_OFTEN and CPU_READ_RARELY keys differ");
        check(!(MakeAhbShapeKeyParts(631, 1400, 1, kBaseUsage, 3) == cpuKey),
              "shape key includes width");
        check(!(MakeAhbShapeKeyParts(630, 1400, kRgb565, kBaseUsage, 3) == cpuKey),
              "shape key includes AHB format");
        const uint64_t stashAhbUsage = kBaseUsage | 3;
        const AhbShapeKeyParts stashKey = MakeAhbShapeKeyParts(
            630, 1400, 1, kBaseUsage, CpuReadUsage(stashAhbUsage));
        check(stashKey == cpuKey, "stash key from actual AHB usage matches CPU lookup");
        const AhbShapeKeyParts gpuProbeStash = MakeAhbShapeKeyParts(
            630, 1400, 1, kBaseUsage, CpuReadUsage(kBaseUsage));
        check(gpuProbeStash == gpuKey, "GPU-only probe stash matches GPU-only lookup");
        check(!(gpuProbeStash == cpuKey), "GPU-only probe never matches CPU-readable lookup");
        check(ShouldAdoptPendingGpuOnlyProbe(0), "GPU-only ColorBuffer may adopt a probe");
        check(!ShouldAdoptPendingGpuOnlyProbe(2), "CPU_READ_RARELY skips the GPU-only probe");
        check(!ShouldAdoptPendingGpuOnlyProbe(3), "CPU_READ_OFTEN skips the GPU-only probe");
    }

    // AHB import fallback order: requested CPU usage -> GPU-only AHB ->
    // original non-AHB export path. This covers both RGBA8888 and RGB565
    // allocations because the policy depends only on the CPU read bits.
    {
        std::vector<uint64_t> calls;
        auto outcome = TryAhbWithFallback(3, [&](uint64_t u) {
            calls.push_back(u);
            return true;
        });
        check(outcome.imported && outcome.usage == 3 && !outcome.usedGpuOnlyFallback &&
                  !outcome.usedNonAhbFallback,
              "requested CPU-readable AHB succeeds on first attempt");
        check(calls.size() == 1 && calls[0] == 3, "first attempt uses requested CPU usage");

        calls.clear();
        outcome = TryAhbWithFallback(0x100 | 3, [&](uint64_t u) {
            calls.push_back(u);
            return u == 0;
        });
        check(outcome.imported && outcome.usage == 0 && outcome.usedGpuOnlyFallback &&
                  !outcome.usedNonAhbFallback,
              "failed CPU-readable AHB falls back to GPU-only AHB");
        check(calls.size() == 2 && calls[0] == 3 && calls[1] == 0,
              "fallback retries with GPU-only usage");

        calls.clear();
        outcome = TryAhbWithFallback(3, [&](uint64_t u) {
            calls.push_back(u);
            return false;
        });
        check(!outcome.imported && outcome.usedGpuOnlyFallback && outcome.usedNonAhbFallback,
              "failed CPU and GPU-only AHB attempts report non-AHB fallback");
        check(calls.size() == 2 && calls[0] == 3 && calls[1] == 0,
              "both AHB attempts happen before the non-AHB export path");
        check(!outcome.imported && outcome.usedNonAhbFallback,
              "failed AHB attempts leave the caller on the export path");

        calls.clear();
        outcome = TryAhbWithFallback(0, [&](uint64_t u) {
            calls.push_back(u);
            return true;
        });
        check(outcome.imported && outcome.usage == 0 && !outcome.usedGpuOnlyFallback &&
                  !outcome.usedNonAhbFallback,
              "GPU-only AHB succeeds without a CPU fallback");
        check(calls.size() == 1 && calls[0] == 0, "GPU-only uses a single AHB attempt");

        calls.clear();
        outcome = TryAhbWithFallback(0, [&](uint64_t u) {
            calls.push_back(u);
            return false;
        });
        check(!outcome.imported && !outcome.usedGpuOnlyFallback && outcome.usedNonAhbFallback,
              "failed GPU-only AHB falls back to the non-AHB export path");
        check(calls.size() == 1 && calls[0] == 0, "GPU-only failure does not retry itself");

        calls.clear();
        outcome = TryAhbWithFallback(2, [&](uint64_t u) {
            calls.push_back(u);
            return u == 0;
        });
        check(outcome.imported && outcome.usage == 0 && outcome.usedGpuOnlyFallback,
              "CPU_READ_RARELY also falls back to GPU-only");
        check(calls.size() == 2 && calls[0] == 2 && calls[1] == 0,
              "CPU_READ_RARELY keeps its exact usage on the first attempt");
    }

    // Memory type filtering prevents getValidMemoryTypeIndex() from aborting
    // when no type satisfies the requested property flags; zero means fallback.
    {
        const uint32_t flags[3] = {0x1, 0x2, 0x3};
        check(FilterMemoryTypeBits(0x7, 3, flags, 0x3) == 0x4,
              "only memory types with all requested flags survive");
        check(FilterMemoryTypeBits(0x7, 3, flags, 0x1) == 0x5,
              "device-local types survive device-local filtering");
        check(FilterMemoryTypeBits(0x2, 3, flags, 0x3) == 0,
              "no usable memory type returns zero for fallback");
        check(FilterMemoryTypeBits(0x7, 0, flags, 0x3) == 0x7,
              "zero memory type count leaves bits unchanged");
        check(FilterMemoryTypeBits(0x7, 3, nullptr, 0x3) == 0x7,
              "null property table leaves bits unchanged");
    }

    check(TightBytesPerPixel(kRgba, kRgba, kRgb565) == 4, "RGBA8888 is 4 bytes");
    check(TightBytesPerPixel(kRgb565, kRgba, kRgb565) == 2, "RGB565 is 2 bytes");
    check(TightBytesPerPixel(99, kRgba, kRgb565) == 0, "other formats fall back");

    constexpr int kW = 630;
    constexpr int kH = 1400;
    const uint64_t kRgbaBytes = uint64_t(kW) * kH * 4;
    std::vector<uint8_t> rgba(kRgbaBytes);
    check(Eligible(true, true, false, 0, 0, kW, kH, kW, kH, kRgba, kRgba, 4, rgba.data(),
                   rgba.size()),
          "full-frame RGBA8888 is eligible");
    check(!Eligible(false, true, false, 0, 0, kW, kH, kW, kH, kRgba, kRgba, 4, rgba.data(),
                    rgba.size()),
          "GPU-only is not eligible");
    check(!Eligible(true, false, false, 0, 0, kW, kH, kW, kH, kRgba, kRgba, 4, rgba.data(),
                    rgba.size()),
          "not ready falls back");
    check(!Eligible(true, true, true, 0, 0, kW, kH, kW, kH, kRgba, kRgba, 4, rgba.data(),
                    rgba.size()),
          "GL-exposed falls back");
    check(!Eligible(true, true, false, 1, 0, kW - 1, kH, kW, kH, kRgba, kRgba, 4, rgba.data(),
                    rgba.size()),
          "partial rect falls back");
    check(!Eligible(true, true, false, 0, 0, kW - 1, kH, kW, kH, kRgba, kRgba, 4, rgba.data(),
                    rgba.size()),
          "partial width falls back");
    check(!Eligible(true, true, false, 0, 0, kW, kH, kW, kH, kRgb565, kRgba, 4, rgba.data(),
                    rgba.size()),
          "format mismatch falls back");
    check(!Eligible(true, true, false, 0, 0, kW, kH, kW, kH, kRgba, kRgba, 4, rgba.data(),
                    rgba.size() - 1),
          "undersized destination falls back");

    constexpr uint32_t w = 5;
    constexpr uint32_t h = 3;
    constexpr uint32_t rowStride = 32;
    constexpr uint32_t row = w * 4;
    std::vector<uint8_t> src(rowStride * h, 0xEE);
    for (uint32_t y = 0; y < h; ++y) {
        for (uint32_t x = 0; x < row; ++x) {
            src[y * rowStride + x] = static_cast<uint8_t>(y * 41 + x);
        }
    }
    std::vector<uint8_t> dst(row * h, 0);
    Plane plane{src.data(), rowStride, 4};
    check(CopyToTight(&plane, 1, w, h, 4, dst.data(), dst.size()),
          "non-tight RGBA8888 stride copies");
    for (uint32_t y = 0; y < h; ++y) {
        check(std::memcmp(dst.data() + y * row, src.data() + y * rowStride, row) == 0,
              "RGBA8888 row bytes preserved");
    }
    check(dst[0] == 0 && dst[1] == 1 && dst[2] == 2 && dst[3] == 3,
          "RGBA byte order and alpha preserved");
    std::vector<uint8_t> again(row * h, 0);
    check(CopyToTight(&plane, 1, w, h, 4, again.data(), again.size()) && again == dst,
          "repeated read is stable");
    std::memset(src.data(), 0xA5, src.size());
    check(CopyToTight(&plane, 1, w, h, 4, dst.data(), dst.size()), "rewrite copies");
    check(dst[0] == 0xA5 && dst.back() == 0xA5, "rewrite contents reflected");

    constexpr uint32_t w565 = 4;
    constexpr uint32_t h565 = 2;
    constexpr uint32_t stride565 = 12;
    constexpr uint32_t row565 = w565 * 2;
    std::vector<uint8_t> src565(stride565 * h565, 0xCC);
    for (uint32_t y = 0; y < h565; ++y) {
        for (uint32_t x = 0; x < row565; ++x) {
            src565[y * stride565 + x] = static_cast<uint8_t>(0x80 + y * 16 + x);
        }
    }
    std::vector<uint8_t> dst565(row565 * h565, 0);
    Plane plane565{src565.data(), stride565, 2};
    check(CopyToTight(&plane565, 1, w565, h565, 2, dst565.data(), dst565.size()),
          "non-tight RGB565 stride copies");
    for (uint32_t y = 0; y < h565; ++y) {
        check(std::memcmp(dst565.data() + y * row565, src565.data() + y * stride565, row565) == 0,
              "RGB565 row bytes preserved");
    }

    check(!CopyToTight(nullptr, 1, w, h, 4, dst.data(), dst.size()), "null planes rejected");
    check(!CopyToTight(&plane, 2, w, h, 4, dst.data(), dst.size()), "multi-plane rejected");
    check(!CopyToTight(&plane, 1, w, h, 2, dst.data(), dst.size()),
          "pixelStride mismatch rejected");
    check(!CopyToTight(&plane, 1, w, h, 4, nullptr, dst.size()), "null destination rejected");
    check(!CopyToTight(&plane, 1, w, h, 4, dst.data(), dst.size() - 1),
          "undersized destination rejected");
    Plane badStride{src.data(), row - 1, 4};
    check(!CopyToTight(&badStride, 1, w, h, 4, dst.data(), dst.size()),
          "rowStride smaller than row rejected");
    Plane nullData{nullptr, rowStride, 4};
    check(!CopyToTight(&nullData, 1, w, h, 4, dst.data(), dst.size()),
          "null plane data rejected");

    // State transitions around the shared readback: GL access and rewrites
    // disable the AHB path; a new Vulkan release enables it again.
    bool vkReady = true;
    bool exposedToGl = false;
    check(Eligible(true, vkReady, exposedToGl, 0, 0, kW, kH, kW, kH, kRgba, kRgba, 4,
                   rgba.data(), rgba.size()),
          "initial Vulkan release is eligible");
    exposedToGl = true;
    check(!Eligible(true, vkReady, exposedToGl, 0, 0, kW, kH, kW, kH, kRgba, kRgba, 4,
                    rgba.data(), rgba.size()),
          "GL access falls back");
    exposedToGl = false;
    vkReady = false;
    check(!Eligible(true, vkReady, exposedToGl, 0, 0, kW, kH, kW, kH, kRgba, kRgba, 4,
                    rgba.data(), rgba.size()),
          "rewrite or fence timeout falls back");
    vkReady = true;
    check(Eligible(true, vkReady, exposedToGl, 0, 0, kW, kH, kW, kH, kRgba, kRgba, 4,
                   rgba.data(), rgba.size()),
          "next Vulkan release is eligible again");

    if (failures) {
        std::fprintf(stderr, "%d/%d checks failed\n", failures, checks);
        return 1;
    }
    std::printf("ahb-read-test: %d checks passed\n", checks);
    return 0;
}
