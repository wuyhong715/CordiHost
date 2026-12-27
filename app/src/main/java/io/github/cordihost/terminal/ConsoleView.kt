package io.github.cordihost.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.cordihost.host.HostController
import java.io.ByteArrayInputStream
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject

/** Only the packaged, offline terminal page can send input to this session. */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class ConsoleView(
    context: Context, private val host: HostController, private val history: TerminalHistory = host.terminal
) : WebView(context) {
    private class Page(val reply: JavaScriptReplyProxy, val output: TerminalOutput)
    private val page = MutableStateFlow<Page?>(null)
    private var released = false
    private var wantKeyboard = false

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setBackgroundColor(Color.rgb(12, 17, 20))
        settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            javaScriptCanOpenWindowsAutomatically = false
            javaScriptEnabled = true
        }
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
            .build()
        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                page.value = null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val uri = request.url
                if (uri.scheme == "https" && uri.host == WebViewAssetLoader.DEFAULT_DOMAIN &&
                    uri.path in RESOURCES && request.method == "GET") {
                    loader.shouldInterceptRequest(uri)?.let { return it }
                }
                return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(byteArrayOf()))
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(this, "CordiConsole", setOf(ORIGIN)) { _, message, origin, mainFrame, reply ->
                if (!released && mainFrame && origin.scheme == "https" && origin.host == WebViewAssetLoader.DEFAULT_DOMAIN) {
                    runCatching {
                        val raw = message.data ?: return@runCatching
                        if (raw.length > 131072) return@runCatching
                        val json = JSONObject(raw)
                        val type = json.getString("type")
                        val current = page.value
                        // Only accept replies from the same document. A new
                        // document replays its own history from the beginning.
                        if (type != "ready" && current?.reply !== reply) return@runCatching
                        when (type) {
                            "ready" -> {
                                if (current?.reply === reply) return@runCatching
                                page.value = Page(reply, TerminalOutput(history))
                                if (wantKeyboard) keyboard()
                                else if (resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY &&
                                    resources.configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO &&
                                    history === host.terminal && isAttachedToWindow) {
                                    requestFocus()
                                    evaluateJavascript("window.focusInput()", null)
                                }
                            }
                            "written" -> current?.output?.acknowledge(json.getLong("data"))
                            "input" -> host.keys(json.getString("data"), history)
                            "size" -> json.getJSONArray("data").let { host.resize(it.getInt(0), it.getInt(1), history) }
                            else -> Unit
                        }
                    }
                }
            }
            loadUrl("$ORIGIN/assets/terminal/index.html")
        } else {
            loadDataWithBaseURL(null, "<p style='color:white'>请更新 Android System WebView 后重试。</p>",
                "text/html", "UTF-8", null)
        }
    }

    /** Called only from the resumed view. No timer, and at most one
     * outstanding 32 KiB output block, including while replaying a tab. */
    internal suspend fun renderOutput() {
        page.collectLatest { current ->
            if (current == null) return@collectLatest
            // Replay boundaries are text even on WebViews with ArrayBuffer.
            // Select both channels once per document, outside the hot loop.
            val postText: (String) -> Unit =
                if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                    { text -> current.reply.postMessage(text) }
                } else return@collectLatest
            val post: (ByteArray) -> Unit =
                if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)) {
                    { bytes -> current.reply.postMessage(bytes) }
                } else {
                    { bytes -> postText(Base64.getEncoder().encodeToString(bytes)) }
                }
            while (true) {
                val wasReplay = current.output.replaying
                val bytes = current.output.next()
                if (current !== page.value) return@collectLatest
                // Use the same ordered channel as the data. '!' cannot
                // start a base64 block on WebViews without ArrayBuffer.
                if (current.output.replaying != wasReplay) {
                    postText(if (current.output.replaying) "!replay" else "!live")
                }
                post(bytes)
            }
        }
    }

    internal fun release() {
        released = true
        page.value = null
        destroy()
    }

    fun keyboard() {
        if (released || history !== host.terminal) return
        val current = page.value
        wantKeyboard = current == null
        if (current == null) return
        requestFocus()
        evaluateJavascript("window.focusInput()") {
            // The user can switch tabs while WebView is acquiring focus.
            // Never show an IME for a released or background document.
            if (!released && page.value === current && history === host.terminal &&
                isAttachedToWindow && isFocused) {
                context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        host.terminalShortcut(event, history) || super.dispatchKeyEvent(event)

    private companion object {
        const val ORIGIN = "https://appassets.androidplatform.net"
        val RESOURCES = setOf("index.html", "xterm.css", "xterm.js", "addon-fit.js", "console.js")
            .map { "/assets/terminal/$it" }.toSet()
    }
}

/** WebView and Compose own different focus paths. Only reserve tab actions,
 * leaving Ctrl+C, Ctrl+D, Ctrl+T and shell completion with the active PTY. */
internal fun HostController.terminalShortcut(event: KeyEvent, history: TerminalHistory): Boolean {
    if (event.action != KeyEvent.ACTION_DOWN || !event.isCtrlPressed || event.isAltPressed ||
        event.isMetaPressed || history !== terminal) return false
    val current = tabs.value
    when {
        event.keyCode == KeyEvent.KEYCODE_T && event.isShiftPressed && current.canOpen -> {
            if (event.repeatCount == 0) newTerminal()
        }
        event.keyCode == KeyEvent.KEYCODE_TAB && current.items.size > 1 &&
            current.closing == null && !current.opening -> {
            val index = current.items.indexOf(current.selectedId ?: return false)
            val next = index + if (event.isShiftPressed) -1 else 1
            if (event.repeatCount == 0) selectTerminal(current.items[Math.floorMod(next, current.items.size)])
        }
        else -> return false
    }
    return true
}
