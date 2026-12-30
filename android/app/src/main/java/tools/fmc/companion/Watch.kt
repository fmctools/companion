package tools.fmc.companion

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import tools.fmc.companion.wire.DialList
import tools.fmc.companion.wire.FaceRefusal
import tools.fmc.companion.wire.FaceVerdict
import tools.fmc.companion.wire.Fitted
import tools.fmc.companion.wire.KSession
import tools.fmc.companion.wire.LoaderState
import tools.fmc.companion.wire.MAX_IMAGE_SIDE
import tools.fmc.companion.wire.PackageHeader
import tools.fmc.companion.wire.SCREEN_BUDGET
import tools.fmc.companion.wire.StockSession
import tools.fmc.companion.wire.Stub
import tools.fmc.companion.wire.UploadError
import tools.fmc.companion.wire.WireError
import tools.fmc.companion.wire.checkFace
import tools.fmc.companion.wire.Bind
import tools.fmc.companion.wire.dialCapacity
import tools.fmc.companion.wire.dialId
import tools.fmc.companion.wire.fitForWatch
import tools.fmc.companion.wire.hex
import tools.fmc.companion.wire.hexOrNull
import tools.fmc.companion.wire.installFace
import tools.fmc.companion.wire.isWatch3Pro
import tools.fmc.companion.wire.readLoader
import tools.fmc.companion.wire.FigosError
import tools.fmc.companion.wire.figosFaces
import tools.fmc.companion.wire.figosList
import tools.fmc.companion.wire.watchDevice
import tools.fmc.companion.wire.watchCompat
import tools.fmc.companion.wire.stubVersion
import tools.fmc.companion.wire.PRO2_TESTED_BYTES
import tools.fmc.companion.wire.PRO2_FACES_STUB

// What the app does with the watch, as ios/App WatchModel.swift and FaceInstall.swift.

/**
 * Is the App Loader on the watch? Read only: K from the shell, then INFO (fmc_frontend ble.ts readWp2). null = stock
 * firmware (or a stub from before 2026-11-13, which has no K). On the watch: `AT GETSECRET` and INFO, nothing else.
 */
/** The store's `device` of the last watch read, by its advertised name: it picks the records the Firmware tab offers. */
@Volatile var lastWatchDevice = "watch_pro_2"

suspend fun readWatch(context: Context, store: SecureStore): LoaderState? {
    val link = BleLink(context)
    try {
        return withTimeout(30_000) {
            link.connect()
            AppOrder.watch(context, link.watchId)
            lastWatchDevice = watchDevice(link.watchName)
            kLock.withLock {
                val account = "k-${link.watchId}"
                val cached = store[account]
                val (session, secret) = KSession.open(link, cached, register = false)
                store[account] = secret
                readLoader(session)?.let { return@withTimeout withFigosApps(session, it.copy(watchId = link.watchId)) }
                // K changes with a factory reset: a cached one that gets no answer is read again once, and only asked
                // again when it really changed (FMC Systems' review of the iOS app: no second 2.5 s on stock watches)
                if (cached == null) return@withTimeout null
                val (fresh, newSecret) = KSession.open(link, register = false)
                if (newSecret == cached) return@withTimeout null
                store[account] = newSecret
                readLoader(fresh)?.let { withFigosApps(fresh, it.copy(watchId = link.watchId)) }
            }
        }
    } finally {
        link.disconnect()
    }
}

/**
 * On figOS, its `app list` over the console: a PING first, so the stub sends this host the answers. The state as it
 * is (figosApps null) when figOS doesn't answer.
 */
private suspend fun withFigosApps(session: KSession, state: LoaderState): LoaderState {
    if (!state.figos) return state
    return try {
        session.ping()
        val apps = state.copy(figosApps = figosList(session))
        // an older figOS answers `faces` with an error: its apps still show
        try { apps.copy(figosFaces = figosFaces(session)) } catch (_: FigosError) { apps } catch (_: WireError.Timeout) { apps }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        state
    }
}

class FaceInstallError(message: String) : Exception(message)

