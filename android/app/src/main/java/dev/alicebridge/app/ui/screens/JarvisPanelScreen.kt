package dev.alicebridge.app.ui.screens

import android.annotation.SuppressLint
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.alicebridge.app.ui.theme.AbColors
import dev.alicebridge.domain.JarvisExecutionMode
import dev.alicebridge.jarvis.JarvisHealthState
import dev.alicebridge.jarvis.JarvisRuntimeSnapshot

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun JarvisPanelScreen(
    state: JarvisRuntimeSnapshot,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onModeChange: (JarvisExecutionMode) -> Unit,
    onRequestMicPermission: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val context = LocalContext.current
    var canGoBack by remember { mutableStateOf(false) }
    var loadedUrl by remember { mutableStateOf("") }

    val webView = remember(context) {
        CookieManager.getInstance().setAcceptCookie(true)
        WebView(context).apply {
            setBackgroundColor(Color.rgb(9, 13, 23))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url?.toString().orEmpty()
                    val host = request.url?.host.orEmpty()
                    if (host == "127.0.0.1" || host == "localhost") {
                        return false
                    }
                    if (url.startsWith("https://") || url.startsWith("http://")) {
                        onOpenExternalUrl(url)
                    }
                    return true
                }

                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                    canGoBack = view.canGoBack()
                }
            }
        }
    }

    DisposableEffect(webView) {
        onDispose {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.stopLoading()
            webView.webViewClient = WebViewClient()
            webView.loadUrl("about:blank")
            webView.clearHistory()
            webView.destroy()
        }
    }

    BackHandler(enabled = canGoBack) {
        if (webView.canGoBack()) {
            webView.goBack()
            canGoBack = webView.canGoBack()
        }
    }

    LaunchedEffect(state.panelUrl, state.state) {
        if (state.state == JarvisHealthState.RUNNING &&
            state.panelUrl.isNotBlank() &&
            loadedUrl != state.panelUrl
        ) {
            loadedUrl = state.panelUrl
            webView.loadUrl(state.panelUrl)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    val statusLabel = when (state.state) {
                        JarvisHealthState.RUNNING -> "Работает · :${state.boundPort}"
                        JarvisHealthState.STARTING -> "Запуск ядра :jarvis..."
                        JarvisHealthState.RESTARTING -> "Перезапуск (#${state.restarts})..."
                        JarvisHealthState.DEGRADED -> "Остановлено watchdog"
                        JarvisHealthState.STOPPED -> "Ядро остановлено"
                    }
                    Text(statusLabel, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    val meta = buildString {
                        if (state.version.isNotBlank()) append("v${state.version} · ")
                        append(if (state.micOnline) "микрофон активен" else "микрофон выкл")
                    }
                    Text(meta, color = AbColors.Muted, fontSize = 12.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.state == JarvisHealthState.RUNNING ||
                        state.state == JarvisHealthState.STARTING ||
                        state.state == JarvisHealthState.RESTARTING
                    ) {
                        OutlinedButton(onClick = { webView.reload() }) { Text("Обновить") }
                        OutlinedButton(onClick = onStop) { Text("Стоп") }
                    } else {
                        Button(onClick = onStart) { Text("Старт") }
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val modes = listOf(
                    JarvisExecutionMode.HYBRID_ON_DEVICE to "Гибрид",
                    JarvisExecutionMode.COMPANION_ONLY to "Компаньон",
                    JarvisExecutionMode.ON_DEVICE_ONLY to "На телефоне",
                )
                modes.forEach { (mode, label) ->
                    FilterChip(
                        selected = state.mode == mode,
                        onClick = {
                            if (mode != JarvisExecutionMode.COMPANION_ONLY) {
                                onRequestMicPermission()
                            }
                            onModeChange(mode)
                        },
                        label = { Text(label, fontSize = 12.sp) },
                    )
                }
            }

            if (state.lastError.isNotBlank()) {
                Text(state.lastError, color = AbColors.Purple, fontSize = 12.sp)
            }
        }

        if (state.state == JarvisHealthState.RUNNING && state.panelUrl.isNotBlank()) {
            AndroidView(
                factory = { webView },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        when (state.state) {
                            JarvisHealthState.STARTING, JarvisHealthState.RESTARTING ->
                                "Поднимаем локальный сервер YaJarvis..."
                            JarvisHealthState.DEGRADED ->
                                "Ядро остановлено после серии сбоев. Нажмите «Старт» для повторного запуска."
                            else ->
                                "Запустите локальное ядро YaJarvis, чтобы открыть веб-панель Svelte 5."
                        },
                        color = AbColors.Muted,
                        fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    if (state.state == JarvisHealthState.STOPPED || state.state == JarvisHealthState.DEGRADED) {
                        Button(onClick = onStart) { Text("Запустить YaJarvis") }
                    }
                }
            }
        }
    }
}