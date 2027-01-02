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

    private fun data(error: String = "", pairXz: Boolean = false): ByteArray {
        val xz = ByteArrayOutputStream().apply {
            XZOutputStream(this, LZMA2Options(1)).use { it.write(first + second) }
        }.toByteArray()
        val product = ByteArrayOutputStream().apply {
            if (pairXz) {
                val options = LZMA2Options(0)
                if (error == "large-dictionary") options.dictSize = 8 * 1024 * 1024
                XZOutputStream(this, options).use { it.write(first) }
            } else {
                BZip2CompressorOutputStream(this).use { it.write(first) }
            }
        }.toByteArray()
        if (error == "bad-first-stream") product[0] = 0
        if (error == "bad-second-stream") xz[0] = 0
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
                op(8, product.size + first.size, xz, 2, 0), op(6, 0, byteArrayOf(), 1)))
            writeByteArray(13, part("boot", first, op(0, product.size, first, 0)))
            writeByteArray(13, part("product", first, op(if (pairXz) 8 else 1, 0, product, 0)))
            if (error == "delta" || error == "self-contained") writeUInt32(12, 7)
            if (error == "partial" || error == "self-contained") writeBool(16, true)
        }
        val header = ByteBuffer.allocate(24)
            .putInt(0x43724155).putLong(2).putLong(manifest.size.toLong()).putInt(3).array()
        return header + manifest + byteArrayOf(2, 3, 4) + product + first + xz + byteArrayOf(0, 5, 6)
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

    @Test fun frameworkBootRequiresTheExactPayloadAndAllSixReceiptRows() {
        val sha = frameworkReceipt.first()
        val rows = frameworkReceipt.drop(1)
        assertEquals(systemImages, rows.map { it.substringBefore(' ') })
        assertTrue(isPinnedFramework(sha, rows))
        assertFalse(isPinnedFramework(sha.reversed(), rows))
        assertFalse(isPinnedFramework(sha, rows.dropLast(1)))
        assertFalse(isPinnedFramework(sha, rows.reversed()))
        assertFalse(isPinnedFramework(sha, rows + rows.first()))
        for (i in rows.indices) {
            val modified = rows.toMutableList()
            modified[i] = modified[i].dropLast(1) + "x"
            assertFalse(isPinnedFramework(sha, modified))
        }
    }

    @Test fun frameworkSlotRejectsUnrelatedImagesAndDoesNotModifyTheOriginal() {
        val file = archive(data())
        val checked = inspectRomPackage(file)
        val saved = store.prepare(file, checked)
        val other = temp.root.resolve("ota-framework")
        val trial = PreparedRomStore(other, framework = true) { 2L shl 30 }
        assertThrows(FrameworkMismatch::class.java) { trial.prepare(file, checked) }
        assertNull(trial.current())
        assertFalse(other.resolve("partial").exists())
        // A valid receipt copied from the ordinary slot is not a framework receipt.
        root.resolve("ready").copyRecursively(other.resolve("ready"))
        assertThrows(FrameworkMismatch::class.java) { trial.current() }
        assertThrows(FrameworkMismatch::class.java) { trial.discard(saved.id) }
        assertTrue(other.resolve("ready/system.img").isFile)
        assertEquals(saved, store.current())
        assertArrayEquals(second + zero + first, root.resolve("ready/system.img").readBytes())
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
            assertEquals(prepared, store.prepare(source, checked))
            assertThrows(IllegalArgumentException::class.java) { store.discard("stale") }
            assertEquals(prepared, store.current())
            store.discard(prepared.id)
            assertNull(store.current())
            assertTrue(source.isFile)
        }
    }

    @Test(timeout = 30000) fun pairedXzMatchesSerialAcrossSkippedDataAndLargerDictionaries() {
        for (mode in listOf("", "large-dictionary")) {
            val file = archive(data(mode, pairXz = true))
            for (parallel in listOf(false, true)) {
                val dir = temp.newFolder()
                val writer = OtaWriter(dir, {}, pairXz = parallel)
                val result = readRomPackage(file, {}) { report, body ->
                    writer.verify(writer.write(report, body, Long.MAX_VALUE))
                }
                assertTrue(result.checkedPayloadHash)
                assertArrayEquals(second + zero + first, dir.resolve("system.img").readBytes())
                assertArrayEquals(first, dir.resolve("product.img").readBytes())
                assertFalse(dir.resolve("boot.img").exists())
            }
        }
    }

    @Test(timeout = 10000) fun pairedXzRejectsMalformedStreamsInEitherPositionAndBadPackedHashes() {
        for (mode in listOf("bad-first-stream", "bad-second-stream", "operation")) {
            val file = archive(data(mode, pairXz = true))
            val writer = OtaWriter(temp.newFolder(), {}, pairXz = true)
            val reason = if (mode == "operation") IllegalArgumentException::class.java else java.io.IOException::class.java
            assertThrows(reason) {
                readRomPackage(file, {}) { report, body -> writer.write(report, body, Long.MAX_VALUE) }
            }
        }
    }

    @Test fun progressUsesWrittenBlocksThenChecksEveryByteIncludingSparseZeros() {
        val file = archive(data())
        val events = mutableListOf<OtaProgress>()
        store.prepare(file, inspectRomPackage(file)) { events.add(it) }
        assertEquals(listOf(0, 33, 100), events.filterIsInstance<OtaProgress.Writing>().map { it.percent })
        assertEquals(100, events.filterIsInstance<OtaProgress.Payload>().last().percent)
        assertEquals(
            listOf("system" to 0, "system" to 75, "product" to 75, "product" to 100),
            events.filterIsInstance<OtaProgress.Verifying>().map { it.name to it.percent },
        )
    }

    @Test fun aBadDigestNeverReportsVerificationComplete() {
        val file = archive(data("partition"))
        val events = mutableListOf<OtaProgress>()
        assertThrows(IllegalArgumentException::class.java) {
            store.prepare(file, inspectRomPackage(file)) { events.add(it) }
        }
        assertFalse(events.any { it is OtaProgress.Verifying && it.percent == 100 })
        assertNull(store.current())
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
        val checked = inspectRomPackage(source)
        val selection = checked.manifest.extraction
        val required = requireNotNull(selection.requiredBytes)
        assertEquals((1L shl 30) + 16384L, required)
        val limited = PreparedRomStore(root) { required - 1 }
        assertThrows(IllegalArgumentException::class.java) {
            limited.prepare(source, checked)
        }
        assertFalse(root.resolve("partial").exists())
        assertNull(store.current())
        val prepared = PreparedRomStore(root) { required }.prepare(source, checked)
        assertEquals(selection.partitions, prepared.partitions)
        assertEquals(selection.bytes, prepared.bytes)
    }

    @Test fun inspectingANewPackageLeavesSavedPartitionsInPlace() {
        val source = archive(data())
        val saved = store.prepare(source, inspectRomPackage(source))
        val other = archive(data() + byteArrayOf(1))
        val checked = inspectRomPackage(other) {}
        assertTrue(checked.fullSystemCandidate)
        assertThrows(IllegalArgumentException::class.java) { store.prepare(other, checked) }
        assertEquals(saved, store.current())
        assertArrayEquals(second + zero + first, root.resolve("ready/system.img").readBytes())
        assertFalse(root.resolve("partial").exists())
    }

    @Test fun temporaryAuditScansVerifiedImagesWithoutReplacingThePublishedSlot() = runBlocking {
        val original = archive(data())
        val saved = store.prepare(original, inspectRomPackage(original))
        val receipt = root.resolve("ready/verified.txt").readBytes()
        val other = archive(data() + byteArrayOf(42))
        val checked = inspectRomPackage(other) {}
        val required = requireNotNull(checked.manifest.extraction.auditRequiredBytes())
        val partial = root.resolve("partial")
        val auditor = PreparedRomStore(root) { if (it == partial) required else MIN_AUDIT_FREE_BYTES }
        val report = PartitionAudit(2, 1, 20, 3, 0, 37, true, false, 0)
        val result = auditor.auditDocument(checked, {}, { read -> runRomIo { read(other) } }) { staged, limit ->
            assertTrue(saved.id != staged.id)
            assertEquals(staged.id, partial.resolve("verified.txt").readLines().first())
            assertEquals(checked.manifest.extraction.partitions, staged.partitions)
            assertArrayEquals(second + zero + first, partial.resolve("system.img").readBytes())
            assertArrayEquals(first, partial.resolve("product.img").readBytes())
            assertFalse(partial.resolve("boot.img").exists())
            assertEquals(512L shl 20, limit)
            assertArrayEquals(receipt, root.resolve("ready/verified.txt").readBytes())
            report
        }
        assertEquals(report, result)
        assertFalse(partial.exists())
        assertArrayEquals(receipt, root.resolve("ready/verified.txt").readBytes())
        assertEquals(saved, store.current())
        assertTrue(other.isFile)
    }

    @Test fun temporaryAuditRejectsChangedDocumentsAndSpaceLossBeforeCallingTheScanner() {
        val source = archive(data())
        val checked = inspectRomPackage(source)
        val required = requireNotNull(checked.manifest.extraction.auditRequiredBytes())
        val partial = root.resolve("partial")
        fun reject(file: File, before: Long = required, after: Long = MIN_AUDIT_FREE_BYTES) {
            val auditor = PreparedRomStore(root) { if (it == partial) before else after }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    auditor.auditDocument(checked, {}, { it(file) }) { _, _ -> error("must not scan") }
                }
            }
            assertFalse(partial.exists())
            assertFalse(root.resolve("ready").exists())
        }
        reject(archive(data("missing")))
        reject(source, before = required - 1)
        reject(source, after = MIN_AUDIT_FREE_BYTES - 1)
    }

    @Test(timeout = 10000) fun temporaryAuditReleasesTheLockAndDeletesOnlyPartialOnFailureOrCancel() = runBlocking {
        val source = archive(data())
        val checked = inspectRomPackage(source)
        val saved = store.prepare(source, checked)
        val auditor = PreparedRomStore(root) { 4L shl 30 }
        val started = CompletableDeferred<Unit>()
        val worker = launch(Dispatchers.IO) {
            auditor.auditDocument(checked, {}, { it(source) }) { _, _ ->
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { auditor.audit(saved.id) { _, _ -> error("audit holds the slot") } }
        }
        worker.cancelAndJoin()
        assertFalse(root.resolve("partial").exists())
        assertThrows(java.io.IOException::class.java) {
            runBlocking {
                auditor.auditDocument(checked, {}, { it(source) }) { _, _ -> throw java.io.IOException() }
            }
        }
        assertFalse(root.resolve("partial").exists())
        assertEquals(saved, store.current())
        assertTrue(source.isFile)
    }

    @Test fun selfContainedPartialTargetsCanBeScannedButNeverPublished() = runBlocking {
        val file = archive(data("self-contained"))
        val checked = inspectRomPackage(file)
        assertFalse(checked.fullSystemCandidate)
        assertTrue(checked.canAuditIndependently)
        val issues = preflightRom(checked).issues
        assertTrue(RomIssue.PARTIAL_UPDATE in issues)
        assertFalse(RomIssue.INCREMENTAL_NEEDS_BASE in issues)
        val auditor = PreparedRomStore(root) { 4L shl 30 }
        assertThrows(IllegalArgumentException::class.java) { auditor.prepare(file, checked) }
        val digest = auditor.auditDocument(checked, {}, { it(file) }) { staged, _ ->
            assertEquals(listOf("system", "product"), staged.partitions)
            assertArrayEquals(second + zero + first, root.resolve("partial/system.img").readBytes())
            assertFalse(root.resolve("partial/boot.img").exists())
            staged.payloadSha256
        }
        assertEquals(inspectRomPackage(file) {}.payloadSha256, digest)
        assertFalse(root.resolve("partial").exists())
        assertNull(auditor.current())
    }

    @Test fun differentDocumentCancellationAndInterruptedPublicationCannotLeakPartialResults() {
        val original = archive(data())
        val report = inspectRomPackage(original)
        assertThrows(IllegalArgumentException::class.java) { store.prepare(archive(data("missing")), report) }
        for (stage in listOf(OtaProgress.Writing::class, OtaProgress.Payload::class, OtaProgress.Verifying::class)) {
            assertThrows(CancellationException::class.java) {
                store.prepare(original, report) { if (it::class == stage) throw CancellationException() }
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

    @Test fun retryReusesVerifiedPreparedSlotAndKeepsOtherSlotsIsolated() {
        val source = archive(data())
        val saved = store.prepare(source, inspectRomPackage(source))
        val receipt = root.resolve("ready/verified.txt").readBytes()
        val image = root.resolve("ready/system.img").readBytes()
        val events = mutableListOf<OtaProgress>()
        // Quick-checked and fully checked retries both reuse the published slot.
        assertEquals(saved, store.prepare(source, inspectRomPackage(source)) { events += it })
        assertEquals(saved, store.prepare(source, inspectRomPackage(source) {}) { events += it })
        assertTrue(events.isEmpty())
        assertArrayEquals(receipt, root.resolve("ready/verified.txt").readBytes())
        assertArrayEquals(image, root.resolve("ready/system.img").readBytes())
        // A stale partial directory is cleaned without touching the ready slot.
        val partial = root.resolve("partial").apply { mkdir() }
        partial.resolve("system.img").writeBytes(first)
        assertEquals(saved, store.prepare(source, inspectRomPackage(source)))
        assertFalse(partial.exists())
        // A different payload with identical partition rows is still refused.
        val other = archive(data() + byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) {
            store.prepare(other, inspectRomPackage(other))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.prepare(other, inspectRomPackage(other) {})
        }
        assertArrayEquals(receipt, root.resolve("ready/verified.txt").readBytes())
        assertArrayEquals(image, root.resolve("ready/system.img").readBytes())
        // The framework slot stays independent and never accepts this package.
        val frameworkRoot = temp.root.resolve("ota-framework")
        val framework = PreparedRomStore(frameworkRoot, framework = true) { 2L shl 30 }
        assertNull(framework.current())
        assertThrows(FrameworkMismatch::class.java) { framework.prepare(source, inspectRomPackage(source)) }
        assertFalse(frameworkRoot.resolve("ready").exists())
        assertEquals(saved, store.current())
    }

    @Test fun matchingSavedImagesDoesNotVerifyThePickedDocumentOrRequireAnotherExtraction() {
        val source = archive(data())
        val preview = inspectRomPackage(source)
        val saved = store.prepare(source, preview)
        val restored = requireNotNull(store.current())
        assertTrue(restored.matchesReceipt(preview))
        val reuse = preflightRom(preview, availableBytes = 0, saved = restored)
        assertEquals(0L, reuse.requiredBytes)
        assertFalse(RomIssue.INSUFFICIENT_SPACE in reuse.blockers)
        assertEquals(RomDigest.UNCHECKED, reuse.trust.payloadDigest)
        assertFalse(reuse.preparationPassed)
        val explicitScan = preflightRom(preview, availableBytes = 0, temporary = true, saved = restored)
        assertEquals(preview.manifest.extraction.auditRequiredBytes(), explicitScan.requiredBytes)
        assertTrue(RomIssue.INSUFFICIENT_SPACE in explicitScan.blockers)

        val verified = inspectRomPackage(source) {}
        assertTrue(restored.matchesReceipt(verified))
        assertEquals(RomDigest.MATCHED, preflightRom(verified, saved = restored).trust.payloadDigest)
        assertFalse(restored.matchesReceipt(verified.copy(payloadSha256 = "0".repeat(64))))
        assertFalse(restored.matchesReceipt(verified.copy(declaredPayloadHash = "wrong")))
        assertFalse(restored.matchesReceipt(verified.copy(incremental = true)))
        val changed = verified.manifest.extraction.copy(targetRows = verified.manifest.extraction.targetRows.reversed())
        assertFalse(restored.matchesReceipt(verified.copy(manifest = verified.manifest.copy(extraction = changed))))
        assertEquals(saved, store.current())
    }

    @Test fun retryWithoutPayloadIdentityCannotReuseThePreparedSlot() {
        val raw = temp.newFile().apply { writeBytes(data()) }
        val quick = inspectRomPackage(raw)
        assertNull(quick.declaredPayloadHash)
        assertNull(quick.payloadSha256)
        val saved = store.prepare(raw, quick)
        assertFalse(saved.matchesReceipt(quick))
        val retry = preflightRom(quick, availableBytes = 0, temporary = true, saved = saved)
        assertTrue(RomIssue.NEEDS_PAYLOAD_CHECK in retry.blockers)
        assertFalse(RomIssue.INSUFFICIENT_SPACE in retry.blockers)
        assertNull(retry.requiredBytes)
        // A quick retry has neither a declared nor a computed payload digest;
        // matching target rows alone must not claim the cached slot.
        assertThrows(IllegalArgumentException::class.java) {
            store.prepare(raw, inspectRomPackage(raw))
        }
        assertEquals(saved, store.current())
        // A full check supplies the computed payload digest and may reuse it.
        val checked = inspectRomPackage(raw) {}
        assertTrue(saved.matchesReceipt(checked))
        assertEquals(0L, preflightRom(checked, saved = saved).requiredBytes)
        assertEquals(saved, store.prepare(raw, checked))
        assertEquals(saved, store.current())
    }
}
