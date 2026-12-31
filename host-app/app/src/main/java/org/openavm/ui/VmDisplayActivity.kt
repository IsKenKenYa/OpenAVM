package org.openavm.ui

import android.content.Intent
import android.os.Bundle
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.openavm.R
import org.openavm.display.SurfaceHostController
import org.openavm.display.VmDisplaySessionRegistry
import org.openavm.service.VmSupervisorService
import org.openavm.ui.theme.OpenAvmTheme

/**
 * 遵循 Material 3 Expressive 规范的虚拟机显示容器：
 * 绑定至 `VmDisplaySessionRegistry` 维护的共享离屏 `SurfaceControl`，
 * 旋转、分屏、折叠屏形态变化与画中画切换仅做同一图层热重绑，并将分辨率变更转发至 `:vm_supervisor`。
 */
class VmDisplayActivity : ComponentActivity() {
    private var lastFrameDeltaNs by mutableLongStateOf(0L)
    private var lastResizeLabel by mutableStateOf<String?>(null)

    private lateinit var surfaceHost: SurfaceHostController

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val sessionId = intent.getLongExtra(
            EXTRA_SESSION_ID,
            VmDisplaySessionRegistry.currentSessionId(),
        )
        surfaceHost = SurfaceHostController(
            sessionId = sessionId,
            onVsyncFrame = { frameNs, deadlineNs ->
                lastFrameDeltaNs = (deadlineNs - frameNs).coerceAtLeast(0L)
            },
            onLiveResize = { w, h ->
                lastResizeLabel = getString(R.string.display_resize, w, h, surfaceHost.state.rebindCount)
                val resizeIntent = Intent(this, VmSupervisorService::class.java).apply {
                    action = VmSupervisorService.ACTION_RESIZE_DISPLAY
                    putExtra(VmSupervisorService.EXTRA_DISPLAY_WIDTH, w)
                    putExtra(VmSupervisorService.EXTRA_DISPLAY_HEIGHT, h)
                }
                startService(resizeIntent)
            },
        )

        setContent {
            OpenAvmTheme {
                var fullscreen by rememberSaveable { mutableStateOf(false) }
                BackHandler(enabled = fullscreen) { fullscreen = false }
                DisplaySystemBars(window, fullscreen)
                Scaffold(
                    contentWindowInsets = if (fullscreen) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    topBar = {
                        if (!fullscreen) TopAppBar(
                            title = {
                                Text(
                                    text = stringResource(R.string.display_timing,
                                        lastResizeLabel ?: stringResource(R.string.display_waiting), lastFrameDeltaNs / 1_000_000),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            },
                            actions = {
                                FullscreenButton { fullscreen = true }
                                FilledTonalButton(
                                    modifier = Modifier.padding(end = 8.dp),
                                    shapes = ButtonDefaults.shapes(),
                                    onClick = {
                                        val stopIntent = Intent(
                                            this@VmDisplayActivity,
                                            VmSupervisorService::class.java,
                                        ).apply {
                                            action = VmSupervisorService.ACTION_STOP_AVF
                                        }
                                        startService(stopIntent)
                                        VmDisplaySessionRegistry.releaseActiveSession()
                                        finish()
                                    },
                                ) {
                                    Text(stringResource(R.string.start_stop))
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            ),
                        )
                    },
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .consumeWindowInsets(innerPadding),
                    ) {
                        AndroidView(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            factory = { ctx ->
                                SurfaceView(ctx).also { sv ->
                                    surfaceHost.attachToSurfaceView(sv)
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        surfaceHost.detachFromActivity()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SESSION_ID = "openavm_session_id"
    }
}
