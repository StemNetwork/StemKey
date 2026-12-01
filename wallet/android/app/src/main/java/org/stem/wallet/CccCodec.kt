package org.stem.wallet

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Runs CCC's local encoder with public transaction fields only. */
internal class CccCodec(private val context: Context) {
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun encode(template: JSONObject): JSONObject = suspendCancellableCoroutine { continuation ->
        val script = context.assets.open("transaction.js").bufferedReader().use { it.readText() }
        val web = WebView(context)
        web.settings.javaScriptEnabled = true
        web.settings.blockNetworkLoads = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.settings.domStorageEnabled = false
        var started = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun onPageFinished(view: WebView, url: String) {
                if (started || !continuation.isActive) return
                started = true
                val input = JSONObject.quote(template.toString())
                val expression = "JSON.stringify(StemCcc.buildTransaction(JSON.parse($input)))"
                view.evaluateJavascript(expression) { result ->
                    if (continuation.isActive) {
                        try {
                            val encoded = JSONTokener(result).nextValue() as? String
                                ?: error("CCC could not encode the CKB transaction")
                            continuation.resume(JSONObject(encoded))
                        } catch (failure: Exception) {
                            continuation.resumeWithException(failure)
                        }
                    }
                    view.destroy()
                }
            }
        }
        continuation.invokeOnCancellation { web.post { web.destroy() } }
        val html = "<!doctype html><meta charset='utf-8'><script>${script.replace("</script", "<\\/script", ignoreCase = true)}</script>"
        web.loadDataWithBaseURL("https://wallet.invalid/", html, "text/html", "UTF-8", null)
    }
}
