package org.openavm.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.clickable
import androidx.compose.runtime.key
import org.openavm.BuildConfig
import org.openavm.userspace.RunOptions
import org.openavm.userspace.UserspaceGuest
import org.openavm.userspace.inspectGsiInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.openavm.avf.AvfEnvironmentProbe
import org.openavm.avf.AvfGrantCommands
import org.openavm.avf.MicrodroidCheck
import org.openavm.nativebridge.NativeEnvelopeParser
import org.openavm.nativebridge.OpenAvmNativeBridge
import org.openavm.nativebridge.QuirkDecisionModel
import org.openavm.service.VmSupervisorService
import org.openavm.storage.ImageSlot
import org.openavm.storage.RomSafImporter
import org.openavm.ui.theme.OpenAvmTheme
import org.openavm.userspace.UserspaceCard
import org.openavm.userspace.AppOsRuntime
import org.openavm.userspace.AppOsSource
import org.openavm.userspace.AppOsFrameCap
import org.openavm.userspace.AppOsInput
import org.openavm.userspace.AppOsScreen
import org.openavm.userspace.AppOsSession
import org.openavm.userspace.GuestApk
import org.openavm.userspace.GuestInstallStatus
import org.openavm.userspace.discardGuestApk
import org.openavm.userspace.prepareGuestApk
import org.openavm.userspace.UserspaceCheck
import org.openavm.userspace.UserspaceState

private const val DEFAULT_USERDATA_SIZE_BYTES = 2L * 1024L * 1024L * 1024L

private data class HostProbe(
    val coreVersion: String,
    val decision: QuirkDecisionModel,
    val protectedVmSupported: Boolean,
    val canManageVm: Boolean,
    val socLabel: String,
    val eglDriverLabel: String,
)

internal data class GsiBackendStatus(val headline: String, val label: String)

internal fun gsiBackendStatus(backend: String, protectedVmSupported: Boolean): GsiBackendStatus =
    when (backend) {
        "userspace_fallback" -> {
            val avf = if (protectedVmSupported) "AVF 仅支持受保护虚拟机" else "未检测到可用的 AVF"
            GsiBackendStatus("可用后端 B 检查 GSI · $avf", "后端 B · 启动检查")
        }
        "avf_awaiting_one_time_grant" ->
            GsiBackendStatus("AVF 等待一次性 ADB 授权 · 可用后端 B 检查 GSI", "AVF · 待授权")
        "avf_hardware" -> GsiBackendStatus("AVF 硬件与权限检查通过", "AVF · 硬件虚拟化")
        else -> GsiBackendStatus("无法识别后端，请重新探测", "未知")
    }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OpenAvmTheme {
                OpenAvmHomeScreen(lifecycle)
            }
        }
    }
}

