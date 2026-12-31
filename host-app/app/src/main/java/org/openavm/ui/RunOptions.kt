// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.openavm.BuildConfig
import org.openavm.R
import org.openavm.userspace.AppOsFrameCap
import org.openavm.userspace.AppOsGpuDisplay
import org.openavm.userspace.AppOsScreen
import org.openavm.userspace.GuestStorageDetails
import org.openavm.userspace.displayLabel

// Keep the saved choice and the picker in agreement on fractional refresh rates.
internal fun AppOsFrameCap.availableAt(peakHz: Float): Boolean =
    this == AppOsFrameCap.DISPLAY || (peakHz.isFinite() && fps <= peakHz + 0.5f)

@Composable
internal fun RunOptions(
    busy: Boolean,
    screen: AppOsScreen,
    desktop: AppOsGpuDisplay?,
    fitScreen: Boolean,
    onFitScreen: (Boolean) -> Unit,
    frameCap: AppOsFrameCap,
    onFrameCap: (AppOsFrameCap) -> Unit,
    peakHz: Float,
    trimCached: Boolean, onTrim: (Boolean) -> Unit,
    network: Boolean, onNetwork: (Boolean) -> Unit, regionalProbe: Boolean, onRegional: (Boolean) -> Unit,
    onGpu: (Boolean) -> Unit,
    phone: AppOsGpuDisplay?, nativeGpu: Boolean, onNativeGpu: (Boolean) -> Unit,
    onVulkan: (Boolean) -> Unit,
    rememberGpu: Boolean, onRememberGpu: (Boolean) -> Unit,
    startFullscreen: Boolean, onFullscreen: (Boolean) -> Unit,
) {
    val gpuDesktop = desktop != null
    val native = phone?.takeIf { gpuDesktop && nativeGpu }
    val canChooseNative = BuildConfig.GFX_DESKTOP && gpuDesktop && phone != null
    val showGpuOptions = BuildConfig.GFX_DESKTOP && gpuDesktop
    var showRates by rememberSaveable { mutableStateOf(false) }

    HomePanels(system = {
        ResolutionSummary(phone, desktop?.width ?: screen.width, desktop?.height ?: screen.height)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            SectionHeading(R.string.settings_screen)
            SegmentedListItem(
                onClick = { showRates = true }, enabled = !busy,
                shapes = ListItemDefaults.segmentedShapes(0, 3),
                leadingContent = { Icon(painterResource(R.drawable.ic_speed), null) },
                supportingContent = { Text(frameCap.displayLabel(peakHz)) },
                trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
            ) { Text(stringResource(R.string.start_rate)) }
            SettingSwitch(
                R.drawable.ic_open_in_full, R.string.start_fit, fitScreen && native == null,
                !busy && native == null, onFitScreen, 1, 3,
                hint = if (native != null) R.string.settings_fit_native else null,
            )
            SettingSwitch(
                R.drawable.ic_crop_square, R.string.start_fullscreen_default, startFullscreen, !busy,
                onFullscreen, 2, 3,
            )
        }
        if (BuildConfig.GFX_DESKTOP) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SectionHeading(R.string.settings_graphics)
                val count = if (!showGpuOptions) 1 else if (canChooseNative) 4 else 3
                SettingSwitch(
                    R.drawable.ic_memory, R.string.start_gpu, gpuDesktop, !busy && !trimCached, onGpu, 0, count,
                    hint = when {
                        trimCached -> R.string.settings_gpu_blocked
                        rememberGpu && gpuDesktop -> null
                        else -> R.string.settings_gpu_help
                    },
                )
                if (canChooseNative) {
                    SettingSwitch(R.drawable.ic_phone, R.string.start_native_gpu, nativeGpu, !busy, onNativeGpu, 1, count)
                }
                if (showGpuOptions) {
                    SettingSwitch(
                        R.drawable.ic_layers, R.string.start_vulkan, desktop.vulkan, !busy, onVulkan, count - 2, count,
                        hint = if (desktop.vulkan) R.string.start_vulkan_help else null,
                    )
                    SettingSwitch(
                        R.drawable.ic_tune, R.string.settings_remember_gpu, rememberGpu, !busy, onRememberGpu, count - 1, count,
                        hint = if (rememberGpu) R.string.settings_remember_gpu_help else null,
                    )
                }
            }
        }
    }, details = {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            SectionHeading(R.string.settings_connectivity)
            SettingSwitch(
                R.drawable.ic_wifi, R.string.start_network, network, !busy, onNetwork, 0, if (network) 2 else 1,
                hint = if (network) R.string.start_network_on else R.string.start_network_off,
            )
            if (network) {
                SettingSwitch(R.drawable.ic_branch, R.string.start_region, regionalProbe, !busy, onRegional, 1, 2,
                    hint = R.string.settings_region_hint)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            SectionHeading(R.string.settings_resources)
            SettingSwitch(
                R.drawable.ic_layers, R.string.start_trim, trimCached, !busy && !gpuDesktop, onTrim, 0, 2,
                hint = if (gpuDesktop) R.string.settings_trim_blocked else R.string.start_trim_help,
            )
            GuestStorageDetails(busy)
        }
        var showNotes by rememberSaveable { mutableStateOf(false) }
        Column {
            TextButton(onClick = { showNotes = !showNotes }) {
                Icon(painterResource(R.drawable.ic_info), null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.settings_notes))
            }
            if (showNotes) {
                Text(
                    stringResource(R.string.start_fullscreen_help) + "\n" + stringResource(R.string.start_limits),
                    Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    })
    if (showRates && !busy) {
        FrameRatePicker(frameCap, peakHz, onFrameCap, onDismiss = { showRates = false })
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ResolutionSummary(phone: AppOsGpuDisplay?, width: Int, height: Int) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    @Composable fun Metric(@StringRes name: Int, value: String) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(name), style = type.labelMedium)
            Text(value, style = type.titleLargeEmphasized)
        }
    }
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.secondaryContainer) {
        FlowRow(
            Modifier.fillMaxWidth().padding(20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            maxItemsInEachRow = if (LocalDensity.current.fontScale > 1.15f) 1 else 2,
        ) {
            Metric(R.string.start_phone_screen, if (phone == null) stringResource(R.string.start_size_unknown)
                else stringResource(R.string.start_resolution, phone.width, phone.height))
            Metric(R.string.start_guest_render, stringResource(R.string.start_resolution, width, height))
        }
    }
}

