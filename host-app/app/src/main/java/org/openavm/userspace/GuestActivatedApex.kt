package org.openavm.userspace

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW

/** Reopen the actual init-produced list for standalone tools after the original mounts are gone. */
internal class GuestActivatedApex private constructor(
    private val list: File, private val original: ByteArray, private val packages: Map<String, ApexPackage>,
) {
    companion object {
        fun fromInit(root: File, trace: String, uid: Int, catalog: Map<String, ApexPackage>): GuestActivatedApex? =
            verifiedApexManifest(root, trace, uid, catalog)?.let { manifest ->
                // Starting any other runner may sweep the stopped init's tmpfs session.
                // Snapshot only verified bytes in a new file owned by this run.
                val bytes = Files.newInputStream(manifest.toPath(), NOFOLLOW_LINKS).use { it.readNBytes(16385) }
                if (bytes.size > 16384 || !activeRuntimeManifest(bytes.toString(Charsets.UTF_8), catalog, true)) return null
                val copy = root.resolve("openavm-active-apex.xml")
                Files.write(copy.toPath(), bytes, CREATE_NEW)
                check(copy.setReadOnly()) { "无法保护 APEX 清单副本" }
                GuestActivatedApex(copy, bytes, catalog)
            }
    }

    fun arguments(root: File, task: GuestTask): List<String> {
        require(task == GuestTask.LINKERCONFIG || task == GuestTask.ART_VERSION)
        return verifiedMounts(root)
    }

    fun vulkanArguments(root: File): List<String> = listOf("--no-dev", "--no-proc", "--fake-id=0:0") +
        verifiedMounts(root) + listOf(
            // init's generated sphal namespace is gone. Only this standalone
            // diagnostic looks in the private Guest HAL directory explicitly.
            "-E", "ANDROID_ROOT=/system", "-E", "LD_LIBRARY_PATH=/system/lib64:/vendor/lib64/hw",
            root.path, "/$VULKAN_ASSET",
        )

    fun grallocArguments(root: File): List<String> = listOf("--no-dev", "--no-proc", "--fake-id=0:0") +
        verifiedMounts(root) + listOf(
            "-E", "ANDROID_ROOT=/system", "-E", "LD_LIBRARY_PATH=/system/lib64:/openavm-minigbm/lib64",
            root.path, "/$GRALLOC_ASSET",
        )

    fun allocatorLinkArguments(root: File): List<String> = listOf("--no-dev", "--no-proc", "--fake-id=1000:1000") +
        verifiedMounts(root) + listOf(
            "-E", "ANDROID_ROOT=/system",
            "-E", "LD_LIBRARY_PATH=/system/lib64:/openavm-minigbm/lib64:/$ALLOCATOR_DIR",
            root.path, "/system/bin/linker64", "--list", "/$ALLOCATOR_DIR/$ALLOCATOR_SERVICE",
        )

    private fun verifiedMounts(root: File): List<String> = buildList {
        check(list.parentFile == root && list.canonicalFile == list &&
            Files.isRegularFile(list.toPath(), NOFOLLOW_LINKS) &&
            Files.newInputStream(list.toPath(), NOFOLLOW_LINKS).use {
                original.contentEquals(it.readNBytes(original.size + 1))
            }) { "默认 APEX 清单失效" }
        addAll(listOf("--bind", "${list.path}:/apex/apex-info-list.xml:ro"))
        for ((name, spec) in packages) {
            val source = if (name == "com.android.runtime") "content" else name
            val tree = File(root, "openavm-runtime-payload/$source")
            check(tree.canonicalFile == tree && Files.isDirectory(tree.toPath(), NOFOLLOW_LINKS)) { "APEX 目录失效 $name" }
            addAll(listOf("--bind", "${tree.path}:/apex/$name:ro"))
            addAll(listOf("--bind", "${tree.path}:/apex/$name@${spec.version}:ro"))
        }
    }
}
