package tools.fmc.companion.wire

import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.channels.Channel as Queue
import kotlinx.coroutines.delay

// The stock session (Nothing X's protocol) and the watchface upload over it: port of fmc_frontend device/lib
// ble-protocol.ts (Codec) and ble.ts (pair, authenticate, uploadWatchface); docs/cmf-protocol.md §9.5.
// Port of ios/WireKit Stock.swift.
//
// Not K: watchface commands are sealed with the stock session key, and pair/authenticate replace the authkey and
// session key the watch keeps for Nothing X (cmf-watch-sdk docs/recon.md, "Bind popup, authkey and session key").
// Two stock sessions can't share the link: Nothing X has to be closed first, as with Bluefy (FMC-8, item 2).
// Channels as on the site: auth on fff2/fff1 (`send`), the upload on ffe1/ffe2 (`sendData`).

object StockCmd {
    private fun k(c2: Int): Long = 0xFFFF_0000L or c2.toLong()
    val AUTH_PAIR_REQ = k(0x8047); val AUTH_PAIR_REP = k(0x0048); val AUTH_NAME = k(0x8049); val AUTH_MAC = k(0x0049)
    val AUTH_NONCE_REQ = k(0x804B); val AUTH_NONCE_REP = k(0x004C); val AUTH_CONFIRM_REQ = k(0x804D)
    val AUTH_CONFIRM_REP = k(0x0004); val AUTH_FAILED = k(0xA061)
    val WF_INIT1_REQ = k(0x8052); val WF_INIT1_REP = k(0x0052); val WF_INIT2_REQ = k(0x9075); val WF_INIT2_REP = k(0xA075)
    val WF_CHUNK_REQ = k(0xA064); val WF_CHUNK_WRITE = k(0x9064); val WF_FINISH_ACK1 = k(0xA065)
    val WF_FINISH_ACK2 = k(0x9065); val WF_INSTALLED = k(0xA055)
    /** get (`00`) or set (`01 ‖ active ‖ count ‖ 00 ‖ ids`) the dial list (cmf-watch-sdk docs/recon.md, "Stock watch faces") */
    val WF_LIST = k(0x9055)
    /** get (`00`) or set the cards right of the face (Cards.kt) */
    val CARD_LIST = k(0x906D); val CARD_LIST_REP = k(0xA06D)
    /** ble-protocol.ts `time`, `fwGet` */
    val TIME = k(0x8004); val FW_GET = k(0x8006)
    /** The firmware update (ble.ts flashFirmware, cmf-watch-sdk docs/ota.md). a043/a044 end it, meaning undocumented. */
    val OTA_BEGIN_REQ = k(0x9052); val OTA_BEGIN_REP = k(0xA052); val OTA_START_REQ = k(0x9040); val OTA_START_REP = k(0xA040)
    val OTA_CHUNK_REQ = k(0xA042); val OTA_CHUNK_WRITE = k(0x9042); val OTA_VERDICT = k(0xA041); val OTA_COMMIT = k(0x9041)
    val OTA_STATUS_43 = k(0xA043); val OTA_STATUS_44 = k(0xA044)

    /** Sent and read in the clear (body ‖ crc32le); `AUTH_FAILED` because the watch could not decrypt. */
    val PLAIN = setOf(AUTH_PAIR_REQ, AUTH_PAIR_REP, WF_CHUNK_WRITE, OTA_CHUNK_WRITE, AUTH_FAILED)

    /** What goes over the data pair (ffe1); everything else goes over fff2. */
    val DATA = setOf(WF_INIT1_REQ, WF_INIT2_REQ, WF_CHUNK_WRITE, WF_FINISH_ACK2)

    /** Not a command: a `0x0049` that opens only with the all-zero key (the bind popup was confirmed). */
    const val ZERO_KEY_REPLY = 0L
}

const val MARKER = 0xA5

/** `UUID.dataWrite` / `dataRead`: the stock session's pair. */
object DataUuid {
    const val WRITE = "02F00000-0000-0000-0000-00000000FFE1"
    const val NOTIFY = "02F00000-0000-0000-0000-00000000FFE2"
}

