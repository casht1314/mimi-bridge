package io.github.casht1314.mimibridge.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale

/**
 * 内置官方小米网页登录页：
 * - 纯加载小米官方登录页，绝不注入任何脚本拦截密码或绕过验证码；
 * - 支持切换桌面版 UA 显示二维码扫码登录；
 * - 通过原生 CookieManager 提取 userId / passToken / deviceId 及当前 User-Agent。
 */
class WebViewLoginActivity : ComponentActivity() {

    private var webViewRef: WebView? = null
    private var defaultUserAgent: String = ""
    private var isDesktopMode by mutableStateOf(false)
    private var hasFinishedWithResult = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme {
                Scaffold(
                    topBar = {
                        Surface(tonalElevation = 2.dp) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "小米官方网页登录",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = { toggleDesktopMode() }
                                    ) {
                                        Text(if (isDesktopMode) "切回移动版" else "桌面版/扫码")
                                    }
                                    OutlinedButton(
                                        onClick = { clearCookiesAndReload() }
                                    ) {
                                        Text("清除重登")
                                    }
                                    Button(
                                        onClick = { tryExtractAndFinish(manual = true) }
                                    ) {
                                        Text("完成并提取")
                                    }
                                }
                            }
                        }
                    }
                ) { innerPadding ->
                    AndroidView(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                defaultUserAgent = settings.userAgentString
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.setSupportZoom(true)
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false

                                val cookieManager = CookieManager.getInstance()
                                cookieManager.setAcceptCookie(true)
                                cookieManager.setAcceptThirdPartyCookies(this, true)

                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean {
                                        val targetUrl = request?.url?.toString()
                                        tryExtractAndFinish(manual = false, currentUrl = targetUrl)
                                        return false
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        tryExtractAndFinish(manual = false, currentUrl = url)
                                    }
                                }

                                webViewRef = this
                                loadUrl(OFFICIAL_LOGIN_URL)
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        webViewRef?.destroy()
        webViewRef = null
        super.onDestroy()
    }

    private fun toggleDesktopMode() {
        val wv = webViewRef ?: return
        isDesktopMode = !isDesktopMode
        if (isDesktopMode) {
            wv.settings.userAgentString = DESKTOP_CHROME_UA
            wv.settings.useWideViewPort = true
            wv.settings.loadWithOverviewMode = true
        } else {
            wv.settings.userAgentString = defaultUserAgent
            wv.settings.useWideViewPort = false
            wv.settings.loadWithOverviewMode = false
        }
        wv.loadUrl(OFFICIAL_LOGIN_URL)
    }

    private fun clearCookiesAndReload() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.removeAllCookies {
            cookieManager.flush()
            webViewRef?.loadUrl(OFFICIAL_LOGIN_URL)
        }
    }

    private fun tryExtractAndFinish(manual: Boolean, currentUrl: String? = webViewRef?.url) {
        if (hasFinishedWithResult) return

        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()

        val accountCookies = parseCookieHeader(cookieManager.getCookie(ACCOUNT_ORIGIN))
        val userId = accountCookies["userId"]?.trim().orEmpty()
        val passToken = accountCookies["passToken"]?.trim().orEmpty()
        val deviceId = accountCookies["deviceId"]?.trim()?.takeIf { it.isNotEmpty() }

        if (userId.isEmpty() || passToken.isEmpty()) {
            if (manual) {
                Toast.makeText(this, "尚未检测到登录凭证，请先完成登录或二次验证", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val healthCookies = parseCookieHeader(cookieManager.getCookie(HEALTH_ORIGIN))
        val hasServiceToken = !healthCookies["serviceToken"].isNullOrBlank()
        val host = currentUrl?.let { runCatching { Uri.parse(it).host?.lowercase(Locale.US) }.getOrNull() }
        val reachedHealthDomain = host in HEALTH_HOSTS

        // 避免在 authStart 二次验证流程中过早关闭页面
        if (!manual && !reachedHealthDomain && !hasServiceToken) {
            return
        }

        hasFinishedWithResult = true
        val effectiveUa = webViewRef?.settings?.userAgentString?.trim()?.takeIf { it.isNotEmpty() }
        val resultIntent = Intent().apply {
            putExtra(EXTRA_USER_ID, userId)
            putExtra(EXTRA_PASS_TOKEN, passToken)
            if (deviceId != null) putExtra(EXTRA_DEVICE_ID, deviceId)
            if (effectiveUa != null) putExtra(EXTRA_USER_AGENT, effectiveUa)
        }
        setResult(Activity.RESULT_OK, resultIntent)
        finish()
    }

    companion object {
        const val OFFICIAL_LOGIN_URL =
            "https://account.xiaomi.com/pass/serviceLogin?sid=miothealth"
        private const val ACCOUNT_ORIGIN = "https://account.xiaomi.com"
        private const val HEALTH_ORIGIN = "https://hlth.io.mi.com"
        private val HEALTH_HOSTS = setOf("hlth.io.mi.com", "sts-hlth.io.mi.com", "sts.hlth.io.mi.com")

        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        const val EXTRA_USER_ID = "extra_user_id"
        const val EXTRA_PASS_TOKEN = "extra_pass_token"
        const val EXTRA_DEVICE_ID = "extra_device_id"
        const val EXTRA_USER_AGENT = "extra_user_agent"

        internal fun parseCookieHeader(cookieHeader: String?): Map<String, String> {
            if (cookieHeader.isNullOrBlank()) return emptyMap()
            val map = LinkedHashMap<String, String>()
            for (part in cookieHeader.split(';')) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val key = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    map[key] = value
                }
            }
            return map
        }
    }
}
