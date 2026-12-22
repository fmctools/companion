package tools.fmc.companion

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.TimeZone
import tools.fmc.companion.wire.Cmd
import tools.fmc.companion.wire.KSession
import tools.fmc.companion.wire.Status
import tools.fmc.companion.wire.WireError
import kotlinx.coroutines.withTimeoutOrNull
import tools.fmc.companion.wire.CardSchedule
import tools.fmc.companion.wire.FigosCaller
import tools.fmc.companion.wire.FigosClock
import tools.fmc.companion.wire.InstallError
import tools.fmc.companion.wire.Method
import tools.fmc.companion.wire.LOADER_SLOT
import tools.fmc.companion.wire.PushKind
import tools.fmc.companion.wire.SHELL_SLOT
import tools.fmc.companion.wire.figosChanged
import tools.fmc.companion.wire.figosFind
import tools.fmc.companion.wire.figosTime
import tools.fmc.companion.wire.WEATHER_PACKAGE
import tools.fmc.companion.wire.canPushColumns
import tools.fmc.companion.wire.weatherCardSlot
import tools.fmc.companion.wire.PushResult
import tools.fmc.companion.wire.RefreshJob
import tools.fmc.companion.wire.Stub
import tools.fmc.companion.wire.appSlots
import tools.fmc.companion.wire.canPush
import tools.fmc.companion.wire.installed
import tools.fmc.companion.wire.isFigos
import tools.fmc.companion.wire.push
import tools.fmc.companion.wire.stubInfo
import tools.fmc.companion.wire.RpcError
import tools.fmc.companion.wire.RPC_CHANGED
import tools.fmc.companion.wire.RpcStatus
import tools.fmc.companion.wire.answer
import tools.fmc.companion.wire.runJob
import tools.fmc.companion.wire.bytes
import tools.fmc.companion.wire.parseFigosFind
import tools.fmc.companion.wire.parseHeader
import tools.fmc.companion.wire.parseRequest
import tools.fmc.companion.wire.u8

// Holds the link and answers the miniapps' requests (docs/miniapp-rpc.md) while it runs: a foreground service of
// type connectedDevice, plus location once that is allowed (Android gives an FGS location only by its type).
// One request at a time, in order. A dropped link or a dead session: a new one 30 s later.

