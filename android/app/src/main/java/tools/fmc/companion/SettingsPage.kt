package tools.fmc.companion

import android.content.Context
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.wire.KEEP_PAGE_DOWNLOAD_MAX
import tools.fmc.companion.wire.OAuthRequest
import tools.fmc.companion.wire.KeyValueStore
import tools.fmc.companion.wire.RpcError
import tools.fmc.companion.wire.RpcStatus
import tools.fmc.companion.wire.capGrant
import tools.fmc.companion.wire.headerHost
import tools.fmc.companion.wire.looksSecret
import tools.fmc.companion.wire.SETTINGS_REPLY_MAX
import tools.fmc.companion.wire.keepFields
import tools.fmc.companion.wire.savedNames
import tools.fmc.companion.wire.settingValue
import tools.fmc.companion.wire.settingsCall
import tools.fmc.companion.wire.settingsDocument
import tools.fmc.companion.wire.settingsHeader
import tools.fmc.companion.wire.storageKey

/** A watch app's own settings page (docs/apps.md, "Settings pages"). */
@Composable
fun SettingsPageScreen(pkg: String, html: String, back: () -> Unit, bundled: Boolean = false, preview: Boolean = false) = key(pkg, html, bundled, preview) {
    var asking by remember { mutableStateOf<Triple<String, Boolean, CompletableDeferred<Boolean>>?>(null) }
    asking?.let { (host, saved, answer) ->
        val done = { yes: Boolean -> asking = null; answer.complete(yes); Unit }
        AlertDialog(onDismissRequest = { done(false) }, title = { Text(stringResource(if (saved) R.string.ask_saved else R.string.ask_http_write, pkg, host)) },
            confirmButton = { TextButton({ done(true) }) { Text(stringResource(R.string.allow)) } },
            dismissButton = { TextButton({ done(false) }) { Text(stringResource(R.string.dont_allow)) } })
    }
    Column {
        Bar(stringResource(if (preview) R.string.preview_settings else R.string.settings), back)
        AndroidView({ context ->
            // the page's prefers-color-scheme follows the activity's theme (values-night/themes.xml)
            WebView(context).apply {
                @Suppress("SetJavaScriptEnabled")
                settings.javaScriptEnabled = true
                settings.blockNetworkLoads = true
                settings.allowContentAccess = false
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                // only the document itself: a link or `location = …` could carry the settings out
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                }
                addJavascriptInterface(SettingsBridge(context, pkg, this, bundled, preview) { host, saved ->
                    CompletableDeferred<Boolean>().also { asking = Triple(host, saved, it) }.await()
                }, "fmcNative")
                loadDataWithBaseURL(null, settingsDocument(html), "text/html", "utf-8", null)
            }
        }, Modifier.fillMaxSize().imePadding(), onRelease = { it.destroy() })
    }
}

/** Why the page's call was refused: `invalid`, `token`, `full`, `denied` or `failed`. */
class Refused(why: String) : Exception(why)

/** A file can claim a store app's name. Only reviewed pages get the app's signed-in requests. */
internal class PageValues(private val pkg: String, private val store: KeyValueStore, private val bundled: Boolean, val preview: Boolean) {
    private val scratch = if (preview) mutableMapOf<String, String>() else null

    fun allows(method: String?) = (!bundled && !preview) || method in listOf("get", "set", "haptic")

    fun get(name: String): String? {
        val key = storageKey(name.toByteArray())
        if (scratch != null) return scratch[key]
        val bytes = store.get(pkg, key) ?: return null
        // null for the app's own bytes that aren't text, as on iOS
        return runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
            ?.takeIf { !bundled || settingValue(it) != null }
    }

    fun set(name: String, text: String) {
        val key = storageKey(name.toByteArray())
        if (text.isEmpty()) {
            if (scratch != null) scratch.remove(key) else store.delete(pkg, key)
            return
        }
        if (looksSecret(text)) throw Refused("token")
        val value = settingValue(text) ?: throw Refused("invalid")
        if (scratch != null) scratch[key] = text
        else try { store.put(pkg, key, value) } catch (_: RpcError) { throw Refused("full") }
    }
}

/** What the page can do: read and write its own app's settings, set (never read) that app's headers and sign-ins, and
 *  send requests with them to hosts the user allows (`confirm` asks), and make the phone tick. Refusals reach the page as an Error with
 *  [Refused]'s message. */
