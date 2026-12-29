package org.openavm.userspace

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestSoftwareVulkanTest {
    @get:Rule val temp = TemporaryFolder()

    private val hal = "vulkan.pastel.so"
    private val original = "ro.zygote=zygote64\nro.hardware.egl=angle\n"
    private val deps = setOf("libbase.so", "libc++.so", "libcutils.so", "libhardware.so")
    private val manifest = """8d19a185aaec32ffe4f9657a08db2652e857718d3a7380a0407f213337ccef35  vulkan.pastel.so
53c64e39760533b9046a9679fc138580ce44c9c8845fc740c09fa8f76be55ced  libbase.so
c2b72fa9b5c3dd375e331439ce78276836a758a942632f27d766533365fd6f8f  libc++.so
d1237ed4e41d83b186424f4a0035723de9ecc633034f393bc62a32284cf27fd6  libcutils.so
cb0ecbe525f8383f784598474e8d69b179b68c2e7363b080ef330f1d72e4877d  libhardware.so
"""
    private val labels = mutableMapOf<String, String?>()
    private val fixture = byteArrayOf(1, 2, 3)

    private fun createRoot(): File {
        val root = temp.newFolder("openavm-b-${UUID.randomUUID()}").canonicalFile
        assertTrue(root.resolve("vendor").mkdir())
        root.resolve("vendor/build.prop").writeText(original)
        return root
    }

    private fun install(root: File) = installGuestSoftwareVulkan(root, {
        Files.write(it, fixture)
    }) { file, label -> labels[file.name] = label }

    @Test
    fun publishesOnlyTheHalAndPinnedDependenciesAndDropsThemWithTheRun() {
        val root = createRoot()
        assertTrue(install(root))
        assertArrayEquals(fixture, root.resolve("vendor/lib64/hw/$hal").readBytes())
        assertEquals(deps + "hw", root.resolve("vendor/lib64").list()?.toSet())
        assertEquals(listOf(hal), root.resolve("vendor/lib64/hw").list()?.toList())
        assertEquals("u:object_r:same_process_hal_file:s0\u0000", labels[hal])
        for (name in deps) {
            assertArrayEquals(fixture, root.resolve("vendor/lib64/$name").readBytes())
            assertEquals(labels[hal], labels[name])
        }
        assertEquals("u:object_r:vendor_hal_file:s0\u0000", labels["hw"])
        assertEquals(original + "ro.hardware.vulkan=pastel\n", root.resolve("vendor/build.prop").readText())
        assertThrows(IllegalStateException::class.java) { install(root) }
        deleteGuestRoot(temp.root, root)
        assertFalse(root.exists())
        val next = createRoot()
        assertEquals(original, next.resolve("vendor/build.prop").readText())
        assertFalse(next.resolve("vendor/lib64").exists())
    }

    @Test
    fun optionalBundleRequiresExactlyThePinnedManifest() {
        val probes = setOf(hal, "swiftshader.sha256")
        assertFalse(hasSoftwareVulkan(emptySet(), emptySet()) { error("missing bundle") })
        assertTrue(hasSoftwareVulkan(probes, deps) { manifest.byteInputStream() })
        for (bad in listOf("", manifest + manifest, manifest.dropLast(1), manifest.replace("\n", "\r\n"),
            manifest.replace("  ", " "), manifest.replace(hal, "../$hal"), manifest.replaceFirst("8", "0"),
            manifest.substringAfter('\n') + manifest.substringBefore('\n') + "\n")) {
            assertThrows(IllegalStateException::class.java) { hasSoftwareVulkan(probes, deps) { bad.byteInputStream() } }
        }
        for (bad in listOf(emptySet(), deps - "libbase.so", deps + "libextra.so", deps + hal)) {
            assertThrows(IllegalStateException::class.java) { hasSoftwareVulkan(probes, bad) { manifest.byteInputStream() } }
        }
        for (partial in probes) {
            assertThrows(IllegalStateException::class.java) { hasSoftwareVulkan(setOf(partial), deps) { manifest.byteInputStream() } }
        }
    }

    @Test
    fun refusesTruncatedDriverBeforePublishingFilesOrProperties() {
        val root = createRoot()
        assertThrows(IllegalStateException::class.java) {
            installGuestSoftwareVulkan(root, { copySoftwareVulkan(fixture.inputStream(), it) }) { _, _ -> }
        }
        assertFalse(root.resolve("vendor/lib64").exists())
        assertEquals(original, root.resolve("vendor/build.prop").readText())
    }

    @Test
    fun rejectsWrongDigestInFinalDependencyBeforePublishingAnyFile() {
        val root = createRoot()
        assertThrows(IllegalStateException::class.java) {
            installGuestSoftwareVulkan(root, { path ->
                if (path.fileName.toString() == "libhardware.so") copySoftwareVulkan(ByteArray(51_416).inputStream(), path)
                else Files.write(path, fixture)
            }) { _, _ -> }
        }
        assertFalse(root.resolve("vendor/lib64").exists())
        assertEquals(original, root.resolve("vendor/build.prop").readText())
    }

    @Test
    fun refusesContradictoryDriverSelectionAndExistingPaths() {
        val root = createRoot()
        val props = root.resolve("vendor/build.prop")
        for (bad in listOf("", original + "ro.hardware.vulkan=other\n", original + "ro.vulkan.apex=override\n")) {
            props.writeText(bad)
            assertThrows(IllegalStateException::class.java) { install(root) }
            assertEquals(bad, props.readText())
        }
        props.writeText(original)
        val collision = root.resolve("vendor/lib64")
        collision.writeText("occupied")
        assertThrows(IllegalStateException::class.java) { install(root) }
        assertEquals("occupied", collision.readText())
        assertEquals(original, props.readText())
    }
}
