// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import androidx.lifecycle.LifecycleOwner
import org.openavm.R
import org.openavm.userspace.AppOsInput
import org.openavm.userspace.GuestInstallStatus
import org.openavm.userspace.GuestKey

@get:StringRes
internal val GuestInstallStatus.labelRes: Int
    get() = when (this) {
        GuestInstallStatus.PENDING -> R.string.start_pending
        GuestInstallStatus.COMMAND_OK -> R.string.start_command_ok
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
    key: GuestKey, @StringRes label: Int, @DrawableRes icon: Int,
    enabled: Boolean, press: (GuestKey) -> Unit,
) {
    val text = stringResource(label)
    val topBar = key == GuestKey.WAKEUP || key == GuestKey.POWER
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
            if (topBar) TooltipAnchorPosition.Below else TooltipAnchorPosition.Above,
        ),
        tooltip = { PlainTooltip { Text(text) } },
        state = rememberTooltipState(),
    ) {
        IconButton(
            onClick = { press(key) }, enabled = enabled, shapes = IconButtonDefaults.shapes(),
            modifier = if (topBar) Modifier else Modifier.widthIn(min = 64.dp),
        ) {
            Icon(painterResource(icon), text)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GuestControls(
    installStatus: GuestInstallStatus?, enabled: Boolean, press: (GuestKey) -> Unit,
    stop: () -> Unit, content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize(), color = colors.surfaceContainer) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BoxWithConstraints(Modifier.weight(1f)) {
                    val title = stringResource(R.string.start_android)
                    if (maxWidth >= 96.dp * LocalDensity.current.fontScale) {
                        Text(title, style = MaterialTheme.typography.titleMediumEmphasized)
                    } else {
                        Icon(painterResource(R.drawable.ic_phone), title)
                    }
                }
                GuestControl(GuestKey.WAKEUP, R.string.start_wake, R.drawable.ic_light_mode, enabled, press)
                GuestControl(GuestKey.POWER, R.string.start_power, R.drawable.ic_power, enabled, press)
                Spacer(Modifier.width(4.dp))
                FilledTonalButton(
                    onClick = stop, shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.errorContainer,
                        contentColor = colors.onErrorContainer),
                ) { Text(stringResource(R.string.start_stop)) }
            }
            installStatus?.let {
                Text(stringResource(it.labelRes), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
                    style = MaterialTheme.typography.labelMedium)
            }
            content()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                GuestControl(GuestKey.BACK, R.string.start_back, R.drawable.ic_arrow_back, enabled, press)
                GuestControl(GuestKey.HOME, R.string.start_home, R.drawable.ic_radio_button_unchecked, enabled, press)
                GuestControl(GuestKey.RECENTS, R.string.start_recents, R.drawable.ic_crop_square, enabled, press)
            }
        }
    }
}

@Composable
internal fun GuestPreview(
    frame: GuestFrame, input: AppOsInput?, owner: LifecycleOwner,
    installStatus: GuestInstallStatus? = null, windowRate: Float, stop: () -> Unit,
) {
    Dialog(
        // Android's Back gesture belongs to the visible Guest. Stopping the
        // instance is a separate, explicit action even if input disconnects.
        onDismissRequest = { input?.keyTap(frame.runId, GuestKey.BACK) },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window, windowRate) {
            val previous = window?.attributes?.preferredRefreshRate
            if (window != null && windowRate > 0f) {
                window.attributes = window.attributes.apply { preferredRefreshRate = windowRate }
            }
            onDispose {
                if (window != null && previous != null && windowRate > 0f) {
                    window.attributes = window.attributes.apply { preferredRefreshRate = previous }
                }
            }
        }
        GuestControls(installStatus, input != null, { input?.keyTap(frame.runId, it) }, stop) {
            val context = LocalContext.current
            val view = remember(context) {
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    keepScreenOn = true
                }
            }
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                if (input != null) GuestSurface(frame, input, view, windowRate)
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
private fun GuestSurface(frame: GuestFrame, input: AppOsInput, overlay: ImageView, windowRate: Float) {
    val width = frame.width
    val height = frame.height
    val layer = remember(overlay) {
        SurfaceView(overlay.context).apply { holder.setFormat(PixelFormat.RGBA_8888) }
    }
    AndroidView(factory = { layer }, modifier = Modifier.aspectRatio(width.toFloat() / height))
    DisposableEffect(layer, input, frame.runId, width, height, windowRate) {
        val holder = layer.holder
        var binding: AutoCloseable? = null
        fun detach() {
            binding?.close()
            binding = null
            overlay.imageAlpha = 255
        }
        fun attach() {
            val size = holder.surfaceFrame
            if (!holder.surface.isValid || size.width() != width || size.height() != height) {
                detach()
            } else if (binding == null) {
                // The producer is a separate SurfaceView layer. Give it the same vote as the dialog.
                holder.surface.setFrameRate(windowRate, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
                binding = input.attachSurface(holder.surface)
            }
        }
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = attach()
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = attach()
            override fun surfaceDestroyed(holder: SurfaceHolder) = detach()
        }
        holder.setFixedSize(width, height)
        holder.addCallback(callback)
        if (holder.surface.isValid) attach()
        onDispose {
            holder.removeCallback(callback)
            detach()
        }
    }
}
