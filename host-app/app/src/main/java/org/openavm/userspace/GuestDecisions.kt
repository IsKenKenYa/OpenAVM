package org.openavm.userspace

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 输入来自本轮 secilc 或摘要已验证的缓存。策略路径和判定项均固定。 */
internal enum class PolicyAnswer(val code: Int) {
    ALLOW(0), DENY(1), INVALID(2),
}

internal fun policyAnswer(output: GuestOutput): PolicyAnswer? = PolicyAnswer.entries.singleOrNull {
    !output.timedOut && it.code == output.exitCode && output.output == "${it.name}\n"
}

internal data class PolicyCase(
    val source: String,
    val target: String,
    val kind: String,
    val permission: String,
    val expected: PolicyAnswer,
)

private val sampleCases = listOf(
    PolicyCase("probe_u:probe_r:probe_client:s0", "probe_u:object_r:probe_service:s0", "service_manager", "find", PolicyAnswer.ALLOW),
    PolicyCase("probe_u:probe_r:probe_client:s0", "probe_u:object_r:probe_service:s0", "service_manager", "add", PolicyAnswer.DENY),
    PolicyCase("unknown", "probe_u:object_r:probe_service:s0", "service_manager", "find", PolicyAnswer.INVALID),
)

// apexd --snapshotde belongs to the apexd domain. odrefresh is a child of
// odsign, so testing an init -> odrefresh transition would check a different path.
internal fun executionChecks(parent: String, service: String): List<PolicyCase> {
    val source = "u:r:$parent:s0"
    val domain = "u:r:$service:s0"
    val file = "u:object_r:${service}_exec:s0"
    return listOf(
        PolicyCase(source, file, "file", "execute", PolicyAnswer.ALLOW),
        PolicyCase(domain, file, "file", "entrypoint", PolicyAnswer.ALLOW),
        PolicyCase(source, domain, "process", "transition", PolicyAnswer.ALLOW),
        PolicyCase(source, domain, "process", "noatsecure", PolicyAnswer.DENY),
    )
}

// The original Zygote specializes its child without exec. Check the two
// dyntransitions and distinguish them from the later service permissions.
private fun systemServerChecks(): List<PolicyCase> = buildList {
    val zygote = "u:r:zygote:s0"
    val startup = "u:r:system_server_startup:s0"
    val server = "u:r:system_server:s0"
    val memfd = "u:object_r:use_memfd_prop:s0"
    val meminfo = "u:object_r:proc_meminfo:s0"
    add(PolicyCase("u:r:init:s0", memfd, "property_service", "set", PolicyAnswer.ALLOW))
    add(PolicyCase("u:r:vendor_init:s0", memfd, "property_service", "set", PolicyAnswer.DENY))
    add(PolicyCase(server, memfd, "property_service", "set", PolicyAnswer.DENY))
    add(PolicyCase(server, memfd, "file", "read", PolicyAnswer.ALLOW))
    add(PolicyCase(zygote, zygote, "process", "fork", PolicyAnswer.ALLOW))
    add(PolicyCase(zygote, zygote, "process", "setcurrent", PolicyAnswer.ALLOW))
    add(PolicyCase(zygote, startup, "process", "dyntransition", PolicyAnswer.ALLOW))
    add(PolicyCase(zygote, server, "process", "dyntransition", PolicyAnswer.DENY))
    add(PolicyCase(startup, startup, "process", "setcurrent", PolicyAnswer.ALLOW))
    add(PolicyCase(startup, server, "process", "dyntransition", PolicyAnswer.ALLOW))
    for (domain in listOf(zygote, startup, server)) {
        val answer = if (domain == server) PolicyAnswer.ALLOW else PolicyAnswer.DENY
        add(PolicyCase(domain, meminfo, "file", "open", answer))
        add(PolicyCase(domain, meminfo, "file", "read", answer))
        add(PolicyCase(domain, meminfo, "file", "write", PolicyAnswer.DENY))
        add(PolicyCase(domain, "u:r:servicemanager:s0", "binder", "call", answer))
        add(PolicyCase(domain, "u:object_r:system_prop:s0", "property_service", "set", answer))
        add(PolicyCase(domain, "u:object_r:system_server_dumper_service:s0", "service_manager", "add", answer))
        add(PolicyCase(domain, "u:object_r:apex_service:s0", "service_manager", "find", answer))
    }
    add(PolicyCase(server, "u:r:apexd:s0", "binder", "call", PolicyAnswer.ALLOW))
    add(PolicyCase("u:r:apexd:s0", server, "binder", "transfer", PolicyAnswer.ALLOW))
    val hardware = "u:object_r:hwbinder_device:s0"
    for (permission in listOf("open", "read", "write", "ioctl", "map", "getattr")) {
        add(PolicyCase(server, hardware, "chr_file", permission, PolicyAnswer.ALLOW))
    }
    add(PolicyCase(server, hardware, "chr_file", "create", PolicyAnswer.DENY))
}

