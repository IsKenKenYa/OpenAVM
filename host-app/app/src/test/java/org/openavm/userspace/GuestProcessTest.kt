package org.openavm.userspace

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.openavm.userspace.AppOsRuntime.BootStep

class GuestProcessTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun onlyManagedInitUsesTheExtendedBootDeadline() {
        assertEquals(240_000L, guestTimeoutMs(GuestTask.START_INIT, true))
        assertEquals(20_000L, guestTimeoutMs(GuestTask.START_INIT, false))
        assertEquals(5_000L, guestTimeoutMs(GuestTask.SERVICE_MANAGER, false))
        assertEquals(8_000L, guestTimeoutMs(GuestTask.ART_VERSION, true))
        assertEquals(20_000L, guestTimeoutMs(GuestTask.LINK_INIT, true))
    }

    @Test
    fun acceptsOnlyNamedDirectoryDirectlyUnderCache() {
        val cache = folder.newFolder("cache")
        val name = "openavm-b-${UUID.randomUUID()}"
        val root = folder.newFolder("cache", name)
        assertEquals(root.canonicalFile, validateGuestRoot(cache, root))
        val invalid = listOf(
            folder.newFolder("cache", "openavm-b-invalid"),
            folder.newFolder("other", name),
            folder.newFolder("cache", "nested", name),
            File(cache, "openavm-b-${UUID.randomUUID()}"),
            folder.newFile("cache/openavm-b-${UUID.randomUUID()}"),
        )
        invalid.forEach {
            assertThrows(IllegalArgumentException::class.java) { validateGuestRoot(cache, it) }
        }
    }

    @Test
    fun twoFixedCommandsShareTheSameRestrictedInterpreterArguments() {
        val root = File("root with spaces")
        val prefix = listOf("--no-dev", "--no-proc", "-E")
        assertEquals(
            prefix + listOf("LD_LIBRARY_PATH=/system/lib64", root.path, "/system/bin/toybox", "cat", "/system/build.prop"),
            guestArguments(root, GuestTask.READ_BUILD),
        )
        assertEquals(
            prefix + listOf("LD_LIBRARY_PATH=/system/lib64/bootstrap:/system/lib64", root.path,
                "/system/bin/bootstrap/linker64", "--list", "/system/bin/init"),
            guestArguments(root, GuestTask.LINK_INIT),
        )
    }

    @Test
    fun bootUsesTheSecondStageEntryAndNoHostBinder() {
        val root = File("root")
        val init = guestArguments(root, GuestTask.START_INIT)
        val sm = guestArguments(root, GuestTask.SERVICE_MANAGER)
        for (args in listOf(init, sm)) {
            assertEquals(listOf("--no-dev", "--no-proc"), args.take(2))
            assertEquals(listOf("/dev/null:/dev/null"), args.filter { it.startsWith("/dev/") })
            val paths = args.windowed(2).filter { it[0] == "--bind" }.map { it[1] }
            val expected = if (args == init) listOf(
                "/dev/null:/dev/null", "root/apex/com.android.runtime:/apex/com.android.runtime:ro",
            ) else listOf("/dev/null:/dev/null")
            assertEquals(expected, paths)
            assertTrue("--strace-full" in args)
        }
        assertEquals(listOf(root.path, "/system/bin/init", "second_stage"), init.takeLast(3))
        assertEquals(listOf(root.path, "/system/bin/servicemanager"), sm.takeLast(2))
    }

    @Test
    fun standaloneApexdCannotReachHostDevicesOrProveActivation() {
        val args = guestArguments(File("guest"), GuestTask.APEXD_BOOTSTRAP)
        assertEquals(listOf("--no-dev", "--no-proc", "--strace-full",
            "--bind", "guest/openavm-bootstrap-apex:/apex", "--fake-id=0:0",
            "-E", "LD_LIBRARY_PATH=/system/lib64/bootstrap:/system/lib64", "guest",
            "/system/bin/apexd", "--bootstrap"), args)
        assertEquals(GuestTask.APEXD_BOOTSTRAP.ordinal + 1, GuestTask.START_INIT.ordinal)
        val status = verifyGuestResult(GuestTask.APEXD_BOOTSTRAP, GuestOutput(0, "", false), "")
        assertTrue(status.orEmpty().contains("未验证 APEX 激活"))
    }

    @Test
    fun managedApexStartsWithoutInjectedManifestOrRuntime() {
        val args = guestArguments(File("guest"), GuestTask.START_INIT, managedApex = true)
        assertEquals(listOf("/dev/null:/dev/null"), args.windowed(2).filter { it[0] == "--bind" }.map { it[1] })
        assertFalse(args.any { "/apex/" in it })
        assertFalse(args.any { "apexd.status" in it })
    }

    @Test
    fun standaloneArtUsesOnlyReadOnlyGuestPayloadsAndNoHostDevices() {
        val args = guestArguments(File("guest"), GuestTask.ART_VERSION)
        assertEquals(listOf("--no-dev", "--no-proc"), args.take(2))
        val paths = args.windowed(2).filter { it[0] == "--bind" }.map { it[1] }
        val payload = "guest/openavm-runtime-payload"
        assertEquals(listOf(
            "$payload/content:/apex/com.android.runtime:ro",
            "$payload/com.android.art:/apex/com.android.art:ro",
            "$payload/com.android.i18n:/apex/com.android.i18n:ro",
            "$payload/com.android.tzdata:/apex/com.android.tzdata:ro",
            "$payload/com.android.os.statsd:/apex/com.android.os.statsd:ro",
        ), paths)
        assertEquals(listOf("guest", "/apex/com.android.art/bin/dalvikvm64", "-showversion"), args.takeLast(3))
    }

    @Test
    fun artVersionNeedsBothSuccessfulExitAndVersionLine() {
        val version = GuestOutput(0, "ART version 2.1.0 arm64\n", false)
        assertEquals(null, verifyGuestResult(GuestTask.ART_VERSION, version, ""))
        for (bad in listOf(
            version.copy(exitCode = 1), version.copy(timedOut = true),
            version.copy(output = ""), version.copy(output = "Unknown argument: -version\n"),
        )) assertTrue(verifyGuestResult(GuestTask.ART_VERSION, bad, "") != null)
    }

    @Test
    fun postFsDataTimeoutReportsActivationOnlyWhenInitPassedTheWait() {
        val postFs = "<6>init: processing action (post-fs-data) from (/system/etc/init/hw/init.rc:629)"
        val activated = "$postFs\n<6>init: Wait for property 'apexd.status=activated' took 4992ms"
        val timeout = GuestOutput(143, "", true)
        fun detail(log: String) = verifyGuestResult(GuestTask.START_INIT, timeout, "", log).orEmpty()
        assertTrue(detail(activated).contains("已越过 APEX 激活等待点，仍停在 post-fs-data"))
        assertTrue(detail(activated).contains("超时"))
        assertFalse(detail(postFs).contains("已越过"))
        assertFalse(detail("$activated\n<6>init: processing action (zygote-start)").contains("仍停在 post-fs-data"))
    }

    @Test
    fun bootIdIsPrivateToOneRunAndNeverOverwritesExistingFiles() {
        val root = folder.newFolder("boot")
        val run = java.util.UUID.randomUUID().toString()
        val id = root.resolve("proc/sys/kernel/random/boot_id")
        assertThrows(IllegalArgumentException::class.java) { prepareBootId(root, "not-a-uuid") }
        prepareBootId(root, run)
        try {
            assertEquals("$run\n", id.readText())
            assertThrows(java.nio.file.FileAlreadyExistsException::class.java) {
                prepareBootId(root, java.util.UUID.randomUUID().toString())
            }
            assertEquals("$run\n", id.readText())
        } finally {
            id.setWritable(true, true)
        }
    }

    @Test
    fun cleanupDeletesOnlyTheAssignedRoot() {
        val cache = folder.newFolder("cache")
        val root = folder.newFolder("cache", "openavm-b-${UUID.randomUUID()}")
        val sibling = folder.newFile("cache/keep")
        File(root, "dev").mkdir()
        File(root, "dev/kmsg").writeText("log")
        assertThrows(IllegalArgumentException::class.java) { deleteGuestRoot(cache, cache) }
        deleteGuestRoot(cache, root)
        assertFalse(root.exists())
        assertTrue(sibling.isFile)
    }

    /** 模拟只有管道完全排空才能退出的子进程，无需在宿主上执行命令。 */
    private class Child(
        val hangs: Boolean, stderr: String = "", val errorPipe: InputStream = ByteArrayInputStream(stderr.toByteArray()),
    ) : Process() {
        val waiting = CountDownLatch(1)
        val finished = CountDownLatch(1)
        var killed = false
        var timedWaits = 0
        val stdout = object : ByteArrayInputStream(ByteArray(100_000) { 'a'.code.toByte() }) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n == -1 && !hangs) finished.countDown()
                return n
            }
        }
        override fun getInputStream() = stdout
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getErrorStream() = errorPipe
        override fun waitFor(): Int {
            waiting.countDown()
            finished.await()
            return exitValue()
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            timedWaits++
            waiting.countDown()
            return finished.await(timeout, unit)
        }
        override fun exitValue(): Int {
            if (finished.count != 0L) throw IllegalThreadStateException()
            return if (killed) 137 else 2
        }
        override fun destroy() {
            killed = true
            finished.countDown()
        }
    }

    @Test(timeout = 5_000)
    fun foregroundStopReapsInitAndReturnsDiagnosticsWithoutTimeout() = runBlocking {
        val child = Child(true, "appos-kernel: stream ready\n")
        val result = collectGuestOutput(child, Long.MAX_VALUE, nativeInit = true, nativeStop = { true })
        assertTrue(child.killed)
        assertFalse(result.timedOut)
        assertFalse(result.graphicsStopped)
        assertTrue(result.stderr.contains("stream ready"))
    }

    @Test(timeout = 5_000)
    fun capsOutputButDrainsTheWholePipeAndPreservesNonzeroExit() = runBlocking {
        val child = Child(hangs = false)
        val result = collectGuestOutput(child, 2_000L)
        assertEquals(GuestOutput(2, "a".repeat(65_536), false), result)
        assertEquals(0, child.stdout.available())
        assertFalse(child.killed)
        assertEquals(0, child.timedWaits)
    }

    @Test(timeout = 5_000)
    fun nativeInitSeparatesPipeDeadlineFromProcessDeadline() = runBlocking {
        val release = CountDownLatch(1)
        val prefix = "[    0.066215] init: Loading SELinux policy\n" +
            "appos-kernel: selinux: verified v33 MLS bytes=889797 allow=1 deny=1\n"
        val pipe = object : ByteArrayInputStream(prefix.toByteArray()) {
            override fun close() = release.await()
        }
        try {
            val output = collectGuestOutput(Child(false, errorPipe = pipe), 1_000L, nativeInit = true)
            assertTrue(output.pipeIncomplete)
            assertFalse(output.timedOut)
            assertEquals(AppOsRuntime.BootStep.POLICY, AppOsRuntime.bootStep(output.stderr))
        } finally {
            release.countDown()
        }
    }

    @Test(timeout = 5_000)
    fun nativeInitKeepsOrderedBootMilestonesAcrossLogRollover() = runBlocking {
        val initial = """[    0.066215] init: Loading SELinux policy
appos-kernel: selinux: verified v33 MLS bytes=889797 allow=1 deny=1
[    0.139977] init: init second stage started!
[    0.327915] apexd-bootstrap: Activated 4 packages. duration=9ms
[    0.337023] init: Service 'apexd-bootstrap' (pid 16272) exited with status 0 waiting took 0.093000 seconds
"""
        val post = "[    0.904854] init: processing action (post-fs-data) from (/system/etc/init/hw/init.rc:629)"
        val log = initial + "early noise\n".repeat(9000) + post + "\n" + "late noise\n".repeat(9000)
        val captured = collectGuestOutput(Child(false, log), 2_000L, nativeInit = true).stderr
        assertFalse(captured.contains("early noise"))
        assertEquals(AppOsRuntime.BootStep.POST_DATA, AppOsRuntime.bootStep(captured))
        assertEquals(AppOsRuntime.BootStep.BOOTSTRAP, AppOsRuntime.bootStep(initial))
        assertEquals(AppOsRuntime.BootStep.SECOND_STAGE, AppOsRuntime.bootStep(initial.replace("status 0", "status 1") + post))
        assertEquals(AppOsRuntime.BootStep.SECOND_STAGE, AppOsRuntime.bootStep(initial.replace("4 packages", "3 packages") + post))
        assertEquals(AppOsRuntime.BootStep.NO_REPORT, AppOsRuntime.bootStep(initial + TRUNCATED_EVIDENCE))
    }

    private val postData = """[    0.113304] init: Loading SELinux policy
appos-kernel: selinux: verified v33 MLS bytes=889797 allow=1 deny=1
[    0.199418] init: init second stage started!
[    0.465678] apexd-bootstrap: Activated 4 packages. duration=8ms
[    0.473787] init: Service 'apexd-bootstrap' (pid 24208) exited with status 0 waiting took 0.093000 seconds
[    1.031014] init: processing action (post-fs-data) from (/system/etc/init/hw/init.rc:629)"""
    private val activated = "[    1.411430] apexd: Activated 44 packages. duration=91ms"
    private val configured = "[    1.490512] init: Command 'perform_apex_config' action=post-fs-data " +
        "(/system/etc/init/hw/init.rc:1002) took 56ms and succeeded"
    private val art = "[    1.937593] init: Service 'art_boot' (pid 24699) exited with status 0 waiting took 0.017000 seconds"
    private val beforeBpf = "$postData\n$activated\n$configured\n$art"
    private val loader = "[    2.159779] init: ... started service 'bpfloader' has pid 24725"
    private val jit = "[    2.206338] NetBpfLoad: Kernel eBPF JIT failure for " +
        "/sys/fs/bpf/tethering/prog_offload_schedcls_tether_downstream6_ether"
    private val failed = "[   22.211922] init: Service 'bpfloader' (pid 24725) exited with status 38 waiting took 20.056999 seconds"

    @Test fun requiresFullApexConfigurationBeforeArtBoot() {
        assertEquals(BootStep.POST_DATA, AppOsRuntime.bootStep(beforeBpf.replace("44 packages", "43 packages")))
        assertEquals(BootStep.POST_DATA, AppOsRuntime.bootStep("$activated\n$postData\n$configured\n$art"))
        assertEquals(BootStep.APEX_ACTIVATED, AppOsRuntime.bootStep(beforeBpf.replace("and succeeded", "and failed")))
        assertEquals(BootStep.APEX_CONFIGURED, AppOsRuntime.bootStep("$postData\n$activated\n$art\n$configured"))
        assertEquals(BootStep.APEX_CONFIGURED, AppOsRuntime.bootStep(beforeBpf.replace("24699) exited with status 0",
            "24699) exited with status 1")))
        assertEquals(BootStep.ART_BOOT, AppOsRuntime.bootStep(beforeBpf))
    }

    @Test(timeout = 5_000)
    fun identifiesBpfFailureWithinItsOwnProcessAcrossRollover() = runBlocking {
        val noise = "unrelated\n".repeat(8000)
        val log = "$postData\n$noise$activated\n$configured\n$art\n$loader\n$jit\n$noise$failed\n$noise"
        val captured = collectGuestOutput(Child(false, log), 2_000L, nativeInit = true).stderr
        assertEquals(BootStep.BPF_JIT_FAILED, AppOsRuntime.bootStep(captured))
        assertEquals(BootStep.NO_REPORT, AppOsRuntime.bootStep("$captured\n$TRUNCATED_EVIDENCE"))
        assertEquals(BootStep.BPF_FAILED, AppOsRuntime.bootStep("$beforeBpf\n$jit\n$loader\n$failed"))
        assertEquals(BootStep.BPF_FAILED, AppOsRuntime.bootStep("$beforeBpf\n$loader\n$failed\n$jit"))
        val aborted = "[    1.972306] init: Service 'bpfloader' (pid 23242) received SIGABRT waiting took 0.176000 seconds"
        val started = "[    1.800524] init: ... started service 'bpfloader' has pid 23242"
        assertEquals(BootStep.BPF_FAILED, AppOsRuntime.bootStep("$beforeBpf\n$started\n$aborted"))
        assertEquals(BootStep.ART_BOOT, AppOsRuntime.bootStep("$beforeBpf\n$loader\n$jit\n$aborted"))
        assertEquals(BootStep.ART_BOOT, AppOsRuntime.bootStep("$beforeBpf\n$loader\n$jit"))
    }

    @Test fun identifiesNetworkLoaderHandoffEvenWhenFastInitOmitsTiming() {
        val mainline = "[    1.314473] init: Service 'mainline_aconfigd_init' (pid 29089) exited with status 0 waiting took 0.025000 seconds"
        val handoff = "[    1.906395] NetBpfLoad: done, transferring control to uprobestatsbpfload."
        val prefix = beforeBpf.replace(configured, mainline)
        assertEquals(BootStep.BPF_HANDOFF_FAILED, AppOsRuntime.bootStep("$prefix\n$loader\n$handoff\n$failed"))
        assertEquals(BootStep.BPF_FAILED, AppOsRuntime.bootStep("$prefix\n$handoff\n$loader\n$failed"))
        assertEquals(BootStep.APEX_ACTIVATED, AppOsRuntime.bootStep(prefix.replace(mainline, "")))
        assertEquals(BootStep.APEX_ACTIVATED, AppOsRuntime.bootStep(prefix.substringBefore(art)))
    }

    @Test fun requiresMatchingNetworkInitAbortAfterSuccessfulLoaderExit() {
        val prefix = "$beforeBpf\n$loader\n" + failed.replace("status 38", "status 0")
        val start = "[    2.605169] init: ... started service 'netd1shot' has pid 2901"
        val abort = "[    2.845383] init: Service 'netd1shot' (pid 2901) received SIGABRT waiting took 0.247000 seconds"
        val retained = AppOsRuntime.bootRecord.findAll("$prefix\n$start\n$abort").joinToString("\n") { it.value }
        assertEquals(BootStep.NETD_ABORTED, AppOsRuntime.bootStep(retained))
        assertEquals(BootStep.BPF_EXITED, AppOsRuntime.bootStep("$prefix\n$start\n" + abort.replace("2901", "2902")))
        assertEquals(BootStep.BPF_EXITED, AppOsRuntime.bootStep("$prefix\n$abort\n$start"))
        assertEquals(BootStep.BPF_EXITED, AppOsRuntime.bootStep("$start\n$prefix\n$abort"))
        assertEquals(BootStep.BPF_EXITED, AppOsRuntime.bootStep("$prefix\n$start\n$start\n$abort"))
        assertEquals(BootStep.BPF_FAILED, AppOsRuntime.bootStep("$beforeBpf\n$loader\n$failed\n$start\n$abort"))
    }

    @Test fun identifiesRepeatedNetworkFailuresOnlyForTwoDistinctOrderedProcessPairs() {
        val prefix = "$beforeBpf\n$loader\n" + failed.replace("status 38", "status 0")
        val first = listOf(
            "[    2.197353] init: ... started service 'netd' has pid 8438",
            "[    2.221954] init: ... started service 'zygote' has pid 8443",
            "[    2.363283] init: Service 'netd' (pid 8438) exited with status 4",
            "[    2.402561] init: Service 'zygote' (pid 8443) received SIGKILL",
        ).joinToString("\n")
        val second = first.replace("8438", "8680").replace("8443", "8591")
        fun step(next: String) = AppOsRuntime.bootStep(
            AppOsRuntime.bootRecord.findAll("$prefix\n$first\n$next").joinToString("\n") { it.value },
        )
        assertEquals(BootStep.NETD_RESTARTS, step(second))
        val actualRestart = listOf(
            "[    2.897182] init: ... started service 'zygote' has pid 8591",
            "[    2.965491] init: ... started service 'netd' has pid 8680",
            "[    3.178963] init: Service 'netd' (pid 8680) exited with status 4",
            "[    3.220957] init: Service 'zygote' (pid 8591) received SIGKILL",
        )
        assertEquals(BootStep.NETD_RESTARTS, step(actualRestart.joinToString("\n")))
        assertEquals(BootStep.ZYGOTE_STARTED, step(actualRestart.drop(1).joinToString("\n")))
        assertEquals(BootStep.ZYGOTE_STARTED, step(first))
        assertEquals(BootStep.ZYGOTE_STARTED, step(second.replace("(pid 8680)", "(pid 8888)")))
        assertEquals(BootStep.ZYGOTE_STARTED, step(second.replace("(pid 8591)", "(pid 8888)")))
        assertEquals(BootStep.ZYGOTE_STARTED, step(second.replace("status 4", "status 0")))
        assertEquals(BootStep.ZYGOTE_STARTED, step(second.lines().reversed().joinToString("\n")))
    }

    private val afterBpf = "$postData\n$activated\n$configured\n" +
            "[    1.532517] init: Service 'art_boot' (pid 23412) exited with status 0 waiting took 0.019000 seconds\n" +
            "[    1.819968] init: ... started service 'bpfloader' has pid 23432\n" +
            "[    1.981066] init: Service 'bpfloader' (pid 23432) exited with status 0 waiting took 0.169000 seconds"

    private fun step(vararg events: String) = AppOsRuntime.bootStep(
        AppOsRuntime.bootRecord.findAll(events.joinToString("\n", "$afterBpf\n")).joinToString("\n") { it.value },
    )

    @Test fun requiresDistinctServerCallsAndMatchingZygoteKillsAfterAnimationLaunch() {
        val start = "[    2.194538] init: ... started service 'zygote' has pid 9984"
        val animation = "[    2.595875] init: ... started service 'bootanim' has pid 10186"
        val health = "[    3.982723] servicemanager: Caller(pid=10189,uid=1000,sid=u:r:system_server:s0) " +
            "Could not find android.hardware.health.IHealth/default in the VINTF manifest. No alternative instances declared in VINTF."
        val sensors = health.replace("health.IHealth", "sensors.ISensors")
        val kill = "[    4.023965] init: Service 'zygote' (pid 9984) received SIGKILL"
        val restart = "[    7.204071] init: ... started service 'zygote' has pid 10428"
        val next = health.replace("10189", "10504").replace("3.982723", "8.630590")
        val end = "[    8.664649] init: Service 'zygote' (pid 10428) received SIGKILL"
        val round = "$start\n$animation\n$sensors\n$health\n$kill"
        assertEquals(BootStep.SERVER_RESTARTS, step(round, restart, next, end))
        assertEquals(BootStep.SERVER_HAL_QUERY, step(round, restart, health, end))
        assertEquals(BootStep.SERVER_HAL_QUERY, step(round, restart, next, kill))
        assertEquals(BootStep.SERVER_HAL_QUERY, step(round, restart, end, next))
        assertEquals(BootStep.SERVER_HAL_QUERY, step(start, animation, sensors))
        assertEquals(BootStep.SERVER_HAL_QUERY, step(start, animation, health.substringBefore("Could not") +
            "Found android.hardware.health.IHealth/default in device VINTF manifest."))
        assertEquals(BootStep.ZYGOTE_STARTED, step(start, health, kill))
        assertEquals(BootStep.ZYGOTE_STARTED, step(start, animation, kill, health))
        for (invalid in listOf(health.replace("uid=1000", "uid=0"), health.replace("system_server", "zygote"),
            health.replace("10189", "9984"), health.replace("10189", "10186"), health.replace("10189", "0"))) {
            assertEquals(BootStep.ZYGOTE_STARTED, step(start, animation, invalid))
        }
    }

    @Test fun matchesSurfaceFlingerAbortToItsOwnProcess() {
        val zygote = "[    2.250470] init: ... started service 'zygote' has pid 8055"
        val surface = "[    2.372542] init: ... started service 'surfaceflinger' has pid 8122"
        val abort = "[    2.974415] init: Service 'surfaceflinger' (pid 8122) received SIGABRT"
        assertEquals(BootStep.SURFACEFLINGER_ABORTED, step(zygote, surface, abort))
        assertEquals(BootStep.ZYGOTE_STARTED, step(zygote, surface, abort.replace("8122", "8123")))
    }

    @Test fun distinguishesZygoteAbortFromAllocatorFailureAcrossRestarts() {
        val zygote = "[    2.147763] init: ... started service 'zygote' has pid 23451"
        val allocator = "[    2.184396] init: ... started service 'vendor.graphics.allocator' has pid 23480"
        val exit = "[    2.231810] init: Service 'vendor.graphics.allocator' (pid 23480) exited with status 1"
        val abort = "[    3.027187] init: Service 'zygote' (pid 23451) received SIGABRT"
        val restart = "[    7.151093] init: ... started service 'zygote' has pid 23735"
        val kill = "[    7.310025] init: Service 'zygote' (pid 23735) received SIGKILL"
        assertEquals(BootStep.ZYGOTE_AND_ALLOCATOR_FAILED, step(zygote, allocator, exit, abort, restart, kill))
        assertEquals(BootStep.ALLOCATOR_FAILED, step(allocator, exit))
        val wait = "[    3.246034] servicemanager: Caller(pid=32055,uid=1000,sid=u:r:system_server:s0) " +
            "Since 'SurfaceFlingerAIDL' could not be found trying to start it as a lazy AIDL service. " +
            "(if it's not configured to be a lazy service, it may be stuck starting or still starting)."
        assertEquals(BootStep.SERVER_WAITING_FOR_GRAPHICS, step(zygote, allocator, exit, wait, restart, kill))
        assertEquals(BootStep.ALLOCATOR_FAILED, step(wait, zygote, allocator, exit))
        assertEquals(BootStep.ALLOCATOR_FAILED, step(zygote, allocator, exit, restart, kill, wait))
        for (invalid in listOf(wait.replace("uid=1000", "uid=0"), wait.replace("system_server", "surfaceflinger"),
            wait.replace("32055", "23451"), wait.replace("SurfaceFlingerAIDL", "other"))) {
            assertEquals(BootStep.ALLOCATOR_FAILED, step(zygote, allocator, exit, invalid))
        }
        assertEquals(BootStep.ALLOCATOR_FAILED, step(zygote, allocator, exit, abort.replace("23451", "23452")))
        assertEquals(BootStep.ZYGOTE_ABORTED, step(zygote, allocator, exit.replace("23480", "23481"), abort))
        assertEquals(BootStep.ZYGOTE_STARTED, step(abort, exit, zygote, allocator))
        assertEquals(BootStep.ZYGOTE_STARTED, step(zygote, restart, abort))
        assertEquals(BootStep.ZYGOTE_STARTED, step(zygote, abort.replace("SIGABRT", "SIGKILL"), abort))
        assertEquals(BootStep.ZYGOTE_STARTED, step(zygote, allocator, exit.replace("status 1", "status 0"), exit))
        assertEquals(BootStep.ZYGOTE_STARTED, step(zygote, allocator, exit.replace("status 1", "status 10")))
    }

    @Test fun requiresZygotePidAfterSuccessfulLoaderExit() {
        val success = failed.replace("status 38", "status 0")
        val zygote = "[   22.311922] init: ... started service 'zygote' has pid 24801"
        val prefix = "$beforeBpf\n$loader"
        assertEquals(BootStep.BPF_FAILED, AppOsRuntime.bootStep("$prefix\n$failed\n$zygote"))
        assertEquals(BootStep.BPF_EXITED, AppOsRuntime.bootStep("$prefix\n$zygote\n$success"))
        assertEquals(BootStep.BPF_EXITED, AppOsRuntime.bootStep("$prefix\n$success\n$zygote".replace("24801", "0")))
        assertEquals(BootStep.ART_BOOT, AppOsRuntime.bootStep("$prefix\n$failed\n$success\n$zygote"))
        assertEquals(BootStep.ZYGOTE_STARTED, AppOsRuntime.bootStep("$prefix\n$success\n$zygote"))
    }

    @Test(timeout = 5_000)
    fun keepsLateFailuresSeparateFromGuestStdout() = runBlocking {
        val child = Child(false, "b".repeat(150_000) + "final error")
        val result = collectGuestOutput(child, 2_000L)
        assertTrue(result.stderr.endsWith("final error"))
        assertTrue(result.stderr.length <= 65536)
        assertFalse(result.output.contains("final error"))
    }

    @Test(timeout = 5_000)
    fun traceRolloverPreservesActualMountCountAndOrder() = runBlocking {
        val setup = "OPENAVM_LOOP pid=12 device=0 cmd=4c0a result=0"
        val mount = "OPENAVM_LOOP pid=12 device=0 offset=16384 size=13328384 mount=0"
        for (count in 1..2) {
            val trace = "$setup\n".padEnd(39_999, 'a') + "\n" + "$mount\n".repeat(count) + "b".repeat(49_000)
            val output = collectGuestOutput(Child(false, trace), 2_000L)
            assertTrue(output.stderr.toByteArray().size <= 65_536)
            val events = output.stderr.lineSequence().filter { it.startsWith("OPENAVM_LOOP ") }.toList()
            assertEquals(listOf(setup) + List(count) { mount }, events)
        }
    }

    @Test(timeout = 5_000)
    fun preservesFullApexEvidenceAndLaterBinderEventsAcrossManyRollovers() = runBlocking {
        val events = buildList {
            add("OPENAVM_POLICY pid=20 version=33 generation=1")
            for (id in 0..87) add("OPENAVM_LOOP pid=47 device=88 cmd=4c80 result=$id")
            for (id in 44..87) {
                add("OPENAVM_LOOP pid=47 device=$id cmd=4c0a result=0")
                add("OPENAVM_LOOP pid=47 device=$id offset=16384 size=380928 mount=0 module=com.android.test$id")
            }
            add("OPENAVM_IPC pid=47 role=2 step=apex_reply method=5 result=0")
            add("OPENAVM_EXEC pid=50 context=u:r:hal_keymint_system:s0 secure=1")
            add("OPENAVM_IPC pid=45 role=1 step=allow_keymint_add result=0")
            add("OPENAVM_IPC pid=50 role=4 step=keymint_add_reply method=5 result=0")
            add("OPENAVM_IPC pid=50 role=4 step=keymint_request method=1 result=0")
            add("OPENAVM_IPC pid=51 role=3 step=keymint_call_reply method=1 result=0")
        }
        val noise = "OPENAVM_LOOP pid=47 device=88 cmd=4c80 result=-17\n".repeat(5)
        val trace = events.joinToString("\n$noise", postfix = "\n") + "k".repeat(192 * 1024)
        val stderr = collectGuestOutput(Child(false, trace), 2_000L).stderr
        assertTrue(stderr.toByteArray().size <= 128 * 1024)
        assertEquals(events, stderr.lineSequence().filter { it.startsWith("OPENAVM_") }.toList())
    }

    @Test(timeout = 10_000)
    fun graphicsTrafficRetainsLateServerEvidenceAndStillRejectsOverflow() = runBlocking {
        val event = "OPENAVM_IPC pid=100 role=1 step=buffer_installed result=0\n"
        val server = "OPENAVM_SERVER pid=345 parent=123 event=domain"
        val noise = "k".repeat(180_000) + "final error"
        suspend fun collect(events: String) =
            collectGuestOutput(Child(false, events + noise), 3_000L) { false }.stderr
        val complete = collect(event.repeat(1000) + server + "\n")
        assertTrue(complete.lineSequence().contains(server))
        assertFalse(TRUNCATED_EVIDENCE in complete)
        val count = collect(event.repeat(2049))
        assertEquals(2048, count.lineSequence().count { it == event.trimEnd() })
        val bytes = collect(("OPENAVM_IPC " + "a".repeat(165) + "\n").repeat(1300))
        for (log in listOf(count, bytes)) {
            assertTrue(log.lineSequence().contains(TRUNCATED_EVIDENCE))
            assertTrue(log.endsWith("final error"))
            assertTrue(log.toByteArray().size <= 256 * 1024)
        }
    }

    @Test(timeout = 5_000)
    fun warnsWhenEvidenceBudgetIsExhaustedAndKeepsTheFinalError() = runBlocking {
        val event = "OPENAVM_LOOP pid=47 device=4 cmd=4c0a result=0\n"
        val trace = event.repeat(513) + "k".repeat(180_000) + "final error"
        val stderr = collectGuestOutput(Child(false, trace), 2_000L).stderr
        assertEquals(512, stderr.lineSequence().count { it == event.trimEnd() })
        assertTrue(stderr.lineSequence().contains(TRUNCATED_EVIDENCE))
        assertTrue(stderr.endsWith("final error"))
        assertTrue(stderr.toByteArray().size <= 128 * 1024)
    }

    @Test(timeout = 5_000)
    fun vendorExecSurvivesTraceRolloverAndRequiresSamePid() = runBlocking {
        val record = "OPENAVM_EXEC pid=312 context=u:r:vendor_init:s0 secure=1"
        val fork = "<6>init: Forked subcontext for 'u:r:vendor_init:s0' with pid 312"
        val output = collectGuestOutput(Child(false, "a".repeat(65_530) + "\n$record\n" + "k".repeat(180_000)))
        assertTrue(output.stderr.length <= 65_536)
        assertTrue(vendorLaunched(output.stderr, fork))
        assertFalse(vendorLaunched(output.stderr, fork + "1"))
        assertFalse(vendorLaunched(record.replace("secure=1", "secure=0"), fork))
        assertFalse(vendorLaunched(record.replace("vendor_init", "ueventd"), fork))
        assertFalse(vendorLaunched("stderr: $record", fork))
        val coldboot = "<6>init: processing action (wait_for_coldboot_done) from (<Builtin Action>:0)"
        val error = verifyGuestResult(GuestTask.START_INIT, output.copy(timedOut = true), "", coldboot)
        assertTrue(error.orEmpty().contains("设备冷启动"))
        val later = coldboot + "\n<6>init: processing action (init)"
        assertFalse(verifyGuestResult(GuestTask.START_INIT, output.copy(timedOut = true), "", later)
            .orEmpty().contains("设备冷启动"))
    }

    @Test(timeout = 5_000)
    fun keepsZygoteErrorsSeparateFromRepeatedMprotectAndKeystore() = runBlocking {
        val trace = "OPENAVM_EXEC pid=67 context=u:r:keystore:s0 secure=1\n" +
            "OPENAVM_EXEC pid=68 context=u:r:zygote:s0 secure=1\n" +
            "67 read(5, private, 42) = 42\n" +
            "68 openat(AT_FDCWD, private) = -1 ENOENT (No such file or directory)\n" +
            "68 mprotect(0, 4096, PROT_READ) = 0\n".repeat(2048) + "x".repeat(150_000)
        val output = collectGuestOutput(Child(false, trace), 2_000L)
        assertTrue(output.stderr.contains("zygote syscall tail openat(ENOENT)\n"))
        assertTrue(output.stderr.contains("keystore syscall tail read\n"))
        assertFalse(output.stderr.contains("private"))
    }

    @Test(timeout = 5_000)
    fun keepsFlingerExecAndSignalWhenTheTraceWindowRolls() = runBlocking {
        val exec = "OPENAVM_EXEC pid=47 context=u:r:surfaceflinger:s0 secure=1"
        val signal = "OPENAVM_FLINGER pid=47 signal=6 code=-1"
        val trace = "$exec\n$signal\n" + "x".repeat(150_000)
        val stderr = collectGuestOutput(Child(false, trace), 2_000L).stderr
        assertEquals("surfaceflinger", execRecord.find(stderr)?.groupValues?.get(2))
        assertTrue(signal in stderr)
    }

    @Test(timeout = 5_000)
    fun followsServerForkAcrossWindowsOnlyUntilExitAndRedactsArguments() = runBlocking {
        val exec = "OPENAVM_EXEC pid=68 context=u:r:zygote:s0 secure=1"
        val server = "OPENAVM_SERVER pid=680 parent=68 event="
        val events = listOf("forked", "startup", "domain", "library", "exit").map { server + it }
        val trace = "$exec\n680 before(0) = 0\n${events.first()}\n" +
            "680 read(7, private, 20) = 20\n".repeat(32) +
            "68 mmap(private) = 0\n680 openat(private) = -1 errno 13 (Permission denied)\n" +
            "680 mprotect(private) = 0\n".repeat(2048) +
            "680 futex(private) = -1 EAGAIN (Try again)\n6800 other(0) = 0\n" +
            events.drop(1).joinToString("\n") + "\n680 after(0) = 0\n" + "x".repeat(150_000)
        val stderr = collectGuestOutput(Child(false, trace), 2_000L).stderr
        assertEquals(events, stderr.lineSequence().filter { it.startsWith("OPENAVM_SERVER ") }.toList())
        assertTrue("zygote syscall tail mmap\n" in stderr)
        assertTrue("system_server syscall tail " + "read ".repeat(22) + "openat(-13) futex(EAGAIN)\n" in stderr)
        assertFalse("private" in stderr || "Permission denied" in stderr || "Try again" in stderr)
        assertTrue(stderr.toByteArray().size <= 128 * 1024)
    }

    @Test(timeout = 5_000)
    fun serverCallsRequireAnExactUnambiguousForkFromTheExecutedZygote() = runBlocking {
        val exec = "OPENAVM_EXEC pid=68 context=u:r:zygote:s0 secure=1"
        val fork = "OPENAVM_SERVER pid=69 parent=68 event=forked"
        for (events in listOf(
            "$fork\n$exec", "$exec\n$fork\n$fork", "$exec\n$fork extra=1",
            "$exec\n" + fork.replace("parent=68", "parent=67"),
            "$exec\n" + fork.replace("forked", "startup"),
        )) {
            val trace = "$events\n69 openat(private) = -1 errno 13\n" + "x".repeat(150_000)
            val stderr = collectGuestOutput(Child(false, trace), 2_000L).stderr
            assertFalse("system_server syscall tail" in stderr)
        }
    }

    @Test(timeout = 5_000)
    fun keepsOnlyBoundedKeystoreCallNamesFromDiscardedWindows() = runBlocking {
        val trace = "OPENAVM_EXEC pid=34 context=u:r:keystore:s0 secure=1\n" +
            "34 read(5, private, 42) = 42\n".repeat(32) +
            "34 openat(AT_FDCWD, private) = -1 errno 13 (Permission denied)\n" +
            "34 openat(AT_FDCWD, private) = -1 ENOENT (No such file or directory)\n" +
            "344 ignored(0) = 0\n" + "x".repeat(150_000)
        val output = collectGuestOutput(Child(false, trace), 2_000L)
        assertTrue(output.stderr.contains("keystore syscall tail " + "read ".repeat(22) + "openat(-13) openat(ENOENT)\n"))
        assertFalse(output.stderr.contains("private"))
        assertFalse(output.stderr.contains("ignored"))
        assertFalse(output.stderr.contains("Permission denied"))
    }

    @Test(timeout = 5_000)
    fun peerTrafficCannotDisplaceManagerEvents() = runBlocking {
        val noise = (1..100).joinToString("\n") { "OPENAVM_PEER pid=1 peer=$it context=denied" }
        val record = "OPENAVM_BINDER pid=42 handle=1 event=manager_ext"
        val output = collectGuestOutput(Child(false, "$noise\n$record\n" + "k".repeat(180_000)))
        assertEquals(8, output.stderr.lineSequence().count { it.startsWith("OPENAVM_PEER ") })
        assertEquals(1, output.stderr.lineSequence().count { it == record })
    }

    @Test(timeout = 5_000)
    fun latePipeWriterCannotBlockTimeoutOrValidatePartialEvidence() = runBlocking {
        val marker = "OPENAVM_POLICY pid=15974 version=33 generation=1\n" +
            "OPENAVM_EXEC pid=21077 context=u:r:zygote:s0 secure=1\n"
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val pipe = object : ByteArrayInputStream(marker.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n < 0) {
                    // Model a pipe that cannot be interrupted or closed by the parent.
                    while (release.count > 0) {
                        try {
                            release.await()
                        } catch (_: InterruptedException) {
                            continue
                        }
                    }
                }
                return n
            }
            override fun close() = closed.countDown()
        }
        val child = Child(true, errorPipe = pipe)
        try {
            val output = collectGuestOutput(child, 50L)
            assertTrue(child.killed && !child.isAlive && output.timedOut)
            assertTrue(marker in output.stderr && TRUNCATED_EVIDENCE in output.stderr)
            assertTrue("Guest pipe cleanup timed out" in output.stderr)
            assertEquals(0L, closed.count)
            val kernel = "<6>init: processing action (zygote-start) from (/system/etc/init/hw/init.rc:1062)\n" +
                "<6>init: ... started service 'zygote' has pid 21077"
            assertEquals(null, zygoteExecution(output.stderr, kernel))
        } finally {
            release.countDown()
        }
    }

    @Test(timeout = 5_000)
    fun marksOutputIncompleteEvenIfOnlyClosingThePipeHangsAfterNormalExit() = runBlocking {
        val release = CountDownLatch(1)
        val pipe = object : ByteArrayInputStream("final error".toByteArray()) {
            override fun close() = release.await()
        }
        val child = Child(false, errorPipe = pipe)
        try {
            val output = collectGuestOutput(child, 1_000L)
            assertTrue(output.timedOut && !child.killed)
            assertTrue(TRUNCATED_EVIDENCE in output.stderr && output.stderr.endsWith("final error"))
        } finally {
            release.countDown()
        }
    }

    @Test(timeout = 5_000)
    fun readerFailureAfterNormalExitIsStillFatal() {
        val pipe = object : InputStream() {
            override fun read(): Int = throw IOException("read failed")
        }
        val child = Child(false, errorPipe = pipe)
        val failure = assertThrows(IOException::class.java) {
            runBlocking { collectGuestOutput(child, 1_000L) }
        }
        assertEquals("read failed", failure.message)
    }

    @Test(timeout = 5_000)
    fun graphicsStopStillReapsTheRunnerAndDoesNotReportTimeout() = runBlocking {
        val child = Child(hangs = true)
        val result = collectGuestOutput(child, 4_000L) { true }
        assertTrue(result.graphicsStopped)
        assertFalse(result.timedOut)
        assertTrue(child.killed)
        assertFalse(child.isAlive)
    }

    @Test
    fun liveCompositorCannotRecoverAReapedSingleUseZygote() {
        val log = listOf(
            "<6>init: ... started service 'zygote' has pid 310",
            "<6>init: ... started service 'surfaceflinger' has pid 311",
            "<3>init: Control message: Could not find 'bootanim' for ctl.start from pid: 311 (unknown process)",
            "<6>init: Service 'zygote' (pid 310) received SIGKILL",
            "<3>init: Could not restart process 'zygote': Failed to fork: Try again",
        )
        val kernel = log.joinToString("\n")
        assertTrue(graphicsZygoteExhausted(kernel))
        assertFalse(graphicsBudgetExhausted(kernel))
        for (line in log) assertFalse(graphicsZygoteExhausted((log - line).joinToString("\n")))
        assertFalse(graphicsZygoteExhausted(log.reversed().joinToString("\n")))
        assertFalse(graphicsZygoteExhausted(kernel.replace("pid: 311", "pid: 312")))
        assertFalse(graphicsZygoteExhausted(kernel.replace("pid 310)", "pid 312)")))
        assertFalse(graphicsZygoteExhausted(kernel + "\n" + log[0].replace("310", "312")))
        assertFalse(graphicsZygoteExhausted(kernel + "\n<6>init: Service 'surfaceflinger' (pid 311) received SIGKILL"))
    }

    @Test
    fun graphicsStopRequiresTwoDeadServicesAndBothRejectedRestarts() {
        val log = listOf(
            "<6>init: ... started service 'zygote' has pid 310",
            "<6>init: ... started service 'surfaceflinger' has pid 311",
            "<6>init: Service 'surfaceflinger' (pid 311) exited with status 1",
            "<6>init: Service 'zygote' (pid 310) received SIGKILL",
            "<3>init: Could not restart process 'zygote': Failed to fork: Try again",
            "<3>init: Could not restart process 'surfaceflinger': Failed to fork: Try again",
        )
        val complete = log.joinToString("\n")
        assertTrue(graphicsBudgetExhausted(complete))
        for (line in log) assertFalse(graphicsBudgetExhausted((log - line).joinToString("\n")))
        assertFalse(graphicsBudgetExhausted(complete.replace("pid 311)", "pid 312)")))
        assertFalse(graphicsBudgetExhausted(complete + "\n" + log[1].replace("311", "312")))
        assertFalse(graphicsBudgetExhausted(log.reversed().joinToString("\n")))
    }

    @Test(timeout = 5_000)
    fun timeoutKillsAndReapsTheChild() = runBlocking {
        val child = Child(hangs = true)
        val result = collectGuestOutput(child, 20L)
        assertTrue(result.timedOut)
        assertTrue(child.killed)
        assertFalse(child.isAlive)
    }

    @Test(timeout = 5_000)
    fun cancellationTerminatesTheChildWithoutWaitingForTimeout() = runBlocking {
        val child = Child(hangs = true)
        val job = launch(Dispatchers.IO) { collectGuestOutput(child) }
        try {
            assertTrue(child.waiting.await(2, TimeUnit.SECONDS))
        } finally {
            job.cancelAndJoin()
        }
        assertTrue(child.killed)
        assertFalse(child.isAlive)
    }
}
