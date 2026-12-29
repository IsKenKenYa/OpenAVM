// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun GuestStorageDetails(busy: Boolean) {
    var request by remember(busy) { mutableIntStateOf(0) }
    if (request == 0) {
        TextButton(onClick = { request++ }, enabled = !busy) { Text("查看虚拟机存储占用") }
        return
    }
    val context = LocalContext.current
    key(request) {
        val result by produceState<Result<Map<GuestArea, Long>>?>(null) {
            value = withContext(Dispatchers.IO) {
                try {
                    Result.success(measureGuestStorage(context.dataDir.toPath()))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }
        val sizes = result?.getOrNull()
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { request = 0 }) { Text("收起存储占用") }
                TextButton(onClick = { request++ }, enabled = result != null) { Text("重新统计") }
            }
            when {
                result == null -> Text("正在统计虚拟机文件…")
                sizes == null -> Text("未能完整统计，请在虚拟机停止后重试。", color = MaterialTheme.colorScheme.error)
                else -> {
                    Text(
                        "已统计 ${Formatter.formatFileSize(context, sizes.values.sum())}",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    for ((area, bytes) in sizes) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(area.label, modifier = Modifier.weight(1f))
                            Text(Formatter.formatFileSize(context, bytes))
                        }
                    }
                    Text("按文件分配的磁盘块估算。缓存含启动组件，清除后可能无法启动。", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