private fun systemSuspendChecks(): List<PolicyCase> = buildList {
    addAll(executionChecks("init", "system_suspend"))
    val provider = "u:r:system_suspend:s0"
    val server = "u:r:system_server:s0"
    val services = listOf(
        "u:object_r:hal_system_suspend_service:s0",
        "u:object_r:system_suspend_control_service:s0",
        "u:object_r:system_suspend_control_internal_service:s0",
    )
    for (service in services) {
        add(PolicyCase(provider, service, "service_manager", "add", PolicyAnswer.ALLOW))
        add(PolicyCase(server, service, "service_manager", "find", PolicyAnswer.ALLOW))
        add(PolicyCase(server, service, "service_manager", "add", PolicyAnswer.DENY))
    }
    for (permission in listOf("call", "transfer")) {
        add(PolicyCase(server, provider, "binder", permission, PolicyAnswer.ALLOW))
        add(PolicyCase(provider, server, "binder", permission, PolicyAnswer.ALLOW))
    }
}

// SurfaceFlinger and SurfaceFlingerAIDL share a label. The framework
// display service and the two graphics HALs have different publishers.
private fun surfaceFlingerChecks(): List<PolicyCase> = buildList {
    addAll(executionChecks("init", "surfaceflinger"))
    val flinger = "u:r:surfaceflinger:s0"
    val server = "u:r:system_server:s0"
    val compositor = "u:object_r:surfaceflinger_service:s0"
    val display = "u:object_r:display_service:s0"
    add(PolicyCase(flinger, flinger, "capability", "sys_nice", PolicyAnswer.ALLOW))
    add(PolicyCase(flinger, flinger, "capability", "sys_admin", PolicyAnswer.DENY))
    add(PolicyCase(flinger, compositor, "service_manager", "add", PolicyAnswer.ALLOW))
    add(PolicyCase(server, compositor, "service_manager", "find", PolicyAnswer.ALLOW))
    add(PolicyCase(server, compositor, "service_manager", "add", PolicyAnswer.DENY))
    add(PolicyCase(server, display, "service_manager", "add", PolicyAnswer.ALLOW))
    add(PolicyCase(flinger, display, "service_manager", "add", PolicyAnswer.DENY))
    for (hal in listOf("hal_graphics_composer", "hal_graphics_allocator")) {
        val service = "u:object_r:${hal}_service:s0"
        add(PolicyCase(flinger, service, "service_manager", "find", PolicyAnswer.ALLOW))
        add(PolicyCase(flinger, service, "service_manager", "add", PolicyAnswer.DENY))
    }

    val device = "u:object_r:binder_device:s0"
    for (permission in listOf("open", "read", "write", "ioctl", "map")) {
        add(PolicyCase(flinger, device, "chr_file", permission, PolicyAnswer.ALLOW))
    }
    add(PolicyCase(flinger, device, "chr_file", "create", PolicyAnswer.DENY))
    add(PolicyCase(flinger, flinger, "binder", "set_context_mgr", PolicyAnswer.DENY))
    for (peer in listOf("u:r:servicemanager:s0", server)) {
        for (permission in listOf("call", "transfer")) {
            add(PolicyCase(flinger, peer, "binder", permission, PolicyAnswer.ALLOW))
            add(PolicyCase(peer, flinger, "binder", permission, PolicyAnswer.ALLOW))
        }
    }
    add(PolicyCase(server, flinger, "fd", "use", PolicyAnswer.ALLOW))
    add(PolicyCase(flinger, server, "fd", "use", PolicyAnswer.ALLOW))
}

