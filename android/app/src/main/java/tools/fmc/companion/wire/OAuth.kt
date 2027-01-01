package tools.fmc.companion.wire

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject

// `fmc.login` of a settings page (docs/apps.md, "Settings pages"): OAuth 2 with PKCE (RFC 7636, S256) as a public
// client. The browser window, the requests and the storage are the app's; this is what goes over the wire.
// Port of WireKit OAuth.swift.

/** Where the service sends the browser back. PKCE keeps the code useless to another app that takes the scheme. */
const val OAUTH_REDIRECT = "fmc://auth"

/** What a page asks to sign in with. */
data class OAuthRequest(val authorize: String, val token: String, val client: String, val scope: String) {
    /** false: an address that isn't https, or no client. */
    val valid get() = httpHost(authorize.toByteArray(), 4096) != null && '#' !in authorize && client.isNotEmpty() && httpHost(token.toByteArray(), 4096) != null

    /** The page the browser opens. */
    fun page(verifier: String, state: String) = authorize + (if ('?' in authorize) "&" else "?") + form(
        "response_type" to "code", "client_id" to client, "redirect_uri" to OAUTH_REDIRECT, "state" to state,
        "code_challenge" to oauthChallenge(verifier), "code_challenge_method" to "S256",
        *(if (scope.isEmpty()) emptyArray() else arrayOf("scope" to scope)),
    )

    /** The body that turns the code into tokens. */
    fun exchange(code: String, verifier: String) = form("grant_type" to "authorization_code", "code" to code,
        "redirect_uri" to OAUTH_REDIRECT, "client_id" to client, "code_verifier" to verifier)
}

/** The code from the address the browser came back to; null: a refusal, or an answer to another sign-in. */
fun oauthCode(callback: String, state: String): String? {
    val q = oauthParams(callback)
    return q["code"]?.takeIf { it.isNotEmpty() && q["state"] == state }
}

/** What the browser came back with. */
fun oauthParams(callback: String): Map<String, String> = runCatching {
    URI(callback).rawQuery.orEmpty().split("&").map { it.split("=", limit = 2) }.filter { it.size == 2 }
        .associate { (k, v) -> k to URLDecoder.decode(v, "UTF-8") }
}.getOrDefault(emptyMap())

/** 32 random bytes as base64url: a verifier, a state. */
fun oauthRandom(): String = base64url(ByteArray(32).also(SecureRandom()::nextBytes))

fun oauthChallenge(verifier: String): String = base64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

private fun base64url(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

// URLEncoder writes a space as + and keeps *
private fun form(vararg fields: Pair<String, String>) = fields.joinToString("&") { (k, v) ->
    "$k=" + URLEncoder.encode(v, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
}

/** A sign-in as the phone keeps it, a secret like the headers. `expires` in ms, null: the service didn't say, it's
 *  good until a 401. */
data class OAuthLogin(val token: String, val client: String, val access: String, val refresh: String?, val expires: Long?) {
    /** Time for a new access token: a minute before the old one ends. */
    fun due(now: Long) = refresh != null && expires != null && expires - now < 60_000

    val renewal get() = form("grant_type" to "refresh_token", "refresh_token" to refresh.orEmpty(), "client_id" to client)

    /** The answer to `renewal`. A service that sends no new refresh token means the old one stays. */
    fun renewed(reply: String, now: Long) = oauthLogin(reply, token, client, now)?.let { it.copy(refresh = it.refresh ?: refresh) }

    fun json(): String = JSONObject().put("token", token).put("client", client).put("access", access)
        .putOpt("refresh", refresh).putOpt("expires", expires).toString()

    companion object {
        fun from(json: String): OAuthLogin? = runCatching {
            val j = JSONObject(json)
            OAuthLogin(j.getString("token"), j.getString("client"), j.getString("access"), j.text("refresh"),
                if (j.has("expires")) j.getLong("expires") else null)
        }.getOrNull()
    }
}

private fun JSONObject.text(name: String) = opt(name) as? String

/** A token endpoint's answer. null: no bearer token in it, or one that can't go in a header. */
fun oauthLogin(reply: String, token: String, client: String, now: Long): OAuthLogin? {
    val j = runCatching { JSONObject(reply) }.getOrNull() ?: return null
    val access = j.text("access_token")?.takeIf { it.isNotEmpty() && settingsHeader("Authorization", "Bearer $it") != null } ?: return null
    if (!(j.text("token_type") ?: "bearer").equals("bearer", ignoreCase = true)) return null
    return OAuthLogin(token, client, access, j.text("refresh_token"), (j.opt("expires_in") as? Number)?.let { now + (it.toDouble() * 1000).toLong() })
}

/** The service ended the sign-in (revoked, unused for too long): only a new one helps. */
fun oauthEnded(code: Int, reply: String) =
    code in 400..401 && runCatching { JSONObject(reply).text("error") }.getOrNull() == "invalid_grant"
