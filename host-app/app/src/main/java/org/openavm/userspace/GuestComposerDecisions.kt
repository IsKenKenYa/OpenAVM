package org.openavm.userspace

// Verify the extra Vendor domain on top of every existing graphics check.
// SurfaceFlinger's find/add decisions for IComposer are in surfaceFlingerChecks.
internal val composerCases = allocatorCases + executionChecks("init", "hal_graphics_composer_default") + buildList {
    val composer = "u:r:hal_graphics_composer_default:s0"
    val service = "u:object_r:hal_graphics_composer_service:s0"
    val flinger = "u:r:surfaceflinger:s0"
    val manager = "u:r:servicemanager:s0"
    val allocator = "u:r:hal_graphics_allocator_default:s0"
    val shell = "u:r:shell:s0"
    val gpu = "u:object_r:gpu_device:s0"
    val tmpfs = "u:object_r:hal_graphics_composer_server_tmpfs:s0"
    fun allow(source: String, target: String, kind: String, vararg permissions: String) {
        permissions.forEach { add(PolicyCase(source, target, kind, it, PolicyAnswer.ALLOW)) }
    }
    fun deny(source: String, target: String, kind: String, permission: String) {
        add(PolicyCase(source, target, kind, permission, PolicyAnswer.DENY))
    }

    deny(shell, composer, "process", "transition")
    allow(composer, composer, "capability", "sys_nice")
    deny(composer, composer, "capability", "sys_admin")
    allow(composer, composer, "netlink_kobject_uevent_socket", "create", "bind", "read")
    deny(composer, composer, "netlink_kobject_uevent_socket", "write")
    allow(composer, "u:object_r:same_process_hal_file:s0", "file", "open", "read", "getattr", "map", "execute")
    allow(composer, gpu, "dir", "search")
    for (device in listOf(gpu, "u:object_r:binder_device:s0")) {
        allow(composer, device, "chr_file", "open", "read", "write", "getattr", "ioctl", "map")
        deny(composer, device, "chr_file", "execute")
    }
    allow(composer, tmpfs, "file", "read", "write", "getattr", "map")
    deny(composer, tmpfs, "file", "execute")

    allow(composer, service, "service_manager", "add", "find")
    deny(shell, service, "service_manager", "add")
    deny(allocator, service, "service_manager", "add")
    deny(composer, "u:object_r:hal_graphics_allocator_service:s0", "service_manager", "add")
    allow(composer, "u:object_r:hal_graphics_allocator_service:s0", "service_manager", "find")
    allow(composer, "u:object_r:hal_graphics_mapper_service:s0", "service_manager", "find")
    allow(composer, allocator, "binder", "call", "transfer")
    allow(allocator, composer, "binder", "transfer")
    deny(allocator, composer, "binder", "call")
    deny(composer, "u:object_r:surfaceflinger_service:s0", "service_manager", "add")
    for (permission in listOf("add", "find")) {
        deny(composer, "u:object_r:default_android_service:s0", "service_manager", permission)
    }
    allow(composer, manager, "binder", "call", "transfer")
    allow(manager, composer, "binder", "transfer")
    deny(manager, composer, "binder", "call")
    deny(composer, composer, "binder", "set_context_mgr")

    // The original client must receive Composer callbacks. Guest policy
    // permission alone does not authorize a transaction or transfer an FD.
    allow(flinger, composer, "binder", "call", "transfer")
    allow(composer, flinger, "binder", "call", "transfer")
    allow(flinger, composer, "fd", "use")
    allow(composer, flinger, "fd", "use")
    allow(composer, allocator, "fd", "use")

    // The BitTube uses a private UNIX sequenced-packet pair. The server's
    // separate fd:use decision is already checked by surfaceFlingerChecks.
    allow(flinger, flinger, "unix_stream_socket", "create", "read", "write")
    allow("u:r:system_server:s0", flinger, "unix_stream_socket", "read", "write")
}
