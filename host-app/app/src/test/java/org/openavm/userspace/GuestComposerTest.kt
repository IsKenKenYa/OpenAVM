package org.openavm.userspace

import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestComposerTest {
    @get:Rule val temp = TemporaryFolder()

    private val cache = "openavm-composer-17174557"
    private val service = "android.hardware.composer.hwc3-service.drm"
    private val executable = "vendor/bin/hw/$service"
    private val rc = "system/etc/init/openavm-composer.rc"
    private val xml = "drm_hwcomposer_hwc3_apex_vintf"
    private val manifest = "vendor/etc/vintf/manifest/composer.drm.xml"
    private val v2 = "android.hardware.graphics.allocator-V2-ndk.so"
    private val files = composerPins.keys.associateWith { it.toByteArray() }

    private fun newRoot(): File {
        val root = temp.newFolder().canonicalFile
        for (name in listOf("vendor/bin/hw", "vendor/lib64", "vendor/etc/vintf/manifest", "system/etc/init")) {
            assertTrue(root.resolve(name).mkdirs())
        }
        root.resolve("vendor/lib64/$v2").writeText("original GSI")
        root.resolve("vendor/etc/vintf/manifest/allocator.minigbm.xml").writeText("allocator")
        return root
    }

    @Test fun requiresEveryPinnedFileIncludingTheNoticeAndNoExtras() {
        val parent = temp.newFolder().canonicalFile
        assertNull(composerCacheBytes(parent) { throw AssertionError("absent") })
        val source = parent.resolve(cache).also { assertTrue(it.mkdir()) }
        val bad: () -> Unit = { composerCacheBytes(parent) { check(it == source) } }
        assertThrows(IllegalStateException::class.java) { bad() }
        for (name in files.keys - "NOTICE.html.gz") source.resolve(name).writeText(name)
        assertThrows(IllegalStateException::class.java) { bad() }
        source.resolve("NOTICE.html.gz").writeText("notice")
        source.resolve(v2).writeText("must not replace GSI")
        assertThrows(IllegalStateException::class.java) { bad() }
        assertEquals(15, files.size)
        assertEquals(12, files.keys.count { it.endsWith(".so") })
        assertEquals(15, composerSharedPins.size)
        assertEquals(69_152, composerSharedPins.getValue(v2).first)
        assertTrue(files.keys.intersect(composerSharedPins.keys).isEmpty())
    }

    @Test fun sameLengthCacheAndSharedLibraryForgeriesAreRejected() {
        val parent = temp.newFolder().canonicalFile
        val cacheDir = parent.resolve(cache).also { assertTrue(it.mkdir()) }
        for ((name, pin) in composerPins) cacheDir.resolve(name).writeBytes(ByteArray(pin.first))
        val visited = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            composerCacheBytes(parent) { visited.add(it.name) }
        }
        assertEquals(listOf(cache, service), visited)
        val root = newRoot()
        for ((name, pin) in composerSharedPins) root.resolve("vendor/lib64/$name").writeBytes(ByteArray(pin.first))
        assertThrows(IllegalStateException::class.java) { verifyComposerDependencies(root) {} }
        assertFalse(root.resolve(rc).exists())
    }

    @Test fun installedRunnerAndStagedComposerMustAgreeOnEveryRcByte() {
        val runner = File("src/main/jniLibs/arm64-v8a/libopenavm_runner.so")
        assumeTrue("Build the ARM64 runner to check its exact init declaration", runner.isFile)
        val root = newRoot()
        installGuestComposer(root, files) { _, _ -> }
        // guest-exec.c compares the complete declaration including whitespace.
        // ISO-8859-1 gives a one-to-one byte view of both the ELF and RC.
        val expected = root.resolve(rc).readText(Charsets.ISO_8859_1) + '\u0000'
        assertTrue("Rebuild the runner after changing the composer RC",
            runner.readText(Charsets.ISO_8859_1).contains(expected))
    }

    @Test fun publishesOnlyAfterProtectingTheExecutableLibrariesAndManifest() {
        val root = newRoot()
        val labels = mutableMapOf<String, String?>()
        installGuestComposer(root, files) { file, label ->
            assertFalse(root.resolve(rc).exists())
            if (file.name == "composer.drm.xml") {
                assertEquals(13, labels.size)
                assertEquals("u:object_r:hal_graphics_composer_default_exec:s0\u0000", labels[service])
            }
            labels[file.name] = label
        }
        assertArrayEquals(files.getValue(service), root.resolve(executable).readBytes())
        assertArrayEquals(files.getValue(xml), root.resolve(manifest).readBytes())
        assertEquals("allocator", root.resolve("vendor/etc/vintf/manifest/allocator.minigbm.xml").readText())
        assertEquals("original GSI", root.resolve("vendor/lib64/$v2").readText())
        assertEquals(13, root.resolve("vendor/lib64").list()?.size)
        for (name in files.keys.filter { it.endsWith(".so") }) {
            assertEquals(HAL_FILE, labels[name])
            assertArrayEquals(files.getValue(name), root.resolve("vendor/lib64/$name").readBytes())
        }
        assertFalse("NOTICE.html.gz" in labels)
        assertFalse(root.resolve(".openavm-composer.rc").exists())
        assertEquals(
            "on early-init\n    setprop service.sf.prime_shader_cache false\n\n" +
                "service vendor.hwcomposer-3 /$executable\n" +
                "    class core animation\n" +
                "    interface aidl android.hardware.graphics.composer3.IComposer/default\n" +
                "    user system\n    group graphics drmrpc\n    capabilities SYS_NICE\n" +
                "    onrestart restart surfaceflinger\n    task_profiles ServiceCapacityLow\n",
            root.resolve(rc).readText(),
        )
    }

    @Test fun rejectsVendorConflictsAndIncompleteBundlesBeforeWriting() {
        for (name in listOf(executable, manifest, rc, ".openavm-composer.rc", "vendor/lib64/libui.so")) {
            val root = newRoot()
            root.resolve(name).writeText("existing")
            assertThrows(IllegalStateException::class.java) {
                installGuestComposer(root, files) { _, _ -> throw AssertionError("unexpected write") }
            }
            assertEquals("existing", root.resolve(name).readText())
            assertFalse(root.resolve("vendor/lib64/liblz4.so").exists())
        }
        val root = newRoot()
        for (bad in listOf(files - xml, files - service, files - "NOTICE.html.gz", files - "libui.so",
            files + (v2 to v2.toByteArray()), files + ("../other" to byteArrayOf(1)))) {
            assertThrows(IllegalStateException::class.java) {
                installGuestComposer(root, bad) { _, _ -> throw AssertionError("unexpected write") }
            }
        }
    }

    @Test fun aFailedLabelStopsPublication() {
        val root = newRoot()
        assertThrows(IllegalArgumentException::class.java) {
            installGuestComposer(root, files) { file, _ -> require(file.name != service) }
        }
        assertFalse(root.resolve(manifest).exists())
        assertFalse(root.resolve(rc).exists())
    }

    @Test fun refusesCacheAndVendorDirectorySymlinks() {
        val parent = temp.newFolder().canonicalFile
        val other = temp.newFolder().canonicalFile.toPath()
        try {
            Files.createSymbolicLink(parent.resolve(cache).toPath(), other)
        } catch (error: FileSystemException) {
            assumeTrue("Windows 无权创建符号链接，${error.reason}", File.separatorChar == '/')
            throw error
        }
        assertThrows(IllegalStateException::class.java) {
            composerCacheBytes(parent) { throw AssertionError("followed cache link") }
        }
        val root = newRoot()
        val hw = root.resolve("vendor/bin/hw").toPath()
        Files.delete(hw)
        Files.createSymbolicLink(hw, other)
        assertThrows(IllegalStateException::class.java) {
            installGuestComposer(root, files) { _, _ -> throw AssertionError("unexpected write") }
        }
        assertFalse(Files.exists(other.resolve(service)))
    }
}