/** `UUID.otaWrite` / `otaRead`: the firmware update's pair. */
object OtaUuid {
    const val WRITE = "02F00000-0000-0000-0000-00000000FF01"
    const val NOTIFY = "02F00000-0000-0000-0000-00000000FF02"
}

/**
 * `Codec.encode`: frames of at most `mtu` bytes; sealed chunks of `(mtu-11)/16*16 - 5` plain bytes, plain chunks of
 * `mtu - 20`, or [plainSize] (the firmware's 224, proven on hardware). Header: F5, length, c1, count, index, c2 (big endian).
 */
fun stockFrames(cmd: Long, payload: ByteArray, key: ByteArray?, mtu: Int = 180, plainSize: Int? = null): List<ByteArray> {
    val isPlain = cmd in StockCmd.PLAIN
    val size = if (isPlain) plainSize ?: (mtu - 20) else (mtu - 11) / 16 * 16 - 5
    val chunks = if (payload.isEmpty()) listOf(ByteArray(0)) else (payload.indices step size).map { off ->
        val ch = payload.copyOfRange(off, minOf(off + size, payload.size))
        if (isPlain) ch + buf { le32(crc32(ch)) } else seal(requireNotNull(key), ch)
    }
    return chunks.mapIndexed { i, ch ->
        buf {
            u8(0xF5); be16(ch.size); be16((cmd shr 16).toInt()); be16(chunks.size); be16(i + 1)
            be16((cmd and 0xFFFF).toInt()); add(ch)
        }
    }
}

sealed class StockFailure : Exception() {
    data object BadFrame : StockFailure()
    data class CannotOpen(val cmd: Long) : StockFailure()
}

/** `Codec.decode`: one notification is one frame; multi-frame commands are reassembled per command. */
class StockParser {
    private class Partial(var expected: Int, var data: ByteArray)

    private val bufs = mutableMapOf<Long, Partial>()

    /** The whole command once its last frame is in, else null. */
    fun feed(f: ByteArray, key: ByteArray?): Pair<Long, ByteArray>? {
        if (f.size < 11 || f.u8(0) != 0xF5) throw StockFailure.BadFrame
        val len = f.be16(1)
        val cmd = (f.be16(3).toLong() shl 16) or f.be16(9).toLong()
        val count = f.be16(5)
        val index = f.be16(7)
        var payload = ByteArray(0)
        if (len > 0) {
            val rest = f.copyOfRange(11, f.size)
            if (cmd in StockCmd.PLAIN) {
                // body ‖ crc32le
                payload = rest.copyOf(minOf(maxOf(len - 4, 0), rest.size))
            } else {
                val body = rest.copyOf(minOf(len, rest.size))
                if (key == null || body.size != len) throw StockFailure.CannotOpen(cmd)
                payload = open(key, body) ?: throw StockFailure.CannotOpen(cmd)
            }
        }
        if (count <= 1) return cmd to payload
        val b = bufs[cmd] ?: Partial(1, ByteArray(0))
        if (index != b.expected) {
            if (index != 1) return null
            b.data = ByteArray(0)
        }
        b.data += payload
        b.expected = index + 1
        bufs[cmd] = b
        if (index != count) return null
        bufs.remove(cmd)
        return cmd to b.data
    }
}

internal fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

/** `pair()`: the request for random1, and k1 once the watch's reply proved it knows the secret too. */
fun pairRequest(random1: ByteArray, secret: ByteArray) = random1 + sha256(random1, secret)

fun pairKey(random1: ByteArray, reply: ByteArray, secret: ByteArray): ByteArray? {
    if (reply.size < 48) return null
    val random2 = reply.copyOf(16)
    if (!reply.copyOfRange(16, 48).contentEquals(sha256(random2, secret))) return null
    return sha256(random1, random2, secret).copyOf(16)
}

fun sessionKey(nonce: ByteArray, k1: ByteArray) = sha256(nonce, k1).copyOf(16)

/**
 * How many ordinary faces a watch takes, from its append (docs/faces.md). `a055`'s
 * 4th byte (7, or 14 on a Watch 3 Pro) is the size of the watch's table, special faces included: not this.
 */