@Composable
private fun previewScreen(): AppOsScreen {
    val window = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    return AppOsScreen.fromWindow(
        width = window.width,
        height = window.height,
        left = safe.getLeft(density, direction),
        top = safe.getTop(density),
        right = safe.getRight(density, direction),
        bottom = safe.getBottom(density),
        toolbar = with(density) { 48.dp.roundToPx() },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun OpenAvmHomeScreen(lifecycle: Lifecycle) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var page by rememberSaveable { mutableStateOf(HomePage.HOME) }

    var host by remember { mutableStateOf<HostProbe?>(null) }
    val coreVersion = host?.coreVersion.orEmpty()
    val quirkDecision = host?.decision
    val protectedVmSupported = host?.protectedVmSupported == true
    val canManageVm = host?.canManageVm == true
    var checkStatus by remember { mutableStateOf("") }
    var stopMicrodroid by remember { mutableStateOf<CompletableDeferred<Unit>?>(null) }
    var statusMessage by remember { mutableStateOf("正在探测宿主虚拟化能力") }
    val busy = remember { mutableStateOf(true) }
    var isBusy by busy
    val rom = remember { RomPanelState(context.applicationContext, scope, busy) }
    var pendingSlotName by rememberSaveable { mutableStateOf(ImageSlot.SYSTEM_GSI.name) }
    val importedPaths = remember { mutableStateMapOf<ImageSlot, String>() }
    var importMessage by rememberSaveable { mutableStateOf("") }
    var revision by remember { mutableStateOf(0) }
    val hasGsi = ImageSlot.SYSTEM_GSI in importedPaths
    val prepared = rom.prepared?.takeIf { !rom.storageError && it.pinnedDp11 }
    var selectedOta by rememberSaveable { mutableStateOf<String?>(null) }
    val ota = prepared?.takeIf { !hasGsi || selectedOta == it.id }
    val source = ota?.let { AppOsSource.Ota(it.id) } ?: AppOsSource.Gsi
    // A picker result must not silently install to a different instance after recreation.
    var apkDestination by rememberSaveable { mutableStateOf<String?>(null) }
    val destination = ota?.id ?: "gsi"
    var userspace by remember { mutableStateOf(UserspaceState()) }
    var guestCheck by remember { mutableStateOf<Job?>(null) }
    var guestFrame by remember { mutableStateOf<GuestFrame?>(null) }
    var guestInput by remember { mutableStateOf<AppOsInput?>(null) }
    var activeSession by remember { mutableStateOf<AppOsSession?>(null) }
    var trimCached by remember(destination, revision, activeSession) { mutableStateOf(false) }
    var network by remember(destination, revision, activeSession) { mutableStateOf(false) }
    var regionalProbe by remember(destination, revision, activeSession) { mutableStateOf(false) }
    var gsiName by remember(hasGsi, revision) { mutableStateOf("Android GSI") }
    // Read only the display name through the existing isolated parser. Launch verifies the image separately.
    LaunchedEffect(hasGsi, revision) {
        val path = importedPaths[ImageSlot.SYSTEM_GSI] ?: return@LaunchedEffect
        try {
            val result = UserspaceGuest.inspect(context, File(path))
            val release = inspectGsiInfo(result.envelope).release
            if (release.length <= 5) gsiName = "Android $release"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: Exception) {
            Log.w("OpenAVM", "无法读取 GSI 版本，保留通用名称", problem)
        }
    }
    fun navigate(next: HomePage) {
        if (page == HomePage.DIAGNOSTICS && next != page) stopMicrodroid?.complete(Unit)
        page = next
    }
    var pendingApk by remember { mutableStateOf<GuestApk?>(null) }
    var installStatus by remember { mutableStateOf<GuestInstallStatus?>(null) }
    var fitScreen by rememberSaveable { mutableStateOf(true) }
    val display = LocalView.current.display
    val peakHz = remember(display, LocalConfiguration.current) {
        val mode = display?.mode
        if (mode == null) 0f else display.supportedModes
            .filter { it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight }
            .maxOfOrNull { it.refreshRate } ?: mode.refreshRate
    }
    var displaySettings by remember { mutableStateOf<SharedPreferences?>(null) }
    val frameCaps = remember { mutableStateMapOf<String, AppOsFrameCap>() }
    val chosenCap = frameCaps[destination] ?: AppOsFrameCap.DISPLAY
    val frameCap = if (chosenCap.fps <= peakHz + 0.5f) chosenCap else AppOsFrameCap.DISPLAY
    fun selectRate(cap: AppOsFrameCap) {
        frameCaps[destination] = cap
        displaySettings?.edit()?.putString(destination, cap.name)?.apply()
    }
    val screen = if (fitScreen) previewScreen() else AppOsScreen.LEGACY
    guestFrame?.let { frame ->
        GuestPreview(frame, guestInput, androidx.lifecycle.compose.LocalLifecycleOwner.current, installStatus,
            frameCap.windowRate(peakHz)) {
            activeSession?.requestStop() ?: guestCheck?.cancel()
        }
    }

    suspend fun releaseApk(apk: GuestApk) {
        try {
            discardGuestApk(context.applicationContext, apk)
        } catch (err: Exception) {
            Log.e("OpenAVM", "APK 缓存清理失败", err)
            userspace = userspace.copy(error = userspace.error + " 未能清理临时 APK。")
        }
    }

    fun startUserspace(
        includePolicy: Boolean, includeGraphics: Boolean, native: Boolean = false,
        apk: GuestApk? = null, trimCached: Boolean = false, network: Boolean = false,
        regionalProbe: Boolean = false,
    ) {
        if (isBusy) return
        val image = importedPaths[ImageSlot.SYSTEM_GSI]
        if (image == null && (!native || ota == null)) return
        if (apk != null && apkDestination != destination) return
        isBusy = true
        installStatus = apk?.let { GuestInstallStatus.PENDING }
        if (apk != null) pendingApk = null
        guestCheck = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (native) {
                    val session = AppOsSession()
                    activeSession = session
                    AppOsRuntime.run(
                        context.applicationContext, source,
                        session = session,
                        screen = screen,
                        frameCap = frameCap,
                        trimCached = trimCached,
                        network = network,
                        regionalProbe = regionalProbe,
                        onFrame = { runId, bitmap ->
                            val current = guestFrame
                            if (current != null && current.runId == runId && current.bitmap === bitmap) {
                                current.display?.postInvalidateOnAnimation()
                            } else {
                                guestFrame = bitmap?.let { GuestFrame(runId, it) }
                            }
                        },
                        onInput = { guestInput = it },
                        apk = apk,
                        onInstall = { installStatus = it },
                    ) { userspace = it }
                } else {
                    UserspaceCheck.run(context.applicationContext, File(requireNotNull(image)), includePolicy, includeGraphics) { userspace = it }
                }
            } catch (err: CancellationException) {
                userspace = userspace.copy(running = false, error = listOf(userspace.error, "检查已停止")
                    .filter(String::isNotBlank).joinToString("\n"))
                throw err
            } catch (err: Exception) {
                Log.e("OpenAVM", "GSI 检查失败", err)
                userspace = userspace.copy(running = false, error = err.message ?: err.javaClass.simpleName)
            } catch (err: LinkageError) {
                Log.e("OpenAVM", "GSI 原生接口不可用", err)
                userspace = userspace.copy(running = false, error = "GSI 原生接口不可用 · ${err.message}")
            } finally {
                guestFrame = null
                guestInput = null
                activeSession = null
                if (apk != null) {
                    val outcome = installStatus?.takeUnless { it == GuestInstallStatus.PENDING }
                        ?: GuestInstallStatus.UNCONFIRMED
                    userspace = userspace.copy(
                        nativeStatus = "${apk.packageName} · ${outcome.label}\n${userspace.nativeStatus}",
                        notice = outcome.label,
                    )
                    releaseApk(apk)
                }
                guestCheck = null
                isBusy = false
            }
        }
    }

    val apkPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || isBusy || pendingApk != null) return@rememberLauncherForActivityResult
        if (apkDestination != destination) {
            userspace = UserspaceState(error = "目标实例已更改，请重新选择 APK。")
            return@rememberLauncherForActivityResult
        }
        isBusy = true
        userspace = UserspaceState(notice = "正在读取 APK 并检查签名信息…")
        scope.launch {
            try {
                pendingApk = prepareGuestApk(context.applicationContext, uri)
                userspace = UserspaceState()
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                Log.e("OpenAVM", "APK 导入失败", err)
                userspace = UserspaceState(error = "APK 导入失败 · ${err.message ?: err.javaClass.simpleName}")
            } finally {
                isBusy = false
            }
        }
    }
    LaunchedEffect(Unit) {
        try {
            awaitCancellation()
        } finally {
            pendingApk?.let { releaseApk(it) }
        }
    }
    pendingApk?.let { apk ->
        GuestApkConfirmation(
            apk,
            fromOta = ota != null,
            onConfirm = { if (pendingApk === apk) startUserspace(false, false, native = true, apk = apk) },
            onDismiss = {
                if (pendingApk === apk) {
                    pendingApk = null
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { releaseApk(apk) }
                }
            },
        )
    }

    // 轻量虚拟机只在本页前台运行，滚动导致卡片离开组合时不影响会话。
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                stopMicrodroid?.complete(Unit)
                guestCheck?.cancel()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun startMicrodroid(quickCheck: Boolean) {
        if (isBusy) return
        val stop = CompletableDeferred<Unit>()
        if (quickCheck) stop.complete(Unit)
        stopMicrodroid = stop
        isBusy = true
        checkStatus = "正在创建受保护虚拟机…"
        scope.launch {
            try {
                val result = MicrodroidCheck.run(context.applicationContext, stop) {
                    checkStatus = it
                }
                checkStatus = result.describe()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                Log.e("OpenAVM", "Microdroid 运行失败", err)
                checkStatus = "运行失败 · ${err.javaClass.simpleName} ${err.message.orEmpty()}"
            } catch (err: LinkageError) {
                Log.e("OpenAVM", "AVF 运行时接口不可用", err)
                checkStatus = "系统 AVF 接口不可用 · ${err.javaClass.simpleName} ${err.message.orEmpty()}"
            } finally {
                isBusy = false
                stopMicrodroid = null
            }
        }
    }

    fun refreshCapabilities() {
        isBusy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    OpenAvmNativeBridge.ensureLoaded().getOrThrow()
                    val ver = OpenAvmNativeBridge.nativeCoreVersion()
                    val capsJson = AvfEnvironmentProbe.collectCapabilitiesJson(context)
                    val caps = JSONObject(capsJson)
                    val envelope = OpenAvmNativeBridge.nativeResolveQuirksJson(capsJson)
                    val model = NativeEnvelopeParser.parseQuirkDecision(envelope).getOrThrow()
                    HostProbe(
                        coreVersion = ver,
                        decision = model,
                        protectedVmSupported = caps.optBoolean("has_avf_feature") &&
                            caps.optBoolean("supports_protected_vm"),
                        canManageVm = caps.optBoolean("has_manage_vm_permission"),
                        socLabel = hostSocLabel(model.socFamily, Build.MODEL, Build.DEVICE, caps.optString("soc_model")),
                        eglDriverLabel = hostEglDriverLabel(AvfEnvironmentProbe.hostEglDriver()),
                    )
                }
            }
            isBusy = false
            result.onSuccess { probe ->
                host = probe
                statusMessage = gsiBackendStatus(probe.decision.backend, probe.protectedVmSupported).headline
            }.onFailure { err ->
                statusMessage = "探测失败：${err.message ?: "请检查原生库加载状态"}"
            }
        }
    }

    LaunchedEffect(Unit) {
        val existing = withContext(Dispatchers.IO) {
            val imgDir = File(context.filesDir, "images")
            buildMap {
                ImageSlot.entries.forEach { slot ->
                    val file = File(imgDir, slot.fileName)
                    if (file.exists() && file.length() > 0L) {
                        put(slot, file.absolutePath)
                    }
                }
            }
        }
        val (prefs, saved) = withContext(Dispatchers.IO) {
            val preferences = context.getSharedPreferences("guest_display_rates", Context.MODE_PRIVATE)
            preferences to preferences.all
        }
        displaySettings = prefs
        for ((slot, value) in saved) {
            AppOsFrameCap.entries.firstOrNull { it.name == value }?.let { frameCaps[slot] = it }
        }
        importedPaths.putAll(existing)
        rom.restore()
        refreshCapabilities()
    }

    var verifyRom by rememberSaveable { mutableStateOf(false) }
    var selectedRom by remember { mutableStateOf<Uri?>(null) }
    val romPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        selectedRom = uri
    }
    // The picker can deliver its result during initial probing after activity recreation.
    LaunchedEffect(selectedRom, isBusy) {
        val uri = selectedRom ?: return@LaunchedEffect
        if (!isBusy) {
            selectedRom = null
            rom.inspect(uri, verifyRom)
        }
    }
    rom.pendingRemoval?.let { saved -> RomRemovalDialog(rom, saved) }

    val safPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val targetSlot = runCatching { ImageSlot.valueOf(pendingSlotName) }.getOrDefault(ImageSlot.SYSTEM_GSI)
        isBusy = true
        importMessage = "正在导入并校验 ${targetSlot.label}"
        scope.launch {
            RomSafImporter.importFromUri(context, targetSlot, uri)
                .onSuccess { imported ->
                    importedPaths[targetSlot] = imported.localPath
                    if (targetSlot == ImageSlot.SYSTEM_GSI) {
                        userspace = UserspaceState()
                        selectedOta = null
                        revision++
                    }
                    importMessage = "已导入 ${targetSlot.label}（${imported.report.format}，" +
                        "${imported.report.fileSizeBytes / (1024 * 1024)} MiB）"
                }
                .onFailure { err ->
                    importMessage = "导入失败：${err.message ?: "请重新选取有效镜像"}"
                }
            isBusy = false
        }
    }

    // The full-screen dialog owns the preview. Do not animate a loading
    // indicator or draw the dashboard underneath it for the whole session.
    if (guestFrame != null) return
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        topBar = { HomeBar(page, ::navigate) },
    ) { innerPadding ->
        LazyColumn(
            state = key(page) { rememberLazyListState() },
            modifier = Modifier
                .fillMaxSize()
                .consumeWindowInsets(innerPadding),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = innerPadding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (page == HomePage.HOME) {
                val imported = hasGsi || ota != null
                if (BuildConfig.APPOS_RUNTIME && hasGsi && prepared != null) {
                    item(key = "switch_system") {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            listOf("GSI 镜像", "卡刷包").forEachIndexed { index, label ->
                                SegmentedButton(
                                    shape = SegmentedButtonDefaults.itemShape(index, 2),
                                    selected = (ota != null) == (index == 1),
                                    enabled = !isBusy,
                                    onClick = {
                                        val next = if (index == 1) prepared.id else null
                                        if (selectedOta != next) {
                                            selectedOta = next
                                            userspace = UserspaceState()
                                        }
                                    },
                                ) { Text(label) }
                            }
                        }
                    }
                }
                item(key = "system") {
                    val title = when {
                        ota != null -> "Android 17"
                        hasGsi -> gsiName
                        else -> "添加系统"
                    }
                    SystemCard(title, imported, ota != null, isBusy, userspace,
                        onLaunch = {
                            startUserspace(false, false, native = true, trimCached = trimCached,
                                network = network, regionalProbe = network && regionalProbe)
                        },
                        onCancel = { activeSession?.requestStop() ?: guestCheck?.cancel() },
                        navigate = ::navigate,
                    )
                }
                if (userspace.homeMessage.isNotBlank()) {
                    item(key = "result") {
                        val failed = userspace.error.isNotBlank()
                        Text(
                            text = userspace.homeMessage.take(120) + if (isBusy) "" else "  ·  查看详情",
                            modifier = Modifier.fillMaxWidth().clickable(enabled = !isBusy) { navigate(HomePage.DIAGNOSTICS) }.padding(8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (BuildConfig.APPOS_RUNTIME && imported) {
                    item(key = "tools") {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            HomeActions(isBusy, screen, frameCap, peakHz,
                                onSelectApk = {
                                    apkDestination = destination
                                    apkPicker.launch(arrayOf("application/vnd.android.package-archive"))
                                },
                                network = network,
                                onNetwork = { network = it; if (!it) regionalProbe = false },
                                navigate = ::navigate,
                            )
                            Text(
                                if (ota != null) "应用和数据与 GSI 分开保存。切到后台将停止运行。"
                                else "仅支持 Android 17 DP11。切到后台将停止运行。",
                                modifier = Modifier.padding(horizontal = 8.dp),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else if (imported) {
                    item { OutlinedButton(onClick = { navigate(HomePage.IMAGES) }) { Text("管理系统镜像") } }
                }
            }
            if (page == HomePage.OPTIONS) {
                item {
                    RunOptions(isBusy, screen, fitScreen, { fitScreen = it }, frameCap, ::selectRate, peakHz,
                        trimCached, { trimCached = it }, network, regionalProbe, { regionalProbe = it })
                }
            }
            if (page == HomePage.DIAGNOSTICS) {
                item(key = "status_banner") {
                    val bannerColor = when (quirkDecision?.backend) {
                        "avf_hardware" -> MaterialTheme.colorScheme.primaryContainer
                        "avf_awaiting_one_time_grant" -> MaterialTheme.colorScheme.tertiaryContainer
                        null -> MaterialTheme.colorScheme.surfaceContainerHigh
                        else -> MaterialTheme.colorScheme.secondaryContainer
                    }
                    val contentColor = when (quirkDecision?.backend) {
                        "avf_hardware" -> MaterialTheme.colorScheme.onPrimaryContainer
                        "avf_awaiting_one_time_grant" -> MaterialTheme.colorScheme.onTertiaryContainer
                        null -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSecondaryContainer
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.extraLarge,
                        color = bannerColor,
                        contentColor = contentColor,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = statusMessage,
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                if (coreVersion.isNotBlank()) {
                                    Text(
                                        text = "引擎 $coreVersion",
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                }
                            }
                            if (isBusy) {
                                ContainedLoadingIndicator(modifier = Modifier.size(40.dp))
                            }
                        }
                    }
                }

                item(key = "userspace") {
                    UserspaceCard(hasGsi, isBusy, userspace, fromOta = ota != null,
                        onStart = { policy, graphics -> startUserspace(policy, graphics) },
                        onCancel = { guestCheck?.cancel() })
                }
                if (protectedVmSupported) {
                    item(key = "microdroid_check") {
                        Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text("Microdroid 受保护虚拟机", style = MaterialTheme.typography.titleLarge)
                                Text(
                                    "通过 Vsock 与轻量虚拟机通信。离开页面后自动关机。此模式不加载 GSI 或 Android 桌面。",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                if (checkStatus.isNotEmpty()) {
                                    Text(checkStatus, style = MaterialTheme.typography.bodyMedium)
                                }
                                val active = stopMicrodroid
                                if (!canManageVm) {
                                    Text("在电脑上执行以下命令后重新探测", style = MaterialTheme.typography.bodySmall)
                                    Text("adb shell pm grant ${context.packageName} android.permission.MANAGE_VIRTUAL_MACHINE")
                                } else if (active != null) {
                                    Button(enabled = !active.isCompleted, onClick = { active.complete(Unit) }) {
                                        Text("停止虚拟机")
                                    }
                                } else {
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Button(enabled = !isBusy, onClick = { startMicrodroid(false) }) {
                                            Text("启动 Microdroid")
                                        }
                                        OutlinedButton(enabled = !isBusy, onClick = { startMicrodroid(true) }) {
                                            Text("快速自检")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                host?.let { probe ->
                    val decision = probe.decision
                    item(key = "device_policy") {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.extraLarge,
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "自定义 GSI 启动条件",
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                PolicyRow(
                                    label = "GSI 后端",
                                    value = gsiBackendStatus(decision.backend, protectedVmSupported).label,
                                )
                                PolicyRow(label = "宿主处理器", value = probe.socLabel)
                                PolicyRow(label = "宿主 EGL 驱动配置", value = probe.eglDriverLabel)
                                PolicyRow(label = "Hypervisor", value = hypervisorLabel(decision.hypervisor))
                                PolicyRow(label = "CPU 拓扑", value = decision.cpuTopology)
                                PolicyRow(label = "内核档位", value = decision.kernelProfile)
                                PolicyRow(label = "内存预算", value = "${decision.recommendedGuestRamMib} MiB")

                                if (decision.diagnostics.isNotEmpty()) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                    decision.diagnostics.forEach { note ->
                                        Text(
                                            text = note,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }

                                Spacer(Modifier.height(4.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedButton(
                                        enabled = !isBusy,
                                        onClick = { refreshCapabilities() },
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text("重新探测")
                                    }
                                    if (decision.backend == "avf_awaiting_one_time_grant") {
                                        FilledTonalButton(
                                            onClick = {
                                                val cmd = AvfGrantCommands.buildOneTimeAdbGrantCommand(
                                                    context.packageName,
                                                )
                                                val cm = context.getSystemService(ClipboardManager::class.java)
                                                cm?.setPrimaryClip(ClipData.newPlainText("OpenAVM ADB Grant", cmd))
                                                statusMessage = "已复制一次性 ADB 授权命令，执行后点击“重新探测”"
                                            },
                                            shapes = ButtonDefaults.shapes(),
                                        ) {
                                            Text("复制授权命令")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "launch_actions") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Button(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = ButtonDefaults.MediumContainerHeight),
                            enabled = !isBusy && quirkDecision?.backend == "avf_hardware",
                            shapes = ButtonDefaults.shapes(),
                            onClick = {
                                val decision = quirkDecision ?: return@Button
                                isBusy = true
                                statusMessage = "正在准备可写数据盘与启动规格"
                                scope.launch {
                                    val prepared = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val userdata = File(context.filesDir, "instances/default/userdata.img")
                                            userdata.parentFile?.mkdirs()
                                            if (!userdata.exists() || userdata.length() == 0L) {
                                                RandomAccessFile(userdata, "rw").use { raf ->
                                                    raf.setLength(DEFAULT_USERDATA_SIZE_BYTES)
                                                }
                                            }

                                            val reqJson = JSONObject().apply {
                                                put("vm_name", "openavm_default")
                                                put("kernel_path", importedPaths[ImageSlot.KERNEL].orEmpty())
                                                put("kernel_profile", decision.kernelProfile)
                                                put("initrd_path", importedPaths[ImageSlot.INITRD].orEmpty())
                                                put("system_gsi_path", importedPaths[ImageSlot.SYSTEM_GSI].orEmpty())
                                                put("vendor_erofs_path", importedPaths[ImageSlot.VENDOR_EROFS].orEmpty())
                                                put("userdata_path", userdata.absolutePath)
                                                put("memory_mib", decision.recommendedGuestRamMib)
                                                put("display_width", 1080)
                                                put("display_height", 2400)
                                                put("display_dpi", 420)
                                                put("target_refresh_hz", 120)
                                            }.toString()

                                            val specEnvelope = OpenAvmNativeBridge.nativeBuildAvfLaunchSpecJson(
                                                reqJson,
                                                decision.rawDataJson,
                                            )
                                            val parsed = JSONObject(specEnvelope)
                                            if (parsed.optString("ok") != "true") {
                                                error(parsed.optString("error", "请先导入全部必需镜像"))
                                            }
                                            parsed.getJSONObject("data").toString()
                                        }
                                    }
                                    isBusy = false
                                    prepared.onSuccess { specJson ->
                                        val sessionId = System.nanoTime()
                                        val svcIntent = Intent(context, VmSupervisorService::class.java).apply {
                                            action = VmSupervisorService.ACTION_START_AVF
                                            putExtra(VmSupervisorService.EXTRA_LAUNCH_SPEC_JSON, specJson)
                                        }
                                        context.startForegroundService(svcIntent)
                                        val displayIntent = Intent(context, VmDisplayActivity::class.java).apply {
                                            putExtra(VmDisplayActivity.EXTRA_SESSION_ID, sessionId)
                                        }
                                        context.startActivity(displayIntent)
                                    }.onFailure { err ->
                                        statusMessage = "无法启动：${err.message ?: "请检查镜像完整性"}"
                                    }
                                }
                            },
                        ) {
                            Text(
                                text = if (isBusy) "准备中" else "启动 AVF 实例",
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }

                        OutlinedButton(
                            modifier = Modifier.heightIn(min = ButtonDefaults.MediumContainerHeight),
                            enabled = !isBusy,
                            shapes = ButtonDefaults.shapes(),
                            onClick = {
                                context.startActivity(Intent(context, VmDisplayActivity::class.java))
                            },
                        ) {
                            Text("显示窗口")
                        }
                    }
                }
            }
            if (page == HomePage.IMAGES || page == HomePage.DIAGNOSTICS) {
                if (page == HomePage.DIAGNOSTICS) item { Text("AVF 启动文件", style = MaterialTheme.typography.titleLarge) }
                if (importMessage.isNotEmpty()) item {
                    Text(importMessage, Modifier.padding(8.dp), style = MaterialTheme.typography.bodyMedium)
                }
                items(ImageSlot.entries.filter { (it == ImageSlot.SYSTEM_GSI) == (page == HomePage.IMAGES) }, key = { it.name }) { slot ->
                    val isReady = importedPaths[slot] != null
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        ),
                    ) {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            supportingContent = {
                                Text(
                                    text = if (isReady) "已导入" else "未导入",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isReady) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            },
                            trailingContent = {
                                FilledTonalButton(
                                    enabled = !isBusy,
                                    onClick = {
                                        pendingSlotName = slot.name
                                        safPicker.launch(arrayOf("*/*"))
                                    },
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(if (isReady) "替换" else "选取")
                                }
                            },
                        ) {
                            Text(
                                text = if (slot == ImageSlot.SYSTEM_GSI) "GSI 系统镜像" else slot.label,
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }
                }

            }
            if (page == HomePage.IMAGES) {
                item(key = "rom_inspect") {
                    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                        Column(Modifier.fillMaxWidth().padding(20.dp)) {
                            RomPackagePanel(rom, isBusy, verifyRom, onVerify = { verifyRom = it }, onUse = {
                                selectedOta = prepared?.id
                                userspace = UserspaceState()
                                navigate(HomePage.HOME)
                            }) {
                                rom.clearSelection()
                                romPicker.launch(arrayOf("*/*"))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PolicyRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
