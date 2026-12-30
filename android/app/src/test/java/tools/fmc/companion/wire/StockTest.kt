package tools.fmc.companion.wire

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The watch's side of the stock session and the watchface upload, scripted (ios StockTests' StockWatch). */
class StockWatch : Link {
    val secret = hex(Vectors.face.getJSONObject("pair").getString("secret"))
    var k1: ByteArray? = null
    var key: ByteArray? = null
    private var handler: ((String, ByteArray) -> Unit)? = null
    private val parser = StockParser()
    var init2: ByteArray? = null
    var received = ByteArray(0)
    var init2Answer = 1
    var finish = listOf(1)
    var chunk = 300
    var finishes = 0

    /** The bind popup: open after the first 0x8049 that follows 0x8047. `confirmPopup` taps it once. */
    var popup = 0
    var confirmPopup = false
    var binds = 0

    /** Nothing X's frames under the old session key, answered with authFailed in the middle of an upload. */
    var nothingX = false

    /** So many times another app's frame is refused in the middle of our auth, before our own answer. */
    var othersRefused = 0

    /** The faces on the watch and the one on screen, under the firmware's own rules ([commit], the 0x9055 set). */
    var dials = listOf(273L, 274L)
    var active = 0
    var watch3Pro = false

    /** How many list requests are answered with an empty list first, as right after a boot. */
    var notReady = 0
    val uploads = mutableListOf<Pair<Long, Long>>()

    /** The list change at the end of an upload (0x100DE10C; 0x100D6E98 on a Watch 3 Pro): false is an 0A. */
    private fun commit(old: Long, new: Long): Boolean {
        if (new == 0L) {
            if (dials.size < 2 || old !in dials) return false
            dials = dials - old
            active = minOf(active, dials.size - 1)
            return true
        }
        if (new in dials) return false
        if (old != 0L) {
            if (old !in dials) return false
            active = dials.indexOf(old)
            dials = dials.map { if (it == old) new else it }
            return true
        }
        val ordinary = dials.count { it < 0xFFFF_FFFDL }
        if (dials.size >= (if (watch3Pro) 14 else 7) || ordinary >= (if (watch3Pro) 11 else 6)) return false
        dials = dials + new
        active = dials.size - 1
        return true
    }

    private fun sendDials() {
        val empty = --notReady >= 0
        val some = if (empty) emptyList() else dials.take(10)
        reply(StockCmd.WF_INSTALLED, buf {
            u8(1); u8(if (empty) 0 else active); u8(some.size); u8(if (watch3Pro) 14 else 7); some.forEach { le32(it) }
        })
    }

    override fun onNotify(handler: (String, ByteArray) -> Unit) { this.handler = handler }

    private fun reply(cmd: Long, p: ByteArray, key: ByteArray? = this.key) {
        // the watch answers on the pair the request came in on
        val data = cmd in setOf(StockCmd.WF_INIT1_REP, StockCmd.WF_INIT2_REP, StockCmd.WF_CHUNK_REQ, StockCmd.WF_FINISH_ACK1)
        for (f in stockFrames(cmd, p, key)) handler?.invoke(if (data) DataUuid.NOTIFY else Uuid.CMD_NOTIFY, f)
    }

    private fun askNext() {
        val size = init2!!.le32(9).toInt()
        if (received.size >= size) {
            finishes++
            val code = finish.getOrElse(finishes - 1) { finish.last() }
            val ok = code != 1 || commit(init2!!.le32(1), init2!!.le32(5))
            reply(StockCmd.WF_FINISH_ACK1, bytes(if (ok) code else 0x0A))
            return
        }
        reply(StockCmd.WF_CHUNK_REQ, buf {
            be32(received.size.toLong()); be32(minOf(chunk, size - received.size).toLong()); u8(received.size * 100 / size)
        })
    }

