package org.openavm.userspace

import java.io.File
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestAllocatorTest {
    @get:Rule val temp = TemporaryFolder()

    private val service = "vendor/bin/hw/$ALLOCATOR_SERVICE"
    private val rc = "system/etc/init/openavm-allocator.rc"
    private val libraries = setOf(
        "libminigbm_gralloc.so", "libdrm.so", "libminigbm_gralloc4_utils.so",
        "android.hardware.graphics.allocator-V3-ndk.so",
        "android.hardware.common-V2-ndk.so",
        "android.hardware.graphics.common-V7-ndk.so",
        "android.hardware.graphics.common@1.0.so",
        "android.hardware.graphics.common@1.1.so",
        "android.hardware.graphics.common@1.2.so",
        "android.hardware.graphics.mapper@4.0.so",
        "libdmabufheap.so",
        "libgralloctypes.so",
        "libhidlbase.so",
        "libutils.so",
    )
    private val bundle = (libraries + ALLOCATOR_SERVICE).associateWith { it.toByteArray() }
    private val mapper = "mapper.minigbm.so"
    private val mapperXml = "mapper.minigbm.xml"
    private val v2 = "android.hardware.graphics.allocator-V2-ndk.so"
    private val mapped = bundle + setOf(mapper, mapperXml, v2).associateWith { it.toByteArray() }

    private fun createRoot(): File {
        val root = temp.newFolder("openavm-b-${UUID.randomUUID()}").canonicalFile
        for (dir in listOf("vendor/lib64", "vendor/etc/vintf", "vendor/etc/selinux", "system/etc/init", "dev")) {
            assertTrue(root.resolve(dir).mkdirs())
        }
        root.resolve("vendor/lib64/libbase.so").writeText("SwiftShader")
        return root
    }

    @Test
    fun stagesTheLabeledServiceAndItsDependenciesBeforeDeclaringItToInit() {
        val root = createRoot()
        val labels = mutableMapOf<String, String?>()
        installGuestAllocator(root, bundle) { file, label ->
            labels[file.relativeTo(root).invariantSeparatorsPath] = label
        }
        assertEquals(libraries + "libbase.so", root.resolve("vendor/lib64").list()?.toSet())
        assertEquals("SwiftShader", root.resolve("vendor/lib64/libbase.so").readText())
        for (name in libraries) {
            assertArrayEquals(bundle.getValue(name), root.resolve("vendor/lib64/$name").readBytes())
            assertEquals("u:object_r:same_process_hal_file:s0\u0000", labels["vendor/lib64/$name"])
        }
        assertArrayEquals(bundle.getValue(ALLOCATOR_SERVICE), root.resolve(service).readBytes())
        assertEquals("u:object_r:hal_graphics_allocator_default_exec:s0\u0000", labels[service])
        assertEquals(listOf("card0"), root.resolve("dev/dri").list()?.toList())
        assertTrue(root.resolve("dev/dri/card0").isFile)
        assertEquals(0L, root.resolve("dev/dri/card0").length())
        for (path in listOf("dev/dri", "dev/dri/card0")) {
            assertEquals("u:object_r:gpu_device:s0\u0000", labels[path])
        }
        assertEquals(
            "service vendor.graphics.allocator /$service\n" +
                "    class core animation\n    user system\n    group graphics drmrpc\n" +
                "    capabilities SYS_NICE\n    onrestart restart surfaceflinger\n" +
                "    task_profiles ServiceCapacityLow\n",
            root.resolve(rc).readText(),
        )
        assertFalse(root.resolve("openavm-minigbm").exists())
        assertFalse(root.resolve(ALLOCATOR_DIR).exists())
        val fragment = root.resolve("vendor/etc/vintf/manifest/allocator.minigbm.xml")
        assertTrue("<name>android.hardware.graphics.allocator</name>" in fragment.readText())
        assertTrue("<fqname>IAllocator/default</fqname>" in fragment.readText())
        assertTrue("<version>3</version>" in fragment.readText())
        assertFalse("mapper" in fragment.readText())
        assertFalse(root.resolve("vendor/etc/vintf/manifest/$mapperXml").exists())
        assertFalse(root.resolve("vendor/etc/selinux/vendor_service_contexts").exists())
        assertFalse(root.resolve("vendor/lib64/$v2").exists())
    }

    @Test fun optionalMapperPublishesBothHalAndGsiDependencyBeforeItsFragment() {
        val root = createRoot()
        val hw = root.resolve("vendor/lib64/hw").also { assertTrue(it.mkdir()) }
        val driver = hw.resolve("vulkan.pastel.so").also { it.writeText("SwiftShader") }
        val labels = mutableMapOf<String, String?>()
        installGuestAllocator(root, mapped) { file, label ->
            if (file.name == mapperXml) {
                assertEquals("u:object_r:vendor_service_contexts_file:s0\u0000", labels["vendor_service_contexts"])
                assertEquals("mapper/minigbm u:object_r:hal_graphics_mapper_service:s0\n",
                    root.resolve("vendor/etc/selinux/vendor_service_contexts").readText())
                assertEquals("u:object_r:same_process_hal_file:s0\u0000", labels[mapper])
                assertEquals("u:object_r:same_process_hal_file:s0\u0000", labels[v2])
                assertFalse(root.resolve(rc).exists())
                assertTrue(label == null)
            }
            labels[file.name] = label
        }
        assertArrayEquals(mapped.getValue(mapper), hw.resolve(mapper).readBytes())
        assertArrayEquals(mapped.getValue(v2), root.resolve("vendor/lib64/$v2").readBytes())
        val manifest = root.resolve("vendor/etc/vintf/manifest")
        assertEquals(setOf(mapperXml, "allocator.minigbm.xml"), manifest.list()?.toSet())
        assertArrayEquals(mapped.getValue(mapperXml), manifest.resolve(mapperXml).readBytes())
        assertEquals("SwiftShader", driver.readText())
    }

    @Test fun optionalMapperRequiresExactAssetsAndThePinnedGsiLibrary() {
        val root = createRoot()
        assertTrue(guestMapperBytes(root, emptySet()) { throw AssertionError(it) }.isEmpty())
        for (bad in listOf(setOf(mapper), setOf(mapperXml), setOf(mapper, mapperXml, v2))) {
            assertThrows(IllegalStateException::class.java) {
                guestMapperBytes(root, bad) { throw AssertionError(it) }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            guestMapperBytes(root, setOf(mapper, mapperXml)) { ByteArray(170_344).inputStream() }
        }
        val lib = root.resolve("system/lib64").also { assertTrue(it.mkdir()) }.resolve(v2)
        assertThrows(IllegalStateException::class.java) { guestMapperV2(root) }
        lib.writeBytes(ByteArray(69_152))
        assertThrows(IllegalStateException::class.java) { guestMapperV2(root) }
    }

    @Test fun optionalMapperRejectsPartialInputsAndConflictsBeforeWritingAnything() {
        val root = createRoot()
        val hw = root.resolve("vendor/lib64/hw")
        assertThrows(IllegalStateException::class.java) { installGuestAllocator(root, mapped) { _, _ -> } }
        assertTrue(hw.mkdir())
        for (missing in listOf(mapper, mapperXml, v2)) {
            assertThrows(IllegalStateException::class.java) {
                installGuestAllocator(root, mapped - missing) { _, _ -> throw AssertionError("unexpected write") }
            }
        }
        hw.resolve(mapper).writeText("occupied")
        assertThrows(IllegalStateException::class.java) { installGuestAllocator(root, mapped) { _, _ -> } }
        assertFalse(root.resolve(service).exists())
        assertEquals("occupied", hw.resolve(mapper).readText())
    }

    @Test fun neverMergesOrReplacesAnExistingVendorServiceMap() {
        val root = createRoot()
        assertTrue(root.resolve("vendor/lib64/hw").mkdir())
        val contexts = root.resolve("vendor/etc/selinux/vendor_service_contexts")
        contexts.writeText("existing")
        assertThrows(IllegalStateException::class.java) {
            installGuestAllocator(root, mapped) { _, _ -> throw AssertionError("unexpected write") }
        }
        assertEquals("existing", contexts.readText())
        assertFalse(root.resolve(rc).exists())
    }

    @Test fun neverOverwritesAnExistingDeviceManifestDirectory() {
        val root = createRoot()
        val directory = root.resolve("vendor/etc/vintf/manifest")
        assertTrue(directory.mkdir())
        assertThrows(IllegalStateException::class.java) { installGuestAllocator(root, bundle) { _, _ -> } }
        assertFalse(root.resolve(service).exists())
        assertFalse(root.resolve(rc).exists())
        assertTrue(directory.list()!!.isEmpty())
    }

    @Test
    fun rejectsIncompleteOrUnexpectedBundlesBeforeWritingAnyEntry() {
        for (bad in listOf(bundle - ALLOCATOR_SERVICE, bundle - "libdrm.so", bundle - "libhidlbase.so",
            bundle + ("../extra.so" to byteArrayOf(1)))) {
            val root = createRoot()
            assertThrows(IllegalStateException::class.java) {
                installGuestAllocator(root, bad) { _, _ -> throw AssertionError("unexpected write") }
            }
            assertFalse(root.resolve(rc).exists())
            assertFalse(root.resolve(service).exists())
            assertFalse(root.resolve("dev/dri").exists())
            assertEquals(listOf("libbase.so"), root.resolve("vendor/lib64").list()?.toList())
        }
    }

    @Test
    fun refusesVendorLibrariesWithValidLengthButUntrustedBytes() {
        assertEquals(10, allocatorVendorLibraries.size)
        assertEquals(libraries - grallocLibraries.keys - allocatorFiles.keys, allocatorVendorLibraries.keys)
        assertThrows(IllegalStateException::class.java) {
            grallocBundleBytes("probes/allocator-vendor", allocatorVendorLibraries, allocatorVendorLibraries.keys) {
                ByteArray(allocatorVendorLibraries.getValue(it.substringAfterLast('/')).first).inputStream()
            }
        }
    }

    @Test
    fun refusesToReplaceExistingFilesOrReuseADeviceDirectory() {
        for (path in listOf(rc, service, "vendor/lib64/libdrm.so", "dev/dri/card0")) {
            val root = createRoot()
            val occupied = root.resolve(path)
            val parent = requireNotNull(occupied.parentFile)
            assertTrue(parent.isDirectory || parent.mkdirs())
            occupied.writeText("existing")
            assertThrows(IllegalStateException::class.java) {
                installGuestAllocator(root, bundle) { _, _ -> }
            }
            assertEquals("existing", occupied.readText())
            if (path != rc) assertFalse(root.resolve(rc).exists())
        }
        val root = createRoot()
        val dri = root.resolve("dev/dri")
        assertTrue(dri.mkdir())
        assertThrows(IllegalStateException::class.java) {
            installGuestAllocator(root, bundle) { _, _ -> }
        }
        assertTrue(dri.list()!!.isEmpty())
        assertFalse(root.resolve(rc).exists())
    }

    @Test
    fun doesNotPublishTheServiceIfTheDeviceLabelCannotBeWritten() {
        val root = createRoot()
        assertThrows(IllegalArgumentException::class.java) {
            installGuestAllocator(root, bundle) { file, _ ->
                if (file.name == "card0") throw IllegalArgumentException("card label")
            }
        }
        assertFalse(root.resolve(rc).exists())
        assertEquals("SwiftShader", root.resolve("vendor/lib64/libbase.so").readText())
    }

    @Test
    fun deviceLeaseChecksBothObjectAndLabelIdentitiesAndExactContents() {
        val root = createRoot()
        installGuestAllocator(root, bundle) { _, _ -> }
        val dri = guestLabelName(42, 101)
        val card = guestLabelName(42, 102)
        val keys = mutableMapOf("dri" to dri, "card0" to card, dri to "dri-meta", card to "card-meta")
        fun snapshot() = allocatorLease(root) { keys.getValue(it.name) }
        assertEquals(".label-2a-65", dri)
        val valid = "u:object_r:gpu_device:s0\u0000"
        root.resolve(dri).writeText(valid)
        root.resolve(card).writeText(valid)
        val lease = snapshot()
        assertEquals(lease, snapshot())
        keys[card] = "new-meta"
        assertFalse(lease == snapshot())
        keys[card] = "card-meta"
        val replacement = guestLabelName(42, 103)
        keys["card0"] = replacement
        keys[replacement] = "replacement-meta"
        root.resolve(replacement).writeText(valid)
        assertFalse(lease == snapshot())
        keys["card0"] = card
        for (changed in listOf(valid.dropLast(1), valid + "extra", "u:object_r:system_file:s0\u0000")) {
            root.resolve(card).writeText(changed)
            assertThrows(IllegalStateException::class.java) { snapshot() }
        }
        root.resolve(card).writeText(valid)
        root.resolve("dev/dri/card0").writeText("not empty")
        assertThrows(IllegalStateException::class.java) { snapshot() }
    }

    @Test
    fun refusesToCleanAnUnexpectedDeviceTree() {
        val root = createRoot()
        installGuestAllocator(root, bundle) { _, _ -> }
        val foreign = root.resolve("dev/dri/card1")
        foreign.writeText("occupied")
        assertThrows(IllegalStateException::class.java) {
            allocatorLease(root) { throw AssertionError("unexpected metadata access") }
        }
        assertEquals("occupied", foreign.readText())
    }
}