@Composable
private fun SettingSwitch(
    @DrawableRes icon: Int, @StringRes title: Int, checked: Boolean, enabled: Boolean,
    onChange: (Boolean) -> Unit, index: Int, count: Int, @StringRes hint: Int? = null,
) {
    SegmentedListItem(
        checked = checked, onCheckedChange = onChange, enabled = enabled,
        modifier = Modifier.semantics { role = Role.Switch },
        shapes = ListItemDefaults.segmentedShapes(index, count),
        leadingContent = { Icon(painterResource(icon), null) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        supportingContent = hint?.let { { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) } },
    ) { Text(stringResource(title)) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FrameRatePicker(
    selected: AppOsFrameCap, peakHz: Float, onSelect: (AppOsFrameCap) -> Unit, onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        LazyColumn(
            Modifier.fillMaxWidth().selectableGroup(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item {
                Column(Modifier.padding(horizontal = 8.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.start_rate), Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(R.string.start_rate_help), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val steps = AppOsFrameCap.entries.filter { it.availableAt(peakHz) }
            itemsIndexed(steps, key = { _, cap -> cap.name }) { index, cap ->
                SegmentedListItem(
                    selected = selected == cap,
                    modifier = Modifier.semantics { role = Role.RadioButton },
                    onClick = { onSelect(cap); onDismiss() },
                    shapes = ListItemDefaults.segmentedShapes(index, steps.size),
                    trailingContent = { RadioButton(selected = selected == cap, onClick = null) },
                ) { Text(cap.displayLabel(peakHz)) }
            }
        }
    }
}
