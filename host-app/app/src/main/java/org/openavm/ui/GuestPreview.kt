// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.os.Trace
import android.view.Surface as AndroidSurface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.Window
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.openavm.R
import org.openavm.userspace.AppOsInput
import org.openavm.userspace.GuestInstallStatus
import org.openavm.userspace.GuestKey
import org.openavm.userspace.PeakRateTrial

@get:StringRes
internal val GuestInstallStatus.labelRes: Int
    get() = when (this) {
        GuestInstallStatus.PENDING -> R.string.start_pending
        GuestInstallStatus.COMMAND_OK -> R.string.start_command_ok
        GuestInstallStatus.OPEN_REQUESTED -> R.string.start_open_requested
        GuestInstallStatus.OPEN_FAILED -> R.string.start_open_failed
        GuestInstallStatus.REJECTED -> R.string.start_rejected
        GuestInstallStatus.UNCONFIRMED -> R.string.start_unconfirmed
        GuestInstallStatus.VERIFIED -> R.string.start_verified
        GuestInstallStatus.MISMATCH -> R.string.start_mismatch
    }

// GPU frames have geometry only. The software path keeps its fallback image.
internal class GuestFrame(val runId: String, val bitmap: Bitmap?, val width: Int, val height: Int) {
    var display: ImageView? = null
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GuestControl(
    @StringRes label: Int, @DrawableRes icon: Int,
    enabled: Boolean = true, topBar: Boolean = true, onClick: () -> Unit,
) {
    val text = stringResource(label)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
            if (topBar) TooltipAnchorPosition.Below else TooltipAnchorPosition.Above,
        ),
        tooltip = { PlainTooltip { Text(text) } },
        state = rememberTooltipState(),
    ) {
        IconButton(
            onClick = onClick, enabled = enabled, shapes = IconButtonDefaults.shapes(),
            modifier = if (topBar) Modifier else Modifier.widthIn(min = 64.dp),
        ) {
            Icon(painterResource(icon), text)
        }
    }
}

// Only the visible toolbar subscribes. Never pace the guest or recreate its surface
// from a rate reported by the OS, which may drop temporarily on a static screen.
@Composable
private fun HostDisplayRate() {
    val view = LocalView.current
    val display = view.display ?: return
    val manager = remember(view) { view.context.getSystemService(DisplayManager::class.java) } ?: return
    var hz by remember(display) { mutableIntStateOf(reportedHz(display.refreshRate)) }
    DisposableEffect(manager, display) {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayChanged(id: Int) {
                if (id == display.displayId) hz = reportedHz(display.refreshRate)
            }
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) {
                if (id == display.displayId) hz = 0
            }
        }
        if (Build.VERSION.SDK_INT >= 36) {
            manager.registerDisplayListener(view.context.mainExecutor,
                DisplayManager.EVENT_TYPE_DISPLAY_REFRESH_RATE or DisplayManager.EVENT_TYPE_DISPLAY_REMOVED,
                listener)
        } else {
            manager.registerDisplayListener(listener, null)
        }
        listener.onDisplayChanged(display.displayId)
        onDispose { manager.unregisterDisplayListener(listener) }
    }
    if (hz > 0) Text(stringResource(R.string.start_display_current_hz, hz),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1)
}

internal fun reportedHz(rate: Float): Int =
    if (rate.isFinite() && rate > 0f) kotlin.math.round(rate).toInt() else 0

// Use the panel's own mode only at its peak. A lower user cap is a rate
// preference and must not switch the display to the fastest mode.
internal fun peakDisplayVote(rate: Float, peak: Float, modeId: Int): Int =
    if (modeId > 0 && reportedHz(rate) > 60 && reportedHz(rate) == reportedHz(peak)) modeId else 0

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GuestControls(
    installStatus: GuestInstallStatus?, enabled: Boolean, press: (GuestKey) -> Unit,
    fullscreen: Boolean, expand: () -> Unit,
    stop: () -> Unit, content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize(), color = colors.surfaceContainer) {
        // Keep the AndroidView parent at the window origin. Removing inset
        // padding from that parent can leave a stale touch offset after a bar animation.
        val horizontal = WindowInsetsSides.Horizontal
        Column(Modifier.fillMaxSize()) {
            if (!fullscreen) Row(
                Modifier.fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(horizontal + WindowInsetsSides.Top))
                    .padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BoxWithConstraints(Modifier.weight(1f)) {
                    val title = stringResource(R.string.start_android)
                    if (maxWidth >= 96.dp * LocalDensity.current.fontScale) {
                        Column {
                            Text(title, style = MaterialTheme.typography.titleMediumEmphasized)
                            HostDisplayRate()
                        }
                    } else {
                        Icon(painterResource(R.drawable.ic_phone), title)
                    }
                }
                FullscreenButton(expand)
                GuestControl(R.string.start_wake, R.drawable.ic_light_mode, enabled) { press(GuestKey.WAKEUP) }
                GuestControl(R.string.start_power, R.drawable.ic_power, enabled) { press(GuestKey.POWER) }
                Spacer(Modifier.width(4.dp))
                FilledTonalButton(
                    onClick = stop, shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.errorContainer,
                        contentColor = colors.onErrorContainer),
                ) { Text(stringResource(R.string.start_stop)) }
            }
            if (!fullscreen) installStatus?.let {
                Text(stringResource(it.labelRes), Modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(horizontal))
                    .padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
                    style = MaterialTheme.typography.labelMedium)
            }
            content()
            if (!fullscreen) Row(
                Modifier.fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(horizontal + WindowInsetsSides.Bottom)),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                GuestControl(R.string.start_back, R.drawable.ic_arrow_back, enabled, topBar = false) { press(GuestKey.BACK) }
                GuestControl(R.string.start_home, R.drawable.ic_radio_button_unchecked, enabled, topBar = false) { press(GuestKey.HOME) }
                GuestControl(R.string.start_recents, R.drawable.ic_crop_square, enabled, topBar = false) { press(GuestKey.RECENTS) }
            }
        }
    }
}

