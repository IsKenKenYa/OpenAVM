// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import android.content.Context
import android.icu.text.ListFormatter
import android.net.Uri
import android.os.StatFs
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.Switch
import androidx.compose.material3.toShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.SegmentedListItem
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
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openavm.BuildConfig
import org.openavm.R
import org.openavm.storage.FrameworkMismatch
import org.openavm.storage.OtaProgress
import org.openavm.storage.OtaSignatureFailure
import org.openavm.storage.PartitionAudit
import org.openavm.storage.PreparedRom
import org.openavm.storage.RomDigest
import org.openavm.storage.RomIssue
import org.openavm.storage.RomPackageReport
import org.openavm.storage.RomPackageType
import org.openavm.storage.RomSignature
import org.openavm.storage.RomTarget
import org.openavm.storage.auditFindings
import org.openavm.storage.auditPreparedRom
import org.openavm.storage.auditRequiredBytes
import org.openavm.storage.auditRomDocument
import org.openavm.storage.currentPreparedRom
import org.openavm.storage.discardPreparedRom
import org.openavm.storage.frameworkCandidate
import org.openavm.storage.inspectRomDocument
import org.openavm.storage.prepareRomDocument
import org.openavm.storage.preflightRom
import org.openavm.storage.target
import org.openavm.storage.trust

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
private fun partitionNames(names: List<String>): String =
    ListFormatter.getInstance(LocalConfiguration.current.locales[0]).format(names)

