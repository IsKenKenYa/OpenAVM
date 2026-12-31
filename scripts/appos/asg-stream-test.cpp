// Copyright (C) 2026 The Android Open Source Project
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
// SPDX-License-Identifier: Apache-2.0
// OpenAVM adapts the notification race test from gfxstream 44d82925976e and
// adds direct RingStream tests for the pinned b09afb62 Android host.
// Use the same guest writes as AOSP gfxstream address_space_graphics_unittests.cpp
// without its emulator-only HostAddressSpaceDevice and GraphicsAgentFactory.
#include <gtest/gtest.h>
#include <unistd.h>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

#include "gfxstream/host/address_space_device.h"
#include "ring_stream.h"

namespace gfxstream {
namespace {

class AsgStream : public ::testing::Test {
protected:
    alignas(8) char rings[kAsgConsumerRingStorageSize]{};
    std::vector<char> storage = std::vector<char>(host::kAsgWriteBufferSize);
    asg_context ctx = asg_context_create(rings, storage.data(), storage.size());
    AsgConsumerCreateInfo info{1, rings, storage.data(), host::kAsgWriteBufferSize,
                               host::kAsgWriteStepSize,
                               {[] { return AsgOnUnavailableReadStatus::kExit; }, {}}};
    RingStream stream{info, 4096};
    char out[16]{};