@Composable
internal fun FullscreenButton(expand: () -> Unit) {
    GuestControl(R.string.start_fullscreen, R.drawable.ic_open_in_full, onClick = expand)
}

/** Scope immersive mode to the display window. Keep the host's system gestures available. */
@Composable
internal fun DisplaySystemBars(window: Window?, fullscreen: Boolean, owner: LifecycleOwner? = null) {
    val dark = isSystemInDarkTheme()
    val lifecycleOwner = owner ?: LocalLifecycleOwner.current
    DisposableEffect(window, fullscreen, dark, lifecycleOwner) {
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val bars = WindowInsetsCompat.Type.systemBars()
        fun apply() {
            controller?.apply {
                isAppearanceLightStatusBars = !dark && !fullscreen
                isAppearanceLightNavigationBars = !dark && !fullscreen
                if (fullscreen) {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(bars)
                } else {
                    show(bars)
                }
            }
        }
        apply()
        // The system may reset transient bar state while the window is hidden.
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) apply()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (fullscreen) {
                controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
                controller?.show(bars)
            }
        }
    }
}

@Composable
internal fun GuestPreview(
    frame: GuestFrame, input: AppOsInput?, owner: LifecycleOwner,
    installStatus: GuestInstallStatus? = null, windowRate: Float, startFullscreen: Boolean,
    peakModeId: Int = 0, retryRate: Float = 0f, stop: () -> Unit,
) {
    // Keep the same window, touch binding and SurfaceView across both layouts.
    var fullscreen by remember(frame.runId) { mutableStateOf(startFullscreen) }
    var retried by remember(frame.runId) { mutableStateOf(false) }
    Dialog(
        onDismissRequest = {
            if (fullscreen) fullscreen = false else input?.keyTap(frame.runId, GuestKey.BACK)
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false, dismissOnClickOutside = false, decorFitsSystemWindows = false,
        ),
    ) {
        val host = LocalView.current
        val window = (host.parent as? DialogWindowProvider)?.window
        // Only lower the host vote, never reconfigure the running Guest or save a new cap.
        LaunchedEffect(host, input, frame.runId, retryRate, peakModeId) {
            if (retried || retryRate == 0f || peakModeId == 0 || input == null) return@LaunchedEffect
            val trial = PeakRateTrial(SystemClock.elapsedRealtime())
            input.desktopPosts.filterNotNull().first { sample ->
                val active = host.hasWindowFocus() && host.isShown && input.displaySurface != null
                val appHz = if (active) reportedHz(host.display?.refreshRate ?: 0f) else 0
                trial.ready(sample, appHz)
            }
            retried = true
        }
        val retry = retried && retryRate > 0f
        val rate = if (retry) retryRate else windowRate
        val modeId = if (retry) 0 else peakModeId
        // A trace can start long after the peak-rate trial. Sample with the renderer
        // counters, including after a mode change or a return from the background.
        LaunchedEffect(host, input, frame.runId, rate) {
            input?.desktopPosts?.filterNotNull()?.collect {
                if (Trace.isEnabled()) {
                    val active = host.hasWindowFocus() && host.isShown && input.displaySurface != null
                    val hz = if (active) reportedHz(host.display?.refreshRate ?: 0f) else 0
                    Trace.setCounter("OpenAVM.app_hz", hz.toLong())
                    Trace.setCounter("OpenAVM.host_vote_hz", reportedHz(rate).toLong())
                }
            }
        }
        DisposableEffect(window, rate, modeId) {
            window?.let { WindowCompat.enableEdgeToEdge(it) }
            val oldMode = window?.attributes?.preferredDisplayModeId
            val oldRate = window?.attributes?.preferredRefreshRate
            val balanced = if (Build.VERSION.SDK_INT >= 35 && modeId != 0)
                window?.attributes?.isFrameRatePowerSavingsBalanced else null
            if (window != null && rate > 0f) {
                window.attributes = window.attributes.apply {
                    preferredDisplayModeId = modeId
                    preferredRefreshRate = rate
                    if (Build.VERSION.SDK_INT >= 35 && balanced != null) isFrameRatePowerSavingsBalanced = false
                }
            }
            onDispose {
                if (window != null && oldRate != null && oldMode != null && rate > 0f) {
                    window.attributes = window.attributes.apply {
                        preferredDisplayModeId = oldMode
                        preferredRefreshRate = oldRate
                        if (Build.VERSION.SDK_INT >= 35 && balanced != null) isFrameRatePowerSavingsBalanced = balanced
                    }
                }
            }
        }
        DisplaySystemBars(window, fullscreen, owner)
        GuestControls(installStatus, input != null, { input?.keyTap(frame.runId, it) },
            fullscreen, { fullscreen = true }, stop) {
            val context = LocalContext.current
            val view = remember(context) {
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    keepScreenOn = true
                }
            }
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(
                    if (fullscreen) WindowInsets(0, 0, 0, 0)
                    else WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
                ),
                contentAlignment = Alignment.Center,
            ) {
                if (input != null) GuestSurface(frame, input, view, rate, modeId != 0, owner)
                // Keep the transparent ImageView attached for touch and immediate fallback.
                val description = stringResource(R.string.start_screen)
                AndroidView(factory = { view }, modifier = Modifier.matchParentSize(),
                    update = { it.contentDescription = description })
            }
            DisposableEffect(view, frame) {
                if (frame.bitmap != null) {
                    view.setImageBitmap(frame.bitmap)
                } else {
                    // Let ImageView compute the same FIT_CENTER touch transform without allocating pixels.
                    view.setImageDrawable(GradientDrawable().apply {
                        setColor(android.graphics.Color.TRANSPARENT)
                        setSize(frame.width, frame.height)
                    })
                }
                frame.display = view
                onDispose { frame.display = null }
            }
            DisposableEffect(view, input, frame, owner) {
                val binding = input?.bind(view, frame.runId, frame.bitmap, owner)
                onDispose { binding?.close() }
            }
        }
    }
}

