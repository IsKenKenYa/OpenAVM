package org.openavm.userspace

private val serviceStart = Regex("""(?m)^<6>init: \.\.\. started service '([^']+)' has pid ([1-9]\d{0,8})$""")
private val peerFault = Regex(
    """ioctl_fault peer=([34]) tid=\d+ cmd=[0-9a-f]+ kind=[a-z]+ phase=[a-z]+ op=[a-z]+ """ +
        """error=(-?\d{1,10}) result=(-?\d{1,10})""",
)

private fun List<String>.onlyIndex(line: String): Int =
    indexOf(line).takeIf { it == lastIndexOf(line) } ?: -1

// 进程可能先于管理器打印 connect，但双方必须在 map 前完成本次连接。
internal fun List<String>.clientMap(manager: String, pid: String, role: Int, domain: String): Int {
    val prefix = "OPENAVM_IPC pid=$pid role=$role step="
    val exec = onlyIndex("OPENAVM_EXEC pid=$pid context=u:r:$domain:s0 secure=1")
    val server = onlyIndex("OPENAVM_IPC pid=$manager role=1 step=connected result=$pid")
    val client = onlyIndex(prefix + "connect result=0")
    val map = onlyIndex(prefix + "map result=0")
    if (exec < 0 || server <= exec || client <= exec || map <= maxOf(server, client)) return -1
    if (count { it.startsWith("OPENAVM_EXEC pid=$pid ") } != 1 ||
        count { it.startsWith("OPENAVM_EXEC ") && " context=u:r:$domain:s0 " in it } != 1 ||
        count { it.startsWith(prefix + "connect ") || it.startsWith(prefix + "map ") } != 2
    ) return -1
    return map
}

/** 签名进程退出、跨进程访问和验证成功是三个不同的结果。仅由 Guest 报告验证属性。 */
internal fun odsignEvidence(trace: String, kernel: String): List<String> = buildList {
    val starts = serviceStart.findAll(kernel).map { it.groupValues[1] to it.groupValues[2] }.toList()
    fun pidFor(name: String) = starts.singleOrNull { it.first == name }?.second
        ?.takeIf { pid -> starts.count { it.second == pid } == 1 }
    val pid = pidFor("odsign") ?: return@buildList
    val lines = trace.lineSequence().filter { it.startsWith("OPENAVM_") }.toList()
    if (TRUNCATED_EVIDENCE in lines || apexInitPid(lines) == null) return@buildList
    val exec = lines.onlyIndex("OPENAVM_EXEC pid=$pid context=u:r:odsign:s0 secure=1")
    if (exec < 0 || lines.count { it.startsWith("OPENAVM_EXEC pid=$pid ") } != 1) return@buildList
    val exit = kernel.lineSequence().singleOrNull {
        it.startsWith("<6>init: Service 'odsign' (pid $pid) exited with status ")
    }?.substringAfter("exited with status ")?.substringBefore(' ')?.toIntOrNull()
    add(if (exit == null) "Guest 已执行 odsign" else "Guest odsign 已退出，退出码 $exit")
    if (lines.drop(exec + 1).any { it == "OPENAVM_ODSIGN pid=$pid event=key_init_failed" }) {
        add("odsign 报告签名密钥初始化失败")
    }
    val manager = managerPollPid(GuestTask.START_INIT, trace, kernel) ?: return@buildList
    if (pidFor("servicemanager") != manager) return@buildList
    val ks = pidFor("keystore2") ?: return@buildList
    val ksMap = lines.clientMap(manager, ks, 3, "keystore")
    val map = lines.clientMap(manager, pid, 5, "odsign")
    if (ksMap < 0 || map <= ksMap) return@buildList
    val lookup = Regex("OPENAVM_IPC pid=$pid role=5 step=odsign_lookup_reply method=[1-4] result=0")
    val handle = lines.indexOf("OPENAVM_IPC pid=$pid role=5 step=odsign_handle result=0")
    if (handle <= map || (map + 1 until handle).none {
            lines[it] == "OPENAVM_IPC pid=$manager role=1 step=allow_odsign_find_keystore result=0"
        } || !lookup.matches(lines.subList(map + 1, handle).lastOrNull {
            it.startsWith("OPENAVM_IPC pid=$pid role=5 step=odsign_")
        }.orEmpty())
    ) return@buildList
    val received = Regex("OPENAVM_IPC pid=$ks role=3 step=odsign_receive method=[1-9][0-9]* result=0")
    if (lines.drop(handle + 1).any(received::matches)) add("keystore2 已收到 odsign 的跨进程 Binder 请求")
}