    // Bound each blocking case independently.
    void SetUp() override { alarm(5); }
    void TearDown() override { alarm(0); }
};

TEST_F(AsgStream, SmallCommandAndReply) {
    const asg_type1_xfer cmd{64, 5};
    std::memcpy(ctx.buffer + cmd.offset, "hello", cmd.size);
    ASSERT_EQ(1, ring_buffer_write(ctx.to_host, &cmd, sizeof(cmd), 1));
    ASSERT_EQ(cmd.size, stream.read(out, sizeof(out)));
    EXPECT_EQ(0, std::memcmp(out, "hello", cmd.size));
    EXPECT_EQ(cmd.size, ctx.ring_config->host_consumed_pos);
    ASSERT_EQ(0, stream.writeFully("reply", 5));
    auto& reply = ctx.from_host_large_xfer;
    ASSERT_EQ(1, ring_buffer_view_read(reply.ring, &reply.view, out, 5, 1));
    EXPECT_EQ(0, std::memcmp(out, "reply", 5));
}

TEST_F(AsgStream, LargeTransfer) {
    const uint32_t size = host::kAsgWriteStepSize + 17;
    std::vector<char> data(size), result(size);
    for (uint32_t i = 0; i < size; ++i) data[i] = static_cast<char>(i);
    ctx.ring_config->transfer_size = size;
    ctx.ring_config->transfer_mode = 3;
    auto& tx = ctx.to_host_large_xfer;
    ASSERT_EQ(1, ring_buffer_view_write(tx.ring, &tx.view, data.data(), size, 1));
    ASSERT_EQ(size, stream.read(result.data(), size));
    EXPECT_EQ(data, result);
    EXPECT_EQ(0u, ctx.ring_config->transfer_size);
}

TEST_F(AsgStream, IdleExit) {
    EXPECT_EQ(0u, stream.read(out, sizeof(out)));
    EXPECT_EQ(ASG_HOST_STATE_EXIT, *ctx.host_state);
}

TEST_F(AsgStream, InterruptedLargeTransfer) {
    ctx.ring_config->transfer_mode = 3;
    ctx.ring_config->transfer_size = 17;
    ctx.ring_config->in_error = 1;
    EXPECT_EQ(0u, stream.read(out, sizeof(out)));
}

TEST_F(AsgStream, DrainPublishedTransferAfterDisconnect) {
    auto& tx = ctx.to_host_large_xfer;
    // The abortable reader can stop after half a ring even when the entire
    // command is already present. Never report the unconsumed tail as read.
    const uint32_t size = tx.view.size / 2 + 17;
    const std::vector<char> command(size, 'x');
    std::vector<char> result(size);
    ctx.ring_config->transfer_mode = 3;
    ctx.ring_config->transfer_size = size;
    ASSERT_EQ(1, ring_buffer_view_write(tx.ring, &tx.view, command.data(), size, 1));
    ctx.ring_config->in_error = 1;
    ASSERT_EQ(size, stream.read(result.data(), size));
    EXPECT_EQ(0, std::memcmp(command.data(), result.data(), size));
    EXPECT_EQ(0u, ring_buffer_available_read(tx.ring, &tx.view));
    EXPECT_EQ(0u, stream.read(out, sizeof(out)));
}

TEST_F(AsgStream, RejectLargeDataWithNoDeclaredLength) {
    auto& tx = ctx.to_host_large_xfer;
    ctx.ring_config->transfer_mode = 3;
    ctx.ring_config->transfer_size = 0;
    ASSERT_EQ(1, ring_buffer_view_write(tx.ring, &tx.view, "x", 1, 1));
    EXPECT_EQ(0u, stream.read(out, sizeof(out)));
    EXPECT_EQ(1u, ctx.ring_config->in_error);
}

TEST_F(AsgStream, DisconnectedWithFullReplyRing) {
    auto& rx = ctx.from_host_large_xfer;
    std::vector<char> data(rx.view.size - 1);
    ASSERT_EQ(1, ring_buffer_view_write(rx.ring, &rx.view, data.data(), data.size(), 1));
    ASSERT_EQ(0u, ring_buffer_available_write(rx.ring, &rx.view));
    ctx.ring_config->in_error = 1;
    *stream.alloc(1) = 42;
    EXPECT_EQ(0, stream.flush());
}

TEST_F(AsgStream, RejectUnsupportedType2) {
    const asg_type2_xfer cmd{};
    ctx.ring_config->transfer_mode = 2;
    ASSERT_EQ(1, ring_buffer_write(ctx.to_host, &cmd, sizeof(cmd), 1));
    EXPECT_EQ(0u, stream.read(out, sizeof(out)));
    EXPECT_EQ(1u, ctx.ring_config->in_error);
}

TEST(RingStreamSpinAndDekkerTest, ConcurrentGuestWritesAndDekkerRecheckNoLostWakeups) {
    std::vector<char> ringStorage(kAsgConsumerRingStorageSize, 0);
    std::vector<char> auxBuffer(host::kAsgWriteBufferSize, 0);
    auto guestCtx = asg_context_create(ringStorage.data(), auxBuffer.data(), host::kAsgWriteBufferSize);

    std::mutex notifyMutex;
    std::condition_variable notifyCv;
    bool notified = false;
    std::atomic<bool> timedOut{false};

    AsgConsumerCreateInfo info{1, ringStorage.data(), auxBuffer.data(), host::kAsgWriteBufferSize,
                               host::kAsgWriteStepSize, {}};
    info.callbacks.onUnavailableRead = [&]() {
        std::unique_lock<std::mutex> lock(notifyMutex);
        if (!notifyCv.wait_for(lock, std::chrono::seconds(5), [&]() { return notified; })) {
            timedOut.store(true, std::memory_order_release);
            return AsgOnUnavailableReadStatus::kExit;
        }
        notified = false;
        return AsgOnUnavailableReadStatus::kContinue;
    };

    RingStream stream(info, 128 * 1024);
    constexpr uint32_t kNumMessages = 64;

    std::thread producer([&]() {
        for (uint32_t i = 0; i < kNumMessages && !timedOut.load(std::memory_order_acquire); ++i) {
            // Vary inter-message spacing across 0..80 us to straddle both the bounded pause spin
            // window (~48 us) and the SEQ_CST Dekker NEED_NOTIFY transition.
            const uint32_t delayUs = (i % 5) * 20;
            if (delayUs > 0) {
                std::this_thread::sleep_for(std::chrono::microseconds(delayUs));
            }
            const uint32_t offset = (i * 16) % (host::kAsgWriteBufferSize - 16);
            const uint32_t payload = 0xA5000000u | i;
            std::memcpy(auxBuffer.data() + offset, &payload, sizeof(payload));
            struct asg_type1_xfer xfer = {.offset = offset, .size = sizeof(payload)};
            while (ring_buffer_write(guestCtx.to_host, &xfer, sizeof(xfer), 1) != 1) {
                if (timedOut.load(std::memory_order_acquire)) {
                    return;
                }
                std::this_thread::yield();
            }
            // Real guest Dekker protocol: SEQ_CST fence after ring publish, then check host_state.
            __atomic_thread_fence(__ATOMIC_SEQ_CST);
            const uint32_t hostState =
                __atomic_load_n(guestCtx.host_state, __ATOMIC_SEQ_CST);
            if (hostState == ASG_HOST_STATE_NEED_NOTIFY) {
                std::lock_guard<std::mutex> lock(notifyMutex);
                notified = true;
                notifyCv.notify_one();
            }
        }
    });

    for (uint32_t i = 0; i < kNumMessages; ++i) {
        uint32_t received = 0;
        size_t off = 0;
        while (off < sizeof(received)) {
            const size_t n =
                stream.read(reinterpret_cast<char*>(&received) + off, sizeof(received) - off);
            if (n == 0) {
                timedOut.store(true, std::memory_order_release);
                ADD_FAILURE() << "EOF or lost wakeup waiting for message " << i;
                break;
            }
            off += n;
        }
        if (timedOut.load(std::memory_order_acquire)) {
            break;
        }
        EXPECT_EQ(received, 0xA5000000u | i) << "mismatch at message " << i;
    }
    producer.join();
    EXPECT_FALSE(timedOut.load(std::memory_order_acquire));
}

}  // namespace
}  // namespace gfxstream
