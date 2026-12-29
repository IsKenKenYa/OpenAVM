// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaPlanTest {
    private fun proto(body: CodedOutputStream.() -> Unit): ByteArray {
        val buffer = ByteArrayOutputStream()
        CodedOutputStream.newInstance(buffer).apply(body).flush()
        return buffer.toByteArray()
    }

    private fun extent(start: Long, count: Long = 1) = proto {
        writeUInt64(2, count)
        writeUInt64(1, start)
    }

    private val partitionHash = ByteArray(32) { (it + 27).toByte() }
    private val operationHash = ByteArray(32) { (it * 5).toByte() }
    private val offset = (1L shl 32) + 27
    private val dataEnd = offset + 121

    private fun manifest(
        fileHash: ByteArray? = partitionHash,
        blobHash: ByteArray? = operationHash,
        extra: CodedOutputStream.() -> Unit = {},
    ) = proto {
        writeByteArray(13, proto {
            writeByteArray(8, proto {
                blobHash?.let { writeByteArray(8, it) }
                writeByteArray(6, extent(2, 2))
                writeUInt64(3, 121)
                writeByteArray(6, extent(0))
                writeUInt64(2, offset)
                writeEnum(1, 8)
                extra()
            })
            writeByteArray(8, proto {
                writeEnum(1, 6)
                writeByteArray(6, extent(1))
            })
            writeByteArray(7, proto {
                fileHash?.let { writeByteArray(2, it) }
                writeUInt64(1, 4 * 16384L)
            })
            writeString(1, "system")
        })
        writeUInt32(3, 16384)
    }

    @Test fun quickCheckOmitsThePlanAndDetailedCheckPreservesWriteOrder() {
        val input = manifest()
        val quick = inspectOtaManifest(input, dataEnd)
        assertTrue(quick.plan.isEmpty())
        val detailed = inspectOtaManifest(input, dataEnd, capturePlan = true)
        assertEquals(quick, detailed.copy(plan = emptyList()))
        val system = detailed.plan.single()
        assertEquals("system", system.name)
        assertEquals(65536L, system.size)
        assertFalse(system.generatedBlocks)
        assertEquals(listOf("REPLACE_XZ", "ZERO"), system.operations.map { it.type })
        val replacement = system.operations.first()
        assertEquals(offset, replacement.dataOffset)
        assertEquals(121L, replacement.dataLength)
        assertEquals(listOf(OtaExtent(2, 2), OtaExtent(0, 1)), replacement.targets)
        assertEquals(OtaOperation("ZERO", 0, 0, null, listOf(OtaExtent(1, 1))), system.operations.last())
        input.fill(0)
        assertArrayEquals(partitionHash, system.hash)
        assertArrayEquals(operationHash, replacement.dataHash)
    }

    @Test fun generatedBlocksAndSourceHashesStaySeparateFromTheWritePlan() {
        for (field in listOf(11, 15)) {
            val second = proto {
                writeByteArray(13, proto {
                    writeString(1, "vendor")
                    writeByteArray(6, proto {
                        writeUInt64(1, 16384)
                        writeByteArray(2, partitionHash)
                    })
                    writeByteArray(7, proto { writeUInt64(1, 32768) })
                    writeByteArray(field, extent(1))
                    writeByteArray(8, proto {
                        writeEnum(1, 4)
                        writeByteArray(4, extent(0))
                        writeByteArray(6, extent(0))
                        writeByteArray(9, operationHash)
                    })
                })
            }
            val parsed = inspectOtaManifest(manifest() + second, dataEnd, capturePlan = true)
            assertTrue(parsed.hasSource)
            assertEquals(listOf("system", "vendor"), parsed.plan.map { it.name })
            assertFalse(parsed.plan.first().generatedBlocks)
            val vendor = parsed.plan.last()
            assertTrue(vendor.generatedBlocks)
            assertNull(vendor.hash)
            val copy = vendor.operations.single()
            assertNull(copy.dataHash)
            assertEquals(listOf(OtaExtent(0, 1)), copy.targets)
        }
    }

    @Test fun absentHashesRemainAbsentAndMalformedHashesCannotEnterThePlan() {
        for (missing in listOf(null, byteArrayOf())) {
            val system = inspectOtaManifest(manifest(missing, missing), dataEnd, capturePlan = true).plan.single()
            assertNull(system.hash)
            assertNull(system.operations.first().dataHash)
        }
        for (bad in listOf(ByteArray(1), ByteArray(31), ByteArray(33), ByteArray(65537))) {
            for (input in listOf(manifest(fileHash = bad), manifest(blobHash = bad))) {
                assertThrows(IllegalArgumentException::class.java) {
                    inspectOtaManifest(input, dataEnd, capturePlan = true)
                }
            }
        }
        val wrongWire = manifest(blobHash = null) { writeUInt32(8, 32) }
        val duplicate = manifest { writeByteArray(8, operationHash) }
        for (input in listOf(wrongWire, duplicate)) {
            assertThrows(IllegalArgumentException::class.java) {
                inspectOtaManifest(input, dataEnd, capturePlan = true)
            }
        }
    }

    @Test fun planCaptureStillChecksDestinationAndDataBounds() {
        val overlap = manifest { writeByteArray(6, extent(1)) }
        val overflow = manifest { writeByteArray(6, extent(Long.MAX_VALUE)) }
        val signature = manifest() + proto {
            writeUInt64(4, dataEnd - 1)
            writeUInt64(5, 1)
        }
        for (input in listOf(overlap, overflow, signature)) {
            assertThrows(IllegalArgumentException::class.java) {
                inspectOtaManifest(input, dataEnd, capturePlan = true)
            }
        }
    }
}
