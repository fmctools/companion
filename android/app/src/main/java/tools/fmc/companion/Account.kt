package tools.fmc.companion

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// FMC login: PocketBase `users` at fmc.tools, as fmc_frontend modules/auth/model/auth.api.ts and ios/App/Account.swift.
// Email and password, plus the OAuth2 providers the server has on (Google). Sign-up stays on the site, but OAuth2
// creates an account on first use, so the app offers account deletion (Google Play's account deletion rule).

/** [role]: `users.role`, "" (ordinary), "tester" or "moderator". The server lists the drafts to the last two. */
data class User(val id: String, val email: String, val name: String, val avatar: String = "", val role: String = "") {
    val isModerator get() = role == "moderator"
    /** Nightly builds (drafts) are listed for this account. */
    val nightly get() = role == "tester" || isModerator
    val avatarUrl get() = avatar.takeIf { it.isNotEmpty() }?.let { "$FMC/api/files/users/$id/$it?thumb=100x100" }

    companion object {
        fun from(j: JSONObject) = User(j.getString("id"), j.optString("email"), j.optString("name"), j.optString("avatar"), j.optString("role"))
    }
}

data class OAuthProvider(val name: String, val displayName: String, val authURL: String, val codeVerifier: String) {
    /** The provider's page with PocketBase's redirect and our realtime client as `state`, as the JS SDK does. */
    fun url(state: String): String {
        val (base, query) = authURL.split("?", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val kept = query.split("&").filter { it.isNotEmpty() && !it.startsWith("state=") && !it.startsWith("redirect_uri=") }
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        return base + "?" + (kept + "state=${enc(state)}" + "redirect_uri=${enc(Account.REDIRECT)}").joinToString("&")
    }
}

/**
 * [saved]: the token kept from the last launch; [save] keeps a new one. [base]: another server, for the tests.
 * [onAccountChanged]: the signed-in account or its role changed, as ios Account.swift's setUser/signOut.
 */
class Account(saved: String?, private val base: String = FMC, private val onAccountChanged: () -> Unit = {}, private val save: (String?) -> Unit) {
    var token: String? = saved
        private set(value) {
            field = value
            save(value)
        }
    var user by mutableStateOf<User?>(null)
        private set

    /**
     * Checks the stored token, renews it and reads the account again (its role can change on the site); a rejected one
     * signs out, offline keeps it for the next time. At launch and with every firmware check.
     */
    suspend fun restore() {
        val sent = token ?: return
        try {
            val r = auth("auth-refresh", null)
            // signed out, or in as someone else, meanwhile: that stands
            if (token != null && (user == null || user?.id == r.getJSONObject("record").getString("id"))) signedIn(r)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerError) {
            if (e.status in setOf(401, 403, 404) && token == sent) signOut()
        } catch (_: Exception) {
        }
    }

    /**
     * The account's own opt-in to nightly builds, the field fmc.tools/nightly sets too. The server takes it from anyone
     * but a moderator, who has them anyway.
     */
    suspend fun setNightly(on: Boolean) {
        val id = user?.id ?: return
        // OkHttp: HttpURLConnection refuses PATCH
        val (status, body) = fetch(api("records/$id"), 15_000, method = "PATCH",
            body = JSONObject().put("role", if (on) "tester" else "").toString().toByteArray(),
            headers = listOf("Authorization" to token.orEmpty(), "Content-Type" to "application/json"))
        if (status !in 200..299) throw serverError(status, String(body))
        val record = User.from(JSONObject(String(body)))
        if (user?.id == id) updateUser(record)
    }

    suspend fun providers(): List<OAuthProvider> = runCatching {
        val a = JSONObject(http("GET", api("auth-methods"))).getJSONObject("oauth2").getJSONArray("providers")
        List(a.length()) { a.getJSONObject(it) }.map {
            OAuthProvider(it.getString("name"), it.getString("displayName"), it.getString("authURL"), it.getString("codeVerifier"))
        }
    }.getOrDefault(emptyList())

    suspend fun signIn(email: String, password: String) =
        signedIn(auth("auth-with-password", JSONObject().put("identity", email).put("password", password)))

    /**
     * PocketBase's own OAuth2 flow, as the JS SDK: the provider redirects to fmc.tools, which hands the code to our
     * realtime connection; no URL scheme or provider client of our own. `open` shows the provider's page.
     * Cancel the coroutine to give up (the user closed the page).
     */
    suspend fun signIn(provider: OAuthProvider, open: (String) -> Unit) = coroutineScope {
        val sse = URL("$FMC/api/realtime").openConnection() as HttpURLConnection
        sse.readTimeout = 600_000
        // a blocked read only ends when the connection closes
        val closer = launch { try { awaitCancellation() } finally { sse.disconnect() } }
        try {
            val code = withContext(Dispatchers.IO) {
                var event = ""
                var clientId = ""
                sse.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (line.startsWith("event:")) event = line.substring(6).trim()
                        if (!line.startsWith("data:")) continue
                        val data = JSONObject(line.substring(5))
                        when (event) {
                            "PB_CONNECT" -> {
                                clientId = data.getString("clientId")
                                http("POST", "$FMC/api/realtime",
                                    JSONObject().put("clientId", clientId).put("subscriptions", JSONArray().put("@oauth2")))
                                withContext(Dispatchers.Main) { open(provider.url(clientId)) }
                            }
                            "@oauth2" -> {
                                if (data.optString("state") != clientId) continue
                                val code = data.optString("code")
                                if (code.isEmpty()) {
                                    throw ServerError(0, data.optString("error").ifEmpty { null }
                                        ?.let { "${provider.displayName}: $it" } ?: str(R.string.sign_in_failed))
                                }
                                return@useLines code
                            }
                        }
                    }
                    throw ServerError(0, str(R.string.sign_in_interrupted))
                }
            }
            signedIn(auth("auth-with-oauth2", JSONObject().put("provider", provider.name).put("code", code)
                .put("codeVerifier", provider.codeVerifier).put("redirectURL", REDIRECT)))
        } finally {
            closer.cancel()
        }
    }

    /** Deletes the FMC account (PocketBase users.deleteRule lets a user delete themselves). */
    suspend fun deleteAccount() {
        val u = user ?: return
        http("DELETE", api("records/${u.id}"), token = token)
        signOut()
    }

    fun signOut() {
        token = null
        user = null
        onAccountChanged()
    }

    private fun api(path: String) = "$base/api/collections/users/$path"

    private suspend fun auth(path: String, body: JSONObject?) = JSONObject(http("POST", api(path), body ?: JSONObject(), token))

    private fun signedIn(r: JSONObject) {
        token = r.getString("token")
        updateUser(User.from(r.getJSONObject("record")))
    }

    /** The cached firmwares depend on who is signed in and their role: drop drafts as soon as either changes. */
    private fun updateUser(new: User?) {
        val changed = user?.id != new?.id || user?.role != new?.role
        user = new
        if (changed) onAccountChanged()
    }

    companion object {
        const val SIGN_UP = "$FMC/register"
        const val REDIRECT = "$FMC/api/oauth2-redirect"
    }
}
