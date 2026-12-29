package org.openavm.userspace

import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestApexMountTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root.canonicalFile
    private val uid = 10140
    private val session = "arm64chroot-tmpfs.$uid.418690535"
    private val fileName = "apex-info-list.xml"
    private val trace = """
        OPENAVM_POLICY pid=22429 version=33 generation=1
        OPENAVM_APEX pid=22435 mode=bootstrap check=0 ns=1
        OPENAVM_APEX pid=22435 mode=bootstrap claimed=1
        OPENAVM_EXEC pid=22435 context=u:r:apexd:s0 secure=1
        OPENAVM_APEX pid=22520 mode=daemon check=0 ns=96331821481985
        OPENAVM_APEX pid=22520 mode=daemon claimed=1
        OPENAVM_EXEC pid=22520 context=u:r:apexd:s0 secure=1
    """.trimIndent() + "\n"
    private val catalog by lazy { parseApexCatalog(File("src/debug/assets/probes/apex-packages.tsv").readLines()) }
    private val bootstrap = setOf("com.android.virt", "com.android.tzdata", "com.android.runtime", "com.android.i18n")

    private fun manifest(names: Collection<String> = catalog.keys) = buildString {
        appendLine("""<?xml version="1.0" encoding="utf-8"?>""")
        appendLine("<apex-info-list>")
        for (name in names) {
            val spec = catalog.getValue(name)
            val path = spec.path(name)
            appendLine("""<apex-info moduleName="$name" modulePath="$path" preinstalledModulePath="$path" """ +
                """versionCode="${spec.version}" isFactory="true" isActive="true" partition="${spec.partition}">""")
            appendLine("</apex-info>")
        }
        appendLine("</apex-info-list>")
    }

    private fun write(path: String = "$session/22429.0", text: String = manifest()): File =
        Files.createDirectories(root.resolve(path).toPath()).resolve(fileName).toFile().apply { writeText(text) }

    private fun verify(log: String = trace) = verifiedApexManifest(root, log, uid, catalog)

    @Test
    fun onlyReturnsTheFullDefaultListAndAllowsTheSeparateBootstrapList() {
        val expected = write()
        assertEquals(expected, verify())
        val early = write("$session/22429.1", manifest(bootstrap))
        Files.createDirectories(root.resolve("$session/22429.2/bootstrap").toPath())
        assertEquals(expected, verify())
        assertEquals(manifest(), expected.readText())
        early.writeText(manifest())
        assertNull(verify())
        early.writeText(manifest(bootstrap))
        write("$session/22429.2")
        assertNull(verify())
    }

    @Test
    fun requiresOneSessionForTheSameUidAndExecutedDaemonAfterThePolicy() {
        write()
        assertNull(verifiedApexManifest(root, trace, 0, catalog))
        assertNull(verifiedApexManifest(root, trace, uid + 1, catalog))
        assertNull(verifiedApexManifest(root, trace, uid, catalog - "com.android.virt"))
        for (bad in listOf(
            "", trace.repeat(2), trace + TRUNCATED_EVIDENCE, trace.replace("22429", "22428"),
            trace.replace("version=33", "version=32"), trace.replace("22520", "22429"),
            trace.replace("daemon check=0", "daemon check=-1"), trace.replace("daemon claimed=1", "daemon claimed=0"),
            trace.replace("secure=1", "secure=0"), trace.replace("mode=daemon", "mode=bootstrap"),
            trace.substringAfter('\n') + trace.substringBefore('\n'),
        )) assertNull(verify(bad))
        write("arm64chroot-tmpfs.$uid.777/22429.0")
        assertNull(verify())
    }

    @Test
    fun rejectsFallbackAndInvalidSessionOrMountNames() {
        for (path in listOf(
            "apex", "openavm-bootstrap-apex", "$session/224290.0", "$session/22429.00",
            "$session/22429.1", "$session/22429.2/default", "${session}x/22429.0",
            "arm64chroot-tmpfs.$uid.4294967296/22429.0",
        )) write(path)
        assertNull(verify())
    }

    @Test
    fun rejectsIncompleteDuplicateInactiveMalformedAndOversizedLists() {
        val file = write()
        val valid = manifest()
        for (bad in listOf(
            "", manifest(bootstrap), manifest(catalog.keys.drop(1)),
            manifest(catalog.keys.drop(1) + catalog.keys.last()),
            valid.replaceFirst("isActive=\"true\"", "isActive=\"false\""),
            valid.replaceFirst("versionCode=\"374399999\"", "versionCode=\"1\""),
            valid.replaceFirst("/system_ext/", "/system/"), valid.replaceFirst("SYSTEM_EXT", "SYSTEM"),
            valid.replaceFirst("isFactory=\"true\"", "isFactory=\"false\""),
            "<!DOCTYPE apex-info-list>$valid", valid.dropLast(4), valid.padEnd(16385),
        )) {
            file.writeText(bad)
            assertNull(verify())
        }
        Files.delete(file.toPath())
        Files.createDirectory(file.toPath())
        assertNull(verify())
    }

    @Test
    fun neverFollowsSymlinksAtRootSessionMountOrList() {
        val other = folder.newFolder("other").toPath()
        val source = Files.createDirectories(other.resolve("$session/22429.0")).resolve(fileName)
        Files.write(source, manifest().toByteArray())
        val alias = root.resolve("alias").toPath()
        try {
            Files.createSymbolicLink(alias, other)
        } catch (error: FileSystemException) {
            assumeTrue("当前 Windows 账户无法创建符号链接，${error.reason}", File.separatorChar == '/')
            throw error
        }
        assertNull(verifiedApexManifest(alias.toFile(), trace, uid, catalog))
        Files.delete(alias)
        val group = root.resolve(session).toPath()
        val mount = group.resolve("22429.0")
        for (path in listOf(group, mount, mount.resolve(fileName))) {
            Files.createDirectories(path.parent)
            Files.createSymbolicLink(path, other.resolve(root.toPath().relativize(path)))
            assertNull(verify())
            Files.delete(path)
        }
    }

    @Test
    fun onlyStandaloneToolsReceiveTheVerifiedListAndAllReadOnlyMounts() {
        assertNull(GuestActivatedApex.fromInit(root, trace, uid, catalog))
        val sourceList = write()
        val activated = requireNotNull(GuestActivatedApex.fromInit(root, trace, uid, catalog))
        val list = root.resolve("openavm-active-apex.xml")
        assertTrue(list.readBytes().contentEquals(sourceList.readBytes()))
        Files.delete(sourceList.toPath())
        assertThrows(IllegalStateException::class.java) { activated.arguments(folder.newFolder("other"), GuestTask.ART_VERSION) }
        val expected = mutableSetOf("${list.path}:/apex/apex-info-list.xml:ro")
        for ((name, spec) in catalog) {
            val source = if (name == "com.android.runtime") "content" else name
            val tree = Files.createDirectories(root.resolve("openavm-runtime-payload/$source").toPath())
            expected.add("$tree:/apex/$name:ro")
            expected.add("$tree:/apex/$name@${spec.version}:ro")
        }
        for (task in GuestTask.entries) {
            if (task != GuestTask.LINKERCONFIG && task != GuestTask.ART_VERSION) {
                assertThrows(IllegalArgumentException::class.java) { activated.arguments(root, task) }
                continue
            }
            val mounts = activated.arguments(root, task)
            assertEquals(178, mounts.size)
            assertTrue(mounts.chunked(2).all { it[0] == "--bind" })
            val args = guestArguments(root, task, mounts = mounts)
            val bindings = args.windowed(2).filter { it.first() == "--bind" }.map { it.last() }
            assertEquals(89, bindings.size)
            assertEquals(expected, bindings.toSet())
        }
        Files.delete(root.resolve("openavm-runtime-payload/com.android.virt").toPath())
        assertThrows(IllegalStateException::class.java) { activated.arguments(root, GuestTask.ART_VERSION) }
        Files.createDirectory(root.resolve("openavm-runtime-payload/com.android.virt").toPath())
        assertTrue(list.setWritable(true))
        list.appendText(" ")
        assertThrows(IllegalStateException::class.java) { activated.arguments(root, GuestTask.ART_VERSION) }
        Files.delete(list.toPath())
        assertThrows(IllegalStateException::class.java) { activated.arguments(root, GuestTask.LINKERCONFIG) }
    }
}
