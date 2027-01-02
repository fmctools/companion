package tools.fmc.companion.wire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** The `saved` vectors, as ios SavedRequestsTests read them. */
class SavedRequestsTest {
    private val v = JSONObject(java.io.File(System.getProperty("vectors"), "rpc-vectors.json").readText()).getJSONObject("saved")
    private val store = savedMerge(null, v.getJSONObject("store").toString())!!
    private fun each(name: String, f: (JSONObject) -> Unit) = v.getJSONArray(name).let { a -> repeat(a.length()) { f(a.getJSONObject(it)) } }
    private fun strings(a: JSONArray?) = a?.let { List(it.length()) { i -> it.getString(i) } }
    private fun status(f: () -> Unit) = assertFailsWith<RpcError> { f() }.status

    @Test fun calls() = each("calls") { t ->
        val note = t.getString("note")
        val args = parseRequest(hex(t.getString("message")))!!.args
        if (t.has("status")) return@each assertEquals(t.getInt("status"), status { savedCall(store, args) }, note)
        val (c, keep) = savedCall(store, args)
        assertEquals(HttpCall(t.getString("method"), t.getString("url"), "ha.example.net", t.getString("body").toByteArray()), c, note)
        assertEquals("ha.example.net", c.host, note)
        assertEquals(strings(t.optJSONArray("keep")), keep, note)
    }

    @Test fun refusedRequests() = each("bad") { t ->
        assertEquals(RpcStatus.BAD_REQUEST, status { savedMerge(store, t.getJSONObject("patch").toString()) }, t.getString("note"))
    }

    @Test fun keep() = each("keep") { t ->
        assertEquals(t.getString("cut"), String(keepFields(t.getString("reply").toByteArray(), strings(t.getJSONArray("fields"))!!)), t.getString("note"))
    }

    @Test fun grants() = each("grants") { t ->
        val given = t.getJSONObject("given").let { o -> o.keys().asSequence().associateWith(o::getBoolean) }
        assertEquals(if (t.isNull("answer")) null else t.getBoolean("answer"), capGrant(given, t.getString("cap")), t.toString())
    }

    @Test fun merging() {
        val one = """{"a":{"method":"GET","url":"https://a.b/x"}}"""
        assertEquals(listOf("a", "desk", "dim", "find", "form", "say"), savedNames(savedMerge(store, one)))
        assertEquals(listOf("a.b"), savedHosts(one))
        assertEquals(emptyList(), savedNames(null))
        assertNull(savedMerge(savedMerge(null, one), """{"a":null,"b":null}"""), "nothing left")
        val many = JSONObject().apply { repeat(65) { put("r$it", JSONObject(one).getJSONObject("a")) } }
        assertEquals(RpcStatus.TOO_LARGE, status { savedMerge(null, many.toString()) })
        val big = JSONObject().apply { repeat(20) { put("r$it", JSONObject().put("method", "POST").put("url", "https://a.b/").put("body", "x".repeat(4000))) } }
        assertEquals(RpcStatus.TOO_LARGE, status { savedMerge(null, big.toString()) })
    }

    @Test fun dispatch() = runBlocking {
        val sent = mutableListOf<Pair<HttpCall, Int>>()
        var reply = """{"state":"on","attributes":{"brightness":5},"x":"${"x".repeat(5000)}"}"""
        val p = object : RpcTest.FakePhone() {
            override fun saved(pkg: String) = store
            override suspend fun http(pkg: String, c: HttpCall, max: Int): Pair<Int, ByteArray> {
                sent += c to max
                if (reply.length > max) throw RpcError(RpcStatus.TOO_LARGE)
                return 200 to reply.toByteArray()
            }
        }
        suspend fun ask(m: ByteArray) = answer("ha", m, p)!!
        val desk = "R1Q".toByteArray() + byteArrayOf(1, 0x43, 4) + "desk".toByteArray()
        val lock = "R1Q".toByteArray() + byteArrayOf(1, 0x43, 4) + "lock".toByteArray()
        val get = "R1Q".toByteArray() + byteArrayOf(1, 0x40) + "https://ha.example.net/".toByteArray()
        assertEquals(RpcStatus.NOT_FOUND, ask(lock).first().u8(4))
        assertEquals(RpcStatus.ASK, ask(desk).first().u8(4))
        assertEquals(listOf("ha saved:ha.example.net"), p.asked)
        p.grants["saved:ha.example.net"] = true
        val cut = httpRecords(200, """{"state":"on","attributes.brightness":5}""".toByteArray())
        assertEquals(replies(1, RpcStatus.OK, cut).map { it.hex() }, ask(desk).map { it.hex() }, "the long reply is cut on the phone")
        assertEquals(KEEP_DOWNLOAD_MAX, sent.single().second)
        assertEquals(RpcStatus.DENIED, ask(get).first().u8(4), "the watch's own request to that host")
        assertEquals(1, p.asked.size, "and no ask for more")
        val find = "R1Q".toByteArray() + byteArrayOf(1, 0x43, 4) + "find".toByteArray() + byteArrayOf(1, 'a'.code.toByte(), 1, 'b'.code.toByte())
        assertEquals(RpcStatus.TOO_LARGE, ask(find).first().u8(4), "no keep: what the watch takes")
        assertEquals("43", ask("R1Q".toByteArray() + byteArrayOf(1, 1)).single().hex().substring(14, 16), "caps")
    }
}