// The activity owns the job and the temporary SAF selection, even when the row
// scrolls out of composition. Only committed partitions survive a process restart.
internal class RomPanelState(
    private val context: Context,
    private val scope: CoroutineScope,
    private val busy: MutableState<Boolean>,
) {
    private var selected by mutableStateOf<Pair<Uri, RomPackageReport>?>(null)
    val report get() = selected?.second
    private var slots by mutableStateOf<Map<Boolean, Result<PreparedRom?>>>(emptyMap())
    val prepared get() = slots.values.mapNotNull { it.getOrNull() }
    val storageError get() = slots.values.any { it.isFailure }
    fun unavailable(framework: Boolean) = slots[framework]?.isFailure != false
    fun saved(framework: Boolean) = slots[framework]?.getOrNull()
    val matchingSaved get() = report?.let { checked ->
        saved(checked.frameworkCandidate)?.takeIf { it.matchesReceipt(checked) }
    }

    suspend fun availableBytes(): Long? = withContext(Dispatchers.IO) {
        try {
            // Both preparation slots live on the same no_backup volume.
            StatFs(context.noBackupFilesDir.path).availableBytes
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    var pendingRemoval by mutableStateOf<PreparedRom?>(null)
    var auditResult by mutableStateOf<PartitionAudit?>(null)
        private set
    var auditTarget by mutableStateOf(RomTarget.UNVERIFIED)
        private set
    var status by mutableStateOf("")
        private set
    var phase by mutableStateOf<OtaProgress?>(null)
        private set
    var cancelText by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null

    suspend fun restore() {
        // A damaged or inaccessible slot must not hide the other instance.
        slots = listOf(false, true).associateWith { framework ->
            try {
                Result.success(currentPreparedRom(context, withHeaders = true, framework = framework))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (problem: Exception) {
                Result.failure(problem)
            }
        }
    }

    fun clearSelection() {
        selected = null
        status = ""
    }

    fun closeResult() { auditResult = null }

    fun inspect(uri: Uri, full: Boolean) = start(RomAction.CHECK) {
        selected = null
        val progress: ((OtaProgress) -> Unit)? = if (full) { { phase = it } } else null
        selected = uri to inspectRomDocument(context, uri, progress)
        status = ""
    }

    fun verifySelection() {
        selected?.let { inspect(it.first, full = true) }
    }

    fun extract() {
        val (uri, checked) = selected ?: return
        val framework = checked.frameworkCandidate
        if (!checked.fullSystemCandidate || checked.manifest.extraction.requiredBytes == null ||
            saved(framework) != null || unavailable(framework)) return
        start(RomAction.EXTRACT) {
            prepareRomDocument(context, uri, checked) { phase = it }
            clearSelection()
        }
    }

    fun audit(saved: PreparedRom) {
        if (this.saved(saved.pinnedFramework)?.id != saved.id) return
        start(RomAction.AUDIT) {
            auditResult = auditPreparedRom(context, saved.id, saved.pinnedFramework)
            auditTarget = when {
                saved.pinnedFramework -> RomTarget.FRAMEWORK_CP2A
                saved.pinnedDp11 -> RomTarget.DP11
                else -> RomTarget.UNVERIFIED
            }
            status = ""
        }
    }

    fun auditSelection() {
        val (uri, checked) = selected ?: return
        if (!checked.canAuditIndependently || checked.manifest.extraction.auditRequiredBytes() == null ||
            unavailable(checked.frameworkCandidate) || !BuildConfig.DEBUG || !BuildConfig.APPOS_RUNTIME) return
        start(RomAction.AUDIT) {
            val (verified, result) = auditRomDocument(context, uri, checked) { phase = it }
            selected = uri to verified
            status = context.getString(R.string.rom_temp_released)
            auditTarget = verified.target
            auditResult = result
        }
    }

    fun remove(saved: PreparedRom) {
        if (pendingRemoval != saved || this.saved(saved.pinnedFramework)?.id != saved.id) return
        pendingRemoval = null
        start(RomAction.REMOVE) {
            discardPreparedRom(context, saved.id, saved.pinnedFramework)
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
                val reason = when (problem) {
                    is OtaSignatureFailure -> context.getString(R.string.rom_signature_failed)
                    is FrameworkMismatch -> context.getString(R.string.rom_framework_mismatch)
                    is IllegalArgumentException -> problem.message?.take(160)
                    else -> null
                }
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
                        if (action == RomAction.EXTRACT && report?.let { saved(it.frameworkCandidate) } != null) {
                            clearSelection()
                        }
                    }
                } finally {
                    phase = null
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
    title: String, isGsi: Boolean, ready: Boolean, busy: Boolean, current: Boolean,
    useGsi: () -> Unit, pick: () -> Unit,
) {
    if (isGsi && ready) {
        SystemTile(title, stringResource(R.string.images_gsi_ready), R.drawable.ic_layers, current, busy) {
            if (BuildConfig.APPOS_RUNTIME) {
                Button(onClick = useGsi, enabled = !busy, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.images_gsi_use))
                }
            }
            TextButton(onClick = pick, enabled = !busy) { Text(stringResource(R.string.images_gsi_replace)) }
        }
        return
    }
    SegmentedListItem(
        onClick = pick, enabled = !busy,
        shapes = ListItemDefaults.segmentedShapes(0, 1),
        leadingContent = { ActionIcon(R.drawable.ic_import) },
        supportingContent = {
            Text(stringResource(when {
                isGsi -> R.string.images_gsi_help
                ready -> R.string.flow_image_ready
                else -> R.string.flow_image_missing
            }))
        },
        trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
    ) { Text(if (isGsi) stringResource(R.string.images_gsi_pick) else title) }
}

// Keep destructive and diagnostic actions out of the default instance list.
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SystemTile(
    title: String, subtitle: String, @DrawableRes icon: Int, current: Boolean, busy: Boolean,
    quickUse: (() -> Unit)? = null,
    actions: @Composable () -> Unit,
) {
    var expanded by rememberSaveable(title, subtitle) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val status = stringResource(if (expanded) R.string.images_hide_actions else R.string.images_show_actions)
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = if (current) colors.primaryContainer else colors.surfaceContainerLowest,
        contentColor = if (current) colors.onPrimaryContainer else colors.onSurface,
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .clickable(enabled = !busy, role = Role.Button, onClickLabel = status) { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier.size(48.dp).background(
                        if (current) colors.primary else colors.secondaryContainer,
                        if (current) MaterialShapes.Cookie12Sided.toShape() else MaterialTheme.shapes.large,
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(icon), null, tint = if (current) colors.onPrimary else colors.onSecondaryContainer)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = type.titleMediumEmphasized)
                    Text(subtitle, style = type.bodySmall)
                }
                if (quickUse != null && !expanded) {
                    FilledTonalButton(enabled = !busy, onClick = quickUse, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.rom_use_saved))
                    }
                } else if (current) Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.primary) {
                    Text(stringResource(R.string.images_current), Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        style = type.labelMedium)
                }
                Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.rotate(if (expanded) 270f else 90f))
            }
            AnimatedVisibility(visible = expanded) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) { actions() }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PreparedSystem(state: RomPanelState, currentId: String?, busy: Boolean, onUse: (String) -> Unit) {
    if (state.storageError) {
        Text(stringResource(R.string.rom_storage_error), color = MaterialTheme.colorScheme.error)
        OutlinedButton(enabled = !busy, onClick = state::reload) { Text(stringResource(R.string.rom_retry)) }
    }
    val context = LocalContext.current
    val type = MaterialTheme.typography
    val matchingId = state.matchingSaved?.id
    for (saved in state.prepared) key(saved.id) {
        SystemTile(
            title = stringResource(when {
                saved.pinnedFramework -> R.string.rom_framework_title
                saved.pinnedDp11 -> R.string.rom_pinned
                else -> R.string.rom_unsupported
            }),
            subtitle = stringResource(if (saved.pinnedFramework) R.string.rom_framework_saved else R.string.rom_saved,
                Formatter.formatFileSize(context, saved.bytes)),
            icon = R.drawable.ic_storage, current = saved.id == currentId, busy = busy,
            quickUse = if (saved.id == matchingId && saved.bootable && BuildConfig.APPOS_RUNTIME) {
                { onUse(saved.id) }
            } else null,
        ) {
            if (saved.bootable && BuildConfig.APPOS_RUNTIME) {
                Button(enabled = !busy, onClick = { onUse(saved.id) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.rom_switch))
                }
            }
            TextButton(enabled = !busy, onClick = { state.pendingRemoval = saved }) {
                Text(stringResource(R.string.rom_discard), color = MaterialTheme.colorScheme.error)
            }
            Text(
                if (saved.headers.isEmpty()) partitionNames(saved.partitions) else saved.headers.joinToString("\n") {
                    "${it.name} · ${it.format} · ${Formatter.formatFileSize(context, it.bytes)}"
                },
                Modifier.fillMaxWidth(), style = type.bodySmall,
            )
            if (BuildConfig.DEBUG && BuildConfig.APPOS_RUNTIME) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !busy, onClick = { state.audit(saved) }) {
                        Text(stringResource(R.string.rom_inspect_files))
                    }
                    Text(stringResource(R.string.rom_inspect_explain), Modifier.weight(1f), style = type.bodySmall)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RomPackagePanel(
    state: RomPanelState, busy: Boolean, verify: Boolean, onVerify: (Boolean) -> Unit, onPick: () -> Unit,
) {
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainerLowest) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionIcon(R.drawable.ic_folder_zip)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.images_rom_title), Modifier.semantics { heading() },
                        style = type.titleMediumEmphasized)
                    Text(stringResource(R.string.rom_help), style = type.bodySmall, color = colors.onSurfaceVariant)
                }
                FilledTonalButton(enabled = !busy, onClick = onPick, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.rom_pick))
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = verify, enabled = !busy, role = Role.Switch, onValueChange = onVerify,
                ).minimumInteractiveComponentSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.rom_verify), Modifier.weight(1f), style = type.bodyMedium)
                Switch(checked = verify, onCheckedChange = null, enabled = !busy)
            }
            // Large packages can spend minutes here. Only redraw on real byte progress.
            val phase = state.phase
            phase?.percent?.let { percent ->
                LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
            }
            val status = when (phase) {
                is OtaProgress.Writing -> stringResource(R.string.rom_writing_partition, phase.name, phase.percent)
                is OtaProgress.Payload -> stringResource(R.string.rom_verifying, phase.percent)
                is OtaProgress.Signature -> stringResource(R.string.rom_verifying_signature, phase.percent)
                is OtaProgress.Verifying -> stringResource(R.string.rom_check_partition, phase.name, phase.percent)
                OtaProgress.Scanning -> stringResource(R.string.rom_auditing)
                null -> state.status
            }
            if (status.isNotBlank()) Text(status, style = type.bodySmall, color = colors.onSurfaceVariant)
            state.cancelText?.let { label ->
                OutlinedButton(onClick = state::cancel, shapes = ButtonDefaults.shapes()) { Text(label) }
            }
        }
    }
    state.report?.let { report ->
        Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainerLowest) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RomInspectionResult(report, state, busy)
            }
        }
    }
    state.auditResult?.let { RomAuditResult(it, state.auditTarget, state::closeResult) }
}

