// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.openavm.nativebridge.ImageInspectModel
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class PreparedRomTest {
    @Test(timeout = 10000) fun cancelledDecoderDoesNotReportAnIoFailure() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var failure: Exception? = null
        val worker = launch {
            try {
                runRomIo {
                    started.complete(Unit)
                    while (!Thread.currentThread().isInterrupted) {
                        java.util.concurrent.locks.LockSupport.parkNanos(1000000L)
                    }
                    checkRomCancellation()
                }
            } catch (problem: Exception) {
                failure = problem
            }
        }
        started.await()
        worker.cancelAndJoin()
        assertTrue(failure is CancellationException)
        assertThrows(java.io.InterruptedIOException::class.java) {
            runBlocking { runRomIo { throw java.io.InterruptedIOException() } }
        }
        Unit
    }

    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root.resolve("ota-images")
    private val store get() = PreparedRomStore(root) { 2L shl 30 }
    private val first = ByteArray(4096) { (it % 251).toByte() }
    private val second = ByteArray(4096) { (it / 3).toByte() }
    private val zero = ByteArray(4096)
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun proto(block: CodedOutputStream.() -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        CodedOutputStream.newInstance(out).apply(block).flush()
        return out.toByteArray()
    }

    private fun data(error: String = ""): ByteArray {
        val xz = ByteArrayOutputStream().apply {
            XZOutputStream(this, LZMA2Options(1)).use { it.write(first + second) }
        }.toByteArray()
        val bz = ByteArrayOutputStream().apply {
            BZip2CompressorOutputStream(this).use { it.write(first) }
        }.toByteArray()
        fun op(type: Int, offset: Int, data: ByteArray, vararg blocks: Int) = proto {
            writeEnum(1, type)
            writeUInt64(2, offset.toLong())
            writeUInt64(3, data.size.toLong())
            for (block in blocks) writeByteArray(6, proto {
                writeUInt64(1, block.toLong())
                writeUInt64(2, 1)
            })
            if (data.isNotEmpty()) writeByteArray(8, if (error == "operation") sha(zero) else sha(data))
        }
        fun part(id: String, image: ByteArray, vararg ops: ByteArray) = proto {
            writeString(1, id)
            writeByteArray(7, proto {
                writeUInt64(1, image.size.toLong())
                if (error != "missing") writeByteArray(2, if (error == "partition") sha(zero) else sha(image))
            })
            for (operation in ops) writeByteArray(8, operation)
        }
        val manifest = proto {
            writeByteArray(13, part("system", second + zero + first,
                op(8, bz.size + first.size, xz, 2, 0), op(6, 0, byteArrayOf(), 1)))
            writeByteArray(13, part("boot", first, op(0, bz.size, first, 0)))
            writeByteArray(13, part("product", first, op(1, 0, bz, 0)))
            if (error == "delta") writeUInt32(12, 7)
            if (error == "partial") writeBool(16, true)
        }
        val header = ByteBuffer.allocate(24)
            .putInt(0x43724155).putLong(2).putLong(manifest.size.toLong()).putInt(3).array()
        return header + manifest + byteArrayOf(2, 3, 4) + bz + first + xz + byteArrayOf(0, 5, 6)
    }

    private fun archive(bytes: ByteArray, digest: ByteArray = sha(bytes)): File = temp.newFile().apply {
        ZipOutputStream(outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("payload.bin").apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                crc = CRC32().apply { update(bytes) }.value
            })
            zip.write(bytes)
            zip.putNextEntry(ZipEntry("payload_properties.txt"))
            zip.write("FILE_HASH=${Base64.getEncoder().encodeToString(digest)}\n".toByteArray())
        }
    }

    @Test fun onlyExactSingleDp11SystemReceiptIsEligible() {
        val row = "system 2133286912 2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554"
        assertTrue(isPinnedDp11(listOf(row)))
        assertFalse(isPinnedDp11(emptyList()))
        assertFalse(isPinnedDp11(listOf(row.replace("system", "product"))))
        assertFalse(isPinnedDp11(listOf(row.replace("2133286912", "2133286911"))))
        assertFalse(isPinnedDp11(listOf(row.dropLast(1) + "0")))
        assertFalse(isPinnedDp11(listOf(row, row.replace("system", "product"))))
    }

    @Test fun unlistedFilesPreventRestoringOrRemovingTheSlot() {
        val source = archive(data())
        val saved = store.prepare(source, inspectRomPackage(source))
        val extra = root.resolve("ready/unlisted.img").apply { writeBytes(first) }
        assertThrows(IllegalArgumentException::class.java) { store.current() }
        assertThrows(IllegalArgumentException::class.java) { store.discard(saved.id) }
        assertTrue(extra.isFile)
    }

    @Test(timeout = 10000) fun auditHoldsTheSlotAcrossSuspensionAndReleasesItOnCancellation() = runBlocking {
        val source = archive(data())
        val saved = store.prepare(source, inspectRomPackage(source))
        val auditor = PreparedRomStore(root) { 4L shl 30 }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { auditor.audit("stale") { _, _ -> error("must not run") } }
        }
        val started = CompletableDeferred<Unit>()
        val worker = launch(Dispatchers.IO) {
            auditor.audit(saved.id) { checked, limit ->
                assertEquals(saved, checked)
                assertEquals(2L shl 30, limit)
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { auditor.audit(saved.id) { _, _ -> error("another audit is active") } }
        }
        val removing = CompletableDeferred<Unit>()
        val removal = async(Dispatchers.IO) {
            removing.complete(Unit)
            store.discard(saved.id)
        }
        removing.await()
        assertFalse(removal.isCompleted)
        worker.cancelAndJoin()
        removal.await()
        assertNull(store.current())
        assertTrue(source.isFile)
    }

    @Test fun inventoryDoesNotFollowLinksEvenWhenImageSizeMatches() {
        val source = archive(data())
        store.prepare(source, inspectRomPackage(source))
        val image = root.resolve("ready/system.img").toPath()
        val outside = Files.move(image, temp.root.resolve("system.img").toPath())
        try {
            Files.createSymbolicLink(image, outside)
        } catch (e: java.io.IOException) {
            assumeNoException("symlinks unavailable", e)
        }
        assertThrows(IllegalArgumentException::class.java) { store.current() }
    }

    @Test fun boundedHeaderReportsAreOnlyHintsAndOnlyReadCommittedSystemFiles() {
        val source = archive(data())
        val saved = store.prepare(source, inspectRomPackage(source) {})
        val reads = mutableListOf<String>()
        val info = requireNotNull(store.current { image ->
            assertEquals(root.resolve("ready"), image.parentFile)
            reads += image.name
            val ext = image.name == "system.img"
            Result.success(ImageInspectModel(if (ext) "ext4" else "erofs", image.length(), 4096, false, emptyList()))
        })
        assertEquals(listOf("system.img", "product.img"), reads)
        assertEquals(listOf("ext4", "EROFS · 块大小 4096 B"), info.headers.map { it.format })
        assertEquals(saved.bytes, info.headers.sumOf { it.bytes })
        assertFalse(info.pinnedDp11)
        assertTrue(requireNotNull(store.current { Result.failure(IllegalArgumentException()) })
            .headers.all { it.format == "镜像头检查失败" })
        assertTrue(requireNotNull(store.current {
            Result.success(ImageInspectModel("ext4", 12L, null, null, emptyList()))
        }).headers.all { it.format == "镜像头检查失败" })
        assertEquals(saved, store.current())
    }

    @Test fun verifiesReorderedOperationsAndExtentsAndLeavesBootUntouched() {
        for (source in listOf(archive(data()), temp.newFile().apply { writeBytes(data()) })) {
            val checked = inspectRomPackage(source) {}
            val prepared = store.prepare(source, checked)
            assertEquals(prepared, store.current())
            assertFalse(prepared.pinnedDp11)
            assertEquals(listOf("system", "product"), prepared.partitions)
            assertEquals(16384L, prepared.bytes)
            val ready = root.resolve("ready")
            assertArrayEquals(second + zero + first, ready.resolve("system.img").readBytes())
            assertArrayEquals(first, ready.resolve("product.img").readBytes())
            assertFalse(ready.resolve("boot.img").exists())
            assertThrows(IllegalArgumentException::class.java) { store.prepare(source, checked) }
            assertThrows(IllegalArgumentException::class.java) { store.discard("stale") }
            assertEquals(prepared, store.current())
            store.discard(prepared.id)
            assertNull(store.current())
            assertTrue(source.isFile)
        }
    }

    @Test fun invalidDigestAndSourceDependenciesRollBackEveryImage() {
        val files = listOf("operation", "partition", "partial", "delta", "missing").map { archive(data(it)) } +
            archive(data(), sha(first))
        for (file in files) {
            val report = inspectRomPackage(file)
            assertThrows(IllegalArgumentException::class.java) { store.prepare(file, report) }
            assertFalse(root.resolve("partial").exists())
            assertNull(store.current())
        }
    }

    @Test fun doesNotUseTheLastGiBOrEvictCaches() {
        val source = archive(data())
        val limited = PreparedRomStore(root) { (1L shl 30) + 16383L }
        assertThrows(IllegalArgumentException::class.java) {
            limited.prepare(source, inspectRomPackage(source))
        }
        assertFalse(root.resolve("partial").exists())
        assertNull(store.current())
    }

    @Test fun differentDocumentCancellationAndInterruptedPublicationCannotLeakPartialResults() {
        val original = archive(data())
        val report = inspectRomPackage(original)
        assertThrows(IllegalArgumentException::class.java) { store.prepare(archive(data("missing")), report) }
        for (stage in listOf("正在提取", "正在校验完整", "正在校验 product")) {
            assertThrows(CancellationException::class.java) {
                store.prepare(original, report) { if (it.startsWith(stage)) throw CancellationException() }
            }
            assertFalse(root.resolve("partial").exists())
            assertNull(store.current())
        }
        val partial = root.resolve("partial").apply { mkdir() }
        partial.resolve("system.img").writeBytes(first)
        assertNull(store.current())
        assertFalse(partial.exists())
        val ok = store.prepare(original, report)
        assertEquals(ok, store.current())
    }
}
