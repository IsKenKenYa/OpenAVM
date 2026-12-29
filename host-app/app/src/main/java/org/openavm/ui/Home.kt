// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openavm.BuildConfig
import org.openavm.R
import org.openavm.userspace.AppOsFrameCap
import org.openavm.userspace.AppOsScreen
import org.openavm.userspace.UserspaceState

internal enum class HomePage(val title: String) {
    HOME("OpenAVM"), IMAGES("系统镜像"), OPTIONS("显示与性能"), DIAGNOSTICS("运行诊断")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeBar(page: HomePage, navigate: (HomePage) -> Unit) {
    val home = page == HomePage.HOME
    BackHandler(enabled = !home) { navigate(HomePage.HOME) }
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        title = {
            Text(page.title, fontWeight = FontWeight.Bold, letterSpacing = if (home) (-0.9).sp else 0.sp,
                style = if (home) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge)
        },
        navigationIcon = {
            if (!home) IconButton(onClick = { navigate(HomePage.HOME) }) {
                Icon(painterResource(R.drawable.ic_arrow_back), "返回首页")
            }
        },
        actions = {
            if (home) FilledTonalIconButton(onClick = { navigate(HomePage.DIAGNOSTICS) }) {
                Icon(painterResource(R.drawable.ic_terminal), "运行诊断")
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SystemCard(
    title: String, imported: Boolean, fromOta: Boolean, busy: Boolean, state: UserspaceState,
    onLaunch: () -> Unit, onCancel: () -> Unit, navigate: (HomePage) -> Unit,
) {
    val native = BuildConfig.APPOS_RUNTIME
    val ink = Color(0xFF231E4B)
    val type = MaterialTheme.typography
    Surface(shape = RoundedCornerShape(32.dp), contentColor = ink, color = Color(0xFFE5E1FF)) {
        Column(Modifier.fillMaxWidth().background(Brush.linearGradient(
            listOf(Color(0xFFECE8FF), Color(0xFFC0B3FF))
        )).padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(color = Color.White.copy(alpha = .62f), shape = CircleShape, contentColor = ink) {
                        Text(when {
                            state.running -> "运行中"
                            !imported -> "尚未导入"
                            fromOta -> "卡刷包实例"
                            else -> "GSI 实例"
                        }, Modifier.padding(horizontal = 12.dp, vertical = 5.dp), style = type.labelLarge)
                    }
                    Text(title, style = type.headlineLarge, fontWeight = FontWeight.Bold, letterSpacing = (-1).sp)
                    Text(when {
                        !imported -> "选择 GSI 或 ROM 卡刷包"
                        !native -> "当前版本仅提供启动检查"
                        else -> "原生 ARM64  ·  实验版"
                    }, style = type.bodyMedium)
                }
                // Material 3 Expressive shapes scale independently of the system font.
                Box(Modifier.size(104.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.fillMaxSize().rotate(-12f).background(Color(0xFF5842C9), MaterialShapes.Cookie9Sided.toShape()))
                    Icon(painterResource(R.drawable.ic_phone), null, Modifier.size(64.dp).rotate(14f), tint = Color.White)
                    Box(Modifier.size(34.dp).align(Alignment.BottomEnd)
                        .background(Color(0xFFDBFA85), MaterialShapes.Sunny.toShape()))
                }
            }
            if (state.running) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = ink, trackColor = Color.White)
                Text(state.progress.take(200), style = type.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            Button(
                enabled = !busy || state.running,
                onClick = {
                    when {
                        state.running -> onCancel()
                        !imported -> navigate(HomePage.IMAGES)
                        !native -> navigate(HomePage.DIAGNOSTICS)
                        else -> onLaunch()
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = ink, contentColor = Color.White),
                shapes = ButtonDefaults.shapes(),
            ) {
                Icon(painterResource(when {
                    state.running -> R.drawable.ic_power
                    !imported -> R.drawable.ic_import
                    !native -> R.drawable.ic_terminal
                    else -> R.drawable.ic_play
                }), null)
                Spacer(Modifier.width(8.dp))
                Text(when {
                    state.running -> "停止"
                    !imported -> "导入系统"
                    !native -> "打开运行诊断"
                    else -> "启动系统"
                }, style = type.titleMedium)
            }
        }
    }
}

@Composable
internal fun HomeActions(
    busy: Boolean, screen: AppOsScreen, frameCap: AppOsFrameCap, peakHz: Float, onSelectApk: () -> Unit,
    network: Boolean, onNetwork: (Boolean) -> Unit, navigate: (HomePage) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledTonalButton(
            onClick = onSelectApk, enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 60.dp),
            shape = RoundedCornerShape(20.dp), contentPadding = PaddingValues(8.dp),
            colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.primaryContainer, contentColor = colors.onPrimaryContainer),
        ) {
            Icon(painterResource(R.drawable.ic_install), null)
            Spacer(Modifier.width(8.dp))
            Text("安装应用", style = type.titleMedium)
        }
        FilledTonalButton(
            onClick = { navigate(HomePage.IMAGES) }, modifier = Modifier.weight(1f).heightIn(min = 60.dp),
            shape = RoundedCornerShape(20.dp), contentPadding = PaddingValues(8.dp),
        ) {
            Icon(painterResource(R.drawable.ic_import), null)
            Spacer(Modifier.width(8.dp))
            Text("导入系统", style = type.titleMedium)
        }
    }
    Text("启动选项", Modifier.padding(start = 6.dp, top = 8.dp), style = type.titleMedium, color = colors.primary)
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainerLowest) {
        Column {
            val items = ListItemDefaults.colors(containerColor = Color.Transparent)
            ListItem(
                modifier = Modifier.clickable { navigate(HomePage.OPTIONS) },
                colors = items,
                supportingContent = { Text("${screen.width} × ${screen.height}   ·   ${frameCap.label(peakHz)}") },
                leadingContent = { Icon(painterResource(R.drawable.ic_tune), null) },
                trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
            ) { Text("显示与性能") }
            HorizontalDivider(Modifier.padding(start = 56.dp, end = 16.dp), color = colors.surfaceContainerHigh)
            ListItem(
                modifier = Modifier.toggleable(value = network, enabled = !busy, role = Role.Switch, onValueChange = onNetwork),
                colors = items,
                supportingContent = { Text(if (network) "允许可信应用访问公网 80、443 端口，可能产生流量费用。" else "仅对下一次普通启动生效") },
                leadingContent = { Icon(painterResource(R.drawable.ic_branch), null) },
                trailingContent = { Switch(checked = network, onCheckedChange = null, enabled = !busy) },
            ) { Text("本次联网") }
        }
    }
}
