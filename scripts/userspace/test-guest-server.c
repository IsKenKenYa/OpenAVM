/* SPDX-License-Identifier: AGPL-3.0-only */
#include <assert.h>
#include <stdio.h>
#include "guest-server.h"

int main(void) {
    const char area[] = PROP_DIRECTORY "u:object_r:dalvik_config_prop:s0";
    assert(!strcmp(server_property_label(area), "u:object_r:dalvik_config_prop:s0"));
    assert(!server_property_label(PROP_DIRECTORY "property_info"));
    assert(!server_property_label(PROP_DIRECTORY "u:object_r:system_file:s0"));
    assert(!server_property_label(PROP_DIRECTORY "u:object_r:abc_prop:s0/other"));
    assert(!server_property_label(PROP_DIRECTORY "u:object_r:abc_prop:s0:c1"));
    assert(!server_property_label("u:object_r:system_prop:s0"));
    assert(!strcmp(server_property_label(PROP_DIRECTORY "u:object_r:exported_default_prop:s0"),
                   "u:object_r:exported_default_prop:s0"));
    assert(flinger_driver_index("/system/lib64/libEGL_angle.so") == 0);
    assert(flinger_driver_index("/system/lib64/libGLESv1_CM_angle.so") == 1);
    assert(flinger_driver_index("/system/lib64/libGLESv2_angle.so") == 2);
    assert(flinger_driver_index("/vendor/lib64/hw/vulkan.pastel.so") == 3);
    assert(flinger_driver_index("/vendor/lib64/libhardware.so") == 4);
    assert(flinger_driver_index("/vendor/lib64/libc++.so") == 5);
    assert(flinger_driver_index("/vendor/lib64/libcutils.so") == 6);
    assert(flinger_driver_index("/vendor/lib64/libbase.so") == 7);
    assert(flinger_driver_index("/vendor/lib64/libbinder.so") < 0);
    assert(flinger_driver_index("/vendor/lib64/hw/vulkan.mali.so") < 0);
    assert(flinger_driver_index("/vendor/lib64/hw/../hw/vulkan.pastel.so") < 0);
    assert(flinger_driver_index("/system/lib64/vulkan.pastel.so") < 0);
    assert(flinger_driver_index(NULL) < 0);
    assert(flinger_driver_index("/vendor/lib64/libGLESv2_angle.so") < 0);
    assert(flinger_driver_index("/system/lib64/libEGL_angle.so.bak") < 0);
    assert(flinger_driver_index("/system/lib64/../lib64/libEGL_angle.so") < 0);
    assert(flinger_driver_index("/system/lib64/libEGL.so") < 0);
    const uint64_t flags = 0x1200011;
    assert(server_clone_shape(flags, 0, 0, 0, 0x1000));
    for (unsigned bit = 0; bit < 64; ++bit)
        assert(!server_clone_shape(flags ^ (UINT64_C(1) << bit), 0, 0, 0, 0x1000));
    assert(!server_clone_shape(flags, 1, 0, 0, 4));
    assert(!server_clone_shape(flags, 0, 1, 0, 4));
    assert(!server_clone_shape(flags, 0, 0, 1, 4));
    assert(!server_clone_shape(flags, 0, 0, 0, 0));
    assert(!server_clone_shape(flags, 0, 0, 0, 5));
    assert(server_child_tid(0x1000, 0x1010, UINT32_MAX));
    assert(!server_child_tid(0x1000, 0x1010, 18968));
    assert(!server_child_tid(0x1000, 0x1020, UINT32_MAX));
    assert(!server_child_tid(0, 16, UINT32_MAX));
    assert(!server_child_tid(UINT64_MAX - 7, 8, UINT32_MAX));
    const char z[] = "u:r:zygote:s0";
    assert(server_next_context(z, server_startup, sizeof server_startup) == server_startup);
    assert(server_next_context(server_startup, server_domain, sizeof server_domain) == server_domain);
    assert(!server_next_context(z, server_domain, sizeof server_domain));
    assert(!server_next_context(server_domain, server_startup, sizeof server_startup));
    assert(!server_next_context(server_startup, server_startup, sizeof server_startup));
    assert(!server_next_context("u:r:init:s0", server_startup, sizeof server_startup));
    assert(!server_next_context(z, server_startup, sizeof server_startup - 1));
    assert(!server_next_context(z, server_startup, sizeof server_startup + 1));
    char buf[sizeof server_domain];
    memcpy(buf, server_domain, sizeof buf);
    buf[7] = 0;
    assert(!server_next_context(server_startup, buf, sizeof buf));
    puts("Guest system_server clone shape and SELinux sequence passed");
    return 0;
}
