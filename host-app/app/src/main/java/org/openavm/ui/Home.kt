// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.openavm.BuildConfig
import org.openavm.R
import org.openavm.userspace.AppOsFrameCap
import org.openavm.userspace.UserspaceState
import org.openavm.userspace.displayLabel

@Composable
internal fun HomePanels(system: @Composable () -> Unit, details: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // FlowRow queries intrinsic heights for weighted children, which a responsive card cannot supply.
        val gap = Arrangement.spacedBy(12.dp)
        if (maxWidth >= 600.dp && LocalDensity.current.fontScale <= 1.3f) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = gap) { system() }
                Column(Modifier.weight(1f), verticalArrangement = gap) { details() }
            }
        } else {
            Column(verticalArrangement = gap) {
                system()
                details()
            }
        }
    }
}

@Composable
internal fun SetupGuide() {
    val native = BuildConfig.APPOS_RUNTIME
    val count = if (native) 3 else 2
    @Composable fun Step(index: Int, @DrawableRes icon: Int, @StringRes title: Int, @StringRes text: Int) {
        SegmentedListItem(
            shapes = ListItemDefaults.segmentedShapes(index, count),
            leadingContent = { ActionIcon(icon) },
            supportingContent = { Text(stringResource(text)) },
        ) { Text(stringResource(title)) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SectionHeading(R.string.setup_heading)
        Step(0, R.drawable.ic_layers, R.string.setup_source,
            if (native) R.string.setup_compatible else R.string.setup_files)
        if (native) {
            Step(1, R.drawable.ic_storage, R.string.setup_space, R.string.setup_free)
            Step(2, R.drawable.ic_phone, R.string.setup_session, R.string.setup_background)
        } else {
            Step(1, R.drawable.ic_terminal, R.string.setup_checks, R.string.setup_diagnostics)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SystemCard(
    title: String, imported: Boolean, fromOta: Boolean, busy: Boolean, state: UserspaceState,
    onLaunch: () -> Unit, onCancel: () -> Unit, navigate: (HomePage) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val native = BuildConfig.APPOS_RUNTIME
    val running = state.running
    val (icon, action) = when {
        running -> R.drawable.ic_power to R.string.start_stop
        !imported -> R.drawable.ic_import to R.string.start_import
        !native -> R.drawable.ic_terminal to R.string.start_diagnostics
        else -> R.drawable.ic_play to R.string.start_launch
    }
    Surface(
        shape = MaterialTheme.shapes.extraLargeIncreased,
        color = colors.primaryContainer,
        contentColor = colors.onPrimaryContainer,
    ) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val fontScale = LocalDensity.current.fontScale
                val largeTitle = maxWidth >= 300.dp && fontScale <= 1.1f
                val showArt = maxWidth >= 264.dp && fontScale <= 1.35f
                val artSize = (maxWidth * .34f).coerceAtMost(128.dp)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(shape = CircleShape, color = colors.surface, contentColor = colors.onSurface) {
                            Text(
                                stringResource(when {
                                    running -> R.string.start_running
                                    !imported -> R.string.start_no_image
                                    fromOta -> R.string.start_ota
                                    else -> R.string.start_gsi
                                }),
                                Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                style = type.labelLargeEmphasized,
                            )
                        }
                        Text(title, Modifier.semantics { heading() }, fontWeight = FontWeight.Medium,
                            style = if (largeTitle) type.headlineLargeEmphasized
                            else type.headlineMediumEmphasized)
                        Text(stringResource(when {
                            !native -> R.string.start_checks_only
                            !imported -> R.string.start_choose_image
                            else -> R.string.start_arm64
                        }), style = type.bodyMedium)
                    }
                    if (showArt) {
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.size(artSize), contentAlignment = Alignment.Center) {
                            Box(Modifier.fillMaxSize().rotate(12f)
                                .background(colors.primary, MaterialShapes.Cookie12Sided.toShape()),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(painterResource(R.drawable.ic_phone), null, Modifier.fillMaxSize(.65f),
                                    tint = colors.onPrimary)
                                Icon(painterResource(R.drawable.ic_launcher_foreground), null,
                                    Modifier.fillMaxSize(.5f), tint = colors.onPrimary)
                            }
                            Box(Modifier.align(Alignment.BottomEnd).fillMaxSize(.38f)
                                .background(colors.tertiaryContainer, MaterialShapes.Sunny.toShape()),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(painterResource(icon), null, Modifier.fillMaxSize(.58f),
                                    tint = colors.onTertiaryContainer)
                            }
                        }
                    }
                }
            }
            if (running) {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                if (state.progress.isNotBlank()) {
                    Text(state.progress.take(200), style = type.bodyMedium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
            val height = ButtonDefaults.MediumContainerHeight
            Button(
                enabled = !busy || running,
                onClick = {
                    when {
                        running -> onCancel()
                        !imported -> navigate(HomePage.IMAGES)
                        !native -> navigate(HomePage.DIAGNOSTICS)
                        else -> onLaunch()
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = height),
                shapes = ButtonDefaults.shapesFor(height),
                contentPadding = ButtonDefaults.contentPaddingFor(height),
            ) {
                Icon(painterResource(icon), null, Modifier.size(ButtonDefaults.iconSizeFor(height)))
                Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(height)))
                Text(stringResource(action), style = ButtonDefaults.textStyleFor(height))
            }
        }
    }
}

