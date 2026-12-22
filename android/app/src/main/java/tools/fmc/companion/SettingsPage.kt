package tools.fmc.companion

import android.content.Context
import android.view.ContextThemeWrapper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.wire.RpcError
import tools.fmc.companion.wire.headerHost
import tools.fmc.companion.wire.looksSecret
import tools.fmc.companion.wire.settingValue
import tools.fmc.companion.wire.settingsDocument
import tools.fmc.companion.wire.settingsHeader
import tools.fmc.companion.wire.storageKey

/** A watch app's own settings page (docs/apps.md, "Settings pages"). */
@Composable
fun SettingsPageScreen(pkg: String, html: String, back: () -> Unit) {
    val dark = isSystemInDarkTheme()
    Column {
        Bar(stringResource(R.string.settings), back)
        AndroidView({ context ->
            // the page's prefers-color-scheme follows the theme, and the activity's is always light
            val theme = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
            WebView(ContextThemeWrapper(context, theme)).apply {
                @Suppress("SetJavaScriptEnabled")
                settings.javaScriptEnabled = true
                settings.blockNetworkLoads = true
                settings.allowContentAccess = false
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                // only the document itself: a link or `location = …` could carry the settings out
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                }
                addJavascriptInterface(SettingsBridge(context.applicationContext, pkg), "fmcNative")
                loadDataWithBaseURL(null, settingsDocument(html), "text/html", "utf-8", null)
            }
        }, Modifier.fillMaxSize().imePadding(), onRelease = { it.destroy() })
    }
}

/** What the page can do: read and write its own app's settings, and set (never read) that app's headers.
 *  Refusals reach the page as an Error whose message is `invalid`, `token` or `full`. */
class SettingsBridge(context: Context, private val pkg: String) {
    private val store = appStorage(context)
    private val grants = Grants(context)

    /** A JSON array of strings in, `{"value": …}` or `{"error": …}` out. */
    @JavascriptInterface
    fun call(json: String): String {
        val a = JSONArray(json).let { j -> List(j.length()) { j.getString(it) } }
        return runCatching { JSONObject().put("value", run(a)) }
            .getOrElse { JSONObject().put("error", (it as? Refused)?.message ?: "invalid") }.toString()
    }

    private class Refused(why: String) : Exception(why)

    private fun run(a: List<String>): Any? = when (a.first() to a.size) {
        "get" to 2 -> store.get(pkg, storageKey(a[1].toByteArray()))?.let { b ->
            // null for the app's own bytes that aren't text, as on iOS
            runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString() }.getOrNull()
        }
        "set" to 3 -> {
            val key = storageKey(a[1].toByteArray())
            if (a[2].isEmpty()) store.delete(pkg, key) else {
                if (looksSecret(a[2])) throw Refused("token")
                val value = settingValue(a[2]) ?: throw Refused("invalid")
                try { store.put(pkg, key, value) } catch (_: RpcError) { throw Refused("full") }
            }
            null
        }
        "headers" to 2 -> JSONArray(grants.headers(pkg, headerHost(a[1]) ?: throw Refused("invalid")).map { it.first })
        "setHeader" to 4 -> {
            grants.setHeader(pkg, headerHost(a[1]) ?: throw Refused("invalid"), settingsHeader(a[2], a[3]) ?: throw Refused("invalid"))
            null
        }
        else -> throw Refused("invalid")
    }
}
