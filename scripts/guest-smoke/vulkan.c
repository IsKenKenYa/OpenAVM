/* SPDX-License-Identifier: AGPL-3.0-only */
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include "../userspace/guest-vulkan-queue.h"
#include "vulkan-buffer.h"

/* Exposed device class and extensions are hints, not proof of hardware presentation. */
static const char *kind(VkPhysicalDeviceType type) {
    switch (type) {
        case VK_PHYSICAL_DEVICE_TYPE_CPU: return "CPU";
        case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return "integrated";
        case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: return "discrete";
        case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: return "virtual";
        default: return "other";
    }
}

static void describe(VkPhysicalDevice gpu, char *text, size_t size) {
    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(gpu, &props);
    uint32_t n = 0;
    const char *ahb = "?", *sync = "?";
    if (vkEnumerateDeviceExtensionProperties(gpu, NULL, &n, NULL) == VK_SUCCESS && n && n <= 1024) {
        VkExtensionProperties *ext = calloc(n, sizeof *ext);
        if (ext && vkEnumerateDeviceExtensionProperties(gpu, NULL, &n, ext) == VK_SUCCESS) {
            ahb = sync = "no";
            for (uint32_t i = 0; i < n; ++i) {
                if (!strcmp(ext[i].extensionName, "VK_ANDROID_external_memory_android_hardware_buffer")) ahb = "yes";
                if (!strcmp(ext[i].extensionName, VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME)) sync = "yes";
            }
        }
        free(ext);
    }
    struct queue_report report = { .check_buffer = check_buffer };
    int ok = inspect_queue(gpu, &report);
    const char *result = !ok ? "invalid device" : !report.graphics ? "no graphics queue" :
        !report.queue ? "queue unavailable" : report.readback;
    snprintf(text, size, "Vulkan %u.%u (%s), 4x4 transfer: %s\n64 KiB copy: %s\nAHB: %s, semaphore FD: %s",
             VK_API_VERSION_MAJOR(props.apiVersion), VK_API_VERSION_MINOR(props.apiVersion),
             kind(props.deviceType), result, report.buffer ? report.buffer : "skipped", ahb, sync);
}

JNIEXPORT jstring JNICALL Java_org_openavm_guestsmoke_MainActivity_vulkanInfo(
        JNIEnv *env, jclass cls) {
    (void)cls;
    const VkInstanceCreateInfo info = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    VkInstance instance = VK_NULL_HANDLE;
    VkResult rc = vkCreateInstance(&info, NULL, &instance);
    char text[192];
    if (rc != VK_SUCCESS) {
        snprintf(text, sizeof text, "Vulkan: create failed (%d)", rc);
    } else {
        uint32_t count = 1;
        VkPhysicalDevice first = VK_NULL_HANDLE;
        rc = vkEnumeratePhysicalDevices(instance, &count, &first);
        if ((rc == VK_SUCCESS || rc == VK_INCOMPLETE) && count && first) {
            describe(first, text, sizeof text);
        } else {
            snprintf(text, sizeof text, "Vulkan: no device (enumerate %d)", rc);
        }
        vkDestroyInstance(instance, NULL);
    }
    return (*env)->NewStringUTF(env, text);
}
