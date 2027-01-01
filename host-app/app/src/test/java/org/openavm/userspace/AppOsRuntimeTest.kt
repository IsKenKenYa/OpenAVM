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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppOsRuntimeTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cancelledInitRetainsOnlyTheFinalRendererCounters() = runBlocking {
        val log = folder.newFile()
        val prior = "run=a build=test slot=gsi\nrun=a stage=boot-link valid=true\n"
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
        assertEquals(prior + "run=a stage=init valid=false reason=CANCELLED\n" +
            "run=a gpu hz=144 posted=true native_swaps=203 stop=CANCELLED\n", log.readText())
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
        assertEquals(prior + "run=a stage=init valid=false reason=CANCELLED stop=CANCELLED\n", log.readText())
        for (existing in listOf(prior + "run=a stage=init exit=0 valid=true\n", "run=ab build=test slot=ota\n")) {
            log.writeText(existing)
            cancelInit()
            assertEquals(existing, log.readText())
        }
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
