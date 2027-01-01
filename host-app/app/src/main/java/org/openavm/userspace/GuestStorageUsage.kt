// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.openavm.storage.ImageSlot

internal enum class GuestArea(val label: String) {
    IMAGE("已导入的系统镜像"),
    STORE("原生引擎系统副本"),
    DATA("应用与用户数据"),
    STATE("其他可写数据"),
    CACHE("引擎缓存与临时文件"),
    OTA_IMAGES("卡刷包已提取分区"),
    OTA_INSTANCE("卡刷包独立实例"),
}

// Account for sparse files by their allocated 512-byte blocks. Attribute a
// multiply linked inode to the first selected area that references it.
private fun allocatedBytes(): (Path) -> Long {
    val shared = HashSet<Pair<Long, Long>>()
    return { path ->
        val stat = Os.lstat(path.toString())
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_blocks < 0) throw IOException("Storage changed")
        if (stat.st_nlink > 1 && !shared.add(stat.st_dev to stat.st_ino)) 0L
        else Math.multiplyExact(stat.st_blocks, 512L)
    }
}

/** Off main, while the Guest is stopped. No FOLLOW_LINKS, including at
 * intermediate paths. A failed or bounded scan never returns a partial total. */
internal suspend fun measureGuestStorage(
    root: Path,
    limit: Int = 250_000,
    size: (Path) -> Long = allocatedBytes(),
): Map<GuestArea, Long> {
    val context = currentCoroutineContext()
    val sizes = GuestArea.entries.associateWith { 0L }.toMutableMap()
    val images = root.resolve("files/images")
    val image = images.resolve(ImageSlot.SYSTEM_GSI.fileName)
    val cache = root.resolve("cache")
    val guest = root.resolve("no_backup/appos-guest")
    val slots = listOf(false, true)
    val ready = slots.map { root.resolve(AppOsSource.Ota.imageRoot(it)) }
    val guests = slots.map { root.resolve(AppOsSource.Ota.guestRoot(it)) }
    val parents = setOf(root, images.parent, images, cache, guest.parent, guest) +
        ready + ready.map { it.parent } + guests
    val otaTrees = guests.flatMap { listOf(it.resolve("store-1"), it.resolve("rw"), it.resolve("tmpfs")) }
    val otaPointers = guests.map { it.resolve("store.current") }
    val store = guest.resolve("store-1")
    val pointer = guest.resolve("store.current")
    val rw = guest.resolve("rw")
    val data = rw.resolve("data")
    val tmpfs = guest.resolve("tmpfs")
    val log = cache.resolve("appos.log")
    fun Path.area(): GuestArea? = when {
        this == image -> GuestArea.IMAGE
        startsWith(store) || this == pointer -> GuestArea.STORE
        startsWith(data) -> GuestArea.DATA
        startsWith(rw) -> GuestArea.STATE
        startsWith(tmpfs) || this == log -> GuestArea.CACHE
        startsWith(cache) && nameCount > cache.nameCount &&
            getName(cache.nameCount).toString().startsWith("openavm-") -> GuestArea.CACHE
        // Removing the extracted partitions leaves the independent instance intact.
        this in otaPointers || otaTrees.any { startsWith(it) } ->
            GuestArea.OTA_INSTANCE
        parent in ready && fileName.toString().endsWith(".img") -> GuestArea.OTA_IMAGES
        else -> null
    }
    var remaining = limit
    fun visit() {
        context.ensureActive()
        if (remaining-- <= 0) throw IOException("Storage scan exceeded entry limit")
    }
    Files.walkFileTree(root, emptySet(), 80, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            visit()
            return if (dir in parents || dir.area() != null) {
                FileVisitResult.CONTINUE
            } else FileVisitResult.SKIP_SUBTREE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            visit()
            if (file == root || attrs.isDirectory) throw IOException("Invalid storage tree")
            if (attrs.isRegularFile) {
                val area = file.area() ?: return FileVisitResult.CONTINUE
                val bytes = size(file)
                if (bytes < 0) throw IOException("Invalid file size")
                sizes[area] = Math.addExact(sizes.getValue(area), bytes)
            }
            return FileVisitResult.CONTINUE
        }
    })
    context.ensureActive()
    // The UI also shows the sum of all categories.
    sizes.values.fold(0L, Math::addExact)
    return sizes
}
