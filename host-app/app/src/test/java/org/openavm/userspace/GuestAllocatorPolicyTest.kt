package org.openavm.userspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestAllocatorPolicyTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun eachDeliveryNeedsTheManagerPairAndItsOwnLiveClientReply() {
        val sm = "OPENAVM_IPC pid=7 role=1 step="
        val hal = "OPENAVM_IPC pid=53 role=10 step="
        val sf = "OPENAVM_IPC pid=81 role=9 step="
        val session = listOf(
            "OPENAVM_POLICY pid=4 version=${GuestPolicy.VERSION} generation=1",
            "OPENAVM_EXEC pid=7 context=u:r:servicemanager:s0 secure=1",
            "OPENAVM_EXEC pid=53 context=u:r:hal_graphics_allocator_default:s0 secure=1",
            "OPENAVM_EXEC pid=81 context=u:r:surfaceflinger:s0 secure=1",
            sm + "connected result=53", hal + "connect result=0", hal + "map result=0",
            sm + "allow_allocator_add result=0", hal + "allocator_add_reply method=5 result=0",
            sf + "connect result=0", sm + "connected result=81", sf + "map result=0",
            sf + "allocator_find_reply method=2 result=0", sf + "allocator_handle result=0",
            sf + "allocator_query_reply method=16777215 result=0", sf + "allocator_query_reply method=4 result=0",
        )
        val receipt = sf + "allocator_query_reply method=2 result=0"
        val failed = sf + "allocator_query_failed method=2 result=-5"
        val transfer = listOf(
            sm + "buffer_taken result=0", sm + "buffer_taken result=1",
            sm + "buffer_installed result=0", sm + "buffer_installed result=1", receipt,
        )
        fun report(events: List<String>) = allocatorStage(events.joinToString("\n"))
        val summary = report(session + List(5) { transfer }.flatten() + failed)
        assertTrue(summary, "交付像素和元数据 5 次" in summary && "分配失败 1 次" in summary)
        assertFalse("尚未验证系统缓冲区分配" in summary)
        assertTrue("分配失败 2 次" in report(session + failed + receipt.replace("result=0", "result=-8")))
        for (event in session + transfer) {
            assertFalse(event, "已向 SurfaceFlinger 交付" in report((session + transfer) - event))
        }
        for (bad in listOf(
            transfer.reversed(), transfer.take(3) + transfer[2] + transfer.takeLast(2),
            transfer.take(2) + failed + transfer.drop(2),
            transfer.dropLast(1) + (sm + "buffer_revoked result=0") + receipt,
            transfer.dropLast(1) + receipt.replace("pid=81", "pid=82"),
            transfer.map { it.replace("buffer_", "display_fd_") },
            transfer.map { it.replace("pid=7", "pid=8") },
            listOf(sm + "flinger_disconnect result=0") + transfer,
            listOf("OPENAVM_ALLOCATOR pid=53 exit_group=1") + transfer,
            transfer + TRUNCATED_EVIDENCE, transfer + session.first(),
        )) assertFalse("已向 SurfaceFlinger 交付" in report(session + bad))
    }

    @Test fun platformAndAllocatorSourcesAndCachesAreSeparate() {
        val root = folder.newFolder("root")
        val cache = folder.newFolder("cache")
        val base = guestArguments(root, GuestTask.COMPILE_POLICY)
        val extra = guestArguments(root, GuestTask.COMPILE_POLICY, compileAllocator = true)
        val cil = "/openavm-allocator.cil"
        assertEquals(base, extra.filterNot { it == cil })
        assertEquals(1, extra.count { it == cil })
        assertEquals("-o", extra[extra.indexOf(cil) + 1])
        assertFalse("-N" in extra || "--disable-neverallow" in extra)
        assertThrows(IllegalArgumentException::class.java) {
            guestArguments(root, GuestTask.START_INIT, compileAllocator = true)
        }
        cache.resolve(GuestPolicy.FILE).writeBytes(ByteArray(721_079))
        cache.resolve(GuestPolicy.ALLOCATOR_CACHE).writeBytes(ByteArray(725_548))
        assertFalse(GuestPolicy.restoreVerified(cache, root, allocator = true))
        assertFalse(root.resolve(GuestPolicy.FILE).exists())
        assertFalse(GuestPolicy.restoreVerified(cache, root))
    }

    @Test fun policySourceIsPinnedAndMutationsFail() {
        val original = File("src/debug/assets/probes/openavm-allocator.cil").readBytes()
        assertTrue(original.contentEquals(GuestPolicy.allocatorSource(original.inputStream())))
        for (bytes in listOf(original.copyOf(original.size - 1), original + 0, ByteArray(original.size))) {
            assertThrows(IllegalStateException::class.java) { GuestPolicy.allocatorSource(bytes.inputStream()) }
        }
        assertEquals(allocatorCases.size, allocatorCases.distinct().size)
        assertTrue(allocatorCases.any {
            it.source == "u:r:servicemanager:s0" && it.target == "u:r:hal_graphics_allocator_default:s0" &&
                it.permission == "call" && it.expected == PolicyAnswer.DENY
        })
    }

    @Test fun stopOnlyAfterTheCompleteAllocatorCrashAndRefusalSequence() {
        val lines = listOf(
            "<6>init: ... started service 'zygote' has pid 12426",
            "<6>init: ... started service 'vendor.graphics.allocator' has pid 12427",
            "<6>init: ... started service 'surfaceflinger' has pid 12428",
            "<6>init: Service 'vendor.graphics.allocator' (pid 12427) exited with status 1",
            "<6>init: Service 'surfaceflinger' (pid 12428) received SIGKILL",
            "<6>init: Service 'zygote' (pid 12426) received SIGKILL",
            "<3>init: Could not restart process 'zygote': Failed to fork: Try again",
            "<3>init: Could not restart process 'vendor.graphics.allocator': Failed to fork: Try again",
            "<3>init: Could not restart process 'surfaceflinger': Failed to fork: Try again",
        )
        val full = lines.joinToString("\n")
        assertTrue(graphicsBudgetExhausted(full))
        for (line in lines) assertFalse(graphicsBudgetExhausted((lines - line).joinToString("\n")))
        assertFalse(graphicsBudgetExhausted(full.replace("pid 12427)", "pid 123)")))
        assertFalse(graphicsBudgetExhausted(lines.reversed().joinToString("\n")))
    }

    @Test fun orderedPidBoundRegistrationEvidenceIsRequired() {
        val exec = "OPENAVM_EXEC pid=53 context=u:r:hal_graphics_allocator_default:s0 secure=1"
        val connection = "OPENAVM_IPC pid=53 role=10 step=connect result=0"
        val allowed = "OPENAVM_IPC pid=7 role=1 step=allow_allocator_add result=0"
        val published = "OPENAVM_IPC pid=53 role=10 step=allocator_add_reply method=5 result=0"
        val manager = "OPENAVM_EXEC pid=7 context=u:r:servicemanager:s0 secure=1"
        val peer = "OPENAVM_IPC pid=7 role=1 step=connected result=53"
        val mapped = "OPENAVM_IPC pid=53 role=10 step=map result=0"
        val ok = listOf(manager, exec, peer, connection, mapped, allowed, published).joinToString("\n")
        val client = "OPENAVM_IPC pid=81 role=9 step=allocator_"
        val queried = listOf(ok, "OPENAVM_EXEC pid=81 context=u:r:surfaceflinger:s0 secure=1",
            client + "find_reply method=2 result=0", client + "handle result=0",
            client + "query_reply method=16777215 result=0", client + "query_reply method=4 result=0").joinToString("\n")
        assertTrue("版本与 Mapper 后缀查询返回成功" in allocatorStage(queried))
        for (bad in listOf(queried.replace("method=4", "method=3"),
            queried.replace("method=16777215", "method=16777214"),
            queried.replace("handle result=0", "handle result=1"), queried.replace("pid=81 role=9", "pid=82 role=9"))) {
            assertFalse("查询返回成功" in allocatorStage(bad))
        }
        assertTrue("收到注册成功回执" in allocatorStage(ok))
        for (bad in listOf(ok + "\n" + TRUNCATED_EVIDENCE, ok.replace(exec, ""), ok.replace(allowed, ""),
            ok.replace(manager, ""), ok.replace(mapped, ""), ok.replace(peer, ""), "$ok\n$published",
            ok.replace(connection, ""), ok.replace(published, ""), ok.replace("method=5", "method=1"),
            ok.replace(published, published.replace("53", "63")), ok.replace("method=5 result=0", "method=5 result=-1"),
            "$exec\n$allowed\n$connection\n$published", "$ok\n$exec")) {
            assertFalse("收到注册成功回执" in allocatorStage(bad))
        }
    }
}