/** The watch didn't answer a stock session: it talks to one app at a time there. The key is as good as before. */
class SilentWatch : Exception(str(R.string.watch_silent))

fun refusalText(why: FaceRefusal) = when (why) {
    FaceRefusal.AodWithoutPreview ->
        str(R.string.refusal_aod)
    is FaceRefusal.ImageTooBig ->
        str(R.string.refusal_image_too_big, why.w, why.h, MAX_IMAGE_SIDE)
    is FaceRefusal.ScreenOverBudget ->
        str(if (why.aod) R.string.refusal_over_budget_aod else R.string.refusal_over_budget_main, mb(why.bytes), mb(SCREEN_BUDGET))
    FaceRefusal.Unmeasurable -> str(R.string.refusal_unmeasurable)
    is FaceRefusal.UnknownWidget -> str(R.string.refusal_unknown_widget, why.type)
    is FaceRefusal.Pro3Widget -> str(R.string.refusal_pro3_widget, why.type, PRO2_FACES_STUB.toInt())
    is FaceRefusal.Pro2A8 -> why.heavyBytes?.let { str(R.string.refusal_pro2_a8_heavy, mb(it), mb(PRO2_TESTED_BYTES, 2)) }
        ?: str(R.string.refusal_pro2_a8)
    is FaceRefusal.Pro2Etc2 -> str(R.string.refusal_pro2_etc2, mb(why.bytes), mb(PRO2_TESTED_BYTES, 2))
    else -> str(R.string.refusal_not_face)
}

/** The site's `toFixed(1)` of megabytes, in the user's locale. */
private fun mb(bytes: Int, digits: Int = 1) = "%.${digits}f".format(bytes / 1e6)

/**
 * [fitForWatch] for the watch on the line, then the gate again with its model (ble.model.ts flashFx): a Watch 3 Pro
 * gets its heaviest images as ETC2, or a refusal for a screen that still doesn't fit. Seconds on a heavy face: off
 * the main thread. Then [watchCompat]: widgets and formats this watch's firmware can't take, asking a Watch Pro 2
 * for its stub over K only when the answer depends on it.
 */
suspend fun fitFace(bin: ByteArray, link: BleLink, store: SecureStore): Fitted = withContext(Dispatchers.Default) {
    val w3 = isWatch3Pro(link.watchName)
    val fitted = fitForWatch(bin, w3)
    val verdict = checkFace(fitted.bin, w3)
    if (verdict is FaceVerdict.Refuse) throw FaceInstallError(refusalText(verdict.why))
    watchCompat(fitted.bin, watchDevice(link.watchName)) { stubOn(link, store) }
        ?.let { throw FaceInstallError(refusalText(it)) }
    fitted
}

/** The stub's release over K on [link]; null when it doesn't answer, as on stock firmware. */
private suspend fun stubOn(link: BleLink, store: SecureStore): Long? = runCatching {
    kLock.withLock {
        val account = "k-${link.watchId}"
        val (session, secret) = KSession.open(link, store[account], register = false)
        store[account] = secret
        stubVersion(session)
    }
}.getOrNull()

/** The file and the gate's verdict: nothing goes to the watch before the user has seen it. */
suspend fun fetchFace(face: Watchface): Pair<ByteArray, FaceVerdict> {
    val url = face.binURL ?: throw FaceInstallError(str(R.string.face_no_file))
    val bin = download(url)
    val verdict = checkFace(bin)
    if (verdict is FaceVerdict.Refuse) throw FaceInstallError(refusalText(verdict.why))
    return bin to verdict
}

/**
 * A watchface onto the watch the way fmc.tools does it through Chrome's Web Bluetooth (ble.ts connect, pair,
 * authenticate, uploadWatchface). The stock session can't share the watch with Nothing X, so the user closes
 * Nothing X first, and may have to add the watch to it again afterwards (fmc issue #27); the UI says so first.
 */
/** A dial on the watch. [index]: its place in the watch's own carousel, the only handle on a dial nobody named. */
/**
 * The watch only reports ids: faces this app installed keep their name and preview, stock ones are named from
 * fmc.tools' stock-dials.json, Nothing X gallery ones have nothing to go on.
 */
