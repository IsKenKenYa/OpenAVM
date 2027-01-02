// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.Formatter
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.openavm.R
import org.openavm.userspace.AppOsSource
import org.openavm.userspace.GuestApk

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GuestApkConfirmation(
    apk: GuestApk, source: AppOsSource, online: Boolean, onConfirm: (Boolean) -> Unit, onDismiss: () -> Unit,
) {
    val targetMatches = apk.source == source
    val launcherMode = when (apk.launcherCount) {
        0 -> 0
        1, null -> 1
        else -> 2
    }
    val canOpen = launcherMode == 1
    var openAfterInstall by rememberSaveable(apk.token) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            // Scroll the heading too so large fonts leave room for the actions in landscape.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    ActionIcon(R.drawable.ic_install)
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.flow_apk_title), Modifier.semantics { heading() },
                            style = type.titleMediumEmphasized, color = colors.onSurface,
                        )
                        val target = when (val source = apk.source) {
                            is AppOsSource.Ota -> if (source.framework) R.string.rom_framework_install else R.string.flow_apk_ota
                            AppOsSource.Gsi -> R.string.flow_apk_gsi
                        }
                        val subtitle = if (online) R.string.apk_destination_online else R.string.apk_destination_offline
                        Text(stringResource(subtitle, stringResource(target)), style = type.bodySmall)
                    }
                }
                Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLowest) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        ApkDetails(apk)
                        HorizontalDivider(color = colors.outlineVariant)
                        ApkDigest(apk.setDigest)
                    }
                }
                if (!targetMatches) {
                    Text(stringResource(R.string.flow_apk_target), color = colors.error, style = type.bodyMedium)
                } else if (canOpen) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = openAfterInstall, role = Role.Checkbox,
                            onValueChange = { openAfterInstall = it },
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(checked = openAfterInstall, onCheckedChange = null)
                        Text(stringResource(R.string.apk_open_after_install), style = type.bodyLarge)
                    }
                } else {
                    Text(
                        stringResource(
                            if (launcherMode == 0) R.string.apk_no_launcher else R.string.apk_multiple_launchers,
                        ),
                        style = type.bodyMedium, color = colors.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_info), null, Modifier.size(18.dp))
                    Text(stringResource(R.string.apk_source_warning), style = type.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(canOpen && openAfterInstall) }, enabled = targetMatches, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.flow_apk_confirm))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.flow_cancel)) } },
    )
}

@Composable
private fun ApkDetails(apk: GuestApk) {
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val size = Formatter.formatFileSize(LocalContext.current, apk.size)
    Column(Modifier.padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // Labels are chosen by the APK author. Keep the complete package identifier prominent.
        Text(stringResource(R.string.flow_apk_package), style = type.labelMedium, color = colors.onSurfaceVariant)
        Text(apk.packageName, style = type.titleSmall)
        apk.label?.let {
            Text(
                stringResource(R.string.apk_declared_name, it), style = type.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        val version = apk.versionName?.let { stringResource(R.string.apk_named_version, it, apk.version) }
            ?: stringResource(R.string.flow_apk_version, apk.version)
        Text(stringResource(R.string.apk_version_and_size, version, size), style = type.bodySmall)
        if (apk.splits.isNotEmpty()) {
            Text(stringResource(R.string.apk_split_count, apk.splits.size), style = type.bodySmall)
        }
        apk.change?.let { change ->
            val action = when (change) {
                GuestApk.Change.UPDATE -> R.string.apk_update
                GuestApk.Change.SAME_VERSION -> R.string.apk_same_version
                GuestApk.Change.DOWNGRADE -> R.string.apk_downgrade
            }
            Text(
                stringResource(action, apk.installedVersion.toString()), style = type.labelLarge,
                color = if (change == GuestApk.Change.DOWNGRADE) colors.error else colors.primary,
            )
        }
    }
}

@Composable
private fun ApkDigest(digest: String) {
    val context = LocalContext.current
    var expanded by rememberSaveable(digest) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(if (expanded) R.string.apk_hide_digest else R.string.apk_show_digest),
            Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        )
        Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.rotate(if (expanded) 270f else 90f))
    }
    AnimatedVisibility(visible = expanded) {
        Column(Modifier.fillMaxWidth()) {
            SelectionContainer {
                Text(digest, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(
                modifier = Modifier.align(Alignment.End),
                onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("SHA-256", digest))
                },
            ) { Text(stringResource(R.string.apk_copy_digest)) }
        }
    }
}
