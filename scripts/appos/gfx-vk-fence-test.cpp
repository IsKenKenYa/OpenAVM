// SPDX-License-Identifier: AGPL-3.0-only
// Include the original suite unchanged so this regression can use its private fixture.
#include "device_op_tracker_unittest.cpp"

namespace gfxstream::host::vk {
namespace {

TEST_F(DeviceOpTrackerTest, FailedCreateDoesNotOwnUndefinedDriverOutput) {
    const auto invalidOutput = reinterpret_cast<VkFence>(0x4444'0000);
    EXPECT_CALL(mMockDispatch, vkCreateFence(mDevice, _, _, _))
        .WillOnce(::testing::DoAll(::testing::SetArgPointee<3>(invalidOutput),
                                   Return(VK_ERROR_OUT_OF_DEVICE_MEMORY)));
    EXPECT_CALL(mMockDispatch, vkGetFenceStatus(_, _)).Times(0);
    EXPECT_CALL(mMockDispatch, vkDestroyFence(_, _, _)).Times(0);
    DeviceOpTracker tracker(mDevice, &mDispatch);
    {
        DeviceOpBuilder builder(tracker);
        const VkFence usedFence = builder.CreateFenceForOp();
        EXPECT_EQ(usedFence, VK_NULL_HANDLE);
        builder.OnQueueSubmissionAborted(usedFence);
    }
    tracker.PollAndProcessGarbage();
}

}  // namespace
}  // namespace gfxstream::host::vk
