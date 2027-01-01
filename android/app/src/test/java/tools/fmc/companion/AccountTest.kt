package tools.fmc.companion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import tools.fmc.companion.wire.oauthParams

class AccountTest {
    /** PocketBase's authURL ends in `redirect_uri=` and may carry a state: both are ours to set, as the JS SDK does. */
    @Test fun providerUrlCarriesOurStateAndRedirect() {
        val p = OAuthProvider("google", "Google",
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&code_challenge=xyz&response_type=code&state=old&redirect_uri=", "v")
        assertEquals(
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&code_challenge=xyz&response_type=code" +
                "&state=client%2F1&redirect_uri=https%3A%2F%2Ffmc.tools%2Fapi%2Foauth2-redirect",
            p.url("client/1"),
        )
    }

    private val google = OAuthProvider("google", "Google", "https://accounts.google.com/auth?redirect_uri=", "verifier")

    /** The code comes back in the fmc://auth link and is traded only then. */
    @Test fun signsInWithTheLinkTheBrowserCameBackWith() = runBlocking {
        FakeFmc().use { fmc ->
            val account = Account(null, "http://127.0.0.1:${fmc.port}") {}
            account.signIn(google) { url ->
                val state = oauthParams(url).getValue("state")
                assertEquals("app_", state.take(4)) // what the server's hook goes by
                Logins.back("fmc://auth?state=$state&code=4%2Fa&name=Ann%20Lee")
            }
            assertEquals("T", account.token)
            val sent = fmc.oauth!!
            assertEquals("4/a", sent.getString("code"))
            assertEquals("verifier", sent.getString("codeVerifier"))
            assertEquals(Account.REDIRECT, sent.getString("redirectURL"))
            assertEquals("Ann Lee", sent.getJSONObject("createData").getString("name"))
        }
    }

    @Test fun noAnswerCancelsAndARefusalSaysWhy() = runBlocking<Unit> {
        val account = Account(null, "http://127.0.0.1:1") {}
        assertFailsWith<CancellationException> { account.signIn(google) { Logins.back(null) } }
        val e = assertFailsWith<ServerError> {
            account.signIn(google) { Logins.back("fmc://auth?state=${oauthParams(it)["state"]}&error=access_denied") }
        }
        assertEquals("Google: access_denied", e.message)
    }
}
