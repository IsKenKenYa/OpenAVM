package org.openavm.userspace

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UserspaceCheckTest {
    @Test
    fun secondStageCanBeConfirmedAfterLossOfTheFirstLogLine() {
        val trace = "OPENAVM_EXEC pid=53 context=u:r:vendor_init:s0 secure=1"
        val vendor = "<6>init: Forked subcontext for 'u:r:vendor_init:s0' with pid 53\n"
        val early = "<6>init: processing action (early-init) from (/system/etc/init/hw/init.rc:15)\n"
        val later = "<6>init: processing action (post-fs-data) from (/system/etc/init/hw/init.rc:629)\n"
        assertTrue(secondStageReached("", "<6>init: init second stage started!"))
        assertTrue(secondStageReached(trace, vendor + early + later))
        assertTrue(!secondStageReached(trace, vendor + later + early))
        assertTrue(!secondStageReached(trace, vendor + early))
        assertTrue(!secondStageReached(trace, vendor.replace("53", "54") + early + later))
    }

    @Test
    fun readyPropertyFailureAndTimeoutRemainVisibleEvenAfterPolling() {
        val log = "<3>servicemanager: Failed to set servicemanager ready property"
        val result = GuestOutput(143, "", true)
        val error = verifyGuestResult(GuestTask.SERVICE_MANAGER, result, "", log).orEmpty()
        assertTrue(error.contains("servicemanager.ready"))
        assertTrue(error.contains("超时"))
        val child = """
            <6>init: ... started service 'servicemanager' has pid 10211
            <6>init: Service 'servicemanager' (pid 10211) exited with status 1
        """.trimIndent()
        val childError = verifyGuestResult(GuestTask.START_INIT, GuestOutput(125, "", false), "", child).orEmpty()
        assertTrue(childError.contains("servicemanager 已退出"))
        assertTrue(childError.contains("诊断进程限制"))
    }

    @Test
    fun coldbootNeedsDeliveryAndThePropertyFromTheCurrentService() {
        val exec = "OPENAVM_EXEC pid=410 context=u:r:ueventd:s0 secure=1"
        val event = "OPENAVM_UEVENT pid=410 device=binder bytes=120"
        val trace = "$exec\n$event\n$event\n"
        val log = """
            <6>init: ... started service 'ueventd' has pid 410
            <6>ueventd: Coldboot took 0.004 seconds
            <6>init: Wait for property 'ro.cold_boot_done=true' took 190ms
            <6>init: processing action (SetMmapRndBits) from (<Builtin Action>:0)
        """.trimIndent()
        assertTrue(binderColdboot(trace, log))
        for (wrong in listOf(exec, event, "$event\n$exec", trace.replace("120", "119"),
            trace.replace("pid=410 device", "pid=411 device"), "$trace$exec")) {
            assertTrue(!binderColdboot(wrong, log))
        }
        for (wrong in listOf(log.replace("410", "41"), log.replace("true", "false"),
            log.substringBefore("SetMmapRndBits"), log + "\n<6>init: Service 'ueventd' (pid 410) exited")) {
            assertTrue(!binderColdboot(trace, wrong))
        }
    }

    @Test
    fun verifiesColdbootWhenPropertyWasAlreadyPublishedOnMt6989() {
        val trace = """
            OPENAVM_EXEC pid=10427 context=u:r:ueventd:s0 secure=1
            OPENAVM_UEVENT pid=10427 request=16777216 limit=33554432 backing=16777216
            OPENAVM_UEVENT pid=10427 device=binder bytes=120
        """.trimIndent()
        val log = """
            <6>init: ... started service 'ueventd' has pid 10427
            <6>ueventd: Coldboot took 0.003 seconds
            <6>init: processing action (wait_for_coldboot_done) from (<Builtin Action>:0)
            <6>init: start_waiting_for_property("ro.cold_boot_done", "true"): already set
            <6>init: processing action (SetMmapRndBits) from (<Builtin Action>:0)
        """.trimIndent()
        assertTrue(binderColdboot(trace, log))
        assertTrue(!binderColdboot(trace.substringBefore("device=binder"), log))
        assertTrue(!binderColdboot(trace, log.replace("true", "false")))
        assertTrue(!binderColdboot(trace, log.replace("already set", "waiting")))
        assertTrue(!binderColdboot(trace, log.replace("ro.cold_boot_done", "other")))
        assertTrue(!binderColdboot(trace, log.replace("wait_for_coldboot_done", "SetMmapRndBits")))
    }

    @Test
    fun checksPropertyInAnotherGuestProcess() {
        val sample = GuestOutput(0, "Android/generic:17/debug\n", false)
        assertNull(verifyGuestResult(GuestTask.READ_FINGERPRINT, sample, "Android/generic:17/debug"))
        assertNotNull(verifyGuestResult(GuestTask.READ_FINGERPRINT, sample, "other"))
        assertNotNull(verifyGuestResult(GuestTask.READ_FINGERPRINT, sample.copy(output = "\n"), ""))
    }

    @Test
    fun binderEvidenceRequiresSameProcessAndLiveFd() {
        val trace = """
            321 openat(AT_FDCWD, "/dev/binder", O_RDWR|O_CLOEXEC) = 5
            321 ioctl(5, 0xc0046209, 0x123) = 0
            321 ioctl(5, 0x40046205, 0x124) = 0
            321 mmap(NULL, 1040384, PROT_READ, MAP_PRIVATE|MAP_NORESERVE, 5, 0x0) = 0x6281000
        """.trimIndent()
        assertTrue(binderInitialized(trace))
        for (bad in listOf(
            trace.replace("321 mmap", "123 mmap"),
            trace.replace("321 mmap", "321 close(5) = 0\n321 mmap"),
            trace.replace("0x124) = 0", "0x124) = -1"),
            trace.replace("ioctl(5", "ioctl(8"),
            trace.replace("0x6281000", "-1 EINVAL"),
        )) assertTrue(!binderInitialized(bad))
    }

    @Test
    fun buildMustMatchTheOriginalBytesAndExitNormally() {
        val sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val ok = GuestOutput(0, "abc", false, "linker warning")
        assertNull(verifyGuestResult(GuestTask.READ_BUILD, ok, sha256))
        for (bad in listOf(ok.copy(output = "abc\n"), ok.copy(exitCode = 1), ok.copy(timedOut = true))) {
            assertNotNull(verifyGuestResult(GuestTask.READ_BUILD, bad, sha256))
        }
    }

    @Test
    fun linkerMustResolveBothPathsInTheGuest() {
        val output = GuestOutput(0, "/system/lib64/libbase.so\n/system/lib64/bootstrap/libc.so", false)
        assertNull(verifyGuestResult(GuestTask.LINK_INIT, output, ""))
        val wrong = output.copy(output = "/system/lib64/libbase.so\n/apex/com.android.runtime/lib64/bionic/libc.so")
        assertNotNull(verifyGuestResult(GuestTask.LINK_INIT, wrong, ""))
    }

    @Test
    fun earlyStageOutputAndSuccessfulExitNeverImplyDesktopReadiness() {
        val ok = GuestOutput(0, "init second stage started!", false)
        for (task in listOf(GuestTask.START_INIT, GuestTask.SERVICE_MANAGER)) {
            assertNotNull(verifyGuestResult(task, ok, ""))
            assertNotNull(verifyGuestResult(task, ok.copy(timedOut = true), ""))
        }
        val propertyFailure = verifyGuestResult(
            GuestTask.START_INIT, ok.copy(exitCode = 1), "", "<2>init: Failed to initialize property area",
        )
        assertTrue(propertyFailure.orEmpty().contains("属性区"))
        val missing = ok.copy(exitCode = 1, stderr = "Binder driver '/dev/binder' could not be opened.")
        assertTrue(verifyGuestResult(GuestTask.SERVICE_MANAGER, missing, "").orEmpty().contains("/dev/binder"))
    }
}
