package tools.fmc.companion

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tools.fmc.companion.wire.OAuthLogin
import tools.fmc.companion.wire.OAuthRequest
import tools.fmc.companion.wire.RpcError
import tools.fmc.companion.wire.RpcStatus
import tools.fmc.companion.wire.oauthCode
import tools.fmc.companion.wire.oauthEnded
import tools.fmc.companion.wire.oauthLogin
import tools.fmc.companion.wire.oauthRandom

/**
 * The sign-ins of watch apps (`fmc.login`), one per (package, host), in SecureStore "o|pkg|host" next to the headers.
 * The access token goes on that app's requests to the host and nowhere else: not to the page, the watch or the log.
 */
class Logins(private val context: Context) {
    private val secure = SecureStore(context)

    fun get(pkg: String, host: String): OAuthLogin? = secure["o|$pkg|$host"]?.let(OAuthLogin::from)
    fun set(pkg: String, host: String, login: OAuthLogin?) { secure["o|$pkg|$host"] = login?.json() }

    /** The browser, then the tokens. It replaces an Authorization header set by hand. */
    suspend fun signIn(pkg: String, host: String, r: OAuthRequest) {
        val verifier = oauthRandom()
        val state = oauthRandom()
        // a Custom Tab over the app where the browser has them (what androidx.browser puts in its intent)
        val tab = Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) }
        val back = try {
            browser {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.page(verifier, state))).putExtras(tab)
                    .apply { if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            }
        } catch (_: android.content.ActivityNotFoundException) {
            throw Refused("failed")
        }
        val code = oauthCode(back ?: throw Refused("denied"), state) ?: throw Refused("failed")
        val (status, reply) = runCatching { post(r.token, r.exchange(code, verifier)) }.getOrElse { throw Refused("failed") }
        val login = (if (status == 200) oauthLogin(reply, r.token, r.client, System.currentTimeMillis()) else null) ?: throw Refused("failed")
        Grants(context).setHeader(pkg, host, "Authorization" to "")
        set(pkg, host, login)
    }

    /** The access token for a request to `host`, a new one when the old is about to end; null: not signed in (any
     *  more). One refresh at a time and to its end: a service that rotates refresh tokens ends the sign-in when one is
     *  used twice, and a lost answer would lose the new one. */
    suspend fun bearer(pkg: String, host: String): String? {
        if (get(pkg, host)?.due(System.currentTimeMillis()) != true) return get(pkg, host)?.access
        return withContext(NonCancellable) {
            renewing.getOrPut("$pkg|$host") { Mutex() }.withLock {
                val old = get(pkg, host)
                if (old?.due(System.currentTimeMillis()) != true) return@withLock old?.access
                val (status, reply) = post(old.token, old.renewal)
                val new = if (status == 200) old.renewed(reply, System.currentTimeMillis()) else null
                if (new == null && !oauthEnded(status, reply)) throw RpcError(RpcStatus.UNAVAILABLE)
                // signed out or in again meanwhile: that answer stands
                if (get(pkg, host) == old) set(pkg, host, new)
                new?.access
            }
        }
    }

    /** The host refused this token (401): the next request gets a new one first. */
    fun refused(pkg: String, host: String, access: String) {
        val l = get(pkg, host)?.takeIf { it.access == access && it.refresh != null } ?: return
        set(pkg, host, l.copy(expires = 0))
    }

    private suspend fun post(url: String, form: String): Pair<Int, String> = fetch(url, method = "POST", body = form.toByteArray(),
        headers = listOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"))
        .let { (code, body) -> code to String(body) }

    companion object {
        private val renewing = ConcurrentHashMap<String, Mutex>()
        @Volatile private var waiting: CompletableDeferred<String?>? = null

        /** [open] shows the page; the fmc://auth link it came back with, null: none. One at a time, here and in Account. */
        suspend fun browser(open: () -> Unit): String? {
            val back = CompletableDeferred<String?>()
            waiting?.complete(null)
            waiting = back
            open()
            return back.await()
        }

        /** The browser came back with `uri`; null: the user is back in the app without one. */
        fun back(uri: String?) {
            waiting?.complete(uri)
        }
    }
}

/** fmc://auth. Its own activity: MainActivity would open a second time on top of the browser's tab, this one brings
 *  the first back, with the settings page still on it. */
class AuthActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logins.back(intent.dataString)
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