data class DialSlot(val id: Long, val index: Int, val name: String?, val preview: String? = null) {
    val label get() = name ?: str(R.string.face_slot, index + 1)
}

/** fmc_frontend modules/device/lib/stock-dials.json (assets): id → name of the factory and Nothing gallery faces. */
private var stock: Map<Long, String>? = null

fun stockDials(context: Context): Map<Long, String> = stock ?: runCatching {
    val j = org.json.JSONObject(context.assets.open("stock-dials.json").bufferedReader().readText())
    j.keys().asSequence().associate { it.toLong() to j.getJSONObject(it).getString("name") }
}.getOrDefault(emptyMap()).also { stock = it }

private fun slot(context: Context, prefs: android.content.SharedPreferences, id: Long, i: Int) =
    DialSlot(id, i, prefs.getString("name-$id", null) ?: stockDials(context)[id], prefs.getString("preview-$id", null))

/** The watch's faces as the last install from this app saw them. */
class FacesOnWatch(
    val faces: List<DialSlot>,
    /** epoch ms, 0 = never */
    val at: Long,
    /** "5 of 6", the photo face not counted; null when the watch's list may be cut */
    val count: String?,
    val header: String,
    /** Every entry of the last a055, the photo face included. */
    val all: List<Long>,
) {
    /** The face on screen: a055 byte 1 indexes the full list (cmf-watch-sdk docs/recon.md, "Stock watch faces"). */
    val active get() = header.split(" ").getOrNull(1)?.toIntOrNull(16)?.let { all.getOrNull(it) }
}

fun facesOnWatch(context: Context): FacesOnWatch {
    val prefs = context.getSharedPreferences("dials", Context.MODE_PRIVATE)
    val ids = prefs.getString("faces-on-watch", "")!!.split(",").mapNotNull { it.toLongOrNull() }
    return FacesOnWatch(
        ids.mapIndexed { i, d -> slot(context, prefs, d, i) },
        prefs.getLong("faces-on-watch-date", 0),
        prefs.getString("faces-on-watch-room", null)?.split(",")?.let { (n, c) -> "$n of $c" },
        prefs.getString("faces-on-watch-header", "")!!,
        prefs.getString("faces-on-watch-all", "")!!.split(",").mapNotNull { it.toLongOrNull() },
    )
}

/** The watch takes no key this app has, and the user gave none. */
class KeyRefused(val had: Boolean) : Exception(str(R.string.key_refused))

/**
 * A stock session, then [body]. It goes on in the session Nothing X or Gadgetbridge has open when this app knows it
 * ([WatchKeys]) and [share] allows, so they keep the watch; else it opens its own with the saved authkey, and they have
 * to connect again. The key itself changes only on the user's word ([bind]). [before] sees the link before anything is
 * sent: it can still refuse.
 */
internal suspend fun <T> withStockSession(
    context: Context, store: SecureStore, bind: Bind = Bind.ASK, share: Boolean = true, before: suspend (BleLink) -> Unit = {},
    body: suspend (StockSession, BleLink) -> T,
): T {
    var may = bind
    while (true) {
        var watch: String? = null
        try {
            return stockSession(context, store, may, share, { watch = it.watchId; before(it) }, body)
        } catch (e: KeyRefused) {
            if (may != Bind.ASK) throw e
            when (val a = KeyAsk.ask(e.had)) {
                null -> throw e
                is KeyAsk.Answer.Entered -> store["stock-$watch"] = a.key // refused as well: asked again
                KeyAsk.Answer.NewKey -> may = Bind.YES
            }
        }
    }
}

