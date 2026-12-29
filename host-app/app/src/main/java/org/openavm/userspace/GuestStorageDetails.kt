// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.SegmentedListItem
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openavm.R

@get:StringRes
private val GuestArea.labelRes: Int
    get() = when (this) {
        GuestArea.IMAGE -> R.string.start_storage_image
        GuestArea.STORE -> R.string.start_storage_store
        GuestArea.DATA -> R.string.start_storage_data
        GuestArea.STATE -> R.string.start_storage_state
        GuestArea.CACHE -> R.string.start_storage_cache
        GuestArea.OTA_IMAGES -> R.string.start_storage_ota_images
        GuestArea.OTA_INSTANCE -> R.string.start_storage_ota_instance
    }

@Composable
internal fun GuestStorageDetails(busy: Boolean) {
    var request by remember(busy) { mutableIntStateOf(0) }
    if (request == 0) {
        SegmentedListItem(
            onClick = { request++ }, enabled = !busy,
            shapes = ListItemDefaults.segmentedShapes(1, 2),
            leadingContent = { Icon(painterResource(R.drawable.ic_storage), null) },
            trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
        ) { Text(stringResource(R.string.start_storage_show)) }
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
                TextButton(onClick = { request = 0 }) { Text(stringResource(R.string.start_storage_hide)) }
                TextButton(onClick = { request++ }, enabled = result != null) { Text(stringResource(R.string.start_storage_refresh)) }
            }
            when {
                result == null -> Text(stringResource(R.string.start_storage_measuring))
                sizes == null -> Text(stringResource(R.string.start_storage_error), color = MaterialTheme.colorScheme.error)
                else -> {
                    Text(
                        stringResource(R.string.start_storage_total, Formatter.formatFileSize(context, sizes.values.sum())),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    for ((area, bytes) in sizes) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(area.labelRes), modifier = Modifier.weight(1f))
                            Text(Formatter.formatFileSize(context, bytes))
                        }
                    }
                    Text(stringResource(R.string.start_storage_help), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
