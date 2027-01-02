// SPDX-License-Identifier: AGPL-3.0-only
// Host-side behavior test for the pinned Mesa AddressSpaceStream wait patch.
// The Mesa sources and headers compiled by the test runner remain MIT.
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <future>
#include <string>
#include <thread>
#include <tuple>
#include <utility>
#include <vector>
#include <sys/resource.h>
#if defined(__linux__)
#include <linux/futex.h>
#include <sys/syscall.h>
#include <unistd.h>
#endif
#include "AddressSpaceStream.h"

static bool stub_ping(address_space_handle_t, struct address_space_ping*) { return true; }
static void stub_unmap(void*, uint64_t) {}
static bool stub_unclaim(address_space_handle_t, uint64_t) { return true; }
static void stub_close(address_space_handle_t) {}

struct Fixture {
    alignas(8) char rings[12288]{};
    std::vector<char> aux;
    asg_context ctx;
    address_space_ops ops{};
    AddressSpaceStream* stream;

    Fixture() : aux(1 << 20, 0), ctx(asg_context_create(rings, aux.data(), aux.size())) {
        ctx.ring_config->buffer_size = aux.size();
        ctx.ring_config->flush_interval = 262144;
        __atomic_store_n(ctx.host_state, ASG_HOST_STATE_CAN_CONSUME, __ATOMIC_RELEASE);
        ops.ping = stub_ping;
        ops.unmap = stub_unmap;
        ops.unclaim_shared = stub_unclaim;
        ops.close = stub_close;
        stream = new AddressSpaceStream(3, 1, ctx, 0, 0, ops);
        if (!stream->allocBuffer(16)) {
            std::fprintf(stderr, "allocBuffer failed\n");
            std::abort();
        }
    }
    ~Fixture() { delete stream; }

    void hostWrite(const void* p, size_t n, bool notify = true) {
        long r = ring_buffer_view_write(ctx.from_host_large_xfer.ring,
                                        &ctx.from_host_large_xfer.view, p, n, 1);
        if (r != 1) {
            std::fprintf(stderr, "hostWrite failed n=%zu r=%ld\n", n, r);
            std::abort();
        }
#if defined(__linux__)
        if (notify && syscall(SYS_futex, &ctx.from_host_large_xfer.ring->write_pos,
                              FUTEX_WAKE, 1, nullptr, nullptr, 0) < 0) std::abort();
#endif
    }
};

static double cpu_ms() {
    struct rusage ru{};
    getrusage(RUSAGE_SELF, &ru);
    return ru.ru_utime.tv_sec * 1000.0 + ru.ru_utime.tv_usec / 1000.0 +
           ru.ru_stime.tv_sec * 1000.0 + ru.ru_stime.tv_usec / 1000.0;
}

static int partial_mode() {
    Fixture f;
    char out[16]{};
    size_t len = 8;
    f.hostWrite("abcd", 4);
    const unsigned char* r = f.stream->read(out, &len);
    bool ok1 = r != nullptr && len == 4 && std::memcmp(out, "abcd", 4) == 0;
    std::printf("read1 ptr=%d len=%zu data=%.*s\n", r != nullptr, len, (int)len, out);

    f.hostWrite("efgh", 4);
    len = 8;
    r = f.stream->read(out, &len);
    bool ok2 = r != nullptr && len == 4 && std::memcmp(out, "efgh", 4) == 0;
    std::printf("read2 ptr=%d len=%zu data=%.*s\n", r != nullptr, len, (int)len, out);

    Fixture g;
    char full[9]{};
    g.hostWrite("1234", 4);
    std::thread writer([&] {
        std::this_thread::sleep_for(std::chrono::milliseconds(30));
        g.hostWrite("5678", 4);
    });
    auto t0 = std::chrono::steady_clock::now();
    const unsigned char* rf = g.stream->readFully(full, 8);
    auto ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    writer.join();
    bool ok3 = rf != nullptr && std::memcmp(full, "12345678", 8) == 0;
    std::printf("readFully ptr=%d data=%s ms=%.1f\n", rf != nullptr, full, ms);

    Fixture z;
    char zbuf[1]{};
    size_t zlen = 0;
    const unsigned char* zr = z.stream->read(zbuf, &zlen);
    bool ok4 = zr != nullptr && zlen == 0;
    std::printf("zero-len ptr=%d len=%zu\n", zr != nullptr, zlen);
    return (ok1 && ok2 && ok3 && ok4) ? 0 : 1;
}