    override suspend fun write(uuid: String, data: ByteArray) {
        val cmd = (data.be16(3).toLong() shl 16) or data.be16(9).toLong()
        assertEquals(if (cmd in StockCmd.DATA) DataUuid.WRITE else Uuid.CMD_WRITE, uuid, cmd.toString(16))
        if (cmd == StockCmd.WF_CHUNK_WRITE) {
            received += data.copyOfRange(11, data.size - 4)
            if (nothingX) reply(StockCmd.AUTH_FAILED, bytes(1))
            if (data.be16(5) == data.be16(7)) askNext()
            return
        }
        // 0x8049 and 0x804B (and their replies) go under the authkey, the rest under the session key
        val auth = cmd == StockCmd.AUTH_NAME || cmd == StockCmd.AUTH_NONCE_REQ
        if (cmd == StockCmd.AUTH_NAME && othersRefused-- > 0) reply(StockCmd.AUTH_FAILED, bytes(1))
        val (c, p) = try {
            parser.feed(data, if (auth) k1 else key) ?: return
        } catch (_: StockFailure) {
            return reply(StockCmd.AUTH_FAILED, bytes(1))
        }
        when (c) {
            StockCmd.AUTH_PAIR_REQ -> {
                val random2 = ByteArray(16) { 7 }
                k1 = sha256(p.copyOf(16), random2, secret).copyOf(16)
                reply(StockCmd.AUTH_PAIR_REP, random2 + sha256(random2, secret))
                key = k1
                popup = 1
                binds++
            }
            StockCmd.AUTH_NAME -> {
                if (popup == 1) { popup = 2; return } // opens the popup, no answer
                if (popup == 2 && confirmPopup) {
                    confirmPopup = false
                    popup = 0
                    k1 = ByteArray(16)
                }
                reply(StockCmd.AUTH_MAC, bytes(1), k1)
            }
            StockCmd.AUTH_NONCE_REQ -> {
                val nonce = ByteArray(16) { 9 }
                reply(StockCmd.AUTH_NONCE_REP, nonce, k1)
                key = sessionKey(nonce, k1!!)
            }
            StockCmd.AUTH_CONFIRM_REQ -> {
                popup = 0
                reply(StockCmd.AUTH_CONFIRM_REP, bytes(1))
            }
            StockCmd.WF_INIT1_REQ -> reply(StockCmd.WF_INIT1_REP, bytes(1))
            StockCmd.WF_INIT2_REQ -> {
                init2 = p
                uploads += p.le32(1) to p.le32(5)
                received = ByteArray(0)
                reply(StockCmd.WF_INIT2_REP, bytes(init2Answer))
                if (init2Answer == 1) askNext()
            }
            StockCmd.FW_GET -> sendDials()
            StockCmd.WF_LIST -> if (p.size == 1) sendDials() else {
                val ids = (4 until p.size - 3 step 4).map { p.le32(it) }.filter { it in dials }
                if (ids.isNotEmpty()) { dials = ids; active = p.u8(1) }
                reply(StockCmd.WF_INSTALLED, bytes(0))
            }
        }
    }
}

private val fv = Vectors.face
private fun faceHex(name: String) =
    hex((0 until fv.getJSONArray("faces").length()).map { fv.getJSONArray("faces").getJSONObject(it) }
        .first { it.getString("name") == name }.getString("hex"))

/** A face that passes the gate, `n` bytes long: the last image's data stretched, header ‖ … ‖ header kept. */
fun testFace(n: Int = 1000): ByteArray {
    val d = faceHex("ok")
    val body = ByteArray(n - d.size) { it.toByte() }
    return d.copyOf(d.size - 36) + body + d.copyOfRange(d.size - 36, d.size)
}

class StockTest {
    @Test fun framesMatchSite() {
        val key = hex(fv.getString("key"))
        val enc = fv.getJSONArray("encode")
        for (i in 0 until enc.length()) {
            val e = enc.getJSONObject(i)
            val cmd = (e.getLong("c1") shl 16) or e.getLong("c2")
            val want = e.getJSONArray("frames").let { a -> List(a.length()) { a.getString(it) } }
            val frames = stockFrames(cmd, hex(e.getString("payload")), key, fv.getInt("mtu"))
            assertEquals(want, frames.map { it.hex() }, cmd.toString(16))
            val p = StockParser()
            val out = frames.mapNotNull { p.feed(it, key) }
            if (cmd !in StockCmd.PLAIN) assertEquals(listOf(e.getString("payload")), out.map { it.second.hex() })
        }
    }