class SettingsBridge(private val context: Context, private val pkg: String, private val view: WebView,
                     bundled: Boolean, preview: Boolean, private val confirm: suspend (String, Boolean) -> Boolean) {
    private val values = PageValues(pkg, appStorage(context), bundled, preview)
    private val grants by lazy { Grants(context) }
    private val logins by lazy { Logins(context) }
    private val asking = Mutex()

    /** A JSON array of strings in, `{"value": …}` or `{"error": …}` out. The answer to a call that waits for the user
     *  or the network is "" and comes later, to the page's `fmcDone(id, …)`. */
    @JavascriptInterface
    fun call(id: Int, json: String): String {
        val a = JSONArray(json).let { j -> List(j.length()) { j.getString(it) } }
        if (!values.allows(a.firstOrNull()))
            return JSONObject().put("error", "denied").toString()
        if (a.first() !in listOf("request", "login", "allow")) return answer(a) { run(a) }
        // not the screen's scope: a sign-in ends well even when the screen is gone
        CoroutineScope(Dispatchers.Main).launch {
            val r = answer(a) { runLater(a) }
            view.evaluateJavascript("fmcDone($id, $r)", null)
        }
        return ""
    }

    private inline fun answer(a: List<String>, run: () -> Any?): String = runCatching { JSONObject().put("value", run()) }
        .onSuccess { if (!values.preview && a.first() in listOf("set", "setHeader", "setQuery", "saveRequests", "login", "logout")) RpcService.changed(context, pkg) }
        .getOrElse { JSONObject().put("error", (it as? Refused)?.message ?: "invalid") }.toString()

    private fun host(text: String) = headerHost(text) ?: throw Refused("invalid")

    private fun run(a: List<String>): Any? = when (a.first() to a.size) {
        "get" to 2 -> values.get(a[1])
        "set" to 3 -> { values.set(a[1], a[2]); null }
        "headers" to 2 -> JSONArray(grants.headers(pkg, host(a[1])).map { it.first } +
            listOfNotNull(logins.get(pkg, host(a[1]))?.let { "Authorization" }))
        "setHeader" to 4 -> {
            grants.setHeader(pkg, host(a[1]), settingsHeader(a[2], a[3]) ?: throw Refused("invalid"))
            null
        }
        "saveRequests" to 2 -> {
            kept { grants.saveRequests(pkg, a[1]) }
            null
        }
        "queries" to 2 -> JSONArray(grants.queries(pkg, host(a[1])).map { it.first })
        "setQuery" to 4 -> {
            val host = host(a[1])
            val key = settingsHeader(a[2], a[3]) ?: throw Refused("invalid") // the same names and values
            kept { grants.setQuery(pkg, host, key) }
            null
        }
        "savedRequests" to 1 -> JSONArray(savedNames(grants.saved(pkg)))
        "logout" to 2 -> {
            logins.set(pkg, host(a[1]), null)
            null
        }
        "haptic" to 2 -> {
            val kind = when (a[1]) {
                "tap" -> HapticFeedbackConstants.LONG_PRESS
                "tick" -> HapticFeedbackConstants.CLOCK_TICK
                "error" -> HapticFeedbackConstants.REJECT
                else -> throw Refused("invalid")
            }
            view.post { view.performHapticFeedback(kind) } // a page's calls come on a thread of their own
            null
        }
        else -> throw Refused("invalid")
    }

    /** A page drops its own copy of what it saved here: `failed` when SecureStore didn't take it. */
    private fun kept(save: () -> Unit) = try { save() } catch (e: RpcError) {
        throw Refused(if (e.status == RpcStatus.TOO_LARGE) "full" else "invalid")
    } catch (_: Exception) {
        throw Refused("failed")
    }

    private suspend fun runLater(a: List<String>): Any? = when (a.first() to a.size) {
        "request" to 5 -> {
            val (c, keep) = settingsCall(a[1], a[2], a[3], a[4]) ?: throw Refused("invalid")
            allow(host(c.host))
            val (code, got) = try {
                PhoneServices(context, grants).http(pkg, c, if (keep == null) SETTINGS_REPLY_MAX else KEEP_PAGE_DOWNLOAD_MAX)
            } catch (_: Exception) {
                throw Refused("failed")
            }
            val body = keep?.let { withContext(Dispatchers.Default) { keepFields(got, it) } } ?: got // up to 4 MiB of JSON
            if (body.size > SETTINGS_REPLY_MAX) throw Refused("failed")
            JSONObject().put("status", code).put("body", String(body))
        }
        "allow" to 2 -> { allow(host(a[1]), saved = true); null }
        "login" to 6 -> {
            val r = OAuthRequest(a[2], a[3], a[4], a[5])
            val host = host(a[1])
            if (!r.valid) throw Refused("invalid")
            allow(host)
            logins.signIn(pkg, host, r)
            null
        }
        else -> throw Refused("invalid")
    }

    /** The user's answer for `host`, asked here when there is none; Don't Allow only says no to this once. `saved`: asks
     *  for the saved requests only, which is enough for the page's own too. */
    private suspend fun allow(host: String, saved: Boolean = false) = asking.withLock {
        val answer = capGrant(grants.of(pkg), "saved:$host")
            ?: confirm(host, saved).also { if (it) grants.set(pkg, if (saved) "saved:$host" else "http:$host", true) }
        if (!answer) throw Refused("denied")
    }
}