@Composable
internal fun RomRemovalDialog(state: RomPanelState, saved: PreparedRom) {
    AlertDialog(
        onDismissRequest = { state.pendingRemoval = null },
        title = {
            Text(if (saved.pinnedFramework) stringResource(R.string.rom_framework_remove,
                stringResource(R.string.rom_framework_title)) else stringResource(R.string.rom_remove_title))
        },
        text = {
            val size = Formatter.formatFileSize(LocalContext.current, saved.bytes)
            Text(stringResource(R.string.rom_remove_body, partitionNames(saved.partitions), size))
        },
        confirmButton = { Button(onClick = { state.remove(saved) }) { Text(stringResource(R.string.rom_remove_confirm)) } },
        dismissButton = { TextButton(onClick = { state.pendingRemoval = null }) { Text(stringResource(R.string.flow_cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RomInspectionResult(report: RomPackageReport, state: RomPanelState, busy: Boolean) {
    val context = LocalContext.current
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    var expanded by remember(report) { mutableStateOf(false) }
    val scanOnly = !report.fullSystemCandidate && report.canAuditIndependently
    val framework = report.frameworkCandidate
    val saved = state.saved(framework)
    val occupied = saved != null
    val matched = state.matchingSaved
    val temporary = matched == null && (occupied || scanOnly) && report.canAuditIndependently &&
        BuildConfig.DEBUG && BuildConfig.APPOS_RUNTIME
    val available by produceState<Long?>(null, report, busy, matched?.id) {
        value = if (busy || matched != null) null else state.availableBytes()
    }
    val preflight = preflightRom(report, availableBytes = available, temporary = temporary, saved = saved)
    val title = if (framework) R.string.rom_framework_title else if (scanOnly) R.string.rom_report_partial else when (report.type) {
        RomPackageType.FULL_CANDIDATE -> R.string.rom_report_full
        RomPackageType.INCREMENTAL -> R.string.rom_report_incremental
        RomPackageType.PARTIAL -> R.string.rom_report_partial
        RomPackageType.MISSING_SYSTEM -> R.string.rom_report_missing
        RomPackageType.EMPTY_SYSTEM -> R.string.rom_report_empty
    }
    val payload = when (preflight.trust.payloadDigest) {
        RomDigest.MATCHED -> R.string.rom_report_payload_match
        RomDigest.UNCHECKED -> R.string.rom_report_payload_unchecked
        RomDigest.COMPUTED -> R.string.rom_report_payload_unconfirmed
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionIcon(R.drawable.ic_phone)
            Column(Modifier.weight(1f)) {
                Text(stringResource(title), Modifier.semantics { heading() }, style = type.titleMediumEmphasized)
                val sdk = report.declaredSdk?.let { stringResource(R.string.rom_report_sdk, it) }
                val target = listOfNotNull(report.device.takeUnless { framework }, sdk).joinToString(" · ")
                if (target.isNotEmpty()) Text(target, style = type.bodyMedium, color = colors.onSurfaceVariant)
            }
            TextButton(onClick = { expanded = !expanded }) {
                Text(stringResource(if (expanded) R.string.rom_report_hide else R.string.rom_report_details))
            }
        }
        val summary = when (preflight.trust.signature) {
            RomSignature.EMBEDDED_CERTIFICATE_MATCHED -> R.string.rom_report_signed
            RomSignature.NOT_CHECKED -> R.string.rom_report_cert_unchecked
            RomSignature.NO_EMBEDDED_CERTIFICATE -> R.string.rom_report_status
        }
        Text(stringResource(summary, stringResource(payload)),
            style = type.bodySmall, color = colors.onSurfaceVariant)
        if (RomIssue.MISSING_REQUIRED_PARTITION in preflight.blockers &&
            report.type != RomPackageType.MISSING_SYSTEM) {
            Text(stringResource(R.string.rom_report_missing_parts, partitionNames(preflight.missingPartitions)),
                style = type.bodySmall, color = colors.error)
        }
        if (RomIssue.INCOMPLETE_FRAMEWORK in preflight.blockers) {
            Text(stringResource(R.string.rom_report_framework_incomplete), style = type.bodySmall, color = colors.error)
        }
        if (RomIssue.INSUFFICIENT_SPACE in preflight.blockers) {
            preflight.requiredBytes?.let { need ->
                Text(stringResource(R.string.rom_insufficient_space, Formatter.formatFileSize(context, need)),
                    style = type.bodySmall, color = colors.error)
            }
        }
        if (expanded) RomTechnicalDetails(report, preflight.target)
    }
    if (RomIssue.NEEDS_PAYLOAD_CHECK in preflight.blockers) {
        Text(stringResource(R.string.rom_verify_before_reuse), style = type.bodyMedium)
        FilledTonalButton(enabled = !busy, onClick = state::verifySelection, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(R.string.rom_verify_selected))
        }
        return
    }
    if (matched != null) {
        Text(stringResource(if (report.payloadSha256 == null) R.string.rom_saved_declared else R.string.rom_saved_verified),
            style = type.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (BuildConfig.DEBUG && BuildConfig.APPOS_RUNTIME) {
                FilledTonalButton(enabled = !busy, onClick = { state.audit(matched) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.rom_audit_saved))
                }
            }
            TextButton(enabled = !busy, onClick = state::verifySelection) {
                Text(stringResource(R.string.rom_verify_selected))
            }
        }
        return
    }
    if (!report.fullSystemCandidate && !(temporary && scanOnly)) return
    val selection = report.manifest.extraction
    val required = if (temporary) selection.auditRequiredBytes() else selection.requiredBytes
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SegmentedListItem(
            shapes = ListItemDefaults.segmentedShapes(0, 2),
            leadingContent = { Icon(painterResource(R.drawable.ic_layers), null) },
            supportingContent = {
                Text(stringResource(when {
                    temporary -> R.string.rom_audit_temporary_help
                    framework -> R.string.rom_framework_help
                    selection.partitions.size > 1 -> R.string.rom_report_extract_only
                    else -> R.string.rom_report_boot_limit
                }))
            },
            trailingContent = { Text(Formatter.formatFileSize(context, selection.bytes), style = type.titleSmall) },
        ) { Text(stringResource(R.string.rom_extract_preview, selection.partitions.size)) }
        SegmentedListItem(
            shapes = ListItemDefaults.segmentedShapes(1, 2),
            leadingContent = { Icon(painterResource(R.drawable.ic_storage), null) },
            supportingContent = {
                if (required == null) Text(stringResource(R.string.rom_extract_limit), color = colors.error)
                else if (temporary) Text(stringResource(R.string.rom_audit_reserve))
                else Text(stringResource(R.string.rom_report_reserve))
            },
            trailingContent = {
                required?.let { Text(Formatter.formatFileSize(context, it), style = type.titleSmall) }
            },
        ) { Text(stringResource(R.string.rom_extract_explain)) }
    }
    if (required == null || state.unavailable(framework)) return
    if (temporary) {
        FilledTonalButton(enabled = !busy, onClick = state::auditSelection, shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.rom_audit_temporary))
        }
    } else if (occupied) {
        Text(stringResource(R.string.rom_remove_first), style = type.bodySmall, color = colors.onSurfaceVariant)
    } else {
        Button(enabled = !busy, onClick = state::extract, shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (framework) R.string.rom_framework_save else R.string.rom_extract_button))
        }
    }
}

