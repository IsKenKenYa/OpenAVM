package org.openavm.userspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PostApexEvidenceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun requiresPostFsConfigAndMatchingSecureChildrenWithZeroExit() {
        val names = listOf("derive_sdk", "derive_classpath", "art_boot")
        val trace = "OPENAVM_POLICY pid=12 version=33 generation=1\n" + names.mapIndexed { i, name ->
            "OPENAVM_EXEC pid=${i + 20} context=u:r:$name:s0 secure=1"
        }.joinToString("\n")
        val log = "<6>init: Command 'perform_apex_config' action=post-fs-data " +
            "(/system/etc/init/hw/init.rc:1002) took 471ms and succeeded\n" + names.mapIndexed { i, name ->
                "<6>init: ... started service '$name' has pid ${i + 20}\n" +
                    "<6>init: Service '$name' (pid ${i + 20}) exited with status 0 waiting took 0.09 seconds"
            }.joinToString("\n")
        assertTrue(postApexToolsCompleted(trace, log))
        for (bad in listOf(trace.replace("pid=21", "pid=12"), trace.replace("secure=1", "secure=0"),
            trace.substringBeforeLast("\n"), "$trace\n$TRUNCATED_EVIDENCE",
        )) assertFalse(postApexToolsCompleted(bad, log))
        for (bad in listOf(log.replace("pid 20", "pid 29"), log.replace("status 0", "status 1"),
            log.replace("post-fs-data", "early-init"), log.substringBeforeLast("\n"), "$log\n$log",
        )) assertFalse(postApexToolsCompleted(trace, bad))
    }

    @Test
    fun readsOnlyFourBoundedClasspathExportsAndNeverFollowsExportedPaths() {
        val file = File(temp.newFolder("data", "system", "environ"), "classpath")
        val exports = """
            export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar
            export DEX2OATBOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar
            export SYSTEMSERVERCLASSPATH /system/framework/services.jar
            export STANDALONE_SYSTEMSERVER_JARS /apex/com.android.bt/javalib/service-bluetooth.jar
        """.trimIndent()
        file.writeText("$exports\n")
        assertEquals(listOf(2, 1, 1, 1), guestClasspathCounts(temp.root))
        for (bad in listOf(exports.substringBeforeLast("\n"), exports.replace("services.jar", "../services.jar"),
            exports.replace("services.jar", "services.jar:/system/framework/services.jar"),
            exports.replace("SYSTEMSERVERCLASSPATH", "BOOTCLASSPATH"), "X".repeat(65537),
        )) {
            file.writeText(bad)
            assertNull(guestClasspathCounts(temp.root))
        }
    }
}