class RpcService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channel(this, "service", getString(R.string.channel_service), NotificationManager.IMPORTANCE_LOW)
        val n = NotificationCompat.Builder(this, "service")
            .setSmallIcon(R.drawable.ic_watch)
            .setContentTitle(getString(R.string.service_title))
            .setContentText(getString(R.string.service_text))
            .setContentIntent(appsIntent(this))
            .setOngoing(true)
            .build()
        val location = if (granted(this, Manifest.permission.ACCESS_COARSE_LOCATION)) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        try {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or location)
        } catch (e: Exception) {
            // no Bluetooth permission, or started from the background where Android forbids it
            Log.w(TAG, "can't run in the foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (job == null) job = scope.launch { run() }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun run() {
        val store = SecureStore(this)
        val phone = PhoneServices(this, Grants(this))
        while (scope.isActive) {
            val link = BleLink(this)
            try {
                link.connect()
                val account = "k-${link.watchId}"
                val session = kLock.withLock {
                    try {
                        KSession.open(link, store[account] ?: throw WireError.Timeout("no cached K")).first
                    } catch (e: WireError) {
                        // K changes with a factory reset: read it again
                        KSession.open(link).also { store[account] = it.second }.first
                    }
                }
                // the watch is back (a restart, a reconnect): the Watch tab and Firmware page read it again
                WatchLink.back.tryEmit(Unit)
                val figos = kLock.withLock { runsFigos(session) }
                live = session
                Log.i(TAG, "listening")
                DevLog.log(this, if (figos) "listening (figOS)" else "listening")
                listen(session, phone, figos)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "link: ${e.message}")
                DevLog.log(this, "link: ${e.message}")
            } finally {
                live = null
                link.disconnect()
            }
            delay(30_000)
        }
    }

    /** false when the watch doesn't answer, as on stock firmware. */
    private suspend fun runsFigos(s: KSession) = try { isFigos(s) } catch (_: WireError.Timeout) { false }

    private suspend fun listen(s: KSession, phone: PhoneServices, figos: Boolean) {
        // slot → package. ponytail: read once per session (INFO drops an install in progress, so not per request);
        // an app installed into a used slot while this runs keeps the old name until the next reconnect.
        val names = mutableMapOf<Int, String>()
        val push = PushTarget()
        val card = CardSchedule()
        val caller = FigosCaller() // figOS's apps have no slots
        val clock = FigosClock()
        while (true) {
            if (!figos) { // figOS takes no PUSH: nothing to refresh
                runDueJobs(s, phone, push)
                refreshWeatherCard(s, phone, push, card)
            } else {
                tellTime(s, clock)
            }
            val (slot, m) = try {
                s.recvFrom(60_000)
            } catch (_: WireError.Timeout) {
                kLock.withLock { s.ping() } // registers again (a rebooted watch forgets us) and throws on a dead link
                continue
            }
            val find = if (slot == SHELL_SLOT) parseFigosFind(m) else null
            if (find != null) {
                ring(s, find)
                continue
            }
            val named = caller.packageOf(m)
            if (parseRequest(m) == null) continue
            val pkg = if (slot == SHELL_SLOT) named ?: continue else names[slot] ?: kLock.withLock { packageIn(s, slot) }?.also { names[slot] = it } ?: continue
            // empty: a part of http.request or a chunk of audio.transcribe before the last
            // finish of audio.transcribe uploads to Groq or runs SpeechRecognizer: up to 25 s, so it gets 30 s of budget
            val budget = if (m.size > 4 && m.u8(4) == Method.AUDIO) 30_000L else 7000L
            val replies = answer(pkg, m, phone, budget)?.takeIf { it.isNotEmpty() } ?: continue
            val line = DevLog.request(pkg, m, replies)
            try {
                kLock.withLock { for (r in replies) s.send(r) }
                DevLog.log(this, "$line, ${replies.size} msg")
            } catch (e: WireError) {
                Log.w(TAG, "reply to $pkg: ${e.message}") // the app closed meanwhile
                DevLog.log(this, "$line, send failed: ${e.message}")
            }
        }
    }

    /** figOS's find-phone tile (docs/miniapp-rpc.md, "Find my phone"). It asks nobody: the owner taps it on the watch. */
    private suspend fun ring(s: KSession, on: Boolean) {
        val rings = findPhone(this, on)
        if (!on) return DevLog.log(this, "find phone: stopped")
        try {
            kLock.withLock { s.send(figosFind(rings)) }
            DevLog.log(this, "find phone: ${if (rings) "rings" else "notifications are off"}")
        } catch (e: WireError) {
            DevLog.log(this, "find phone: answer not sent: ${e.message}")
        }
    }

    /** The phone's time and zone to figOS (docs/miniapp-rpc.md, "The time"). An older figOS drops it. */
    private suspend fun tellTime(s: KSession, clock: FigosClock) {
        fun now() = System.currentTimeMillis()
        val offset = TimeZone.getDefault().getOffset(now()) / 1000
        if (!clock.due(now(), offset)) return
        try {
            kLock.withLock {
                if (WatchLink.busy) return // an install: the next pass
                s.send(figosTime(now(), offset))
            }
            clock.settle(true, now(), offset)
            DevLog.log(this, "told figOS the time")
        } catch (e: WireError) {
            clock.settle(false, now(), offset)
            DevLog.log(this, "time not sent: ${e.message}")
        }
    }

    /** The watch apps' background jobs that are due, while the link is up (checked at least once a minute). */
    private suspend fun runDueJobs(s: KSession, phone: PhoneServices, push: PushTarget) {
        val jobs = Jobs(this)
        val now = System.currentTimeMillis()
        for ((pkg, list) in jobs.all()) for (j in list.filter { it.due(now) }) {
            jobs.ran(pkg, j.id, now) // first: a failing job waits its interval, not the next loop
            val records = try {
                withTimeoutOrNull(10_000) { runJob(pkg, j, phone) } ?: throw RpcError(RpcStatus.UNAVAILABLE)
            } catch (e: RpcError) {
                DevLog.log(this, "$pkg job ${j.id}: status ${e.status}")
                continue
            } catch (e: Exception) {
                DevLog.log(this, "$pkg job ${j.id}: ${e.message}")
                continue
            }
            kLock.withLock { deliverJob(s, pkg, j, records, push, now) }
        }
    }

    /** The stub and the apps' slots, read once per session for PUSH. */
    private class PushTarget {
        private var stub: Stub? = null
        private var apps: Map<Int, String>? = null

        suspend fun stub(s: KSession) = stub ?: stubInfo(s).also { stub = it }

        suspend fun apps(s: KSession) = apps ?: installed(s, stub(s).let { appSlots(it.version, it.model) }).filterKeys { it != LOADER_SLOT }
            .mapValues { it.value.name }.also { apps = it }

        /** Moved or removed: read the slots again next time. */
        fun forgetApps() {
            apps = null
        }
    }

    /** Writes a job's records to the app's widget card or start blob (PUSH, stub 8, cmf-watch-sdk docs/widget-push.md). */
    private suspend fun deliverJob(s: KSession, pkg: String, job: RefreshJob, records: List<ByteArray>, t: PushTarget, now: Long) {
        val line = "$pkg job ${job.id}"
        val data = job.pushData(records) ?: return DevLog.log(this, "$line: nothing to push (${records.size} records)")
        val stub = t.stub(s).version
        if (!canPush(stub)) return DevLog.log(this, "$line: stub $stub takes no PUSH (8+)")
        val slot = t.apps(s).entries.firstOrNull { it.value == pkg }?.key ?: return DevLog.log(this, "$line: not on the watch")
        when (val r = push(s, slot, job.target, data)) {
            PushResult.Ok -> DevLog.log(this, "$line: pushed to slot $slot")
            // due again once the watch takes a write for this slot
            is PushResult.Later -> Jobs(this).ran(pkg, job.id, now + r.ms - job.minutes * 60_000L)
            is PushResult.Refused -> {
                if (r.status == Status.NO_APP.code) t.forgetApps()
                DevLog.log(this, "$line: push refused (${r.status})")
            }
        }
    }

    /**
     * Weather's widget card (docs/miniapp-rpc.md, "Weather's card"): on connect and when the hour changes, seen at most
     * a minute late. No prompt and no location fix; nothing at all goes to the watch without the grant, and the slots
     * are read once per session (INFO drops an install another host has open).
     */
    private suspend fun refreshWeatherCard(s: KSession, phone: PhoneServices, t: PushTarget, card: CardSchedule) {
        val clock = ZonedDateTime.now()
        val hour = clock.truncatedTo(ChronoUnit.HOURS).toInstant().toEpochMilli()
        fun granted() = phone.grants(WEATHER_PACKAGE)["weather"] == true && phone.osAllows("weather")
        if (!card.due(hour, clock.toInstant().toEpochMilli()) || WatchLink.busy || !granted()) return
        try {
            val slot = kLock.withLock {
                if (WatchLink.busy) return
                val stub = t.stub(s)
                if (!canPushColumns(stub.version)) return
                weatherCardSlot(stub.version, stub.model, t.apps(s), true) ?: return
            }
            val data = withTimeoutOrNull(10_000) { phone.weatherCardRecord() }
            if (data == null) {
                card.settle(null, null, hour, System.currentTimeMillis())
                return DevLog.log(this, "weather card: no forecast")
            }
            if (card.unchanged(data, hour)) return
            val result = kLock.withLock {
                // the fetch took a while: an install may have begun, the grant may be gone
                currentCoroutineContext().ensureActive()
                if (WatchLink.busy || !granted()) return
                push(s, slot, PushKind.WIDGET, data)
            }
            card.settle(result, data, hour, System.currentTimeMillis())
            if (result is PushResult.Refused && result.status == Status.NO_APP.code) t.forgetApps()
            DevLog.log(this, "weather card to slot $slot: $result")
        } catch (e: WireError) {
            card.settle(null, null, hour, System.currentTimeMillis())
            DevLog.log(this, "weather card: ${e.message}")
        } catch (e: InstallError) { // the slots couldn't be read
            card.settle(null, null, hour, System.currentTimeMillis())
            DevLog.log(this, "weather card: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "rpc"

        fun start(context: Context) {
            if (!granted(context, Manifest.permission.BLUETOOTH_CONNECT)) return
            runCatching { ContextCompat.startForegroundService(context, Intent(context, RpcService::class.java)) }
        }

        /** The session of the running service. */
        @Volatile private var live: KSession? = null
        private val telling = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private var told: Job? = null

        /** Tells the watch app `pkg`, if it's the one on the screen, that its settings changed on the phone: once for
         *  the several calls of one Save. Otherwise nothing: an app reads its settings when it starts. */
        @Synchronized fun changed(context: Context, pkg: String) {
            told?.cancel()
            told = telling.launch {
                delay(500)
                val s = live ?: return@launch
                try {
                    kLock.withLock {
                        if (WatchLink.busy) return@launch
                        val (slot, flags) = s.ping()
                        // bit 0 takes messages, bit 1 paused: `send` would wait for it with the lock held
                        val figos = slot == SHELL_SLOT
                        if (flags and 3 != 1 || !figos && packageIn(s, slot) != pkg) return@launch
                        s.send(if (figos) figosChanged(pkg) else RPC_CHANGED)
                    }
                    DevLog.log(context, "$pkg: told its settings changed")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) { // the link dropped: the app reads its settings when it starts
                    DevLog.log(context, "$pkg: settings changed, not told: ${e.message}")
                }
            }
        }

        private suspend fun packageIn(s: KSession, slot: Int): String? {
            val r = s.call(Cmd.INFO, bytes(slot), 4000)
            return if (r.isNotEmpty() && r.u8(0) == Status.OK.code) parseHeader(r.copyOfRange(1, r.size))?.name else null
        }

        fun stop(context: Context) = context.stopService(Intent(context, RpcService::class.java))
    }
}

fun granted(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
