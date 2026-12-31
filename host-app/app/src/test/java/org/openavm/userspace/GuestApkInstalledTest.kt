// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestApkInstalledTest {
    @get:Rule val folder = TemporaryFolder()
    private val rw get() = folder.root.canonicalFile.resolve("rw")
    private val root get() = rw.resolve("data")
    private val name = "org.openavm.guestnotes"
    private val system get() = root.resolve("system")
    private val list get() = system.resolve("packages.list")
    private val app get() = root.resolve("app")
    private val group get() = app.resolve("~~ab-c_d==")
    private val install get() = group.resolve("$name-a_Qx==")
    private val base get() = install.resolve("base.apk")
    private val bytes = ByteArray(65539) { it.toByte() }
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private val entry = "$name 10170 0 /data/user/0/$name default:targetSdkVersion=37 none\n"

    @Before
    fun setUp() {
        Files.createDirectories(system.toPath())
        list.writeText("android 1000 0 /data/system\n$entry")
        Files.createDirectories(install.toPath())
        base.writeBytes(bytes)
    }

    private fun verify(
        data: File = root,
        pkg: String = name,
        size: Long = bytes.size.toLong(),
        hash: String = digest,
    ) = verifyGuestApkInstalled(data, pkg, size, hash)

    @Test
    fun versionRequiresTheSameRegisteredPackageInTheSelectedSlot() {
        assertEquals(6L, installedGuestVersion(root, name) { file ->
            assertEquals(base, file)
            name to 6L
        })
        assertNull(installedGuestVersion(root, name) { "org.example.other" to 7L })
        assertNull(installedGuestVersion(root, name) { name to -1L })
        assertNull(installedGuestVersion(root, name) { null })
        assertNull(installedGuestVersion(rw.resolve("other"), name) { error("wrong slot") })
        list.writeText(entry.repeat(2))
        assertNull(installedGuestVersion(root, name) { error("ambiguous registration") })
    }

    @Test
    fun changedOrUnboundedInstalledApksDoNotSupplyAVersion() {
        assertNull(installedGuestVersion(root, name) { file ->
            file.writeBytes(bytes.copyOf(32))
            name to 7L
        })
        RandomAccessFile(base, "rw").use { it.setLength(APK_LIMIT) }
        assertEquals(7L, installedGuestVersion(root, name) { name to 7L })
        RandomAccessFile(base, "rw").use { it.setLength(APK_LIMIT + 1L) }
        assertNull(installedGuestVersion(root, name) { error("oversized archive") })
    }

    @Test
    fun confirmsRegisteredBytesAcrossMultipleReadsWithoutChangingThem() {
        val original = list.readBytes()
        assertTrue(verify())
        assertTrue(verify(hash = digest.uppercase()))
        assertArrayEquals(bytes, base.readBytes())
        assertArrayEquals(original, list.readBytes())
    }

    @Test
    fun requiresOneExactFirstColumnAndACompleteRecord() {
        for (bad in listOf(
            "", "android 1000 0 $name\n", "$name.extra 10170 0 /data/user/0/$name\n",
            " $entry", entry.repeat(2), entry.dropLast(1), "$name\n", "$name invalid\n", "$entry\u0000\n",
            "android 1000 0 /data/system\r$entry", "$name +10170 0\n",
        )) {
            list.writeText(bad)
            assertFalse(verify())
        }
        Files.delete(list.toPath())
        assertFalse(verify())
    }

    @Test
    fun rejectsOversizedAndNonRegularLists() {
        RandomAccessFile(list, "rw").use { it.setLength(2 * 1024 * 1024L + 1) }
        assertFalse(verify())
        Files.delete(list.toPath())
        Files.createDirectory(list.toPath())
        assertFalse(verify())
    }

    @Test
    fun rejectsDifferentBytesEvenWhenTheSizeMatches() {
        assertFalse(verify(size = bytes.size + 1L))
        assertFalse(verify(hash = "0".repeat(64)))
        base.writeBytes(bytes.copyOf().apply { this[lastIndex] = 42 })
        assertFalse(verify())
        Files.delete(base.toPath())
        assertFalse(verify())
        Files.createDirectory(base.toPath())
        assertFalse(verify())
    }

    @Test
    fun rejectsWrongDirectoryAndAmbiguousVersions() {
        val other = app.resolve("~~other==")
        Files.createDirectories(other.toPath())
        Files.move(install.toPath(), other.resolve("$name.extra-a").toPath())
        assertFalse(verify())
        Files.createDirectories(install.toPath())
        base.writeBytes(bytes)
        assertTrue(verify())
        Files.move(other.resolve("$name.extra-a").toPath(), other.resolve("$name-b").toPath())
        assertFalse(verify())
        assertNull(installedGuestVersion(root, name) { error("ambiguous installation") })
    }

    @Test
    fun rejectsTraversalAndInvalidArguments() {
        for (pkg in listOf("", "..", "../$name", "org..foo", "org.foo/../$name", "a.\u0000x", "a." + "b".repeat(222))) {
            assertFalse(verify(pkg = pkg))
        }
        assertFalse(verify(data = File("rw/data")))
        assertFalse(verify(data = root.resolve("../data")))
        assertFalse(verify(data = root.resolve("bad\u0000path")))
        for (size in listOf(-1L, 0L, APK_LIMIT + 1, Long.MAX_VALUE)) assertFalse(verify(size = size))
        for (hash in listOf("", digest.dropLast(1), digest + "0", "g".repeat(64))) assertFalse(verify(hash = hash))
    }

    @Test
    fun refusesSymlinksAtEveryDirectoryAndFile() {
        for (file in listOf(rw, root, system, list, app, group, install, base)) {
            val path = file.toPath()
            val target = Files.move(path, folder.root.canonicalFile.resolve("target").toPath())
            try {
                try {
                    Files.createSymbolicLink(path, target)
                } catch (error: FileSystemException) {
                    if (File.separatorChar == '\\') println("Skipping symlink checks on Windows: " + error.reason)
                    assumeTrue("Windows 当前账户无法创建符号链接", File.separatorChar == '/')
                    throw error
                }
                assertFalse(file.name, verify())
                assertNull(installedGuestVersion(root, name) { error("symlink") })
            } finally {
                Files.deleteIfExists(path)
                Files.move(target, path)
            }
        }
    }
}
