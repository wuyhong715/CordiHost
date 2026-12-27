package io.github.cordihost.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.View
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import io.github.cordihost.host.HostState
import io.github.cordihost.host.PreviewPort

/** Only a mapped loopback origin may become the top-level document. */
internal fun isLocalWebUiUrl(value: String, port: Int): Boolean {
    val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
    return port in 1024..65535 && uri.scheme.equals("http", ignoreCase = true) &&
        uri.host == "127.0.0.1" && uri.port == port && uri.rawUserInfo == null &&
        uri.rawAuthority == "127.0.0.1:$port"
}

@Composable
internal fun LocalWebUiPanel(rule: PreviewPort, state: HostState, back: () -> Unit) {
    val context = LocalContext.current
    var web by remember { mutableStateOf<WebView?>(null) }
    var title by rememberSaveable(rule.phone) { mutableStateOf("本地 Web UI") }
    var progress by remember { mutableIntStateOf(0) }
    var immersive by rememberSaveable(rule.phone) { mutableStateOf(true) }
    var fileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = fileCallback
        fileCallback = null
        val data = result.data
        val selected = if (result.resultCode == Activity.RESULT_OK && data != null) {
            val values = ArrayList<Uri>()
            data.data?.let(values::add)
            data.clipData?.let { clip ->
                for (index in 0 until clip.itemCount) values += clip.getItemAt(index).uri
            }
            values.distinct()
        } else emptyList()
        callback?.onReceiveValue(selected.toTypedArray())
    }

    ImmersiveBars(immersive)
    BackHandler {
        val view = web
        when {
            view?.canGoBack() == true -> view.goBack()
            immersive -> immersive = false
            else -> back()
        }
    }
    LaunchedEffect(state.phase, state.previews, rule) {
        if (state.phase != io.github.cordihost.host.Phase.ACTIVE ||
            state.previews.none { it.phone == rule.phone && it.guest == rule.guest }) back()
    }
    DisposableEffect(Unit) {
        onDispose { fileCallback?.onReceiveValue(null) }
    }

    Box(Modifier.fillMaxSize().background(Console)) {
        AndroidView(
            factory = {
                WebView(it).apply {
                    setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.mediaPlaybackRequiresUserGesture = false
                    CookieManager.getInstance().setAcceptCookie(true)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            // Keep the application inside the mapped loopback origin. This also
                            // prevents a redirect from turning the local-port screen into a
                            // general-purpose browser.
                            return !isLocalWebUiUrl(request.url.toString(), rule.phone)
                        }

                        override fun onPageFinished(view: WebView, url: String) {
                            if (isLocalWebUiUrl(url, rule.phone)) title = view.title?.take(80).orEmpty().ifBlank { "本地 Web UI" }
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onReceivedTitle(view: WebView, value: String) {
                            if (isLocalWebUiUrl(view.url.orEmpty(), rule.phone)) title = value.take(80).ifBlank { "本地 Web UI" }
                        }

                        override fun onProgressChanged(view: WebView, newProgress: Int) {
                            progress = newProgress
                        }

                        override fun onShowFileChooser(
                            view: WebView,
                            callback: ValueCallback<Array<Uri>>,
                            params: FileChooserParams
                        ): Boolean {
                            fileCallback?.onReceiveValue(null)
                            fileCallback = callback
                            val type = params.acceptTypes.firstOrNull { it.isNotBlank() } ?: "*/*"
                            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType(type)
                                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                            val launched = runCatching { picker.launch(intent) }.isSuccess
                            if (!launched) {
                                fileCallback = null
                                callback.onReceiveValue(null)
                            }
                            return launched
                        }
                    }
                    loadUrl(rule.url)
                }
            },
            modifier = Modifier.fillMaxSize().semantics { contentDescription = "本地 Web UI" },
            update = { web = it },
            onRelease = {
                if (web === it) web = null
                fileCallback?.onReceiveValue(null)
                fileCallback = null
                it.stopLoading()
                it.webChromeClient = WebChromeClient()
                it.webViewClient = WebViewClient()
                it.destroy()
            }
        )
        if (progress in 1..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter)
            )
        }
        if (!immersive) {
            Row(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().clip(RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp))
                    .background(Surface.copy(alpha = .96f)).padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconAction(Glyph.Back, "返回", {
                    if (web?.canGoBack() == true) web?.goBack() else back()
                })
                androidx.compose.material3.Text(title, Modifier.weight(1f), color = TextMain, maxLines = 1)
                IconAction(Glyph.Refresh, "刷新 Web UI", { web?.reload() }, tint = Mint)
                IconAction(Glyph.External, "在浏览器打开", {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, rule.url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                    }
                })
                IconAction(Glyph.Maximize, "进入全屏", { immersive = true })
            }
        } else {
            IconAction(
                Glyph.More, "显示 Web UI 工具栏",
                { immersive = false },
                Modifier.align(Alignment.TopCenter).size(44.dp, 30.dp)
                    .background(Surface.copy(alpha = .7f), RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp))
            )
        }
    }
}
