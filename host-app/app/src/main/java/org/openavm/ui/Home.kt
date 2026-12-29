// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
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
import androidx.compose.ui.res.stringResource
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
import org.openavm.userspace.displayLabel

internal enum class HomePage(@StringRes val titleRes: Int) {
    HOME(R.string.start_page_home), IMAGES(R.string.start_page_images),
    OPTIONS(R.string.start_page_options), DIAGNOSTICS(R.string.start_page_diagnostics)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeBar(page: HomePage, navigate: (HomePage) -> Unit) {
    val home = page == HomePage.HOME
    BackHandler(enabled = !home) { navigate(HomePage.HOME) }
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        title = {
            Text(stringResource(page.titleRes), fontWeight = FontWeight.Bold, letterSpacing = if (home) (-0.9).sp else 0.sp,
                style = if (home) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge)
        },
        navigationIcon = {
            if (!home) IconButton(onClick = { navigate(HomePage.HOME) }) {
                Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.start_back_home))
            }
        },
        actions = {
            if (home) FilledTonalIconButton(onClick = { navigate(HomePage.DIAGNOSTICS) }) {
                Icon(painterResource(R.drawable.ic_terminal), stringResource(R.string.start_page_diagnostics))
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
                        Text(stringResource(when {
                            state.running -> R.string.start_running
                            !imported -> R.string.start_no_image
                            fromOta -> R.string.start_ota
                            else -> R.string.start_gsi
                        }), Modifier.padding(horizontal = 12.dp, vertical = 5.dp), style = type.labelLarge)
                    }
                    Text(title, style = type.headlineLarge, fontWeight = FontWeight.Bold, letterSpacing = (-1).sp)
                    Text(stringResource(when {
                        !imported -> R.string.start_choose_image
                        !native -> R.string.start_checks_only
                        else -> R.string.start_arm64
                    }), style = type.bodyMedium)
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
                Text(stringResource(when {
                    state.running -> R.string.start_stop
                    !imported -> R.string.start_import
                    !native -> R.string.start_diagnostics
                    else -> R.string.start_launch
                }), style = type.titleMedium)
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
            Text(stringResource(R.string.start_install), style = type.titleMedium)
        }
        FilledTonalButton(
            onClick = { navigate(HomePage.IMAGES) }, modifier = Modifier.weight(1f).heightIn(min = 60.dp),
            shape = RoundedCornerShape(20.dp), contentPadding = PaddingValues(8.dp),
        ) {
            Icon(painterResource(R.drawable.ic_import), null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.start_import), style = type.titleMedium)
        }
    }
    Text(stringResource(R.string.start_options), Modifier.padding(start = 6.dp, top = 8.dp), style = type.titleMedium, color = colors.primary)
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainerLowest) {
        Column {
            val items = ListItemDefaults.colors(containerColor = Color.Transparent)
            ListItem(
                modifier = Modifier.clickable { navigate(HomePage.OPTIONS) },
                colors = items,
                supportingContent = {
                    val size = stringResource(R.string.start_resolution, screen.width, screen.height)
                    Text(stringResource(R.string.start_display_summary, size, frameCap.displayLabel(peakHz)))
                },
                leadingContent = { Icon(painterResource(R.drawable.ic_tune), null) },
                trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
            ) { Text(stringResource(R.string.start_page_options)) }
            HorizontalDivider(Modifier.padding(start = 56.dp, end = 16.dp), color = colors.surfaceContainerHigh)
            ListItem(
                modifier = Modifier.toggleable(value = network, enabled = !busy, role = Role.Switch, onValueChange = onNetwork),
                colors = items,
                supportingContent = {
                    Text(stringResource(if (network) R.string.start_network_on else R.string.start_network_off))
                },
                leadingContent = { Icon(painterResource(R.drawable.ic_branch), null) },
                trailingContent = { Switch(checked = network, onCheckedChange = null, enabled = !busy) },
            ) { Text(stringResource(R.string.start_network)) }
        }
    }
}
