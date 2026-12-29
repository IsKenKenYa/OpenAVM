package org.openavm.userspace

import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestKeyMintStageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun serviceIsOneShotAndSeparateFromKeystore() {
        assertEquals(listOf(
            "service openavm-keymint /system/bin/openavm-keymint --serve",
            "class early_hal", "user nobody", "group nobody", "disabled", "oneshot",
            "on early-fs", "start openavm-keymint",
        ), KEYMINT_RC.lines().map { it.trim() }.filter { it.isNotEmpty() })
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(KEYMINT_MANIFEST.byteInputStream()).documentElement
        assertEquals("framework", manifest.getAttribute("type"))
        assertEquals(1, manifest.getElementsByTagName("hal").length)
        for ((key, value) in mapOf("name" to "android.hardware.security.keymint",
            "version" to "5", "fqname" to "IKeyMintDevice/default")) {
            val elements = manifest.getElementsByTagName(key)
            assertEquals(1, elements.length)
            assertEquals(value, elements.item(0).textContent)
        }
    }

    @Test
    fun rejectsMissingOrReusedServicePaths() {
        val root = temp.root.canonicalFile
        assertThrows(IllegalStateException::class.java) { checkedKeyMintDestinations(root) }
        for (name in listOf("system/bin", "system/etc/init", "system/etc/vintf/manifest")) {
            Files.createDirectories(root.resolve(name).toPath())
        }
        val files = checkedKeyMintDestinations(root)
        assertEquals(3, files.size)
        for (file in files) {
            assertTrue(file.toPath().startsWith(root.resolve("system").toPath()))
            Files.createFile(file.toPath())
            assertThrows(IllegalStateException::class.java) { checkedKeyMintDestinations(root) }
            Files.delete(file.toPath())
        }
    }
}
