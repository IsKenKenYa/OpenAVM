// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

internal enum class RomTarget { DP11, FRAMEWORK_CP2A, UNVERIFIED }

internal enum class RomDigest { MATCHED, COMPUTED, UNCHECKED }
internal enum class RomSignature { NOT_CHECKED, NO_EMBEDDED_CERTIFICATE, EMBEDDED_CERTIFICATE_MATCHED }
internal enum class RomVendorIdentity { NOT_AUTHENTICATED }

internal data class RomTrust(
    val payloadDigest: RomDigest,
    val metadataMatched: Boolean,
    val signature: RomSignature,
    val vendorIdentity: RomVendorIdentity = RomVendorIdentity.NOT_AUTHENTICATED,
)

internal enum class RomIssue(val blocking: Boolean) {
    INCREMENTAL_NEEDS_BASE(true),
    PARTIAL_UPDATE(true),
    MISSING_SYSTEM(true),
    EMPTY_SYSTEM(true),
    MISSING_REQUIRED_PARTITION(true),
    INCOMPLETE_FRAMEWORK(true),
    NEEDS_PAYLOAD_CHECK(true),
    UNVERIFIED_PROFILE(true),
    NEEDS_FILE_CHECK(false),
    ABI_UNKNOWN(true),
    ABI_UNSUPPORTED(true),
    API_UNSUPPORTED(true),
    BUILD_MISMATCH(true),
    ART_UNKNOWN(true),
    MISSING_ART(true),
    APEX_UNKNOWN(true),
    DUPLICATE_ART(true),
    DUPLICATE_APEX(true),
    APEX_OVERLAP(true),
    PENDING_APEX(true),
    MISSING_POLICY(true),
    MISSING_VINTF(true),
    INSUFFICIENT_SPACE(true),
    EXCEEDS_LIMIT(true),
}

internal data class RomPreflight(
    val target: RomTarget,
    val issues: List<RomIssue>,
    val requiredPartitions: List<String>,
    val missingPartitions: List<String>,
    val abi: String? = null,
    val api: Int? = null,
    val build: String? = null,
    val requiredBytes: Long? = null,
    val trust: RomTrust = RomTrust(RomDigest.UNCHECKED, false, RomSignature.NOT_CHECKED),
    // Preparation never substitutes for launcher, effects, app and reboot evidence.
    val deviceEvidenceVerified: Boolean = false,
) {
    val blockers get() = issues.filter { it.blocking }
    val warnings get() = issues.filterNot { it.blocking }
    val profileVerified get() = target != RomTarget.UNVERIFIED
    val preparationPassed get() = profileVerified && blockers.isEmpty() && RomIssue.NEEDS_FILE_CHECK !in issues
}

internal val RomPackageReport.target: RomTarget
    get() = when {
        frameworkCandidate -> RomTarget.FRAMEWORK_CP2A
        dp11Candidate -> RomTarget.DP11
        else -> RomTarget.UNVERIFIED
    }

// Keep the three trust questions separate: bytes, embedded-certificate
// consistency, and vendor identity. None of them grants installation trust.
internal val RomPackageReport.trust: RomTrust
    get() = RomTrust(
        payloadDigest = when {
            checkedPayloadHash -> RomDigest.MATCHED
            payloadSha256 != null -> RomDigest.COMPUTED
            else -> RomDigest.UNCHECKED
        },
        metadataMatched = checkedMetadata,
        signature = when {
            signatureChecked -> RomSignature.EMBEDDED_CERTIFICATE_MATCHED
            hasEmbeddedCertificate -> RomSignature.NOT_CHECKED
            else -> RomSignature.NO_EMBEDDED_CERTIFICATE
        },
    )

// The pinned six-image audit sees 43 APEX. The 39-module boot store is a
// different view. A V2 match explains the overlap but cannot prove an ART count.
private fun expectedFrameworkOverlap(target: RomTarget, audit: PartitionAudit): Boolean =
    target == RomTarget.FRAMEWORK_CP2A && audit.api == 37 &&
        audit.partitions == systemImages.size && audit.erofs == audit.partitions &&
        audit.apex == 43 && audit.pending == 0 && audit.overlappingLibs == 7 &&
        (audit.legacy || (audit.build == FRAMEWORK_BUILD && audit.artContainers == 2 && audit.duplicateApex == 0))

