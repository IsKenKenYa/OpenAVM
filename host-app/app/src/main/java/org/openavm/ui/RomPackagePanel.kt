// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openavm.BuildConfig
import org.openavm.storage.PreparedRom
import org.openavm.storage.RomPackageReport
import org.openavm.storage.auditPreparedRom
import org.openavm.storage.currentPreparedRom
import org.openavm.storage.discardPreparedRom
import org.openavm.storage.inspectRomDocument
import org.openavm.storage.prepareRomDocument

private enum class RomAction(val label: String, val initial: String, val cancellable: Boolean) {
    CHECK("检查", "正在检查分区清单…", true),
    EXTRACT("提取", "正在核对卡刷包与可用空间…", true),
    AUDIT("文件检查", "正在校验分区并检查系统文件和 APEX，可能需要几分钟…", true),
    REMOVE("移除", "正在移除已提取的分区…", false),
    RELOAD("读取", "正在读取分区状态…", false),
}

// The activity owns the job and the temporary SAF selection, even when the row
// scrolls out of composition. Only committed partitions survive a process restart.
internal class RomPanelState(
    private val context: Context,
    private val scope: CoroutineScope,
    private val busy: MutableState<Boolean>,
) {
    private var selected by mutableStateOf<Pair<Uri, RomPackageReport>?>(null)
    val report get() = selected?.second
    var prepared by mutableStateOf<PreparedRom?>(null)
        private set
    var pendingRemoval by mutableStateOf<PreparedRom?>(null)
    var storageError by mutableStateOf(false)
        private set
    var status by mutableStateOf("")
        private set
    var cancelText by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null

    suspend fun restore() {
        try {
            prepared = currentPreparedRom(context, withHeaders = true)
            storageError = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            storageError = true
        }
    }

    fun clearSelection() {
        selected = null
        status = ""
    }

    fun inspect(uri: Uri, full: Boolean) = start(RomAction.CHECK) {
        val progress: ((Int) -> Unit)? = if (full) {
            { percent -> status = "正在校验 payload.bin 全文… $percent%" }
        } else null
        selected = uri to inspectRomDocument(context, uri, progress)
        status = ""
    }

    fun extract() {
        val (uri, checked) = selected ?: return
        if (!checked.fullSystemCandidate || prepared != null || storageError) return
        start(RomAction.EXTRACT) {
            prepared = prepareRomDocument(context, uri, checked) { status = it }
            clearSelection()
        }
    }

    fun audit(saved: PreparedRom) {
        if (storageError || prepared?.id != saved.id) return
        start(RomAction.AUDIT) {
            status = auditPreparedRom(context, saved.id).describe()
        }
    }

    fun remove(saved: PreparedRom) {
        if (pendingRemoval?.id != saved.id || prepared?.id != saved.id) return
        pendingRemoval = null
        start(RomAction.REMOVE) {
            discardPreparedRom(context, saved.id)
            prepared = null
            status = "已移除提取的分区。现有虚拟机未更改。"
        }
    }

    fun reload() = start(RomAction.RELOAD) {
        restore()
        status = ""
    }

    fun cancel() {
        if (cancelText != null) job?.cancel()
    }

    private fun start(action: RomAction, block: suspend () -> Unit) {
        if (busy.value || job != null) return
        busy.value = true
        status = action.initial
        cancelText = if (action.cancellable) "取消${action.label}" else null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            job = coroutineContext.job
            try {
                block()
            } catch (cancelled: CancellationException) {
                status = "已取消${action.label}，现有镜像未更改。"
                throw cancelled
            } catch (problem: Exception) {
                val reason = if (problem is IllegalArgumentException) problem.message?.take(160) else null
                status = "${action.label}失败。" + (reason ?: "请检查文件访问权限、完整性与可用空间。")
            } finally {
                try {
                    // A cancellation can race the atomic commit. Check storage even
                    // if the caller never received the result.
                    if (action == RomAction.EXTRACT || action == RomAction.REMOVE) {
                        withContext(NonCancellable) { restore() }
                        if (action == RomAction.EXTRACT && prepared != null && !storageError) clearSelection()
                    }
                } finally {
                    cancelText = null
                    busy.value = false
                    job = null
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RomPackagePanel(
    state: RomPanelState, busy: Boolean, verify: Boolean, onVerify: (Boolean) -> Unit,
    onUse: () -> Unit, onPick: () -> Unit,
) {
    val context = LocalContext.current
    val type = MaterialTheme.typography
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(enabled = !busy, onClick = onPick, shapes = ButtonDefaults.shapes()) {
            Text("检查 ROM 卡刷包")
        }
        Row(
            modifier = Modifier.fillMaxWidth().toggleable(
                value = verify, enabled = !busy, role = Role.Checkbox, onValueChange = onVerify,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = verify, onCheckedChange = null, enabled = !busy)
            Text("同时校验完整 payload.bin（较慢）", modifier = Modifier.padding(start = 10.dp))
        }
        if (state.status.isNotBlank()) Text(state.status, style = type.bodyMedium)
        state.cancelText?.let { label ->
            OutlinedButton(onClick = state::cancel, shapes = ButtonDefaults.shapes()) { Text(label) }
        }
        if (state.storageError) {
            Text("无法读取已提取的分区，已暂停提取和移除。", color = MaterialTheme.colorScheme.error)
            OutlinedButton(enabled = !busy, onClick = state::reload) { Text("重新读取分区") }
        } else state.prepared?.let { saved ->
            Text("系统分区已提取 · ${Formatter.formatFileSize(context, saved.bytes)}", style = type.titleMedium)
            if (saved.headers.isEmpty()) {
                Text(saved.partitions.joinToString("、"), style = type.bodyMedium)
            } else {
                Text(saved.headers.joinToString("\n") {
                    "${it.name} · ${it.format} · ${Formatter.formatFileSize(context, it.bytes)}"
                }, style = type.bodyMedium)
            }
            if (saved.pinnedDp11 && BuildConfig.APPOS_RUNTIME) {
                Text("匹配 Android 17 DP11。启动时会复核镜像。应用和数据独立保存，移除分区后仍保留，重新提取同一镜像可复用。", style = type.bodyMedium)
                Button(enabled = !busy, onClick = onUse, shapes = ButtonDefaults.shapes()) {
                    Text("切换到卡刷包实例")
                }
            } else {
                Text("已单独保存，当前引擎不支持启动这组分区。未验证厂商签名，现有 GSI 未更改。", style = type.bodyMedium)
            }
            if (BuildConfig.DEBUG && BuildConfig.APPOS_RUNTIME) {
                OutlinedButton(enabled = !busy, onClick = { state.audit(saved) }, shapes = ButtonDefaults.shapes()) {
                    Text("检查系统文件")
                }
                Text("检查时会临时展开系统文件，最多使用 16 GiB。完成后清理，不启动虚拟机。", style = type.bodySmall)
            }
            OutlinedButton(enabled = !busy, onClick = { state.pendingRemoval = saved }, shapes = ButtonDefaults.shapes()) {
                Text("移除已提取的分区")
            }
        }
        val report = state.report
        if (report != null) {
            Text(report.describe(), style = type.bodyMedium)
            if (report.fullSystemCandidate && !state.storageError) {
                if (state.prepared == null) {
                    val size = Formatter.formatFileSize(context, report.manifest.expandedBytes)
                    Text("提取的分区最多约 $size，单独保存，不会替换 GSI。仅已适配的单分区 DP11 可在实验引擎中启动。", style = type.bodyMedium)
                    Button(enabled = !busy, onClick = state::extract, shapes = ButtonDefaults.shapes()) {
                        Text("提取系统分区")
                    }
                } else Text("请先移除上次提取的分区，再提取新包。", style = type.bodyMedium)
            }
        } else if (state.status.isBlank() && state.prepared == null) {
            Text("只读检查 HyperOS 等系统的 OTA ZIP 或 payload.bin，不会替换现有镜像。", style = type.bodyMedium)
        }
    }
}

@Composable
internal fun RomRemovalDialog(state: RomPanelState, saved: PreparedRom) {
    AlertDialog(
        onDismissRequest = { state.pendingRemoval = null },
        title = { Text("移除已提取的分区？") },
        text = {
            val size = Formatter.formatFileSize(LocalContext.current, saved.bytes)
            Text("将删除 ${saved.partitions.joinToString("、")}，共 $size。原卡刷包、现有 GSI 和虚拟机数据均保留。")
        },
        confirmButton = { Button(onClick = { state.remove(saved) }) { Text("确认移除") } },
        dismissButton = { TextButton(onClick = { state.pendingRemoval = null }) { Text("取消") } },
    )
}
