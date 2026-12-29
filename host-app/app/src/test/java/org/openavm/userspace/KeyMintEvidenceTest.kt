package org.openavm.userspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyMintEvidenceTest {
    private val kernel = """
        <6>init: ... started service 'servicemanager' has pid 31
        <6>init: ... started service 'openavm-keymint' has pid 32
        <6>init: ... started service 'keystore2' has pid 33
        <6>servicemanager: getDeviceHalManifest: Successfully processed VINTF information
        <6>servicemanager: getFrameworkHalManifest: Successfully processed VINTF information
    """.trimIndent()
    private val sm = "OPENAVM_IPC pid=31 role=1 step="
    private val km = "OPENAVM_IPC pid=32 role=4 step="
    private val ks = "OPENAVM_IPC pid=33 role=3 step="
    private val allow = sm + "allow_keymint_add result=0"
    private val registration = km + "keymint_add_reply method=5 result=0"
    private val enumeration = ks + "keymint_instances_reply method=10 result=0"
    private val manifest = ks + "keymint_instances_default result=0"
    private val pair = "$enumeration\n$manifest"
    private val lookup = ks + "keymint_lookup_reply method=3 result=0"
    private val find = sm + "allow_keystore_find_keymint result=0"
    private val handle = ks + "keymint_handle result=0"
    private val request = km + "keymint_request method=1 result=0"
    private val reply = ks + "keymint_call_reply method=1 result=0"
    private val trace = listOf(
        "OPENAVM_POLICY pid=30 version=33 generation=1",
        "OPENAVM_EXEC pid=31 context=u:r:servicemanager:s0 secure=1",
        "OPENAVM_EXEC pid=32 context=u:r:hal_keymint_system:s0 secure=1",
        "OPENAVM_EXEC pid=33 context=u:r:keystore:s0 secure=1",
        "OPENAVM_ACCESS pid=31 class=service_manager target=manager add=allow",
        "OPENAVM_BINDER pid=31 handle=1 event=manager_ext",
        "OPENAVM_BINDER pid=31 handle=1 event=looper",
        "OPENAVM_BINDER pid=31 handle=1 event=poll_add",
        sm + "connected result=32",
        km + "connect result=0",
        km + "map result=0",
        ks + "connect result=0",
        sm + "connected result=33",
        ks + "map result=0",
        allow, registration, find,
        pair, lookup, handle, request, reply,
    ).joinToString("\n")
    @Test
    fun signingNeedsOrderedLookupAndAnActualKeystoreRequest() {
        val od = "OPENAVM_IPC pid=34 role=5 step="
        val k = "$kernel\n<6>init: ... started service 'odsign' has pid 34"
        val request = ks + "odsign_receive method=2 result=0"
        val session = listOf(
            trace, "OPENAVM_EXEC pid=34 context=u:r:odsign:s0 secure=1",
            sm + "connected result=34", od + "connect result=0", od + "map result=0",
            sm + "allow_odsign_find_keystore result=0", od + "odsign_lookup_reply method=3 result=0",
            od + "odsign_handle result=0", request,
        ).joinToString("\n")
        assertEquals(listOf("Guest 已执行 odsign", "keystore2 已收到 odsign 的跨进程 Binder 请求"),
            odsignEvidence(session, k))
        for (incomplete in listOf(
            session.substringBefore(request), session.replace("allow_odsign", "other"),
            session.replace("odsign_handle result=0", "odsign_handle result=-1"),
            session.replace("method=3 result=0", "method=3 result=-8"), session.replace(request, "untrusted $request"),
        )) assertEquals(listOf("Guest 已执行 odsign"), odsignEvidence(incomplete, k))
        assertTrue(odsignEvidence("$session\n$TRUNCATED_EVIDENCE", k).isEmpty())
        assertTrue(odsignEvidence(session, k.replace("pid 34", "pid 33")).isEmpty())
        val failure = session.substringBefore(request) + "OPENAVM_ODSIGN pid=34 event=key_init_failed"
        val exit = "$k\n<6>init: Service 'odsign' (pid 34) exited with status 0"
        assertEquals(listOf("Guest odsign 已退出，退出码 0", "odsign 报告签名密钥初始化失败"),
            odsignEvidence(failure, exit))
    }

    private val registered = "Guest 软件 KeyMint 注册收到 servicemanager 正常回复"
    private val declared = "keystore2 查到 KeyMint 默认实例声明"
    private val received = "keystore2 已取得 KeyMint 的跨进程 Binder 句柄"
    private val called = "keystore2 跨进程调用 KeyMint getHardwareInfo 收到正常回复"

    @Test
    fun separatesRegistrationDeclarationLookupAndCall() {
        assertEquals(listOf(registered), keyMintEvidence(trace.substringBefore(find), kernel))
        assertEquals(listOf(registered, declared), keyMintEvidence(trace.substringBefore(handle), kernel))
        assertEquals(listOf(registered, declared, received), keyMintEvidence(trace.substringBefore(request), kernel))
        assertEquals(listOf(registered, declared, received, called), keyMintEvidence(trace, kernel))
        assertEquals(listOf(registered, declared, received, called), keyMintEvidence(
            trace.replace(lookup, "$lookup\n$find\n$lookup").replace(allow, "$allow\n$allow"), kernel,
        ))
        assertTrue(keyMintEvidence("OPENAVM_KEYMINT_V1 software=1 local=1 ping=0", kernel).isEmpty())
    }

    @Test
    fun keepsServiceExitAndChannelErrorsDistinctFromAnObservedCall() {
        val stopped = "$kernel\n<6>init: Service 'openavm-keymint' (pid 32) exited with status 24 oneshot"
        assertEquals(listOf("Guest KeyMint 已退出，退出码 24"), keyMintEvidence(trace, stopped))
        val fault = sm + "ioctl_fault peer=3 tid=30968 cmd=c0306201 kind=closed phase=data op=read error=-32 result=-14"
        val observed = keyMintEvidence("$trace\n$fault", kernel)
        assertTrue(observed.any { "keystore2" in it && "error=-32" in it && "result=-14" in it })
        assertTrue(called in observed)
        assertEquals(keyMintEvidence(trace, kernel), keyMintEvidence("$trace\n$fault untrusted", kernel))
    }

    @Test
    fun registrationRequiresUniqueLiveServiceAndManagerFromOneInit() {
        for (bad in listOf(
            kernel.replace("openavm-keymint", "other"), kernel.replace("pid 32", "pid 30"),
            kernel.replace("pid 32", "pid 31"), kernel.replace("pid 32", "pid 42"),
            "$kernel\n<6>init: ... started service 'openavm-keymint' has pid 32",
            "$kernel\n<6>init: ... started service 'servicemanager' has pid 31",
            "$kernel\n<6>init: Service 'openavm-keymint' (pid 32) exited with status 1",
            "$kernel\n<6>init: Service 'servicemanager' (pid 31) exited with status 1",
        )) assertFalse(registered in keyMintEvidence(trace, bad))
        for (bad in listOf(
            "$trace\n$TRUNCATED_EVIDENCE", trace.repeat(2), trace.replace("generation=1", "generation=2"),
            trace.replace("hal_keymint_system", "keystore"), trace.replace("secure=1", "secure=0"),
            trace.replace("poll_add", "closed"), trace.replace("connected result=32", "connected result=33"),
            trace.replace(km + "map result=0", km + "map result=-1"),
            trace.replace(allow, allow.replace("pid=31", "pid=41")),
            trace.replace("$allow\n$registration", "$registration\n$allow"),
            trace.replace(registration, registration.replace("method=5", "method=4")),
            trace.replace(registration, registration.replace("role=4", "role=3")),
            trace.replace(registration, registration.replace("result=0", "result=-1")),
            "$trace\n$registration", "$trace\n" + registration.replace("pid=32", "pid=34"),
        )) assertFalse(registered in keyMintEvidence(bad, kernel))
    }

    @Test
    fun preservesTheCallWhenKeystoreRepeatsTheSameEnumerationAfterwards() {
        // V2417A 0a9d0f81 的关键事件顺序，首次查询在获取句柄之前，另三次在设备调用后。
        val observed = listOf(
            trace.substringBefore(lookup).trimEnd(), lookup.replace("method=3", "method=4"), handle,
            ks + "keymint_descriptor_reply method=1598968902 result=0",
            ks + "keymint_version_reply method=16777215 result=0",
            ks + "keymint_version method=16777215 result=5",
            request, ks + "keymint_submitted method=1 result=0", reply, pair,
            ks + "compat_reply method=5 result=0", pair, ks + "apex_reply method=2 result=0",
            ks + "keymint_transport_reply method=18 result=0", pair,
        ).joinToString("\n")
        assertEquals(listOf(registered, declared, received, called), keyMintEvidence(observed, kernel))
        assertEquals(listOf(registered, declared), keyMintEvidence(observed.replaceFirst(pair, ""), kernel))
        assertEquals(listOf(registered, declared), keyMintEvidence(
            trace.replace("$pair\n$lookup\n$handle", "$enumeration\n$lookup\n$handle\n$manifest"), kernel,
        ))
    }

    @Test
    fun rejectsMissingVintfAndConflictingOrIncompleteInstanceLists() {
        assertEquals(listOf(registered), keyMintEvidence(trace, kernel.substringBeforeLast("\n")))
        assertEquals(listOf(registered), keyMintEvidence(trace, kernel.replace("pid 33", "pid 43")))
        for (bad in listOf(
            trace.replace("method=10", "method=11"), trace.replace("method=10 result=0", "method=10 result=1"),
            trace.replace(manifest, manifest.replace("role=3", "role=4")),
            trace.replace("keymint_instances_default", "keymint_instances_empty"),
            "$trace\n$manifest", "$trace\n" + ks + "keymint_instances_empty result=0",
            "$trace\n$enumeration", "$trace\n$manifest\n$enumeration",
            "$trace\n$enumeration\n$enumeration\n$manifest\n$manifest",
            "$trace\n" + pair.replace("default", "empty"), "$trace\n" + pair.replace("pid=33", "pid=44"),
            "$trace\n" + pair.replace("method=10", "method=11"), "$trace\n" + pair.replace("result=0", "result=-1"),
            trace.replace(ks + "connect result=0", ks + "connect result=-1"),
        )) assertEquals(listOf(registered), keyMintEvidence(bad, kernel))
    }

    @Test
    fun requiresAnActualHandleAfterAnAllowedLookup() {
        for (bad in listOf(
            trace.replace(find, ""), trace.replace(find, find.replace("pid=31", "pid=32")),
            trace.replace(handle, handle.replace("role=3", "role=4")),
            trace.replace(lookup, lookup.replace("method=3", "method=5")),
            trace.replace(lookup, lookup.replace("result=0", "result=1")),
            trace.replace("$lookup\n$handle", "$handle\n$lookup"), trace.replace(handle, "$handle\n$handle"),
            trace.replace("$lookup\n$handle", "$request\n$lookup\n$handle"),
        )) assertFalse(called in keyMintEvidence(bad, kernel))
    }

    @Test
    fun requiresDeviceRequestAndMatchingSuccessfulKeystoreReply() {
        for (bad in listOf(
            trace.replace(request, ""), trace.replace(reply, ""), trace.replace(request, request.replace("pid=32", "pid=42")),
            trace.replace(reply, reply.replace("role=3", "role=4")), trace.replace(reply, reply.replace("result=0", "result=-2")),
            trace.replace("$request\n$reply", "$reply\n$request"), trace.replace("method=1 ", "method=16777215 "),
            "$trace\n$reply", "$trace\n$request", "$trace\n$request\n" + reply.replace("result=0", "result=1"),
        )) {
            val result = keyMintEvidence(bad, kernel)
            assertTrue(received in result)
            assertFalse(called in result)
        }
    }
}