/** 只接受固定 GSI 的跨进程回执。VINTF 声明、注册、非空句柄和设备调用各自验收。 */
internal fun keyMintEvidence(trace: String, kernel: String): List<String> = buildList {
    val starts = serviceStart.findAll(kernel).map { it.groupValues[1] to it.groupValues[2] }.toList()
    fun pidFor(service: String): String? = starts.singleOrNull { it.first == service }?.second
        ?.takeIf { pid -> starts.count { it.second == pid } == 1 }

    val km = pidFor("openavm-keymint") ?: return@buildList
    val records = trace.lineSequence().filter { it.startsWith("OPENAVM_") }.toList()
    if (TRUNCATED_EVIDENCE in records) {
        add("KeyMint 回执已截断，无法确认跨进程调用")
        return@buildList
    }
    val exit = kernel.lineSequence().firstOrNull { it.startsWith("<6>init: Service 'openavm-keymint' (pid $km) ") }
    if (exit != null) {
        val status = exit.substringAfter("exited with status ", "").substringBefore(' ').toIntOrNull()
        add(if (status == null) "Guest KeyMint 服务已终止" else "Guest KeyMint 已退出，退出码 $status")
        return@buildList
    }
    val init = apexInitPid(records) ?: return@buildList
    if (starts.any { it.second == init } || !records.first().startsWith("OPENAVM_POLICY ")) return@buildList
    val manager = managerPollPid(GuestTask.START_INIT, trace, kernel)
    if (manager == null || pidFor("servicemanager") != manager) return@buildList
    val sm = "OPENAVM_IPC pid=$manager role=1 step="
    // 进程退出时也可能出现传输错误。单独记录，不能推断为某次 AIDL 调用的返回码。
    for (line in records.filter { it.startsWith(sm + "ioctl_fault ") }) {
        val (role, error, result) = peerFault.matchEntire(line.removePrefix(sm))?.destructured ?: continue
        val name = if (role == "3") "keystore2" else "KeyMint"
        add("$name 的 Guest Binder 通道出现错误（error=$error，result=$result）")
    }
    val service = "OPENAVM_IPC pid=$km role=4 step="
    val mapped = records.clientMap(manager, km, 4, "hal_keymint_system")
    val markers = records.withIndex().filter { it.value.startsWith("OPENAVM_IPC ") && " step=keymint_" in it.value }
    val registration = markers.singleOrNull { " step=keymint_add_reply " in it.value }
    if (mapped < 0 || registration == null ||
        registration.value != service + "keymint_add_reply method=5 result=0" ||
        (mapped + 1 until registration.index).none { records[it] == sm + "allow_keymint_add result=0" }
    ) {
        add("未确认 Guest KeyMint 注册，详见启动日志")
        return@buildList
    }
    add("Guest 软件 KeyMint 注册收到 servicemanager 正常回复")

    val ks = pidFor("keystore2") ?: return@buildList
    val ksMap = records.clientMap(manager, ks, 3, "keystore")
    if (ksMap < 0) return@buildList
    val client = "OPENAVM_IPC pid=$ks role=3 step="
    val instances = markers.filter { " step=keymint_instances_" in it.value }
    // keystore2 在 getHardwareInfo 后还会重复枚举。每次都必须完整返回同一个默认实例。
    if (instances.isEmpty() || instances.size % 2 != 0 || instances.first().index <= ksMap ||
        !processedGuestManifests(kernel) || instances.chunked(2).any { (reply, instance) ->
            reply.value != client + "keymint_instances_reply method=10 result=0" ||
                instance.value != client + "keymint_instances_default result=0"
        }
    ) return@buildList
    val firstDeclaration = instances[1].index
    add("keystore2 查到 KeyMint 默认实例声明")

    // checkService 可在服务上线前返回空值，只有随后确实传递了 Binder 对象才确认句柄。
    val lookups = markers.filter { " step=keymint_lookup_reply " in it.value || " step=keymint_handle " in it.value }
    val validLookup = Regex(client + """keymint_lookup_reply method=[1-4] result=0""")
    var handle = -1
    for ((position, record) in lookups.withIndex()) {
        if (record.index <= firstDeclaration) return@buildList
        if (validLookup.matches(record.value)) continue
        if (record.value != client + "keymint_handle result=0" ||
            position == 0 || !validLookup.matches(lookups[position - 1].value)
        ) return@buildList
        if (handle < 0) handle = record.index
    }
    if (handle <= registration.index || (ksMap + 1 until handle).none {
            records[it] == sm + "allow_keystore_find_keymint result=0"
        }
    ) return@buildList
    add("keystore2 已取得 KeyMint 的跨进程 Binder 句柄")

    val calls = markers.filter { " step=keymint_request " in it.value || " step=keymint_call_reply " in it.value }
    if (calls.isEmpty()) return@buildList
    if (calls.first().index <= handle || calls.size % 2 != 0 || calls.chunked(2).any { (request, reply) ->
            request.value != service + "keymint_request method=1 result=0" ||
                reply.value != client + "keymint_call_reply method=1 result=0"
        }
    ) {
        add("未确认 KeyMint getHardwareInfo 正常回复，详见启动日志")
        return@buildList
    }
    add("keystore2 跨进程调用 KeyMint getHardwareInfo 收到正常回复")
}