private suspend fun <T> stockSession(
    context: Context, store: SecureStore, bind: Bind, share: Boolean, before: suspend (BleLink) -> Unit,
    body: suspend (StockSession, BleLink) -> T,
): T {
    val link = BleLink(context)
    WatchLink.using.incrementAndGet()
    try {
        withTimeout(30_000) { link.connect(scan = true) }
        before(link)
        val watch = link.watchId
        val session = StockSession(link)
        val saved = store["stock-$watch"]?.let(::hexOrNull)
        val live = store["session-$watch"]?.let(::hexOrNull)
        if (share && saved != null && live != null && session.resume(live)) {
            DevLog.log(context, "stock session: shared, nobody lost the watch")
            WatchKeys.notice = null
            return body(session, link)
        }
        try {
            if (saved == null) throw UploadError.AuthFailed
            session.authenticateSurely(saved)
            store["session-$watch"] = session.key?.hex()
            DevLog.log(context, "stock session: our own, same key")
            WatchKeys.notice = R.string.key_same_reconnect
        } catch (e: Exception) {
            if (!bind.after(e)) {
                DevLog.log(context, "stock session: ${if (saved == null) "no key" else e.toString()}")
                throw when (e) {
                    is WireError.Timeout -> SilentWatch()
                    is UploadError.AuthFailed, is UploadError.Rebind -> KeyRefused(saved != null)
                    else -> e
                }
            }
            // the user said yes to a new key
            var secret = store["k-$watch"]
            if (secret == null) {
                secret = KSession.open(link, register = false).second
                store["k-$watch"] = secret
            }
            val k1 = session.pair(hexOrNull(secret) ?: ByteArray(0))
            store["stock-$watch"] = k1.hex()
            store["session-$watch"] = session.key?.hex()
            DevLog.log(context, "stock session: a new key, as the user asked")
            WatchKeys.notice = R.string.key_new_reconnect
        }
        return body(session, link)
    } finally {
        WatchLink.using.decrementAndGet()
        link.disconnect()
    }
}

/** What the Watch tab shows and [knownFull] goes by. null: the watch didn't say, the last read stays. */
private fun remember(context: Context, dials: DialList?, watch3Pro: Boolean) {
    if (dials == null) return
    val header = dials.header.joinToString(" ") { "%02x".format(it) }
    Log.i("dials", "a055 header $header, ${dials.entries.size} listed")
    context.getSharedPreferences("dials", Context.MODE_PRIVATE).edit()
        .putString("faces-on-watch", dials.faces.joinToString(","))
        .putString("faces-on-watch-all", dials.entries.joinToString(","))
        .putLong("faces-on-watch-date", System.currentTimeMillis())
        // no count for a list that may be cut
        .putString("faces-on-watch-room", if (dials.cut) null else "${dials.faces.size},${dialCapacity(watch3Pro)}")
        .putString("faces-on-watch-header", header)
        .apply()
}

/** Whether the app has an authkey of a watch: without one there is no stock session to open. */
fun hasStockKey(store: SecureStore) = store.names().any { it.startsWith("stock-") }

/**
 * Reads the dials off the watch for the Watch tab. [bind]: when the saved key is missing or refused, bind (a popup on
 * the watch, and Nothing X loses the watch, like an install); else that throws [KeyRefused].
 */
suspend fun readFacesOnWatch(context: Context, store: SecureStore, bind: Bind) = withStockSession(context, store, bind) { session, link ->
    remember(context, session.installedDials(), isWatch3Pro(link.watchName))
}

/**
 * The watch's authkey as Gadgetbridge takes it, 32 hex digits: the saved one if the watch still takes it, else throws
 * [KeyRefused] or [SilentWatch], or as [bind] allows makes a new one (see [readFacesOnWatch]).
 */
suspend fun readAuthKey(context: Context, store: SecureStore, bind: Bind): String = withStockSession(context, store, bind) { _, link ->
    store["stock-${link.watchId}"] ?: throw UploadError.AuthFailed
}

/** Shows [id] on the watch. */
suspend fun activateFace(context: Context, store: SecureStore, id: Long) = editFaces(context, store) { session, dials ->
    dials.entries.indexOf(id).takeIf { it >= 0 }?.let { session.setDials(dials.entries, it) }
}

/**
 * Takes [id] off the watch; the face on screen stays, or the first one if it was that. A downloaded face's file goes at
 * the watch's next boot or upload; built-in faces stay on it, unlisted.
 */
