package org.openavm.userspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestApexTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun requiresOneSuccessfulMountOfTheExpectedLoopRange() {
        val configure = "OPENAVM_LOOP pid=12 device=0 cmd=4c0a result=0"
        val mount = "OPENAVM_LOOP pid=12 device=0 offset=16384 size=13328384 mount=0"
        val trace = "$configure\n$mount\n"
        val result = GuestOutput(0, "", false, trace)
        val kernel = "<6>apexd-bootstrap: Found bootstrap APEX /system/apex/com.android.runtime.apex\n" +
            "<6>apexd-bootstrap: Activated 1 packages. duration=4ms\n"
        assertTrue(runtimeMounted(result, kernel))
        assertFalse(runtimeMounted(result.copy(timedOut = true), kernel))
        assertFalse(runtimeMounted(result.copy(exitCode = 1), kernel))
        assertFalse(runtimeMounted(result, kernel.replace("1 packages", "0 packages")))
        assertFalse(runtimeMounted(result, kernel + "Failed to activate packages"))
        for (bad in listOf(
            "$mount\n$configure", trace + mount, trace.replaceFirst("pid=12", "pid=13"),
            trace.replaceFirst("device=0", "device=1"), trace.replace("mount=0", "mount=-1"),
            trace.replace("16384", "0"), trace.replace("13328384", "4096"),
        )) assertFalse(runtimeMounted(result.copy(stderr = bad), kernel))
    }

    @Test
    fun capturesOnlySmallManifestsFromTheBootstrapDirectory() {
        val root = folder.root
        val dir = folder.newFolder("openavm-bootstrap-apex")
        val name = ".bootstrap-apex-info-list.xml"
        assertTrue(inspectBootstrap(root).log.contains("$name missing"))
        dir.resolve(name).writeText("<apex-info-list/>")
        assertTrue(inspectBootstrap(root).log.contains("<apex-info-list/>"))
        dir.resolve(name).writeText("a".repeat(16385))
        assertTrue(inspectBootstrap(root).log.contains("$name invalid size"))
    }

    @Test
    fun activationRequiresTheSingleExpectedPreinstalledPackageInThePublicList() {
        val dir = folder.newFolder("openavm-bootstrap-apex")
        val info = """<apex-info moduleName="com.android.runtime" modulePath="/system/apex/com.android.runtime.apex"
            preinstalledModulePath="/system/apex/com.android.runtime.apex" versionCode="1" isFactory="true"
            isActive="true" partition="SYSTEM"/>"""
        val xml = "<apex-info-list>$info</apex-info-list>"
        dir.resolve(".bootstrap-apex-info-list.xml").writeText(xml)
        assertFalse(inspectBootstrap(folder.root).activeRuntime)
        dir.resolve("apex-info-list.xml").writeText(xml)
        assertTrue(inspectBootstrap(folder.root).activeRuntime)
        for (bad in listOf(
            xml.replace("true", "false"), xml.replaceFirst("/system", "/data"),
            xml.replace("1", "2"), xml.replace(info, info + info), "<!DOCTYPE apex-info-list>$xml",
        )) assertFalse(activeRuntimeManifest(bad))
    }

    private val boot = linkedMapOf("runtime" to 13328384, "i18n" to 42274816, "tzdata" to 876544)
    private val five = boot + mapOf("sdkext" to 1228800, "art" to 46432256)
    private val six = five + ("os.statsd" to 3739648)
    private val policy = "OPENAVM_POLICY pid=20 version=33 generation=1\n"
    private val asset by lazy { File("src/debug/assets/probes/apex-packages.tsv").readLines() }

    @Test
    fun validatesDebugCatalogAndUsesTheOriginalApexInItsOwnPartition() {
        val catalog = parseApexCatalog(asset)
        assertEquals(44, catalog.size)
        assertEquals(6, catalog.values.count { it.partition == "SYSTEM_EXT" })
        assertEquals("/system_ext/apex/com.android.compos.apex", catalog.getValue("com.android.compos").path("com.android.compos"))
        assertEquals("/system/apex/com.android.art.apex", catalog.getValue("com.android.art").path("com.android.art"))
        for (bad in listOf(
            asset.drop(1), asset.drop(1) + asset[1],
            asset.map { it.replace("com.android.art\t374399999", "com.android.art\t1") },
            asset.map { it.replace("SYSTEM_EXT", "SYSTEM") },
            asset.map { it.replace("\t16384\t", "\t0\t") },
            asset.map { it.replace("\terofs\t", "\text4\t") },
            asset.map { it.replace("\tcapex", "\tzip") },
        )) assertThrows(IllegalArgumentException::class.java) { parseApexCatalog(bad) }
    }

    @Test
    fun manifestAllowsOnlyUniqueFactoryModulesFromThePinnedSet() {
        fun info(name: String): String {
            val version = if (name == "runtime" || name == "i18n") "1" else "374399999"
            val path = "/system/apex/com.android.$name.apex"
            return """<apex-info moduleName="com.android.$name" modulePath="$path" preinstalledModulePath="$path"
                versionCode="$version" isFactory="true" isActive="true" partition="SYSTEM"/>"""
        }
        val xml = six.keys.joinToString("", "<apex-info-list>", "</apex-info-list>") { info(it) }
        assertTrue(activeRuntimeManifest(xml))
        assertTrue(activeRuntimeManifest(xml.replace(info("art"), "")))
        for (bad in listOf(
            xml.replace(info("runtime"), ""), xml.replace(info("art"), info("unknown")),
            xml.replace(info("art"), info("runtime")), xml.replaceFirst("374399999", "1"),
            xml.replace(info("sdkext"), "<other>${info("sdkext")}</other>"),
        )) assertFalse(activeRuntimeManifest(bad))
    }

    private fun records(id: Int, selected: Map<String, Int>, mode: String) = buildString {
        appendLine("OPENAVM_APEX pid=$id mode=$mode check=0 ns=$id")
        appendLine("OPENAVM_APEX pid=$id mode=$mode claimed=1")
        appendLine("OPENAVM_EXEC pid=$id context=u:r:apexd:s0 secure=1")
        val sizes = selected.values.toList()
        for (i in sizes.indices) appendLine("OPENAVM_LOOP pid=$id device=$i cmd=4c0a result=0")
        for (i in sizes.indices.reversed()) {
            appendLine("OPENAVM_LOOP pid=$id device=$i offset=16384 size=${sizes[i]} mount=0")
        }
    }

    private val bootLog = """
        <6>init: ... started service 'apexd-bootstrap' has pid 28
        <6>apexd: Started. subcommand = --bootstrap
        <6>apexd-bootstrap: Found pre-installed APEX /system/apex/com.android.sdkext.apex
        <6>apexd-bootstrap: Found bootstrap APEX /system/apex/com.android.tzdata.apex
        <6>apexd-bootstrap: Found bootstrap APEX /system/apex/com.android.i18n.apex
        <6>apexd-bootstrap: Found bootstrap APEX /system/apex/com.android.runtime.apex
        <6>apexd-bootstrap: Activated 3 packages. duration=87ms
        <6>apexd-bootstrap: OnBootstrap done, duration=102
        <6>init: Service 'apexd-bootstrap' (pid 28) exited with status 0 waiting took 0.3 seconds
    """.trimIndent() + "\n"

    private val daemonLog = """
        <6>init: ... started service 'apexd' has pid 47
        <6>apexd: Started. subcommand = (null)
        <6>apexd: Found pre-installed APEX /system/apex/com.android.runtime.apex
        <6>apexd: Found pre-installed APEX /system/apex/com.android.i18n.apex
        <6>apexd: Found pre-installed APEX /system/apex/com.android.tzdata.apex
        <6>apexd: Found pre-installed APEX /system/apex/com.android.art.apex
        <6>apexd: Found pre-installed APEX /system/apex/com.android.sdkext.apex
        <6>apexd: Activated 5 packages. duration=92ms
        <6>apexd: OnStart done, duration=96
        <3>libbinder.AidlLazyServiceRegistrar: Failed to register service apexservice (Status(-129, EX_TRANSACTION_FAILED))
        <6>apexd: Marking APEXd as activated
        <6>init: Wait for property 'apexd.status=activated' took 5052ms
        <6>init: Service 'apexd' (pid 47) exited with status 1 oneshot service took 5.4 seconds in background
    """.trimIndent()

    private fun namedRecords(id: Int, selected: Map<String, ApexPackage>, mode: String) = buildString {
        append(records(id, emptyMap(), mode))
        selected.entries.forEachIndexed { index, (name, spec) ->
            val device = 87 - index
            appendLine("OPENAVM_LOOP pid=$id device=$device cmd=4c0a result=0")
            appendLine("OPENAVM_LOOP pid=$id device=$device offset=16384 size=${spec.size} mount=0 module=$name")
        }
    }

    private fun activationLog(selected: Map<String, ApexPackage>) = buildString {
        append(daemonLog.substringBefore("<6>apexd: Found"))
        for ((name, spec) in selected) appendLine("<6>apexd: Found pre-installed APEX ${spec.path(name)}")
        appendLine("<6>apexd: Activated ${selected.size} packages. duration=92ms")
        appendLine("<6>apexd: OnStart done, duration=96")
        appendLine("<6>apexd: Marking APEXd as activated")
        appendLine("<6>init: Wait for property 'apexd.status=activated' took 5052ms")
    }

    @Test
    fun requiresNamedMountsAndCorrectPartitionForEveryActivatedApex() {
        val catalog = parseApexCatalog(asset)
        val trace = policy + namedRecords(47, catalog, "daemon")
        val kernel = activationLog(catalog)
        val result = managedApexEvidence(trace, kernel, catalog)
        assertTrue(result.any { "激活 44 个" in it })
        assertTrue(result.any { "等待点" in it })
        fun reject(input: String = trace, log: String = kernel) {
            assertFalse(managedApexEvidence(input, log, catalog).any { "已挂载并激活" in it || "等待点" in it })
        }
        for (bad in listOf(
            trace.replace(" module=com.android.runtime", ""), trace.replace("module=com.android.virt", "module=com.android.art"),
            trace.replace("device=87", "device=88"), trace.replace("device=87", "device=86"),
            trace.replaceFirst("mount=0", "mount=-22"), trace.replaceFirst("cmd=4c0a result=0", "cmd=4c0a result=-1"),
            trace.replace("size=380928", "size=385024"), trace + TRUNCATED_EVIDENCE,
        )) reject(input = bad)
        for (bad in listOf(
            kernel.replace("/system_ext/", "/system/"), kernel.replace("art.apex", "art.capex"),
            kernel.replace("Activated 44", "Activated 43"), kernel.replace("OnStart", "OnBootstrap"),
            kernel.replace("com.android.virt", "com.android.art"),
        )) reject(log = bad)
        val failure = kernel.replace("<6>apexd: Activated", "<3>apexd: Failed to activate packages\n<6>apexd: Activated")
        reject(log = failure)
        assertTrue(managedApexEvidence(trace, failure, catalog).any { "Failed to activate" in it })
        reject(log = kernel + "<3>apexd: Failed to activate packages")
        val mountError = trace.replaceFirst("mount=0", "mount=-22")
        assertTrue(managedApexEvidence(mountError, kernel, catalog).any { "mount=-22" in it })
    }

    @Test
    fun sameSizeCannotSubstituteForTheNamedModule() {
        val original = parseApexCatalog(asset)
        val name = "com.android.profiling"
        val catalog = original + (name to original.getValue(name).copy(size = 380928))
        val trace = policy + namedRecords(47, catalog, "daemon")
        val kernel = activationLog(catalog)
        assertTrue(managedApexEvidence(trace, kernel, catalog).any { "激活 44 个" in it })
        val duplicate = trace.replace("module=$name", "module=com.android.crashrecovery")
        assertFalse(managedApexEvidence(duplicate, kernel, catalog).any { "激活 44 个" in it })
    }

    @Test
    fun reportsOnlyTheSubsetActuallyMountedEvenIfAllPackagesWereStaged() {
        val catalog = parseApexCatalog(asset)
        fun subset(selected: Map<String, Int>) = catalog.filterKeys { it.removePrefix("com.android.") in selected }
        val trace = policy + namedRecords(28, subset(boot), "bootstrap") + namedRecords(47, subset(six), "daemon")
        val result = managedApexEvidence(trace, bootLog + activationLog(subset(six)), catalog)
        assertTrue(result.any { "激活 3 个" in it })
        assertTrue(result.any { "激活 6 个" in it })
        assertFalse(result.any { "激活 44 个" in it })
    }

    @Test
    fun distinguishesStandaloneBootstrapFromManagedStagesAndDaemonExit() {
        val early = records(28, boot, "bootstrap")
        val trace = policy + early + records(47, five, "daemon")
        val kernel = bootLog + daemonLog
        val result = GuestOutput(0, "", false, early.substringAfter("secure=1\n"))
        assertTrue(runtimeMounted(result, bootLog))
        assertFalse(runtimeMounted(result.copy(stderr = trace), kernel))
        assertTrue(managedApexEvidence(result.stderr, kernel).isEmpty())
        val evidence = managedApexEvidence(trace, kernel)
        assertEquals(5, evidence.size)
        assertTrue(evidence[0].contains("激活 3 个"))
        assertTrue(evidence[1].contains("激活 5 个"))
        assertTrue(evidence[2].contains("等待点"))
        assertTrue(evidence[3].contains("注册失败"))
        assertTrue(evidence[4].contains("退出码 1"))
        assertFalse(managedApexEvidence(trace, kernel.replace("status=activated", "status=starting"))
            .any { "等待点" in it })
    }

    @Test
    fun registrationNeedsTheConnectedManagerAndSuccessfulReplyFromThisDaemon() {
        val kernel = "<6>init: ... started service 'servicemanager' has pid 31\n" +
            daemonLog.substringBefore("<3>libbinder.") +
            "<6>libbinder.AidlLazyServiceRegistrar: Registering service apexservice"
        val trace = policy + records(47, five, "daemon") + """
            OPENAVM_EXEC pid=31 context=u:r:servicemanager:s0 secure=1
            OPENAVM_ACCESS pid=31 class=service_manager target=manager add=allow
            OPENAVM_BINDER pid=31 handle=1 event=manager_ext
            OPENAVM_BINDER pid=31 handle=1 event=looper
            OPENAVM_BINDER pid=31 handle=1 event=poll_add
            OPENAVM_IPC pid=31 role=1 step=connected result=47
            OPENAVM_IPC pid=31 role=1 step=allow_apex_add result=0
            OPENAVM_IPC pid=47 role=2 step=apex_reply method=5 result=0
        """.trimIndent()
        fun reported(log: String, boot: String = kernel) =
            managedApexEvidence(log, boot).any { "正常 Binder 回复" in it }
        assertTrue(reported(trace))
        assertFalse(reported(trace, "$kernel\n<3>libbinder.AidlLazyServiceRegistrar: Failed to register service apexservice (error)"))
        for (bad in listOf(
            trace.replace("connected result=47", "connected result=48"),
            trace.replace("pid=47 role=2", "pid=48 role=2"),
            trace.replace("allow_apex_add", "denied"),
            trace.replace("method=5 result=0", "method=5 result=-1"),
            trace.substringBefore("step=apex_reply"),
        )) assertFalse(reported(bad))
    }

    @Test
    fun includesStatsdOnlyWhenItsOwnLoopAndPreinstalledNameAgree() {
        val log = daemonLog.replace("Activated 5", "Found pre-installed APEX /system/apex/com.android.os.statsd.apex\n" +
            "<6>apexd: Activated 6")
        val trace = policy + records(47, six, "daemon").replace("device=5", "device=11")
        assertTrue(managedApexEvidence(trace, log).any { "激活 6 个" in it })
        for (bad in listOf(
            trace.replace("3739648", "876544"), trace.replace("device=11", "device=12"),
            policy + records(47, five, "daemon"),
        )) assertFalse(managedApexEvidence(bad, log).any { "激活" in it || "等待点" in it })
    }

    @Test
    fun rejectsMismatchedPidWrongModuleMissingMarkerAndReusedSlot() {
        val trace = policy + records(47, five, "daemon")
        for (bad in listOf(
            trace.removePrefix(policy), trace.replace("pid=20", "pid=47"), trace + records(47, five, "daemon"),
            trace.replace("check=0", "check=-1"), trace.replace("claimed=1", "claimed=0"),
            trace.replace("secure=1", "secure=0"), trace.replace("mode=daemon", "mode=bootstrap"),
            trace.replace("pid=47 device=4 offset", "pid=48 device=4 offset"),
            trace.replace("device=2", "device=3"), trace.replace("46432256", "13328384"),
            trace.replace("cmd=4c0a result=0", "cmd=4c0a result=-9"), trace.replaceFirst("mount=0", "mount=-1"),
        )) assertFalse(managedApexEvidence(bad, daemonLog).any { "激活" in it || "等待点" in it })
        for (bad in listOf(
            daemonLog.replace("Activated 5", "Activated 4"), daemonLog.replace("OnStart", "OnBootstrap"),
            daemonLog.replace("sdkext", "other"), daemonLog.replace("has pid 47", "has pid 48"),
            daemonLog.replace("(null)", "--bootstrap"), daemonLog + "\n" + daemonLog,
        )) assertFalse(managedApexEvidence(trace, bad).any { "激活" in it || "等待点" in it })
        assertTrue(managedApexEvidence(policy + records(28, boot, "bootstrap"), bootLog.replace("status 0", "status 1"))
            .single().contains("退出码 1"))
    }
}
