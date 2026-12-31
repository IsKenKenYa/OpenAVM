// SPDX-License-Identifier: AGPL-3.0-only
// Android cases for gfxstream's VkGuestMemoryUtilsTest. Link the patched
// vk_emulated_physical_device_memory object with the NDK's GoogleTest.
#include <gtest/gtest.h>
#include "vk_emulated_physical_device_memory.h"

namespace gfxstream::host::vk {
namespace {

TEST(VkGuestMemoryUtilsTest, AdrenoKeepsDeviceLocalBuffersOutOfImagePools) {
    // Host heap flags and external storage buffer mask reported by Adreno 830.
    const VkPhysicalDeviceMemoryProperties host = {
        9, {{1, 0}, {1, 0}, {1, 0}, {11, 0}, {7, 0}, {7, 0}, {15, 0}, {33, 1}, {17, 0}},
        2, {{1u << 30, VK_MEMORY_HEAP_DEVICE_LOCAL_BIT}, {1u << 24, VK_MEMORY_HEAP_DEVICE_LOCAL_BIT}}};
    FeatureSet features;
    features.Vulkan.setEnabled(true);
    features.GlDirectMem.setEnabled(true);
    features.VulkanUseDedicatedAhbMemoryType.setEnabled(true);
    EmulatedPhysicalDeviceMemoryProperties helper(host, 0, features, 0x5143);
    VkMemoryRequirements buffer{1u << 24, 4096, 0x13};
    auto linear = buffer, tiled = buffer;
    helper.transformToGuestMemoryRequirements(&buffer);
    helper.transformToGuestImageMemoryRequirements(VK_IMAGE_TILING_LINEAR, &linear);
    helper.transformToGuestImageMemoryRequirements(VK_IMAGE_TILING_OPTIMAL, &tiled);
    EXPECT_EQ(0x105u, buffer.memoryTypeBits);
    EXPECT_EQ(0x20au, linear.memoryTypeBits);
    EXPECT_EQ(0xau, tiled.memoryTypeBits);
    EXPECT_EQ(6u, helper.getGuestColorBufferMemoryTypeIndex());
    for (uint32_t i = 0; i < 4; ++i) {
        auto type = helper.getHostMemoryInfoFromGuestMemoryTypeIndex(i);
        ASSERT_TRUE(type.has_value());
        EXPECT_EQ(i / 2, type->index);
        EXPECT_EQ(i % 2 == 0, helper.isLocalBuffer(i));
        EXPECT_FALSE(helper.isImageMemory(i));  // No CPU mapping for either alias.
    }
    EXPECT_FALSE(helper.isLocalBuffer(6));
    EXPECT_FALSE(helper.isLocalBuffer(8));
    EXPECT_TRUE(helper.isImageMemory(9));
    EXPECT_FALSE(helper.isLocalBuffer(VK_MAX_MEMORY_TYPES));
}

TEST(VkGuestMemoryUtilsTest, UnifiedMemoryKeepsTheExistingTiledAlias) {
    const VkPhysicalDeviceMemoryProperties host = {
        4, {{7, 0}, {11, 0}, {17, 0}, {33, 1}},
        2, {{1u << 30, VK_MEMORY_HEAP_DEVICE_LOCAL_BIT}, {1u << 24, VK_MEMORY_HEAP_DEVICE_LOCAL_BIT}}};
    FeatureSet features;
    features.Vulkan.setEnabled(true);
    features.GlDirectMem.setEnabled(true);
    features.VulkanUseDedicatedAhbMemoryType.setEnabled(true);
    EmulatedPhysicalDeviceMemoryProperties helper(host, 0, features, 0x13b5);
    VkMemoryRequirements buffer{1u << 24, 4096, 3};
    auto tiled = buffer;
    helper.transformToGuestMemoryRequirements(&buffer);
    helper.transformToGuestImageMemoryRequirements(VK_IMAGE_TILING_OPTIMAL, &tiled);
    EXPECT_EQ(1u, tiled.memoryTypeBits);
    EXPECT_EQ(1u, helper.getGuestColorBufferMemoryTypeIndex());
    EXPECT_EQ(0u, buffer.memoryTypeBits & 2u);
    EXPECT_NE(0u, buffer.memoryTypeBits & 4u);
    for (uint32_t i = 0; i < helper.getGuestMemoryProperties().memoryTypeCount; ++i) {
        EXPECT_FALSE(helper.isLocalBuffer(i));
    }
}

}  // namespace
}  // namespace gfxstream::host::vk
