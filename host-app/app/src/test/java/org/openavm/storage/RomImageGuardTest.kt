// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RomImageGuardTest {
    @get:Rule val folder = TemporaryFolder()

    private fun shortReads(bytes: ByteArray) = object : ByteArrayInputStream(bytes) {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            super.read(buffer, offset, minOf(length, 1))
    }

    @Test fun containersAreRejectedBeforeAnySlotIsWritten() {
        val out = folder.newFile("unchanged")
        val original = "original".toByteArray()
        out.writeBytes(original)
        for (magic in listOf("PK\u0003\u0004", "PK\u0005\u0006", "PK\u0007\u0008", "CrAU")) {
            val bytes = magic.toByteArray().copyOf(2048)
            bytes[1080] = 0x53
            bytes[1081] = 0xef.toByte()
            for (slot in ImageSlot.entries) {
                val input = shortReads(bytes)
                val error = assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { stageImage(slot, input, out) }
                }
                assertTrue(error.message.orEmpty().contains("检查 ROM 卡刷包"))
                assertEquals(bytes.size - 4, input.available())
                assertArrayEquals(original, out.readBytes())
            }
        }
    }

    @Test fun shortOrStalledPrefixDoesNotCreateAFile() {
        val out = File(folder.root, "staged")
        val stalled = object : ByteArrayInputStream(ByteArray(8)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int) = 0
        }
        for (input in listOf(stalled) + (0..3).map { shortReads(ByteArray(it)) }) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { stageImage(ImageSlot.INITRD, input, out) }
            }
            assertFalse(out.exists())
        }
    }

    @Test fun sparseHeadersAndRawImagesSurviveShortReads() {
        val out = File(folder.root, "image")
        for (prefix in listOf(
            byteArrayOf(0x3a, 0xff.toByte(), 0x26, 0xed.toByte()),
            ByteArray(4), "070701".toByteArray(), "PK00".toByteArray(),
        )) {
            val image = prefix + ByteArray(4096) { it.toByte() }
            runBlocking { stageImage(ImageSlot.SYSTEM_GSI, shortReads(image), out) }
            assertArrayEquals(image, out.readBytes())
        }
    }

    @Test fun stalledBodyIsNotAcceptedAsEndOfFile() {
        val stalled = object : ByteArrayInputStream(ByteArray(16)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                if (pos >= 4) 0 else super.read(buffer, offset, length)
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { stageImage(ImageSlot.SYSTEM_GSI, stalled, File(folder.root, "staged")) }
        }
    }

    @Test fun providerCancellationIsNotTreatedAsAFormatProblem() {
        val input = object : ByteArrayInputStream(ByteArray(8)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                throw CancellationException("cancelled")
        }
        val out = File(folder.root, "staged")
        assertThrows(CancellationException::class.java) {
            runBlocking { stageImage(ImageSlot.SYSTEM_GSI, input, out) }
        }
        assertFalse(out.exists())
    }
}
