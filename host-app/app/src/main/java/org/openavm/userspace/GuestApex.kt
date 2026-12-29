package org.openavm.userspace

import android.content.Context
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException

internal data class BootstrapManifest(val log: String, val activeRuntime: Boolean)

// 与固定 GSI 的只读挂载白名单一致。loop 分配顺序由 apexd 决定，不能由设备编号推测模块。
internal data class ApexPackage(val version: String, val size: Int, val partition: String = "SYSTEM") {
    fun path(name: String) = "/${partition.lowercase()}/apex/$name.apex"
}
private const val RUNTIME = "com.android.runtime"
internal const val FULL_APEX_COUNT = 44
private val packages = mapOf(
    RUNTIME to ApexPackage("1", 13328384),
    "com.android.i18n" to ApexPackage("1", 42274816),
    "com.android.tzdata" to ApexPackage("374399999", 876544),
    "com.android.sdkext" to ApexPackage("374399999", 1228800),
    "com.android.art" to ApexPackage("374399999", 46432256),
    "com.android.os.statsd" to ApexPackage("374399999", 3739648),
)

// 使用随 Debug APK 签名的清单，不从 Guest 目录推断预期内容。
internal fun loadApexCatalog(context: Context): Map<String, ApexPackage> =
    context.assets.open("probes/apex-packages.tsv").bufferedReader().use { parseApexCatalog(it.readLines()) }

internal fun parseApexCatalog(lines: List<String>): Map<String, ApexPackage> {
    require(lines.size == FULL_APEX_COUNT) { "Android 17 APEX 清单条数不符" }
    val modules = mutableMapOf<String, ApexPackage>()
    val moduleName = Regex("""com\.android(?:\.[a-z0-9_]+)+""")
    for (line in lines) {
        val fields = line.split('\t')
        require(fields.size == 8) { "APEX 清单字段数不符" }
        val (name, version, partition, archive, offset) = fields
        val size = fields[5].toInt()
        require(moduleName.matches(name) && name !in modules &&
            version in setOf("1", "374399999") && partition in setOf("SYSTEM", "SYSTEM_EXT") &&
            offset == "16384" && size > 0 && size % 4096 == 0 && archive.toLong() >= 16384L + size &&
            fields[6] == (if (name == "com.android.virt") "erofs" else "ext4") &&
            fields[7] in setOf("apex", "capex")
        ) { "APEX 清单条目无效" }
        modules[name] = ApexPackage(version, size, partition)
    }
    require(modules.values.count { it.partition == "SYSTEM_EXT" } == 6 &&
        packages.all { (name, spec) -> modules[name] == spec }
    ) { "APEX 清单分区或基础包不符" }
    return modules
}

// 引导阶段只激活选中的子集。用字符流解析，拒绝 DTD、外部实体与无效 UTF-8。
internal fun activeRuntimeManifest(
    xml: String, catalog: Map<String, ApexPackage> = packages, requireAll: Boolean = false,
): Boolean {
    // 至多一条 XML 声明、根节点及每个条目的开闭标签，拒绝异常深的嵌套。
    if ("<!" in xml || '\uFFFD' in xml || '\u0000' in xml || xml.count { it == '<' } > 3 + 2 * catalog.size)
        return false
    val root = try {
        DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(InputSource(StringReader(xml))).documentElement
    } catch (_: SAXException) {
        return false
    }
    val entries = root.getElementsByTagName("*")
    if (root.tagName != "apex-info-list" || entries.length !in 1..catalog.size) return false
    val found = mutableSetOf<String>()
    for (i in 0 until entries.length) {
        val info = entries.item(i) as? Element ?: return false
        val name = info.getAttribute("moduleName")
        val expected = catalog[name] ?: return false
        val path = expected.path(name)
        if (info.parentNode != root || info.tagName != "apex-info" || !found.add(name) ||
            info.getAttribute("modulePath") != path || info.getAttribute("preinstalledModulePath") != path ||
            info.getAttribute("versionCode") != expected.version || info.getAttribute("isActive") != "true" ||
            info.getAttribute("isFactory") != "true" || info.getAttribute("partition") != expected.partition
        ) return false
    }
    return RUNTIME in found && (!requireAll || found.size == catalog.size)
}

/** apexd 的临时挂载表在进程退出后消失。只读保存它在空 /apex 中实际写出的清单。 */
internal fun inspectBootstrap(root: File): BootstrapManifest {
    val dir = root.toPath().resolve("openavm-bootstrap-apex")
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return BootstrapManifest("invalid bootstrap directory\n", false)
    var active = false
    val log = buildString {
        for (name in listOf(".bootstrap-apex-info-list.xml", "apex-info-list.xml")) {
            val file = dir.resolve(name)
            try {
                val info = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!info.isRegularFile || info.size() !in 1..16384) {
                    appendLine("$name invalid size=" + info.size())
                    continue
                }
                val bytes = ByteArray(info.size().toInt())
                DataInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)).use {
                    it.readFully(bytes)
                    if (it.read() != -1) throw IOException("manifest changed")
                }
                appendLine("$name bytes=" + bytes.size)
                val xml = bytes.toString(Charsets.UTF_8)
                if (name == "apex-info-list.xml") active = activeRuntimeManifest(xml)
                appendLine(xml)
            } catch (_: NoSuchFileException) {
                appendLine("$name missing")
            } catch (e: IOException) {
                appendLine("$name error=" + e.javaClass.simpleName)
            }
        }
    }
    return BootstrapManifest(log, active)
}

