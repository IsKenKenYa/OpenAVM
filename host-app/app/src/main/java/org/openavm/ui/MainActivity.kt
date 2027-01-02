package org.openavm.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.SharedPreferences
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import org.openavm.BuildConfig
import org.openavm.R
import org.openavm.userspace.GuestGpuSettings
import org.openavm.userspace.GuestNetworkSettings
import org.openavm.userspace.UserspaceGuest
import org.openavm.userspace.inspectGsiInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.edit
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.openavm.avf.AvfEnvironmentProbe
import org.openavm.avf.AvfGrantCommands
import org.openavm.avf.MicrodroidCheck
import org.openavm.nativebridge.NativeEnvelopeParser
import org.openavm.nativebridge.OpenAvmNativeBridge
import org.openavm.nativebridge.QuirkDecisionModel
import org.openavm.service.NativeSessionService
import org.openavm.service.VmSupervisorService
import org.openavm.storage.ImageSlot
import org.openavm.storage.RomSafImporter
import org.openavm.ui.theme.OpenAvmTheme
import org.openavm.userspace.UserspaceCard
import org.openavm.userspace.AppOsRuntime
import org.openavm.userspace.AppOsSource
import org.openavm.userspace.AppOsFrameCap
import org.openavm.userspace.AppOsInput
import org.openavm.userspace.AppOsGpuDisplay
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

internal data class GsiBackendStatus(@StringRes val headline: Int, @StringRes val label: Int)

internal fun gsiBackendStatus(backend: String, protectedVmSupported: Boolean): GsiBackendStatus =
    when (backend) {
        "userspace_fallback" -> GsiBackendStatus(
            if (protectedVmSupported) R.string.flow_backend_protected else R.string.flow_backend_unavailable,
            R.string.flow_backend_b,
        )
        "avf_awaiting_one_time_grant" ->
            GsiBackendStatus(R.string.flow_backend_grant, R.string.flow_backend_pending)
        "avf_hardware" -> GsiBackendStatus(R.string.flow_backend_ready, R.string.flow_backend_hardware)
        else -> GsiBackendStatus(R.string.flow_backend_unrecognized, R.string.flow_backend_unknown)
    }

