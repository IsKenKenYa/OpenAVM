// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.storage

import com.google.protobuf.CodedInputStream
import com.google.protobuf.WireFormat
import java.io.IOException

internal data class OtaExtent(val startBlock: Long, val blockCount: Long)

internal data class OtaOperation(
    val type: String,
    val dataOffset: Long,
    val dataLength: Long,
    val dataHash: ByteArray?,
    val targets: List<OtaExtent>,
)

internal data class OtaPartition(
    val name: String,
    val size: Long,
    val hash: ByteArray?,
    val operations: List<OtaOperation>,
    val generatedBlocks: Boolean,
)

// Extraction is limited to these fixed names. Firmware, boot and recovery stay in the package.
internal val systemImages = listOf("system", "system_ext", "product", "vendor", "odm", "mi_ext")
private const val GIB = 1L shl 30

internal fun partitionDigestRow(name: String, size: Long, hash: ByteArray) = "$name $size ${hash.toHexString()}"

internal data class OtaExtraction(
    val partitions: List<String>, val bytes: Long, val targetRows: List<String> = emptyList(),
) {
    // Check the output limit before adding the reserve, even for a manifest near Long.MAX_VALUE.
    val requiredBytes: Long? = if (bytes <= 32 * GIB) bytes + GIB else null
}

internal data class OtaManifest(
    val partitions: List<String>,
    val hasSource: Boolean,
    val expandedBytes: Long,
    val dynamicPartitions: Boolean,
    val partialUpdate: Boolean,
    val operationTypes: Set<String>,
    val blockSize: Long,
    val hasSystemPayload: Boolean,
    val extraction: OtaExtraction,
    val plan: List<OtaPartition> = emptyList(),
    val independentPartial: Boolean = false,
)

/**
 * Read-only inventory of a CrAU v2 DeltaArchiveManifest.
 * dataSize counts bytes after the metadata signature, including the final signature.
 * Only capturePlan retains operations, in wire order with offsets relative to that data.
 * Field numbers and operation IDs from AOSP update_engine, update_metadata.proto
 * blob 6d16da40e53720078b2e4f3689dbb296eb325bee (Apache-2.0).
 * https://android.googlesource.com/platform/system/update_engine/+/refs/heads/main/update_metadata.proto
 */
internal fun inspectOtaManifest(bytes: ByteArray, dataSize: Long, capturePlan: Boolean = false): OtaManifest {
    require(bytes.size in 1..(16 * 1024 * 1024) && dataSize >= 0) { "OTA 清单大小异常" }
    return try {
        ManifestReader(CodedInputStream.newInstance(bytes), capturePlan).read(dataSize)
    } catch (cause: IOException) {
        throw IllegalArgumentException("OTA 清单损坏或被截断", cause)
    }
}

private val partitionName = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")

// InstallOperation.Type numbers are the indices in this table (0..13).
private enum class Operation(val usesSource: Boolean, val hasData: Boolean = true) {
    REPLACE(false),
    REPLACE_BZ(false),
    MOVE(true, false),
    BSDIFF(true),
    SOURCE_COPY(true, false),
    SOURCE_BSDIFF(true),
    ZERO(false, false),
    DISCARD(false, false),
    REPLACE_XZ(false),
    PUFFDIFF(true),
    BROTLI_BSDIFF(true),
    ZUCCHINI(true),
    LZ4DIFF_BSDIFF(true),
    LZ4DIFF_PUFFDIFF(true),
}

private class ManifestReader(private val input: CodedInputStream, capturePlan: Boolean) {
    // Protobuf fields need not be ordered. Keep one summary per partition until
    // the manifest's block size, delta version and partial-update flag are known.
    private data class Coverage(
        val bytes: Long, val endBlock: Long, val hasGap: Boolean, val directlyWritable: Boolean,
        val hash: ByteArray?,
    ) {
        fun complete(block: Long) = !hasGap && endBlock == bytes / block && bytes % block == 0L
    }

    private val uniqueNames = mutableSetOf<String>()
    private val operations = mutableSetOf<String>()
    private val coverage = linkedMapOf<String, Coverage>()
    private val plan = if (capturePlan) mutableListOf<OtaPartition>() else null
    private var hasSystemPayload = false
    private var minimumBlockSize = 1L
    private var maximumBlockSize = 0xffff_ffffL
    private var needsSource = false
    private var sourceHints = false
    private var expanded = 0L
    private var dataEnd = 0L
    private var fieldsLeft = 1_000_000
    private var operationsLeft = 100_000

