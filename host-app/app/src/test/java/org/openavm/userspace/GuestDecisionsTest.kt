package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GuestDecisionsTest {
    private fun expected(source: String, target: String, kind: String, permission: String): PolicyAnswer =
        platformCases.single {
            it.source == source && it.target == target && it.kind == kind && it.permission == permission
        }.expected

    @Test
    fun memfdSelectionBelongsToGuestInit() {
        val memfd = "u:object_r:use_memfd_prop:s0"
        assertEquals(PolicyAnswer.ALLOW, expected("u:r:init:s0", memfd, "property_service", "set"))
        for (domain in listOf("u:r:vendor_init:s0", "u:r:system_server:s0")) {
            assertEquals(PolicyAnswer.DENY, expected(domain, memfd, "property_service", "set"))
        }
        assertEquals(PolicyAnswer.ALLOW, expected("u:r:system_server:s0", memfd, "file", "read"))
    }

    @Test
    fun meminfoIsReadOnlyAfterServerSpecialization() {
        val meminfo = "u:object_r:proc_meminfo:s0"
        val server = "u:r:system_server:s0"
        for (permission in listOf("open", "read")) {
            assertEquals(PolicyAnswer.DENY, expected("u:r:zygote:s0", meminfo, "file", permission))
            assertEquals(PolicyAnswer.DENY, expected("u:r:system_server_startup:s0", meminfo, "file", permission))
            assertEquals(PolicyAnswer.ALLOW, expected(server, meminfo, "file", permission))
        }
        for (domain in listOf("u:r:zygote:s0", "u:r:system_server_startup:s0", server)) {
            assertEquals(PolicyAnswer.DENY, expected(domain, meminfo, "file", "write"))
        }
    }

    @Test
    fun serverNeedsBothDomainChangesBeforeServing() {
        val zygote = "u:r:zygote:s0"
        val startup = "u:r:system_server_startup:s0"
        val server = "u:r:system_server:s0"
        assertEquals(PolicyAnswer.DENY, expected(zygote, server, "process", "dyntransition"))
        assertEquals(PolicyAnswer.ALLOW, expected(zygote, startup, "process", "dyntransition"))
        assertEquals(PolicyAnswer.ALLOW, expected(startup, server, "process", "dyntransition"))
        for (domain in listOf(zygote, startup, server)) {
            val access = if (domain == server) PolicyAnswer.ALLOW else PolicyAnswer.DENY
            assertEquals(access, expected(domain, "u:r:servicemanager:s0", "binder", "call"))
            assertEquals(access, expected(domain, "u:object_r:system_prop:s0", "property_service", "set"))
            assertEquals(access, expected(domain, "u:object_r:system_server_dumper_service:s0", "service_manager", "add"))
            assertEquals(access, expected(domain, "u:object_r:apex_service:s0", "service_manager", "find"))
        }
        assertEquals(PolicyAnswer.ALLOW, expected(server, "u:r:apexd:s0", "binder", "call"))
        assertEquals(PolicyAnswer.ALLOW, expected("u:r:apexd:s0", server, "binder", "transfer"))
    }

    @Test
    fun systemServerCanFindButCannotPublishSuspendServices() {
        val provider = "u:r:system_suspend:s0"
        val server = "u:r:system_server:s0"
        for (name in listOf("hal_system_suspend", "system_suspend_control", "system_suspend_control_internal")) {
            val target = "u:object_r:${name}_service:s0"
            assertEquals(PolicyAnswer.ALLOW, expected(provider, target, "service_manager", "add"))
            assertEquals(PolicyAnswer.ALLOW, expected(server, target, "service_manager", "find"))
            assertEquals(PolicyAnswer.DENY, expected(server, target, "service_manager", "add"))
        }
        for (permission in listOf("call", "transfer")) {
            assertEquals(PolicyAnswer.ALLOW, expected(server, provider, "binder", permission))
            assertEquals(PolicyAnswer.ALLOW, expected(provider, server, "binder", permission))
        }
    }

    @Test
    fun compositorFindsGraphicsHalsAndPublishesOnlyItsOwnDisplayInterface() {
        val flinger = "u:r:surfaceflinger:s0"
        val server = "u:r:system_server:s0"
        val compositor = "u:object_r:surfaceflinger_service:s0"
        val display = "u:object_r:display_service:s0"
        assertEquals(PolicyAnswer.ALLOW, expected(flinger, compositor, "service_manager", "add"))
        assertEquals(PolicyAnswer.ALLOW, expected(server, compositor, "service_manager", "find"))
        assertEquals(PolicyAnswer.DENY, expected(server, compositor, "service_manager", "add"))
        assertEquals(PolicyAnswer.ALLOW, expected(server, display, "service_manager", "add"))
        assertEquals(PolicyAnswer.DENY, expected(flinger, display, "service_manager", "add"))
        for (hal in listOf("u:object_r:hal_graphics_composer_service:s0", "u:object_r:hal_graphics_allocator_service:s0")) {
            assertEquals(PolicyAnswer.ALLOW, expected(flinger, hal, "service_manager", "find"))
            assertEquals(PolicyAnswer.DENY, expected(flinger, hal, "service_manager", "add"))
        }
    }

    @Test
    fun compositorUsesTheExistingBinderDeviceWithoutManagerOrAdminPrivileges() {
        val flinger = "u:r:surfaceflinger:s0"
        val server = "u:r:system_server:s0"
        val device = "u:object_r:binder_device:s0"
        assertEquals(PolicyAnswer.ALLOW, expected(flinger, flinger, "capability", "sys_nice"))
        assertEquals(PolicyAnswer.DENY, expected(flinger, flinger, "capability", "sys_admin"))
        assertEquals(PolicyAnswer.DENY, expected(flinger, flinger, "binder", "set_context_mgr"))
        assertEquals(PolicyAnswer.DENY, expected(flinger, device, "chr_file", "create"))
        for (permission in listOf("open", "read", "write", "ioctl", "map")) {
            assertEquals(PolicyAnswer.ALLOW, expected(flinger, device, "chr_file", permission))
        }
        for (peer in listOf(server, "u:r:servicemanager:s0")) {
            for (permission in listOf("call", "transfer")) {
                assertEquals(PolicyAnswer.ALLOW, expected(flinger, peer, "binder", permission))
                assertEquals(PolicyAnswer.ALLOW, expected(peer, flinger, "binder", permission))
            }
        }
        assertEquals(PolicyAnswer.ALLOW, expected(flinger, server, "fd", "use"))
        assertEquals(PolicyAnswer.ALLOW, expected(server, flinger, "fd", "use"))
    }

    @Test
    fun signingAndSnapshotRolesKeepLimitedAccess() {
        val map = "u:object_r:keystore2_key_contexts_file:s0"
        val key = "u:object_r:odsign_key:s0"
        val volume = "u:object_r:vold_service:s0"
        assertEquals(PolicyAnswer.ALLOW, expected("u:r:keystore:s0", map, "file", "read"))
        assertEquals(PolicyAnswer.DENY, expected("u:r:keystore:s0", map, "file", "write"))
        assertEquals(PolicyAnswer.ALLOW, expected("u:r:odsign:s0", key, "keystore2_key", "use"))
        assertEquals(PolicyAnswer.DENY, expected("u:r:odsign:s0", key, "keystore2_key", "manage_blob"))
        assertEquals(PolicyAnswer.ALLOW, expected("u:r:apexd:s0", volume, "service_manager", "find"))
        assertEquals(PolicyAnswer.DENY, expected("u:r:apexd:s0", volume, "service_manager", "add"))
    }

    @Test
    fun requiresTheRealParentAndSecureExecForPostFsServices() {
        val services = listOf(
            "init" to "odsign", "odsign" to "odrefresh", "init" to "apexd",
            "init" to "system_suspend", "init" to "surfaceflinger",
        )
        for ((parent, child) in services) {
            val source = "u:r:$parent:s0"
            val domain = "u:r:$child:s0"
            val executable = "u:object_r:${child}_exec:s0"
            assertEquals(PolicyAnswer.ALLOW, expected(source, executable, "file", "execute"))
            assertEquals(PolicyAnswer.ALLOW, expected(domain, executable, "file", "entrypoint"))
            assertEquals(PolicyAnswer.ALLOW, expected(source, domain, "process", "transition"))
            assertEquals(PolicyAnswer.DENY, expected(source, domain, "process", "noatsecure"))
        }
        assertFalse(platformCases.any { "snapshotde" in it.source || "snapshotde" in it.target })
    }

    @Test
    fun testsTheActualPropertyOwnersAndKeystoreClient() {
        fun property(domain: String, type: String) =
            expected("u:r:$domain:s0", "u:object_r:${type}_prop:s0", "property_service", "set")
        assertEquals(PolicyAnswer.ALLOW, property("odsign", "odsign"))
        assertEquals(PolicyAnswer.DENY, property("odrefresh", "odsign"))
        assertEquals(PolicyAnswer.ALLOW, property("apexd", "apexd"))
        assertEquals(PolicyAnswer.DENY, property("odsign", "apexd"))
        assertEquals(PolicyAnswer.ALLOW, property("init", "keystore_listen"))
        assertEquals(PolicyAnswer.DENY, property("odsign", "keystore_listen"))
        val source = "u:r:odsign:s0"
        assertEquals(PolicyAnswer.ALLOW, expected(source, "u:r:keystore:s0", "binder", "call"))
        assertEquals(
            PolicyAnswer.ALLOW,
            expected(source, "u:object_r:keystore_service:s0", "service_manager", "find"),
        )
        assertEquals(
            PolicyAnswer.DENY,
            expected(source, "u:object_r:hal_keymint_service:s0", "service_manager", "find"),
        )
    }
}
