package org.openavm.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.openavm.avf.AvfEnvironmentProbe
import org.openavm.avf.AvfGrantCommands
import org.openavm.nativebridge.NativeEnvelopeParser
import org.openavm.nativebridge.OpenAvmNativeBridge
import org.openavm.nativebridge.QuirkDecisionModel
import org.openavm.service.VmSupervisorService
import org.openavm.storage.ImageSlot
import org.openavm.storage.RomSafImporter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                OpenAvmHomeScreen()
            }
        }
    }
}

@Composable
private fun OpenAvmHomeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var coreVersion by remember { mutableStateOf("未加载") }
    var quirkDecision by remember { mutableStateOf<QuirkDecisionModel?>(null) }
    var statusMessage by remember { mutableStateOf("正在探测宿主能力...") }
    var pendingSlot by remember { mutableStateOf(ImageSlot.SYSTEM_GSI) }
    val importedPaths = remember { mutableStateMapOf<ImageSlot, String>() }

    fun refreshCapabilities() {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    OpenAvmNativeBridge.ensureLoaded().getOrThrow()
                    val ver = OpenAvmNativeBridge.nativeCoreVersion()
                    val capsJson = AvfEnvironmentProbe.collectCapabilitiesJson(context)
                    val envelope = OpenAvmNativeBridge.nativeResolveQuirksJson(capsJson)
                    val model = NativeEnvelopeParser.parseQuirkDecision(envelope).getOrThrow()
                    ver to model
                }
            }
            result.onSuccess { (ver, model) ->
                coreVersion = ver
                quirkDecision = model
                statusMessage = "已就绪：后端=${model.backend}，拓扑=${model.cpuTopology}"
            }.onFailure { err ->
                statusMessage = "探测失败：${err.message ?: "请检查原生库加载状态"}"
            }
        }
    }

    LaunchedEffect(Unit) {
        val imgDir = File(context.filesDir, "images")
        ImageSlot.entries.forEach { slot ->
            val file = File(imgDir, slot.fileName)
            if (file.exists() && file.length() > 0L) {
                importedPaths[slot] = file.absolutePath
            }
        }
        refreshCapabilities()
    }

    val safPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val targetSlot = pendingSlot
        statusMessage = "正在经 SAF 导入 ${targetSlot.label}..."
        scope.launch {
            RomSafImporter.importFromUri(context, targetSlot, uri)
                .onSuccess { imported ->
                    importedPaths[targetSlot] = imported.localPath
                    statusMessage = "已导入 ${targetSlot.label}：格式=${imported.report.format}，" +
                        "大小=${imported.report.fileSizeBytes / (1024 * 1024)} MiB"
                }
                .onFailure { err ->
                    statusMessage = "导入失败：${err.message ?: "请重新选取有效镜像"}"
                }
        }
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "OpenAVM",
                style = MaterialTheme.typography.headlineMedium,
            )
            Text(
                text = "核心版本 $coreVersion · $statusMessage",
                style = MaterialTheme.typography.bodyMedium,
            )

            quirkDecision?.let { decision ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("硬件虚拟化与平台策略", style = MaterialTheme.typography.titleMedium)
                        Text("执行后端：${decision.backend}")
                        Text("SoC / Hypervisor：${decision.socFamily} / ${decision.hypervisor}")
                        Text("安全 CPU 拓扑：${decision.cpuTopology} · 内核档位：${decision.kernelProfile}")
                        Text("建议 Guest 内存：${decision.recommendedGuestRamMib} MiB")
                        decision.diagnostics.forEach { line ->
                            Text("• $line", style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { refreshCapabilities() }) {
                                Text("重新探测")
                            }
                            if (decision.backend == "avf_awaiting_one_time_grant") {
                                Button(
                                    onClick = {
                                        val cmd = AvfGrantCommands.buildOneTimeAdbGrantCommand(
                                            context.packageName,
                                        )
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        cm?.setPrimaryClip(ClipData.newPlainText("OpenAVM ADB Grant", cmd))
                                        statusMessage = "已复制一次性 ADB 授权命令，执行后点击“重新探测”"
                                    },
                                ) {
                                    Text("复制一次性授权命令")
                                }
                            }
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("系统镜像导入（SAF）", style = MaterialTheme.typography.titleMedium)
                    ImageSlot.entries.forEach { slot ->
                        val imported = importedPaths[slot]
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(slot.label, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = if (imported != null) "已就绪" else "未导入",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    pendingSlot = slot
                                    safPicker.launch(arrayOf("*/*"))
                                },
                            ) {
                                Text("选取文件")
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = quirkDecision?.backend == "avf_hardware",
                    onClick = {
                        val decision = quirkDecision ?: return@Button
                        val userdata = File(context.filesDir, "instances/default/userdata.img").apply {
                            parentFile?.mkdirs()
                            if (!exists()) createNewFile()
                        }
                        val reqJson = JSONObject().apply {
                            put("vm_name", "openavm_default")
                            put("kernel_path", importedPaths[ImageSlot.KERNEL].orEmpty())
                            put("initrd_path", importedPaths[ImageSlot.INITRD].orEmpty())
                            put("system_gsi_path", importedPaths[ImageSlot.SYSTEM_GSI].orEmpty())
                            put("vendor_erofs_path", importedPaths[ImageSlot.VENDOR_EROFS].orEmpty())
                            put("userdata_path", userdata.absolutePath)
                            put("memory_mib", decision.recommendedGuestRamMib)
                            put("display_width", 1080)
                            put("display_height", 2400)
                            put("display_dpi", 420)
                            put("target_refresh_hz", 120)
                        }.toString()

                        val specEnvelope = OpenAvmNativeBridge.nativeBuildAvfLaunchSpecJson(
                            reqJson,
                            decision.rawDataJson,
                        )
                        val parsed = JSONObject(specEnvelope)
                        if (parsed.optString("ok") != "true") {
                            statusMessage = "无法启动：${parsed.optString("error", "请先导入全部必需镜像")}"
                            return@Button
                        }

                        val svcIntent = Intent(context, VmSupervisorService::class.java).apply {
                            action = VmSupervisorService.ACTION_START_AVF
                            putExtra(
                                VmSupervisorService.EXTRA_LAUNCH_SPEC_JSON,
                                parsed.getJSONObject("data").toString(),
                            )
                        }
                        context.startForegroundService(svcIntent)
                        context.startActivity(Intent(context, VmDisplayActivity::class.java))
                    },
                ) {
                    Text("启动 AVF 实例")
                }

                OutlinedButton(
                    onClick = {
                        context.startActivity(Intent(context, VmDisplayActivity::class.java))
                    },
                ) {
                    Text("打开显示窗口")
                }
            }
        }
    }
}