    fun read(dataSize: Long): OtaManifest {
        var blockSize = 4096L
        var signatureOffset: Long? = null
        var signatureSize: Long? = null
        var dynamic = false
        var partial = false
        var minor = 0L
        fields(repeated = (1 shl 13) or (1 shl 17)) { number ->
            when (number) {
                1, 2, in 6..11 -> throw IllegalArgumentException("OTA v2 清单混入旧版分区字段")
                3 -> blockSize = integer()
                4 -> signatureOffset = integer()
                5 -> signatureSize = integer()
                12 -> {
                    minor = integer()
                    require(minor <= 0xffff_ffffL) { "OTA 次版本号超出范围" }
                }
                13 -> message { partition() }
                15 -> {
                    dynamic = true
                    message { fields(repeated = 1 shl 1) { skip() } }
                }
                16 -> partial = integer().also { require(it <= 1) { "OTA 部分更新标志异常" } } == 1L
                else -> skip()
            }
        }
        require(coverage.isNotEmpty() && expanded > 0) { "OTA 清单缺少可用分区" }
        require(blockSize in minimumBlockSize..maximumBlockSize) { "OTA 块大小或原始数据长度异常" }
        // Keep nonzero minor versions out of permanent imports, even without source operations.
        val incremental = needsSource || minor != 0L
        for (target in coverage.values) {
            val blocks = target.bytes / blockSize
            require(target.endBlock <= blocks) { "OTA 目标块超出分区范围" }
            if (!incremental && !partial) {
                require(target.complete(blockSize)) { "全量 OTA 未覆盖整个目标分区" }
            }
        }
        val end = signatureOffset ?: dataSize
        require((signatureOffset == null) == (signatureSize == null) && end <= dataSize &&
            (signatureSize ?: 0L) == dataSize - end && dataEnd <= end) { "OTA 数据范围与清单不符" }
        val selected = systemImages.filter { (coverage[it]?.bytes ?: 0L) > 0 }
        // AOSP payload_constants: partial updates start at minor 7, LZ4DIFF is minor 9.
        // Only the temporary audit may consider these source-independent target images.
        val independent = partial && minor in 7L..9L && !needsSource && !sourceHints && hasSystemPayload &&
            selected.firstOrNull() == "system" && selected.all { name ->
                val target = coverage.getValue(name)
                target.directlyWritable && target.complete(blockSize)
            }
        // Keep just the selected target identities for a picker preview.
        // Only extraction retains the operation plan and verifies each image.
        val targetRows = selected.mapNotNull { name ->
            val target = coverage.getValue(name)
            target.hash?.let { partitionDigestRow(name, target.bytes, it) }
        }
        return OtaManifest(
            coverage.keys.toList(), incremental, expanded, dynamic, partial, operations, blockSize, hasSystemPayload,
            OtaExtraction(selected, selected.sumOf { coverage.getValue(it).bytes }, targetRows), plan.orEmpty(),
            independentPartial = independent,
        )
    }

    private fun partition() {
        require(coverage.size < 512) { "OTA 分区过多" }
        var name: String? = null
        var size: Long? = null
        var hash: ByteArray? = null
        var generated = false
        val steps = plan?.let { mutableListOf<OtaOperation>() }
        var hasReplacement = false
        var supported = true
        // Only this per-partition index is sorted. A single replacement can
        // supply several out-of-order extents, in exactly the encoded sequence.
        val targets = mutableListOf<OtaExtent>()
        val before = operationsLeft
        fields(repeated = (1 shl 5) or (1 shl 8) or (1 shl 18)) { number ->
            when (number) {
                1 -> {
                    val count = length()
                    require(count in 1..64) { "OTA 分区名长度异常" }
                    name = input.readRawBytes(count).toString(Charsets.US_ASCII)
                }
                6 -> {
                    needsSource = true
                    message { partitionSize() }
                }
                7 -> message { size = partitionSize { hash = it } }
                8 -> message {
                    when (operation(targets, steps)) {
                        Operation.REPLACE, Operation.REPLACE_BZ, Operation.REPLACE_XZ -> hasReplacement = true
                        Operation.ZERO -> Unit
                        else -> supported = false
                    }
                }
                // update_engine may generate verity and FEC blocks locally.
                11, 15 -> message {
                    generated = true
                    targets.add(destination())
                }
                18 -> {
                    // COW merge operations can refer to the source partition during snapshot merge.
                    sourceHints = true
                    skip()
                }
                else -> skip()
            }
        }
        val id = requireNotNull(name) { "OTA 缺少分区名" }
        require(partitionName.matches(id) && uniqueNames.add(id.lowercase())) { "OTA 分区名非法或重复" }
        val bytes = requireNotNull(size) { "OTA 缺少目标分区大小" }
        require(bytes == 0L || operationsLeft < before) { "OTA 分区缺少更新操作" }
        require(bytes <= Long.MAX_VALUE - expanded) { "OTA 分区总大小溢出" }
        targets.sortBy { it.startBlock }
        var end = 0L
        var gap = false
        for (range in targets) {
            require(range.startBlock >= end) { "OTA 分区目标块重叠" }
            if (range.startBlock > end) gap = true
            end = range.startBlock + range.blockCount
        }
        coverage[id] = Coverage(bytes, end, gap, supported && !generated && hash != null, hash)
        if (id == "system") hasSystemPayload = hasReplacement
        expanded += bytes
        plan?.add(OtaPartition(id, bytes, hash, steps.orEmpty(), generated))
    }