fun dialCapacity(watch3Pro: Boolean) = if (watch3Pro) 11 else 6

/** The most entries `a055` lists. A Watch 3 Pro can hold more: a list this long may be cut. */
const val DIAL_LIST_MAX = 10

/** The photo face (FFFFFFFF), and a Watch 3 Pro's other two of its kind: in the list, but not in [dialCapacity]. */
fun isSpecialDial(id: Long) = id >= 0xFFFF_FFFDL

/**
 * `a055`: `01 ‖ active ‖ count ‖ table size ‖ count × id`. Every face on the watch is listed, side-loaded ones too.
 * [entries]: special ones included, what a set sends back; [header]: the 4 bytes before the ids.
 */
class DialList(val entries: List<Long>, val header: ByteArray) {
    /** The face on screen. */
    val active get() = entries.getOrNull(header.u8(1))

    /** The faces that take a place, in the watch's order. */
    val faces get() = entries.filterNot(::isSpecialDial)

    /** There may be faces past the end of the list. */
    val cut get() = entries.size >= DIAL_LIST_MAX

    fun full(watch3Pro: Boolean) = faces.size >= dialCapacity(watch3Pro)

    companion object {
        /** null: not a list (a set's ack is the single byte 00). */
        fun of(p: ByteArray) =
            if (p.size < 4) null else DialList((4 until p.size - 3 step 4).map { p.le32(it) }, p.copyOf(4))
    }
}

/** What the watch pulls during a delete and throws away: the site's smallest face (rescue.model.ts FILLER). */
private val DELETE_FILLER = hex(
    "86156d3801000000464d43207265736375650000000000006d0000000000000000000000204600214300864000464d43" +
        "207265736375650000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "0000000000000000000000000086156d3801000000464d43207265736375650000000000006d00000000000000000000" +
        "00",
)

/** `init2`: ctr_type 3 ‖ old_wf_id ‖ new_wf_id ‖ size, little endian. */
fun uploadInit(old: Long, new: Long, size: Int) = buf { u8(3); le32(old); le32(new); le32(size.toLong()) }

sealed class UploadError(message: String) : Exception(message) {
    /** The watch has no free slot: ask which dial to replace. */
    data object NoFreeSlot : UploadError("no free slot")

    /** The watch has more faces than it lists, and a set drops what it doesn't name. */
    data object ListCut : UploadError("the watch lists only some of its faces")

    /** The watch said no. It has one code (0A) for every reason: full, an id it has, a damaged transfer. */
    data class Rejected(val why: String) : UploadError(why)
    data object Stalled : UploadError("the watch stopped asking for data")
    data object AuthFailed : UploadError("the watch refused the key")

    /** The bind popup was confirmed on the watch, which zeroed the new authkey: bind again without touching it. */
    data object Rebind : UploadError("bind again")
}

/**
 * When a stock session may bind the watch again. A bind makes a new authkey, and whoever has the old one, Nothing X or
 * Gadgetbridge, loses the watch: never without the user's word.
 */
enum class Bind {
    NEVER,

    /** Without a key the watch takes, the user is asked: for the key the other app has, or for a new one. */
    ASK,

    /** The user was asked just now, and said yes. */
    YES;

    /** Whether to, after [why] the saved key didn't open a session. */
    fun after(why: Exception) = this == YES && (why is UploadError.AuthFailed || why is WireError.Timeout || why is UploadError.Rebind)
}

/** An authkey as people copy it, `0x` and gaps included; null: not one. */
fun authKeyOf(text: String): String? =
    text.trim().removePrefix("0x").removePrefix("0X").filterNot { it.isWhitespace() || it == ':' || it == '-' }.lowercase()
        .takeIf { it.length == 32 && hexOrNull(it) != null && it.any { c -> c != '0' } }

/** The session key the watch has from now on, out of the nonce it just told someone ([frame]); null: not under [k1]. */
fun liveSession(frame: ByteArray, k1: ByteArray): ByteArray? = runCatching { StockParser().feed(frame, k1) }.getOrNull()
    ?.takeIf { it.first == StockCmd.AUTH_NONCE_REP && it.second.isNotEmpty() }?.let { sessionKey(it.second, k1) }

