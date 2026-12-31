/* SPDX-License-Identifier: AGPL-3.0-only */
#include <jni.h>
#include <android/sync.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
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

static int can_export_sync(VkPhysicalDevice gpu) {
    VkPhysicalDeviceExternalSemaphoreInfo request = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO,
        .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
    };
    VkExternalSemaphoreProperties caps = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES,
    };
    vkGetPhysicalDeviceExternalSemaphoreProperties(gpu, &request, &caps);
    return (caps.externalSemaphoreFeatures & VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT) != 0;
}

// Request a real binary semaphore payload and verify the exported Android
// sync_file. Do not call vkQueueWaitIdle until after the bounded poll.
static const char *check_sync(VkDevice device, VkQueue queue) {
    PFN_vkGetSemaphoreFdKHR get_fd = (PFN_vkGetSemaphoreFdKHR)
        vkGetDeviceProcAddr(device, "vkGetSemaphoreFdKHR");
    if (!get_fd) return "no export";
    const VkExportSemaphoreCreateInfo output = {
        .sType = VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
    };
    const VkSemaphoreCreateInfo create = {
        .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, .pNext = &output,
    };
    VkSemaphore sem;
    if (vkCreateSemaphore(device, &create, NULL, &sem) != VK_SUCCESS) return "create";
    const VkSubmitInfo submit = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .signalSemaphoreCount = 1, .pSignalSemaphores = &sem,
    };
    const char *status = "submit";
    if (vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE) == VK_SUCCESS) {
        const VkSemaphoreGetFdInfoKHR info = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR, .semaphore = sem,
            .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
        };
        int fd = -1;
        status = "export";
        if (get_fd(device, &info, &fd) == VK_SUCCESS && fd >= 0) {
            struct pollfd fence = { .fd = fd, .events = POLLIN };
            const int ready = poll(&fence, 1, 2000);
            status = ready == 0 ? "timeout" : "poll";
            if (ready == 1 && fence.revents == POLLIN) {
                struct sync_file_info *file = sync_file_info(fd);
                status = file && file->status == 1 && file->num_fences ? "signaled" : "invalid";
                if (file) sync_file_info_free(file);
            }
            close(fd);
        }
        if (vkQueueWaitIdle(queue) != VK_SUCCESS) status = "wait";
    }
    vkDestroySemaphore(device, sem, NULL);
    return status;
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
    const int exportable = props.apiVersion >= VK_API_VERSION_1_1 && !strcmp(sync, "yes")
        && can_export_sync(gpu);
    struct queue_report report = {
        .check_buffer = check_buffer, .check_sync = exportable ? check_sync : NULL,
    };
    int ok = inspect_queue(gpu, &report);
    const char *result = !ok ? "invalid device" : !report.graphics ? "no graphics queue" :
        !report.queue ? "queue unavailable" : report.readback;
    snprintf(text, size, "Vulkan %u.%u (%s), 4x4 fence: %s\n64 KiB copy x2: %s\nAHB: %s, semaphore FD: %s",
             VK_API_VERSION_MAJOR(props.apiVersion), VK_API_VERSION_MINOR(props.apiVersion),
             kind(props.deviceType), result, report.buffer ? report.buffer : "skipped", ahb,
             report.sync ? report.sync : exportable ? "skipped" : "unsupported");
}

JNIEXPORT jstring JNICALL Java_org_openavm_guestsmoke_MainActivity_vulkanInfo(
        JNIEnv *env, jclass cls) {
    (void)cls;
    const VkApplicationInfo app = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .apiVersion = VK_API_VERSION_1_1,
    };
    const VkInstanceCreateInfo info = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app,
    };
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
