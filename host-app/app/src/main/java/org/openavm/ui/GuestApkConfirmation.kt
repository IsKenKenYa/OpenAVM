// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.openavm.R
import org.openavm.userspace.AppOsSource
import org.openavm.userspace.GuestApk

@Composable
internal fun GuestApkConfirmation(apk: GuestApk, source: AppOsSource, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val targetMatches = apk.source == source
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.flow_apk_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column {
                    apk.label?.let {
                        Text(it, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(stringResource(R.string.flow_apk_package), style = MaterialTheme.typography.labelMedium)
                    Text(apk.packageName, style = MaterialTheme.typography.bodyMedium)
                }
                Column {
                    Text(apk.versionName?.let {
                        stringResource(R.string.apk_named_version, it, apk.version)
                    } ?: stringResource(R.string.flow_apk_version, apk.version))
                    apk.change?.let { change ->
                        val status = when (change) {
                            GuestApk.Change.UPDATE -> R.string.apk_update
                            GuestApk.Change.SAME_VERSION -> R.string.apk_same_version
                            GuestApk.Change.DOWNGRADE -> R.string.apk_downgrade
                        }
                        Text(
                            stringResource(status, apk.installedVersion.toString()),
                            color = if (change == GuestApk.Change.DOWNGRADE) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    Text(stringResource(R.string.flow_apk_size, Formatter.formatFileSize(LocalContext.current, apk.size)))
                }
                if (targetMatches) {
                    Text(
                        stringResource(if (source is AppOsSource.Ota) R.string.flow_apk_ota else R.string.flow_apk_gsi),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(stringResource(R.string.flow_apk_explain))
                } else {
                    Text(stringResource(R.string.flow_apk_target), color = MaterialTheme.colorScheme.error)
                }
                Text(stringResource(R.string.flow_apk_warning), color = MaterialTheme.colorScheme.error)
                Column {
                    Text("SHA-256", style = MaterialTheme.typography.labelMedium)
                    SelectionContainer {
                        Text(
                            apk.sha256,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = targetMatches) { Text(stringResource(R.string.flow_apk_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.flow_cancel)) } },
    )
}
