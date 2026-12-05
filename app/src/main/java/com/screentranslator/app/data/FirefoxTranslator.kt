package com.screentranslator.app.data

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** A renderer confined to the two language pairs and scripts bundled with the APK. */
internal class FirefoxTranslator(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var renderer: WebView? = null
    private var started = CompletableDeferred<Unit>()
    private val pending = mutableMapOf<String, CompletableDeferred<String>>()
    private var nextId = 0L

    suspend fun translate(source: String, text: String): String = withContext(Dispatchers.Main.immediate) {
        val view = renderer ?: createRenderer()
        if (withTimeoutOrNull(20_000L) { started.await(); true } != true) {
            close()
            throw TranslationApiException("轻量离线引擎启动超时，请重试。")
        }
        val id = (++nextId).toString()
        val result = CompletableDeferred<String>()
        pending[id] = result
        try {
            val input = JSONObject.quote(text).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
            view.evaluateJavascript("window.translateForApp('$id',${JSONObject.quote(source)},$input)", null)
            val translated = withTimeoutOrNull(45_000L) { result.await() }
            if (translated.isNullOrBlank()) throw TranslationApiException("轻量离线翻译失败，请重试。")
            translated
        } finally {
            pending.remove(id)
        }
    }

    fun close() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { close() }
            return
        }
        val view = renderer ?: return
        renderer = null
        val failure = TranslationApiException("轻量离线引擎已关闭，请重试。")
        started.completeExceptionally(failure)
        pending.values.forEach { it.completeExceptionally(failure) }
        pending.clear()
        view.removeJavascriptInterface("AppTranslation")
        view.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun createRenderer(): WebView {
        started = CompletableDeferred()
        val view = WebView(app)
        renderer = view
        view.settings.javaScriptEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        view.addJavascriptInterface(Bridge(view), "AppTranslation")
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val uri = request.url
                val path = uri.path?.removePrefix("/").orEmpty()
                if (uri.scheme != "https" || uri.host != HOST || request.method != "GET" || path !in FILES) {
                    return missing()
                }
                val mime = when (path.substringAfterLast('.')) {
                    "html" -> "text/html"
                    "js" -> "text/javascript"
                    "json" -> "application/json"
                    "wasm" -> "application/wasm"
                    else -> "application/octet-stream"
                }
                val stream = runCatching { app.assets.open("offline-firefox/$path") }.getOrNull() ?: return missing()
                return WebResourceResponse(mime, if (mime.startsWith("text/") || mime == "application/json") "UTF-8" else null, stream)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (renderer === view) close()
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && renderer === view) close()
            }
        }
        view.loadUrl("https://$HOST/index.html")
        return view
    }

    private inner class Bridge(private val owner: WebView) {
        @JavascriptInterface fun ready() { main.post { if (renderer === owner) started.complete(Unit) } }
        @JavascriptInterface fun failed() { main.post { if (renderer === owner) close() } }
        @JavascriptInterface fun result(id: String, text: String) {
            main.post { if (renderer === owner) pending[id]?.complete(text) }
        }
    }

    private fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
        emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private companion object {
        const val HOST = "offline-translator.invalid"
        val FILES = setOf("index.html", "app.js", "translator.js", "models.json",
            "worker/translator-worker.js", "worker/bergamot-translator-worker.js", "worker/bergamot-translator-worker.wasm",
            "models/jaen/lex.50.50.jaen.s2t.bin", "models/jaen/model.jaen.intgemm.alphas.bin", "models/jaen/vocab.jaen.spm",
            "models/enzh/lex.50.50.enzh.s2t.bin", "models/enzh/model.enzh.intgemm.alphas.bin",
            "models/enzh/srcvocab.enzh.spm", "models/enzh/trgvocab.enzh.spm")
    }
}
