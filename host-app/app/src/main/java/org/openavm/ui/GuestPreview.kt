// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import android.graphics.Bitmap
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.LifecycleOwner
import org.openavm.userspace.AppOsInput
import org.openavm.userspace.GuestInstallStatus
import org.openavm.userspace.GuestKey

// The reader copies into one Bitmap on the UI thread. Keep Compose out of repeated
// pixel updates, including when the input endpoint has not been attached yet.
internal class GuestFrame(val runId: String, val bitmap: Bitmap) {
    var display: ImageView? = null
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
        Surface(Modifier.fillMaxSize()) {
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Android 17", style = MaterialTheme.typography.titleMedium)
                        installStatus?.let { Text(it.label, style = MaterialTheme.typography.labelSmall) }
                    }
                    TextButton(enabled = input != null, onClick = { input?.keyTap(frame.runId, GuestKey.WAKEUP) }) {
                        Text("唤醒")
                    }
                    TextButton(enabled = input != null, onClick = { input?.keyTap(frame.runId, GuestKey.POWER) }) {
                        Text("虚拟电源键")
                    }
                    TextButton(onClick = stop) { Text("停止") }
                }
                val context = LocalContext.current
                val view = remember(context) {
                    ImageView(context).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        contentDescription = "Android 17 虚拟显示屏"
                    }
                }
                AndroidView(
                    factory = { view },
                    modifier = Modifier.weight(1f).fillMaxWidth().background(Color.Black),
                )
                Row(Modifier.fillMaxWidth()) {
                    for ((key, label) in navigation) {
                        TextButton(
                            modifier = Modifier.weight(1f),
                            enabled = input != null,
                            onClick = { input?.keyTap(frame.runId, key) },
                        ) { Text(label) }
                    }
                }
                DisposableEffect(view, frame) {
                    view.setImageBitmap(frame.bitmap)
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
}

private val navigation = listOf(
    GuestKey.BACK to "返回",
    GuestKey.HOME to "主页",
    GuestKey.RECENTS to "最近任务",
)
