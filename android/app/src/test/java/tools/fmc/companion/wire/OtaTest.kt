package tools.fmc.companion.wire

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONArray

/** ios OtaTests, on the same ota-vectors.json. */
class OtaTest {
    private val images = Vectors.ota.getJSONArray("images").let { a -> (0 until a.length()).map(a::getJSONObject) }
    private val flash = Vectors.ota.getJSONObject("flash")
    private fun image(name: String) = inspectOtaImage(hex(images.first { it.getString("name") == name }.getString("hex")))
    private fun pairs(a: JSONArray) = (0 until a.length()).map { a.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }

    @Test fun gateMatchesSite() {
        for (i in images) {
            val name = i.getString("name")
            try {
                val info = inspectOtaImage(hex(i.getString("hex")))
                assertNull(i.optString("refuse", null), name)
                assertEquals(i.getString("board"), info.board, name)
                assertEquals(i.getLong("version_code"), info.versionCode, name)
            } catch (e: OtaError.NotFlashable) {
                assertEquals(i.optString("refuse"), "not a flashable image: ${e.why}", name)
            }
        }
    }

    @Test fun targetIsTheWatchsBoard() {
        checkOtaTarget(image("ok"), "CMF Watch Pro 2-1A2B")
        checkOtaTarget(image("watch_3_pro"), "CMF Watch 3 Pro-9A9D")
        checkOtaTarget(image("watch_3_pro"), "CMF Watch Pro 3-9A9D")
        assertFailsWith<OtaError> { checkOtaTarget(image("ok"), "CMF Watch 3 Pro-9A9D") }
        assertFailsWith<OtaError> { checkOtaTarget(image("ok"), null) }
        assertFailsWith<OtaError> { checkOtaTarget(image("ok"), "CMF Watch Pro-0001") }
        assertFailsWith<OtaError> { checkOtaTarget(image("watch_3_pro"), "CMF Watch Pro 2-1A2B") }
        assertEquals("watch_3_pro", watchDevice("CMF Watch Pro 3-9A9D"))
        assertEquals("watch_pro_2", watchDevice("CMF Watch Pro 2-1A2B"))
    }

    /** ios OtaTests otaFileGate: a picked file is whole, and for the connected watch. */
    @Test fun fileGate() {
        fun bin(name: String) = hex(images.first { it.getString("name") == name }.getString("hex"))
        val pro2 = bin("ok")
        val pro3 = bin("watch_3_pro")
        assertEquals(OTA_BOARD, inspectOtaFile(pro2, "watch_pro_2").board)
        assertEquals("jx402_08", inspectOtaFile(pro3, "watch_3_pro").board)
        assertEquals("jx402_08", assertFailsWith<OtaError.OtherBoard> { inspectOtaFile(pro3, "watch_pro_2") }.board)
        assertEquals(OTA_BOARD, assertFailsWith<OtaError.OtherBoard> { inspectOtaFile(pro2, "watch_3_pro") }.board)
        fun broken(d: ByteArray, device: String, what: String) {
            assertFailsWith<OtaError.NotFlashable>(what) { inspectOtaFile(d, device) }
        }
        // cut anywhere: in the header, the partitions, the AGPS trailer, or by the last byte
        for (n in listOf(0, 3, 0x3FF, 0x400, 0x500, pro2.size - 64, pro2.size - 1)) broken(pro2.copyOf(n), "watch_pro_2", "cut to $n")
        broken(pro3.copyOf(pro3.size - 1), "watch_3_pro", "Watch 3 Pro cut by a byte")
        broken(pro2 + 0, "watch_pro_2", "a byte too many")
        // one bit anywhere the watch reads code or data from
        for (at in listOf(0, 0x10, 0x60, 0x210, 0x400, pro2.size - 100)) {
            broken(pro2.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }, "watch_pro_2", "a flipped bit at $at")
        }
    }

    /** The site's watch, replayed: A052 after 0x9052, everything else after 0x9040. */
    private class OtaWatch(var notes: List<Pair<String, String>>) : Link {
        private var handler: ((String, ByteArray) -> Unit)? = null
        val writes = mutableListOf<Pair<String, String>>()
        private val names = mapOf(Uuid.CMD_WRITE to "fff2", OtaUuid.WRITE to "ff01")
        private val uuids = mapOf("fff1" to Uuid.CMD_NOTIFY, "ff02" to OtaUuid.NOTIFY)

        override fun onNotify(handler: (String, ByteArray) -> Unit) { this.handler = handler }

        override suspend fun write(uuid: String, data: ByteArray) {
            writes += (names[uuid] ?: uuid) to data.hex()
            val cmd = (data.be16(3).toLong() shl 16) or data.be16(9).toLong()
            val upTo = when (cmd) { StockCmd.OTA_BEGIN_REQ -> 1; StockCmd.OTA_START_REQ -> notes.size; else -> 0 }
            notes.take(upTo).forEach { (u, f) -> handler?.invoke(uuids.getValue(u), hex(f)) }
            notes = notes.drop(upTo)
        }
    }

    @Test fun flashWritesWhatTheSiteWrites() = runBlocking {
        val w = OtaWatch(pairs(flash.getJSONArray("notifications")))
        val s = StockSession(w, key = hex(flash.getString("key")))
        val seen = mutableListOf<Int>()
        s.flashFirmware(hex(flash.getString("image"))) { seen += it }
        assertEquals(pairs(flash.getJSONArray("writes")), w.writes)
        val want = flash.getJSONArray("progress")
        assertEquals((0 until want.length()).map(want::getInt), seen)
    }

    @Test fun flashStopsOnRefusal() = runBlocking {
        val key = hex(flash.getString("key"))
        val w = OtaWatch(listOf("fff1" to stockFrames(StockCmd.OTA_BEGIN_REP, bytes(0), key)[0].hex()))
        val s = StockSession(w, key = key)
        val e = assertFailsWith<OtaError.Refused> { s.flashFirmware(hex(flash.getString("image"))) {} }
        assertEquals("The watch refused the update (00).", e.message)
        assertEquals(1, w.writes.size, "nothing after the refusal, 0x9040 least of all")
    }

    /** ios OtaTests firmwareLines. */
    @Test fun firmwareLines() {
        val cinder = firmwareLine("custom", "Cinder", "1.0.0.73-cinder.0")
        assertEquals(cinder, firmwareLine("custom", "Cinder (draft 1c1951c)", "1.0.0.73-cinder.1"))
        assertEquals("patched:Patched firmware", firmwareLine("patched", "Patched firmware (Draft)", "1.0.0.73-wp2.17"))
        assertNotEquals(cinder, firmwareLine("patched", "Cinder", "x"), "a kind is a line apart")
        assertNotEquals(firmwareLine("stock", "Stock firmware", "1.0.0.57"), firmwareLine("stock", "Stock firmware", "1.0.0.73"))
    }

    /** ios OtaTests olderVersions: nightly builds switched off offer no downgrade. */
    @Test fun olderVersions() {
        assertTrue(olderVersion("1.0.0.73-figos.9", "1.0.0.73-figos.10"))
        assertFalse(olderVersion("1.0.0.73-figos.19", "1.0.0.73-figos.18"))
        assertFalse(olderVersion("1.0.0.73-figos.18", "1.0.0.73-figos.18"))
        assertTrue(olderVersion("1.0.0.73-cinder", "1.0.0.73-cinder.1"))
    }
}
