// SPDX-License-Identifier: AGPL-3.0-only
// Link with the NDK's GoogleTest and include the patched AppOS entry directory.
#include <gtest/gtest.h>
#include <fcntl.h>
#include <cstring>
#include <thread>

#include "appos_gfx_reply.h"

namespace appos {
namespace {

class GraphicsReplyTest : public testing::Test {
protected:
    int ends[2] = {-1, -1};
    int direct = -1;

    void SetUp() override {
        ASSERT_EQ(0, socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, ends));
        direct = dup(ends[0]);
        ASSERT_GE(direct, 0);
        int limit = 4096;
        ASSERT_EQ(0, setsockopt(direct, SOL_SOCKET, SO_SNDBUF, &limit, sizeof(limit)));
    }

    void TearDown() override {
        if (direct >= 0) close(direct);
        for (int end : ends) if (end >= 0) close(end);
    }
};

TEST_F(GraphicsReplyTest, AsgCoalescesEarlyWakesAndValidatesEveryByte) {
    const uint8_t valid[] = {3, 3, 3};
    ASSERT_EQ(3, write(ends[1], valid, sizeof(valid)));
    EXPECT_EQ(3, readAsgWake(direct, 3));
    const uint8_t invalid[] = {3, 0, 3};
    ASSERT_EQ(3, write(ends[1], invalid, sizeof(invalid)));
    EXPECT_EQ(-1, readAsgWake(direct, 3));
}

TEST_F(GraphicsReplyTest, AsgDisconnectWatchDoesNotConsumePendingData) {
    alarm(5);
    ASSERT_EQ(1, write(ends[1], "\3", 1));
    ASSERT_EQ(0, shutdown(ends[1], SHUT_WR));
    EXPECT_TRUE(waitAsgDisconnect(direct));
    EXPECT_EQ(1, readAsgWake(direct, 3));
    EXPECT_EQ(0, readAsgWake(direct, 3));
    alarm(0);
}

TEST_F(GraphicsReplyTest, AsgSessionShutdownInterruptsBothWaiters) {
    alarm(5);
    std::thread renderer([&] { EXPECT_EQ(0, readAsgWake(direct, 3)); });
    std::thread watcher([&] { EXPECT_TRUE(waitAsgDisconnect(direct)); });
    EXPECT_EQ(0, shutdown(ends[0], SHUT_RDWR));
    renderer.join();
    watcher.join();
    alarm(0);
}

TEST_F(GraphicsReplyTest, AcceptsOnlyServiceStreamWithoutChangingFlags) {
    EXPECT_TRUE(isReplyPeer(ends[0], direct, getpid()));
    EXPECT_FALSE(isReplyPeer(ends[0], direct, getpid() + 1));
    int dgram[2];
    ASSERT_EQ(0, socketpair(AF_UNIX, SOCK_DGRAM, 0, dgram));
    EXPECT_FALSE(isReplyPeer(ends[0], dgram[0], getpid()));
    close(dgram[0]);
    close(dgram[1]);
    const int flags = fcntl(ends[0], F_GETFL);
    ASSERT_EQ(4, sendReplyPrefix(direct, "data", 4));
    EXPECT_EQ(flags, fcntl(ends[0], F_GETFL));
    char buf[4];
    ASSERT_EQ(4, recv(ends[1], buf, sizeof(buf), MSG_DONTWAIT));
    EXPECT_EQ(0, memcmp(buf, "data", 4));
}

TEST_F(GraphicsReplyTest, GuestCreatesPlaceholderBeforeServiceConnects) {
    // The inherited placeholder belongs to the parent. Only the channel
    // created in the child should be checked against the service token.
    EXPECT_EXIT({
        int channel[2];
        if (socketpair(AF_UNIX, SOCK_STREAM, 0, channel)) _exit(2);
        if (!isReplyPeer(channel[0], direct, getpid())) _exit(3);
        if (isReplyPeer(channel[0], direct, getppid())) _exit(4);
        _exit(0);
    }, testing::ExitedWithCode(0), "");
}

TEST_F(GraphicsReplyTest, ShortWriteLeavesSuffixAndFutureMessagesToOriginalPeer) {
    const std::string burst(1u << 20, 'a');
    const auto n = sendReplyPrefix(direct, burst.data(), burst.size());
    ASSERT_GT(n, 0);
    ASSERT_LT(static_cast<size_t>(n), burst.size());
    ASSERT_EQ(-1, direct);
    std::string prefix(n, '\0');
    ASSERT_EQ(n, recv(ends[1], prefix.data(), prefix.size(), MSG_DONTWAIT));
    ASSERT_EQ(burst.substr(0, n), prefix);
    EXPECT_EQ(0, sendReplyPrefix(direct, "next", 4));
    ASSERT_EQ(4, send(ends[0], "tail", 4, MSG_DONTWAIT | MSG_NOSIGNAL));
    char buf[8];
    ASSERT_EQ(4, recv(ends[1], buf, sizeof(buf), MSG_DONTWAIT));
    EXPECT_EQ(0, memcmp(buf, "tail", 4));
}

TEST_F(GraphicsReplyTest, FullSocketFallsBackWithoutDroppingTheServicePeer) {
    const std::string burst(1u << 20, 'x');
    while (send(ends[0], burst.data(), burst.size(), MSG_DONTWAIT | MSG_NOSIGNAL) > 0) {}
    ASSERT_EQ(EAGAIN, errno);
    EXPECT_EQ(0, sendReplyPrefix(direct, "a", 1));
    EXPECT_EQ(-1, direct);
    EXPECT_GE(fcntl(ends[0], F_GETFL), 0);
}

TEST_F(GraphicsReplyTest, GuestDisconnectStopsReplyInsteadOfQueueingIt) {
    ASSERT_EQ(0, close(ends[1]));
    ends[1] = -1;
    EXPECT_EQ(-1, sendReplyPrefix(direct, "a", 1));
}

}  // namespace
}  // namespace appos