    private fun partitionSize(onHash: ((ByteArray?) -> Unit)? = null): Long {
        var size: Long? = null
        fields {
            when {
                it == 1 -> size = integer()
                it == 2 && onHash != null -> onHash(sha256())
                else -> skip()
            }
        }
        return requireNotNull(size) { "OTA 分区描述缺少大小" }
    }

    private fun sha256(): ByteArray? {
        val size = length()
        if (size == 0) return null
        require(size == 32) { "OTA SHA-256 摘要长度异常" }
        return input.readRawBytes(size)
    }

    private fun destination(): OtaExtent {
        var start = 0L // proto2 default for an omitted start_block
        var blocks = 0L
        fields {
            when (it) {
                1 -> start = integer()
                2 -> blocks = integer()
                else -> skip()
            }
        }
        require(blocks > 0 && blocks <= Long.MAX_VALUE - start) { "OTA 目标块范围异常" }
        return OtaExtent(start, blocks)
    }

    private fun operation(targets: MutableList<OtaExtent>, steps: MutableList<OtaOperation>?): Operation {
        require(--operationsLeft >= 0) { "OTA 更新操作过多" }
        var type: Operation? = null
        var offset = 0L
        var count = 0L
        var blocks = 0L
        var hash: ByteArray? = null
        val ordered = steps?.let { ArrayList<OtaExtent>(1) }
        fields(repeated = (1 shl 4) or (1 shl 6)) { number ->
            when (number) {
                1 -> {
                    val id = integer()
                    require(id < Operation.entries.size) { "不支持的 OTA 更新操作" }
                    type = Operation.entries[id.toInt()]
                }
                2 -> offset = integer()
                3 -> count = integer()
                4 -> {
                    needsSource = true
                    message { fields { skip() } }
                }
                5 -> if (integer() > 0) needsSource = true else sourceHints = true
                6 -> message {
                    val range = destination()
                    require(range.blockCount <= Long.MAX_VALUE - blocks) { "OTA 目标块总数溢出" }
                    blocks += range.blockCount
                    targets.add(range)
                    ordered?.add(range)
                }
                8 -> if (steps != null) hash = sha256() else skip()
                9 -> {
                    needsSource = true
                    requireWire(WireFormat.WIRETYPE_LENGTH_DELIMITED)
                    skip()
                }
                else -> skip()
            }
        }
        val kind = requireNotNull(type) { "OTA 更新操作缺少类型" }
        require(blocks > 0) { "OTA 更新操作缺少目标块" }
        operations += kind.name
        if (kind.usesSource) needsSource = true
        require((count > 0) == kind.hasData && count <= Long.MAX_VALUE - offset) { "OTA 更新操作数据长度异常" }
        if (kind == Operation.REPLACE) {
            // Raw replacements may zero-pad the final block. Solve
            // (blocks - 1) * blockSize < count <= blocks * blockSize without
            // multiplication overflow or buffering every operation.
            minimumBlockSize = maxOf(minimumBlockSize, (count - 1) / blocks + 1)
            if (blocks > 1) maximumBlockSize = minOf(maximumBlockSize, (count - 1) / (blocks - 1))
        }
        dataEnd = maxOf(dataEnd, offset + count)
        steps?.add(OtaOperation(kind.name, offset, count, hash, ordered.orEmpty()))
        return kind
    }

    // Known singular fields must occur at most once. Bound work even for tiny
    // zero-length fields. No recursive unknown-group parsing or message copies.
    private inline fun fields(repeated: Int = 0, handle: (Int) -> Unit) {
        var seen = 0
        while (!input.isAtEnd) {
            require(--fieldsLeft >= 0) { "OTA 清单字段过多" }
            val tag = input.readTag()
            val wire = WireFormat.getTagWireType(tag)
            require(wire != WireFormat.WIRETYPE_START_GROUP && wire != WireFormat.WIRETYPE_END_GROUP) {
                "OTA 清单不支持分组字段"
            }
            val number = WireFormat.getTagFieldNumber(tag)
            if (number in 1..20) {
                val mask = 1 shl number
                require((seen and mask) == 0 || (repeated and mask) != 0) { "OTA 清单字段重复" }
                seen = seen or mask
            }
            handle(number)
        }
    }

    private inline fun message(read: () -> Unit) {
        val previous = input.pushLimit(length())
        read()
        require(input.bytesUntilLimit == 0) { "OTA 清单子项被截断" }
        input.popLimit(previous)
    }

    private fun integer(): Long {
        requireWire(WireFormat.WIRETYPE_VARINT)
        return input.readUInt64().also { require(it >= 0) { "OTA 数值越界" } }
    }

    private fun length(): Int {
        requireWire(WireFormat.WIRETYPE_LENGTH_DELIMITED)
        val bytes = input.readUInt64()
        require(bytes >= 0 && bytes <= input.bytesUntilLimit.toLong()) { "OTA 清单字段长度越界" }
        return bytes.toInt()
    }

    private fun skip() {
        require(input.skipField(input.lastTag)) { "OTA 清单字段异常" }
    }

    private fun requireWire(type: Int) {
        require(WireFormat.getTagWireType(input.lastTag) == type) { "OTA 字段类型不符" }
    }
}