/** One stock session over the GATT link: auth on fff2 (replies on fff1), the upload on ffe1 (replies on ffe2). */
class StockSession(internal val link: Link, internal val mtu: Int = 180, key: ByteArray? = null) {
    @Volatile internal var key: ByteArray? = key
    private val parser = StockParser()
    internal val inbox = Queue<Pair<Long, ByteArray>>(Queue.UNLIMITED)

    /** Latest `a055`. */
    @Volatile var dials: DialList? = null
        private set

    init {
        link.onNotify { uuid, value ->
            // K frames on fff1 don't open with F5: the parser drops them
            if (uuid.uppercase() in setOf(DataUuid.NOTIFY, OtaUuid.NOTIFY, Uuid.CMD_NOTIFY)) feed(value)
        }
    }

    @Synchronized
    private fun feed(f: ByteArray) {
        val got = try {
            parser.feed(f, key)
        } catch (e: StockFailure.CannotOpen) {
            // recon.md, "Bind popup…": confirming the popup zeroes the authkey and the reply comes under zero
            if (e.cmd == StockCmd.AUTH_MAC && runCatching { StockParser().feed(f, ByteArray(16)) }.getOrNull() != null) {
                inbox.trySend(StockCmd.ZERO_KEY_REPLY to ByteArray(0))
            }
            return
        } catch (_: StockFailure) {
            return
        } ?: return
        // a set's ack is a055 with the single byte 00
        if (got.first == StockCmd.WF_INSTALLED) DialList.of(got.second)?.let { dials = it }
        inbox.trySend(got)
    }

    internal suspend fun send(cmd: Long, payload: ByteArray) {
        val uuid = if (cmd in StockCmd.DATA) DataUuid.WRITE else Uuid.CMD_WRITE
        for (f in stockFrames(cmd, payload, key, mtu)) link.write(uuid, f)
    }

