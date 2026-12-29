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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.openavm.userspace.GuestApk

@Composable
internal fun GuestApkConfirmation(apk: GuestApk, fromOta: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("确认安装 APK") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(if (fromOta) "安装到卡刷包独立实例" else "安装到原 GSI 实例", style = MaterialTheme.typography.titleMedium)
                Text("仅在 Android 17 虚拟机内安装或更新，安装后不会自动打开应用。")
                Text(
                    "虚拟机隔离仍处于实验阶段，请只选择来源可信的 APK。",
                    color = MaterialTheme.colorScheme.error,
                )
                Column {
                    Text("包名", style = MaterialTheme.typography.labelMedium)
                    Text(apk.packageName, style = MaterialTheme.typography.titleSmall)
                }
                Text("版本号  ${apk.version}")
                Text("大小  ${Formatter.formatFileSize(LocalContext.current, apk.size)}")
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
        confirmButton = { Button(onClick = onConfirm) { Text("启动并安装") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