internal val platformCases = listOf(
    PolicyCase("u:r:init:s0", "u:r:init:s0", "process", "setexec", PolicyAnswer.ALLOW),
    PolicyCase("u:r:init:s0", "u:object_r:init_exec:s0", "file", "execute", PolicyAnswer.ALLOW),
    PolicyCase("u:r:vendor_init:s0", "u:object_r:init_exec:s0", "file", "entrypoint", PolicyAnswer.ALLOW),
    PolicyCase("u:r:init:s0", "u:r:vendor_init:s0", "process", "noatsecure", PolicyAnswer.DENY),
    PolicyCase("u:r:shell:s0", "u:r:vendor_init:s0", "process", "transition", PolicyAnswer.DENY),
    PolicyCase("u:r:init:s0", "u:r:vendor_init:s0", "process", "transition", PolicyAnswer.ALLOW),
    PolicyCase("u:r:init:s0", "u:r:ueventd:s0", "process", "transition", PolicyAnswer.ALLOW),
    PolicyCase("u:r:ueventd:s0", "u:r:ueventd:s0", "process", "fork", PolicyAnswer.ALLOW),
    PolicyCase("u:r:ueventd:s0", "u:object_r:init_exec:s0", "file", "entrypoint", PolicyAnswer.ALLOW),
    PolicyCase("u:r:init:s0", "u:r:ueventd:s0", "process", "noatsecure", PolicyAnswer.DENY),
    PolicyCase("u:r:shell:s0", "u:r:ueventd:s0", "process", "transition", PolicyAnswer.DENY),
    PolicyCase("u:r:init:s0", "u:r:servicemanager:s0", "process", "transition", PolicyAnswer.ALLOW),
    PolicyCase("u:r:servicemanager:s0", "u:r:servicemanager:s0", "binder", "set_context_mgr", PolicyAnswer.ALLOW),
    PolicyCase("u:r:init:s0", "u:object_r:hal_keymint_system_exec:s0", "file", "execute", PolicyAnswer.ALLOW),
    PolicyCase("u:r:hal_keymint_system:s0", "u:object_r:hal_keymint_system_exec:s0", "file", "entrypoint", PolicyAnswer.ALLOW),
    PolicyCase("u:r:init:s0", "u:r:hal_keymint_system:s0", "process", "transition", PolicyAnswer.ALLOW),
    PolicyCase("u:r:init:s0", "u:r:hal_keymint_system:s0", "process", "noatsecure", PolicyAnswer.DENY),
    PolicyCase("u:r:hal_keymint_system:s0", "u:object_r:hal_keymint_service:s0", "service_manager", "add", PolicyAnswer.ALLOW),
    PolicyCase("u:r:keystore:s0", "u:object_r:hal_keymint_service:s0", "service_manager", "find", PolicyAnswer.ALLOW),
    PolicyCase("u:r:keystore:s0", "u:object_r:hal_keymint_service:s0", "service_manager", "add", PolicyAnswer.DENY),
    PolicyCase("u:r:keystore:s0", "u:r:hal_keymint_system:s0", "binder", "call", PolicyAnswer.ALLOW),
    PolicyCase("u:r:hal_keymint_system:s0", "u:r:keystore:s0", "binder", "call", PolicyAnswer.DENY),
    PolicyCase("u:r:keystore:s0", "u:object_r:hwbinder_device:s0", "chr_file", "read", PolicyAnswer.ALLOW),
    PolicyCase("u:r:keystore:s0", "u:object_r:hwbinder_device:s0", "chr_file", "write", PolicyAnswer.ALLOW),
    PolicyCase("u:r:keystore:s0", "u:object_r:hwbinder_device:s0", "chr_file", "create", PolicyAnswer.DENY),
    PolicyCase("u:r:hal_keymint_system:s0", "u:object_r:hal_secureclock_service:s0", "service_manager", "add", PolicyAnswer.DENY),
    PolicyCase("u:r:shell:s0", "u:object_r:activity_service:s0", "service_manager", "add", PolicyAnswer.DENY),
    PolicyCase("unknown", "u:object_r:activity_service:s0", "service_manager", "add", PolicyAnswer.INVALID),
    PolicyCase("u:r:odsign:s0", "u:object_r:keystore_service:s0", "service_manager", "find", PolicyAnswer.ALLOW),
    PolicyCase("u:r:odsign:s0", "u:r:keystore:s0", "binder", "call", PolicyAnswer.ALLOW),
    PolicyCase("u:r:keystore:s0", "u:object_r:keystore2_key_contexts_file:s0", "file", "getattr", PolicyAnswer.ALLOW),
    PolicyCase("u:r:keystore:s0", "u:object_r:keystore2_key_contexts_file:s0", "file", "open", PolicyAnswer.ALLOW),
    PolicyCase("u:r:keystore:s0", "u:object_r:keystore2_key_contexts_file:s0", "file", "read", PolicyAnswer.ALLOW),
    PolicyCase("u:r:keystore:s0", "u:object_r:keystore2_key_contexts_file:s0", "file", "write", PolicyAnswer.DENY),
    PolicyCase("u:r:odsign:s0", "u:object_r:odsign_key:s0", "keystore2_key", "get_info", PolicyAnswer.ALLOW),
    PolicyCase("u:r:odsign:s0", "u:object_r:odsign_key:s0", "keystore2_key", "use", PolicyAnswer.ALLOW),
    PolicyCase("u:r:odsign:s0", "u:object_r:odsign_key:s0", "keystore2_key", "manage_blob", PolicyAnswer.DENY),
    PolicyCase("u:r:apexd:s0", "u:object_r:vold_service:s0", "service_manager", "find", PolicyAnswer.ALLOW),
    PolicyCase("u:r:apexd:s0", "u:object_r:vold_service:s0", "service_manager", "add", PolicyAnswer.DENY),
    PolicyCase("u:r:odsign:s0", "u:object_r:hal_keymint_service:s0", "service_manager", "find", PolicyAnswer.DENY),
    PolicyCase("u:r:odsign:s0", "u:object_r:odsign_prop:s0", "property_service", "set", PolicyAnswer.ALLOW),
    PolicyCase("u:r:odrefresh:s0", "u:object_r:odsign_prop:s0", "property_service", "set", PolicyAnswer.DENY),
    PolicyCase("u:r:init:s0", "u:object_r:keystore_listen_prop:s0", "property_service", "set", PolicyAnswer.ALLOW),
    PolicyCase("u:r:odsign:s0", "u:object_r:keystore_listen_prop:s0", "property_service", "set", PolicyAnswer.DENY),
    PolicyCase("u:r:apexd:s0", "u:object_r:apexd_prop:s0", "property_service", "set", PolicyAnswer.ALLOW),
    PolicyCase("u:r:odsign:s0", "u:object_r:apexd_prop:s0", "property_service", "set", PolicyAnswer.DENY),
) + executionChecks("init", "odsign") + executionChecks("odsign", "odrefresh") +
    executionChecks("init", "apexd") + systemServerChecks() + systemSuspendChecks() + surfaceFlingerChecks()