    @Test fun pairMathMatchesSite() {
        val p = fv.getJSONObject("pair")
        fun h(k: String) = hex(p.getString(k))
        assertContentEquals(h("request"), pairRequest(h("random1"), h("secret")))
        assertContentEquals(h("k1"), pairKey(h("random1"), h("reply"), h("secret")))
        val forged = h("reply").also { it[20] = (it[20].toInt() xor 1).toByte() }
        assertNull(pairKey(h("random1"), forged, h("secret")), "a reply without the secret")
        assertContentEquals(h("session"), sessionKey(h("nonce"), h("k1")))
    }

    @Test fun dialIdMatchesSite() {
        val ids = fv.getJSONObject("dial_id")
        assertTrue(ids.length() > 0)
        for (seed in ids.keys()) assertEquals(ids.getLong(seed), dialId(seed), seed)
    }

    @Test fun faceGateMatchesSite() {
        val want = mapOf(
            "ok" to FaceVerdict.Ok, "main_no_preview" to FaceVerdict.Ok,
            "aod_no_preview" to FaceVerdict.Refuse(FaceRefusal.AodWithoutPreview),
            "too_big" to FaceVerdict.Refuse(FaceRefusal.ImageTooBig(1386, 1386)),
            "needs_confirm" to FaceVerdict.Confirm(576, 530),
        )
        val faces = fv.getJSONArray("faces")
        for (i in 0 until faces.length()) {
            val f = faces.getJSONObject(i)
            val v = checkFace(hex(f.getString("hex")))
            val name = f.getString("name")
            assertEquals(want[name], v, name)
            // the site's own outcome, so a changed gate there fails here
            val refuse = !f.isNull("refuse") && f.has("refuse")
            val confirm = f.has("confirm") && !f.isNull("confirm")
            when (v) {
                is FaceVerdict.Refuse -> assertTrue(refuse, name)
                is FaceVerdict.Confirm -> assertTrue(!refuse && confirm, name)
                FaceVerdict.Ok -> assertTrue(!refuse && !confirm, name)
            }
        }
        assertEquals(FaceVerdict.Refuse(FaceRefusal.NotAWatchface), checkFace(ByteArray(100)))
    }

    private suspend fun paired(w: StockWatch) = StockSession(w).also { it.pair(w.secret) }

    /** A session with the list read, as an install has it. */
    private suspend fun opened(w: StockWatch) = paired(w).also { it.installedDials() }

    @Test fun pairsAndUploads() = runBlocking {
        val w = StockWatch()
        val s = StockSession(w)
        val k1 = s.pair(w.secret)
        assertContentEquals(w.k1, k1)
        val bin = testFace()
        val seen = mutableListOf<Int>()
        assertEquals(listOf(273L, 274L), s.installedDials()?.entries)
        val id = installFace(s, bin, "rec1", false) { seen += it }
        assertEquals(dialId("rec1"), id)
        assertContentEquals(uploadInit(0, id, bin.size), w.init2)
        assertContentEquals(bin, w.received)
        assertEquals(100, seen.last())
        assertEquals(id, s.readDials().active)
    }

    @Test fun dialListsRead() {
        val lists = Vectors.dialLists.getJSONArray("lists")
        assertTrue(lists.length() > 0)
        for (i in 0 until lists.length()) {
            val v = lists.getJSONObject(i)
            val name = v.getString("name")
            val list = assertNotNull(DialList.of(hex(v.getString("a055"))), name)
            assertEquals(v.getJSONArray("faces").let { a -> List(a.length()) { a.getLong(it) } }, list.faces, name)
            assertEquals(if (v.isNull("active")) null else v.getLong("active"), list.active, name)
            assertEquals(v.getBoolean("full"), list.full(v.getBoolean("watch3Pro")), name)
            assertEquals(v.getBoolean("cut"), list.cut, name)
        }
        assertNull(DialList.of(bytes(0)), "a set's ack")
    }