    /**
     * The next command out of `wanted`. `AUTH_FAILED` ends the wait only during auth: on the shared link it also
     * answers Nothing X's frames under the key we replaced, which must not cut an upload short.
     */
    internal suspend fun next(wanted: Set<Long>, timeoutMs: Long = 8000, auth: Boolean = false): Pair<Long, ByteArray> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            val m = (if (left > 0) inbox.next(left) else null)
                ?: throw WireError.Timeout("no " + wanted.joinToString("/") { "%04X".format(it and 0xFFFF) })
            if (auth && m.first == StockCmd.AUTH_FAILED) throw UploadError.AuthFailed
            if (auth && m.first == StockCmd.ZERO_KEY_REPLY) throw UploadError.Rebind
            if (m.first in wanted) return m
        }
    }

    /**
     * A new bind: the watch shows its "Paired" popup, and the authkey Nothing X knows is replaced. As the SDK's
     * host (`link.py` `_bind`): the first `0x8049` only opens the popup, the second is answered; a confirmed popup
     * zeroes the authkey, so that attempt starts over.
     */
    suspend fun pair(secret: ByteArray, attempts: Int = 3): ByteArray {
        for (attempt in 1..attempts) {
            key = null
            inbox.drain()
            val random1 = ByteArray(16).also(SecureRandom()::nextBytes)
            send(StockCmd.AUTH_PAIR_REQ, pairRequest(random1, secret))
            val (_, reply) = next(setOf(StockCmd.AUTH_PAIR_REP), auth = true)
            val k1 = pairKey(random1, reply, secret) ?: throw UploadError.Rejected("watch signature mismatch")
            key = k1
            send(StockCmd.AUTH_NAME, PHONE)
            try {
                try {
                    name(2000)
                } catch (_: WireError.Timeout) {
                    name(8000)
                }
                openSession(k1)
                return k1
            } catch (e: UploadError.Rebind) {
                if (attempt == attempts) throw e
            }
        }
        throw UploadError.Rebind
    }

    private suspend fun name(timeoutMs: Long) {
        send(StockCmd.AUTH_NAME, PHONE)
        next(setOf(StockCmd.AUTH_MAC), timeoutMs, auth = true)
    }

    /** Opens a session with a known authkey: replaces the session key the watch keeps (and saves to NVRAM). */
    suspend fun authenticate(k1: ByteArray) {
        key = k1
        inbox.drain()
        // the first 0x8049 may only open the bind popup, unanswered (recon.md, "Bind popup…"): asked again at once, so
        // that the 0x804D below closes it before anyone confirms it, which would zero the key
        try {
            name(1200)
        } catch (_: WireError.Timeout) {
            name(8000)
        }
        openSession(k1)
    }

    /**
     * Goes on in the session another app has open, under its key ([liveSession]): nobody loses the watch, and nothing
     * pops up. false: the watch has another session by now.
     */
    suspend fun resume(sessionKey: ByteArray): Boolean {
        key = sessionKey
        inbox.drain()
        dials = null
        return try {
            send(StockCmd.WF_LIST, bytes(0))
            next(setOf(StockCmd.WF_INSTALLED), 2500, auth = true)
            true
        } catch (_: WireError.Timeout) {
            false
        } catch (_: UploadError) {
            false
        }
    }

    /**
     * [authenticate], more than once before the key counts as refused. The watch says AUTH_FAILED to whatever it can't
     * decrypt, and on the shared link that is also what Nothing X or Gadgetbridge sends under the session replaced here.
     */
    suspend fun authenticateSurely(k1: ByteArray, tries: Int = 3, pauseMs: Long = 400) {
        for (i in 1..tries) {
            try {
                return authenticate(k1)
            } catch (e: UploadError.AuthFailed) {
                if (i == tries) throw e
                delay(pauseMs)
            }
        }
    }

    /**
     * The dials on the watch. a055 comes with the housekeeping after the time and fwGet the site sends right after
     * auth (ble.ts fetchInfo), not on auth alone; waits up to [timeoutMs] for it. null: the watch didn't say.
     */
    suspend fun installedDials(timeoutMs: Long = 4000): DialList? {
        if (dials == null) {
            val now = System.currentTimeMillis() / 1000
            val tz = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()).toLong() // ms, as tz * 1000
            runCatching { send(StockCmd.TIME, buf { be32(now); be32(tz and 0xFFFF_FFFFL) }) }
            runCatching { send(StockCmd.FW_GET, ByteArray(0)) }
            runCatching { next(setOf(StockCmd.WF_INSTALLED), timeoutMs) }
        }
        // right after a boot the list isn't loaded and the watch reports none; it never really has none
        for (i in 1..5) {
            if (dials?.entries?.isEmpty() != true) break
            delay(1000)
            runCatching { readDials() }
        }
        return dials?.takeIf { it.entries.isNotEmpty() }
    }

    /** Asks for the list again: the watch doesn't send it after an upload or a set. */
    suspend fun readDials(): DialList {
        dials = null
        send(StockCmd.WF_LIST, bytes(0))
        while (true) {
            next(setOf(StockCmd.WF_INSTALLED), 4000)
            dials?.let { return it }
        }
    }

    /**
     * Sets the dial list: the watch keeps the given ids it has, in this order, drops the rest, and shows `ids[active]`.
     * It can't add a face. Reads the list again (the ack says nothing about what matched).
     */
    suspend fun setDials(ids: List<Long>, active: Int) {
        if (dials?.cut == true) throw UploadError.ListCut
        send(StockCmd.WF_LIST, buf { u8(1); u8(active); u8(ids.size); u8(0); ids.forEach { le32(it) } })
        next(setOf(StockCmd.WF_INSTALLED), 4000)
        readDials()
    }

    /**
     * Takes [id] off the watch; the face on screen stays, or the first one if it was that. The watch keeps its last
     * face: that one throws.
     */
    suspend fun removeDial(id: Long) {
        val list = dials
        if (list != null && !list.cut) {
            val kept = list.entries.filter { it != id }
            if (kept.size == list.entries.size) return
            setDials(kept, kept.indexOf(list.active ?: 0L).coerceAtLeast(0))
        } else {
            // the upload's own delete names one id, so the faces past the list stay; refused: the watch doesn't have it
            try { upload(DELETE_FILLER, id, 0) {} } catch (_: UploadError.Rejected) {}
            readDials()
        }
        if (dials?.entries?.contains(id) == true) throw UploadError.Rejected("the watch kept dial $id")
    }

    private suspend fun openSession(k1: ByteArray) {
        send(StockCmd.AUTH_NONCE_REQ, bytes(MARKER))
        val (_, nonce) = next(setOf(StockCmd.AUTH_NONCE_REP), auth = true)
        key = sessionKey(nonce, k1)
        send(StockCmd.AUTH_CONFIRM_REQ, bytes(MARKER))
        next(setOf(StockCmd.AUTH_CONFIRM_REP), auth = true)
    }

    /** One upload attempt: init1, init2, then the watch pulls ranges until it says yes or no. */
    suspend fun upload(bin: ByteArray, old: Long, new: Long, progress: (Int) -> Unit) {
        inbox.drain()
        send(StockCmd.WF_INIT1_REQ, bytes(MARKER))
        val (_, r1) = next(setOf(StockCmd.WF_INIT1_REP))
        if (r1.firstOrNull()?.toInt() != 1) throw UploadError.Rejected("init1 ${r1.hex()}")
        send(StockCmd.WF_INIT2_REQ, uploadInit(old, new, bin.size))
        val (_, r2) = next(setOf(StockCmd.WF_INIT2_REP))
        if (r2.firstOrNull()?.toInt() != 1) throw UploadError.Rejected("init2 ${r2.hex()}")
        while (true) {
            val (cmd, p) = try {
                next(setOf(StockCmd.WF_CHUNK_REQ, StockCmd.WF_FINISH_ACK1), 30_000)
            } catch (_: WireError.Timeout) {
                throw UploadError.Stalled
            }
            if (cmd == StockCmd.WF_FINISH_ACK1) {
                runCatching { send(StockCmd.WF_FINISH_ACK2, bytes(MARKER)) }
                when (p.firstOrNull()?.toInt()) {
                    1 -> { progress(100); return }
                    else -> throw UploadError.Rejected("finish ${p.hex()}")
                }
            }
            if (p.size < 9) throw UploadError.Rejected("short chunk request ${p.hex()}")
            val off = p.be32(0)
            val len = p.be32(4)
            if (off + len > bin.size) throw UploadError.Rejected("chunk out of bounds $off+$len")
            progress(p.u8(8))
            send(StockCmd.WF_CHUNK_WRITE, bin.copyOfRange(off.toInt(), (off + len).toInt()))
        }
    }

    private companion object {
        val PHONE = bytes(MARKER) + "fmc".toByteArray()
    }
}

