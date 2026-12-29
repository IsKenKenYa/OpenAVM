package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LateBootEvidenceTest {
    @Test
    fun initMustConfirmTerminationOfThisZygoteAfterLaunch() {
        val killed = "<6>init: Service 'zygote' (pid 21077) received SIGKILL"
        val observed = requireNotNull(zygoteExecution(zygoteExec, "$launch\n$killed"))
        assertTrue("收到 SIGKILL，进程已结束" in observed)
        assertFalse("退出码" in observed)
        for (bad in listOf(
            "$killed\n$launch",
            "$launch\n${killed.replace("21077", "21078")}",
            "$launch\n$killed\n$killed",
            "$launch\n$killed unexpected",
        )) assertFalse("进程已结束" in requireNotNull(zygoteExecution(zygoteExec, bad)))
    }

    @Test
    fun zeroStatusDoesNotHidePreloadFailuresOrAdmitForeignEvents() {
        val launch = "$kernel\n<6>init: ... started service 'zygote' has pid 21077" +
            "\n<6>init: Service 'zygote' (pid 21077) exited with status 0"
        val prefix = "OPENAVM_ZYGOTE pid=21077 "
        val exec = "$trace\nOPENAVM_EXEC pid=21077 context=u:r:zygote:s0 secure=1"
        val start = "$exec\n${prefix}opened=preloaded-classes\n${prefix}java=preload_classes class_id=00000000"
        val failure = "${prefix}java=preload_error_link class_id=7df78cb1\n${prefix}java=zygote_fatal_link class_id=00000000"
        val exit = "${prefix}exit_group=0 thread=main"
        val summary = requireNotNull(zygoteExecution("$start\n$failure\n$exit", launch))
        assertTrue("进程已结束" in summary && "链接失败" in summary && "Java 致命异常" in summary)
        assertFalse("链接失败" in requireNotNull(zygoteExecution("$start\n$exit\n$failure", launch)))
        val other = failure.replace("21077", "21078")
        assertFalse("致命异常" in requireNotNull(zygoteExecution("$start\n$other\n$exit", launch)))
    }

    @Test
    fun zygoteMilestonesRequireTheSameExecutionAndNeverInferAServiceFromASignal() {
        val launch = "$kernel\n<6>init: ... started service 'zygote' has pid 21077"
        val exec = "$trace\nOPENAVM_EXEC pid=21077 context=u:r:zygote:s0 secure=1"
        fun record(text: String) = "OPENAVM_ZYGOTE pid=21077 $text"
        val libs = listOf("libEGL_angle.so", "libGLESv2_angle.so", "libGLESv1_CM_angle.so")
            .joinToString("\n") { record("opened=$it") }
        val leader = record("proc=leader_stat result=0")
        val fork = record("fork=blocked thread=main")
        val fault = record("signal=11 code=1")
        val sample = "$exec\n$fault\n$libs\n$leader\n$fork"
        val message = requireNotNull(zygoteExecution(sample, launch))
        assertTrue("未验证显示" in message && "已拦截" in message)
        assertFalse("退出码" in message)
        val foreign = libs.replaceFirst("21077", "999")
        assertFalse("ANGLE" in requireNotNull(zygoteExecution("$exec\n$foreign", launch)))
        assertFalse("已拦截" in requireNotNull(zygoteExecution("$exec\n$fork\n$leader", launch)))
        val dir = record("proc=fd result=0")
        val entries = record("fd_entries=8 bound_sockets=2")
        val both = "$exec\n$fork\n$leader\n$dir\n$entries\n$fork"
        val detail = requireNotNull(zygoteExecution(both, launch))
        assertTrue("两个启动套接字" in detail && "已拦截" in detail)
        assertFalse("两个启动套接字" in requireNotNull(zygoteExecution(both.replace("sockets=2", "sockets=1"), launch)))
        val exit = record("exit_group=1 thread=worker")
        assertFalse("ANGLE" in requireNotNull(zygoteExecution("$exec\n$exit\n$libs", launch)))
        assertNull(zygoteExecution("$sample\n$TRUNCATED_EVIDENCE", launch))
    }

    private val action = "<6>init: processing action (zygote-start) from (/system/etc/init/hw/init.rc:1062)"
    private val start = "<6>init: ... started service 'apexd-snapshotde' has pid 16538"
    private val exit = "<6>init: Service 'apexd-snapshotde' (pid 16538) exited with status 0 waiting took 5.236000 seconds"
    private val policy = "OPENAVM_POLICY pid=15974 version=33 generation=1"
    private val check = "OPENAVM_APEX pid=16538 mode=snapshotde check=0 ns=68607807586305"
    private val exec = "OPENAVM_EXEC pid=16538 context=u:r:apexd:s0 secure=1"
    private val trace = "$policy\n$check\n$exec"
    private val kernel = "$start\n<6>apexd-snapshotde: Marking APEXd as ready\n$exit\n$action"
    private val launch = "$kernel\n<6>init: ... started service 'zygote' has pid 21077"
    private val zygoteExec = "$trace\nOPENAVM_EXEC pid=21077 context=u:r:zygote:s0 secure=1"
    private val preparations = listOf(
        "java=preload_end class_id=00000000", "proc=leader_stat result=0", "proc=fd result=0",
        "fd_entries=62 bound_sockets=2",
    ).map { "OPENAVM_ZYGOTE pid=21077 $it" }
    private val prepared = zygoteExec + "\n" + preparations.joinToString("\n")
    private fun server(stage: String) = "OPENAVM_SERVER pid=21102 parent=21077 event=$stage"

    private val manager = listOf(
        "OPENAVM_EXEC pid=17200 context=u:r:servicemanager:s0 secure=1",
        "OPENAVM_ACCESS pid=17200 class=service_manager target=manager add=allow",
        "OPENAVM_BINDER pid=17200 handle=1 event=manager_ext",
        "OPENAVM_BINDER pid=17200 handle=1 event=looper",
        "OPENAVM_BINDER pid=17200 handle=1 event=poll_add",
    ).joinToString("\n")
    private val boot = "<6>init: ... started service 'servicemanager' has pid 17200\n$launch"
    private val sm = "OPENAVM_IPC pid=17200 role=1 step="
    private val flingerBoot = "$boot\n<6>init: ... started service 'surfaceflinger' has pid 21090"
    private val flingerExec = "OPENAVM_EXEC pid=21090 context=u:r:surfaceflinger:s0 secure=1"
    private val flinger = "OPENAVM_IPC pid=21090 role=9 step="
    private val accepted = sm + "connected result=21090"
    private val connect = flinger + "connect result=0"
    private val map = flinger + "map result=0"
    private val mapped = listOf(trace, manager, flingerExec, accepted, connect, map).joinToString("\n")
    private val allowed = sm + "allow_flinger_add result=0"
    private val aidl = flinger + "flinger_add_reply method=5 result=0"
    private val legacy = flinger + "flinger_legacy_add_reply method=5 result=0"

    @Test
    fun flingerLaunchExecAndSignalAreDistinctFromConfirmedTermination() {
        val signal = "OPENAVM_FLINGER pid=21090 signal=6 code=-1"
        val died = "<6>init: Service 'surfaceflinger' (pid 21090) received SIGABRT"
        val startOnly = requireNotNull(surfaceFlingerEvidence(trace, flingerBoot))
        assertTrue("PID 21090" in startOnly && "未确认执行" in startOnly && "未验证首帧" in startOnly)
        val detail = requireNotNull(surfaceFlingerEvidence("$mapped\n$signal", flingerBoot))
        assertTrue("已执行原版程序" in detail && "捕获 SIGABRT" in detail && "进程已结束" !in detail)
        assertTrue("进程已结束（SIGABRT）" in surfaceFlingerEvidence(mapped, "$flingerBoot\n$died").orEmpty())
        val exited = died.replace("received SIGABRT", "exited with status 126")
        assertTrue("退出码 126" in surfaceFlingerEvidence(trace, "$flingerBoot\n$exited").orEmpty())
        for (bad in listOf(
            "$died\n$flingerBoot", "$flingerBoot\n$died\n$died", "$flingerBoot\n$died unexpected",
            "$flingerBoot\n${died.replace("21090", "21091")}",
        )) assertFalse("进程已结束" in surfaceFlingerEvidence(mapped, bad).orEmpty())
        for (bad in listOf(
            mapped.replaceFirst("secure=1\n$accepted", "secure=0\n$accepted"),
            mapped.replace(flingerExec, ""), "$mapped\n$flingerExec",
            mapped.replace("surfaceflinger:s0", "system_suspend:s0"),
        )) assertFalse("已执行原版程序" in surfaceFlingerEvidence(bad, flingerBoot).orEmpty())
        assertNull(surfaceFlingerEvidence(mapped, "$flingerBoot\n$flingerBoot"))
        assertNull(surfaceFlingerEvidence(mapped, flingerBoot.replace("21090", "17200")))
        assertNull(surfaceFlingerEvidence(mapped, flingerBoot.replace("21090", "15974")))
        assertNull(surfaceFlingerEvidence("$mapped\n$TRUNCATED_EVIDENCE", flingerBoot))
    }

    @Test
    fun flingerLibraryOpensRequireAllThreeInputsInTheSameLiveProcess() {
        val prefix = "OPENAVM_FLINGER pid=21090 "
        val opens = listOf("libEGL_angle.so", "libGLESv1_CM_angle.so", "libGLESv2_angle.so")
            .joinToString("\n") { prefix + "opened=" + it }
        fun report(sample: String) = surfaceFlingerEvidence(sample, flingerBoot).orEmpty()
        val valid = report("$mapped\n$opens\n${prefix}opened=libvulkan.so")
        assertTrue("已打开三项 ANGLE 图形库" in valid && "已打开 Vulkan 加载器" in valid)
        assertTrue("未验证首帧" in valid)
        for (bad in listOf(
            "$opens\n$mapped", "$mapped\n${prefix}exit_group=1\n$opens",
            "$mapped\n${opens.replaceFirst("21090", "21091")}", "$mapped\n$opens extra",
            "$mapped\n$opens\n$opens",
        )) assertFalse("已打开三项 ANGLE 图形库" in report(bad))
    }

    @Test
    fun softwareDriverRequiresAnActualOpenByTheLiveFlinger() {
        val open = "OPENAVM_FLINGER pid=21090 opened=vulkan.pastel.so"
        fun seen(sample: String) = "已打开 SwiftShader 驱动文件" in surfaceFlingerEvidence(sample, flingerBoot).orEmpty()
        assertTrue(seen("$mapped\n$open"))
        assertFalse(seen("$mapped\n${open.replace("21090", "21091")}"))
        assertFalse(seen("$open\n$mapped"))
        assertFalse(seen("$mapped\n$open\n$open"))
        assertFalse(seen("$mapped\n$open.bak"))
        assertFalse(seen("$mapped\nOPENAVM_FLINGER pid=21090 exit_group=1\n$open"))
    }

    @Test
    fun flingerFailureReportsOnlyKnownCategoriesFromItsOwnExecution() {
        val failure = "OPENAVM_FLINGER pid=21090 priority=7 event=composer_unavailable"
        fun report(sample: String) = surfaceFlingerEvidence(sample, flingerBoot).orEmpty()
        assertTrue("获取硬件合成服务失败" in report("$mapped\n$failure"))
        val buffer = failure.replace("composer_unavailable", "output_buffer_not_gpu_writable")
        assertTrue("输出缓冲区缺少 GPU 写入标志" in report("$mapped\n$buffer"))
        assertFalse("输出缓冲区缺少 GPU 写入标志" in report("$mapped\n$buffer extra"))
        assertFalse("输出缓冲区缺少 GPU 写入标志" in report("$mapped\n${buffer.replace("21090", "21091")}"))
        val config = failure.replace("composer_unavailable", "egl_config_missing")
        assertTrue("找不到合适的 EGLConfig" in report("$mapped\n$config"))
        assertFalse("EGL 初始化失败" in report("$mapped\n$config"))
        val mapper = failure.replace("composer_unavailable", "mapper_missing")
        assertTrue("缺少 Gralloc Mapper" in report("$mapped\n$mapper"))
        assertFalse("缺少 Gralloc Mapper" in report("$mapped\n$mapper extra"))
        assertFalse("缺少 Gralloc Mapper" in report("$mapped\n${mapper.replace("21090", "21091")}"))
        for (bad in listOf(
            "$failure\n$mapped", "$mapped\nOPENAVM_FLINGER pid=21090 exit_group=0\n$failure",
            "$mapped\n${failure.replace("21090", "21091")}", "$mapped\n$failure extra",
            "$mapped\n${failure.replace("priority=7", "priority=4")}",
        )) assertFalse("日志报告" in report(bad))
    }

    @Test
    fun flingerNeedsBothConnectionPeersAndItsOwnMapping() {
        fun connected(sample: String) =
            "已连接 Guest Binder" in surfaceFlingerEvidence(sample, flingerBoot).orEmpty()
        assertTrue(connected(mapped))
        assertTrue(connected(mapped.replace("$accepted\n$connect", "$connect\n$accepted")))
        for (bad in listOf(
            mapped.replace(manager, ""), mapped.replace(accepted, accepted.replace("17200", "17201")),
            mapped.replace(connect, connect.replace("role=9", "role=8")),
            mapped.replace("$connect\n$map", "$map\n$connect"), "$mapped\n$accepted",
            mapped.replace(map, map.replace("result=0", "result=-5")),
        )) assertFalse(connected(bad))
    }

    @Test
    fun flingerRegistrationsNeedNamedRepliesAfterTheManagerCheck() {
        fun detail(sample: String) = surfaceFlingerEvidence(sample, flingerBoot).orEmpty()
        val both = detail("$mapped\n$allowed\n$legacy\n$allowed\n$aidl")
        assertTrue("SurfaceFlinger 注册成功" in both && "SurfaceFlingerAIDL 注册成功" in both)
        assertTrue("未验证首帧" in both)
        assertFalse("SurfaceFlinger 注册成功" in detail("$mapped\n$allowed\n$aidl"))
        assertFalse("注册成功" in detail("$mapped\n$allowed\n${flinger}composer_declared_reply method=9 result=0"))
        for (bad in listOf(
            "$mapped\n$aidl", "$mapped\n$aidl\n$allowed", "$mapped\n$allowed\n$aidl\n$aidl",
            "$mapped\n$allowed\n${sm}flinger_disconnect result=0\n$aidl",
            "$mapped\n$allowed\nOPENAVM_FLINGER pid=21090 exit_group=1\n$aidl",
            "$mapped\n$allowed\n${aidl.replace("21090", "21091")}",
            "$mapped\n$allowed\n${aidl.replace("method=5", "method=9")}",
            "$mapped\n$allowed\n${aidl.replace("result=0", "result=-5")}",
        )) assertFalse("注册成功" in detail(bad))
    }

    private val child = "OPENAVM_IPC pid=21102 role=7 step="
    private val sequence = listOf(
        server("forked"), server("startup"), server("domain"),
        sm + "connected result=21102", child + "connect result=0", child + "map result=0",
        server("library"), sm + "allow_server_dumper_add result=0",
        child + "server_dumper_add_reply method=5 result=0",
    )

    @Test
    fun serverDumperRequiresTheSameManagerAndACompleteSuccessfulCall() {
        val sample = manager + "\n" + prepared + "\n" + sequence.joinToString("\n")
        fun confirmed(text: String, log: String = boot): Boolean =
            "system_server_dumper 注册成功回执" in requireNotNull(zygoteExecution(text, log))
        assertTrue(confirmed(sample))
        assertTrue("未确认服务就绪" in requireNotNull(zygoteExecution(sample, boot)))
        assertTrue(confirmed("$sample\n${server("exit")}"))
        for (event in sequence) assertFalse(confirmed(sample.replace(event, "")))
        assertFalse(confirmed(sample, launch))
        assertFalse(confirmed(sample, "$boot\n<6>init: Service 'servicemanager' (pid 17200) exited"))
        assertFalse(confirmed(sample.replace("pid=17200 role", "pid=17201 role")))
        assertFalse(confirmed(sample.replace("pid=21102 role", "pid=21103 role")))
        assertFalse(confirmed(sample.replace("method=5 result=0", "method=5 result=-8")))
        assertFalse(confirmed(sample.replace("method=5", "method=4")))
        assertFalse(confirmed("$sample\n${sequence.last()}"))
        assertFalse(confirmed(sample.replace(sequence.last(), server("exit") + "\n" + sequence.last())))
        assertFalse(confirmed(sample.replace(sequence[7], "") + "\n" + sequence[7]))
    }

    private val apexBoot = "<6>init: ... started service 'apexd' has pid 17210\n$boot"
    private val apex = "OPENAVM_IPC pid=17210 role=2 step="
    private val daemon = listOf(
        "OPENAVM_APEX pid=17210 mode=daemon check=0 ns=68607807586305",
        "OPENAVM_APEX pid=17210 mode=daemon claimed=1",
        "OPENAVM_EXEC pid=17210 context=u:r:apexd:s0 secure=1",
        sm + "connected result=17210", apex + "connect result=0", apex + "map result=0",
        sm + "allow_apex_add result=0", apex + "apex_reply method=5 result=0",
    )
    private val replies = listOf(
        child + "protolog_add_reply method=5 result=0",
        child + "protolog_config_add_reply method=5 result=0",
        sm + "allow_server_find_apex result=0",
        child + "server_apex_find_reply method=2 result=0",
        child + "server_apex_handle result=0",
        apex + "server_apex_active_receive result=0",
        child + "server_apex_active_reply method=7 result=0",
        child + "server_apex_reported_count result=44",
        child + "compat_add_reply method=5 result=0",
        child + "native_compat_add_reply method=5 result=0",
    )
    private val bootstrap = (listOf(policy, manager) + daemon + (apex + "apex_reply method=14 result=0") +
        prepared.substringAfter('\n') + sequence + replies).joinToString("\n")

    @Test
    fun fiveRegistrationsAndApexCountRequireTheSameUninterruptedBinderChain() {
        val log = apexBoot
        val sample = bootstrap
        val text = "首批 5 项服务注册成功，APEX 查询返回 44 项"
        fun confirmed(events: String, kernel: String = log) = text in zygoteExecution(events, kernel).orEmpty()
        assertTrue(confirmed(sample))
        val failure = child + "server_failed_reply result=-5"
        val end = "$failure\n${server("exit")}\n${sm}system_server_disconnect result=0"
        val closed = requireNotNull(zygoteExecution("$sample\n$end", log))
        assertTrue(text in closed && "子进程已退出，未确认服务就绪" in closed)
        for (event in daemon + sequence + replies) {
            assertFalse(event, confirmed(sample.replace(event, "")))
            assertFalse(event, confirmed("$sample\n$event"))
        }
        for (event in replies) {
            assertFalse(event, confirmed(sample.replace(event, event.replace("pid=", "pid=9"))))
            assertFalse(event, confirmed(sample.replace(event, event.replace("role=", "role=9"))))
            assertFalse(event, confirmed(sample.replace(event, event.substringBefore("result=") + "result=-8")))
        }
        for (stop in listOf(
            failure, server("exit"), sm + "system_server_disconnect result=0", sm + "apex_disconnect result=-1",
            "OPENAVM_ZYGOTE pid=21077 exit_group=1 thread=main",
        )) assertFalse(confirmed(sample.replace(replies.last(), "$stop\n${replies.last()}")))
        assertFalse(confirmed(sample, boot))
        assertFalse(confirmed(sample, "$log\n<6>init: Service 'apexd' (pid 17210) exited"))
        assertFalse(confirmed(sample.replace("mode=daemon", "mode=snapshotde")))
        assertFalse(confirmed(sample.replace("method=7", "method=6")))
        assertFalse(confirmed(sample.replace("result=44", "result=43")))
        assertFalse(confirmed(sample.replace(replies[1], "") + "\n" + replies[1]))
        assertFalse(confirmed("$sample\n$TRUNCATED_EVIDENCE"))
    }

    private val calls = listOf(
        child + "batterystats_add_reply method=5 result=0",
        child + "appops_add_reply method=5 result=0",
        child + "dataloader_add_reply method=5 result=0",
    )
    private val ams = (listOf(bootstrap, server("meminfo_open")) + calls).joinToString("\n")

    @Test
    fun amsPublicationsRequireThreeConsecutiveRepliesAfterTheSameChildOpenedMeminfo() {
        val open = server("meminfo_open")
        val sample = ams
        val text = "AMS 已发布电池统计和应用操作服务，数据加载服务已注册"
        fun confirmed(events: String) = text in zygoteExecution(events, apexBoot).orEmpty()
        val failure = child + "server_failed_reply result=-5"
        val later = listOf(
            child + "suspend_find_reply method=2 result=0", child + "suspend_handle result=0",
            failure, server("exit"), sm + "system_server_disconnect result=0",
        )
        val detail = requireNotNull(zygoteExecution((listOf(sample) + later).joinToString("\n"), apexBoot))
        assertTrue(text in detail && "首批 5 项服务注册成功" in detail && "子进程已退出，未确认服务就绪" in detail)
        assertFalse("共 5 项" in detail)
        assertTrue(confirmed(sample))
        assertFalse(confirmed(bootstrap))
        assertFalse(confirmed(sample.replace(replies.last(), "")))
        assertFalse(confirmed(sample.replace(open, open.replace("21077", "21078"))))
        assertFalse(confirmed(sample.replace(open, "") + "\n$open"))
        assertFalse(confirmed(sample.replace(calls.first(), "") + "\n" + calls.first()))
        for (event in calls + open) {
            assertFalse(event, confirmed(sample.replace(event, "")))
            assertFalse(event, confirmed("$sample\n$event"))
            assertFalse(event, confirmed(sample.replace(event, event.replace("21102", "21103"))))
        }
        for (call in calls) {
            assertFalse(confirmed(sample.replace(call, call.replace("role=7", "role=2"))))
            assertFalse(confirmed(sample.replace(call, call.replace("method=5", "method=2"))))
            assertFalse(confirmed(sample.replace(call, call.replace("result=0", "result=-8"))))
        }
        for (stop in later) assertFalse(confirmed(sample.replace(calls.last(), "$stop\n${calls.last()}")))
        assertFalse(confirmed("$sample\n$TRUNCATED_EVIDENCE"))
    }

    private val suspendBoot = "<6>init: ... started service 'system_suspend' has pid 17212\n$apexBoot"
    private val provider = "OPENAVM_IPC pid=17212 role=8 step="
    private val suspendSetup = listOf(
        "OPENAVM_EXEC pid=17212 context=u:r:system_suspend:s0 secure=1",
        sm + "connected result=17212", provider + "connect result=0", provider + "map result=0",
        provider + "suspend_ctl_add_reply method=5 result=0",
        provider + "suspend_internal_add_reply method=5 result=0",
        provider + "suspend_add_reply method=5 result=0",
    )
    private val lock = listOf(
        provider + "wakelock_acquire_receive result=0",
        child + "wakelock_acquire_reply method=1 result=0",
        child + "wakelock_handle result=0",
    )
    private val power = child + "power_add_reply method=5 result=0"

    @Test
    fun displayEventReceiptsBelongToOneZygoteChildAndOneLiveSurfaceFlinger() {
        val display = listOf(
            child + "flinger_find_reply method=2 result=0",
            child + "flinger_handle result=0",
            child + "display_add_reply method=5 result=0",
        )
        val connection = listOf(
            child + "display_connection_reply method=2 result=0",
            child + "display_connection_handle result=0",
        )
        val channel = listOf(
            sm + "display_fd_taken result=0", sm + "display_fd_taken result=1",
            sm + "display_fd_installed result=0", sm + "display_fd_installed result=1",
            child + "display_channel_reply method=1 result=0", child + "display_channel_pair result=0",
        )
        val start = listOf(mapped, allowed, aidl, prepared.removePrefix("$trace\n")) + sequence + power
        val sample = start + display + connection + channel
        fun report(events: List<String>) = surfaceFlingerEvidence(events.joinToString("\n"), flingerBoot).orEmpty()
        val latest = report(sample)
        val concurrent = start + display.take(2) + connection + display.last() + channel
        assertEquals(latest, report(concurrent))
        val ids = listOf(child + "physical_displays_reply method=6 result=0", child + "physical_display_count result=1")
        assertTrue("Guest 枚举到一个显示器" in report(concurrent + ids))
        assertFalse("Guest 枚举到一个显示器" in report(concurrent + ids.reversed()))
        assertFalse("Guest 枚举到一个显示器" in report(concurrent + ids.last()))
        assertFalse("已接收显示事件通道" in report(concurrent + display.last()))
        val info = listOf(
            child + "display_token_reply method=7 result=0",
            child + "display_token_handle result=0",
            child + "display_static_info_reply method=12 result=0",
            child + "display_dynamic_info_reply method=13 result=0",
        )
        val modes = listOf(
            child + "desired_mode_specs_reply method=50 result=0",
            child + "mode_token_returned result=0",
        )
        val failed = child + "desired_mode_specs_failed method=50 result=-5"
        assertTrue("显示模式查询返回成功" in report(concurrent + ids + info + modes))
        assertFalse("显示模式查询返回成功" in report(concurrent + ids + info + modes.first()))
        assertFalse("显示模式查询返回成功" in report(concurrent + ids + info + modes.reversed()))
        assertTrue("显示模式查询事务失败" in report(concurrent + ids + info + failed))
        for (line in info) assertFalse("显示模式查询返回成功" in report(concurrent + ids + (info - line) + modes))
        assertFalse("显示模式查询返回成功" in report(concurrent + ids + info + failed + modes))
        val complete = concurrent + ids + info + modes
        val brightness = child + "display_brightness_support_reply method=54 result=0"
        val rejected = child + "display_brightness_support_failed method=54 result=-5"
        val answer = child + "display_brightness_supported result="
        assertTrue("报告不支持亮度控制" in report(complete + brightness + (answer + "0")))
        assertTrue("报告支持亮度控制" in report(complete + brightness + (answer + "1")))
        assertTrue("亮度能力查询事务失败" in report(complete + rejected))
        assertFalse("亮度控制" in report(complete + rejected + (answer + "0")))
        assertFalse("亮度控制" in report(complete + brightness + (answer + "2")))
        assertFalse("亮度控制" in report(complete + brightness))
        assertFalse("亮度控制" in report(complete + (answer + "1") + brightness))
        assertFalse("亮度控制" in report(complete.dropLast(1) + brightness + (answer + "1")))
        for (text in listOf("已注册 display", "已取得显示事件连接句柄", "已接收显示事件通道的两个描述符", "未验证 VSync", "未验证首帧")) {
            assertTrue(latest, text in latest)
        }
        val registered = report(start + display)
        assertTrue("已注册 display" in registered && "显示事件连接句柄" !in registered)
        val noConnection = report(start + display + (child + "display_connection_failed method=2 result=-5"))
        assertTrue("显示事件连接事务失败" in noConnection && "显示事件连接句柄" !in noConnection)
        val noPair = report(start + display + connection + (child + "display_channel_failed method=1 result=-5"))
        assertTrue("显示事件通道事务失败" in noPair && "已接收显示事件通道" !in noPair)
        for (line in sample) assertFalse(line, "已接收显示事件通道" in report(sample - line))
        val pending = start + display + connection
        for (bad in listOf(
            pending + channel.reversed(),
            pending + channel.map { it.replace("display_fd_", "buffer_") },
            pending + channel.map { it.replace("pid=17200", "pid=17201") },
            pending + channel.map { it.replace("pid=21102", "pid=21101") },
            pending + channel.map { it.replace("method=1", "method=2") },
            pending + channel.map { it.replace("channel_pair result=0", "channel_pair result=-5") },
            pending + channel.take(4) + (sm + "display_fd_revoked result=0") + channel.takeLast(2),
            pending + server("exit") + channel, pending + (sm + "system_server_disconnect result=0") + channel,
            pending + (sm + "flinger_disconnect result=0") + channel,
            pending + (sm + "display_fd_taken result=0") + channel,
            sample + TRUNCATED_EVIDENCE, sample + policy, sample + server("forked"),
        )) assertFalse("已接收显示事件通道" in report(bad))
    }

    private val powerTrace = (listOf(ams.replace(server("forked"), (suspendSetup + server("forked")).joinToString("\n")),
        child + "suspend_find_reply method=2 result=0", child + "suspend_handle result=0") +
        lock + lock + lock + power).joinToString("\n")

    @Test
    fun eitherConnectionPeerMayLogFirstButBothMustPrecedeMap() {
        fun confirmed(trace: String) = "电源服务已注册" in zygoteExecution(trace, suspendBoot).orEmpty()
        var reversed = powerTrace
        for ((pid, prefix) in listOf("17210" to apex, "21102" to child, "17212" to provider)) {
            val accepted = sm + "connected result=$pid"
            val connected = prefix + "connect result=0"
            val mapped = prefix + "map result=0"
            val pair = "$accepted\n$connected"
            assertTrue(pair in reversed)
            reversed = reversed.replace(pair, "$connected\n$accepted")
            assertTrue(confirmed(reversed))
            assertFalse(confirmed(reversed.replace("$accepted\n$mapped", "$mapped\n$accepted")))
            assertFalse(confirmed(reversed.replace(accepted, "$accepted\n$accepted")))
            assertFalse(confirmed(reversed.replace(accepted, accepted.replace("17200", "17201"))))
        }
    }

    @Test
    fun concurrentServiceInventoryQueryDoesNotReplaceAPowerReply() {
        val reply = child + "server_debug_info_reply method=16 result=0"
        fun registered(sample: String) = "电源服务已注册" in zygoteExecution(sample, suspendBoot).orEmpty()
        assertTrue(registered(powerTrace.replace(power, "$reply\n$power")))
        assertFalse(registered(powerTrace.replace(power, reply)))
        assertFalse(registered(powerTrace.replaceFirst(lock[1], reply)))
        for (bad in listOf(reply.replace("16 ", "7 "), reply.replace("=0", "=-5"))) {
            assertFalse(registered(powerTrace.replace(power, "$bad\n$power")))
        }
    }

    @Test
    fun aFailedBinderReplyAfterThreeLocksDoesNotConfirmPowerOrNameTheFailedCall() {
        val failure = child + "server_failed_reply result=-5"
        val failed = powerTrace.replace(power, failure)
        val text = "Guest 已获取唤醒锁，随后 Binder 调用失败，未确认电源服务注册"
        fun detail(trace: String) = zygoteExecution(trace, suspendBoot).orEmpty()
        val observed = detail("$failed\n${server("exit")}")
        assertTrue(text in observed && "电源服务已注册" !in observed)
        for (bad in listOf(
            failed.replace(failure, ""),
            failed.replace(failure, failure.replace("21102", "21103")),
            failed.replace(failure, "$failure\n$failure"),
            failed.replace(failure, "${server("exit")}\n$failure"),
            failed.replaceFirst(lock[0], ""),
            failed.replaceFirst(lock[1], ""),
            failed.replaceFirst(lock[2], ""),
            "$failed\n$TRUNCATED_EVIDENCE",
        )) assertFalse(text in detail(bad))
    }

    @Test
    fun powerRequiresTheOriginalSuspendServiceAndAllThreeGuestWakeLockHandles() {
        val text = "Guest 已获取唤醒锁，电源服务已注册"
        fun confirmed(trace: String, log: String = suspendBoot) = text in zygoteExecution(trace, log).orEmpty()
        val late = "${child}suspend_ctl_find_reply method=2 result=0\n${child}server_failed_reply result=-5"
        assertTrue(confirmed("$powerTrace\n$late\n${server("exit")}"))
        assertFalse(confirmed(powerTrace, apexBoot))
        assertFalse(confirmed(powerTrace, "$suspendBoot\n<6>init: Service 'system_suspend' (pid 17212) exited"))
        assertFalse(confirmed(powerTrace, suspendBoot.replace("17212", "17213")))
        for (event in suspendSetup + lock + power) {
            assertFalse(event, confirmed(powerTrace.replaceFirst(event, "")))
            assertFalse(event, confirmed(powerTrace.replaceFirst(event, "$event\n$event")))
        }
        for (bad in listOf(
            powerTrace.replace("pid=17212 role=8", "pid=17213 role=8"),
            powerTrace.replaceFirst("role=8", "role=7"),
            powerTrace.replaceFirst("u:r:system_suspend:s0", "u:r:system_server:s0"),
            powerTrace.replaceFirst(lock[1], lock[1].replace("method=1", "method=2")),
            powerTrace.replaceFirst(lock[2], lock[2].replace("result=0", "result=-5")),
            powerTrace.replaceFirst(lock.joinToString("\n"), lock.reversed().joinToString("\n")),
            powerTrace.replace(power, power.replace("result=0", "result=-8")),
            powerTrace.replace(power, "${sm}suspend_disconnect result=0\n$power"),
            powerTrace.replace(power, "${server("exit")}\n$power"),
            "$powerTrace\n$TRUNCATED_EVIDENCE",
        )) assertFalse(confirmed(bad))
    }

    @Test
    fun missingSurfaceFlingerRequiresMatchingClientAndInitControlFailures() {
        val caller = "<6>servicemanager: Caller(pid=21102,uid=1000,sid=u:r:system_server:s0) "
        val missing = caller + "Since 'SurfaceFlingerAIDL' could not be found trying to start it as a lazy AIDL service."
        val failed = caller + "Tried to start aidl service SurfaceFlingerAIDL as a lazy service, but was unable to."
        val init = "<3>init: Control message: Could not find 'aidl/SurfaceFlingerAIDL' " +
            "for ctl.interface_start from pid: 17200 (unknown process)"
        val sample = "$missing\n$failed\n$suspendBoot\n$init"
        val text = "缺少 SurfaceFlingerAIDL"
        val twice = "$missing\n$failed\n$sample\n$init"
        val detail = requireNotNull(zygoteExecution(powerTrace, twice))
        assertTrue(text in detail && "未确认服务就绪" in detail)
        for (bad in listOf(
            sample.replace(missing, ""), sample.replace(failed, ""), sample.replace(init, ""),
            sample.replace("pid=21102", "pid=21103"), sample.replace("uid=1000", "uid=1001"),
            sample.replace("sid=u:r:system_server:s0", "sid=u:r:zygote:s0"),
            sample.replace("from pid: 17200", "from pid: 17201"),
            "$failed\n$missing\n$suspendBoot\n$init", "$init\n$missing\n$failed\n$suspendBoot",
            "$sample\n$init",
        )) assertFalse(text in zygoteExecution(powerTrace, bad).orEmpty())
    }

    @Test
    fun reportsOnlyObservedServerStagesEvenAfterAnEarlyExit() {
        val before = "$zygoteExec\n${preparations.first()}\n" + preparations.joinToString("\n")
        val fork = "$before\n${server("forked")}"
        val startup = "$fork\n${server("startup")}"
        val domain = "$startup\n${server("domain")}"
        val library = "$domain\n${server("library")}"
        val summary = requireNotNull(zygoteExecution(library, launch))
        assertTrue("已派生 system_server 子进程（PID 21102）" in summary)
        assertTrue("system_server_startup 域" in summary && "切换至 system_server 域" in summary)
        assertTrue("已打开系统服务原生库" in summary && "未确认服务就绪" in summary)
        assertFalse("已退出" in summary)
        for (sample in listOf(fork, startup, domain, library)) {
            val exit = requireNotNull(zygoteExecution("$sample\n${server("exit")}", launch))
            assertTrue("子进程已退出" in exit && "未确认服务就绪" in exit)
            assertEquals(sample != fork, "system_server_startup 域" in exit)
            assertEquals(sample == domain || sample == library, "切换至 system_server 域" in exit)
            assertEquals(sample == library, "已打开系统服务原生库" in exit)
        }
        for (bad in listOf(
            "$domain\n${server("exit")}\n${server("library")}",
            "$fork\n${server("domain")}\n${server("startup")}\n${server("library")}",
            library.replace("pid=21102 parent=21077 event=startup", "pid=21103 parent=21077 event=startup"),
            library.replace("parent=21077 event=domain", "parent=21078 event=domain"),
            "$library extra=1",
        )) assertFalse("已打开系统服务原生库" in requireNotNull(zygoteExecution(bad, launch)))
    }

    @Test
    fun serverForkRequiresParentExecutionAndCompleteOrderedPreparations() {
        val fork = server("forked")
        val sample = "$prepared\n$fork"
        val invalid = buildList {
            for (event in preparations) {
                add(sample.replace(event, ""))
                add(sample.replace(event, event.replace("21077", "21078")))
                add(sample.replace(event, "") + "\n$event")
            }
            add(sample.replace("bound_sockets=2", "bound_sockets=1"))
            add(sample.replace("parent=21077", "parent=21078"))
            for (pid in listOf("15974", "16538", "21077", "0", "021102")) add(sample.replace("21102", pid))
            add("$sample\n$fork")
            add("$sample extra=1")
            add("$fork\n$prepared")
            add("$prepared\n${server("startup")}\n$fork")
            add("$prepared\nOPENAVM_ZYGOTE pid=21077 exit_group=1 thread=main\n$fork")
            add("$prepared\nOPENAVM_ZYGOTE pid=21077 java=zygote_fatal class_id=00000000\n$fork")
        }
        for (bad in invalid) assertFalse(bad, "已派生" in requireNotNull(zygoteExecution(bad, launch)))
        assertNull(zygoteExecution("$sample\n$TRUNCATED_EVIDENCE", launch))
        assertNull(zygoteExecution(sample, kernel))
    }

    @Test
    fun zygoteNeedsMatchingSecureExecAndReportsItsOwnExit() {
        val command = "<6>init: ... started service 'zygote' has pid 21077"
        val end = "<6>init: Service 'zygote' (pid 21077) exited with status 1"
        val launch = "$kernel\n$command\n$end"
        val event = "OPENAVM_EXEC pid=21077 context=u:r:zygote:s0 secure=1"
        val sample = "$trace\n$event"
        assertEquals("已执行 Zygote 入口（PID 21077），退出码 1", zygoteExecution(sample, launch))
        assertNull(zygoteExecution(trace, launch))
        assertNull(zygoteExecution(sample, "$command\n$kernel"))
        assertNull(zygoteExecution("$sample\n$event", launch))
        assertNull(zygoteExecution(sample.replace("21077", "21078"), launch))
        assertNull(zygoteExecution("$sample\n$TRUNCATED_EVIDENCE", launch))
    }

    @Test
    fun requiresOneSnapshotChildAndItsActualExitCode() {
        assertEquals(0, snapshotDeExitCode(trace, kernel))
        assertEquals(127, snapshotDeExitCode(trace, kernel.replace("status 0", "status 127")))
        for (bad in listOf(
            "$trace\n$TRUNCATED_EVIDENCE", "$policy\n$exec\n$check", "$trace\n$exec",
            trace.replace("snapshotde", "daemon"), trace.replace("secure=1", "secure=0"),
            trace.replace("15974", "16538"), trace.replace("16538", "16539"),
        )) assertNull(snapshotDeExitCode(bad, kernel))
        for (bad in listOf(
            "$start\n$action", "$exit\n$start", "$start\n$kernel", "$kernel\n$exit",
            kernel.replace("pid 16538", "pid 16539"), kernel.replace("status 0", "status 256"),
        )) assertNull(snapshotDeExitCode(trace, bad))
    }

    @Test
    fun signingFailureIsIndependentFromReadyAndZygoteAction() {
        val values = mapOf(
            "odsign.key.done" to "1",
            "odsign.verification.done" to "1",
            "odsign.verification.success" to "0",
            "init.svc.apexd-snapshotde" to "stopped",
            "apexd.status" to "ready",
            "init.svc.zygote" to "未设置或为空",
        )
        val snapshot = BootSnapshot(values)
        assertEquals("odsign 校验失败（odsign.verification.success=0）", snapshot.signingFailure)
        val summary = snapshot.summary(kernel)
        assertTrue("APEX 服务报告就绪（apexd.status=ready）" in summary)
        assertTrue("init 已处理 zygote-start 动作" in summary)
        assertTrue("尚未确认 Zygote 运行" in summary)
        assertFalse(summary.any { "校验通过" in it })
        val result = verifyGuestResult(GuestTask.START_INIT, GuestOutput(143, "", true, trace), "", kernel)
        assertTrue(result.orEmpty().contains("已处理 zygote-start 动作，未确认 Android 启动完成"))
    }

    @Test
    fun partialEvidenceDoesNotProveVerificationOrProcessLiveness() {
        val partial = BootSnapshot(mapOf("odsign.verification.done" to "1", "apexd.status" to "activated"))
        assertNull(partial.signingFailure)
        assertTrue("odsign 校验已结束，结果未确认" in partial.summary(""))
        assertFalse(zygoteStartReached("prefix $action"))
        assertFalse(zygoteStartReached("<6>init: Command 'start statsd' action=zygote-start"))
        val snapshot = BootSnapshot(partial.values + mapOf(
            "odsign.verification.success" to "1", "init.svc.zygote" to "running",
        ))
        assertNull(snapshot.signingFailure)
        assertTrue("odsign 报告校验通过" in snapshot.summary(action))
        assertTrue("Zygote 属性为 running，尚未核实进程" in snapshot.summary(action))
    }
}
