package org.openavm.userspace

import android.content.pm.ApplicationInfo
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.json.JSONException
import org.json.JSONObject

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
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(color = colors.surfaceContainerLowest, shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = fitScreen, enabled = !busy, role = Role.Switch,
                    onValueChange = onFitScreen,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(checked = fitScreen, onCheckedChange = null, enabled = !busy)
                Text("适应手机屏幕", modifier = Modifier.weight(1f).padding(start = 10.dp))
                Text(
                    "${screen.width} × ${screen.height}",
                    style = type.labelLarge,
                    color = colors.onSurfaceVariant,
                )
            }
            Column {
                Text("当前实例的画面帧率", style = type.titleSmall)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (cap in AppOsFrameCap.entries.filter { it.fps <= peakHz + 0.5f }) {
                        FilterChip(
                            selected = frameCap == cap,
                            onClick = { onFrameCap(cap) },
                            enabled = !busy,
                            label = { Text(cap.label(peakHz)) },
                        )
                    }
                }
                Text("跟随屏幕会请求当前分辨率的最高刷新率。固定档限制传输帧率。实际帧率取决于系统和应用。", style = type.bodySmall, color = colors.onSurfaceVariant)
            }
            if (network) Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = regionalProbe, enabled = !busy, role = Role.Switch,
                    onValueChange = onRegional,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(checked = regionalProbe, onCheckedChange = null, enabled = !busy)
                Text("使用中国大陆网络检测地址（gstatic.cn）", modifier = Modifier.padding(start = 10.dp))
            }
            Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = trimCached, enabled = !busy, role = Role.Switch,
                    onValueChange = onTrim,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Switch(checked = trimCached, onCheckedChange = null, enabled = !busy)
                Text("本次启动后释放虚拟机缓存进程", modifier = Modifier.padding(start = 10.dp))
            }
            if (trimCached) Text(
                "仅普通启动生效。清理后，虚拟机里的后台应用可能重新加载。",
                style = type.bodySmall,
            )
            Text("首次准备需要 5 GiB 可用空间。切到后台、设备过热或连接中断会停止系统。低帧率回退最长 120 秒。", style = type.bodySmall, color = colors.onSurfaceVariant)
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
            Text("系统启动检查", style = type.titleLarge)
            if (fromOta) Text("切回 GSI 实例可运行启动检查。", style = type.bodyMedium)
            else if (!available) Text("请先导入 GSI 镜像。", style = type.bodyMedium)
            if (state.nativeStatus.isNotBlank()) {
                Text(state.nativeStatus, style = type.bodyMedium)
            }
            if (state.running) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Button(onClick = onCancel) { Text("停止检查") }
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
                    Text("附加检查 · 编译平台 SELinux 策略（最多 ${GuestPolicy.MAX_MINUTES} 分钟）", style = type.bodyMedium)
                }
            }
            if (!state.running && !fromOta) Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = { onStart(includePolicy, false) },
                enabled = available && !busy,
            ) {
                Text("运行 GSI 启动检查")
            }
            if (!state.running && !fromOta && available && LocalContext.current.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onStart(includePolicy, true) },
                    enabled = !busy,
                ) {
                    Text("含图形服务检查")
                }
            }
            if (state.graphics.isNotBlank()) {
                Text("图形检查结果", style = type.titleMedium)
                Text(state.graphics, style = type.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (state.error.isNotBlank()) {
                Text(state.error.take(1024), style = type.bodyMedium, color = colors.error)
            }
            if (state.result.isNotBlank()) {
                TextButton(onClick = { showDetails = !showDetails }) {
                    Text(if (showDetails) "收起诊断详情" else "查看诊断详情")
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
