// SPDX-License-Identifier: AGPL-3.0-only
// Only the paired host UI supplies handles. The Guest cannot access this fd.
#include <android/hardware_buffer.h>
#include <errno.h>

int openavm_lock_display(int socket, uint32_t width, uint32_t height,
                         AHardwareBuffer **out, void **pixels) {
    AHardwareBuffer *buffer = NULL;
    int rc = AHardwareBuffer_recvHandleFromUnixSocket(socket, &buffer);
    if (rc != 0) return rc;
    if (!buffer) return -EINVAL;
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(buffer, &desc);
    if (desc.width != width || desc.height != height || desc.layers != 1 ||
        desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM || desc.stride != width ||
        (desc.usage & AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT) ||
        (desc.usage & AHARDWAREBUFFER_USAGE_CPU_WRITE_MASK) != AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN) {
        AHardwareBuffer_release(buffer);
        return -EINVAL;
    }
    // ImageWriter's acquire fence has been waited by the owner.
    rc = AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, pixels);
    if (rc != 0) {
        AHardwareBuffer_release(buffer);
        return rc;
    }
    *out = buffer;
    return 0;
}

int openavm_unlock_display(AHardwareBuffer *buffer) {
    // NULL waits for the CPU write to finish before the UI queues the image.
    int rc = AHardwareBuffer_unlock(buffer, NULL);
    AHardwareBuffer_release(buffer);
    return rc;
}
