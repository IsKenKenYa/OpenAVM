package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UserspaceCardTest {
    @Test
    fun leavingTheDesktopAndStoppingByButtonAreNeutral() {
        val message = "Virtual machine session ended"
        val active = UserspaceState(running = true, progress = "starting", nativeStatus = "loader ok")
        val stopped = active.stopped(true, message)
        assertEquals(active.copy(running = false, progress = "", notice = message), stopped)
        assertEquals(message, stopped.homeMessage)
        val manual = UserspaceState(notice = AppOsSession.End.USER.message).stopped(true, message)
        assertEquals("", manual.error)
        assertEquals(message, manual.homeMessage)
    }

    @Test
    fun stoppingPreservesWarningsAndProbeFailures() {
        val message = "虚拟机会话已结束"
        for (warning in listOf(AppOsSession.End.THERMAL.message, AppOsSession.End.DISCONNECTED.message,
            AppOsSession.End.USER.message + "，日志管道收尾超时", "安装结果未确认")) {
            assertEquals(warning, UserspaceState(notice = warning).stopped(true, message).homeMessage)
        }
        val failed = UserspaceState(running = true, error = "安装失败")
        assertEquals("安装失败", failed.stopped(true, message).homeMessage)
        assertEquals("安装失败\n检查已停止", failed.stopped(false, "检查已停止").homeMessage)
        assertEquals("Check stopped", UserspaceState(running = true).stopped(false, "Check stopped").error)
    }

    @Test
    fun homeShowsTheOutcomeInsteadOfEarlierDiagnosticSteps() {
        val state = UserspaceState(nativeStatus = "loader ok", notice = "显示连接中断")
        assertEquals("显示连接中断", state.homeMessage)
        assertEquals("安装失败", state.copy(error = "安装失败").homeMessage)
        assertEquals("", state.copy(running = true).homeMessage)
        assertEquals("", UserspaceState(nativeStatus = "loader ok").homeMessage)
    }

    @Test
    fun homeVersionComesFromTheInspectedImage() {
        assertEquals("17", inspectGsiInfo(valid).release)
        assertEquals("16", inspectGsiInfo(valid.replace("\"17\"", "\"16\"")).release)
    }

    private val valid = """
        {"ok":"true","data":{
            "release":"17","sdk":37,"build_id":"DP11.261030.003","init_needed":19,"apex_count":40,
            "init_interpreter":"/system/bin/bootstrap/linker64","system_image_bytes":4294967296
        }}
    """.trimIndent()

    @Test
    fun reportsMetadataWithoutClaimingBootSuccess() {
        assertEquals(
            "Android 17 · API 37 · ARM64\nDP11.261030.003 · init 依赖 19 项 · /system/apex 下 40 个包",
            parseInspection(valid),
        )
    }

    @Test
    fun rejectsMalformedOrIncompleteResults() {
        val invalid = listOf(
            "{",
            """{"ok":"true"}""",
            valid.replace("\"sdk\":37,", ""),
            valid.replace("\"17\"", "17"),
            valid + " ".repeat(128 * 1024),
        )
        invalid.forEach {
            assertThrows(IllegalArgumentException::class.java) { parseInspection(it) }
        }
        assertThrows(IllegalStateException::class.java) { parseInspection("{}") }
        assertThrows(IllegalStateException::class.java) { parseInspection(valid.replace("\"true\"", "true")) }
    }

    @Test
    fun rejectsInvalidOrTruncatedCounts() {
        listOf("-1", "2.5", "65536", "4294967297", "\"19\"").forEach {
            assertThrows(IllegalArgumentException::class.java) { parseInspection(valid.replace(":19,", ":$it,")) }
        }
    }

    @Test
    fun rejectsUntrustedDisplayFields() {
        listOf("https://example.test", "../system", "a\\nb", "a".repeat(65)).forEach {
            assertThrows(IllegalArgumentException::class.java) {
                parseInspection(valid.replace("DP11.261030.003", it))
            }
        }
    }

    @Test
    fun preservesFailureAndBoundsTheMessage() {
        val message = "缺少 init " + "x".repeat(1000)
        val failure = assertThrows(IllegalStateException::class.java) {
            parseInspection("""{"ok":"false","error":"$message"}""")
        }
        assertEquals(message.take(512), failure.message)
        val missing = assertThrows(IllegalStateException::class.java) {
            parseInspection("""{"ok":"false"}""")
        }
        assertEquals("GSI 检查失败", missing.message)
    }
}
