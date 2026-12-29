package org.openavm.userspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestComposerEvidenceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun stopOnlyWhenAllThreeComposerCrashRestartsAreRefused() {
        val lines = listOf(
            "<6>init: ... started service 'zygote' has pid 25696",
            "<6>init: ... started service 'vendor.hwcomposer-3' has pid 25698",
            "<6>init: ... started service 'surfaceflinger' has pid 25699",
            "<6>init: Service 'vendor.hwcomposer-3' (pid 25698) exited with status 1",
            "<6>init: Service 'surfaceflinger' (pid 25699) received SIGKILL",
            "<6>init: Service 'zygote' (pid 25696) received SIGKILL",
            "<3>init: Could not restart process 'zygote': Failed to fork: Try again",
            "<3>init: Could not restart process 'vendor.hwcomposer-3': Failed to fork: Try again",
            "<3>init: Could not restart process 'surfaceflinger': Failed to fork: Try again",
        )
        val original = lines.joinToString("\n")
        assertTrue(graphicsBudgetExhausted(original))
        for (line in lines) assertFalse(graphicsBudgetExhausted((lines - line).joinToString("\n")))
        assertFalse(graphicsBudgetExhausted(original.replace("pid 25698)", "pid 25697)")))
        assertFalse(graphicsBudgetExhausted(original.replace("25698", "25696")))
        assertFalse(graphicsBudgetExhausted(original.replace("status 1", "status 0")))
        assertFalse(graphicsBudgetExhausted(lines.reversed().joinToString("\n")))
    }

    @Test fun composerRequiresItsOwnPolicyAndBothVendorSources() {
        val root = folder.newFolder("root")
        val cache = folder.newFolder("cache")
        val flags = guestArguments(root, GuestTask.COMPILE_POLICY, compileAllocator = true, compileComposer = true)
        val index = flags.indexOf("/openavm-allocator.cil")
        assertTrue(index >= 0)
        assertEquals("/openavm-composer.cil", flags[index + 1])
        assertEquals("-o", flags[index + 2])
        assertFalse("-N" in flags || "--disable-neverallow" in flags)
        assertThrows(IllegalArgumentException::class.java) {
            guestArguments(root, GuestTask.COMPILE_POLICY, compileComposer = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GuestPolicy.restoreVerified(cache, root, composer = true)
        }
        cache.resolve(GuestPolicy.COMPOSER_CACHE).writeBytes(ByteArray(727_539))
        assertFalse(GuestPolicy.restoreVerified(cache, root, allocator = true, composer = true))
        assertFalse(root.resolve(GuestPolicy.FILE).exists())
        assertEquals(allocatorCases, composerCases.take(allocatorCases.size))
        assertEquals(258, composerCases.size)
        assertEquals(258, composerCases.map { listOf(it.source, it.target, it.kind, it.permission) }.distinct().size)
        val hardware = composerCases.filter {
            it.source == "u:r:system_server:s0" && it.target == "u:object_r:hwbinder_device:s0" && it.kind == "chr_file"
        }
        assertEquals(
            setOf("open", "read", "write", "ioctl", "map", "getattr"),
            hardware.filter { it.expected == PolicyAnswer.ALLOW }.map { it.permission }.toSet(),
        )
        assertEquals(PolicyAnswer.DENY, hardware.single { it.permission == "create" }.expected)
    }

    @Test fun checkedComposerSourceIsExact() {
        val bytes = File("src/debug/assets/probes/openavm-composer.cil").readBytes()
        assertTrue(GuestPolicy.composerSource(bytes.inputStream()).contentEquals(bytes))
        bytes[0] = 0
        assertThrows(IllegalStateException::class.java) { GuestPolicy.composerSource(bytes.inputStream()) }
    }

    private val sample = """
        OPENAVM_EXEC pid=1 context=u:r:servicemanager:s0 secure=1
        OPENAVM_EXEC pid=2 context=u:r:hal_graphics_composer_default:s0 secure=1
        OPENAVM_EXEC pid=3 context=u:r:surfaceflinger:s0 secure=1
        OPENAVM_IPC pid=1 role=1 step=connected result=2
        OPENAVM_IPC pid=2 role=11 step=connect result=0
        OPENAVM_IPC pid=2 role=11 step=map result=0
        OPENAVM_IPC pid=1 role=1 step=allow_composer_add result=0
        OPENAVM_IPC pid=2 role=11 step=composer_add_reply method=5 result=0
        OPENAVM_IPC pid=3 role=9 step=composer_find_reply method=2 result=0
        OPENAVM_IPC pid=3 role=9 step=composer_handle result=0
        OPENAVM_IPC pid=3 role=9 step=composer_query_reply method=1 result=0
        OPENAVM_IPC pid=3 role=9 step=composer_client_handle result=0
        OPENAVM_IPC pid=3 role=9 step=composer_hotplug_receive result=0
        OPENAVM_IPC pid=3 role=9 step=composer_client_reply method=27 result=0
        OPENAVM_COMPOSER pid=2 priority=4 event=headless
    """.trimIndent()

    @Test fun aCallbackCanPrecedeRegisterReplyAndDoesNotProveAFrame() {
        val summary = composerStage(sample)
        for (word in listOf("注册成功回执", "已取得合成客户端", "回调注册返回成功", "热插拔回调", "无屏模式", "未验证首帧")) {
            assertTrue(summary, word in summary)
        }
        val failed = composerStage(sample.replace("method=27 result=0", "method=27 result=-3"))
        assertFalse("回调注册返回成功" in failed)
    }

    @Test fun onlyTheLiveClientCanReportAllocationTransactionFailures() {
        val failed = "OPENAVM_IPC pid=3 role=9 step=allocator_query_failed method=2 result=-5"
        val summary = composerStage("$sample\n$failed\n$failed\n$failed")
        assertTrue(summary, "缓冲区分配事务失败 3 次" in summary)
        assertTrue(summary, "未验证首帧" in summary)
        for (ignored in listOf(
            "$failed\n$sample",
            "$sample\nOPENAVM_FLINGER pid=3 exit_group=1\n$failed",
            "$sample\n${failed.replace("pid=3", "pid=30")}",
            "$sample\n${failed.replace("method=2", "method=3")}",
            "$sample\n${failed.replace("_failed", "_reply")}",
        )) assertFalse("分配事务失败" in composerStage(ignored))
    }

    @Test fun unrelatedOrFailedEventsCannotProveRegistrationOrClientCreation() {
        for (bad in listOf(
            sample + "\n" + TRUNCATED_EVIDENCE,
            sample.replace("pid=1 role=1", "pid=11 role=1"),
            sample.replace("result=2", "result=22"),
            sample.replace("method=5 result=0", "method=5 result=-3"),
            sample.replace("role=11 step=map", "role=10 step=map"),
            sample.replace("OPENAVM_IPC pid=2 role=11 step=connect", "OPENAVM_COMPOSER pid=2 exit_group=1"),
        )) assertFalse("注册成功回执" in composerStage(bad))
        for (bad in listOf(
            sample.replace("pid=3 role=9", "pid=17 role=9"),
            sample.replace("composer_find_reply", "composer_declared_reply"),
            sample.replace("composer_client_handle result=0", "composer_client_handle result=1"),
            sample.replace("method=1 result=0", "method=1 result=-3"),
        )) assertFalse("合成客户端" in composerStage(bad))
    }
}
