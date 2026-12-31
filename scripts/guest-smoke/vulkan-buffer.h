/* SPDX-License-Identifier: AGPL-3.0-only */
/* Check both directions of a persistent coherent mapping without requiring
 * external-memory extensions inside the app. The renderer's counters tell
 * whether this used a shared BLOB. A passing copy alone doesn't establish that.
 */
#ifndef OPENAVM_SMOKE_VULKAN_BUFFER_H
#define OPENAVM_SMOKE_VULKAN_BUFFER_H

enum { COPY_BYTES = 64 * 1024 };

static const char *check_buffer(VkPhysicalDevice physical, VkDevice device,
                                uint32_t family, VkQueue queue) {
    const VkBufferCreateInfo info = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = COPY_BYTES * 2,
        .usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    VkBuffer buffer;
    if (vkCreateBuffer(device, &info, NULL, &buffer) != VK_SUCCESS) return "buffer";
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkCommandPool pool = VK_NULL_HANDLE;
    VkMemoryRequirements req = {0};
    vkGetBufferMemoryRequirements(device, buffer, &req);
    VkPhysicalDeviceMemoryProperties props = {0};
    vkGetPhysicalDeviceMemoryProperties(physical, &props);
    const VkMemoryPropertyFlags coherent =
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    const char *status = "unsupported";
    uint32_t type = 0;
    if (props.memoryTypeCount > VK_MAX_MEMORY_TYPES || req.size < info.size ||
        req.size > 16 * 1024 * 1024) goto done;
    while (type < props.memoryTypeCount && (!(req.memoryTypeBits & (1u << type)) ||
           (props.memoryTypes[type].propertyFlags & coherent) != coherent)) ++type;
    if (type == props.memoryTypeCount) goto done;
    VkMemoryAllocateInfo alloc = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = req.size, .memoryTypeIndex = type,
    };
    status = "allocate";
    if (vkAllocateMemory(device, &alloc, NULL, &memory) != VK_SUCCESS) {
        memory = VK_NULL_HANDLE;
        goto done;
    }
    status = "bind";
    if (vkBindBufferMemory(device, buffer, memory, 0) != VK_SUCCESS) goto done;
    VkCommandPoolCreateInfo pci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .queueFamilyIndex = family,
    };
    status = "pool";
    if (vkCreateCommandPool(device, &pci, NULL, &pool) != VK_SUCCESS) {
        pool = VK_NULL_HANDLE;
        goto done;
    }
    const VkCommandBufferAllocateInfo cai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1,
    };
    VkCommandBuffer cmd;
    const VkCommandBufferBeginInfo begin = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    status = "record";
    if (vkAllocateCommandBuffers(device, &cai, &cmd) != VK_SUCCESS ||
        vkBeginCommandBuffer(cmd, &begin) != VK_SUCCESS) goto done;
    const VkBufferCopy copy = {.dstOffset = COPY_BYTES, .size = COPY_BYTES};
    vkCmdCopyBuffer(cmd, buffer, buffer, 1, &copy);
    const VkMemoryBarrier barrier = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
    };
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                         0, 1, &barrier, 0, NULL, 0, NULL);
    if (vkEndCommandBuffer(cmd) != VK_SUCCESS) goto done;

    void *mapped = NULL;
    status = "map";
    if (vkMapMemory(device, memory, 0, info.size, 0, &mapped) != VK_SUCCESS) goto done;
    uint32_t *data = mapped;
    for (uint32_t i = 0; i < COPY_BYTES / sizeof(uint32_t); ++i) data[i] = i * 2654435761u + 1u;
    memset((uint8_t *)mapped + COPY_BYTES, 0, COPY_BYTES);
    const VkSubmitInfo submit = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd,
    };
    status = "submit";
    if (vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE) == VK_SUCCESS) {
        status = "wait";
        if (vkDeviceWaitIdle(device) == VK_SUCCESS) {
            status = "ok";
            for (uint32_t i = 0; i < COPY_BYTES / sizeof(uint32_t); ++i) {
                if (data[COPY_BYTES / sizeof(uint32_t) + i] != i * 2654435761u + 1u) {
                    status = "mismatch";
                    break;
                }
            }
        }
    }
    vkUnmapMemory(device, memory);
done:
    if (pool) vkDestroyCommandPool(device, pool, NULL);
    vkDestroyBuffer(device, buffer, NULL);
    if (memory) vkFreeMemory(device, memory, NULL);
    return status;
}
#endif