internal val platformCaseCount get() = platformCases.size

internal val allocatorCases = platformCases + executionChecks("init", "hal_graphics_allocator_default") + buildList {
    val allocator = "u:r:hal_graphics_allocator_default:s0"
    val manager = "u:r:servicemanager:s0"
    val flinger = "u:r:surfaceflinger:s0"
    val service = "u:object_r:hal_graphics_allocator_service:s0"
    val gpu = "u:object_r:gpu_device:s0"
    fun allow(source: String, target: String, kind: String, vararg permissions: String) {
        permissions.forEach { add(PolicyCase(source, target, kind, it, PolicyAnswer.ALLOW)) }
    }
    allow(allocator, allocator, "capability", "sys_nice")
    allow(allocator, "u:object_r:same_process_hal_file:s0", "file", "open", "read", "getattr", "map", "execute")
    allow(allocator, gpu, "dir", "search")
    for (device in listOf(gpu, "u:object_r:binder_device:s0")) {
        allow(allocator, device, "chr_file", "open", "read", "write", "getattr", "ioctl", "map")
        add(PolicyCase(allocator, device, "chr_file", "execute", PolicyAnswer.DENY))
    }
    allow(allocator, service, "service_manager", "add", "find")
    val mapper = "u:object_r:hal_graphics_mapper_service:s0"
    allow(manager, "u:object_r:vendor_service_contexts_file:s0", "file", "read", "open", "getattr", "map")
    allow(flinger, mapper, "service_manager", "find")
    add(PolicyCase(flinger, mapper, "service_manager", "add", PolicyAnswer.DENY))
    add(PolicyCase(flinger, "u:object_r:default_android_service:s0", "service_manager", "find", PolicyAnswer.DENY))
    // surfaceFlingerChecks already covers both find and add on this service.
    allow(allocator, manager, "binder", "call", "transfer")
    allow(manager, allocator, "binder", "transfer")
    allow(flinger, allocator, "binder", "call", "transfer")
    allow(allocator, flinger, "binder", "transfer")
    allow(flinger, allocator, "fd", "use")
    add(PolicyCase(manager, allocator, "binder", "call", PolicyAnswer.DENY))
    add(PolicyCase("u:r:shell:s0", service, "service_manager", "add", PolicyAnswer.DENY))
    add(PolicyCase(allocator, allocator, "capability", "sys_admin", PolicyAnswer.DENY))
}