/**
 * `uploadWatchface`'s slot policy, over the list the watch reported ([StockSession.installedDials]). [slot]: the dial
 * the user picked to replace. Returns the new dial id.
 */
suspend fun installFace(
    s: StockSession, bin: ByteArray, seed: String?, watch3Pro: Boolean, slot: Long? = null, progress: (Int) -> Unit,
): Long {
    val name = faceName(bin)
    if (name == null || bin.size > 32 shl 20) throw UploadError.Rejected("not a watchface")
    val id = dialId(seed ?: name)
    // the watch refuses an id it already has, a replace of itself included: off the list first, then a new one.
    // In a list that is cut the face may be past the end, so it is asked to go either way.
    s.dials?.let { if (it.cut || id in it.entries) s.removeDial(id) }
    val old = slot?.takeIf { it != id } ?: 0L
    if (old == 0L && s.dials?.full(watch3Pro) == true) throw UploadError.NoFreeSlot
    try {
        s.upload(bin, old, id, progress)
    } catch (e: UploadError.Rejected) {
        // the code is the same whatever went wrong: only the list tells whether it was the room
        val dials = s.readDials()
        if (old != 0L && old in dials.entries) throw e
        // ponytail: on a cut list a failed transfer also reads as full, the watch can't be asked
        if (dials.full(watch3Pro) || dials.cut) throw UploadError.NoFreeSlot
        if (old == 0L) throw e
        // the dial to replace is gone since the list was read, and there is room
        s.upload(bin, 0, id, progress)
    }
    return id
}