int main(int argc, char** argv) {
    std::setbuf(stdout, nullptr);
    std::setbuf(stderr, nullptr);
    std::string mode = argc > 1 ? argv[1] : "partial";

    if (mode == "partial") {
        return partial_mode();
    }

    if (mode == "data-then-error") {
        Fixture f;
        char out[16]{};
        f.hostWrite("abcd", 4);
        __atomic_store_n(&f.ctx.ring_config->in_error, 1, __ATOMIC_RELEASE);
        size_t len = 8;
        const unsigned char* r = f.stream->read(out, &len);
        std::printf("data-then-error ptr=%d len=%zu\n", r != nullptr, len);
        return r == nullptr ? 0 : 1;
    }

    if (mode == "to-host-exit" || mode == "to-host-error" ||
        mode == "to-host-large-exit" || mode == "to-host-large-error") {
        Fixture f;
        char out[8]{};
        char data[4] = {'x', 'y', 'z', 'w'};
        long written;
        if (mode.find("large") != std::string::npos) {
            written = ring_buffer_view_write(f.ctx.to_host_large_xfer.ring,
                                             &f.ctx.to_host_large_xfer.view, data, 4, 1);
        } else {
            written = ring_buffer_write(f.ctx.to_host, data, 4, 1);
        }
        if (written != 1) {
            std::fprintf(stderr, "cannot fill to_host ring\n");
            return 2;
        }
        const bool exit_state = mode.find("exit") != std::string::npos;
        __atomic_store_n(f.ctx.host_state,
                         exit_state ? ASG_HOST_STATE_EXIT : ASG_HOST_STATE_ERROR,
                         __ATOMIC_RELEASE);
        auto fut = std::async(std::launch::async, [&] {
            size_t len = 8;
            const unsigned char* r = f.stream->read(out, &len);
            return std::make_pair(r != nullptr, len);
        });
        auto ts = std::chrono::steady_clock::now();
        if (fut.wait_for(std::chrono::milliseconds(800)) != std::future_status::ready) {
            std::printf("%s TIMEOUT (blocked >800ms)\n", mode.c_str());
            std::_Exit(2);
        }
        auto res = fut.get();
        auto exit_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - ts).count();
        std::printf("%s ptr=%d len=%zu exit_ms=%.1f\n", mode.c_str(), (int)res.first, res.second, exit_ms);
        bool expected = exit_state ? (res.first && res.second == 0) : !res.first;
        return expected ? 0 : 1;
    }

    if (mode == "error-block" || mode == "exit-block" || mode == "error-state") {
        Fixture f;
        char out[8]{};
        auto fut = std::async(std::launch::async, [&] {
            size_t len = 8;
            const unsigned char* r = f.stream->read(out, &len);
            return std::make_pair(r != nullptr, len);
        });
        std::this_thread::sleep_for(std::chrono::milliseconds(30));
        auto ts = std::chrono::steady_clock::now();
        if (mode == "error-block") {
            __atomic_store_n(&f.ctx.ring_config->in_error, 1, __ATOMIC_RELEASE);
        } else if (mode == "exit-block") {
            __atomic_store_n(f.ctx.host_state, ASG_HOST_STATE_EXIT, __ATOMIC_RELEASE);
        } else {
            __atomic_store_n(f.ctx.host_state, ASG_HOST_STATE_ERROR, __ATOMIC_RELEASE);
        }
        if (fut.wait_for(std::chrono::milliseconds(800)) != std::future_status::ready) {
            std::printf("%s TIMEOUT (blocked >800ms)\n", mode.c_str());
            std::_Exit(2);
        }
        auto res = fut.get();
        auto exit_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - ts).count();
        std::printf("%s ptr=%d len=%zu exit_ms=%.1f\n", mode.c_str(), (int)res.first, res.second, exit_ms);
        bool expected = (mode == "exit-block") ? (res.first && res.second == 0) : !res.first;
        return expected ? 0 : 1;
    }

    if (mode == "readfully-error" || mode == "readfully-exit") {
        Fixture f;
        char out[9]{};
        f.hostWrite("1234", 4);
        auto fut = std::async(std::launch::async, [&] {
            return f.stream->readFully(out, 8) != nullptr;
        });
        std::this_thread::sleep_for(std::chrono::milliseconds(30));
        auto ts = std::chrono::steady_clock::now();
        if (mode == "readfully-error") {
            __atomic_store_n(&f.ctx.ring_config->in_error, 1, __ATOMIC_RELEASE);
        } else {
            __atomic_store_n(f.ctx.host_state, ASG_HOST_STATE_EXIT, __ATOMIC_RELEASE);
        }
        if (fut.wait_for(std::chrono::milliseconds(800)) != std::future_status::ready) {
            std::printf("%s TIMEOUT\n", mode.c_str());
            std::_Exit(2);
        }
        bool ok = fut.get();
        auto exit_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - ts).count();
        std::printf("%s returned_null=%d exit_ms=%.1f\n", mode.c_str(), (int)!ok, exit_ms);
        return ok ? 1 : 0;
    }

    if (mode == "idle-cpu" || mode == "wake-latency" || mode == "unnotified") {
        Fixture f;
        char out[8]{};
        auto t0 = std::chrono::steady_clock::now();
        auto fut = std::async(std::launch::async, [&] {
            size_t len = 8;
            const unsigned char* r = f.stream->read(out, &len);
            auto ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
            return std::tuple<bool, size_t, double>(r != nullptr, len, ms);
        });
        if (mode == "idle-cpu") {
            double c0 = cpu_ms();
            std::this_thread::sleep_for(std::chrono::milliseconds(300));
            double c1 = cpu_ms();
            auto tw = std::chrono::steady_clock::now();
            f.hostWrite("X", 1);
            auto res = fut.get();
            auto wake = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - tw).count();
            std::printf("idle-cpu cpu_ms=%.2f wall_ms=300 wake_ms=%.2f ptr=%d len=%zu yield=%u sleep_us=%u\n",
                        c1 - c0, wake, (int)std::get<0>(res), std::get<1>(res),
                        f.ctx.from_host_large_xfer.ring->read_yield_count,
                        f.ctx.from_host_large_xfer.ring->read_sleep_us_count);
            return (std::get<0>(res) && std::get<1>(res) == 1) ? 0 : 1;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(30));
        auto tw = std::chrono::steady_clock::now();
        f.hostWrite("X", 1, mode != "unnotified");
        auto res = fut.get();
        auto wake = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - tw).count();
        std::printf("%s wake_ms=%.2f ptr=%d len=%zu\n", mode.c_str(), wake, (int)std::get<0>(res), std::get<1>(res));
        return (std::get<0>(res) && std::get<1>(res) == 1) ? 0 : 1;
    }

    std::fprintf(stderr, "unknown mode: %s\n", mode.c_str());
    return 2;
}
