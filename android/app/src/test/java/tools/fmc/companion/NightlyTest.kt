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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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

    /** The listener is told when the account or its role changes, and on every sign-out. */
    @Test fun accountChangesNotifyTheListener() {
        var changed = 0
        signedIn(onChanged = { changed++ }) { account, fmc ->
            assertEquals(1, changed) // sign-in
            account.restore()
            assertEquals(1, changed) // same id and role
            fmc.role = "tester"
            account.restore()
            assertEquals(2, changed) // role changed
            account.setNightly(false)
            assertEquals(3, changed) // role changed back
            fmc.id = "u2"
            account.signIn("b@example.com", "p")
            assertEquals(4, changed) // another account
            account.signOut()
            assertEquals(5, changed)
            account.signOut()
            assertEquals(6, changed) // sign-out always notifies
        }
    }

    /** Signing out drops the account's drafts at once, without waiting for a check or a reconnect. */
    @Test fun signOutClearsDraftsImmediately() = firmwareSignedIn("tester") { account, fmc ->
        account.refreshFirmware(fmc)
        assertEquals(listOf("Patched firmware (draft)"), names)
        account.signOut()
        assertEquals(emptyList<String>(), names)
    }

    /** After signing out, a check sends no token and lists only published releases. */
    @Test fun aSignedOutRefreshListsOnlyPublished() = firmwareSignedIn("tester") { account, fmc ->
        account.refreshFirmware(fmc)
        assertEquals(listOf("Patched firmware (draft)"), names)
        account.signOut()
        account.refreshFirmware(fmc)
        assertNull(fmc.lastListAuth)
        assertEquals(listOf("Patched firmware"), names)
    }

    /** A check begun while signed in must not put drafts back after signing out. */
    @Test fun aSignedInCheckUnderWayDoesNotRestoreDraftsAfterSignOut() = firmwareSignedIn("tester") { account, fmc ->
        account.refreshFirmware(fmc)
        assertEquals(listOf("Patched firmware (draft)"), names)
        fmc.slowList = true
        coroutineScope {
            val old = async { account.refreshFirmware(fmc) }
            while (fmc.lists < 2) delay(5)
            account.signOut()
            assertEquals(emptyList<String>(), names)
            old.await()
        }
        assertEquals(emptyList<String>(), names)
        assertFalse(FirmwareModel.checking)
    }

    /** A role change read by restore also drops the cached drafts at once. */
    @Test fun roleChangeClearsDraftsImmediately() = firmwareSignedIn("tester") { account, fmc ->
        account.refreshFirmware(fmc)
        assertEquals(listOf("Patched firmware (draft)"), names)
        fmc.role = ""
        account.restore()
        assertEquals(emptyList<String>(), names)
    }

    private val names get() = FirmwareModel.check?.firmwares?.map { it.name }

    private fun firmwareSignedIn(role: String, body: suspend (Account, FakeFmc) -> Unit) = runBlocking {
        FirmwareModel.resetForTest()
        try {
            FakeFmc().use { fmc ->
                fmc.role = role
                val account = Account(null, "http://127.0.0.1:${fmc.port}",
                    onAccountChanged = { FirmwareModel.accountChanged() }) {}
                account.signIn("a@example.com", "p")
                body(account, fmc)
            }
        } finally {
            FirmwareModel.resetForTest()
        }
    }

    private suspend fun Account.refreshFirmware(fmc: FakeFmc) =
        FirmwareModel.refresh({ restore() }, { token }, base = "http://127.0.0.1:${fmc.port}")

    private fun signedIn(onChanged: () -> Unit = {}, body: suspend (Account, FakeFmc) -> Unit) = runBlocking {
        FakeFmc().use { fmc ->
            val account = Account(null, "http://127.0.0.1:${fmc.port}", onAccountChanged = onChanged) {}
            account.signIn("a@example.com", "p")
            body(account, fmc)
        }
    }

    /** One request a connection: the account and its role. */
    private class FakeFmc : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        @Volatile var id = "u1"
        @Volatile var role = ""
        @Volatile var refuses = false
        @Volatile var onRefresh = {}
        @Volatile var slowList = false
        @Volatile var lists = 0
        @Volatile var lastListAuth: String? = null
        val patches = java.util.Collections.synchronizedList(mutableListOf<String>())

        init {
            thread(isDaemon = true) {
                while (true) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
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
        }

        private fun record() = """{"id":"$id","email":"a@example.com","name":"A","role":"$role"}"""

        private fun answer(request: String, token: String?, body: String): Pair<Int, String> = when {
            request == "POST /api/collections/users/auth-with-password" -> 200 to """{"token":"T","record":${record()}}"""
            request == "POST /api/collections/users/auth-refresh" && token == "T" -> { onRefresh(); 200 to """{"token":"T","record":${record()}}""" }
            request == "PATCH /api/collections/users/records/$id" && token == "T" && !refuses -> {
                patches += body
                role = JSONObject(body).getString("role")
                200 to record()
            }
            request.startsWith("GET /api/collections/firmwares/records") -> {
                lastListAuth = token
                val drafts = token != null && (role == "tester" || role == "moderator")
                fun fw(recordId: String, published: Boolean, name: String) =
                    """{"id":"$recordId","collectionId":"c","name":"$name","kind":"patched","version":"1","image":"i","stub":1,"published":$published}"""
                val items = (if (drafts) listOf(fw("d", false, "Patched firmware (draft)")) else emptyList()) +
                    listOf(fw("l", true, "Patched firmware"))
                val reply = """{"items":[${items.joinToString(",")}]}"""
                val slow = slowList
                slowList = false
                lists++
                if (slow) Thread.sleep(500)
                200 to reply
            }
            else -> 404 to """{"status":404,"message":"The requested resource wasn't found.","data":{}}"""
        }

        override fun close() = server.close()
    }
}