    /** The watch refuses an id it has, old == new included: the face goes first, then comes back. */
    @Test fun reinstallRemovesThenAppends() = runBlocking {
        val id = dialId("rec1")
        val w = StockWatch().apply { dials = listOf(1, 2, id, 4, 5, 6) }
        installFace(opened(w), testFace(), "rec1", false) {}
        assertEquals(listOf(1, 2, 4, 5, 6, id), w.dials)
        assertEquals(1, w.uploads.size, "the file goes once")
    }

    @Test fun fullWatchAsksBeforeSending() = runBlocking {
        val w = StockWatch().apply { dials = listOf(273, 274, 275, 276, 277, 280) }
        val s = opened(w)
        assertFailsWith<UploadError.NoFreeSlot> { installFace(s, testFace(), "new", false) {} }
        assertNull(w.init2, "nothing shipped to be told no")
        installFace(s, testFace(), "new", false, slot = 275) {}
        assertEquals(listOf(273, 274, dialId("new"), 276, 277, 280), w.dials)
    }

    @Test fun albumTakesNoPlace() = runBlocking {
        val w = StockWatch().apply { dials = listOf(273, 274, 0xFFFF_FFFFL, 276, 277, 280) }
        installFace(opened(w), testFace(), "new", false) {}
        assertEquals(7, w.dials.size)
    }

    @Test fun watch3ProTakesEleven() = runBlocking {
        val w = StockWatch().apply { watch3Pro = true; dials = listOf(276, 403, 412, 821, 822, 823, 824) }
        val s = opened(w)
        for (i in 1..4) { installFace(s, testFace(), "f$i", true) {}; s.readDials() }
        assertEquals(11, w.dials.size)
        // the list ends at 10, so this one is found out by the watch
        assertFailsWith<UploadError.NoFreeSlot> { installFace(s, testFace(), "f5", true) {} }
        Unit
    }

    /** Past ten faces the list is cut: a set from it would drop the rest. */
    @Test fun cutListLosesNoFaces() = runBlocking {
        val w = StockWatch().apply { watch3Pro = true; dials = (1L..11L).toList() }
        val s = opened(w)
        assertFailsWith<UploadError.ListCut> { s.setDials((1L..10L).toList(), 3) }
        s.removeDial(2)
        assertEquals(listOf(1L) + (3L..11L), w.dials)
        // a face past the end of the list, installed again
        w.dials = (1L..10L) + dialId("rec1")
        s.readDials()
        installFace(s, testFace(), "rec1", true) {}
        assertEquals((1L..10L) + dialId("rec1"), w.dials)
    }

    /** A damaged transfer has the full watch's code: with room on the list it is no reason to ask for a face to replace. */
    @Test fun failedTransferIsNotAFullWatch() = runBlocking {
        val w = StockWatch().apply { finish = listOf(0x0A) }
        val s = opened(w)
        assertEquals("finish 0a", assertFailsWith<UploadError.Rejected> { installFace(s, testFace(), "new", false) {} }.why)
        assertEquals(1, w.uploads.size)
        w.init2Answer = 0x0A
        assertEquals("init2 0a", assertFailsWith<UploadError.Rejected> { installFace(s, testFace(), "new", false) {} }.why)
    }

    @Test fun pickedDialGoneAppends() = runBlocking {
        val w = StockWatch().apply { dials = (1L..6L).toList() }
        val s = opened(w)
        w.dials = (1L..5L).toList() // deleted on the watch meanwhile
        installFace(s, testFace(), "new", false, slot = 6) {}
        assertEquals((1L..5L) + dialId("new"), w.dials)
    }

    @Test fun emptyListIsAskedAgain() = runBlocking {
        val w = StockWatch().apply { notReady = 1 }
        assertEquals(listOf(273L, 274L), paired(w).installedDials()?.entries)
    }

    @Test fun removingKeepsTheFaceOnScreen() = runBlocking {
        val w = StockWatch().apply { dials = listOf(1, 2, 3); active = 2 }
        val s = opened(w)
        s.removeDial(1)
        assertEquals(listOf(2L, 3L) to 1, w.dials to w.active)
        s.removeDial(2)
        assertFailsWith<UploadError.Rejected> { s.removeDial(3) }
        assertEquals(listOf(3L), w.dials, "the watch keeps its last face")
    }