suspend fun deleteFace(context: Context, store: SecureStore, id: Long) =
    editFaces(context, store) { session, _ -> session.removeDial(id) }

/** Reads the list, makes the change, saves what the watch reports after it. */
private suspend fun editFaces(context: Context, store: SecureStore, change: suspend (StockSession, DialList) -> Unit) =
    withStockSession(context, store) { session, link ->
        val dials = session.installedDials() ?: throw WireError.Timeout("no a055")
        try {
            change(session, dials)
        } catch (_: UploadError.ListCut) {
            throw FaceInstallError(str(R.string.face_list_cut))
        } catch (_: UploadError.Rejected) {
            throw FaceInstallError(str(R.string.face_not_accepted))
        }
        remember(context, session.dials, isWatch3Pro(link.watchName))
    }

/**
 * The dials to pick from before connecting: the watch was full when last read and this face isn't on it. null: room,
 * or never read; the install finds out on the watch.
 */
fun knownFull(context: Context, seed: String): List<DialSlot>? {
    val on = facesOnWatch(context)
    val (count, capacity) = context.getSharedPreferences("dials", Context.MODE_PRIVATE).getString("faces-on-watch-room", null)
        ?.split(",")?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 } ?: return null
    return if (count >= capacity && on.faces.none { it.id == dialId(seed) }) on.faces else null
}

/**
 * Uploads [file], fitted to the watch first ([fitFace]). [preset]: the dial to replace, picked before connecting
 * ([knownFull]); [pick]: the watch is full and nothing was picked yet, which dial goes; null cancels the install.
 * Returns how many images were compressed to fit the watch's memory.
 */
suspend fun installFaceOnWatch(
    context: Context, store: SecureStore, file: ByteArray, seed: String, name: String,
    pick: suspend (List<DialSlot>) -> Long?, preset: Long? = null, progress: (Int) -> Unit,
): Int {
    var fitted = Fitted(file, 0)
    withStockSession(context, store, before = { fitted = fitFace(file, it, store) }) { session, link ->
        val w3 = isWatch3Pro(link.watchName)
        val prefs = context.getSharedPreferences("dials", Context.MODE_PRIVATE)
        val dials = session.installedDials()
        // which dial to replace (ble.ts NoFreeSlotError, slot-dialog.svelte)
        suspend fun ask() = pick(session.dials?.faces.orEmpty().mapIndexed { i, id -> slot(context, prefs, id, i) })
            ?: throw CancellationException("no dial picked")
        // full and not a re-install of this face: ask before sending anything. A pick made from the last read stands
        // only while the watch is still full and has that dial
        var slot = if (dials != null && dials.full(w3) && dialId(seed) !in dials.entries)
            preset?.takeIf { it in dials.faces } ?: ask() else null
        suspend fun send() = installFace(session, fitted.bin, seed, w3, slot, progress)
        try {
            val id = try {
                send()
            } catch (e: UploadError.NoFreeSlot) {
                if (slot != null) throw e
                // the list was missing, or too long to tell: the watch had to say it
                slot = ask()
                send()
            }
            prefs.edit().putString("name-$id", name).apply()
        } catch (e: UploadError.NoFreeSlot) {
            throw FaceInstallError(str(R.string.watch_full_error))
        } catch (e: UploadError.Rejected) {
            throw FaceInstallError(str(R.string.face_not_accepted))
        } finally {
            // on a failure too: a face may have gone before it
            withContext(NonCancellable) {
                remember(context, runCatching { session.readDials() }.getOrNull(), w3)
            }
        }
    }
    return fitted.compressed
}

/** One K exchange at a time across the app's sessions (a reply carries no request id), as iOS's KLock. */
val kLock = Mutex()

object WatchLink {
    /** Installs, stock sessions (faces, OTA) and the wait for a flashed watch under way: Weather's card keeps out.
     *  A count, since stopping RpcService takes a moment and the UI can start it again meanwhile. */
    val using = java.util.concurrent.atomic.AtomicInteger()
    val busy get() = using.get() > 0

    /** The services' link has the watch again after a drop; AppModel reads it again (debounced). */
    val back = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
}
