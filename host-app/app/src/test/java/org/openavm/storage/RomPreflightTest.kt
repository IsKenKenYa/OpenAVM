// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RomPreflightTest {
    private fun manifest(
        partitions: List<String> = listOf("system"),
        targetRows: List<String> = listOf(dp11SystemRow),
        partial: Boolean = false,
        hasSystemPayload: Boolean = true,
        hasSource: Boolean = false,
        independent: Boolean = false,
        extractionBytes: Long = 4096,
    ) = OtaManifest(
        partitions = partitions,
        hasSource = hasSource,
        expandedBytes = extractionBytes,
        dynamicPartitions = false,
        partialUpdate = partial,
        operationTypes = setOf("REPLACE"),
        blockSize = 4096,
        hasSystemPayload = hasSystemPayload,
        extraction = OtaExtraction(partitions.filter { it in systemImages }, extractionBytes, targetRows),
        independentPartial = independent,
    )

    private fun report(
        manifest: OtaManifest = manifest(),
        incremental: Boolean = false,
        build: String? = DP11_BUILD,
        declaredSdk: Int? = 37,
        payloadSha256: String? = null,
        checkedPayloadHash: Boolean = false,
        declaredPayloadHash: String? = null,
        hasEmbeddedCertificate: Boolean = false,
        signatureChecked: Boolean = false,
        embeddedCertificateSha256: String? = null,
    ) = RomPackageReport(
        manifest = manifest,
        device = "test",
        build = build,
        incremental = incremental,
        checkedMetadata = true,
        metadataSha256 = "0".repeat(64),
        declaredPayloadHash = declaredPayloadHash,
        payloadSha256 = payloadSha256,
        checkedPayloadHash = checkedPayloadHash,
        declaredSdk = declaredSdk,
        embeddedCertificateSha256 = embeddedCertificateSha256,
        hasEmbeddedCertificate = hasEmbeddedCertificate,
        signatureChecked = signatureChecked,
    )

    private val frameworkFileHash =
        Base64.getEncoder().encodeToString(frameworkReceipt.first().hexToByteArray())

    @Test fun dp11ProfilePassesPreparationOnlyAfterArm64FileCheck() {
        val report = report()
        assertEquals(RomTarget.DP11, report.target)
        val before = preflightRom(report)
        assertTrue(RomIssue.NEEDS_FILE_CHECK in before.warnings)
        assertTrue(before.blockers.isEmpty())
        assertFalse(before.preparationPassed)
        assertFalse(before.deviceEvidenceVerified)
        // Post-dedupe DP11 mode: one ART container, no duplicate APEX, no overlap.
        val audit = PartitionAudit(1, 0, 7164, 44, 0, 37, true, true, 0, "arm64-v8a", DP11_BUILD, 0, 1)
        val after = preflightRom(report, audit)
        assertTrue(after.issues.isEmpty())
        assertTrue(after.preparationPassed)
        assertEquals("arm64-v8a", after.abi)
        assertEquals(37, after.api)
        assertEquals(DP11_BUILD, after.build)
        assertEquals(requireNotNull(report.manifest.extraction.requiredBytes), after.requiredBytes)
        assertEquals(listOf("system"), after.requiredPartitions)
        assertFalse(after.deviceEvidenceVerified)
    }

    @Test fun frameworkProfileAcceptsOnlyTheKnownArtPairAndRejectsOtherAbi() {
        val report = report(
            manifest = manifest(partitions = systemImages, targetRows = frameworkReceipt.drop(1)),
            build = FRAMEWORK_BUILD,
            declaredPayloadHash = frameworkFileHash,
        )
        assertEquals(RomTarget.FRAMEWORK_CP2A, report.target)
        val raw = report.copy(declaredPayloadHash = null)
        val quick = preflightRom(raw, availableBytes = 0)
        assertEquals(RomTarget.UNVERIFIED, quick.target)
        assertTrue(RomIssue.NEEDS_PAYLOAD_CHECK in quick.blockers)
        assertFalse(RomIssue.INCOMPLETE_FRAMEWORK in quick.issues)
        assertFalse(RomIssue.INSUFFICIENT_SPACE in quick.issues)
        assertEquals(RomTarget.FRAMEWORK_CP2A, raw.copy(payloadSha256 = frameworkReceipt.first()).target)
        assertEquals(RomTarget.UNVERIFIED, raw.copy(payloadSha256 = "0".repeat(64)).target)
        // Post-dedupe CP2A audit mode: two ART containers and seven shared libs.
        val audit = PartitionAudit(6, 6, 20219, 43, 0, 37, true, true, 7, "arm64-v8a", FRAMEWORK_BUILD, 0, 2)
        val preflight = preflightRom(report, audit)
        assertTrue(preflight.issues.isEmpty())
        assertTrue(preflight.preparationPassed)
        assertEquals(systemImages, preflight.requiredPartitions)
        assertTrue(RomIssue.DUPLICATE_ART in preflightRom(report, audit.copy(artContainers = 3)).blockers)
        assertTrue(RomIssue.APEX_OVERLAP in preflightRom(report, audit.copy(overlappingLibs = 8)).blockers)
        assertTrue(RomIssue.ABI_UNSUPPORTED in preflightRom(report, audit.copy(abi = "x86_64")).blockers)
        assertTrue(RomIssue.DUPLICATE_APEX in preflightRom(report, audit.copy(duplicateApex = 1)).blockers)
        // The same ART pair is actionable for every other target and only
        // expected when the verified framework profile is selected.
        val pair = audit.copy(artContainers = 2, overlappingLibs = 7)
        assertTrue(RomIssue.DUPLICATE_ART in auditFindings(RomTarget.DP11, pair))
        assertTrue(RomIssue.APEX_OVERLAP in auditFindings(RomTarget.DP11, pair))
        assertFalse(RomIssue.DUPLICATE_ART in auditFindings(RomTarget.FRAMEWORK_CP2A, pair))
        assertFalse(RomIssue.APEX_OVERLAP in auditFindings(RomTarget.FRAMEWORK_CP2A, pair))
        assertTrue(RomIssue.APEX_OVERLAP in auditFindings(RomTarget.FRAMEWORK_CP2A, pair.copy(apex = 39)))
        assertTrue(RomIssue.APEX_OVERLAP in auditFindings(RomTarget.FRAMEWORK_CP2A, pair.copy(build = "OTHER")))
        // A V2 audit of the same six images reports the seven overlaps but
        // cannot confirm a count, ABI, build ID or duplicate-module status.
        val legacy = PartitionAudit(6, 6, 20219, 43, 0, 37, true, true, 7)
        val old = preflightRom(report, legacy)
        assertFalse(old.preparationPassed)
        assertFalse(RomIssue.APEX_OVERLAP in old.issues)
        assertTrue(RomIssue.ART_UNKNOWN in old.blockers)
        assertTrue(RomIssue.APEX_UNKNOWN in old.blockers)
        assertTrue(RomIssue.ABI_UNKNOWN in old.blockers)
        assertTrue(RomIssue.APEX_OVERLAP in preflightRom(report, legacy.copy(overlappingLibs = 8)).blockers)
    }

    @Test fun incrementalPartialMissingAndEmptyPackagesHaveActionableBlockers() {
        val incremental = report(incremental = true, build = null)
        assertEquals(RomPackageType.INCREMENTAL, incremental.type)
        assertTrue(RomIssue.INCREMENTAL_NEEDS_BASE in preflightRom(incremental).blockers)
        // Non-extractable packages never claim an extraction-space failure.
        assertTrue(RomIssue.INSUFFICIENT_SPACE !in preflightRom(
            incremental, availableBytes = 0, temporary = true,
        ).blockers)
        val partial = report(manifest = manifest(partial = true, hasSource = true), build = null)
        assertEquals(RomPackageType.PARTIAL, partial.type)
        assertTrue(RomIssue.PARTIAL_UPDATE in preflightRom(partial).blockers)
        val missing = report(manifest = manifest(partitions = listOf("vendor"), targetRows = emptyList()), build = null)
        assertEquals(RomPackageType.MISSING_SYSTEM, missing.type)
        assertTrue(RomIssue.MISSING_SYSTEM in preflightRom(missing).blockers)
        val empty = report(manifest = manifest(hasSystemPayload = false))
        assertEquals(RomPackageType.EMPTY_SYSTEM, empty.type)
        assertTrue(RomIssue.EMPTY_SYSTEM in preflightRom(empty).blockers)
        val incomplete = report(
            manifest = manifest(
                partitions = systemImages.dropLast(1),
                targetRows = frameworkReceipt.drop(1).dropLast(1),
            ),
            build = "vendor-incremental",
        )
        assertEquals(RomTarget.UNVERIFIED, incomplete.target)
        val preflight = preflightRom(incomplete)
        assertTrue(RomIssue.INCOMPLETE_FRAMEWORK in preflight.blockers)
        assertTrue(RomIssue.MISSING_REQUIRED_PARTITION in preflight.blockers)
        assertTrue(RomIssue.UNVERIFIED_PROFILE in preflight.blockers)
        assertEquals(listOf("mi_ext"), preflight.missingPartitions)
        val unrelated = report(manifest(targetRows = emptyList()), build = FRAMEWORK_BUILD)
        assertFalse(RomIssue.INCOMPLETE_FRAMEWORK in preflightRom(unrelated).issues)
    }

    @Test fun auditFindingsSeparateAbiVersionDuplicateArtAndOverlap() {
        val base = PartitionAudit(1, 0, 100, 44, 0, 37, true, true, 0, "arm64-v8a", DP11_BUILD, 0, 1)
        assertTrue(RomIssue.ABI_UNKNOWN in auditFindings(RomTarget.DP11, base.copy(abi = null)))
        assertTrue(RomIssue.ABI_UNSUPPORTED in auditFindings(RomTarget.DP11, base.copy(abi = "x86_64")))
        assertTrue(RomIssue.BUILD_MISMATCH in auditFindings(RomTarget.DP11, base.copy(build = "OTHER")))
        assertTrue(RomIssue.BUILD_MISMATCH in auditFindings(RomTarget.DP11, base.copy(api = 36)))
        assertTrue(RomIssue.DUPLICATE_APEX in auditFindings(RomTarget.DP11, base.copy(duplicateApex = 1)))
        assertTrue(RomIssue.DUPLICATE_ART in auditFindings(RomTarget.DP11, base.copy(artContainers = 2)))
        assertTrue(RomIssue.MISSING_ART in auditFindings(RomTarget.DP11, base.copy(artContainers = 0)))
        assertTrue(RomIssue.APEX_OVERLAP in auditFindings(RomTarget.DP11, base.copy(overlappingLibs = 7)))
        assertTrue(RomIssue.PENDING_APEX in auditFindings(RomTarget.DP11, base.copy(pending = 2)))
        val report = report()
        assertTrue(RomIssue.PENDING_APEX in preflightRom(report, base.copy(pending = 2)).blockers)
        assertTrue(RomIssue.MISSING_POLICY in auditFindings(RomTarget.DP11, base.copy(policy = false)))
        assertTrue(RomIssue.MISSING_VINTF in auditFindings(RomTarget.DP11, base.copy(vintf = false)))
        assertTrue(RomIssue.API_UNSUPPORTED in auditFindings(RomTarget.UNVERIFIED, base.copy(api = 34)))
        // The legacy V2 receipt has no ABI or ART counts; overlap still applies.
        val legacy = base.copy(abi = null, build = null, duplicateApex = null, artContainers = null)
        assertTrue(RomIssue.ABI_UNKNOWN in auditFindings(RomTarget.DP11, legacy))
        assertTrue(RomIssue.ART_UNKNOWN in auditFindings(RomTarget.DP11, legacy))
        val unknown = base.copy(artContainers = null, overlappingLibs = null)
        assertTrue(RomIssue.ART_UNKNOWN in auditFindings(RomTarget.DP11, unknown))
        assertTrue(RomIssue.APEX_UNKNOWN in auditFindings(RomTarget.DP11, unknown))
        val unknownFramework = unknown.copy(build = FRAMEWORK_BUILD)
        assertTrue(RomIssue.ART_UNKNOWN in auditFindings(RomTarget.FRAMEWORK_CP2A, unknownFramework))
        assertTrue(RomIssue.APEX_UNKNOWN in auditFindings(RomTarget.FRAMEWORK_CP2A, unknownFramework))
    }

    @Test fun spaceAndTrustStatesStayIndependentAndNeverAuthenticateVendor() {
        val report = report(
            payloadSha256 = "a".repeat(64), checkedPayloadHash = true,
            hasEmbeddedCertificate = true, signatureChecked = true,
            embeddedCertificateSha256 = "b".repeat(64),
        )
        val trust = report.trust
        assertEquals(RomDigest.MATCHED, trust.payloadDigest)
        assertEquals(RomSignature.EMBEDDED_CERTIFICATE_MATCHED, trust.signature)
        assertEquals(RomVendorIdentity.NOT_AUTHENTICATED, trust.vendorIdentity)
        assertTrue(trust.metadataMatched)
        val computed = report(payloadSha256 = "a".repeat(64)).trust
        assertEquals(RomDigest.COMPUTED, computed.payloadDigest)
        assertEquals(RomSignature.NO_EMBEDDED_CERTIFICATE, computed.signature)
        val unchecked = report(hasEmbeddedCertificate = true).trust
        assertEquals(RomDigest.UNCHECKED, unchecked.payloadDigest)
        assertEquals(RomSignature.NOT_CHECKED, unchecked.signature)
        val required = requireNotNull(manifest().extraction.requiredBytes)
        assertTrue(RomIssue.INSUFFICIENT_SPACE in preflightRom(report, availableBytes = required - 1).blockers)
        assertTrue(RomIssue.INSUFFICIENT_SPACE !in preflightRom(report, availableBytes = required).blockers)
        assertEquals(required, preflightRom(report, availableBytes = required).requiredBytes)
        val auditRequired = requireNotNull(manifest().extraction.auditRequiredBytes())
        val temporary = preflightRom(report, availableBytes = required, temporary = true)
        assertEquals(auditRequired, temporary.requiredBytes)
        assertTrue(RomIssue.INSUFFICIENT_SPACE in temporary.blockers)
        assertTrue(RomIssue.INSUFFICIENT_SPACE !in preflightRom(
            report, availableBytes = auditRequired, temporary = true,
        ).blockers)
        val huge = report(manifest = manifest().copy(
            extraction = OtaExtraction(listOf("system"), (32L shl 30) + 1),
        ))
        assertTrue(RomIssue.EXCEEDS_LIMIT in preflightRom(huge, availableBytes = Long.MAX_VALUE).blockers)
        // A partial update may only be checked when it is independently complete.
        val auditOnly = report(
            manifest = manifest(partial = true, hasSource = true, independent = true),
            build = null,
        )
        val auditBytes = requireNotNull(auditOnly.manifest.extraction.auditRequiredBytes())
        assertTrue(RomIssue.INSUFFICIENT_SPACE in preflightRom(auditOnly, availableBytes = auditBytes - 1).blockers)
        assertTrue(RomIssue.INSUFFICIENT_SPACE !in preflightRom(auditOnly, availableBytes = auditBytes).blockers)
    }
}