@Composable
private fun GuestSurface(
    frame: GuestFrame, input: AppOsInput, overlay: ImageView, windowRate: Float, peak: Boolean,
    owner: LifecycleOwner,
) {
    val width = frame.width
    val height = frame.height
    val software = frame.bitmap != null
    val layer = remember(overlay) {
        SurfaceView(overlay.context).apply {
            // Keep the same Surface across brief stops and layout changes. Direct
            // display can still have an EGL swap in flight; the software writer
            // detaches on ON_STOP and resumes through the bitmap fallback.
            setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
            holder.setFormat(PixelFormat.RGBA_8888)
        }
    }
    AndroidView(factory = { layer }, modifier = Modifier.aspectRatio(width.toFloat() / height))
    // Keep the same graphics producer and touch mapping while the display vote changes.
    LaunchedEffect(layer, input, windowRate, peak) {
        val compatibility = if (Build.VERSION.SDK_INT >= 36 && peak)
            AndroidSurface.FRAME_RATE_COMPATIBILITY_AT_LEAST else AndroidSurface.FRAME_RATE_COMPATIBILITY_DEFAULT
        input.displaySurfaces.filterNotNull().collect { attachment ->
            val surface = attachment.surface
            if (surface === layer.holder.surface && surface.isValid) surface.setFrameRate(windowRate, compatibility)
        }
    }
    DisposableEffect(layer, input, frame.runId, width, height, owner, software) {
        val holder = layer.holder
        var binding: AutoCloseable? = null
        fun detach(showBitmap: Boolean = true) {
            binding?.close()
            binding = null
            // Keeping the bitmap hidden on ON_STOP preserves the last Surface
            // buffer until the bitmap fallback actually receives a new frame.
            if (showBitmap) overlay.imageAlpha = 255
        }
        fun attach() {
            if (software && !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                detach(showBitmap = false)
                return
            }
            val size = holder.surfaceFrame
            if (!holder.surface.isValid || size.width() != width || size.height() != height) {
                detach()
            } else if (binding == null) {
                binding = input.attachSurface(holder.surface)
            }
        }
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = attach()
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = attach()
            override fun surfaceDestroyed(holder: SurfaceHolder) = detach()
        }
        // The software route closes its ImageWriter while stopped so an
        // invisible BufferQueue cannot block the display reader or a stop.
        val lifecycle = if (software) object : LifecycleEventObserver {
            override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                when (event) {
                    Lifecycle.Event.ON_STOP -> detach(showBitmap = false)
                    Lifecycle.Event.ON_START -> attach()
                    else -> Unit
                }
            }
        } else null
        holder.setFixedSize(width, height)
        holder.addCallback(callback)
        lifecycle?.let { owner.lifecycle.addObserver(it) }
        if (holder.surface.isValid) attach()
        onDispose {
            lifecycle?.let { owner.lifecycle.removeObserver(it) }
            holder.removeCallback(callback)
            detach()
        }
    }
}
