package org.openavm.userspace

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestProbeTest {
    @get:Rule val folder = TemporaryFolder()

    private fun policyHeader(): ByteArray = ByteBuffer.allocate(1024)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0xf97cff8c.toInt())
        .putInt(8)
        .put("SE Linux".toByteArray())
        .putInt(GuestPolicy.VERSION)
        .array()

    @Test
    fun policyHeaderRequiresMagicNameLengthNameAndVersion() {
        val policy = folder.newFile(GuestPolicy.FILE)
        val bytes = policyHeader()
        policy.writeBytes(bytes)
        assertEquals(bytes.size.toLong(), GuestPolicy.readSize(folder.root))
        for (offset in listOf(0, 4, 8, 16)) {
            val invalid = bytes.copyOf()
            invalid[offset] = (invalid[offset].toInt() xor 1).toByte()
            policy.writeBytes(invalid)
            assertNull("header offset $offset", GuestPolicy.readSize(folder.root))
        }
    }

    @Test
    fun policyMustBePresentAndWithinSizeLimits() {
        assertNull(GuestPolicy.readSize(folder.root))
        val policy = folder.newFile(GuestPolicy.FILE)
        assertNull(GuestPolicy.readSize(folder.root))
        policy.writeBytes(policyHeader().copyOf(1023))
        assertNull(GuestPolicy.readSize(folder.root))
        RandomAccessFile(policy, "rw").use { it.setLength(32L * 1024 * 1024 + 1) }
        assertNull(GuestPolicy.readSize(folder.root))
    }

    @Test
    fun missingOrWrongLengthPlatformCacheNeverCreatesGuestFiles() {
        val cache = folder.newFolder("cache")
        val root = folder.newFolder("guest")
        assertFalse(GuestPolicy.restoreVerified(cache, root))
        for (size in listOf(0, 1024, 721_078, 721_080)) {
            cache.resolve(GuestPolicy.FILE).writeBytes(policyHeader().copyOf(size))
            assertFalse("length=$size", GuestPolicy.restoreVerified(cache, root))
            assertEquals(emptyList<String>(), root.list()?.toList())
        }
    }

    @Test
    fun plausiblePlatformHeaderAndLengthCannotAuthorizeAnotherPolicy() {
        val cache = folder.newFolder("cache")
        val root = folder.newFolder("guest")
        val bytes = policyHeader().copyOf(721_079)
        bytes[bytes.lastIndex] = 1
        cache.resolve(GuestPolicy.FILE).writeBytes(bytes)
        assertEquals(721_079L, GuestPolicy.readSize(cache))
        assertFalse(GuestPolicy.restoreVerified(cache, root))
        assertFalse(root.resolve(GuestPolicy.FILE).exists())

        root.resolve(GuestPolicy.FILE).writeText("existing")
        bytes[0] = 0
        cache.resolve(GuestPolicy.FILE).writeBytes(bytes)
        assertFalse(GuestPolicy.restoreVerified(cache, root))
        assertEquals("existing", root.resolve(GuestPolicy.FILE).readText())
    }

    @Test
    fun unverifiedCompileDoesNotReplacePreviousCache() {
        val cache = folder.newFolder("cache")
        val root = folder.newFolder("guest")
        val previous = cache.resolve(GuestPolicy.FILE)
        previous.writeText("previous")
        root.resolve(GuestPolicy.FILE).writeBytes(policyHeader().copyOf(721_079))
        assertFalse(GuestPolicy.saveVerified(root, cache))
        assertEquals("previous", previous.readText())
        assertEquals(listOf(GuestPolicy.FILE), cache.list()?.toList())
    }

    @Test
    fun compilerNeedsBothNormalExitAndValidatedOutput() {
        val task = GuestTask.COMPILE_POLICY
        val ok = GuestOutput(0, "", false)
        assertNull(verifyGuestResult(task, ok, "", policySize = 1024L))
        assertNotNull(verifyGuestResult(task, ok, ""))
        assertNotNull(verifyGuestResult(task, ok, "", policySize = 1023L))
        for (bad in listOf(ok.copy(exitCode = 254), ok.copy(timedOut = true))) {
            assertNotNull(verifyGuestResult(task, bad, "", policySize = 1024L))
        }
    }

    @Test
    fun onlyTheFixedCompilerUsesJitAndItHasNoHostBindings() {
        val root = folder.root
        val commands = GuestTask.entries.associateWith { guestArguments(root, it) }
        assertEquals(
            setOf(GuestTask.COMPILE_POLICY, GuestTask.POLICY_SAMPLE, GuestTask.POLICY_CONFLICT),
            commands.filterValues { "--jit" in it }.keys,
        )
        for ((_, cmd) in commands.filterValues { "--jit" in it }) {
            assertEquals("/system/bin/secilc", cmd[cmd.indexOf(root.path) + 1])
            assertEquals(emptyList<String>(), cmd.filter { it in setOf("--bind", "-N", "--disable-neverallow") })
        }
        val args = commands.getValue(GuestTask.COMPILE_POLICY)
        assertEquals(listOf("--no-dev", "--no-proc"), args.take(2))
        assertEquals("/${GuestPolicy.FILE}", args[args.indexOf("-o") + 1])
    }

    @Test
    fun samplePolicyCannotSubstituteForPlatformOutput() {
        val task = GuestTask.POLICY_SAMPLE
        val bytes = policyHeader().copyOf(635)
        folder.newFile("${task.name}.policy").writeBytes(bytes)
        val size = GuestPolicy.readSize(folder.root, sample = true)
        assertEquals(635L, size)
        assertNull(GuestPolicy.readSize(folder.root))
        val ok = GuestOutput(0, "", false)
        assertNull(verifyGuestResult(task, ok, "", policySize = size))
        assertNotNull(verifyGuestResult(GuestTask.COMPILE_POLICY, ok, "", policySize = size))
        assertNotNull(verifyGuestResult(task, ok.copy(exitCode = 1), "", policySize = size))
    }

    @Test
    fun conflictRequiresSpecificCompilerEvidenceFromBothInputs() {
        val conflict = GuestTask.POLICY_CONFLICT
        val failure = GuestOutput(255, "", false, "neverallow check failed at /lookup.cil:22\n  allow at /conflict.cil:2")
        assertNull(verifyGuestResult(conflict, failure, ""))
        for (other in listOf(
            failure.copy(timedOut = true), failure.copy(exitCode = 0), failure.copy(exitCode = 137),
            failure.copy(stderr = "failed"), failure.copy(stderr = failure.stderr.substringBefore('\n')),
        )) assertNotNull(verifyGuestResult(conflict, other, ""))
    }

    @Test
    fun decisionRequiresAnExactMatchBetweenStatusAndPayload() {
        for (expected in PolicyAnswer.entries) {
            val result = GuestOutput(expected.code, "${expected.name}\n", false)
            assertEquals(expected, policyAnswer(result))
            assertNull(policyAnswer(result.copy(timedOut = true)))
            assertNull(policyAnswer(result.copy(exitCode = (expected.code + 1) % 3)))
            assertNull(policyAnswer(result.copy(output = result.output.repeat(2))))
        }
        assertNull(policyAnswer(GuestOutput(0, "", false, "ALLOW\n")))
        assertNull(policyAnswer(GuestOutput(137, "DENY\n", false)))
    }

    @Test
    fun vendorInitFailureSurvivesTheDiagnosticLimit() {
        val error = verifyGuestResult(
            GuestTask.START_INIT, GuestOutput(125, "", false), "",
            "<2>init: Could not set execcon for 'u:r:vendor_init:s0': No such file or directory",
        )
        assertEquals(true, error?.contains("vendor_init"))
        assertEquals(true, error?.contains("诊断进程限制"))
    }

    @Test
    fun mountProbeNeedsExactStdoutAndNormalExit() {
        val task = GuestTask.MOUNT_PROBE
        val ok = GuestOutput(0, "OPENAVM_MOUNT_PROBE_OK\n", false)
        assertNull(verifyGuestResult(task, ok, ""))
        for (bad in listOf(
            ok.copy(output = "", stderr = ok.output),
            ok.copy(output = "OPENAVM_MOUNT_PROBE_"),
            ok.copy(output = ok.output + "unexpected"),
            ok.copy(exitCode = 1),
            ok.copy(timedOut = true),
        )) assertNotNull(verifyGuestResult(task, bad, ""))
    }

    @Test
    fun binderProbeRequiresThreeDistinctProcessesAndSuccessfulHandleTranslation() {
        val line = "PASS Guest AppOS Binder probe: broker=41 manager=42 client=43 " +
            "checkService(openavm.test.lookup) status=0 translated_handle=1 death=1 stale=dead\n"
        val ok = GuestOutput(0, line, false)
        assertNull(verifyBinderProbe(ok))
        for (bad in listOf(
            line.replace("PASS Guest", "PASS private"),
            line.replace("42", "41"),
            line.replace("43", "42"),
            line.replace("41", "0"),
            line.replace("43", "2147483648"),
            line.replace("openavm.test.lookup", "openavm.other"),
            line.replace("status=0", "status=1"),
            line.replace("translated_handle=1", "translated_handle=0"),
            line.replace(" death=1 stale=dead", ""),
            line.replace("death=1", "death=0"),
            line.replace("stale=dead", "stale=alive"),
            line + line,
        )) assertNotNull(bad, verifyBinderProbe(ok.copy(output = bad)))
        assertNotNull(verifyBinderProbe(ok.copy(exitCode = 1)))
        assertNotNull(verifyBinderProbe(ok.copy(timedOut = true)))
    }
}
