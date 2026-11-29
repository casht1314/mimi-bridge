package io.github.casht1314.mimibridge.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.webkit.CookieManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import io.github.casht1314.mimibridge.cloud.XiaomiCredentials
import io.github.casht1314.mimibridge.cloud.XiaomiSession
import io.github.casht1314.mimibridge.health.HealthConnectAvailability
import io.github.casht1314.mimibridge.health.HealthMetric
import io.github.casht1314.mimibridge.health.HealthPermissions
import io.github.casht1314.mimibridge.storage.CredentialVault
import io.github.casht1314.mimibridge.storage.SyncInterval
import io.github.casht1314.mimibridge.storage.SyncPreferences
import io.github.casht1314.mimibridge.storage.SyncStatus
import io.github.casht1314.mimibridge.storage.SyncSummary
import io.github.casht1314.mimibridge.sync.SyncRepository
import io.github.casht1314.mimibridge.sync.SyncWorker
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                MimiBridgeScreen()
            }
        }
    }
}

private const val VERIFY_LOGIN_URL = "https://account.xiaomi.com/pass/serviceLogin?sid=miothealth"
private val TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MimiBridgeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val vault = remember { CredentialVault(context) }
    val prefs = remember { SyncPreferences(context) }
    val repository = remember { SyncRepository(context, vault = vault, preferences = prefs) }

    var userId by remember { mutableStateOf("") }
    var passToken by remember { mutableStateOf("") }
    var deviceId by remember { mutableStateOf("") }
    var savedUserAgent by remember { mutableStateOf<String?>(null) }
    var hasSavedCredentials by remember { mutableStateOf(false) }
    var showManualInput by remember { mutableStateOf(false) }

    var hcAvailability by remember { mutableStateOf(HealthPermissions.getSdkStatus(context)) }
    var grantedCount by remember { mutableStateOf(0) }
    var selectedInterval by remember { mutableStateOf(prefs.getSyncInterval()) }
    var summary by remember { mutableStateOf(prefs.getLastSummary()) }
    var isSyncing by remember { mutableStateOf(false) }

    suspend fun refreshHealthStatus() {
        hcAvailability = HealthPermissions.getSdkStatus(context)
        grantedCount = if (hcAvailability == HealthConnectAvailability.AVAILABLE) {
            runCatching {
                val client = HealthConnectClient.getOrCreate(context)
                HealthPermissions.grantedMetrics(HealthPermissions.getGrantedPermissions(client)).size
            }.getOrDefault(0)
        } else {
            0
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        grantedCount = HealthPermissions.grantedMetrics(granted).size
    }

    val webLoginLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val data = result.data ?: return@rememberLauncherForActivityResult
        val uid = data.getStringExtra(WebViewLoginActivity.EXTRA_USER_ID)?.trim().orEmpty()
        val token = data.getStringExtra(WebViewLoginActivity.EXTRA_PASS_TOKEN)?.trim().orEmpty()
        val did = data.getStringExtra(WebViewLoginActivity.EXTRA_DEVICE_ID)?.trim()?.takeIf { it.isNotEmpty() }
        val ua = data.getStringExtra(WebViewLoginActivity.EXTRA_USER_AGENT)?.trim()?.takeIf { it.isNotEmpty() }
        if (uid.isNotEmpty() && token.isNotEmpty()) {
            vault.save(XiaomiCredentials(uid, token, did, ua))
            repository.clearSession()
            userId = uid
            passToken = token
            deviceId = did.orEmpty()
            savedUserAgent = ua
            hasSavedCredentials = true
            SyncWorker.applyPeriodicSchedule(context, selectedInterval)
            toast(context, "网页登录成功，凭证已加密保存")
        }
    }

    LaunchedEffect(Unit) {
        val saved = vault.load()
        if (saved != null) {
            userId = saved.userId
            passToken = saved.passToken
            deviceId = saved.deviceId.orEmpty()
            savedUserAgent = saved.userAgent
            hasSavedCredentials = true
        }
        refreshHealthStatus()
    }

    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "mimi bridge",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                TextButton(
                    onClick = {
                        context.startActivity(Intent(context, PrivacyActivity::class.java))
                    }
                ) {
                    Text("隐私说明")
                }
            }

            // 1. 账号区
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "小米账号（CN）",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (hasSavedCredentials) "状态：已加密保存本地凭证" else "状态：未配置凭证",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Button(
                        onClick = {
                            webLoginLauncher.launch(Intent(context, WebViewLoginActivity::class.java))
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("小米官方网页登录（支持扫码/短信）")
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        TextButton(onClick = { showManualInput = !showManualInput }) {
                            Text(if (showManualInput) "收起：手动输入凭证" else "高级：手动输入凭证")
                        }
                        if (hasSavedCredentials) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        SyncWorker.cancelAll(context)
                                        repository.clearLocalAccountAndState()
                                        runCatching {
                                            val cm = CookieManager.getInstance()
                                            cm.removeAllCookies(null)
                                            cm.flush()
                                        }
                                        userId = ""
                                        passToken = ""
                                        deviceId = ""
                                        savedUserAgent = null
                                        hasSavedCredentials = false
                                        summary = SyncSummary()
                                        prefs.saveLastSummary(summary)
                                        toast(context, "已退出登录并清除本地凭证、Cookie 与后台任务")
                                    }
                                }
                            ) {
                                Text("退出登录")
                            }
                        }
                    }

                    if (showManualInput) {
                        OutlinedTextField(
                            value = userId,
                            onValueChange = { userId = it },
                            label = { Text("userId") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = passToken,
                            onValueChange = { passToken = it },
                            label = { Text("passToken") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = deviceId,
                            onValueChange = { deviceId = it },
                            label = { Text("deviceId（可选）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                val uid = userId.trim()
                                val token = passToken.trim()
                                val did = deviceId.trim().takeIf { it.isNotEmpty() }
                                if (uid.isEmpty() || token.isEmpty()) {
                                    toast(context, "请填写 userId 和 passToken")
                                    return@Button
                                }
                                vault.save(XiaomiCredentials(uid, token, did, savedUserAgent))
                                repository.clearSession()
                                hasSavedCredentials = true
                                SyncWorker.applyPeriodicSchedule(context, selectedInterval)
                                toast(context, "凭证已使用 Keystore 加密保存")
                            }
                        ) {
                            Text("保存手动凭证")
                        }
                    }

                    if (summary.status == SyncStatus.VERIFICATION_REQUIRED) {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = XiaomiSession.VERIFICATION_REQUIRED_MESSAGE,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                OutlinedButton(
                                    onClick = {
                                        copyToClipboard(context, "小米登录验证链接", VERIFY_LOGIN_URL)
                                        toast(context, "已复制验证链接")
                                    }
                                ) {
                                    Text("复制登录验证链接")
                                }
                            }
                        }
                    }
                }
            }

            // 2. 权限与同步区
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Health Connect 与同步",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Health Connect：${hcAvailability.label} · 已授权 $grantedCount / ${HealthMetric.entries.size} 项",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (hcAvailability != HealthConnectAvailability.AVAILABLE) {
                                    toast(context, hcAvailability.label)
                                } else {
                                    permissionLauncher.launch(HealthPermissions.ALL_WRITE_PERMISSIONS)
                                }
                            }
                        ) {
                            Text("申请权限")
                        }
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                    )
                                }.onFailure {
                                    toast(context, "无法直接打开电池优化设置，请在系统设置中手动放行")
                                }
                            }
                        ) {
                            Text("电池优化白名单")
                        }
                    }

                    Button(
                        onClick = {
                            if (isSyncing) return@Button
                            scope.launch {
                                isSyncing = true
                                try {
                                    summary = repository.syncNow()
                                    refreshHealthStatus()
                                } finally {
                                    isSyncing = false
                                }
                            }
                        },
                        enabled = !isSyncing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                    ) {
                        Text(if (isSyncing) "正在同步…" else "立即同步")
                    }

                    Text(
                        text = "后台同步周期",
                        style = MaterialTheme.typography.labelMedium
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        SyncInterval.entries.forEach { interval ->
                            FilterChip(
                                selected = selectedInterval == interval,
                                onClick = {
                                    selectedInterval = interval
                                    prefs.setSyncInterval(interval)
                                    if (hasSavedCredentials) {
                                        SyncWorker.applyPeriodicSchedule(context, interval)
                                    }
                                },
                                label = { Text(interval.label) }
                            )
                        }
                    }
                }
            }

            // 3. 状态日志区
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "最近同步状态",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        TextButton(
                            onClick = {
                                copyToClipboard(
                                    context,
                                    "Mimi Bridge 诊断摘要",
                                    formatDiagnosticSummary(summary, hcAvailability, grantedCount, selectedInterval)
                                )
                                toast(context, "已复制脱敏诊断摘要")
                            }
                        ) {
                            Text("复制诊断摘要")
                        }
                    }

                    val timeText = if (summary.timestampMillis > 0L) {
                        TIME_FORMATTER.format(Instant.ofEpochMilli(summary.timestampMillis))
                    } else {
                        "-"
                    }
                    Text(
                        text = "时间：$timeText",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "阶段：${summary.stage}（${summary.status.name}）",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "说明：${summary.message}",
                        style = MaterialTheme.typography.bodyMedium
                    )

                    if (summary.metricCounts.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        summary.metricCounts.forEach { item ->
                            Text(
                                text = "• ${item.metricLabel}：拉取 ${item.fetched} / 写入 ${item.written} / 跳过 ${item.skipped} / 失败 ${item.failed}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatDiagnosticSummary(
    summary: SyncSummary,
    availability: HealthConnectAvailability,
    grantedCount: Int,
    interval: SyncInterval
): String {
    val timeText = if (summary.timestampMillis > 0L) {
        TIME_FORMATTER.format(Instant.ofEpochMilli(summary.timestampMillis))
    } else {
        "-"
    }
    val lines = mutableListOf(
        "Mimi Bridge 诊断摘要（已脱敏）",
        "时间: $timeText",
        "Health Connect: ${availability.label} ($grantedCount/${HealthMetric.entries.size})",
        "后台周期: ${interval.label}",
        "状态: ${summary.status.name} / ${summary.stage}",
        "信息: ${summary.message}"
    )
    summary.metricCounts.forEach { item ->
        lines.add("- ${item.metricLabel}: fetched=${item.fetched}, written=${item.written}, skipped=${item.skipped}, failed=${item.failed}")
    }
    return lines.joinToString("\n")
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun toast(context: Context, msg: String) {
    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
}
