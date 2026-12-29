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

    @Test fun compilerChecksNeverallowAndRejectsWrongDigestEvenAtExpectedSize() {
        val guest = folder.newFolder().canonicalFile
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

    @Test fun cancellationOnlyRemovesThePrivateCompilerOutput() {
        val guest = folder.newFolder().canonicalFile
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
        val guest = folder.newFolder().canonicalFile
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
        val guest = folder.newFolder().canonicalFile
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
