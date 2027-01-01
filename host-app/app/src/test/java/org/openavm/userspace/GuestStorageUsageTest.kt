// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestStorageUsageTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root.toPath()

    private fun file(relative: String, bytes: Int = 1): Path {
        val path = root.resolve(relative)
        Files.createDirectories(path.parent)
        return Files.write(path, ByteArray(bytes))
    }

    @Test fun accountsOnlyForTheSelectedGuestAndImage() {
        file("files/images/system-gsi.img", 8)
        file("files/images/system-gsi.img.importing")
        file("files/images/vendor-minimal.erofs")
        file("no_backup/appos-guest/store-1/blobs/ab/example", 12)
        file("no_backup/appos-guest/store.current", 2)
        file("no_backup/appos-guest/store-10/blobs/ab/example")
        file("no_backup/appos-guest/rw/data/app/example.apk", 16)
        file("no_backup/appos-guest/rw/metadata/other", 4)
        file("no_backup/appos-guest/rw/database", 3)
        file("no_backup/appos-guest/tmpfs/work", 9)
        file("cache/openavm-power-17174557/power", 7)
        file("cache/appos.log", 2)
        file("cache/other")
        file("shared_prefs/openavm.xml")
        val sizes = runBlocking { measureGuestStorage(root, size = Files::size) }
        assertEquals(
            mapOf(
                GuestArea.IMAGE to 8L,
                GuestArea.STORE to 14L,
                GuestArea.DATA to 16L,
                GuestArea.STATE to 7L,
                GuestArea.CACHE to 18L,
                GuestArea.OTA_IMAGES to 0L,
                GuestArea.OTA_INSTANCE to 0L,
            ),
            sizes,
        )
    }

    @Test fun countsPublishedPartitionsAndIndependentInstanceSeparatelyFromGsi() {
        file("files/images/system-gsi.img", 8)
        file("no_backup/appos-guest/rw/data/item", 7)
        file("no_backup/ota-images/ready/system.img", 10)
        file("no_backup/ota-images/ready/system_ext.img", 4)
        file("no_backup/ota-images/ready/verified.txt")
        file("no_backup/ota-images/ready/vendor.img.partial")
        file("no_backup/ota-images/ready/other/vendor.img")
        file("no_backup/ota-images/partial/system.img")
        file("no_backup/appos-ota/store-1/blobs/ab/example", 20)
        file("no_backup/appos-ota/store.current", 2)
        file("no_backup/appos-ota/rw/data/item", 6)
        file("no_backup/appos-ota/rw/metadata/item", 4)
        file("no_backup/appos-ota/tmpfs/work", 3)
        file("no_backup/appos-ota/store-10/blobs/ab/example")
        file("no_backup/appos-ota/store.current.tmp")
        file("no_backup/appos-ota/rw-backup/item")
        file("no_backup/appos-ota-other/rw/data/item")
        file("no_backup/ota-framework/ready/product.img", 13)
        file("no_backup/ota-framework/partial/product.img", 32)
        file("no_backup/appos-framework/store-1/index.jsonl", 9)
        file("no_backup/appos-framework/rw/data/item", 4)
        val sizes = runBlocking { measureGuestStorage(root, size = Files::size) }
        assertEquals(8L, sizes.getValue(GuestArea.IMAGE))
        assertEquals(7L, sizes.getValue(GuestArea.DATA))
        assertEquals(27L, sizes.getValue(GuestArea.OTA_IMAGES))
        assertEquals(48L, sizes.getValue(GuestArea.OTA_INSTANCE))
        assertEquals(90L, sizes.values.sum())
    }

    @Test fun countsRetainedInstanceWithoutAnyImageAndAppliesTheScanLimit() {
        file("no_backup/appos-ota/rw/data/item", 6)
        val sizes = runBlocking { measureGuestStorage(root, size = Files::size) }
        assertEquals(6L, sizes.getValue(GuestArea.OTA_INSTANCE))
        assertEquals(6L, sizes.values.sum())
        assertThrows(IOException::class.java) {
            runBlocking { measureGuestStorage(root, limit = 5, size = Files::size) }
        }
    }

    @Test fun emptyStorageIsZeroAndNoDirectoriesAreCreated() {
        val sizes = runBlocking { measureGuestStorage(root) { error("Unexpected file") } }
        assertEquals(0L, sizes.values.sum())
        assertEquals(0, temp.root.listFiles()?.size)
    }

    @Test fun failedAndBoundedScansNeverPublishPartialTotals() {
        file("cache/openavm-one")
        file("cache/openavm-two")
        assertThrows(IOException::class.java) {
            runBlocking { measureGuestStorage(root, limit = 3, size = Files::size) }
        }
        assertThrows(IOException::class.java) {
            runBlocking { measureGuestStorage(root) { throw IOException("Removed") } }
        }
        assertThrows(ArithmeticException::class.java) {
            runBlocking { measureGuestStorage(root) { Long.MAX_VALUE } }
        }
    }

    @Test fun rejectsOverflowAcrossAreasAndExcessiveDepth() {
        file("files/images/system-gsi.img")
        file("no_backup/appos-guest/rw/data/example.apk")
        assertThrows(ArithmeticException::class.java) {
            runBlocking { measureGuestStorage(root) { Long.MAX_VALUE } }
        }
        file("no_backup/appos-guest/rw/data/" + "d/".repeat(80) + "item")
        assertThrows(IOException::class.java) {
            runBlocking { measureGuestStorage(root, size = Files::size) }
        }
    }

    @Test fun cancellationStopsTheWalk() {
        file("cache/openavm-one")
        file("cache/openavm-two")
        var measured = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                measureGuestStorage(root) {
                    measured++
                    cancel()
                    1L
                }
            }
        }
        assertEquals(1, measured)
    }

    @Test fun doesNotFollowLinksAtAnyDepth() {
        val outside = file("other/appos-guest/rw/data/item")
        file("other/appos-ota/rw/data/item")
        file("other/ota-images/ready/system.img")
        Files.createDirectories(root.resolve("cache"))
        try {
            Files.createSymbolicLink(root.resolve("no_backup"), root.resolve("other"))
            Files.createSymbolicLink(root.resolve("cache/openavm-file"), outside)
            Files.createSymbolicLink(root.resolve("cache/openavm-dir"), outside.parent)
        } catch (e: IOException) {
            assumeNoException(e)
        }
        val sizes = runBlocking { measureGuestStorage(root) { error("Followed a link") } }
        assertEquals(0L, sizes.values.sum())
    }
}
