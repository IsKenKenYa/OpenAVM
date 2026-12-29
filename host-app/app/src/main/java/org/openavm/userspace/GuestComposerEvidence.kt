package org.openavm.userspace

/** Broker indices are endpoint positions, not status codes. Keep pixels and display sockets distinct. */
internal fun brokerPair(manager: String, channel: String): List<String> {
    val prefix = "OPENAVM_IPC pid=$manager role=1 step=${channel}_"
    return listOf(
        prefix + "taken result=0", prefix + "taken result=1",
        prefix + "installed result=0", prefix + "installed result=1",
    )
}

/** Binder transactions must belong to one checked init session. A successful
 * lookup, a declared HAL and a hotplug callback are all weaker than a frame. */
internal fun composerStage(trace: String): String {
    if (TRUNCATED_EVIDENCE in trace) return "回执被截断，未确认注册"
    val records = execRecord.findAll(trace).toList()
    fun pidFor(domain: String): String? {
        val id = records.singleOrNull { it.groupValues[2] == domain }?.groupValues?.get(1) ?: return null
        return id.takeIf { records.count { r -> r.groupValues[1] == id } == 1 }
    }
    val pid = pidFor("hal_graphics_composer_default") ?: return "未确认原版程序执行"
    val manager = pidFor("servicemanager") ?: return "PID $pid 已执行，未确认服务管理器"
    val hal = "OPENAVM_IPC pid=$pid role=11 step="
    val sm = "OPENAVM_IPC pid=$manager role=1 step="
    val source = "OPENAVM_COMPOSER pid=$pid "
    val lines = trace.lineSequence().dropWhile {
        it != "OPENAVM_EXEC pid=$pid context=u:r:hal_graphics_composer_default:s0 secure=1"
    }.takeWhile { !it.startsWith(source + "exit_group=") && !it.startsWith("${sm}composer_disconnect ") }.toList()
    val ready = lines.indexOf("${hal}map result=0")
    val allow = lines.indexOf("${sm}allow_composer_add result=0")
    val added = lines.indexOf("${hal}composer_add_reply method=5 result=0")
    if (lines.indexOf("${hal}connect result=0") !in 0 until ready ||
        lines.indexOf("${sm}connected result=$pid") !in 0 until allow || ready >= allow || allow >= added ||
        lines.count { it.startsWith("${hal}composer_add_") } != 1) {
        return "PID $pid 已执行，未确认注册成功"
    }
    return buildString {
        append("PID $pid 收到注册成功回执")
        pidFor("surfaceflinger")?.let { sf ->
            val prefix = "OPENAVM_IPC pid=$sf role=9 step="
            val client = lines.drop(added + 1).takeWhile {
                !it.startsWith("OPENAVM_FLINGER pid=$sf exit_group=") && !it.startsWith("${sm}flinger_disconnect ")
            }
            val find = client.indexOfFirst { line ->
                (1..4).any { line == "${prefix}composer_find_reply method=$it result=0" }
            }
            val handle = client.indexOf("${prefix}composer_handle result=0")
            val create = client.indexOf("${prefix}composer_query_reply method=1 result=0")
            val obtained = client.indexOf("${prefix}composer_client_handle result=0")
            if (find < 0 || handle <= find) return@let
            append("，SurfaceFlinger 已取得句柄")
            if (create <= handle || obtained <= create) return@let
            append("，已取得合成客户端")
            val replies = client.drop(obtained + 1)
            if ("${prefix}composer_client_reply method=27 result=0" in replies) append("，回调注册返回成功")
            if ("${prefix}composer_hotplug_receive result=0" in replies) append("，已接收显示热插拔回调")
            val failures = replies.count { it == "${prefix}allocator_query_failed method=2 result=-5" }
            if (failures > 0) append("，缓冲区分配事务失败 ${failures} 次")
        }
        if (lines.any { it.startsWith(source + "priority=") && it.endsWith(" event=headless") }) {
            append("，服务报告无屏模式")
        }
        append("，未验证首帧")
    }
}
