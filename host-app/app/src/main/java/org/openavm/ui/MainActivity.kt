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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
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
import org.openavm.ui.theme.OpenAvmTheme

private const val DEFAULT_USERDATA_SIZE_BYTES = 2L * 1024L * 1024L * 1024L

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OpenAvmTheme {
                OpenAvmHomeScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun OpenAvmHomeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var coreVersion by remember { mutableStateOf("") }
    var quirkDecision by remember { mutableStateOf<QuirkDecisionModel?>(null) }
    var statusMessage by remember { mutableStateOf("正在探测宿主虚拟化能力") }
    var isBusy by remember { mutableStateOf(true) }
    var pendingSlotName by rememberSaveable { mutableStateOf(ImageSlot.SYSTEM_GSI.name) }
    val importedPaths = remember { mutableStateMapOf<ImageSlot, String>() }

    fun refreshCapabilities() {
        isBusy = true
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
            isBusy = false
            result.onSuccess { (ver, model) ->
                coreVersion = ver
                quirkDecision = model
                statusMessage = when (model.backend) {
                    "avf_hardware" -> "AVF 硬件虚拟化已就绪"
                    "avf_awaiting_one_time_grant" -> "等待一次性 ADB 授权"
                    else -> "设备未开放非受保护 AVF"
                }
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
        isBusy = true
        statusMessage = "正在导入并校验 ${targetSlot.label}"
        scope.launch {
            RomSafImporter.importFromUri(context, targetSlot, uri)
                .onSuccess { imported ->
                    importedPaths[targetSlot] = imported.localPath
                    statusMessage = "已导入 ${targetSlot.label}（${imported.report.format}，" +
                        "${imported.report.fileSizeBytes / (1024 * 1024)} MiB）"
                }
                .onFailure { err ->
                    statusMessage = "导入失败：${err.message ?: "请重新选取有效镜像"}"
                }
            isBusy = false
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            LargeTopAppBar(
                title = {
                    Text(
                        text = "OpenAVM",
                        style = MaterialTheme.typography.headlineLarge,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .consumeWindowInsets(innerPadding),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = innerPadding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "status_banner") {
                val bannerColor = when (quirkDecision?.backend) {
                    "avf_hardware" -> MaterialTheme.colorScheme.primaryContainer
                    "avf_awaiting_one_time_grant" -> MaterialTheme.colorScheme.tertiaryContainer
                    null -> MaterialTheme.colorScheme.surfaceContainerHigh
                    else -> MaterialTheme.colorScheme.secondaryContainer
                }
                val contentColor = when (quirkDecision?.backend) {
                    "avf_hardware" -> MaterialTheme.colorScheme.onPrimaryContainer
                    "avf_awaiting_one_time_grant" -> MaterialTheme.colorScheme.onTertiaryContainer
                    null -> MaterialTheme.colorScheme.onSurface
                    else -> MaterialTheme.colorScheme.onSecondaryContainer
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.extraLarge,
                    color = bannerColor,
                    contentColor = contentColor,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = statusMessage,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (coreVersion.isNotBlank()) {
                                Text(
                                    text = "引擎 $coreVersion",
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                        if (isBusy) {
                            ContainedLoadingIndicator(modifier = Modifier.size(40.dp))
                        }
                    }
                }
            }

            quirkDecision?.let { decision ->
                item(key = "device_policy") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.extraLarge,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "硬件虚拟化策略",
                                style = MaterialTheme.typography.titleLarge,
                            )
                            PolicyRow(label = "执行后端", value = decision.backend)
                            PolicyRow(label = "SoC 与 Hypervisor", value = "${decision.socFamily} / ${decision.hypervisor}")
                            PolicyRow(label = "CPU 拓扑", value = decision.cpuTopology)
                            PolicyRow(label = "内核档位", value = decision.kernelProfile)
                            PolicyRow(label = "内存预算", value = "${decision.recommendedGuestRamMib} MiB")

                            if (decision.diagnostics.isNotEmpty()) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                decision.diagnostics.forEach { note ->
                                    Text(
                                        text = note,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            Spacer(Modifier.height(4.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(
                                    onClick = { refreshCapabilities() },
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text("重新探测")
                                }
                                if (decision.backend == "avf_awaiting_one_time_grant") {
                                    FilledTonalButton(
                                        onClick = {
                                            val cmd = AvfGrantCommands.buildOneTimeAdbGrantCommand(
                                                context.packageName,
                                            )
                                            val cm = context.getSystemService(ClipboardManager::class.java)
                                            cm?.setPrimaryClip(ClipData.newPlainText("OpenAVM ADB Grant", cmd))
                                            statusMessage = "已复制一次性 ADB 授权命令，执行后点击“重新探测”"
                                        },
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text("复制授权命令")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "images_header") {
                Text(
                    text = "系统镜像",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            items(ImageSlot.entries, key = { it.name }) { slot ->
                val isReady = importedPaths[slot] != null
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        supportingContent = {
                            Text(
                                text = if (isReady) "已校验就绪" else "未导入",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isReady) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        },
                        trailingContent = {
                            FilledTonalButton(
                                onClick = {
                                    pendingSlotName = slot.name
                                    safPicker.launch(arrayOf("*/*"))
                                },
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(if (isReady) "替换" else "选取")
                            }
                        },
                    ) {
                        Text(
                            text = slot.label,
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
            }

            item(key = "launch_actions") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Button(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = ButtonDefaults.MediumContainerHeight),
                        enabled = !isBusy && quirkDecision?.backend == "avf_hardware",
                        shapes = ButtonDefaults.shapes(),
                        onClick = {
                            val decision = quirkDecision ?: return@Button
                            isBusy = true
                            statusMessage = "正在准备可写数据盘与启动规格"
                            scope.launch {
                                val prepared = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val userdata = File(context.filesDir, "instances/default/userdata.img")
                                        userdata.parentFile?.mkdirs()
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
                                isBusy = false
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
                                    statusMessage = "无法启动：${err.message ?: "请检查镜像完整性"}"
                                }
                            }
                        },
                    ) {
                        Text(
                            text = if (isBusy) "准备中" else "启动 AVF 实例",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }

                    OutlinedButton(
                        modifier = Modifier.heightIn(min = ButtonDefaults.MediumContainerHeight),
                        shapes = ButtonDefaults.shapes(),
                        onClick = {
                            context.startActivity(Intent(context, VmDisplayActivity::class.java))
                        },
                    ) {
                        Text("显示窗口")
                    }
                }
            }
        }
    }
}

@Composable
private fun PolicyRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