@Composable
private fun RomTechnicalDetails(report: RomPackageReport, target: RomTarget) {
    val manifest = report.manifest
    val size = Formatter.formatFileSize(LocalContext.current, manifest.expandedBytes)
    val type = MaterialTheme.typography
    var showAll by remember(report) { mutableStateOf(false) }
    val trust = report.trust
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!report.frameworkCandidate) report.build?.let { RomField(R.string.rom_report_build, it) }
            val profile = when (target) {
                RomTarget.DP11 -> R.string.rom_profile_dp11
                RomTarget.FRAMEWORK_CP2A -> R.string.rom_profile_framework
                RomTarget.UNVERIFIED -> R.string.rom_profile_unverified
            }
            RomField(R.string.rom_report_profile, stringResource(profile))
            if (manifest.dynamicPartitions) Text(stringResource(R.string.rom_report_dynamic), style = type.labelLarge)
            Text(stringResource(R.string.rom_report_layout, manifest.partitions.size, size, manifest.blockSize),
                style = type.bodySmall)
            if (report.canAuditIndependently) {
                RomField(R.string.rom_report_selected, partitionNames(manifest.extraction.partitions))
            }
            TextButton(onClick = { showAll = !showAll }) {
                Text(stringResource(if (showAll) R.string.rom_report_hide else R.string.rom_report_all))
            }
            if (showAll) SelectionContainer {
                Text(partitionNames(manifest.partitions), style = type.bodySmall)
            }
            RomField(R.string.rom_report_operations, partitionNames(manifest.operationTypes.toList()))
            Text(stringResource(if (report.checkedMetadata) R.string.rom_report_metadata_match
                else R.string.rom_report_metadata_absent), style = type.bodySmall)
            RomField(R.string.rom_report_metadata_hash, report.metadataSha256, digest = true)
            report.payloadSha256?.let { RomField(R.string.rom_report_payload_hash, it, digest = true) }
            report.embeddedCertificateSha256?.let { RomField(R.string.rom_certificate_hash, it, digest = true) }
            val signature = when (trust.signature) {
                RomSignature.EMBEDDED_CERTIFICATE_MATCHED -> R.string.rom_signature_matched
                RomSignature.NOT_CHECKED -> R.string.rom_signature_unchecked
                RomSignature.NO_EMBEDDED_CERTIFICATE -> R.string.rom_signature_no_cert
            }
            RomField(R.string.rom_report_signature_state, stringResource(signature))
            RomField(R.string.rom_report_vendor_identity, stringResource(R.string.rom_vendor_unverified))
        }
    }
}