internal suspend fun checkDecisions(
    context: Context, root: File, runId: String, sample: Boolean, allocator: Boolean = false,
    composer: Boolean = false,
): Boolean =
    withContext(Dispatchers.IO) {
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val directory = validateGuestRoot(context.noBackupFilesDir, root)
        val file = if (sample) "${GuestTask.POLICY_SAMPLE.name}.policy" else GuestPolicy.FILE
        val executable = context.applicationInfo.runnerPrefix() + "libopenavm_policy_query.so"
        require(!allocator || !sample)
        require(!composer || allocator)
        val cases = when {
            sample -> sampleCases
            composer -> composerCases
            allocator -> allocatorCases
            else -> platformCases
        }
        val kind = if (sample) "SAMPLE" else if (allocator) "ALLOCATOR" else "PLATFORM"
        val log = File(context.cacheDir, "guest-ACCESS_$kind.log")
        val trace = StringBuilder()
        var valid = true
        for (case in cases) {
            val args = listOf(case.source, case.target, case.kind, case.permission)
            val command = ProcessBuilder(listOf("/system/bin/linker64", executable, file) + args).directory(directory)
            command.environment().clear()
            val output = collectGuestOutput(command.start(), 5000L)
            val decision = policyAnswer(output)
            trace.appendLine("${args.joinToString(" ")} expected=${case.expected} got=$decision exit=${output.exitCode} timeout=${output.timedOut}")
            if (output.stderr.isNotBlank()) trace.appendLine(output.stderr.take(500))
            if (case.expected != decision) valid = false
            if (output.timedOut || decision == null) break
        }
        log.writeText("run=$runId valid=$valid\n$trace")
        valid
    }
