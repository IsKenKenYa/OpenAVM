// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.openavm.R
import org.openavm.userspace.AppOsSource
import org.openavm.userspace.GuestDownload
import org.openavm.userspace.GuestDownloadList
import org.openavm.userspace.GuestFileError
import org.openavm.userspace.GuestFileException
import org.openavm.userspace.GuestFiles

private fun GuestFileError.messageId() = when (this) {
    GuestFileError.NOT_READY -> R.string.guest_files_not_ready
    GuestFileError.NO_SPACE -> R.string.guest_files_no_space
    GuestFileError.TOO_LARGE -> R.string.guest_files_too_large
    GuestFileError.BAD_NAME -> R.string.guest_files_bad_name
    GuestFileError.CHANGED -> R.string.guest_files_changed
    GuestFileError.IO -> R.string.guest_files_io
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GuestFilesDialog(source: AppOsSource, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val instance = (source as? AppOsSource.Ota)?.id ?: "gsi"
    var pending by rememberSaveable { mutableStateOf<Bundle?>(null) }
    var listing by remember(source) { mutableStateOf<GuestDownloadList?>(null) }
    var message by remember(source) { mutableStateOf("") }
    var error by remember(source) { mutableStateOf<GuestFileError?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun loadOrTransfer(uri: Uri? = null, file: GuestDownload? = null) {
        if (job != null || pending != null) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            job = coroutineContext.job
            message = ""
            error = null
            try {
                // Bring progress and the final import name back into view on a long list.
                listState.requestScrollToItem(0)
                if (uri != null && file != null) {
                    GuestFiles.exportFile(app, source, file, uri)
                    message = context.getString(R.string.guest_files_saved)
                } else if (uri != null) {
                    val saved = GuestFiles.importFile(app, source, uri)
                    message = context.getString(R.string.guest_files_imported, saved.name)
                }
                listing = GuestFiles.list(app, source)
            } catch (cancelled: CancellationException) {
                // The Guest may already have committed the file before cancellation.
                if (uri != null && file == null) listing = null
                message = message.ifEmpty { context.getString(R.string.guest_files_cancelled) }
                throw cancelled
            } catch (failure: Exception) {
                error = (failure as? GuestFileException)?.reason ?: GuestFileError.IO
                if (error == GuestFileError.CHANGED) listing = null
            } finally {
                job = null
            }
        }
    }

    // Save the original selection across recreation, never the document URI or file contents.
    fun picked(uri: Uri?, export: Boolean) {
        val request = pending ?: return
        val name = request.getString("name")
        if (export != (name != null)) return
        pending = null
        when {
            request.getString("instance") != instance -> error = GuestFileError.CHANGED
            uri != null -> loadOrTransfer(uri, name?.let {
                GuestDownload(it, request.getLong("bytes"), request.getLong("modified"))
            })
            listing == null -> loadOrTransfer()
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked(it, false) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        picked(it, true)
    }
    fun pick(file: GuestDownload?) {
        if (pending != null || job != null) return
        error = null
        message = ""
        pending = Bundle().apply {
            putString("instance", instance)
            if (file != null) {
                putString("name", file.name)
                putLong("bytes", file.bytes)
                putLong("modified", file.modified)
            }
        }
        try {
            if (file == null) open.launch(arrayOf("*/*")) else create.launch(file.name)
        } catch (_: ActivityNotFoundException) {
            pending = null
            error = GuestFileError.IO
        }
    }

    LaunchedEffect(source) { if (listing == null) loadOrTransfer() }
    val busy = job != null || pending != null
    val files = listing?.files.orEmpty()
    AlertDialog(
        onDismissRequest = { if (busy) job?.cancel() else onDismiss() },
        title = { Text(stringResource(R.string.guest_files_title)) },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item {
                    val label = stringResource(when (source) {
                        is AppOsSource.Ota -> if (source.framework) R.string.rom_framework_title else R.string.start_ota
                        AppOsSource.Gsi -> R.string.start_gsi
                    })
                    Text(stringResource(R.string.guest_files_folder, label), style = MaterialTheme.typography.titleSmall)
                    if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                    val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    if (message.isNotEmpty()) Text(message, feedback, color = MaterialTheme.colorScheme.primary)
                    error?.let { Text(stringResource(it.messageId()), feedback, color = MaterialTheme.colorScheme.error) }
                    if (listing != null && files.isEmpty()) Text(stringResource(R.string.guest_files_empty))
                    if (listing?.more == true) Text(stringResource(R.string.guest_files_more))
                }
                itemsIndexed(files, key = { _, file -> file.name }) { index, file ->
                    SegmentedListItem(
                        onClick = { pick(file) }, enabled = !busy,
                        shapes = ListItemDefaults.segmentedShapes(index, files.size),
                        supportingContent = { Text(Formatter.formatFileSize(context, file.bytes)) },
                        trailingContent = { Text(stringResource(R.string.guest_files_save)) },
                    ) { Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
            }
        },
        confirmButton = {
            when {
                job != null -> TextButton(onClick = { job?.cancel() }) { Text(stringResource(R.string.flow_cancel)) }
                listing == null -> TextButton(onClick = { loadOrTransfer() }, enabled = !busy) {
                    Text(stringResource(R.string.guest_files_retry))
                }
                else -> Button(onClick = { pick(null) }, enabled = !busy, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.guest_files_import))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.guest_files_close)) }
        },
    )
}
