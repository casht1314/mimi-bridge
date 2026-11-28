package io.github.casht1314.mimibridge.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 端侧真实隐私与 Health Connect 权限使用说明页。
 */
class PrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Scaffold { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .padding(16.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Mimi Bridge 隐私与权限说明",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "1. 纯端侧直连，无第三方后端\n" +
                                "Mimi Bridge 仅从本机通过 HTTPS 直接访问小米运动健康中国大陆区官方接口（account.xiaomi.com 与 hlth.io.mi.com），拉取您本人的健康数据并在手机本地完成清洗后写入本机 Health Connect。应用不包含任何第三方服务器、中转服务或统计埋点。",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "2. 凭证与会话保护\n" +
                                "您填写的 userId 与 passToken 使用 Android Keystore 生成的 AES-GCM 密钥加密后保存在应用私有存储中；会话 Cookie 与 ssecurity 仅驻留内存。应用日志与诊断摘要绝不包含账号凭证、原始网络响应或具体健康数值。",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "3. Health Connect 写入范围\n" +
                                "应用仅请求实际支持指标的写入权限（步数、距离、活动热量、心率、静息心率、睡眠、血氧、体重、体脂、运动），且严格按您已授予的权限子集执行拉取与写入。您可随时在系统 Health Connect 设置中撤销权限，或在应用内退出登录以清空本地凭证、账本及后台任务。",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Button(onClick = { finish() }) {
                            Text("关闭")
                        }
                    }
                }
            }
        }
    }
}
