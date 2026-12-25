package org.openavm.ui

import android.content.Intent
import android.os.Bundle
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.openavm.display.SurfaceHostController
import org.openavm.service.VmSupervisorService

/**
 * 虚拟机显示容器：
 * 借助 `SurfaceHostController` 的离屏 `SurfaceControl.reparent()` 机制，
 * 旋转、分屏、折叠屏形态变化与画中画切换仅做图层热重绑，不重启运行中的 VM。
 */
class VmDisplayActivity : ComponentActivity() {
    private var lastFrameDeltaNs by mutableLongStateOf(0L)
    private var lastResizeLabel by mutableStateOf("等待挂载显示层")

    private lateinit var surfaceHost: SurfaceHostController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        surfaceHost = SurfaceHostController(
            onVsyncFrame = { frameNs, deadlineNs ->
                lastFrameDeltaNs = (deadlineNs - frameNs).coerceAtLeast(0L)
            },
            onLiveResize = { w, h ->
                lastResizeLabel = "${w}x${h} (热重绑次数=${surfaceHost.state.rebindCount})"
            },
        )
        surfaceHost.ensureOffscreenLayer(System.nanoTime())

        setContent {
            MaterialTheme {
                Scaffold { padding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "显示：$lastResizeLabel · VSync预算=${lastFrameDeltaNs / 1_000_000}ms",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedButton(
                                onClick = {
                                    val stopIntent = Intent(this@VmDisplayActivity, VmSupervisorService::class.java).apply {
                                        action = VmSupervisorService.ACTION_STOP_AVF
                                    }
                                    startService(stopIntent)
                                    finish()
                                },
                            ) {
                                Text("停止实例")
                            }
                        }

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
        // 仅在用户主动退出且非配置变更时释放离屏显示层
        if (!isChangingConfigurations) {
            surfaceHost.releaseSession()
        }
        super.onDestroy()
    }
}
