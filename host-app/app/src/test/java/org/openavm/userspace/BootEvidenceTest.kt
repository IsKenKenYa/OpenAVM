package org.openavm.userspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BootEvidenceTest {
    private val standalone = "OPENAVM_POLICY pid=10275 version=33 generation=1"
    private val started = "<6>init: ... started service 'servicemanager' has pid 10275"
    private val exited = "<6>init: Service 'servicemanager' (pid 10275) exited with status 1"
    private val steps = listOf(
        "OPENAVM_EXEC pid=10275 context=u:r:servicemanager:s0 secure=1",
        "OPENAVM_ACCESS pid=10275 class=service_manager target=manager add=allow",
        "OPENAVM_BINDER pid=10275 handle=1 event=manager_ext",
        "OPENAVM_BINDER pid=10275 handle=1 event=looper",
        "OPENAVM_BINDER pid=10275 handle=1 event=poll_add",
    )

    @Test
    fun separatesStandaloneManagerFromTheLatestInitChild() {
        val trace = steps.joinToString("\n10275 getpid() = 10275\n")
        val parent = standalone.replace("10275", "10199")
        assertEquals("10275", managerPollPid(GuestTask.SERVICE_MANAGER, "$standalone\n$trace", ""))
        assertEquals("10275", managerPollPid(GuestTask.START_INIT, "$parent\n$trace", started))
        assertNull(managerPollPid(GuestTask.SERVICE_MANAGER, "$parent\n$trace", started))
        assertNull(managerPollPid(GuestTask.START_INIT, "$standalone\n$trace", ""))
        assertNull(managerPollPid(GuestTask.START_INIT, trace, started + "1"))
        assertNull(managerPollPid(GuestTask.START_INIT, trace, "$started\n$exited"))
        assertNull(managerPollPid(GuestTask.START_INIT, trace, "$started\n" + started.replace("10275", "10276")))
        assertNull(managerPollPid(GuestTask.READ_FINGERPRINT, trace, started))
        val oldService = "$started\n$exited".replace("10275", "10274")
        assertEquals("10275", managerPollPid(GuestTask.START_INIT, trace, "$oldService\n$started"))
    }

    @Test
    fun requiresEveryMarkerInOrderAndFromOnePidAndHandle() {
        fun reject(lines: List<String>) {
            val trace = "$standalone\n" + lines.joinToString("\n")
            assertNull(trace, managerPollPid(GuestTask.SERVICE_MANAGER, trace, ""))
        }
        for (i in steps.indices) {
            reject(steps.toMutableList().apply { removeAt(i) })
            reject(steps.toMutableList().apply { this[i] = this[i].replace("10275", "1027") })
            reject(steps.toMutableList().apply { this[i] = "prefix " + this[i] })
            if (i > 0) reject(steps.toMutableList().apply { add(i - 1, removeAt(i)) })
            if (i >= 2) reject(steps.toMutableList().apply { this[i] = this[i].replace("handle=1", "handle=2") })
        }
        for ((before, after) in listOf(
            "secure=1" to "secure=0", "servicemanager:s0" to "vendor_init:s0",
            "add=allow" to "add=deny", "target=manager" to "target=manager.other",
            "manager_ext" to "manager", "handle=1" to "handle=0",
            "handle=1" to "handle=9999999999999999999",
        )) reject(steps.map { it.replace(before, after) })
    }

    @Test
    fun distinguishesKeystoreExecMappingAndExitFromRegistration() {
        val kernel = "$started\n<6>init: ... started service 'keystore2' has pid 11002"
        val trace = steps.joinToString("\n") + "\n" + """
            OPENAVM_EXEC pid=11002 context=u:r:keystore:s0 secure=1
            OPENAVM_IPC pid=10275 role=1 step=connected result=11002
            OPENAVM_IPC pid=11002 role=3 step=connect result=0
            OPENAVM_IPC pid=11002 role=3 step=map result=0
        """.trimIndent()
        val mapped = "keystore2 已执行，已连接 Guest Binder 并映射接收区"
        assertEquals("$mapped，未确认服务注册", keystoreEvidence(trace, kernel))
        val allow = "OPENAVM_IPC pid=10275 role=1 step=allow_keystore_add result=0"
        val reply = "OPENAVM_IPC pid=11002 role=3 step=keystore_add_reply method=5 result=0"
        val registered = "$trace\n$allow\n$reply"
        val primary = "$mapped，Keystore 主服务注册收到正常回复"
        assertEquals(primary, keystoreEvidence(registered, kernel))
        val extra = "$allow\n$reply".replace("keystore_add", "maintenance_add")
        assertEquals("$primary，维护服务注册收到正常回复", keystoreEvidence("$registered\n$extra", kernel))
        for (incorrect in listOf(
            "$trace\n$extra", "$trace\n$reply", "$registered\n$reply", "$trace\n$reply\n$allow",
            "$registered\n$TRUNCATED_EVIDENCE", registered.replace("method=5", "method=4"),
            registered.replace("method=5 result=0", "method=5 result=-1"),
            registered.replace("10275 role=1 step=allow", "10725 role=1 step=allow"),
            "$trace\nOPENAVM_KEYSTORE pid=11002 event=services_registered",
        )) assertEquals("$mapped，未确认服务注册", keystoreEvidence(incorrect, kernel))
        val manifests = kernel + "\n" + listOf("Device", "Framework").joinToString("\n") {
            "<6>servicemanager: get${it}HalManifest: Successfully processed VINTF information"
        }
        val queried = trace + "\n" + """
            OPENAVM_IPC pid=11002 role=3 step=keymint_instances_reply method=10 result=0
            OPENAVM_IPC pid=11002 role=3 step=keymint_instances_empty result=0
        """.trimIndent()
        assertEquals("$mapped，查询到的 KeyMint 实例列表为空，未确认服务注册", keystoreEvidence(queried, manifests))
        assertEquals("$mapped，未确认服务注册", keystoreEvidence(queried, kernel))
        for (incomplete in listOf(
            queried.substringBeforeLast("\n"), queried.replace("method=10", "method=9"),
            queried.replace("method=10 result=0", "method=10 result=-1"),
            queried.replace("role=3 step=keymint_instances_empty", "role=2 step=keymint_instances_empty"),
        )) assertEquals("$mapped，未确认服务注册", keystoreEvidence(incomplete, manifests))
        assertEquals("$mapped，随后退出，未确认服务注册", keystoreEvidence(trace,
            "$kernel\n<6>init: Service 'keystore2' (pid 11002) exited with status 1"))
        assertNull(keystoreEvidence(trace, "$kernel\n$kernel"))
        assertNull(keystoreEvidence(trace, kernel.replace("11002", "11003")))
        assertNull(keystoreEvidence(trace.replace("keystore:s0", "apexd:s0"), kernel))
        for ((old, new) in listOf("role=3" to "role=2", "map result=0" to "map result=-1",
            "connected result=11002" to "connected result=11003", "step=connect " to "step=other ")) {
            assertEquals("keystore2 已执行，未确认服务注册", keystoreEvidence(trace.replace(old, new), kernel))
        }
    }

    @Test
    fun changesOnlyTheFixedPropertyName() {
        val root = File("root with spaces")
        val original = guestArguments(root, GuestTask.READ_FINGERPRINT)
        for (key in listOf("init.svc.servicemanager", "servicemanager.ready", "ro.casefolding.adjusted",
            "apexd.status", "init.svc.openavm-keymint", "init.svc.keystore2", "init.svc.system_suspend",
            "init.svc.surfaceflinger",
            "keystore.module_hash.sent", "init.svc.derive_classpath", "init.svc.derive_sdk", "init.svc.art_boot",
            "init.svc.odsign", "odsign.key.done", "keystore.boot_level", "init.svc.apexd-snapshotde",
            "odsign.verification.done", "odsign.verification.success", "ro.zygote", "init.svc.zygote",
            "sys.use_memfd", "sys.system_server.start_count", "sys.system_server.start_elapsed", "sys.system_server.start_uptime",
            "sys.boot_completed")) {
            assertEquals(original.dropLast(1) + key, bootPropertyArguments(root, key))
        }
        for (key in listOf("", "ro.build.fingerprint", "--help", "servicemanager.ready\n", "sys.boot_completed 1",
            "odsign.verification", "odsign.verification.done 1", "init.svc.odrefresh", "init.svc.apexd-snapshot",
            "sys.system_server", "sys.system_server.start_count 1", "sys.system_server.start_uptime\n")) {
            assertThrows(IllegalArgumentException::class.java) { bootPropertyArguments(root, key) }
        }
    }

    @Test
    fun readsGuestHeapPropertiesWithoutFillingInMissingValues() {
        val root = java.io.File("/guest")
        for (name in listOf("heapstartsize", "heapgrowthlimit", "heapsize", "heaptargetutilization",
                "heapminfree", "heapmaxfree")) {
            val key = "dalvik.vm.$name"
            assertEquals(key, bootPropertyArguments(root, key).last())
        }
        for (value in listOf("8m", "192m", "512m", "0.75", "512k")) {
            assertEquals(value, bootPropertyReading(GuestOutput(0, "$value\n", false)))
        }
        assertEquals("未设置或为空", bootPropertyReading(GuestOutput(0, "\n", false)))
    }

    @Test
    fun serverStartPropertiesAreSnapshotsOnly() {
        val snapshot = BootSnapshot(mapOf(
            "sys.system_server.start_count" to "1",
            "sys.system_server.start_elapsed" to "7896543",
            "sys.system_server.start_uptime" to "3456123",
        )).summary("").single()
        assertTrue("system_server 启动次数 1" in snapshot)
        assertTrue("含休眠） 7896543" in snapshot && "不含休眠） 3456123" in snapshot)
        // servicemanager.ready has its own label in every property snapshot.
        assertFalse("system_server 已就绪" in snapshot || "已派生" in snapshot)
        assertTrue(snapshot.startsWith("Guest 属性快照 · "))
    }

    @Test
    fun keepsSigningCompletionIndependentFromSuccessAndBootLevel() {
        val values = listOf("1", "0", "30", "1000000000", "stopped", "ready", "zygote64", "zygote64_32")
        assertEquals(values, values.map { bootPropertyReading(GuestOutput(0, "$it\n", false)) })
        assertEquals("返回格式异常", bootPropertyReading(GuestOutput(0, "1\n1\n", false)))
        assertEquals("读取超时", bootPropertyReading(GuestOutput(0, "1000000000\n", true)))
    }

    @Test
    fun keepsActualValuesSeparateFromMissingOrTruncatedOutput() {
        for (value in listOf("0", "1", "false", "true", "running", "stopped", "restarting", "activated")) {
            assertEquals(value, bootPropertyReading(GuestOutput(0, "$value\n", false, "linker warning")))
        }
        assertEquals("未设置或为空", bootPropertyReading(GuestOutput(0, "\n", false)))
        for (invalid in listOf("", "1", "\n\n", " 1\n", "true\r\n", "1\n0\n", "1\u0000\n", "x".repeat(65) + "\n")) {
            assertEquals("返回格式异常", bootPropertyReading(GuestOutput(0, invalid, false)))
        }
    }

    @Test
    fun partialOutputCannotMaskReadFailure() {
        assertEquals("读取超时", bootPropertyReading(GuestOutput(0, "1\n", true)))
        assertEquals("读取失败", bootPropertyReading(GuestOutput(1, "running\n", false)))
        assertEquals("读取失败", bootPropertyReading(GuestOutput(126, "\n", false)))
    }
}
