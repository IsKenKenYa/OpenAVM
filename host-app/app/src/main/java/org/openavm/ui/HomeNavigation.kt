// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.openavm.BuildConfig
import org.openavm.R

internal enum class HomePage(
    @StringRes val titleRes: Int,
    @StringRes val navRes: Int,
    @DrawableRes val iconRes: Int,
) {
    HOME(R.string.start_page_home, R.string.nav_home, R.drawable.ic_home),
    IMAGES(R.string.start_page_images, R.string.nav_systems, R.drawable.ic_layers),
    OPTIONS(R.string.nav_settings, R.string.nav_settings, R.drawable.ic_settings),
    DIAGNOSTICS(R.string.start_page_diagnostics, R.string.nav_checks, R.drawable.ic_terminal),
}

internal fun homeDestinations(runtime: Boolean) = listOf(
    HomePage.HOME, HomePage.IMAGES, if (runtime) HomePage.OPTIONS else HomePage.DIAGNOSTICS,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomeScaffold(
    page: HomePage, navigate: (HomePage) -> Unit, back: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    val pages = homeDestinations(BuildConfig.APPOS_RUNTIME)
    val secondary = page !in pages
    val window = LocalWindowInfo.current.containerSize
    val rail = with(LocalDensity.current) { window.width.toDp() >= 600.dp && window.height.toDp() >= 320.dp }
    val states = rememberSaveableStateHolder()
    BackHandler(enabled = page != HomePage.HOME, onBack = back)
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            if (rail && !secondary) {
                WideNavigationRail(arrangement = Arrangement.Center) {
                    for (item in pages) {
                        WideNavigationRailItem(
                            selected = page == item, onClick = { navigate(item) }, railExpanded = false,
                            icon = { Icon(painterResource(item.iconRes), null) },
                            label = { Text(stringResource(item.navRes)) },
                        )
                    }
                }
            }
            Scaffold(
                modifier = Modifier.weight(1f),
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                topBar = { HomeBar(page, secondary, back, navigate) },
                bottomBar = {
                    if (!rail && !secondary) {
                        ShortNavigationBar {
                            for (item in pages) {
                                ShortNavigationBarItem(
                                    selected = page == item, onClick = { navigate(item) },
                                    icon = { Icon(painterResource(item.iconRes), null) },
                                    label = { Text(stringResource(item.navRes)) },
                                )
                            }
                        }
                    }
                },
            ) { insets ->
                // Keep each destination's scroll position without keeping background lists composed.
                states.SaveableStateProvider(page.name) {
                    Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets), Alignment.TopCenter) {
                        LazyColumn(
                            state = rememberLazyListState(),
                            modifier = Modifier.widthIn(max = if (page == HomePage.DIAGNOSTICS) 720.dp else 920.dp).fillMaxSize(),
                            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                            content = content,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HomeBar(page: HomePage, secondary: Boolean, back: () -> Unit, navigate: (HomePage) -> Unit) {
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (page == HomePage.HOME) {
                    // The adaptive icon has its safe-zone padding baked into the artwork.
                    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(36.dp).scale(1.85f))
                }
                Text(stringResource(page.titleRes), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineSmallEmphasized, fontWeight = FontWeight.Medium)
            }
        },
        navigationIcon = {
            if (secondary) IconButton(onClick = back) {
                Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.start_back))
            }
        },
        actions = {
            if (BuildConfig.APPOS_RUNTIME && !secondary) {
                val label = stringResource(R.string.start_page_diagnostics)
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
                    tooltip = { PlainTooltip { Text(label) } },
                    state = rememberTooltipState(),
                ) {
                    FilledTonalIconButton(
                        onClick = { navigate(HomePage.DIAGNOSTICS) },
                        shapes = IconButtonDefaults.shapes(),
                    ) { Icon(painterResource(R.drawable.ic_terminal), label) }
                }
                Spacer(Modifier.width(8.dp))
            }
        },
    )
}
