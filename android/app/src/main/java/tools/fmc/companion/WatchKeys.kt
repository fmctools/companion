package tools.fmc.companion

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import tools.fmc.companion.wire.Cmd
import tools.fmc.companion.wire.be16
import tools.fmc.companion.wire.hex
import tools.fmc.companion.wire.hexOrNull
import tools.fmc.companion.wire.liveSession

/**
 * What the watch says about its keys, to whoever is on the phone's one link with it. Another app that opens a session
 * with the key this app has too (Gadgetbridge) tells this app the session that way: it is kept, so that a face can be
 * changed inside it instead of taking the watch away. The Developer page's log says what happened, never a key.
 */
object WatchKeys {
    /** What the user has to do in the other app now, if anything. */
    var notice by mutableStateOf<Int?>(null)

    @Volatile private var pairedAt = 0L
    @Volatile private var channelAt = 0L
    @Volatile private var last = 0 to 0L
    private var refusals = 0

    /** A frame of ours on its way out. */
    fun sent(frame: ByteArray) {
        when (command(frame) ?: return) {
            0x8047 -> pairedAt = SystemClock.elapsedRealtime()
            in Cmd.INFO..Cmd.INFO + 7 -> channelAt = SystemClock.elapsedRealtime()
        }
    }

    @Synchronized
    fun heard(context: Context, watch: String, frame: ByteArray) {
        val cmd = command(frame) ?: return
        if (cmd != PAIRED && cmd != NONCE && cmd != REFUSED) return
        val now = SystemClock.elapsedRealtime()
        // each of this app's links hears it
        val again = last.first == cmd && now - last.second < 300
        last = cmd to now
        if (cmd == NONCE) {
            val store = SecureStore(context)
            val session = store["stock-$watch"]?.let(::hexOrNull)?.let { liveSession(frame, it) }
            store["session-$watch"] = session?.hex()
            if (!again) DevLog.log(context, "keys: a session was opened, ${if (session != null) "with our key" else if (now - pairedAt < 15_000) "with our new key" else "with a key we don't have"}")
        }
        if (again) return
        if (cmd == PAIRED) DevLog.log(context, "keys: ${if (now - pairedAt < 15_000) "we" else "ANOTHER APP"} paired with the watch, its key is new")
        if (cmd == REFUSED && refusals++ < 20) DevLog.log(context, "keys: the watch refused a frame, ${now - channelAt} ms after our last one on K")
    }

    /** The command of a system frame, which goes in the clear. */
    private fun command(f: ByteArray) = if (f.size >= 11 && f[0] == 0xF5.toByte() && f.be16(3) == 0xFFFF) f.be16(9) else null

    private const val PAIRED = 0x0048
    private const val NONCE = 0x004C
    private const val REFUSED = 0xA061
}

/** Asks for a key when the watch takes none this app has: over whatever page is open, one question at a time. */
object KeyAsk {
    sealed interface Answer {
        class Entered(val key: String) : Answer
        data object NewKey : Answer
    }

    /** [refused]: there was a key, and the watch didn't take it. */
    class Question(val refused: Boolean, val answer: CompletableDeferred<Answer?> = CompletableDeferred())

    var open by mutableStateOf<Question?>(null)
        private set

    suspend fun ask(refused: Boolean): Answer? {
        open?.answer?.complete(null)
        val q = Question(refused)
        open = q
        return try { q.answer.await() } finally { if (open === q) open = null }
    }
}