private const val BOOTSTRAP = "apexd-bootstrap"
private const val DAEMON = "apexd"
private val policyRecord = Regex("""OPENAVM_POLICY pid=([1-9]\d{0,8}) version=${GuestPolicy.VERSION} generation=1""")
private val startRecord = Regex("""<6>init: \.\.\. started service '(apexd-bootstrap|apexd)' has pid ([1-9]\d{0,8})""")
private val waitRecord = Regex("""<6>init: Wait for property 'apexd\.status=activated' took \d+ms""")
private val mountRecord = Regex(
    """OPENAVM_LOOP pid=([1-9]\d{0,8}) device=([1-9]?\d) offset=16384 size=([1-9]\d{0,8}) mount=0""" +
        """(?: module=([a-z0-9_.]+))?""",
)

// 同一服务的每个包都需有独立槽位、按序出现的配置和挂载回执，以及匹配的包名与激活数量。
private fun activationCount(
    service: String, pid: String, trace: List<String>, log: List<String>, catalog: Map<String, ApexPackage>,
): Int? {
    val kind = if (service == BOOTSTRAP) "bootstrap" else "pre-installed"
    val prefix = "<6>$service: Found $kind APEX "
    val activated = log.indexOfFirst { it.startsWith("<6>$service: Activated ") }
    if (activated < 0 || log.any { "Failed to activate" in it }) return null
    val expected = mutableMapOf<String, ApexPackage>()
    for (line in log.take(activated)) {
        if (!line.startsWith(prefix)) continue
        val path = line.removePrefix(prefix)
        val name = path.substringAfterLast('/').removeSuffix(".apex")
        val spec = catalog[name] ?: return null
        if (path != spec.path(name) || expected.put(name, spec) != null) return null
    }
    if (RUNTIME !in expected ||
        !Regex("""<6>$service: Activated ${expected.size} packages\. duration=\d+ms""").matches(log[activated]) ||
        log.drop(activated + 1).any { it.startsWith("<6>$service: Activated ") || it.startsWith(prefix) }
    ) return null
    val remaining = expected.toMutableMap()
    val devices = mutableSetOf<String>()
    for ((index, line) in trace.withIndex()) {
        if (!line.startsWith("OPENAVM_LOOP pid=$pid ") || " mount=" !in line) continue
        val match = mountRecord.matchEntire(line) ?: return null
        val (_, device, bytes, module) = match.destructured
        // 与 guest-loop.c 的 CONTROL 一致，控制器本身不可挂载。
        if (device.toInt() >= 2 * FULL_APEX_COUNT) return null
        val size = bytes.toIntOrNull() ?: return null
        // 仅旧版六包允许按唯一载荷大小识别；全量回执必须带模块名，避免同尺寸载荷冒用。
        val name = module.ifEmpty {
            if (catalog != packages || device.toInt() >= 2 * packages.size) return null
            packages.entries.singleOrNull { it.value.size == size }?.key ?: return null
        }
        if (!devices.add(device) || remaining.remove(name)?.size != size) return null
        val marker = "OPENAVM_LOOP pid=$pid device=$device cmd=4c0a result=0"
        if (marker !in trace.subList(0, index)) return null
    }
    return expected.size.takeIf { remaining.isEmpty() }
}

internal fun runtimeMounted(result: GuestOutput, kernel: String): Boolean {
    if (result.timedOut || result.exitCode != 0) return false
    val trace = result.stderr.lines()
    if (TRUNCATED_EVIDENCE in trace) return false
    val pid = trace.mapNotNull { mountRecord.matchEntire(it)?.groupValues?.get(1) }.distinct().singleOrNull()
        ?: return false
    return activationCount(BOOTSTRAP, pid, trace, kernel.lines(), packages) != null
}

internal fun apexInitPid(events: List<String>): String? {
    val policy = events.singleOrNull { it.startsWith("OPENAVM_POLICY ") } ?: return null
    return policyRecord.matchEntire(policy)?.groupValues?.get(1)
}

