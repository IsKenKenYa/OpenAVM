// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativePolicyTest {
    @get:Rule val folder = TemporaryFolder()

    private fun guest(name: String = "appos-guest") =
        folder.newFolder().canonicalFile.resolve("no_backup/$name").apply { assertTrue(mkdirs()) }

    @Test fun compilerChecksNeverallowAndRejectsWrongDigestEvenAtExpectedSize() {
        val guest = guest()
        val data = guest.resolve("rw/data")
        assertTrue(data.mkdirs())
        val paths = mutableSetOf<String>()
        repeat(2) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    NativePolicy.prepare(guest) { args ->
                        assertEquals(listOf("@image", "/system/bin/secilc"), args.take(2))
                        assertFalse("-N" in args)
                        assertEquals("33", args[args.indexOf("-c") + 1])
                        assertEquals(listOf(
                            "/system/etc/selinux/plat_sepolicy.cil",
                            "/system/etc/selinux/mapping/202604.cil",
                            "/system_ext/etc/selinux/system_ext_sepolicy.cil",
                            "/system_ext/etc/selinux/mapping/202604.cil",
                            "/product/etc/selinux/product_sepolicy.cil",
                            "/product/etc/selinux/mapping/202604.cil",
                            "/vendor/etc/selinux/plat_pub_versioned.cil",
                            "/vendor/etc/selinux/vendor_sepolicy.cil",
                            "/system/etc/selinux/plat_sepolicy_genfs_202604.cil",
                        ), args.filter { it.endsWith(".cil") })
                        val out = args[args.indexOf("-o") + 1]
                        assertTrue(out.matches(Regex("/data/openavm-[a-zA-Z0-9_-]+[.]policy")))
                        assertTrue(paths.add(out))
                        val file = data.resolve(out.removePrefix("/data/"))
                        assertTrue(file.isFile)
                        file.writeBytes(ByteArray(889_797))
                    }
                }
            }
            assertTrue(data.listFiles()!!.isEmpty())
            assertFalse(guest.resolve("rw/openavm-v33.policy").exists())
        }
        assertEquals(2, paths.size)
    }

    @Test fun onlyTheDedicatedFrameworkDirectoryUsesTheCp2aPin() {
        for (name in listOf("appos-guest", "appos-ota", "appos-framework")) {
            val guest = guest(name)
            val data = guest.resolve("rw/data")
            assertTrue(data.mkdirs())
            val framework = name == "appos-framework"
            val cache = guest.resolve(if (framework) "rw/openavm-v33-c6c87777.policy" else "rw/openavm-v33.policy")
            val expected = if (framework) 1_173_233 else 889_797
            for (size in listOf(889_797, 1_172_152, 1_173_233)) {
                cache.writeBytes(ByteArray(size))
                val failure = assertThrows(IllegalStateException::class.java) {
                    runBlocking { NativePolicy.prepare(guest) { throw AssertionError("must not compile") } }
                }
                assertEquals(
                    if (size == expected) "原生 Guest 策略摘要不符" else "原生 Guest 策略文件类型或长度不符",
                    failure.message,
                )
                assertEquals(size.toLong(), cache.length())
            }
        }
    }

    @Test fun frameworkCompilationUsesTheVirtualVendorAndRejectsACrossedOutput() {
        val guest = guest("appos-framework")
        val data = guest.resolve("rw/data")
        assertTrue(data.mkdirs())
        val old = guest.resolve("rw/openavm-v33.policy")
        old.writeText("previous")
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                NativePolicy.prepare(guest) { args ->
                    assertFalse("-N" in args)
                    assertEquals(listOf(
                        "/vendor/etc/selinux/plat_pub_versioned.cil",
                        "/vendor/etc/selinux/vendor_sepolicy.cil",
                    ), args.filter { it.startsWith("/vendor/") })
                    assertTrue(args.none { it.startsWith("/odm/") || it.startsWith("/mi_ext/") })
                    val out = args[args.indexOf("-o") + 1]
                    data.resolve(out.removePrefix("/data/")).writeBytes(ByteArray(889_797))
                }
            }
        }
        assertEquals("原生 Guest 策略文件类型或长度不符", failure.message)
        assertTrue(data.listFiles()!!.isEmpty())
        assertEquals("previous", old.readText())
        assertFalse(guest.resolve("rw/openavm-v33-c6c87777.policy").exists())
    }

    @Test fun refusesUnknownAndMisplacedGuestsBeforeCompilation() {
        val misplaced = folder.newFolder().canonicalFile.resolve("files/appos-framework")
        for (guest in listOf(guest("appos-framework-old"), misplaced)) {
            assertTrue(guest.resolve("rw/data").mkdirs())
            assertThrows(IllegalStateException::class.java) {
                runBlocking { NativePolicy.prepare(guest) { throw AssertionError("must not compile") } }
            }
        }
    }

    @Test fun cancellationOnlyRemovesThePrivateCompilerOutput() {
        val guest = guest()
        val data = guest.resolve("rw/data")
        assertTrue(data.mkdirs())
        val other = data.resolve("openavm-other.policy").apply { writeText("keep") }
        assertThrows(CancellationException::class.java) {
            runBlocking { NativePolicy.prepare(guest) { throw CancellationException() } }
        }
        assertEquals(listOf(other), data.listFiles()!!.toList())
        assertEquals("keep", other.readText())
        assertFalse(guest.resolve("rw/openavm-v33.policy").exists())
    }

    @Test fun invalidCacheIsNeverReplacedOrCompiledOver() {
        val guest = guest()
        assertTrue(guest.resolve("rw/data").mkdirs())
        val cache = guest.resolve("rw/openavm-v33.policy")
        for (bytes in listOf(ByteArray(7), ByteArray(889_797))) {
            cache.writeBytes(bytes)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { NativePolicy.prepare(guest) { throw AssertionError("must not compile") } }
            }
            assertTrue(cache.readBytes().contentEquals(bytes))
        }
    }

    @Test fun refusesASymlinkToAnotherGuestDataTree() {
        val guest = guest()
        val other = folder.newFolder().canonicalFile
        assertTrue(guest.resolve("rw").mkdir())
        try {
            Files.createSymbolicLink(guest.resolve("rw/data").toPath(), other.toPath())
        } catch (e: IOException) {
            assumeNoException("symlinks unavailable", e)
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { NativePolicy.prepare(guest) { throw AssertionError("must not compile") } }
        }
        assertTrue(other.listFiles()!!.isEmpty())
    }
}
