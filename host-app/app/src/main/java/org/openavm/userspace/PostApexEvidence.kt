package org.openavm.userspace

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

private val postApexTools = listOf("derive_sdk", "derive_classpath", "art_boot")
private val postApexConfig = Regex(
    """<6>init: Command 'perform_apex_config' action=post-fs-data \(/system/etc/init/hw/init.rc:1002\) took \d+ms and succeeded""",
)

// A stopped oneshot may also have failed to exec. Require the same child in
// init's start and exit records and the interpreter's verified domain switch.
internal fun postApexToolsCompleted(trace: String, kernel: String): Boolean {
    if (TRUNCATED_EVIDENCE in trace) return false
    val init = apexInitPid(trace.lineSequence().filter { it.startsWith("OPENAVM_") }.toList()) ?: return false
    val records = execRecord.findAll(trace).filter { it.groupValues[2] in postApexTools }.toList()
    if (records.map { it.groupValues[2] } != postApexTools ||
        (records.map { it.groupValues[1] } + init).distinct().size != postApexTools.size + 1
    ) return false
    val lines = kernel.lines()
    var last = lines.indexOfFirst(postApexConfig::matches)
    if (last < 0) return false
    for (record in records) {
        val (pid, name) = record.destructured
        val start = "<6>init: ... started service '$name' has pid $pid"
        val exit = "<6>init: Service '$name' (pid $pid) exited with status 0 waiting took "
        val launched = lines.indexOf(start)
        val stopped = lines.indexOfFirst { it.startsWith(exit) }
        if (launched <= last || stopped <= launched || lines.lastIndexOf(start) != launched ||
            lines.count { it.startsWith("<6>init: Service '$name' ") } != 1
        ) return false
        last = stopped
    }
    return true
}

private val classpathKeys = listOf(
    "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "STANDALONE_SYSTEMSERVER_JARS",
)
private val jarPath = Regex("""/(?:system/framework|apex/com\.[a-z0-9_.]+/javalib)/[A-Za-z0-9_-][A-Za-z0-9_.-]*\.jar""")

/** Only validate exports from the pinned image. Do not load, open, or log any referenced JAR. */
internal fun guestClasspathCounts(root: File): List<Int>? {
    val content = try {
        var dir = root.toPath()
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return null
        for (child in listOf("data", "system", "environ")) {
            dir = dir.resolve(child)
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return null
        }
        val file = dir.resolve("classpath")
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(65537) }
    } catch (_: IOException) {
        return null
    }
    if (content.size !in 1..65536) return null
    val lines = content.toString(Charsets.UTF_8).removeSuffix("\n").split('\n')
    if (lines.size != classpathKeys.size) return null
    return classpathKeys.map { key ->
        val prefix = "export $key "
        val entries = lines.singleOrNull { it.startsWith(prefix) }?.removePrefix(prefix)?.split(':') ?: return null
        if (entries.distinct().size != entries.size || entries.any { !jarPath.matches(it) }) return null
        entries.size
    }
}