internal fun auditFindings(target: RomTarget, audit: PartitionAudit): List<RomIssue> {
    val issues = mutableListOf<RomIssue>()
    val abi = audit.abi
    when {
        abi == null || abi == "na" -> issues += RomIssue.ABI_UNKNOWN
        abi != "arm64-v8a" -> issues += RomIssue.ABI_UNSUPPORTED
    }
    when (target) {
        RomTarget.DP11 -> if (audit.api != 37 || (audit.build != null && audit.build != DP11_BUILD)) {
            issues += RomIssue.BUILD_MISMATCH
        }
        RomTarget.FRAMEWORK_CP2A -> if (audit.api != 37 ||
            (audit.build != null && audit.build != FRAMEWORK_BUILD)) {
            issues += RomIssue.BUILD_MISMATCH
        }
        RomTarget.UNVERIFIED -> if (audit.api !in 35..37) issues += RomIssue.API_UNSUPPORTED
    }
    val duplicates = audit.duplicateApex
    if (duplicates != null && duplicates > 0) issues += RomIssue.DUPLICATE_APEX
    val expectedOverlap = expectedFrameworkOverlap(target, audit)
    val art = audit.artContainers
    if (art == null) issues += RomIssue.ART_UNKNOWN
    if (art == 0) issues += RomIssue.MISSING_ART
    if (art != null && art > 1 && !expectedOverlap) issues += RomIssue.DUPLICATE_ART
    val overlap = audit.overlappingLibs
    if (overlap == null || duplicates == null) issues += RomIssue.APEX_UNKNOWN
    if (overlap != null && overlap > 0 && !expectedOverlap) issues += RomIssue.APEX_OVERLAP
    if (audit.pending > 0) issues += RomIssue.PENDING_APEX
    if (!audit.policy) issues += RomIssue.MISSING_POLICY
    if (!audit.vintf) issues += RomIssue.MISSING_VINTF
    return issues
}

internal fun preflightRom(
    report: RomPackageReport,
    audit: PartitionAudit? = null,
    availableBytes: Long? = null,
    temporary: Boolean = false,
    saved: PreparedRom? = null,
): RomPreflight {
    val target = report.target
    val issues = mutableListOf<RomIssue>()
    when (report.type) {
        RomPackageType.INCREMENTAL -> issues += if (report.canAuditIndependently) {
            RomIssue.PARTIAL_UPDATE
        } else {
            RomIssue.INCREMENTAL_NEEDS_BASE
        }
        RomPackageType.PARTIAL -> issues += RomIssue.PARTIAL_UPDATE
        RomPackageType.MISSING_SYSTEM -> issues += RomIssue.MISSING_SYSTEM
        RomPackageType.EMPTY_SYSTEM -> issues += RomIssue.EMPTY_SYSTEM
        RomPackageType.FULL_CANDIDATE -> Unit
    }
    val required = if (report.frameworkHint) systemImages else listOf("system")
    val missing = required.filter { it !in report.manifest.extraction.partitions }
    if (missing.isNotEmpty()) issues += RomIssue.MISSING_REQUIRED_PARTITION
    // A raw payload can name every partition without declaring its own
    // digest. Read it once before choosing a slot or proposing a second copy.
    val needsPayload = report.fullSystemCandidate && report.canAuditIndependently &&
        report.payloadSha256 == null && report.declaredPayloadHash == null &&
        (report.hasFrameworkTargets || saved?.matchesTargets(report.manifest.extraction) == true)
    if (needsPayload) issues += RomIssue.NEEDS_PAYLOAD_CHECK
    if (target == RomTarget.UNVERIFIED) {
        if (report.frameworkHint && !needsPayload) issues += RomIssue.INCOMPLETE_FRAMEWORK
        issues += RomIssue.UNVERIFIED_PROFILE
    }
    val extracts = !needsPayload && (report.fullSystemCandidate || report.canAuditIndependently)
    val requiredBytes = when {
        !extracts -> null
        temporary -> report.manifest.extraction.auditRequiredBytes()
        saved?.matchesReceipt(report) == true -> 0L
        report.fullSystemCandidate -> report.manifest.extraction.requiredBytes
        else -> report.manifest.extraction.auditRequiredBytes()
    }
    if (extracts) {
        when {
            requiredBytes == null -> issues += RomIssue.EXCEEDS_LIMIT
            availableBytes != null && availableBytes < requiredBytes -> issues += RomIssue.INSUFFICIENT_SPACE
        }
    }
    if (audit == null) {
        if (extracts) issues += RomIssue.NEEDS_FILE_CHECK
    } else {
        issues += auditFindings(target, audit)
    }
    return RomPreflight(
        target = target,
        issues = issues.distinct(),
        requiredPartitions = required,
        missingPartitions = missing,
        abi = audit?.abi?.takeUnless { it == "na" },
        api = audit?.api,
        build = audit?.build,
        requiredBytes = requiredBytes,
        trust = report.trust,
    )
}