    @Test fun confirmedPopupBindsAgain() = runBlocking {
        val w = StockWatch().apply { confirmPopup = true }
        val k1 = StockSession(w).pair(w.secret)
        assertEquals(2, w.binds)
        assertContentEquals(w.k1, k1)
        assertFalse(k1.contentEquals(ByteArray(16)))
    }

    @Test fun storedKeyAuthenticatesWithoutPopup() = runBlocking {
        val w = StockWatch()
        val k1 = StockSession(w).pair(w.secret)
        val s = StockSession(w)
        s.authenticate(k1)
        assertEquals(1, w.binds)
        assertNotNull(installFace(s, testFace(), "rec1", false) {})
        Unit
    }

    @Test fun nothingXAuthFailedDoesNotStopUpload() = runBlocking {
        val w = StockWatch()
        val s = paired(w)
        w.nothingX = true
        val bin = testFace(2000)
        installFace(s, bin, "rec1", false) {}
        assertContentEquals(bin, w.received)
    }

    @Test fun anotherAppsRefusalDoesNotCostTheKey() = runBlocking {
        val w = StockWatch()
        val k1 = StockSession(w).pair(w.secret)
        w.othersRefused = 2
        StockSession(w).authenticateSurely(k1, pauseMs = 1)
        assertEquals(1, w.binds)
        assertContentEquals(k1, w.k1)
        // refused every time: that is about our key
        w.othersRefused = 99
        assertFailsWith<UploadError.AuthFailed> { StockSession(w).authenticateSurely(k1, pauseMs = 1) }
        assertEquals(1, w.binds)
    }

    /** Only the user's yes makes a new key, whatever the watch says or doesn't. */
    @Test fun noNewKeyWithoutAYes() {
        for (why in listOf(WireError.Timeout("no 0048"), UploadError.AuthFailed, UploadError.Rebind))
            assertEquals(listOf(false, false, true), Bind.entries.map { it.after(why) })
        assertFalse(Bind.YES.after(IllegalStateException()))
    }

    /** The first 0x8049 opens the bind popup and gets no answer: the same key still opens the session. */
    @Test fun thePopupDoesNotCostTheKey() = runBlocking {
        val w = StockWatch()
        val k1 = StockSession(w).pair(w.secret)
        w.popup = 1
        StockSession(w).authenticateSurely(k1)
        assertEquals(1, w.binds)
        assertEquals(0, w.popup, "closed by the 0x804D")
        assertContentEquals(k1, w.k1)
    }

    /** Gadgetbridge opens a session with the key both have; this app changes a face inside it. */
    @Test fun anotherAppsSessionIsShared() = runBlocking {
        val w = StockWatch()
        val k1 = StockSession(w).pair(w.secret)
        val heard = mutableListOf<ByteArray>()
        val theirs = StockSession(object : Link by w {
            override fun onNotify(handler: (String, ByteArray) -> Unit) = w.onNotify { u, f -> heard += f; handler(u, f) }
        })
        theirs.authenticate(k1)
        val key = w.key!!
        val live = heard.firstNotNullOf { liveSession(it, k1) }
        assertContentEquals(key, live)
        assertNull(heard.firstNotNullOfOrNull { liveSession(it, ByteArray(16) { 1 }) }, "another key opens nothing")
        val ours = StockSession(w)
        assertTrue(ours.resume(live))
        installFace(ours, testFace(), "rec1", false) {}
        assertContentEquals(key, w.key, "their session goes on")
        assertEquals(1, w.binds)
        // the watch has another session by now
        assertFalse(StockSession(w).resume(ByteArray(16) { 3 }))
    }

    @Test fun keysAsPeopleCopyThem() {
        val k = "00112233445566778899aabbccddeeff"
        for (t in listOf(k, " 0x$k\n", k.uppercase(), k.chunked(4).joinToString(" "), k.chunked(2).joinToString(":"))) assertEquals(k, authKeyOf(t), t)
        for (t in listOf("", "0x", k.drop(1), k + "0", "g" + k.drop(1), "0".repeat(32))) assertNull(authKeyOf(t), t)
    }
}
