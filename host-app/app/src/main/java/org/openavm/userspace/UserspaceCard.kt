package org.openavm.userspace

import android.content.pm.ApplicationInfo
import android.util.Size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.json.JSONException
import org.json.JSONObject
import org.openavm.R
import kotlin.math.round

internal data class UserspaceState(
    val running: Boolean = false,
    val progress: String = "",
    val result: String = "",
    val error: String = "",
    val graphics: String = "",
    val nativeStatus: String = "",
    val notice: String = "",
) {
    // Technical checks belong in diagnostics, even after the guest stops.
    val homeMessage: String get() = if (running) "" else error.ifBlank { notice }
}

@Composable
internal fun AppOsFrameCap.displayLabel(peakHz: Float): String = when {
    this != AppOsFrameCap.DISPLAY -> stringResource(R.string.start_rate_fps, fps)
    peakHz.isFinite() && peakHz > 0f -> stringResource(R.string.start_rate_hz, round(peakHz).toInt())
    else -> stringResource(R.string.start_rate_auto)
}

@Composable
internal fun RunOptions(
    busy: Boolean,
    screen: AppOsScreen,
    fitScreen: Boolean,
    onFitScreen: (Boolean) -> Unit,
    frameCap: AppOsFrameCap,
    onFrameCap: (AppOsFrameCap) -> Unit,
    peakHz: Float,
    trimCached: Boolean, onTrim: (Boolean) -> Unit,
    network: Boolean, regionalProbe: Boolean, onRegional: (Boolean) -> Unit,
    gpuDesktop: Boolean, onGpu: (Boolean) -> Unit,
    nativeSize: Size?, nativeGpu: Boolean, onNativeGpu: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val phone = nativeSize?.takeIf { it.width > 0 && it.height > 0 }
    val native = phone?.takeIf { gpuDesktop && nativeGpu }
    Surface(color = colors.surfaceContainerLowest, shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.start_phone_screen), style = type.labelMedium, color = colors.onSurfaceVariant)
                    Text(
                        if (phone == null) stringResource(R.string.start_size_unknown)
                        else stringResource(R.string.start_resolution, phone.width, phone.height),
                        style = type.titleMedium,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.start_guest_render), style = type.labelMedium, color = colors.onSurfaceVariant)
                    Text(
                        stringResource(R.string.start_resolution, native?.width ?: screen.width, native?.height ?: screen.height),
                        style = type.titleMedium,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = fitScreen, enabled = !busy && native == null, role = Role.Switch,
                    onValueChange = onFitScreen,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(checked = fitScreen, onCheckedChange = null, enabled = !busy && native == null)
                Text(stringResource(R.string.start_fit), modifier = Modifier.weight(1f).padding(start = 10.dp))
            }
            Column {
                Text(stringResource(R.string.start_rate), style = type.titleSmall)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (cap in AppOsFrameCap.entries.filter { it.fps <= peakHz + 0.5f }) {
                        FilterChip(
                            selected = frameCap == cap,
                            onClick = { onFrameCap(cap) },
                            enabled = !busy,
                            label = { Text(cap.displayLabel(peakHz)) },
                        )
                    }
                }
                Text(stringResource(R.string.start_rate_help), style = type.bodySmall, color = colors.onSurfaceVariant)
            }
            if (org.openavm.BuildConfig.GFX_DESKTOP) Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = gpuDesktop, enabled = !busy && !trimCached, role = Role.Switch,
                    onValueChange = onGpu,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(checked = gpuDesktop, onCheckedChange = null, enabled = !busy && !trimCached)
                Text(stringResource(R.string.start_gpu), modifier = Modifier.padding(start = 10.dp))
            }
            if (gpuDesktop && phone != null) Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = nativeGpu, enabled = !busy, role = Role.Switch,
                    onValueChange = onNativeGpu,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(checked = nativeGpu, onCheckedChange = null, enabled = !busy)
                Text(stringResource(R.string.start_native_gpu), modifier = Modifier.padding(start = 10.dp))
            }
            if (network) Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = regionalProbe, enabled = !busy, role = Role.Switch,
                    onValueChange = onRegional,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(checked = regionalProbe, onCheckedChange = null, enabled = !busy)
                Text(stringResource(R.string.start_region), modifier = Modifier.padding(start = 10.dp))
            }
            Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = trimCached, enabled = !busy && !gpuDesktop, role = Role.Switch,
                    onValueChange = onTrim,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(checked = trimCached, onCheckedChange = null, enabled = !busy && !gpuDesktop)
                Text(stringResource(R.string.start_trim), modifier = Modifier.padding(start = 10.dp))
            }
            if (trimCached) Text(
                stringResource(R.string.start_trim_help),
                style = type.bodySmall,
            )
            Text(stringResource(R.string.start_limits), style = type.bodySmall, color = colors.onSurfaceVariant)
            GuestStorageDetails(busy)
        }
    }
}

