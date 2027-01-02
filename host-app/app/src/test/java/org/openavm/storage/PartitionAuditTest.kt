// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.openavm.userspace.GuestOutput

class PartitionAuditTest {
    private val row = "OPENAVM_PARTITIONS_V3 partitions=5 erofs=4 entries=12001 apex=44 pending=2 api=37 policy=1 vintf=0 overlaps=7 abi=arm64-v8a build=DP11.261030.003 dups=0 art=1"
    private val legacy = "OPENAVM_PARTITIONS_V2 partitions=5 erofs=4 entries=12001 apex=44 pending=2 api=37 policy=1 vintf=0 overlaps=7"
    private val result = GuestOutput(0, "$row\n", false, stderr = "untrusted Guest path")

    @Test fun budgetIsBoundedWithoutEvictionOrOverflow() {
        val gib = 1L shl 30
        assertThrows(IllegalArgumentException::class.java) { auditLimit(Long.MIN_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { auditLimit(5 * gib / 2 - 1) }
        assertEquals(gib / 2, auditLimit(5 * gib / 2))
        assertEquals(8 * gib, auditLimit(10 * gib))
        assertEquals(16 * gib, auditLimit(Long.MAX_VALUE))
    }

    @Test fun temporaryAuditReservesTheScanBudgetOnceAndHonoursTheExtractionCap() {
        val gib = 1L shl 30
        assertEquals(5 * gib / 2, MIN_AUDIT_FREE_BYTES)
        val selection = OtaExtraction(listOf("system"), 32 * gib)
        assertEquals(32 * gib + MIN_AUDIT_FREE_BYTES, selection.auditRequiredBytes())
        assertNull(selection.copy(bytes = 32 * gib + 1).auditRequiredBytes())
        assertNull(selection.copy(bytes = Long.MAX_VALUE).auditRequiredBytes())
    }

    @Test fun onlyTypedFieldsAreShown() {
        val report = readAuditResult(result, 5)
        assertEquals(
            PartitionAudit(5, 4, 12001, 44, 2, 37, true, false, 7, "arm64-v8a", "DP11.261030.003", 0, 1),
            report,
        )
        assertEquals(report, readAuditResult(result.copy(output = row), 5))
        assertEquals(1, report.partitions - report.erofs)
        assertEquals(0, readAuditResult(result.copy(output = row.replace("pending=2", "pending=0")), 5).pending)
        assertFalse(result.stderr in report.toString())
    }

    @Test fun legacyReceiptKeepsUnknownAbiAndDuplicateCounts() {
        val report = readAuditResult(result.copy(output = "$legacy\n"), 5)
        assertEquals(PartitionAudit(5, 4, 12001, 44, 2, 37, true, false, 7), report)
        assertNull(report.abi)
        assertNull(report.build)
        assertNull(report.duplicateApex)
        assertNull(report.artContainers)
        assertNull(readAuditResult(result.copy(output = row.replace("abi=arm64-v8a", "abi=na")), 5).abi)
    }

    @Test fun v3TokensAndDuplicateBoundsCannotBeForged() {
        for (bad in listOf(
            row.replace("abi=arm64-v8a", "abi=ARM64"),
            row.replace("build=DP11.261030.003", "build=DP11 261030"),
            row.replace("dups=0", "dups=01"),
            row.replace("dups=0", "dups=46"),
            row.replace("art=1", "art=-1"),
            row.replace("art=1", "art=47"),
            row.substringBefore(" abi="),
            row.replace("dups=0 art=1", "dups=0"),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                readAuditResult(result.copy(output = bad), 5)
            }
        }
    }

    @Test fun distinguishesMissingLibraryMetadataFromNoOverlaps() {
        fun count(value: String) = readAuditResult(result.copy(output = row.replace("overlaps=7", "overlaps=$value")), 5)
        assertNull(count("na").overlappingLibs)
        assertEquals(0, count("0").overlappingLibs)
        for (invalid in listOf("", "-1", "07", "65536", "module.name")) {
            assertThrows(IllegalArgumentException::class.java) { count(invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            readAuditResult(result.copy(output = row.replace("apex=44", "apex=1")), 5)
        }
    }

    @Test fun aReceiptCannotOverrideFailedIncompleteOrMismatchedScans() {
        assertThrows(IllegalArgumentException::class.java) { readAuditResult(result, 1) }
        for (bad in listOf(
            result.copy(timedOut = true), result.copy(pipeIncomplete = true), result.copy(exitCode = 137),
            result.copy(output = "$row\n$row"), result.copy(output = "$row\n\n"), result.copy(output = "$row extra"),
            result.copy(output = row.replace("erofs=4", "erofs=6")),
            result.copy(output = row.replace("api=37", "api=-1")),
            result.copy(output = row.replace("entries=12001", "entries=99999999999999999")),
            result.copy(output = row.replace("entries=12001", "entries=40")),
            result.copy(output = row.replace("entries=12001", "entries=45")),
            result.copy(output = row.replace("pending=2 ", "")),
            result.copy(output = row.replace("pending=2", "pending=1")),
            result.copy(output = row.replace("pending=2", "pending=-1")),
            result.copy(output = row.replace("pending=2", "pending=9999999")),
            result.copy(output = row.replace("policy=1", "policy=2")),
            result.copy(output = row.dropLast(1)),
        )) {
            val error = assertThrows(IllegalArgumentException::class.java) { readAuditResult(bad, 5) }
            assertFalse(result.stderr in error.message.orEmpty())
        }
    }
}
