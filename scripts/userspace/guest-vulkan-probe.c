/* SPDX-License-Identifier: AGPL-3.0-only */
/* Guest-only Vulkan 1.0 diagnostic. No extensions, surfaces or external buffers. */
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <vulkan/vulkan.h>
#include "guest-vulkan-queue.h"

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
