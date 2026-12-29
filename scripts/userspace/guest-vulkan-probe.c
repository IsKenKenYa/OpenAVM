/* SPDX-License-Identifier: AGPL-3.0-only */
/* Guest-only Vulkan 1.0 diagnostic. No extensions, surfaces or external buffers. */
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <vulkan/vulkan.h>
#include "guest-vulkan-readback.h"

struct queue_report {
    int cpu;
    int graphics;
    VkResult create;
    int queue;
    const char *readback;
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
    const VkDeviceCreateInfo device_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &queue_info,
    };
    VkDevice device = VK_NULL_HANDLE;
    report->create = vkCreateDevice(physical, &device_info, NULL, &device);
    if (report->create != VK_SUCCESS) return 1;
    if (device == VK_NULL_HANDLE) return 0;
    VkQueue queue = VK_NULL_HANDLE;
    vkGetDeviceQueue(device, index, 0, &queue);
    report->queue = queue != VK_NULL_HANDLE;
    if (report->queue) report->readback = check_readback(physical, device, index, queue);
    vkDestroyDevice(device, NULL);
    return 1;
}

int main(void) {
    const VkInstanceCreateInfo info = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    VkInstance instance = VK_NULL_HANDLE;
    VkResult create = vkCreateInstance(&info, NULL, &instance);
    if (create != VK_SUCCESS) {
        if (printf("OPENAVM_VULKAN_V1 create=%d enumerate=skipped devices=0\n", (int)create) < 0)
            return EXIT_FAILURE;
        return fflush(stdout) == 0 ? EXIT_SUCCESS : EXIT_FAILURE;
    }
    if (instance == VK_NULL_HANDLE) return EXIT_FAILURE;

    struct queue_report report = {0};
    uint32_t count = 0;
    VkResult result = vkEnumeratePhysicalDevices(instance, &count, NULL);
    if (result == VK_SUCCESS && count) {
        const uint32_t capacity = count > 64 ? 64 : count;
        VkPhysicalDevice *devices = calloc(capacity, sizeof *devices);
        if (!devices) {
            vkDestroyInstance(instance, NULL);
            return EXIT_FAILURE;
        }
        count = capacity;
        result = vkEnumeratePhysicalDevices(instance, &count, devices);
        if (result == VK_SUCCESS) {
            int valid = count <= capacity;
            for (uint32_t i = 0; valid && i < count; ++i) valid = devices[i] != VK_NULL_HANDLE;
            if (!valid || (count && !inspect_queue(devices[0], &report))) {
                free(devices);
                vkDestroyInstance(instance, NULL);
                return EXIT_FAILURE;
            }
        }
        free(devices);
    }
    vkDestroyInstance(instance, NULL);
    if (result != VK_SUCCESS) count = 0;
    if (printf("OPENAVM_VULKAN_V1 create=0 enumerate=%d devices=%" PRIu32,
               (int)result, count) < 0) return EXIT_FAILURE;
    if (count) {
        if (printf(" cpu=%d graphics=%d createDevice=", report.cpu, report.graphics) < 0)
            return EXIT_FAILURE;
        if (report.graphics) {
            if (printf("%d", (int)report.create) < 0) return EXIT_FAILURE;
        } else if (fputs("skipped", stdout) == EOF) return EXIT_FAILURE;
        if (printf(" queue=%d", report.queue) < 0) return EXIT_FAILURE;
        if (report.queue && printf(" readback=%s", report.readback) < 0) return EXIT_FAILURE;
    }
    if (putchar('\n') == EOF) return EXIT_FAILURE;
    return fflush(stdout) == 0 ? EXIT_SUCCESS : EXIT_FAILURE;
}
