// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppOsRuntimeTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cancelledInitRetainsOnlyTheFinalRendererCounters() = runBlocking {
        val log = folder.newFile()
        val prior = "run=a build=test slot=gsi\n" +
            "run=a process=boot-link exit=0 timedOut=false ms=10 valid=true stdout=0 stderr=0 pipeIncomplete=false\n"
        log.writeText(prior)
        var summary: String? = null
        val session = launch(start = CoroutineStart.UNDISPATCHED) {
            AppOsRuntime.exclusiveSession {
                AppOsRuntime.withInitDiagnostics(log, "a", { summary }) {
                    try {
                        awaitCancellation()
                    } finally {
                        summary = "gpu hz=144 posted=true native_swaps=203"
                    }
                }
            }
        }
        session.cancelAndJoin()
        assertTrue(session.isCancelled)
        assertTrue(AppOsRuntime.exclusiveSession { true })
        assertEquals(prior + "run=a process=init stop=CANCELLED\n" +
            "run=a boot stage=PREPARING\n" +
            "run=a end=CANCELLED exit=unknown timedOut=unknown pipeIncomplete=unknown\n" +
            "run=a gpu hz=144 posted=true native_swaps=203\n", log.readText())
    }

    @Test fun cancellationNeverDuplicatesAnOutcomeOrChangesTheNextRun() = runBlocking {
        val log = folder.newFile()
        val prior = "run=a build=test slot=gsi\n"
        val cancelled = CancellationException("private diagnostic")
        suspend fun cancelInit() {
            val failure = runCatching {
                AppOsRuntime.withInitDiagnostics(log, "a", { null }) { throw cancelled }
            }.exceptionOrNull()
            assertSame(cancelled, failure)
        }
        log.writeText(prior)
        repeat(2) { cancelInit() }
        assertEquals(prior + "run=a process=init stop=CANCELLED\n" +
            "run=a boot stage=PREPARING\n" +
            "run=a end=CANCELLED exit=unknown timedOut=unknown pipeIncomplete=unknown\n", log.readText())
        for (existing in listOf(
            prior + "run=a stage=init exit=0 valid=true\n",
            prior + "run=a process=init exit=0 timedOut=false\n" +
                "run=a end=PROCESS_EXIT exit=0 timedOut=false pipeIncomplete=false\n",
            "run=ab build=test slot=ota\n",
        )) {
            log.writeText(existing)
            cancelInit()
            assertEquals(existing, log.readText())
        }
    }

    @Test fun cancellationDuringPreparationRecordsTheCurrentStep() = runBlocking {
        val log = folder.newFile()
        val prior = "run=a build=test slot=gsi\n" +
            "run=a process=loader exit=0 timedOut=false ms=1 valid=true stdout=0 stderr=0 pipeIncomplete=false\n" +
            "run=a process=store exit=0 timedOut=false ms=2 valid=true stdout=0 stderr=0 pipeIncomplete=false\n"
        log.writeText(prior)
        val cancelled = CancellationException()
        val failure = runCatching {
            AppOsRuntime.withInitDiagnostics(
                log, "a", { null }, step = { "linker" },
            ) { throw cancelled }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        assertEquals(prior + "run=a process=linker stop=CANCELLED\n" +
            "run=a boot stage=PREPARING\n" +
            "run=a end=CANCELLED exit=unknown timedOut=unknown pipeIncomplete=unknown\n", log.readText())
    }

    @Test fun cancellationWithUnavailableInitOutputReportsUnknownStage() = runBlocking {
        val log = folder.newFile()
        val prior = "run=a build=test slot=gsi\n"
        log.writeText(prior)
        val cancelled = CancellationException()
        val failure = runCatching {
            AppOsRuntime.withInitDiagnostics(
                log, "a", { null }, { BootTracker("a").cancel("a", "INIT_UNAVAILABLE")!! },
            ) { throw cancelled }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        assertEquals(prior + "run=a process=init stop=CANCELLED\n" +
            "run=a boot stage=UNKNOWN reason=INIT_UNAVAILABLE\n" +
            "run=a end=CANCELLED exit=unknown timedOut=unknown pipeIncomplete=unknown\n", log.readText())
    }

    private val policyLoad = "[    0.402000] init: Loading SELinux policy"
    private val policyReceipt = "appos-kernel: selinux: verified v33 MLS bytes=889797 allow=1 deny=1"
    private val secondStage = "[    0.510000] init: init second stage started!"
    private val bootstrap = "[    0.600000] apexd-bootstrap: Activated 4 packages. duration=10ms"
    private val bootstrapExit =
        "[    0.700000] init: Service 'apexd-bootstrap' (pid 100) exited with status 0 waiting took 0.010000 seconds"
    private val postFsData =
        "[    0.800000] init: processing action (post-fs-data) from (/system/etc/init/hw/init.rc:1234)"
    private val apexActivated = "[    1.000000] apexd: Activated 44 packages. duration=100ms"
    private val apexConfigured =
        "[    1.100000] init: Command 'perform_apex_config' action=post-fs-data " +
            "(/system/etc/init/hw/init.rc:1234) took 1ms and succeeded"
    private val artBoot =
        "[    1.200000] init: Service 'art_boot' (pid 200) exited with status 0 waiting took 0.010000 seconds"
    private val bpfStart = "[    1.300000] init: ... started service 'bpfloader' has pid 201"
    private val bpfExit =
        "[    1.400000] init: Service 'bpfloader' (pid 201) exited with status 0 waiting took 0.100000 seconds"
    private val zygoteStart = "[    2.000000] init: ... started service 'zygote' has pid 300"
    private val animationStart = "[    2.100000] init: ... started service 'bootanim' has pid 301"
    private val serverQuery =
        "[    3.000000] servicemanager: Caller(pid=400,uid=1000,sid=u:r:system_server:s0) " +
            "Could not find android.hardware.health.IHealth/default in the VINTF manifest. " +
            "No alternative instances declared in VINTF."
    private val bootAnimationExit =
        "[    8.000000] init: Service 'bootanim' (pid 301) exited with status 0 waiting took 0.010000 seconds"
    private val bootCompleted =
        "[    8.100000] init: processing action (sys.boot_completed=1) from (/system/etc/init/hw/init.rc:1234)"
    private val previewFrame = "appos-kernel: preview 1234567890abcdef1234567890abcdef " +
        "width=1024 height=768 format=1 color=1 bytes=3145744 sha256=" + "a".repeat(64)
    private val streamFirstFrame = "appos-kernel: stream first frame"
    private val touchQueued = "appos-kernel: touch report queued"
    private val navigationQueued = "appos-kernel: Guest navigation key queued"
    private val wakeQueued = "appos-kernel: Guest wake key queued"

    private fun preparationLog() = listOf(
        policyLoad, policyReceipt, secondStage, bootstrap, bootstrapExit, postFsData,
    ).joinToString("\n")

    private fun apexLog() = preparationLog() + "\n" + listOf(
        apexActivated, apexConfigured, artBoot, bpfStart, bpfExit,
    ).joinToString("\n")

    private fun zygoteLog() = apexLog() + "\n" + zygoteStart

    private fun servicesLog() = zygoteLog() + "\n" + listOf(animationStart, serverQuery).joinToString("\n")

    private fun bootedLog() = servicesLog() + "\n" + listOf(bootAnimationExit, bootCompleted).joinToString("\n")

    @Test fun bootStagesUseOrderedRecordsForTheCurrentProfile() {
        assertEquals(BootStage.PREPARING, AppOsRuntime.bootStage(preparationLog()))
        assertEquals(BootStage.APEX, AppOsRuntime.bootStage(apexLog()))
        assertEquals(BootStage.ZYGOTE, AppOsRuntime.bootStage(zygoteLog()))
        assertEquals(BootStage.SYSTEM_SERVICES, AppOsRuntime.bootStage(servicesLog()))
        assertEquals(BootStage.APEX, AppOsRuntime.bootStage("$serverQuery\n$zygoteStart\n$apexActivated"))
        assertEquals(BootStage.APEX, AppOsRuntime.bootStage("$apexActivated\n$serverQuery"))
        val framework = AppOsSource.Ota("cp", framework = true)
        val cpLog = servicesLog().replace("44 packages", "39 packages").replace("889797", "1173233")
        assertEquals(BootStage.SYSTEM_SERVICES, AppOsRuntime.bootStage(cpLog, framework))
        assertEquals(BootStage.PREPARING, AppOsRuntime.bootStage(cpLog))
        assertEquals(BootStage.PREPARING, AppOsRuntime.bootStage(servicesLog(), framework))
        assertEquals(BootStage.PREPARING, AppOsRuntime.bootStage("sys.boot_completed=1\n<6>$bootCompleted"))
    }

    @Test fun framesAndQueuedInputNeverProveTheContentsOfTheScreen() {
        val id = "12345678-90ab-cdef-1234-567890abcdef"
        val boot = bootedLog()
        assertEquals(BootStage.FIRST_FRAME, AppOsRuntime.bootStage(streamFirstFrame))
        assertEquals(BootStage.FIRST_FRAME, AppOsRuntime.bootStage(servicesLog(), frameSeen = true))
        assertEquals(BootStage.BOOT_COMPLETED, AppOsRuntime.bootStage(boot, frameSeen = true))
        assertEquals(BootStage.BOOT_COMPLETED, AppOsRuntime.bootStage("$streamFirstFrame\n$boot"))
        assertEquals(BootStage.POST_BOOT_FRAME, AppOsRuntime.bootStage("$boot\n$streamFirstFrame"))
        val preview = "$boot\n$previewFrame"
        assertEquals(BootStage.BOOT_COMPLETED, AppOsRuntime.bootStage(preview))
        assertEquals(BootStage.BOOT_COMPLETED, AppOsRuntime.bootStage(preview, runId = "other"))
        assertEquals(BootStage.POST_BOOT_FRAME, AppOsRuntime.bootStage(preview, runId = id))
        for (input in listOf(touchQueued, navigationQueued, wakeQueued)) {
            assertEquals(BootStage.BOOT_COMPLETED, AppOsRuntime.bootStage("$boot\n$input"))
            assertEquals(BootStage.POST_BOOT_FRAME, AppOsRuntime.bootStage("$preview\n$input", runId = id))
        }
        assertEquals(BootStage.APP_INSTALLED,
            AppOsRuntime.bootStage(boot, install = InstallEvidence(true, false)))
        assertEquals(BootStage.APP_OPENED,
            AppOsRuntime.bootStage(boot, install = InstallEvidence(true, true)))
    }

    @Test fun cancellationAfterUserStopRetainsTheFinalExitAndFilteredNetworkRecords() = runBlocking {
        val log = folder.newFile().apply { writeText("run=a build=test slot=gsi\n") }
        val tracker = BootTracker("a")
        val cancelled = CancellationException()
        val diagnostics = bootedLog() + "\nappos-kernel: openavm-dns: ndk-answer\n" +
            "appos-kernel: openavm-outbound: dial-timeout\n" +
            "appos-kernel: openavm-dns: ndk-answer private.example"
        val failure = runCatching {
            AppOsRuntime.withInitDiagnostics(log, "a", { "gpu invalid" }, { tracker.cancel("a")!! }) {
                AppOsRuntime.recordInit(
                    log, tracker, AppOsSource.Gsi, GuestOutput(143, "", false, diagnostics, pipeIncomplete = true),
                    AppOsSession.End.USER, 100, frameSeen = true, counters = "gpu hz=144 posted=true",
                    cancelled = false, requestedInstall = false,
                )
                throw cancelled
            }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        val report = tracker.cancel("a")!!
        assertEquals(BootStage.BOOT_COMPLETED, report.stage)
        assertEquals(EndReason.USER, report.end)
        assertEquals(143, report.exitCode)
        assertEquals(true, report.pipeIncomplete)
        assertTrue("openavm-dns: ndk-answer" in report.events)
        assertTrue("openavm-outbound: dial-timeout" in report.events)
        val lines = log.readLines()
        assertEquals("run=a end=USER exit=143 timedOut=false pipeIncomplete=true",
            lines.single { it.startsWith("run=a end=") })
        assertEquals("run=a gpu hz=144 posted=true", lines.single { it.startsWith("run=a gpu ") })
        assertTrue("run=a openavm-outbound: dial-timeout" in lines)
        assertFalse(lines.any { "private.example" in it })
    }

    @Test fun cancellationCanFlushAnAlreadyFrozenTimeoutWithoutChangingIt() = runBlocking {
        val log = folder.newFile().apply { writeText("run=a build=test slot=gsi\n") }
        val tracker = BootTracker("a")
        val frozen = tracker.finish("a", null, timedOut = true, exitCode = 143,
            pipeIncomplete = true, events = listOf("openavm-dns: ndk-failure"))!!
        val cancelled = CancellationException()
        val failure = runCatching {
            AppOsRuntime.withInitDiagnostics(log, "a", { null }, { tracker.cancel("a")!! }) {
                throw cancelled
            }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        assertSame(frozen, tracker.report)
        assertTrue("run=a end=TIMEOUT exit=143 timedOut=true pipeIncomplete=true" in log.readLines())
        assertTrue("run=a openavm-dns: ndk-failure" in log.readLines())
    }

    @Test fun cancellationDuringInitKeepsTheReapedExitCodeAndInstallReceipt() {
        val log = folder.newFile().apply { writeText("run=a build=test slot=ota\nrun=a install=OPEN_FAILED\n") }
        val tracker = BootTracker("a")
        val report = AppOsRuntime.recordInit(
            log, tracker, AppOsSource.Ota("cp", framework = true),
            GuestOutput(137, "", false, "appos-kernel: openavm-ethernet: configured"),
            null, 200, frameSeen = false, counters = null, cancelled = true, requestedInstall = true,
        )
        assertEquals(EndReason.CANCELLED, report.end)
        assertEquals(137, report.exitCode)
        assertEquals(false, report.timedOut)
        assertEquals(false, report.pipeIncomplete)
        assertEquals(BootStage.APP_INSTALLED, report.stage)
        assertTrue("openavm-ethernet: configured" in report.events)
        assertSame(report, tracker.cancel("a"))
        assertTrue("run=a end=CANCELLED exit=137 timedOut=false pipeIncomplete=false" in log.readLines())
    }

    @Test fun endReasonSeparatesUserStopTimeoutSignalAndCrash() {
        // Pure mapping coverage; production init currently passes Long.MAX_VALUE.
        assertEquals(EndReason.USER, endReason(AppOsSession.End.USER, timedOut = false, exitCode = 143))
        assertEquals(EndReason.THERMAL, endReason(AppOsSession.End.THERMAL, timedOut = false, exitCode = 143))
        assertEquals(EndReason.DISCONNECTED, endReason(AppOsSession.End.DISCONNECTED, timedOut = false, exitCode = 143))
        assertEquals(EndReason.NO_DISPLAY, endReason(AppOsSession.End.NO_DISPLAY, timedOut = false, exitCode = 137))
        assertEquals(EndReason.FALLBACK_LIMIT, endReason(AppOsSession.End.FALLBACK_LIMIT, timedOut = false, exitCode = 143))
        assertEquals(EndReason.TIMEOUT, endReason(null, timedOut = true, exitCode = 143))
        assertEquals(EndReason.SIGNAL_TERM, endReason(null, timedOut = false, exitCode = 143))
        assertEquals(EndReason.SIGNAL_KILL, endReason(null, timedOut = false, exitCode = 137))
        assertEquals(EndReason.CRASH, endReason(null, timedOut = false, exitCode = 1))
        assertEquals(EndReason.CRASH, endReason(null, timedOut = false, exitCode = 134))
        assertEquals(EndReason.PROCESS_EXIT, endReason(null, timedOut = false, exitCode = 0))
        assertTrue(endReason(null, timedOut = false, exitCode = 143) != EndReason.USER)
    }

    @Test fun trackerFreezesVerifiedUserStopAndIgnoresLateOrForeignEvents() {
        val tracker = BootTracker("run-1")
        assertTrue(tracker.advance("run-1", BootStage.POST_BOOT_FRAME))
        assertFalse(tracker.advance("old-run", BootStage.APP_OPENED))
        assertFalse(tracker.observeFrame("old-run"))
        assertFalse(tracker.observeInstall("old-run", InstallEvidence(true, true)))
        val report = tracker.finish(
            "run-1", AppOsSession.End.USER, timedOut = false, exitCode = 143,
            pipeIncomplete = false, evidence = "SERVER_HAL_QUERY",
        )!!
        assertEquals(BootStage.POST_BOOT_FRAME, report.stage)
        assertEquals(EndReason.USER, report.end)
        assertEquals(143, report.exitCode)
        assertEquals(false, report.timedOut)
        assertEquals("SERVER_HAL_QUERY", report.evidence)
        // Old stage/end events cannot overwrite the verified user stop.
        assertFalse(tracker.advance("run-1", BootStage.SYSTEM_SERVICES))
        assertFalse(tracker.observeFrame("run-1"))
        assertFalse(tracker.observeInstall("run-1", InstallEvidence(true, true)))
        assertEquals(report, tracker.finish("run-1", null, timedOut = false, exitCode = 1))
        assertEquals(report, tracker.cancel("run-1"))
        assertEquals(BootStage.POST_BOOT_FRAME, tracker.stage)
        assertNull(tracker.finish("old-run", AppOsSession.End.USER, timedOut = false, exitCode = 143))
        assertNull(tracker.cancel("old-run"))
    }

    @Test fun timeoutNonUserSigtermCrashAndCancelKeepRawStatus() {
        val timeout = BootTracker("t").apply { advance("t", BootStage.SYSTEM_SERVICES) }
        val timedOut = timeout.finish("t", null, timedOut = true, exitCode = 143)!!
        assertEquals(EndReason.TIMEOUT, timedOut.end)
        assertEquals(143, timedOut.exitCode)
        assertEquals(BootStage.SYSTEM_SERVICES, timedOut.stage)

        val term = BootTracker("s").apply { advance("s", BootStage.FIRST_FRAME) }
        val signal = term.finish("s", null, timedOut = false, exitCode = 143)!!
        assertEquals(EndReason.SIGNAL_TERM, signal.end)
        assertEquals(143, signal.exitCode)
        assertTrue(signal.end != EndReason.USER)

        val crash = BootTracker("c").apply { advance("c", BootStage.ZYGOTE) }
        val crashed = crash.finish("c", null, timedOut = false, exitCode = 134)!!
        assertEquals(EndReason.CRASH, crashed.end)
        assertEquals(134, crashed.exitCode)

        val cancel = BootTracker("k").apply { advance("k", BootStage.APEX) }
        val cancelled = cancel.cancel("k")!!
        assertEquals(EndReason.CANCELLED, cancelled.end)
        assertEquals(BootStage.APEX, cancelled.stage)
        assertNull(cancelled.exitCode)
        assertNull(cancelled.timedOut)
        assertNull(cancelled.pipeIncomplete)
        assertNull(cancelled.evidence)
        assertNull(cancelled.stageUnknownReason)
        assertFalse(cancel.advance("k", BootStage.POST_BOOT_FRAME))
        assertEquals(cancelled, cancel.finish("k", AppOsSession.End.USER, timedOut = false, exitCode = 0))

        val unknown = BootTracker("u").cancel("u", "INIT_UNAVAILABLE")!!
        assertEquals(BootStage.PREPARING, unknown.stage)
        assertEquals(EndReason.CANCELLED, unknown.end)
        assertEquals("INIT_UNAVAILABLE", unknown.stageUnknownReason)
    }

    @Test fun consecutiveRunsAndInstanceSwitchesKeepEvidenceSeparate() {
        val stages = listOf(BootStage.APEX, BootStage.SYSTEM_SERVICES, BootStage.POST_BOOT_FRAME)
        for ((index, expected) in stages.withIndex()) {
            val id = "run-$index"
            val tracker = BootTracker(id)
            assertEquals(BootStage.PREPARING, tracker.stage)
            tracker.advance(id, expected)
            val report = tracker.finish(id, AppOsSession.End.USER, timedOut = false, exitCode = 143)!!
            assertEquals(expected, report.stage)
            assertEquals(EndReason.USER, report.end)
            assertEquals(143, report.exitCode)
            val next = BootTracker("run-${index + 1}")
            assertFalse(next.advance(id, BootStage.APP_OPENED))
            assertEquals(BootStage.PREPARING, next.stage)
        }
        // Only the real GuestInstall.kt verdict tokens are accepted.
        val log = "run=gsi install=VERIFIED\n" +
            "run=ota install=OPEN_REQUESTED\n" +
            "run=fail install=OPEN_FAILED\n" +
            "run=mis install=MISMATCH\n"
        assertEquals(InstallEvidence(true, false), installEvidence(log, "gsi"))
        assertEquals(InstallEvidence(true, true), installEvidence(log, "ota"))
        assertEquals(InstallEvidence(true, false), installEvidence(log, "fail"))
        assertEquals(InstallEvidence(false, false), installEvidence(log, "mis"))
        assertEquals(InstallEvidence(false, false), installEvidence(log, "other"))
        assertEquals(InstallEvidence(), installEvidence(log + log, "ota"))
        assertEquals(InstallEvidence(), installEvidence("run=ota install=OPEN_REQUESTED extra", "ota"))
    }

    @Test fun failureReceiptsDoNotCopyPrivatePathsOrSerialNumbers() {
        assertEquals("UNPACK", safeFailureReason("appos-unpack: /data/user/0/private serial=ABC123"))
        assertEquals("FIRST_STAGE", safeFailureReason("appos-kernel: first stage: /private/path serial=XYZ"))
        assertNull(safeFailureReason("unrelated /private/path serial=XYZ"))
    }

    @Test fun logFailureCannotReplaceCancellation() = runBlocking {
        val log = folder.newFolder()
        val cancelled = CancellationException()
        val failure = runCatching {
            AppOsRuntime.withInitDiagnostics(log, "a", { null }) { throw cancelled }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        assertTrue(cancelled.suppressed.any { it is IOException })
    }

    @Test fun onlyStoreAndOfflineFilesSeeTheSelectedPreparationIdentity() {
        val ota = AppOsSource.Ota("e2e27012-d6cc-4013-b6fc-47213de2167b")
        assertTrue(ota.image == "no_backup/ota-images/ready/system.img")
        assertTrue(AppOsSource.Gsi.image == "files/images/system-gsi.img")
        for (stage in listOf("loader", "store", "files", "linker", "secilc", "boot-link", "init")) {
            val original = AppOsRuntime.launchEnvironment(stage, false)
            val alternate = AppOsRuntime.launchEnvironment(stage, false, source = ota)
            assertTrue(original["APPOS_GUEST_DIR"] == "no_backup/appos-guest")
            assertTrue(alternate["APPOS_GUEST_DIR"] == "no_backup/appos-ota")
            assertFalse("OPENAVM_PREPARED_ID" in original)
            assertTrue(alternate["OPENAVM_PREPARED_ID"] == if (stage == "store" || stage == "files") ota.id else null)
            if (stage == "files") assertFalse("APPOS_GUEST_NET" in AppOsRuntime.launchEnvironment(stage, true))
        }
    }

    @Test fun sessionsAreExclusiveAndFailuresReleaseTheSlot() {
        val nested = runCatching {
            AppOsRuntime.exclusiveSession {
                AppOsRuntime.exclusiveSession { true }
            }
        }
        assertTrue(nested.exceptionOrNull() is IllegalStateException)
        assertTrue(AppOsRuntime.exclusiveSession { true })
    }

    @Test fun regionalProbeRequiresBothInternetAndAnExplicitSelection() {
        val key = "OPENAVM_REGION_PROBE"
        assertTrue(AppOsRuntime.launchEnvironment("init", true, true)[key] == "cn")
        assertFalse(key in AppOsRuntime.launchEnvironment("init", true))
        assertFalse(key in AppOsRuntime.launchEnvironment("init", false, true))
        assertFalse(key in AppOsRuntime.launchEnvironment("store", true, true))
    }

    @Test fun networkIsLimitedToOneExplicitInit() {
        val key = "APPOS_GUEST_NET"
        assertTrue(AppOsRuntime.launchEnvironment("init", true)[key] == "1")
        assertFalse(key in AppOsRuntime.launchEnvironment("init", false))
        for (stage in listOf("", "prepare", "unpack", "init-check", "policy")) {
            assertFalse(key in AppOsRuntime.launchEnvironment(stage, true))
        }
    }

    @Test fun networkReceiptsNeverRecordQueries() {
        val answer = "appos-kernel: openavm-dns: ndk-answer"
        val failure = "appos-kernel: openavm-dns: ndk-failure"
        val raw = listOf("$answer example.com", "guest: $answer", answer, answer, failure, "$failure 10.0.2.3")
        val log = raw.joinToString("\n")
        assertTrue(AppOsRuntime.bootRecord.findAll(log).map { it.value }.toList() == listOf(answer, answer, failure))
        assertTrue(AppOsRuntime.displayEvents(log, "a".repeat(32)) ==
            listOf("openavm-dns: ndk-answer", "openavm-dns: ndk-failure"))
    }

    @Test fun outboundFailureReasonsAreBoundedAndNeverIncludeAddressesOrCallerDetails() {
        val reasons = listOf(
            "ipv4-nonpublic", "tcp-nonweb", "udp-nondns", "ipv6-native", "permission", "dial-refused",
            "dial-timeout", "dial-unreachable", "dial-other",
        ).map { "appos-kernel: openavm-outbound: $it" }
        val invalid = listOf(
            "${reasons[0]} 10.0.0.1", "${reasons[1]}:8443", "${reasons[2]} example.com", "${reasons[4]} uid=10001",
            "guest: ${reasons[5]}", "appos-kernel: openavm-outbound: dial-unknown",
        )
        val raw = (invalid + reasons + reasons).joinToString("\n")
        assertEquals(reasons + reasons, AppOsRuntime.bootRecord.findAll(raw).map { it.value }.toList())
        val noisy = (1..8).joinToString("\n") { "appos-kernel: openavm-ethernet: config-error=$it" }
        val events = AppOsRuntime.displayEvents("$noisy\n$raw", "a".repeat(32))
        assertEquals(reasons.map { it.removePrefix("appos-kernel: ") }, events.drop(7))
    }

    @Test fun renderReleaseReceiptMustBeAnExactKernelRecord() {
        val event = "Guest DRM render handle released"
        val line = "appos-kernel: $event"
        val log = listOf("unrelated $line", line, "$line handle=123", event).joinToString("\n")
        assertTrue(AppOsRuntime.bootRecord.findAll(log).map { it.value }.toList() == listOf(line))
        assertTrue(AppOsRuntime.displayEvents(log, "b".repeat(32)) == listOf(event))
    }

    @Test fun lateGraphicsFailuresHaveTheirOwnBoundAndCannotIncludeGuestText() {
        val nav = "appos-kernel: Guest navigation key queued"
        val failures = listOf("create", "import", "export", "map").map {
            "appos-kernel: Guest DRM failure op=$it errno=12 used=201326592 bytes=0"
        }
        val create = failures.first().replace("bytes=0", "bytes=3031040")
        val malformed = listOf(
            "$create detail", "prefix $create", create.replace("create", "other"),
            create.replace("errno=12", "errno=0"), create.replace("bytes=3031040", "bytes=100000000"),
            create.replace("used=201326592", "used=-1"),
        )
        for (line in malformed) assertFalse(AppOsRuntime.bootRecord.containsMatchIn(line))
        for (line in failures + create) assertTrue(AppOsRuntime.bootRecord.matches(line))
        val log = List(30) { nav } + malformed + create + failures + List(20) { create }
        val events = AppOsRuntime.displayEvents(log.joinToString("\n"), "a".repeat(32))
        assertTrue(events.size == 32)
        assertTrue(events.drop(20) == (listOf(create) + failures + List(7) { create })
            .map { it.removePrefix("appos-kernel: ") })
    }

    @Test fun keyLogsAcceptOnlyKnownQueueReceipts() {
        val marker = "Guest navigation key queued"
        val wake = "Guest wake key queued"
        val log = listOf(
            "appos-kernel: $marker",
            "appos-kernel: $wake",
            "appos-kernel: $wake 143",
            "appos-kernel: Guest wake key completed",
            "appos-kernel: $marker 172",
            "appos-kernel: Guest unknown key queued",
        ).joinToString("\n")
        assertTrue(AppOsRuntime.displayEvents(log, "a".repeat(32)) == listOf(marker, wake))
    }

    @Test fun goldfishReportsOnlyTheVerifiedProfileAndBoundedReasons() {
        val signal = "goldfish_sync Vulkan SIGNAL received"
        val selected = "Guest Goldfish 17096306 graphics verified vulkan=true"
        val fallback = "Goldfish Vulkan verification failed (13), using GLES"
        val old = "Guest Goldfish 17096306 graphics verified"
        val ring = "$selected asg=true"
        val current = "$ring mesa=true gralloc_pair=true"
        assertEquals(
            listOf(current),
            AppOsRuntime.displayEvents("appos-kernel: $current\nappos-kernel: $current fd=4", "a".repeat(32)),
        )
        val pipe = "$old vulkan=false asg=false"
        val log = listOf(old, selected, signal, ring, pipe, "$signal fd=52", fallback, "$selected /private/file",
            "$selected asg=unknown", "$old vulkan=false asg=true", "$ring fd=54",
            fallback.replace("13", "12345"), selected.replace("true", "assumed"))
            .joinToString("\n") { "appos-kernel: $it" }
        assertTrue(AppOsRuntime.displayEvents(log, "a".repeat(32)) == listOf(old, selected, signal, ring, pipe, fallback))
    }

    @Test fun displayEvidenceMustBeBoundedAndSpecificToOneRun() {
        val run = "12345678-90ab-cdef-1234-567890abcdef"
        val token = run.replace("-", "")
        val frame = "width=1024 height=768 format=1 color=1 bytes=3145744 sha256=" + "a".repeat(64)
        val event = "appos-kernel: preview $token $frame"
        val complete = "[    8.102423] init: processing action (sys.boot_completed=1) from (/system/etc/init/hw/init.rc:1234)"
        val log = listOf(event, event.replace(token, "0".repeat(32)), "$event other", "sys.boot_completed=1",
            "appos-kernel: touch channel attached", complete, complete.replace("=1", "=0")).joinToString("\n")
        assertTrue(AppOsRuntime.displayEvents(log, run) == listOf("preview $frame", "touch channel attached",
            "init action sys.boot_completed=1"))
        assertTrue(AppOsRuntime.displayEvents(List(30) { event }.joinToString("\n"), run).size == 20)
    }

    @Test fun requiresPolicyLoadAndOrderedNativeReceipt() {
        val load = "[    0.402000] init: Loading SELinux policy"
        val trusted = "appos-kernel: selinux: verified v33 MLS bytes=889797 allow=1 deny=1"
        val second = "[    0.510000] init: init second stage started!"
        val accepted = "$load\n$trusted"
        assertTrue(AppOsRuntime.bootStep(accepted) == AppOsRuntime.BootStep.POLICY)
        assertTrue(AppOsRuntime.bootStep("$accepted\n$second") == AppOsRuntime.BootStep.SECOND_STAGE)
        assertTrue(AppOsRuntime.bootStep("$second\n$accepted") == AppOsRuntime.BootStep.POLICY)
        for (bad in listOf(trusted, "$trusted\n$load", "$accepted\n$trusted", "$load\ninit: $trusted",
            accepted.replace("deny=1", "deny=0"), accepted.replace("889797", "886453"))) {
            assertTrue(AppOsRuntime.bootStep(bad) == AppOsRuntime.BootStep.NO_REPORT)
        }
        val reject = "appos-kernel: selinux: policy validation failed errno=13"
        assertTrue(AppOsRuntime.bootStep("$accepted\n$reject\n$second") == AppOsRuntime.BootStep.REJECTED)
    }

    private fun output(text: String) = GuestOutput(0, text, false)

    @Test fun frameworkStoreAndPolicyCannotBeUsedAcrossBootSlots() {
        val source = AppOsSource.Ota("slot", framework = true)
        val env = AppOsRuntime.launchEnvironment("store", false, source = source)
        assertEquals("no_backup/appos-framework", env["APPOS_GUEST_DIR"])
        assertEquals("no_backup/ota-framework/ready/system.img", source.image)
        assertEquals("CP2A.260605.016", env["APPOS_EXPECT_BUILD"])
        assertEquals("slot", env["OPENAVM_PREPARED_ID"])
        val receipt = "OPENAVM_APPOS_STORE_V1 build=CP2A.260605.016 apex=39 created=0"
        assertTrue(AppOsRuntime.checkedStore(output(receipt), source))
        assertFalse(AppOsRuntime.checkedStore(output(receipt)))
        assertFalse(AppOsRuntime.checkedStore(output(receipt.replace("39", "44")), source))
        val log = "[    0.402000] init: Loading SELinux policy\n" +
            "appos-kernel: selinux: verified v33 MLS bytes=1173233 allow=1 deny=1"
        assertEquals(AppOsRuntime.BootStep.POLICY, AppOsRuntime.bootStep(log, source))
        assertEquals(AppOsRuntime.BootStep.NO_REPORT, AppOsRuntime.bootStep(log))
        for (other in listOf("889797", "1172152")) {
            assertEquals(AppOsRuntime.BootStep.NO_REPORT, AppOsRuntime.bootStep(log.replace("1173233", other), source))
        }
    }

    @Test fun requiresExecAndARealTrapFromThisLoader() {
        val boot = """{"check":"M1-01","case":"boot","result":"pass","detail":{"argv0_ok":1,"entry_ok":1,"phdr_ok":1,"argc":1,"at_pagesz":4096}}"""
        val probe = """{"check":"M5-12","case":"selfcheck","result":"pass","detail":{"stub":1,"errno":38,"trapped":1,"at_pagesz":4096,"image":${0x5a00000000L}}}"""
        val ok = output("$boot\n$probe\n")
        assertTrue(AppOsRuntime.checkedLoader(ok))
        assertFalse(AppOsRuntime.checkedLoader(output(probe)))
        assertFalse(AppOsRuntime.checkedLoader(output(ok.output.replace("4096", "16384"))))
        assertFalse(AppOsRuntime.checkedLoader(output(ok.output.replace("trapped\":1", "trapped\":0"))))
        assertFalse(AppOsRuntime.checkedLoader(ok.copy(timedOut = true)))
    }

    @Test fun matchesCreatedOrReverifiedStoreOnly() {
        val line = "OPENAVM_APPOS_STORE_V1 build=DP11.261030.003 apex=44 created="
        for (flag in 0..1) assertTrue(AppOsRuntime.checkedStore(output("$line$flag\n")))
        assertFalse(AppOsRuntime.checkedStore(output(line + "2")))
        assertFalse(AppOsRuntime.checkedStore(output(line.replace("44", "43") + "1")))
        assertFalse(AppOsRuntime.checkedStore(output(line + "1").copy(exitCode = 1)))
    }

    @Test fun android17BootstrapHelpUsesProgramAndIsNotDependencyEvidence() {
        val help = output("Usage: /system/bin/bootstrap/linker64 [--list] PROGRAM [ARGS-FOR-PROGRAM...]\nPT_INTERP\n")
        assertTrue(AppOsRuntime.checkedLinker(help))
        assertFalse(AppOsRuntime.checkedLinker(help.copy(exitCode = 1)))
        assertFalse(AppOsRuntime.checkedLinker(output(help.output.replace("bootstrap/", ""))))
        assertFalse(AppOsRuntime.checkedInitLibraries(help))
    }

    @Test fun initMustResolveEveryLibraryOnceFromItsExpectedDirectory() {
        val names = "base bootloader_message cutils ext4_utils fs_mgr gsi log logwrap lp processgroup " +
            "processgroup_setup selinux unwindstack utils vendorsupport c++ c m dl z ext2_uuid crypto crypto_utils sparse jsoncpp lzma"
        val deps = names.split(' ').map {
            val path = if (it in listOf("c", "m", "dl")) "bootstrap/" else ""
            "lib$it.so => /system/lib64/${path}lib$it.so (0x10)"
        }
        val listing = "linux-vdso.so.1 => [vdso] (0x1)\n" + deps.joinToString("\n")
        assertTrue(AppOsRuntime.checkedInitLibraries(output(listing)))
        assertFalse(AppOsRuntime.checkedInitLibraries(output(listing.replace(deps[0], deps[1]))))
        assertFalse(AppOsRuntime.checkedInitLibraries(output(listing.replace("bootstrap/", ""))))
        assertFalse(AppOsRuntime.checkedInitLibraries(output(listing).copy(timedOut = true)))
        val extra = listOf("libPlatformProperties", "lib_cust_mount_helper", "lib_opcust_mount_helper",
            "libssl", "soc_flags_lib_cc", "libfec", "libfec_rs", "libpcre2", "libpackagelistparser",
            "libvndksupport", "libaconfig_storage_read_api_cc", "libdl_android")
        val frameworkListing = listing.replace(deps[1], extra.joinToString("\n") {
            val dir = if (it == "libdl_android") "bootstrap/" else ""
            "$it.so => /system/lib64/$dir$it.so (0x10)"
        })
        val source = AppOsSource.Ota("framework", framework = true)
        assertTrue(AppOsRuntime.checkedInitLibraries(output(frameworkListing), source))
        assertFalse(AppOsRuntime.checkedInitLibraries(output(frameworkListing)))
        assertFalse(AppOsRuntime.checkedInitLibraries(output(listing), source))
        assertFalse(AppOsRuntime.checkedInitLibraries(output(frameworkListing.replace(
            "bootstrap/libdl_android", "libdl_android")), source))
    }
}