@Composable
private fun RomField(@StringRes label: Int, value: String, digest: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        SelectionContainer {
            Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = if (digest) FontFamily.Monospace else null)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RomAuditResult(report: PartitionAudit, target: RomTarget, dismiss: () -> Unit) {
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val issues = auditFindings(target, report)
    AlertDialog(
        onDismissRequest = dismiss,
        title = {
            Column {
                Text(stringResource(R.string.rom_audit_title), style = type.titleMediumEmphasized)
                Text(stringResource(R.string.rom_audit_platform, report.api, report.entries),
                    style = type.bodySmall, color = colors.onSurfaceVariant)
                val system = listOfNotNull(report.abi, report.build).joinToString(" · ")
                if (system.isNotEmpty()) Text(system, style = type.bodySmall, color = colors.onSurfaceVariant)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionIcon(R.drawable.ic_layers)
                    Column {
                        Text(stringResource(R.string.rom_audit_volumes, report.partitions), style = type.titleSmall)
                        Text(stringResource(R.string.rom_audit_formats, report.erofs, report.partitions - report.erofs),
                            style = type.bodySmall)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionIcon(R.drawable.ic_folder_zip)
                    Column {
                        Text(stringResource(R.string.rom_audit_apex, report.apex), style = type.titleSmall)
                        if (report.pending > 0) Text(stringResource(R.string.rom_audit_candidates, report.pending),
                            style = type.bodySmall)
                        report.duplicateApex?.takeIf { it > 0 }?.let {
                            Text(stringResource(R.string.rom_audit_apex_duplicate, it),
                                style = type.bodySmall, color = colors.error)
                        }
                        report.artContainers?.takeIf { it > 1 }?.let {
                            val error = RomIssue.DUPLICATE_ART in issues
                            Text(stringResource(R.string.rom_audit_art_pair, it), style = type.bodySmall,
                                color = if (error) colors.error else colors.onSurfaceVariant)
                        }
                        if (RomIssue.MISSING_ART in issues) Text(stringResource(R.string.rom_audit_art_missing),
                            style = type.bodySmall, color = colors.error)
                        if (!report.legacy && RomIssue.ART_UNKNOWN in issues) Text(stringResource(R.string.rom_audit_art_unknown),
                            style = type.bodySmall, color = colors.error)
                        when (val count = report.overlappingLibs) {
                            null -> Text(stringResource(R.string.rom_audit_libs_unknown), style = type.bodySmall,
                                color = if (RomIssue.APEX_UNKNOWN in issues) colors.error else colors.onSurfaceVariant)
                            0 -> Unit
                            else -> if (RomIssue.APEX_OVERLAP in issues) {
                                Text(stringResource(R.string.rom_audit_libs_overlap, count),
                                    style = type.bodySmall, color = colors.error)
                            } else if (target == RomTarget.FRAMEWORK_CP2A) {
                                Text(stringResource(R.string.rom_audit_expected_overlap, count),
                                    style = type.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (RomIssue.ABI_UNSUPPORTED in issues) Text(
                    stringResource(R.string.rom_audit_abi_unsupported, report.abi.orEmpty()),
                    style = type.bodySmall, color = colors.error)
                if (report.legacy) Text(stringResource(R.string.rom_audit_legacy),
                    style = type.bodySmall, color = colors.onSurfaceVariant)
                else if (RomIssue.ABI_UNKNOWN in issues) Text(stringResource(R.string.rom_audit_abi_unknown),
                    style = type.bodySmall, color = colors.error)
                if (RomIssue.BUILD_MISMATCH in issues || RomIssue.API_UNSUPPORTED in issues) Text(
                    stringResource(R.string.rom_audit_version_mismatch), style = type.bodySmall, color = colors.error)
                for ((name, found) in listOf(R.string.rom_audit_policy to report.policy, R.string.rom_audit_vintf to report.vintf)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(name), Modifier.weight(1f), style = type.bodyMedium)
                        Text(stringResource(if (found) R.string.rom_audit_found else R.string.rom_audit_missing),
                            style = type.labelLarge, color = if (found) colors.primary else colors.error)
                    }
                }
                Text(stringResource(R.string.rom_audit_disclaimer), style = type.bodySmall, color = colors.onSurfaceVariant)
            }
        },
        confirmButton = {
            Button(onClick = dismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.rom_done)) }
        },
    )
}
