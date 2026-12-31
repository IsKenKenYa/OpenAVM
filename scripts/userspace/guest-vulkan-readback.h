/* SPDX-License-Identifier: AGPL-3.0-only */
/* One offscreen transfer only. This does not exercise drawing or presentation. */
#ifndef OPENAVM_GUEST_VULKAN_READBACK_H
#define OPENAVM_GUEST_VULKAN_READBACK_H

#include <stdint.h>
#include <string.h>
#include <vulkan/vulkan.h>

enum { SIDE = 4, ROW_BYTES = SIDE * 4 };

// Read only after the fence for this submission. A device-wide wait here
// would hide a renderer that defers mapped image writes until queue idle.
static const char *submit_with_fence(VkDevice device, VkQueue queue, VkCommandBuffer cmd) {
    const VkFenceCreateInfo create = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence fence;
    if (vkCreateFence(device, &create, NULL, &fence) != VK_SUCCESS) return "resource";
    const VkSubmitInfo submit = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd,
    };
    const char *error = NULL;
    if (vkQueueSubmit(queue, 1, &submit, fence) != VK_SUCCESS) {
        error = "submit";
    } else if (vkWaitForFences(device, 1, &fence, VK_TRUE, 5000000000ULL) != VK_SUCCESS) {
        error = "wait";
        // Only drain on failure so the caller can safely release its resources.
        (void)vkDeviceWaitIdle(device);
    }
    vkDestroyFence(device, fence, NULL);
    return error;
}

static const char *clear_image(VkDevice device, VkCommandPool pool, VkImage image, VkQueue queue) {
    const VkCommandBufferAllocateInfo alloc = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1,
    };
    VkCommandBuffer cmd;
    if (vkAllocateCommandBuffers(device, &alloc, &cmd) != VK_SUCCESS) return "resource";
    const VkCommandBufferBeginInfo begin = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    if (vkBeginCommandBuffer(cmd, &begin) != VK_SUCCESS) return "record";
    VkImageMemoryBarrier barrier = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .image = image,
        .subresourceRange = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .levelCount = 1, .layerCount = 1 },
    };
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         0, 0, NULL, 0, NULL, 1, &barrier);
    const VkClearColorValue red = { .float32 = {1, 0, 0, 1} };
    vkCmdClearColorImage(cmd, image, barrier.newLayout, &red, 1, &barrier.subresourceRange);
    barrier.oldLayout = barrier.newLayout;
    barrier.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    barrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    barrier.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                         0, 0, NULL, 0, NULL, 1, &barrier);
    if (vkEndCommandBuffer(cmd) != VK_SUCCESS) return "record";
    return submit_with_fence(device, queue, cmd);
}

static const char *read_pixels(VkDevice device, VkImage image, VkDeviceMemory memory, VkDeviceSize bytes) {
    const VkImageSubresource sub = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT };
    VkSubresourceLayout layout = {0};
    vkGetImageSubresourceLayout(device, image, &sub, &layout);
    if (layout.offset > bytes || layout.size > bytes - layout.offset || layout.size < ROW_BYTES ||
        layout.rowPitch < ROW_BYTES || layout.rowPitch > (layout.size - ROW_BYTES) / (SIDE - 1))
        return "map";
    void *mapped = NULL;
    if (vkMapMemory(device, memory, 0, bytes, 0, &mapped) != VK_SUCCESS) return "map";
    // The transfer-to-host barrier and completed submission make coherent memory visible.
    static const uint8_t red[] = {255, 0, 0, 255};
    int match = 1;
    for (unsigned y = 0; y < SIDE; ++y) {
        const uint8_t *row = (const uint8_t *)mapped + layout.offset + y * layout.rowPitch;
        for (unsigned x = 0; x < SIDE; ++x)
            match &= !memcmp(row + x * sizeof red, red, sizeof red);
    }
    vkUnmapMemory(device, memory);
    return match ? "ok" : "mismatch";
}

static const char *check_readback(VkPhysicalDevice physical, VkDevice device, uint32_t family, VkQueue queue) {
    const VkImageCreateInfo info = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM,
        .extent = {SIDE, SIDE, 1}, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_LINEAR,
        .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT, .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkImageFormatProperties format = {0};
    VkResult rc = vkGetPhysicalDeviceImageFormatProperties(physical, info.format, info.imageType,
                                                            info.tiling, info.usage, info.flags, &format);
    if (rc != VK_SUCCESS) return rc == VK_ERROR_FORMAT_NOT_SUPPORTED ? "unsupported" : "resource";
    if (format.maxExtent.width < SIDE || format.maxExtent.height < SIDE ||
        !(format.sampleCounts & info.samples)) return "unsupported";

    VkImage image;
    if (vkCreateImage(device, &info, NULL, &image) != VK_SUCCESS) return "resource";
    VkMemoryRequirements req = {0};
    vkGetImageMemoryRequirements(device, image, &req);
    VkPhysicalDeviceMemoryProperties memory = {0};
    vkGetPhysicalDeviceMemoryProperties(physical, &memory);
    const VkMemoryPropertyFlags host = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    const char *status = "resource";
    if (memory.memoryTypeCount > VK_MAX_MEMORY_TYPES || req.size < SIDE * ROW_BYTES ||
        req.size > 16 * 1024 * 1024) goto destroy;
    uint32_t type = 0;
    while (type < memory.memoryTypeCount && (!(req.memoryTypeBits & (1u << type)) ||
           (memory.memoryTypes[type].propertyFlags & host) != host)) ++type;
    if (type == memory.memoryTypeCount) {
        status = "unsupported";
        goto destroy;
    }
    const VkMemoryAllocateInfo alloc = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = req.size, .memoryTypeIndex = type,
    };
    VkDeviceMemory pixels;
    if (vkAllocateMemory(device, &alloc, NULL, &pixels) != VK_SUCCESS) goto destroy;
    const VkCommandPoolCreateInfo pool_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .queueFamilyIndex = family,
    };
    VkCommandPool pool;
    if (vkBindImageMemory(device, image, pixels, 0) == VK_SUCCESS &&
        vkCreateCommandPool(device, &pool_info, NULL, &pool) == VK_SUCCESS) {
        status = clear_image(device, pool, image, queue);
        if (!status) status = read_pixels(device, image, pixels, req.size);
        vkDestroyCommandPool(device, pool, NULL); // Also frees its command buffer.
    }
    vkDestroyImage(device, image, NULL);
    vkFreeMemory(device, pixels, NULL);
    return status;

destroy:
    vkDestroyImage(device, image, NULL);
    return status;
}

#endif
