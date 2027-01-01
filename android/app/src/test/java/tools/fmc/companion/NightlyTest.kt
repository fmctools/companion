package tools.fmc.companion

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** The account's half of the Nightly builds switch, against a made-up fmc.tools. As ios NightlyTests. */
class NightlyTest {
    @Test fun roles() {
        fun user(role: String?) = User.from(JSONObject().put("id", "u").apply { role?.let { put("role", it) } })
        assertFalse(user(null).nightly)
        assertFalse(user("").nightly)
        assertFalse(user("editor").nightly)
        assertTrue(user("tester").let { it.nightly && !it.isModerator })
        assertTrue(user("moderator").let { it.nightly && it.isModerator })
    }

    @Test fun onAndOff() = signedIn { account, fmc ->
        assertEquals(false, account.user?.nightly)
        account.setNightly(true)
        assertEquals("tester", account.user?.role)
        account.setNightly(false)
        assertEquals("", account.user?.role)
        assertEquals(listOf("""{"role":"tester"}""", """{"role":""}"""), fmc.patches)
    }

    @Test fun aRefusalLeavesTheSwitch() = signedIn { account, fmc ->
        fmc.refuses = true
        val e = assertFailsWith<ServerError> { account.setNightly(true) }
        assertEquals("The requested resource wasn't found.", e.message)
        assertEquals(false, account.user?.nightly)
    }

    /** Turned on at fmc.tools/nightly: the read before each firmware check has it. */
    @Test fun restoreReadsTheRole() = signedIn { account, fmc ->
        fmc.role = "tester"
        account.restore()
        assertEquals(true, account.user?.nightly)
    }

    /** Signed out while the read is under way: its answer doesn't sign in again. */
    @Test fun aLateAnswerDoesNotSignIn() = signedIn { account, fmc ->
        fmc.onRefresh = { account.signOut() }
        account.restore()
        assertNull(account.token)
        assertNull(account.user)
    }

    private fun signedIn(body: suspend (Account, FakeFmc) -> Unit) = runBlocking {
        FakeFmc().use { fmc ->
            val account = Account(null, "http://127.0.0.1:${fmc.port}") {}
            account.signIn("a@example.com", "p")
            body(account, fmc)
        }
    }
}

/** One request a connection: the account and its role. */
internal class FakeFmc : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    @Volatile var role = ""
    @Volatile var refuses = false
    @Volatile var onRefresh = {}
    val patches = java.util.Collections.synchronizedList(mutableListOf<String>())
    /** The body of the last auth-with-oauth2. */
    @Volatile var oauth: JSONObject? = null

    init {
        thread(isDaemon = true) {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                s.use {
                    val r = it.getInputStream().bufferedReader()
                    val request = r.readLine() ?: return@use
                    val headers = generateSequence { r.readLine()?.ifEmpty { null } }.associate { h -> h.substringBefore(":").lowercase() to h.substringAfter(":").trim() }
                    val body = CharArray(headers["content-length"]?.toInt() ?: 0).also { b -> var n = 0; while (n < b.size) n += r.read(b, n, b.size - n) }
                    val (status, reply) = answer(request.substringBeforeLast(" "), headers["authorization"], String(body))
                    it.getOutputStream().write("HTTP/1.1 $status X\r\nContent-Length: ${reply.length}\r\nConnection: close\r\n\r\n$reply".toByteArray())
                }
            }
        }
    }

    private fun record() = """{"id":"u1","email":"a@example.com","name":"A","role":"$role"}"""

    private fun answer(request: String, token: String?, body: String): Pair<Int, String> = when {
        request == "POST /api/collections/users/auth-with-password" -> 200 to """{"token":"T","record":${record()}}"""
        request == "POST /api/collections/users/auth-with-oauth2" -> {
            oauth = JSONObject(body)
            200 to """{"token":"T","record":${record()}}"""
        }
        request == "POST /api/collections/users/auth-refresh" && token == "T" -> { onRefresh(); 200 to """{"token":"T2","record":${record()}}""" }
        request == "PATCH /api/collections/users/records/u1" && token == "T" && !refuses -> {
            patches += body
            role = JSONObject(body).getString("role")
            200 to record()
        }
        else -> 404 to """{"status":404,"message":"The requested resource wasn't found.","data":{}}"""
    }

    override fun close() = server.close()
}
