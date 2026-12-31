/* SPDX-License-Identifier: AGPL-3.0-only */
/* Shared by the standalone probe and the permission-free test APK. */
#ifndef OPENAVM_GUEST_VULKAN_QUEUE_H
#define OPENAVM_GUEST_VULKAN_QUEUE_H

#include "guest-vulkan-readback.h"

struct queue_report {
    int cpu;
    int graphics;
    VkResult create;
    int queue;
    const char *readback;
    // Optional extra check for the test APK, using the same queue and device.
    const char *(*check_buffer)(VkPhysicalDevice, VkDevice, uint32_t, VkQueue);
    const char *buffer;
    // Opt in only after checking the device's SYNC_FD export capability.
    const char *(*check_sync)(VkDevice, VkQueue);
    const char *sync;
};

/* Only inspect the first physical device. Never log its identity or handles. */
static int inspect_queue(VkPhysicalDevice physical, struct queue_report *report) {
    VkPhysicalDeviceProperties properties = {0};
    vkGetPhysicalDeviceProperties(physical, &properties);
    if (properties.apiVersion < VK_API_VERSION_1_0) return 0;
    report->cpu = properties.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU;

    VkQueueFamilyProperties families[64] = {0};
    uint32_t count = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(physical, &count, NULL);
    if (!count || count > sizeof families / sizeof families[0]) return 0;
    const uint32_t capacity = count;
    vkGetPhysicalDeviceQueueFamilyProperties(physical, &count, families);
    if (count != capacity) return 0;
    uint32_t index = 0;
    while (index < count && (!families[index].queueCount ||
                             !(families[index].queueFlags & VK_QUEUE_GRAPHICS_BIT))) ++index;
    if (index == count) return 1;

    report->graphics = 1;
    const float priority = 1.0f;
    const VkDeviceQueueCreateInfo queue_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = index,
        .queueCount = 1,
        .pQueuePriorities = &priority,
    };
    const char *sync_ext = VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME;
    const VkDeviceCreateInfo device_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &queue_info,
        .enabledExtensionCount = report->check_sync ? 1 : 0,
        .ppEnabledExtensionNames = report->check_sync ? &sync_ext : NULL,
    };
    VkDevice device = VK_NULL_HANDLE;
    report->create = vkCreateDevice(physical, &device_info, NULL, &device);
    if (report->create != VK_SUCCESS) return 1;
    if (device == VK_NULL_HANDLE) return 0;
    VkQueue queue = VK_NULL_HANDLE;
    vkGetDeviceQueue(device, index, 0, &queue);
    report->queue = queue != VK_NULL_HANDLE;
    if (report->queue) {
        report->readback = check_readback(physical, device, index, queue);
        if (report->check_buffer)
            report->buffer = report->check_buffer(physical, device, index, queue);
        if (report->check_sync) report->sync = report->check_sync(device, queue);
    }
    vkDestroyDevice(device, NULL);
    return 1;
}

#endif
