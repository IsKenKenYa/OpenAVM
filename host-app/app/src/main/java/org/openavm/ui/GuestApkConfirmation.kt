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
import androidx.compose.ui.unit.dp
import org.openavm.R
import org.openavm.userspace.GuestApk

@Composable
internal fun GuestApkConfirmation(apk: GuestApk, fromOta: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.flow_apk_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(if (fromOta) R.string.flow_apk_ota else R.string.flow_apk_gsi),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(stringResource(R.string.flow_apk_explain))
                Text(
                    stringResource(R.string.flow_apk_warning),
                    color = MaterialTheme.colorScheme.error,
                )
                Column {
                    Text(stringResource(R.string.flow_apk_package), style = MaterialTheme.typography.labelMedium)
                    Text(apk.packageName, style = MaterialTheme.typography.titleSmall)
                }
                Text(stringResource(R.string.flow_apk_version, apk.version))
                Text(stringResource(R.string.flow_apk_size, Formatter.formatFileSize(LocalContext.current, apk.size)))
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
        confirmButton = { Button(onClick = onConfirm) { Text(stringResource(R.string.flow_apk_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.flow_cancel)) } },
    )
}
