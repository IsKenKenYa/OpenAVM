package org.openavm.userspace

import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestLinkerConfigTest {
    @get:Rule val folder = TemporaryFolder()
    private val task = GuestTask.LINKERCONFIG
    private val result = GuestOutput(0, "", false)
    private val sample = "dir.system = /system/bin\n[system]\nnamespace.default.search.paths = /system/lib64\n"
    private val initTrace = "OPENAVM_POLICY pid=17113 version=33 generation=1\n" +
        "OPENAVM_EXEC pid=17121 context=u:r:linkerconfig:s0 secure=1\n"
    private val session = "arm64chroot-tmpfs.10478.418677911"

    @Test
    fun onlyTargetsANewGuestDirectoryWithTheRuntimeLinker() {
        val root = folder.root
        assertEquals(
            listOf("--no-dev", "--no-proc", "--strace-full", "--fake-id=0:0", "-E",
                "LD_LIBRARY_PATH=/system/lib64", root.path, "/apex/com.android.runtime/bin/linkerconfig",
                "--target", "/openavm-ld-test"),
            guestArguments(root, task),
        )
        assertFalse(task.trace)
        assertTrue(task.ordinal > GuestTask.SERVICE_MANAGER.ordinal)
        GuestLinkerConfig.prepare(root)
        assertThrows(FileAlreadyExistsException::class.java) { GuestLinkerConfig.prepare(root) }
        assertFalse(root.resolve("linkerconfig").exists())
        assertFalse(root.resolve("apex/apex-info-list.xml").exists())
    }

    @Test
    fun baseConfigDoesNotImplyApexActivationOrOverrideProcessStatus() {
        val root = folder.root
        GuestLinkerConfig.prepare(root)
        val target = root.resolve(GuestLinkerConfig.TARGET)
        target.resolve("ld.config.txt").writeText(sample)
        target.resolve("apex.libraries.config.txt").writeText("")
        val evidence = GuestLinkerConfig.inspect(root)
        assertTrue(evidence.validBase)
        assertTrue(evidence.log.contains("apexLibrariesBytes=0 runtimeBytes=null"))
        assertNull(verifyGuestResult(task, result, "", linkerConfig = evidence))
        assertNotNull(verifyGuestResult(task, result, ""))
        assertNotNull(verifyGuestResult(task, result.copy(exitCode = 1), "", linkerConfig = evidence))
        assertNotNull(verifyGuestResult(task, result.copy(timedOut = true), "", linkerConfig = evidence))
        Files.createDirectory(target.resolve("com.android.runtime").toPath())
        target.resolve("com.android.runtime/ld.config.txt").writeText("data")
        assertTrue(GuestLinkerConfig.inspect(root).log.contains("runtimeBytes=4"))
    }

    @Test
    fun runtimeConfigRequiresCorrectMappingAndSearchPathInTheSameSection() {
        val root = folder.root
        GuestLinkerConfig.prepare(root)
        val target = root.resolve(GuestLinkerConfig.TARGET)
        target.resolve("ld.config.txt").writeText(sample)
        val module = Files.createDirectory(target.resolve("com.android.runtime").toPath())
            .resolve("ld.config.txt").toFile()
        val text = "dir.com.android.runtime = /apex/com.android.runtime/bin\n[com.android.runtime]\n" +
            "namespace.com_android_runtime.search.paths = /apex/com.android.runtime/\${LIB}\n"
        module.writeText(text)
        assertTrue(GuestLinkerConfig.inspect(root).validRuntime)
        for (bad in listOf(
            text.replace("/bin", "/lib"), text.replace("search.paths", "permitted.paths"),
            text.replace("\nnamespace", "\n[system]\nnamespace"), text + "\u0000", "",
        )) {
            module.writeText(bad)
            assertFalse(GuestLinkerConfig.inspect(root).validRuntime)
        }
    }

    @Test
    fun refusesMissingOversizedAndMalformedOutputEvenOnExitZero() {
        val root = folder.root
        GuestLinkerConfig.prepare(root)
        val output = root.resolve(GuestLinkerConfig.TARGET).resolve("ld.config.txt")
        assertFalse(GuestLinkerConfig.inspect(root).validBase)
        for (text in listOf("", "#", "# $sample", sample.replace("search.paths", "other.paths"),
            sample + "\u0000", sample + "a".repeat(1024 * 1024))) {
            output.writeText(text)
            val evidence = GuestLinkerConfig.inspect(root)
            assertFalse(evidence.validBase)
            assertNotNull(verifyGuestResult(task, result, "", linkerConfig = evidence))
        }
        Files.delete(output.toPath())
        Files.createDirectory(output.toPath())
        assertFalse(GuestLinkerConfig.inspect(root).validBase)
    }

    @Test
    fun selectsOnlyOneBootstrapConfigForTheObservedInit() {
        val root = folder.root
        val target = folder.newFolder(session, "17113.2", "bootstrap")
        target.resolve("ld.config.txt").writeText(sample)
        val selected = GuestLinkerConfig.inspectInit(root, initTrace, 10478)
        assertTrue(selected.validBase)
        assertTrue(selected.log.contains("initPid=17113 mount="))
        assertFalse(GuestLinkerConfig.inspect(root).validBase)
        assertFalse(GuestLinkerConfig.inspectInit(root, initTrace, 10479).validBase)
        for (trace in listOf("", initTrace.repeat(2), initTrace.replace("17113", "1711"),
            initTrace.replace("17121", "17113"), initTrace.replace("secure=1", "secure=0"),
            initTrace.replace("version=33", "version=30"), "stderr: $initTrace")) {
            assertFalse(GuestLinkerConfig.inspectInit(root, trace, 10478).validBase)
        }
        val second = folder.newFolder(session, "17113.3", "bootstrap")
        second.resolve("ld.config.txt").writeText(sample)
        assertFalse(GuestLinkerConfig.inspectInit(root, initTrace, 10478).validBase)
    }

    @Test
    fun rejectsFallbackAndMismatchedOrMalformedMounts() {
        val root = folder.root
        for (path in listOf("linkerconfig", GuestLinkerConfig.TARGET, "$session/17113.2/default",
            "$session/17113.2/nested/bootstrap", "$session/171132.2/bootstrap",
            "$session/17113.test/bootstrap", "$session/17113.02/bootstrap",
            "${session}x/17113.2/bootstrap", "arm64chroot-tmpfs.10478.4294967296/17113.2/bootstrap")) {
            val target = Files.createDirectories(root.toPath().resolve(path))
            Files.write(target.resolve("ld.config.txt"), sample.toByteArray())
        }
        assertTrue(GuestLinkerConfig.inspect(root).validBase)
        assertFalse(GuestLinkerConfig.inspectInit(root, initTrace, 10478).validBase)
    }

    @Test
    fun rejectsSymlinksInTheOutputDirectoryAndAtItsRoot() {
        val root = folder.root
        val other = folder.newFolder("other").toPath()
        val file = Files.write(other.resolve("ld.config.txt"), sample.toByteArray())
        val target = root.toPath().resolve(GuestLinkerConfig.TARGET)
        try {
            Files.createSymbolicLink(target, other)
        } catch (error: FileSystemException) {
            assumeTrue("Windows 当前用户不能创建符号链接，${error.reason}", java.io.File.separatorChar == '/')
            throw error
        }
        assertFalse(GuestLinkerConfig.inspect(root).validBase)
        Files.delete(target)
        GuestLinkerConfig.prepare(root)
        val base = Files.createSymbolicLink(target.resolve("ld.config.txt"), file)
        assertFalse(GuestLinkerConfig.inspect(root).validBase)
        Files.delete(base)
        Files.write(base, sample.toByteArray())
        Files.createSymbolicLink(target.resolve("com.android.runtime"), other)
        assertFalse(GuestLinkerConfig.inspect(root).validBase)
        Files.delete(target.resolve("com.android.runtime"))
        val mount = folder.newFolder(session, "17113.2").toPath()
        val bootstrap = Files.createSymbolicLink(mount.resolve("bootstrap"), other)
        assertFalse(GuestLinkerConfig.inspectInit(root, initTrace, 10478).validBase)
        Files.delete(bootstrap)
        Files.createDirectory(bootstrap)
        Files.createSymbolicLink(bootstrap.resolve("ld.config.txt"), file)
        assertFalse(GuestLinkerConfig.inspectInit(root, initTrace, 10478).validBase)
    }
}
