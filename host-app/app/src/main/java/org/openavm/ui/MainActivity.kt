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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.RandomAccessFile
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

private const val DEFAULT_USERDATA_SIZE_BYTES = 2L * 1024L * 1024L * 1024L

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
    var launching by remember { mutableStateOf(false) }
    // 使用 rememberSaveable 持久化选中的槽位名称，防止打开系统 SAF 期间 Activity 重建导致槽位错乱
    var pendingSlotName by rememberSaveable { mutableStateOf(ImageSlot.SYSTEM_GSI.name) }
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
        val existing = withContext(Dispatchers.IO) {
            val imgDir = File(context.filesDir, "images")
            buildMap {
                ImageSlot.entries.forEach { slot ->
                    val file = File(imgDir, slot.fileName)
                    if (file.exists() && file.length() > 0L) {
                        put(slot, file.absolutePath)
                    }
                }
            }
        }
        importedPaths.putAll(existing)
        refreshCapabilities()
    }

    val safPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val targetSlot = runCatching { ImageSlot.valueOf(pendingSlotName) }.getOrDefault(ImageSlot.SYSTEM_GSI)
        statusMessage = "正在经 SAF 导入并校验 ${targetSlot.label}..."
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
                                    pendingSlotName = slot.name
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
                    enabled = !launching && quirkDecision?.backend == "avf_hardware",
                    onClick = {
                        val decision = quirkDecision ?: return@Button
                        launching = true
                        statusMessage = "正在后台准备 userdata 与启动规格..."
                        scope.launch {
                            val prepared = withContext(Dispatchers.IO) {
                                runCatching {
                                    val userdata = File(context.filesDir, "instances/default/userdata.img")
                                    userdata.parentFile?.mkdirs()
                                    // 首次启动前分配 2 GiB 稀疏可写块设备镜像，后续启动保留现有数据
                                    if (!userdata.exists() || userdata.length() == 0L) {
                                        RandomAccessFile(userdata, "rw").use { raf ->
                                            raf.setLength(DEFAULT_USERDATA_SIZE_BYTES)
                                        }
                                    }

                                    val reqJson = JSONObject().apply {
                                        put("vm_name", "openavm_default")
                                        put("kernel_path", importedPaths[ImageSlot.KERNEL].orEmpty())
                                        put("kernel_profile", decision.kernelProfile)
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
                                        error(parsed.optString("error", "请先导入全部必需镜像"))
                                    }
                                    parsed.getJSONObject("data").toString()
                                }
                            }
                            launching = false
                            prepared.onSuccess { specJson ->
                                val sessionId = System.nanoTime()
                                val svcIntent = Intent(context, VmSupervisorService::class.java).apply {
                                    action = VmSupervisorService.ACTION_START_AVF
                                    putExtra(VmSupervisorService.EXTRA_LAUNCH_SPEC_JSON, specJson)
                                }
                                context.startForegroundService(svcIntent)
                                val displayIntent = Intent(context, VmDisplayActivity::class.java).apply {
                                    putExtra(VmDisplayActivity.EXTRA_SESSION_ID, sessionId)
                                }
                                context.startActivity(displayIntent)
                            }.onFailure { err ->
                                statusMessage = "无法启动：${err.message ?: "镜像或存储准备失败"}"
                            }
                        }
                    },
                ) {
                    Text(if (launching) "准备中..." else "启动 AVF 实例")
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