@Composable
internal fun SectionHeading(@StringRes label: Int) {
    Text(stringResource(label), Modifier.padding(start = 8.dp, top = 4.dp, bottom = 6.dp)
        .semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun ActionIcon(@DrawableRes icon: Int, active: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = CircleShape, color = if (active) colors.primary else colors.secondaryContainer) {
        Icon(painterResource(icon), null, Modifier.padding(10.dp).size(22.dp))
    }
}

@Composable
internal fun HomeActions(
    busy: Boolean, width: Int, height: Int, frameCap: AppOsFrameCap, peakHz: Float, onSelectApk: () -> Unit,
    apkProgress: () -> Int?, cancelRead: () -> Unit,
    network: Boolean, onNetwork: (Boolean) -> Unit, onFiles: () -> Unit, navigate: (HomePage) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SectionHeading(R.string.start_options)
        val percent = apkProgress()
        if (percent != null) {
            SegmentedListItem(
                shapes = ListItemDefaults.segmentedShapes(0, 4),
                leadingContent = {
                    if (percent in 1..99) {
                        CircularProgressIndicator(progress = { percent / 100f }, modifier = Modifier.size(40.dp))
                    } else CircularProgressIndicator(Modifier.size(40.dp))
                },
                supportingContent = {
                    Text(when (percent) {
                        0 -> stringResource(R.string.apk_reading)
                        100 -> stringResource(R.string.flow_apk_check)
                        else -> stringResource(R.string.apk_read_percent, percent)
                    })
                },
                trailingContent = {
                    TextButton(onClick = cancelRead) { Text(stringResource(R.string.flow_cancel)) }
                },
            ) { Text(stringResource(R.string.start_install)) }
        } else SegmentedListItem(
            onClick = onSelectApk, enabled = !busy,
            shapes = ListItemDefaults.segmentedShapes(0, 4),
            leadingContent = { ActionIcon(R.drawable.ic_install) },
            supportingContent = { Text(stringResource(R.string.home_pick_apk)) },
            trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
        ) { Text(stringResource(R.string.start_install)) }
        SegmentedListItem(
            onClick = { navigate(HomePage.OPTIONS) },
            shapes = ListItemDefaults.segmentedShapes(1, 4),
            leadingContent = { ActionIcon(R.drawable.ic_tune) },
            supportingContent = {
                val size = stringResource(R.string.start_resolution, width, height)
                Text(stringResource(R.string.start_display_summary, size, frameCap.displayLabel(peakHz)))
            },
            trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
        ) { Text(stringResource(R.string.start_page_options)) }
        SegmentedListItem(
            checked = network, onCheckedChange = onNetwork, enabled = !busy,
            modifier = Modifier.semantics { role = Role.Switch },
            shapes = ListItemDefaults.segmentedShapes(2, 4),
            leadingContent = { ActionIcon(R.drawable.ic_wifi, active = network && !busy) },
            supportingContent = { Text(stringResource(if (network) R.string.home_online else R.string.home_offline)) },
            trailingContent = { Switch(checked = network, onCheckedChange = null, enabled = !busy) },
        ) { Text(stringResource(R.string.start_network)) }
        SegmentedListItem(
            onClick = onFiles, enabled = !busy,
            shapes = ListItemDefaults.segmentedShapes(3, 4),
            leadingContent = { ActionIcon(R.drawable.ic_import) },
            supportingContent = { Text(stringResource(R.string.guest_files_subtitle)) },
            trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
        ) { Text(stringResource(R.string.guest_files_title)) }
    }
}

@Composable
internal fun HomeNotice(message: String, failed: Boolean, busy: Boolean, details: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = details, enabled = !busy, shape = MaterialTheme.shapes.large,
        color = if (failed) colors.errorContainer else colors.tertiaryContainer,
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(painterResource(R.drawable.ic_info), null)
            Text(message.take(120), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium)
            if (!busy) Icon(painterResource(R.drawable.ic_chevron_right), stringResource(R.string.start_page_diagnostics))
        }
    }
}