// 仅信任加载本次策略后以 apexd 域执行的子进程。调用方另行核对挂载或清单内容。
internal fun apexChildLoops(events: List<String>, pid: String, mode: String): List<String>? {
    val check = Regex("""OPENAVM_APEX pid=$pid mode=$mode check=0 ns=[1-9]\d{0,19}""")
    val child = events.drop(events.indexOfFirst { it.startsWith("OPENAVM_POLICY ") } + 1).filter {
        it.startsWith("OPENAVM_APEX pid=$pid ") || it.startsWith("OPENAVM_EXEC pid=$pid ") ||
            it.startsWith("OPENAVM_LOOP pid=$pid ")
    }
    if (child.size < 3 || !check.matches(child[0]) || child[1] != "OPENAVM_APEX pid=$pid mode=$mode claimed=1" ||
        child[2] != "OPENAVM_EXEC pid=$pid context=u:r:apexd:s0 secure=1"
    ) return null
    return child.drop(3).takeIf { records -> records.all { it.startsWith("OPENAVM_LOOP ") } }
}

/** 只认 init 本轮启动的两个独立子服务。退出、Binder 注册和属性等待与挂载结果分开报告。 */
internal fun managedApexEvidence(
    trace: String, kernel: String, catalog: Map<String, ApexPackage> = packages,
): List<String> = buildList {
    val events = trace.lineSequence().filter { it.startsWith("OPENAVM_") }.toList()
    if (TRUNCATED_EVIDENCE in events) {
        add("APEX 回执超过上限，无法核实挂载")
        return@buildList
    }
    val initPid = apexInitPid(events) ?: return@buildList
    val lines = kernel.lines()
    val starts = lines.mapIndexedNotNull { i, line -> startRecord.matchEntire(line)?.let { i to it } }
    for ((index, match) in starts) {
        val (service, pid) = match.destructured
        if (initPid == pid || starts.count { it.second.groupValues[1] == service || it.second.groupValues[2] == pid } != 1)
            continue
        val boot = service == BOOTSTRAP
        val mode = if (boot) "bootstrap" else "daemon"
        val child = apexChildLoops(events, pid, mode) ?: continue
        val next = starts.firstOrNull { it.first > index }?.first ?: lines.size
        val window = lines.subList(index + 1, next)
        val exit = window.indexOfFirst { it.startsWith("<6>init: Service '$service' (pid $pid) ") }
        val phase = if (exit < 0) window else window.take(exit)
        val command = if (boot) "--bootstrap" else "(null)"
        val started = phase.indexOf("<6>apexd: Started. subcommand = $command")
        if (started < 0) continue
        val stage = if (boot) "OnBootstrap" else "OnStart"
        val completed = Regex("""<6>$service: $stage done, duration=\d+""")
        val done = phase.indexOfFirst { completed.matches(it) }
        val failure = phase.firstOrNull { "Failed to activate" in it }
            ?: child.firstOrNull { " mount=-" in it }
        val count = if (done > started && failure == null) activationCount(
            service, pid, child, phase.subList(started, done), catalog,
        ) else null
        val status = window.getOrNull(exit)?.substringAfter("exited with status ", "")?.substringBefore(' ')?.toIntOrNull()
        if (count != null && (!boot || status == 0)) {
            add("$service · 已挂载并激活 $count 个预装包" + if (boot) "，引导进程正常退出" else "")
        } else if (catalog.size == FULL_APEX_COUNT && count == null) {
            add("$service · " + (failure?.take(160) ?: "未取得完整的包清单、挂载与完成回执"))
        }
        if (!boot) {
            val mark = phase.indexOf("<6>apexd: Marking APEXd as activated")
            if (count != null && mark > done && window.drop(mark + 1).any { waitRecord.matches(it) }) {
                add("init 已通过 apexd.status=activated 等待点")
            }
            if (phase.any { it.startsWith("<3>libbinder.AidlLazyServiceRegistrar: Failed to register service apexservice ") }) {
                add("apexservice 注册失败")
            } else if (count != null && phase.contains("<6>libbinder.AidlLazyServiceRegistrar: Registering service apexservice")) {
                val manager = managerPollPid(GuestTask.START_INIT, trace, kernel)
                if (manager != null && manager != pid && apexReply(events, manager, pid)) {
                    add("apexservice 注册时收到正常 Binder 回复，未验证独立客户端查询")
                }
            }
        }
        if (exit >= 0 && (!boot || status != 0)) {
            add(if (status == null) "$service 已终止" else "$service 已退出，退出码 $status")
        }
    }
}

// 仅观察固定样本中来自相同进程对、包含 apexservice 名称的事务。
// 不根据方法号推断其他 Android 版本的 AIDL 接口，也不把普通连接视为成功回复。
private fun apexReply(events: List<String>, manager: String, daemon: String): Boolean {
    val server = "OPENAVM_IPC pid=$manager role=1 step="
    val client = "OPENAVM_IPC pid=$daemon role=2 step=apex_reply "
    val connected = events.indexOf(server + "connected result=$daemon")
    val allowed = events.indexOf(server + "allow_apex_add result=0")
    if (connected < 0 || allowed <= connected) return false
    val replies = events.withIndex().filter { it.value.startsWith(client) }
    return replies.isNotEmpty() && replies.all { (index, line) ->
        index > allowed && Regex("""method=[1-9]\d{0,8} result=0""").matches(line.removePrefix(client))
    }
}