@Composable
internal fun UserspaceCard(
    available: Boolean,
    busy: Boolean,
    state: UserspaceState,
    fromOta: Boolean,
    onStart: (includePolicy: Boolean, includeGraphics: Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    var includePolicy by rememberSaveable { mutableStateOf(false) }
    var showDetails by rememberSaveable(state.running) { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.start_check), style = type.titleLarge)
            if (fromOta) Text(stringResource(R.string.start_check_gsi), style = type.bodyMedium)
            else if (!available) Text(stringResource(R.string.start_check_missing), style = type.bodyMedium)
            if (state.nativeStatus.isNotBlank()) {
                Text(state.nativeStatus, style = type.bodyMedium)
            }
            if (state.running) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Button(onClick = onCancel) { Text(stringResource(R.string.start_check_stop)) }
            }
            if (state.running && state.progress.isNotBlank()) {
                Text(state.progress.take(256), style = type.labelLarge, color = colors.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (available && !fromOta && !state.running) {
                Row(
                    modifier = Modifier.fillMaxWidth().toggleable(
                        value = includePolicy, enabled = !busy, role = Role.Checkbox,
                        onValueChange = { includePolicy = it },
                    ).padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(checked = includePolicy, onCheckedChange = null, enabled = !busy)
                    Text(stringResource(R.string.start_check_policy, GuestPolicy.MAX_MINUTES), style = type.bodyMedium)
                }
            }
            if (!state.running && !fromOta) Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = { onStart(includePolicy, false) },
                enabled = available && !busy,
            ) {
                Text(stringResource(R.string.start_check_run))
            }
            if (!state.running && !fromOta && available && LocalContext.current.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onStart(includePolicy, true) },
                    enabled = !busy,
                ) {
                    Text(stringResource(R.string.start_check_graphics))
                }
            }
            if (state.graphics.isNotBlank()) {
                Text(stringResource(R.string.start_check_result), style = type.titleMedium)
                Text(state.graphics, style = type.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (state.error.isNotBlank()) {
                Text(state.error.take(1024), style = type.bodyMedium, color = colors.error)
            }
            if (state.result.isNotBlank()) {
                TextButton(onClick = { showDetails = !showDetails }) {
                    Text(stringResource(if (showDetails) R.string.start_check_hide else R.string.start_check_show))
                }
                if (showDetails) Text(state.result.take(8192), style = type.bodyMedium)
            }
        }
    }
}

private val buildField = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")

// 只展示镜像元数据。启动状态必须由实际进程的执行结果单独给出。
internal data class GsiInfo(val release: String, val summary: String)

internal fun parseInspection(envelope: String): String = inspectGsiInfo(envelope).summary

internal fun inspectGsiInfo(envelope: String): GsiInfo {
    require(envelope.length <= 128 * 1024) { "GSI 检查结果过长" }
    val root = try {
        JSONObject(envelope)
    } catch (err: JSONException) {
        throw IllegalArgumentException("GSI 检查结果格式错误", err)
    }
    when (root.opt("ok")) {
        "true" -> Unit
        "false" -> error((root.opt("error") as? String)?.take(512)?.takeIf { it.isNotBlank() } ?: "GSI 检查失败")
        else -> error("缺少有效的 GSI 检查状态")
    }
    val data = requireNotNull(root.optJSONObject("data")) { "缺少 GSI 元数据" }
    fun field(name: String): String {
        val value = data.opt(name) as? String
        require(value != null && buildField.matches(value)) { "无效的 GSI 字段 $name" }
        return value
    }
    fun count(name: String, range: IntRange): Int {
        val value = requireNotNull(data.opt(name) as? Number) { "缺少 GSI 数值 $name" }
        require((value is Int || value is Long) && value.toLong() in range) {
            "无效的 GSI 数值 $name"
        }
        return value.toInt()
    }
    val release = field("release")
    val build = field("build_id")
    val sdk = count("sdk", 1..10_000)
    val dependencies = count("init_needed", 0..65_535)
    val apex = count("apex_count", 0..65_535)
    return GsiInfo(release, "Android $release · API $sdk · ARM64\n$build · init 依赖 $dependencies 项 · /system/apex 下 $apex 个包")
}
