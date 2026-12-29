// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import android.content.Context
import android.icu.text.ListFormatter
import android.net.Uri
import android.text.format.Formatter
import androidx.annotation.StringRes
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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Surface
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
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
import org.openavm.R
import org.openavm.storage.PreparedRom
import org.openavm.storage.RomPackageReport
import org.openavm.storage.auditPreparedRom
import org.openavm.storage.currentPreparedRom
import org.openavm.storage.discardPreparedRom
import org.openavm.storage.inspectRomDocument
import org.openavm.storage.prepareRomDocument

private enum class RomAction(
    @StringRes val label: Int,
    @StringRes val initial: Int,
    @StringRes val cancel: Int? = null,
) {
    CHECK(R.string.rom_check, R.string.rom_checking, R.string.rom_cancel_check),
    EXTRACT(R.string.rom_extract, R.string.rom_extracting, R.string.rom_cancel_extract),
    AUDIT(R.string.rom_audit, R.string.rom_auditing, R.string.rom_cancel_audit),
    REMOVE(R.string.rom_remove, R.string.rom_removing),
    RELOAD(R.string.rom_reload, R.string.rom_reloading),
}

@Composable
private fun partitionNames(saved: PreparedRom): String =
    ListFormatter.getInstance(LocalConfiguration.current.locales[0]).format(saved.partitions)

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
            { percent -> status = context.getString(R.string.rom_verifying, percent) }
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
            status = context.getString(R.string.rom_removed)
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
        status = context.getString(action.initial)
        cancelText = action.cancel?.let { context.getString(it) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            job = coroutineContext.job
            try {
                block()
            } catch (cancelled: CancellationException) {
                status = context.getString(R.string.rom_cancelled, context.getString(action.label))
                throw cancelled
            } catch (problem: Exception) {
                val reason = if (problem is IllegalArgumentException) problem.message?.take(160) else null
                status = context.getString(
                    R.string.rom_failed, context.getString(action.label),
                    reason ?: context.getString(R.string.rom_check_access),
                )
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
internal fun ImageSource(
    title: String, isGsi: Boolean, ready: Boolean, busy: Boolean, useGsi: () -> Unit, pick: () -> Unit,
) {
    val type = MaterialTheme.typography
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
    ) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionIcon(if (isGsi) R.drawable.ic_layers else R.drawable.ic_import)
                Column(Modifier.weight(1f)) {
                    Text(title, Modifier.semantics { heading() }, style = type.titleMediumEmphasized)
                    Text(
                        stringResource(when {
                            isGsi && ready -> R.string.images_gsi_ready
                            ready -> R.string.flow_image_ready
                            isGsi -> R.string.images_gsi_help
                            else -> R.string.flow_image_missing
                        }),
                        style = type.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (isGsi && ready && BuildConfig.APPOS_RUNTIME) {
                Button(onClick = useGsi, enabled = !busy, shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.images_gsi_use), textAlign = TextAlign.Center)
                }
            }
            Button(
                onClick = pick, enabled = !busy, shapes = ButtonDefaults.shapes(),
                colors = if (isGsi && !ready) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(when {
                    isGsi && ready -> R.string.images_gsi_replace
                    isGsi -> R.string.images_gsi_pick
                    ready -> R.string.flow_image_replace
                    else -> R.string.flow_image_select
                }), textAlign = TextAlign.Center)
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
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionIcon(R.drawable.ic_folder_zip)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.images_rom_title), Modifier.semantics { heading() },
                    style = type.titleMediumEmphasized)
                Text(stringResource(R.string.rom_help), style = type.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        FilledTonalButton(enabled = !busy, onClick = onPick, shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.rom_pick), textAlign = TextAlign.Center)
        }
        Row(
            modifier = Modifier.fillMaxWidth().toggleable(
                value = verify, enabled = !busy, role = Role.Checkbox, onValueChange = onVerify,
            ).minimumInteractiveComponentSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = verify, onCheckedChange = null, enabled = !busy)
            Text(stringResource(R.string.rom_verify), modifier = Modifier.padding(start = 10.dp))
        }
        if (state.status.isNotBlank()) Text(state.status, style = type.bodyMedium)
        state.cancelText?.let { label ->
            OutlinedButton(onClick = state::cancel, shapes = ButtonDefaults.shapes()) { Text(label) }
        }
        if (state.storageError) {
            Text(stringResource(R.string.rom_storage_error), color = MaterialTheme.colorScheme.error)
            OutlinedButton(enabled = !busy, onClick = state::reload) { Text(stringResource(R.string.rom_retry)) }
        } else state.prepared?.let { saved ->
            Text(stringResource(R.string.rom_saved, Formatter.formatFileSize(context, saved.bytes)), style = type.titleMedium)
            if (saved.headers.isEmpty()) {
                Text(partitionNames(saved), style = type.bodyMedium)
            } else {
                Text(saved.headers.joinToString("\n") {
                    "${it.name} · ${it.format} · ${Formatter.formatFileSize(context, it.bytes)}"
                }, style = type.bodyMedium)
            }
            if (saved.pinnedDp11 && BuildConfig.APPOS_RUNTIME) {
                Text(stringResource(R.string.rom_pinned), style = type.bodyMedium)
                Button(enabled = !busy, onClick = onUse, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.rom_switch))
                }
            } else {
                Text(stringResource(R.string.rom_unsupported), style = type.bodyMedium)
            }
            if (BuildConfig.DEBUG && BuildConfig.APPOS_RUNTIME) {
                OutlinedButton(enabled = !busy, onClick = { state.audit(saved) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.rom_inspect_files))
                }
                Text(stringResource(R.string.rom_inspect_explain), style = type.bodySmall)
            }
            OutlinedButton(enabled = !busy, onClick = { state.pendingRemoval = saved }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.rom_discard))
            }
        }
        val report = state.report
        if (report != null) {
            Text(report.describe(), style = type.bodyMedium)
            if (report.fullSystemCandidate && !state.storageError) {
                if (state.prepared == null) {
                    val size = Formatter.formatFileSize(context, report.manifest.expandedBytes)
                    Text(stringResource(R.string.rom_extract_explain, size), style = type.bodyMedium)
                    Button(enabled = !busy, onClick = state::extract, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.rom_extract_button))
                    }
                } else Text(stringResource(R.string.rom_remove_first), style = type.bodyMedium)
            }
        }
    }
}

@Composable
internal fun RomRemovalDialog(state: RomPanelState, saved: PreparedRom) {
    AlertDialog(
        onDismissRequest = { state.pendingRemoval = null },
        title = { Text(stringResource(R.string.rom_remove_title)) },
        text = {
            val size = Formatter.formatFileSize(LocalContext.current, saved.bytes)
            Text(stringResource(R.string.rom_remove_body, partitionNames(saved), size))
        },
        confirmButton = { Button(onClick = { state.remove(saved) }) { Text(stringResource(R.string.rom_remove_confirm)) } },
        dismissButton = { TextButton(onClick = { state.pendingRemoval = null }) { Text(stringResource(R.string.flow_cancel)) } },
    )
}