@get:StringRes
private val ImageSlot.titleRes: Int
    get() = when (this) {
        ImageSlot.KERNEL -> R.string.flow_image_kernel
        ImageSlot.INITRD -> R.string.flow_image_initrd
        ImageSlot.SYSTEM_GSI -> R.string.flow_image_system
        ImageSlot.VENDOR_EROFS -> R.string.flow_image_vendor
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

private const val START_FULLSCREEN = "start_fullscreen"
private const val SELECTED_OTA = "selected_ota_id"
private const val NATIVE_SESSION_PREFS = "openavm_native_session"
private const val ACTIVE_TOKEN = "active_token"
private const val NOTIFICATION_ASKED = "notification_asked"

@Composable
private fun previewScreen(fullscreen: Boolean): AppOsScreen {
    val window = LocalWindowInfo.current.containerSize
    if (fullscreen) return AppOsScreen.fit(window.width, window.height)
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
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var page by rememberSaveable { mutableStateOf(HomePage.HOME) }
    var returnPage by rememberSaveable { mutableStateOf(HomePage.HOME) }
    var restoring by remember { mutableStateOf(true) }

    var host by remember { mutableStateOf<HostProbe?>(null) }
    val coreVersion = host?.coreVersion.orEmpty()
    val quirkDecision = host?.decision
    val protectedVmSupported = host?.protectedVmSupported == true
    val canManageVm = host?.canManageVm == true
    var checkStatus by remember { mutableStateOf("") }
    var stopMicrodroid by remember { mutableStateOf<CompletableDeferred<Unit>?>(null) }
    var statusMessage by remember(resources.configuration.locales) { mutableStateOf(resources.getString(R.string.flow_probe_start)) }
    val busy = remember { mutableStateOf(true) }
    var isBusy by busy
    val rom = remember { RomPanelState(context.applicationContext, scope, busy) }
    var pendingSlotName by rememberSaveable { mutableStateOf(ImageSlot.SYSTEM_GSI.name) }
    val importedPaths = remember { mutableStateMapOf<ImageSlot, String>() }
    var importMessage by rememberSaveable { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    val hasGsi = ImageSlot.SYSTEM_GSI in importedPaths
    val prepared = rom.prepared.filter { it.bootable }
    var displaySettings by remember { mutableStateOf<SharedPreferences?>(null) }
    var selectedOta by rememberSaveable { mutableStateOf<String?>(null) }
    val ota = prepared.firstOrNull { it.id == selectedOta } ?: if (hasGsi) null else prepared.firstOrNull()
    val source = ota?.let { AppOsSource.Ota(it.id, framework = it.pinnedFramework) } ?: AppOsSource.Gsi
    // A picker result must not silently install to a different instance after recreation.
    var apkDestination by rememberSaveable { mutableStateOf<String?>(null) }
    var apkRead by remember { mutableStateOf<Job?>(null) }
    var apkProgress by remember { mutableStateOf<Int?>(null) }
    var fileDestination by rememberSaveable { mutableStateOf<String?>(null) }
    val destination = ota?.id ?: "gsi"
    var userspace by remember(destination) { mutableStateOf(UserspaceState()) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Android can run a foreground service without drawer access. In-app Stop stays available.
    }
    var reclaimed by remember { mutableStateOf(false) }
    LaunchedEffect(destination, reclaimed) {
        if (reclaimed && !userspace.running) {
            userspace = userspace.copy(notice = resources.getString(R.string.start_session_reclaimed))
        }
    }
    var guestCheck by remember { mutableStateOf<Job?>(null) }
    var guestFrame by remember { mutableStateOf<GuestFrame?>(null) }
    var guestInput by remember { mutableStateOf<AppOsInput?>(null) }
    var activeSession by remember { mutableStateOf<AppOsSession?>(null) }
    var trimCached by remember(destination, revision, activeSession) { mutableStateOf(false) }
    val savedGpu = remember { mutableStateMapOf<String, String>() }
    var cachedGpu by remember { mutableStateOf<GuestGpuSettings?>(null) }
    // The pinned framework uses hardware-only wallpaper and blur effects, also
    // when starting to install an APK. Other images retain their existing default.
    val defaultGpu = cachedGpu.takeIf { ota?.pinnedFramework == true }
    var gpu by remember(destination, revision, activeSession, restoring, defaultGpu) {
        mutableStateOf(if (activeSession == null) GuestGpuSettings.read(savedGpu, destination, defaultGpu) else null)
    }
    var rememberGpu by remember(destination, revision, activeSession, restoring, defaultGpu) { mutableStateOf(gpu != null) }
    var networkPrefs by remember { mutableStateOf<SharedPreferences?>(null) }
    val networkChoices = remember { mutableStateMapOf<String, Boolean>() }
    val internet = GuestNetworkSettings.read(networkChoices, destination)
    fun saveNetwork(choice: GuestNetworkSettings) {
        val entries = choice.entries(destination)
        networkChoices.putAll(entries)
        networkPrefs?.edit { entries.forEach { (key, value) -> putBoolean(key, value) } }
    }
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
        if (page == next) return
        if (page == HomePage.DIAGNOSTICS) stopMicrodroid?.complete(Unit)
        if (next == HomePage.DIAGNOSTICS) returnPage = page
        page = next
    }
    fun selectSystem(otaId: String?) {
        if (selectedOta != otaId) {
            selectedOta = otaId
            displaySettings?.edit { putString(SELECTED_OTA, otaId) }
        }
        navigate(HomePage.HOME)
    }
    var pendingApk by remember { mutableStateOf<GuestApk?>(null) }
    var installStatus by remember { mutableStateOf<GuestInstallStatus?>(null) }
    var fitScreen by rememberSaveable { mutableStateOf(true) }
    val hostView = LocalView.current
    // Large SAF reads can outlast the display timeout. Only the visible
    // activity keeps the screen on, including while extraction can be cancelled.
    if (activeSession != null || rom.cancelText != null) {
        DisposableEffect(hostView) {
            val previous = hostView.keepScreenOn
            hostView.keepScreenOn = true
            onDispose { hostView.keepScreenOn = previous }
        }
    }
    val display = hostView.display
    val configuration = LocalConfiguration.current
    val mode = display?.mode
    val sameResolution = remember(display, mode, configuration) {
        if (mode == null) emptyList() else display.supportedModes
            .filter { it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight }
    }
    val peakMode = sameResolution.maxByOrNull { it.refreshRate } ?: mode
    val peakHz = peakMode?.refreshRate ?: 0f
    var startFullscreen by remember { mutableStateOf(false) }
    val frameCaps = remember { mutableStateMapOf<String, AppOsFrameCap>() }
    val chosenCap = frameCaps[destination] ?: AppOsFrameCap.DISPLAY
    val frameCap = if (chosenCap.availableAt(peakHz)) chosenCap else AppOsFrameCap.DISPLAY
    fun selectRate(cap: AppOsFrameCap) {
        frameCaps[destination] = cap
        displaySettings?.edit { putString(destination, cap.name) }
    }
    fun forgetGpu(slot: String) {
        val key = GuestGpuSettings.key(slot)
        savedGpu.remove(key)
        displaySettings?.edit { remove(key) }
    }
    fun rememberGpuForSystem(enabled: Boolean) {
        rememberGpu = enabled
        if (!enabled && defaultGpu != null) {
            val key = GuestGpuSettings.key(destination)
            savedGpu[key] = GuestGpuSettings.OFF
            displaySettings?.edit { putString(key, GuestGpuSettings.OFF) }
        } else if (!enabled) forgetGpu(destination)
    }
    // The launch switches are consumed before the first frame. Keep showing the mode
    // handed to the renderer until the session ends, including while importing an APK.
    val screen = activeSession?.screen ?: if (fitScreen) previewScreen(startFullscreen) else AppOsScreen.LEGACY
    val rate = frameCap.windowRate(peakHz)
    val hz = if (frameCap.fps > 0) frameCap.fps else if (rate > 0f) kotlin.math.round(rate).toInt().coerceIn(10, 240) else 60
    val phone = mode?.let {
        AppOsGpuDisplay.physical(it.physicalWidth, it.physicalHeight, configuration.densityDpi, display.rotation, hz)
    }
    val window = LocalWindowInfo.current.containerSize
    val runningDesktop = activeSession?.desktop
    val nativeGpu = runningDesktop?.let {
        phone != null && it.width == phone.width && it.height == phone.height
    } ?: (gpu?.physical == true)
    val desktop = runningDesktop ?: when {
        gpu == null -> null
        nativeGpu && phone != null -> phone
        startFullscreen && fitScreen -> AppOsGpuDisplay.fitted(screen, hz).fitWindow(window.width, window.height)
        else -> AppOsGpuDisplay.fitted(screen, hz)
    }?.copy(vulkan = gpu?.vulkan == true)
    guestFrame?.let { frame ->
        // Starting a session clears the one-shot GPU switches. Only the running
        // session's direct surface frame (no bitmap) identifies a GPU desktop.
        val retryRate = if (frame.bitmap == null && mode != null) {
            val seamless = mode.alternativeRefreshRates
            chosenCap.retryRate(peakHz, sameResolution.map { it.refreshRate }
                .filter { hz -> hz == mode.refreshRate || seamless.any { it == hz } })
        } else 0f
        GuestPreview(frame, guestInput, androidx.lifecycle.compose.LocalLifecycleOwner.current, installStatus,
            rate, startFullscreen && installStatus == null,
            peakModeId = peakDisplayVote(rate, peakHz, peakMode?.modeId ?: 0), retryRate = retryRate) {
            activeSession?.requestStop() ?: guestCheck?.cancel()
        }
    }

    suspend fun releaseApk(apk: GuestApk) {
        try {
            discardGuestApk(context.applicationContext, apk)
        } catch (err: Exception) {
            Log.e("OpenAVM", "APK 缓存清理失败", err)
            userspace = userspace.copy(error = listOf(userspace.error, resources.getString(R.string.flow_apk_cleanup))
                .filter(String::isNotBlank).joinToString(" "))
        }
    }

    fun startUserspace(
        includePolicy: Boolean, includeGraphics: Boolean, native: Boolean = false,
        apk: GuestApk? = null,
    ) {
        if (isBusy || restoring) return
        val image = importedPaths[ImageSlot.SYSTEM_GSI]
        if (image == null && (!native || ota == null)) return
        if (apk != null && apkDestination != destination) return
        // Freeze the selected system's options before activeSession resets one-shot controls.
        val gpuMode = if (native) desktop else null
        val trim = native && apk == null && trimCached
        val gpuKey = GuestGpuSettings.key(destination)
        val saveGpu = if (gpuMode != null && rememberGpu) {
            GuestGpuSettings.selected(nativeGpu && phone != null, gpuMode.vulkan)
        } else null
        val stopped = resources.getString(if (native) R.string.flow_vm_ended else R.string.flow_probe_stopped)
        isBusy = true
        installStatus = apk?.let { GuestInstallStatus.PENDING }
        if (apk != null) pendingApk = null
        var nativeSession: AppOsSession? = null
        guestCheck = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (native) {
                    val session = AppOsSession(screen, gpuMode, preparation = coroutineContext.job)
                    NativeSessionService.start(context.applicationContext, session)
                    activeSession = session
                    nativeSession = session
                    reclaimed = false
                    val askPermission = withContext(Dispatchers.IO) {
                        val prefs = context.getSharedPreferences(NATIVE_SESSION_PREFS, Context.MODE_PRIVATE)
                        val ask = !prefs.getBoolean(NOTIFICATION_ASKED, false) &&
                            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        if (!prefs.edit().putString(ACTIVE_TOKEN, session.token).commit()) {
                            Log.w("OpenAVM", "无法保存原生会话回收标记")
                        }
                        ask
                    }
                    if (askPermission && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        withContext(Dispatchers.IO) {
                            context.getSharedPreferences(NATIVE_SESSION_PREFS, Context.MODE_PRIVATE)
                                .edit { putBoolean(NOTIFICATION_ASKED, true) }
                        }
                    }
                    if (gpuMode != null) {
                        gpu = null
                        rememberGpu = false
                    }
                    // Consume the previous success before starting the renderer, including across process death.
                    if (saveGpu != null) {
                        if (defaultGpu == null) savedGpu.remove(gpuKey) else savedGpu[gpuKey] = GuestGpuSettings.OFF
                        val prefs = requireNotNull(displaySettings)
                        val consumed = withContext(Dispatchers.IO) {
                            if (defaultGpu != null) prefs.edit().putString(gpuKey, GuestGpuSettings.OFF).commit()
                            else !prefs.contains(gpuKey) || prefs.edit().remove(gpuKey).commit()
                        }
                        check(consumed) {
                            resources.getString(R.string.settings_gpu_reset_failed)
                        }
                    }
                    AppOsRuntime.run(
                        context.applicationContext, source,
                        session = session,
                        frameCap = frameCap,
                        trimCached = trim,
                        network = internet.enabled,
                        regionalProbe = internet.useRegionalProbe,
                        onFrame = { runId, bitmap ->
                            val current = guestFrame
                            if (current != null && current.runId == runId && current.bitmap === bitmap) {
                                current.display?.takeIf { it.imageAlpha != 0 }?.postInvalidateOnAnimation()
                            } else {
                                guestFrame = bitmap?.let { GuestFrame(runId, it, it.width, it.height) }
                            }
                        },
                        onInput = { input ->
                            guestInput = input
                            if (gpuMode != null) {
                                guestFrame = input?.let { GuestFrame(it.runId, null, gpuMode.width, gpuMode.height) }
                            }
                        },
                        apk = apk,
                        onInstall = { installStatus = it },
                        onCleanGpuStop = {
                            if (saveGpu != null) {
                                displaySettings?.edit { putString(gpuKey, saveGpu.name) }
                                savedGpu[gpuKey] = saveGpu.name
                            }
                        },
                    ) { userspace = if (it.running) it else it.stopped(native, stopped) }
                } else {
                    UserspaceCheck.run(context.applicationContext, File(requireNotNull(image)), includePolicy, includeGraphics) { userspace = it }
                }
            } catch (err: CancellationException) {
                userspace = userspace.stopped(native, stopped)
                throw err
            } catch (err: Exception) {
                Log.e("OpenAVM", "GSI 检查失败", err)
                userspace = userspace.copy(running = false, error = err.message ?: err.javaClass.simpleName)
            } catch (err: LinkageError) {
                Log.e("OpenAVM", "GSI 原生接口不可用", err)
                userspace = userspace.copy(running = false, error = resources.getString(R.string.flow_probe_gsi_error, err.message.orEmpty()))
            } finally {
                guestFrame = null
                guestInput = null
                activeSession = null
                nativeSession?.let { session ->
                    try {
                        withContext(NonCancellable + Dispatchers.IO) {
                            val prefs = context.getSharedPreferences(NATIVE_SESSION_PREFS, Context.MODE_PRIVATE)
                            if (prefs.getString(ACTIVE_TOKEN, null) == session.token &&
                                !prefs.edit().remove(ACTIVE_TOKEN).commit()
                            ) Log.w("OpenAVM", "无法清除原生会话回收标记")
                        }
                    } finally {
                        NativeSessionService.finish(context.applicationContext, session)
                    }
                }
                if (apk != null) {
                    val outcome = installStatus?.takeUnless { it == GuestInstallStatus.PENDING }
                        ?: GuestInstallStatus.UNCONFIRMED
                    val result = resources.getString(outcome.labelRes)
                    userspace = userspace.copy(
                        nativeStatus = "${apk.packageName} · $result\n${userspace.nativeStatus}",
                        notice = result,
                    )
                    releaseApk(apk)
                }
                guestCheck = null
                isBusy = false
            }
        }
    }

    val apkPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty() || isBusy || pendingApk != null) return@rememberLauncherForActivityResult
        if (apkDestination != destination) {
            userspace = UserspaceState(error = resources.getString(R.string.flow_apk_target))
            return@rememberLauncherForActivityResult
        }
        isBusy = true
        userspace = UserspaceState()
        apkProgress = 0
        apkRead = scope.launch {
            try {
                pendingApk = prepareGuestApk(context.applicationContext, uris, source) { apkProgress = it }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                Log.e("OpenAVM", "APK 导入失败", err)
                userspace = UserspaceState(error = resources.getString(R.string.flow_apk_error, err.message ?: err.javaClass.simpleName))
            } finally {
                apkProgress = null
                apkRead = null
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
    if (fileDestination == destination && (hasGsi || ota != null) && BuildConfig.APPOS_RUNTIME) {
        GuestFilesDialog(source) { fileDestination = null }
    }
    pendingApk?.let { apk ->
        GuestApkConfirmation(
            apk,
            source = source,
            online = internet.enabled,
            onConfirm = { open ->
                if (pendingApk === apk) {
                    startUserspace(false, false, native = true, apk = apk.copy(openAfterInstall = open))
                }
            },
            onDismiss = {
                if (pendingApk === apk) {
                    pendingApk = null
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { releaseApk(apk) }
                }
            },
        )
    }

    // 原生会话短暂后台时保持运行；检查任务仍在离开前台时取消。
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    stopMicrodroid?.complete(Unit)
                    if (activeSession != null) activeSession?.leavingForeground()
                    else guestCheck?.cancel()
                }
                Lifecycle.Event.ON_START -> activeSession?.returningToForeground()
                else -> Unit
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
        checkStatus = resources.getString(R.string.flow_microdroid_starting)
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
                checkStatus = resources.getString(R.string.flow_microdroid_error, err.javaClass.simpleName, err.message.orEmpty())
            } catch (err: LinkageError) {
                Log.e("OpenAVM", "AVF 运行时接口不可用", err)
                checkStatus = resources.getString(R.string.flow_avf_error, err.javaClass.simpleName, err.message.orEmpty())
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
                statusMessage = resources.getString(gsiBackendStatus(probe.decision.backend, probe.protectedVmSupported).headline)
            }.onFailure { err ->
                statusMessage = resources.getString(R.string.flow_probe_failed, err.message ?: resources.getString(R.string.flow_probe_check_libs))
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!NativeSessionService.active) {
            reclaimed = withContext(Dispatchers.IO) {
                val prefs = context.getSharedPreferences(NATIVE_SESSION_PREFS, Context.MODE_PRIVATE)
                prefs.contains(ACTIVE_TOKEN).also { if (it) prefs.edit { remove(ACTIVE_TOKEN) } }
            }
        }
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
        val (prefs, saved, availableMode) = withContext(Dispatchers.IO) {
            val preferences = context.getSharedPreferences("guest_display_rates", Context.MODE_PRIVATE)
            Triple(preferences, preferences.all, if (BuildConfig.GFX_DESKTOP) GuestGpuSettings.cachedMode(context.cacheDir) else null)
        }
        val (netPrefs, choices) = withContext(Dispatchers.IO) {
            val preferences = context.getSharedPreferences("guest_network", Context.MODE_PRIVATE)
            preferences to preferences.all
        }
        networkPrefs = netPrefs
        for ((key, value) in choices) {
            if (value is Boolean) networkChoices[key] = value
        }
        displaySettings = prefs
        cachedGpu = availableMode
        startFullscreen = saved[START_FULLSCREEN] == true
        for ((slot, value) in saved) {
            if (availableMode != null && slot.startsWith(GuestGpuSettings.PREFIX) && value is String) savedGpu[slot] = value
            AppOsFrameCap.entries.firstOrNull { it.name == value }?.let { frameCaps[slot] = it }
        }
        importedPaths.putAll(existing)
        rom.restore()
        val previous = selectedOta ?: saved[SELECTED_OTA] as? String
        selectedOta = rom.prepared.firstOrNull { it.bootable && it.id == previous }?.id
        restoring = false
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
        val slotName = resources.getString(targetSlot.titleRes)
        importMessage = resources.getString(R.string.flow_image_import, slotName)
        scope.launch {
            RomSafImporter.importFromUri(context, targetSlot, uri)
                .onSuccess { imported ->
                    importedPaths[targetSlot] = imported.localPath
                    if (targetSlot == ImageSlot.SYSTEM_GSI) {
                        forgetGpu("gsi")
                        userspace = UserspaceState()
                        selectedOta = null
                        displaySettings?.edit { remove(SELECTED_OTA) }
                        revision++
                    }
                    importMessage = resources.getString(
                        R.string.flow_image_imported, slotName, imported.report.format,
                        imported.report.fileSizeBytes / (1024 * 1024),
                    )
                }
                .onFailure { err ->
                    importMessage = resources.getString(R.string.flow_image_failed, err.message ?: resources.getString(R.string.flow_image_invalid))
                }
            isBusy = false
        }
    }

    // The full-screen dialog owns the preview. Do not animate a loading
    // indicator or draw the dashboard underneath it for the whole session.
    if (guestFrame != null) return

    @Composable fun ImportSlot(slot: ImageSlot) {
        val ready = slot in importedPaths
        val isGsi = slot == ImageSlot.SYSTEM_GSI
        ImageSource(
            title = if (isGsi && ready) gsiName else stringResource(slot.titleRes),
            isGsi = isGsi, ready = ready, busy = isBusy, current = isGsi && ota == null,
            useGsi = { selectSystem(null) },
        ) {
            pendingSlotName = slot.name
            safPicker.launch(arrayOf("*/*"))
        }
    }

    HomeScaffold(page, ::navigate, back = {
        navigate(if (page == HomePage.DIAGNOSTICS && BuildConfig.APPOS_RUNTIME) returnPage else HomePage.HOME)
    }) {
        if (restoring) {
            item(key = "loading") {
                Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center) {
                    ContainedLoadingIndicator()
                }
            }
        } else {
            if (page == HomePage.HOME) {
                val imported = hasGsi || ota != null
                if (BuildConfig.APPOS_RUNTIME && (prepared.size > 1 || (hasGsi && prepared.isNotEmpty()))) {
                    item(key = "switch_system") {
                        val choices = buildList<Pair<String?, Int>> {
                            if (hasGsi) add(null to R.string.flow_segment_gsi)
                            for (saved in prepared) {
                                val label = when {
                                    saved.pinnedFramework -> R.string.rom_framework_segment
                                    prepared.size > 1 -> R.string.rom_dp11_segment
                                    else -> R.string.flow_segment_rom
                                }
                                add(saved.id to label)
                            }
                        }
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            choices.forEachIndexed { index, (id, label) ->
                                SegmentedButton(
                                    shape = SegmentedButtonDefaults.itemShape(index, choices.size),
                                    selected = ota?.id == id,
                                    enabled = !isBusy,
                                    onClick = { selectSystem(id) },
                                ) { Text(stringResource(label)) }
                            }
                        }
                    }
                }
                item(key = "system") {
                    HomePanels(system = {
                        val title = when {
                            ota?.pinnedFramework == true -> stringResource(R.string.rom_framework_title)
                            ota != null -> stringResource(R.string.start_android)
                            hasGsi -> gsiName
                            else -> stringResource(R.string.flow_system_add)
                        }
                        SystemCard(title, imported, ota != null, isBusy, userspace,
                            onLaunch = {
                                startUserspace(false, false, native = true)
                            },
                            onCancel = { activeSession?.requestStop() ?: guestCheck?.cancel() },
                            navigate = ::navigate,
                        )
                        if (userspace.homeMessage.isNotBlank()) {
                            HomeNotice(userspace.homeMessage, userspace.error.isNotBlank(), isBusy) {
                                navigate(HomePage.DIAGNOSTICS)
                            }
                        }
                    }, details = {
                        if (!imported) {
                            SetupGuide()
                        } else if (BuildConfig.APPOS_RUNTIME) {
                            HomeActions(isBusy, desktop?.width ?: screen.width, desktop?.height ?: screen.height, frameCap, peakHz,
                                apkProgress = { apkProgress }, cancelRead = { apkRead?.cancel() },
                                onSelectApk = {
                                    apkDestination = destination
                                    apkPicker.launch(arrayOf("application/vnd.android.package-archive"))
                                },
                                onFiles = { fileDestination = destination },
                                network = internet.enabled,
                                onNetwork = { saveNetwork(internet.copy(enabled = it)) },
                                navigate = ::navigate,
                            )
                            Text(
                                stringResource(if (ota != null) R.string.flow_system_ota else R.string.flow_system_gsi),
                                modifier = Modifier.padding(horizontal = 8.dp),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            OutlinedButton(onClick = { navigate(HomePage.IMAGES) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.flow_system_manage))
                            }
                        }
                    })
                }
            }
            if (page == HomePage.OPTIONS) {
                item {
                    RunOptions(isBusy, screen, desktop, fitScreen, { fitScreen = it }, frameCap, ::selectRate, peakHz,
                        trimCached, { trimCached = it }, internet.enabled,
                        { saveNetwork(internet.copy(enabled = it)) }, internet.regionalProbe,
                        { saveNetwork(internet.copy(regionalProbe = it)) },
                        { enabled ->
                            gpu = if (enabled) GuestGpuSettings.FITTED else null
                            if (!enabled) rememberGpuForSystem(false)
                        }, phone,
                        nativeGpu, { gpu = GuestGpuSettings.selected(it, gpu?.vulkan == true) },
                        { gpu = GuestGpuSettings.selected(nativeGpu, it) },
                        rememberGpu, ::rememberGpuForSystem, startFullscreen, { enabled ->
                            startFullscreen = enabled
                            displaySettings?.edit { putBoolean(START_FULLSCREEN, enabled) }
                        })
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
                                        text = stringResource(R.string.flow_engine, coreVersion),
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
                        onCancel = { activeSession?.requestStop() ?: guestCheck?.cancel() })
                }
                if (protectedVmSupported) {
                    item(key = "microdroid_check") {
                        Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(stringResource(R.string.flow_microdroid_title), style = MaterialTheme.typography.titleLarge)
                                Text(
                                    stringResource(R.string.flow_microdroid_explain),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                if (checkStatus.isNotEmpty()) {
                                    Text(checkStatus, style = MaterialTheme.typography.bodyMedium)
                                }
                                val active = stopMicrodroid
                                if (!canManageVm) {
                                    Text(stringResource(R.string.flow_adb_explain), style = MaterialTheme.typography.bodySmall)
                                    Text("adb shell pm grant ${context.packageName} android.permission.MANAGE_VIRTUAL_MACHINE")
                                } else if (active != null) {
                                    Button(enabled = !active.isCompleted, onClick = { active.complete(Unit) }) {
                                        Text(stringResource(R.string.flow_vm_stop))
                                    }
                                } else {
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Button(enabled = !isBusy, onClick = { startMicrodroid(false) }) {
                                            Text(stringResource(R.string.flow_microdroid_start))
                                        }
                                        OutlinedButton(enabled = !isBusy, onClick = { startMicrodroid(true) }) {
                                            Text(stringResource(R.string.flow_microdroid_test))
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
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.flow_gsi_requirements),
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                PolicyRow(
                                    label = stringResource(R.string.flow_gsi_backend),
                                    value = stringResource(gsiBackendStatus(decision.backend, protectedVmSupported).label),
                                )
                                PolicyRow(label = stringResource(R.string.flow_host_soc), value = probe.socLabel)
                                PolicyRow(label = stringResource(R.string.flow_host_egl), value = probe.eglDriverLabel)
                                PolicyRow(label = stringResource(R.string.flow_hypervisor), value = hypervisorLabel(decision.hypervisor))
                                PolicyRow(label = stringResource(R.string.flow_cpu_topology), value = decision.cpuTopology)
                                PolicyRow(label = stringResource(R.string.flow_kernel_profile), value = decision.kernelProfile)
                                PolicyRow(label = stringResource(R.string.flow_memory), value = "${decision.recommendedGuestRamMib} MiB")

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
                                        Text(stringResource(R.string.flow_recheck))
                                    }
                                    if (decision.backend == "avf_awaiting_one_time_grant") {
                                        FilledTonalButton(
                                            onClick = {
                                                val cmd = AvfGrantCommands.buildOneTimeAdbGrantCommand(
                                                    context.packageName,
                                                )
                                                val cm = context.getSystemService(ClipboardManager::class.java)
                                                cm?.setPrimaryClip(ClipData.newPlainText("OpenAVM ADB Grant", cmd))
                                                statusMessage = resources.getString(R.string.flow_adb_copied)
                                            },
                                            shapes = ButtonDefaults.shapes(),
                                        ) {
                                            Text(stringResource(R.string.flow_adb_copy))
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
                                statusMessage = resources.getString(R.string.flow_avf_prepare)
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
                                                error(parsed.optString("error", resources.getString(R.string.flow_avf_required)))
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
                                        statusMessage = resources.getString(R.string.flow_avf_launch_error, err.message ?: resources.getString(R.string.flow_avf_image_check))
                                    }
                                }
                            },
                        ) {
                            Text(
                                text = stringResource(if (isBusy) R.string.flow_avf_busy else R.string.flow_avf_start),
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
                            Text(stringResource(R.string.flow_vm_window))
                        }
                    }
                }
            }
            if (page == HomePage.IMAGES || page == HomePage.DIAGNOSTICS) {
                if (page == HomePage.DIAGNOSTICS) item { SectionHeading(R.string.flow_avf_files) }
                if (importMessage.isNotEmpty()) item {
                    Text(importMessage, Modifier.padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (page == HomePage.DIAGNOSTICS) {
                items(ImageSlot.entries.filterNot { it == ImageSlot.SYSTEM_GSI }, key = { it.name }) { ImportSlot(it) }
            }
            if (page == HomePage.IMAGES) {
                item(key = "images") {
                    HomePanels(system = {
                        ImportSlot(ImageSlot.SYSTEM_GSI)
                        PreparedSystem(rom, currentId = ota?.id, busy = isBusy, onUse = ::selectSystem)
                    }, details = {
                        RomPackagePanel(rom, isBusy, verifyRom, onVerify = { verifyRom = it }) {
                            rom.clearSelection()
                            romPicker.launch(arrayOf("*/*"))
                        }
                    })
                }
            }
        }
    }
}

@Composable
private fun PolicyRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label, modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value, modifier = Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
