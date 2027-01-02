package tools.fmc.companion

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import org.json.JSONArray
import tools.fmc.companion.wire.RefreshJob
import tools.fmc.companion.wire.savedHosts
import tools.fmc.companion.wire.savedMerge

// Who may call which miniapp service (docs/miniapp-rpc.md, "Permissions"). Keyed by the package name in the slot's
// header. SharedPreferences "grants": "g|pkg|cap" = allowed, "p|pkg|cap" = asked at (ms, pending until answered),
// "show|pkg" = text on the watch. The headers the user set per (pkg, host) are secrets: SecureStore "h|pkg|host".

enum class TranscribePriority { SYSTEM_FIRST, HOSTED_FIRST }

class Grants(context: Context) {
    val prefs = context.getSharedPreferences("grants", Context.MODE_PRIVATE)!!
    private val secure = SecureStore(context)
    private val jobs = Jobs(context)

    init {
        // Retire the vendor-specific permission without transferring consent to any endpoint.
        if (!prefs.getBoolean("speech_grants_v2", false)) {
            val change = prefs.edit()
            for ((pkg, cap) in parts("g|") + parts("p|")) {
                if (cap == "groq") {
                    change.remove("g|$pkg|$cap").remove("p|$pkg|$cap")
                    secure["g|$pkg"] = null
                }
            }
            change.putBoolean("speech_grants_v2", true).apply()
        }
    }

    private fun parts(prefix: String) = prefs.all.keys.filter { it.startsWith(prefix) }
        .map { it.removePrefix(prefix).split("|", limit = 2) }.filter { it.size == 2 }.map { it[0] to it[1] }

    fun of(pkg: String): Map<String, Boolean> =
        parts("g|").filter { it.first == pkg }.associate { it.second to prefs.getBoolean("g|$pkg|${it.second}", false) }

    /** Every package that asked for something or has an answer. */
    fun packages(): List<String> = (parts("g|") + parts("p|")).map { it.first }.distinct().sorted()

    /** Every cap the package asked for or has an answer for. */
    fun caps(pkg: String): List<String> = (parts("g|") + parts("p|")).filter { it.first == pkg }.map { it.second }.distinct().sorted()

    fun isPending(pkg: String, cap: String) = prefs.contains("p|$pkg|$cap") && !prefs.contains("g|$pkg|$cap")

    fun pendingCount(pkg: String) = caps(pkg).count { isPending(pkg, it) }

    /** Forgets every answer, the headers, the query keys, the saved requests, the sign-ins, the Hosted key and the cookies: the next calls ask again. */
    fun reset(pkg: String) {
        caps(pkg).filter { it.startsWith("http:") || it.startsWith("saved:") }.map { it.substringAfter(':') }.forEach {
            secure["h|$pkg|$it"] = null
            secure["s|$pkg|$it"] = null
            secure["o|$pkg|$it"] = null // Logins
        }
        secure["q|$pkg"] = null
        secure["g|$pkg"] = null
        secure["speech|$pkg"] = null
        Cookies.clear(pkg)
        jobs.clear(pkg)
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith("g|$pkg|") || it.startsWith("p|$pkg|") || it == "show|$pkg" || it == "transcribe_priority|$pkg" }.forEach { e.remove(it) }
        e.apply()
    }

    /** (pkg, cap) asked and not answered yet. */
    fun pending(): List<Pair<String, String>> = parts("p|").filter { it.second !in of(it.first) }

    fun set(pkg: String, cap: String, allow: Boolean) =
        prefs.edit().putBoolean("g|$pkg|$cap", allow).remove("p|$pkg|$cap").apply()

    /** true when the pair was not asked in the last day: the caller tells the user. */
    fun markAsked(pkg: String, cap: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("p|$pkg|$cap", 0) < 24 * 3600_000L) return false
        prefs.edit().putLong("p|$pkg|$cap", now).apply()
        return true
    }

    /** The headers the user set for the app's requests to `host`; never logged, never sent to the watch. */
    fun headers(pkg: String, host: String): List<Pair<String, String>> = pairs("h|$pkg|$host")

    private fun pairs(name: String): List<Pair<String, String>> = secure[name]?.let { s ->
        runCatching { JSONArray(s).let { a -> (0 until a.length()).map { a.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } } } }.getOrNull()
    } ?: emptyList()

    fun setHeaders(pkg: String, host: String, list: List<Pair<String, String>>) {
        // a token set by hand takes over from a sign-in
        if (list.any { it.first.equals("authorization", ignoreCase = true) }) secure["o|$pkg|$host"] = null
        setPairs("h|$pkg|$host", list)
    }

    private fun setPairs(name: String, list: List<Pair<String, String>>) {
        secure[name] = if (list.isEmpty()) null else JSONArray(list.map { JSONArray(listOf(it.first, it.second)) }).toString()
    }

    /** One header from the app's settings page; an empty value removes it. The host then shows on the app's page as
     *  waiting for an answer: the user can allow it before the watch asks, and Reset finds its headers. */
    fun setHeader(pkg: String, host: String, header: Pair<String, String>) {
        val others = headers(pkg, host).filter { !it.first.equals(header.first, ignoreCase = true) }
        setHeaders(pkg, host, if (header.second.isEmpty()) others else others + header)
        if (header.second.isNotEmpty()) waiting(pkg, host)
    }

    private fun waiting(pkg: String, host: String) {
        if ("http:$host" !in caps(pkg) && "saved:$host" !in caps(pkg))
            prefs.edit().putLong("p|$pkg|http:$host", System.currentTimeMillis()).apply()
    }

    /** The keys the app's settings page puts in the address of every request to `host` (wire `withQuery`), name to
     *  value; the values are never shown, logged or sent to the watch. */
    fun queries(pkg: String, host: String): List<Pair<String, String>> = pairs("s|$pkg|$host")

    /** An empty value removes the key. The host waits for an answer as with [setHeader]. */
    fun setQuery(pkg: String, host: String, key: Pair<String, String>) {
        val others = queries(pkg, host).filter { it.first != key.first }
        setPairs("s|$pkg|$host", if (key.second.isEmpty()) others else others + key)
        if (key.second.isNotEmpty()) waiting(pkg, host)
    }

    /** The requests the app's settings page saved (wire/SavedRequests.kt): they can hold keys and ids. */
    fun saved(pkg: String): String? = secure["q|$pkg"]

    /** All of the page's patch or, with an RpcError, nothing. Its hosts then wait for an answer on the app's page, as
     *  [setHeader]'s does. */
    fun saveRequests(pkg: String, patch: String) {
        secure["q|$pkg"] = savedMerge(saved(pkg), patch)
        val e = prefs.edit()
        for (host in savedHosts(patch)) if ("saved:$host" !in caps(pkg) && of(pkg)["http:$host"] != true)
            e.putLong("p|$pkg|saved:$host", System.currentTimeMillis())
        e.apply()
    }

    internal fun endpoint(pkg: String): SpeechEndpoint? {
        val fields = secure["speech|$pkg"]?.split('\n') ?: return null
        if (fields.size != 3) return null
        return SpeechEndpoint(fields[0], fields[1], fields[2]).takeIf { it.valid() }
    }

    internal fun setEndpoint(pkg: String, value: SpeechEndpoint?) {
        require(value == null || value.valid())
        secure["speech|$pkg"] = value?.run { listOf(url, model, token).joinToString("\n") }
        secure["g|$pkg"] = null
    }

    fun showText(pkg: String) = prefs.getBoolean("show|$pkg", false)
    fun setShowText(pkg: String, on: Boolean) = prefs.edit().putBoolean("show|$pkg", on).apply()

    fun transcribePriority(pkg: String): TranscribePriority =
        if (prefs.getString("transcribe_priority|$pkg", null) == TranscribePriority.HOSTED_FIRST.name)
            TranscribePriority.HOSTED_FIRST
        else TranscribePriority.SYSTEM_FIRST

    fun setTranscribePriority(pkg: String, priority: TranscribePriority) =
        prefs.edit().putString("transcribe_priority|$pkg", priority.name).apply()
}

/** The ask notification's title: "‹package› wants ‹cap›". */
fun askTitle(context: Context, pkg: String, cap: String, write: Boolean) = when {
    write -> context.getString(R.string.ask_http_write, pkg, cap.removePrefix("http:"))
    cap.startsWith("saved:") -> context.getString(R.string.ask_saved, pkg, cap.removePrefix("saved:"))
    cap == "calendar" -> context.getString(R.string.ask_calendar, pkg)
    cap == "location" -> context.getString(R.string.ask_location, pkg)
    cap == "weather" -> context.getString(R.string.ask_weather, pkg)
    cap == "notifications" -> context.getString(R.string.ask_notifications, pkg)
    cap == "notify" -> context.getString(R.string.ask_notify, pkg)
    cap == "media" -> context.getString(R.string.ask_media, pkg)
    cap == "transcription" -> context.getString(R.string.ask_transcription, pkg)
    cap == "hosted" -> context.getString(R.string.ask_hosted, pkg)
    cap == "documents" -> context.getString(R.string.ask_documents, pkg)
    else -> context.getString(R.string.ask_http, pkg, cap.removePrefix("http:"))
}

/** The Android permission a cap needs; notifications and http have none to ask with a dialog. */
fun osPermission(cap: String) = when (cap) {
    "calendar" -> Manifest.permission.READ_CALENDAR
    "location", "weather" -> Manifest.permission.ACCESS_COARSE_LOCATION
    "notify" -> Manifest.permission.POST_NOTIFICATIONS
    "transcription" -> Manifest.permission.RECORD_AUDIO
    else -> null
}

fun osAllows(context: Context, cap: String): Boolean = when {
    // media sessions of other apps need the notification listener too
    cap == "notifications" || cap == "media" -> context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
    cap == "notify" -> NotificationManagerCompat.from(context).areNotificationsEnabled()
    else -> osPermission(cap)?.let { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED } ?: true
}

fun channel(context: Context, id: String, name: String, importance: Int) =
    context.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(id, name, importance))

/** Opens the asking app's page, or with no package the Apps list. A request code per package keeps their extras apart. */
fun appsIntent(context: Context, pkg: String? = null): PendingIntent = PendingIntent.getActivity(
    context, pkg?.hashCode() ?: 1,
    Intent(context, MainActivity::class.java).putExtra("apps", true).putExtra("app", pkg).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
)

/** "‹package› wants ‹cap›"; nothing without POST_NOTIFICATIONS (its page under Apps still shows it). `write`:
 *  http.request, "wants to read and change data on ‹host›". */
fun notifyAsk(context: Context, pkg: String, cap: String, write: Boolean = false) {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    channel(context, "ask", context.getString(R.string.channel_ask), NotificationManager.IMPORTANCE_DEFAULT)
    val n = NotificationCompat.Builder(context, "ask")
        .setSmallIcon(R.drawable.ic_watch)
        .setContentTitle(askTitle(context, pkg, cap, write))
        .setContentText(context.getString(R.string.ask_text))
        .setContentIntent(appsIntent(context, pkg))
        .setAutoCancel(true)
        .build()
    context.getSystemService(NotificationManager::class.java).notify("$pkg|$cap".hashCode(), n)
}

/** A cookie jar per (package, host) for the watch apps' requests, kept across them.
 *  ponytail: in memory, gone when the service dies; a file (encrypted) if apps need a login to outlive that. */
object Cookies {
    private val jars = ConcurrentHashMap<String, Jar>()

    fun of(pkg: String, host: String): CookieJar = jars.getOrPut("$pkg|$host") { Jar() }
    fun clear(pkg: String) = jars.keys.removeAll { it.startsWith("$pkg|") }

    private class Jar : CookieJar {
        private val list = mutableListOf<Cookie>()

        @Synchronized override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) {
                list.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
                list += c
            }
        }

        @Synchronized override fun loadForRequest(url: HttpUrl): List<Cookie> {
            list.removeAll { it.expiresAt < System.currentTimeMillis() }
            return list.filter { it.matches(url) }
        }
    }
}

/**
 * A watch app's notify (0x51): its own title and text, opening the app's page. Channels fix the sound, so three:
 * with the default sound, quiet, and "find my phone" on the alarm stream, repeating until it is seen
 * (FLAG_INSISTENT). DND still wins unless the user lets the channel through.
 */
fun postAlert(context: Context, pkg: String, a: tools.fmc.companion.wire.PhoneAlert) = postAlert(
    context, pkg, a, appsIntent(context, pkg), "notify|$pkg|${System.nanoTime()}".hashCode(), 0)

private const val FIND_ID = 2

/** figOS's own find-phone tile: the "find my phone" alert, for 60 s if the watch doesn't stop it (as it does itself).
 *  Whether it rings. */
fun findPhone(context: Context, on: Boolean): Boolean {
    val nm = context.getSystemService(NotificationManager::class.java)
    nm.cancel(FIND_ID)
    if (!on || !nm.areNotificationsEnabled()) return false
    postAlert(context, "figOS", tools.fmc.companion.wire.PhoneAlert(sound = true, find = true, title = "", body = ""), appsIntent(context), FIND_ID, 60_000)
    return nm.getNotificationChannel("find-phone")?.importance != NotificationManager.IMPORTANCE_NONE
}

private fun postAlert(context: Context, pkg: String, a: tools.fmc.companion.wire.PhoneAlert, open: PendingIntent, nid: Int, timeoutMs: Long) {
    val nm = context.getSystemService(NotificationManager::class.java)
    val id = when {
        a.find -> "find-phone".also {
            nm.createNotificationChannel(NotificationChannel(it, context.getString(R.string.find_phone), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM),
                    android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                enableVibration(true)
            })
        }
        a.sound -> "watch-apps".also { channel(context, it, context.getString(R.string.channel_watch_apps), NotificationManager.IMPORTANCE_DEFAULT) }
        else -> "watch-apps-quiet".also { channel(context, it, context.getString(R.string.channel_watch_apps_silent), NotificationManager.IMPORTANCE_LOW) }
    }
    val app = StoreApps.listing(pkg)?.name ?: pkg
    val n = NotificationCompat.Builder(context, id)
        .setSmallIcon(R.drawable.ic_watch)
        .setContentTitle(if (a.find) context.getString(R.string.find_phone) else a.title.ifEmpty { app })
        .setContentText(if (a.find && a.body.isEmpty()) context.getString(R.string.find_phone_text, app) else a.body)
        .setContentIntent(open)
        .setAutoCancel(true)
        .setTimeoutAfter(timeoutMs)
        .apply { if (a.find) setCategory(NotificationCompat.CATEGORY_ALARM).setPriority(NotificationCompat.PRIORITY_MAX) }
        .build()
    if (a.find) n.flags = n.flags or android.app.Notification.FLAG_INSISTENT
    nm.notify(nid, n)
}

/** Watch apps' background jobs (job.set), per package: prefs "jobs", "pkg" = JSON array. Not secret: an http job's
 *  URL and body are what the app sent; the headers stay in SecureStore. */
class Jobs(context: Context) {
    private val prefs = context.getSharedPreferences("jobs", Context.MODE_PRIVATE)

    fun of(pkg: String): List<RefreshJob> = runCatching {
        val a = JSONArray(prefs.getString(pkg, "[]"))
        (0 until a.length()).map(a::getJSONObject).map {
            RefreshJob(it.getInt("id"), it.getInt("minutes"), it.getInt("kind"), tools.fmc.companion.wire.hex(it.getString("spec")),
                it.optBoolean("on", true), if (it.has("last")) it.getLong("last") else null, it.optInt("target", 1))
        }
    }.getOrDefault(emptyList())

    fun all(): Map<String, List<RefreshJob>> = prefs.all.keys.associateWith(::of)

    private fun put(pkg: String, list: List<RefreshJob>) = prefs.edit().apply {
        if (list.isEmpty()) remove(pkg) else putString(pkg, JSONArray(list.map { j ->
            org.json.JSONObject().put("id", j.id).put("minutes", j.minutes).put("kind", j.kind).put("spec", j.spec.joinToString("") { "%02x".format(it) })
                .put("on", j.on).put("target", j.target).apply { j.last?.let { put("last", it) } }
        }).toString())
    }.apply()

    /** A new job with that id replaces the old one and runs soon; the user's switch stays as it was. */
    @Synchronized fun save(pkg: String, job: RefreshJob) {
        val old = of(pkg)
        put(pkg, old.filter { it.id != job.id } + job.copy(on = old.firstOrNull { it.id == job.id }?.on ?: true, last = null))
    }

    @Synchronized fun delete(pkg: String, id: Int) = put(pkg, of(pkg).filter { it.id != id })
    @Synchronized fun setOn(pkg: String, id: Int, on: Boolean) = put(pkg, of(pkg).map { if (it.id == id) it.copy(on = on) else it })
    @Synchronized fun ran(pkg: String, id: Int, at: Long) = put(pkg, of(pkg).map { if (it.id == id) it.copy(last = at) else it })
    fun clear(pkg: String) = prefs.edit().remove(pkg).apply()
}

/** "Every 30 min: GET api.example.com/rate" */
fun jobLabel(j: RefreshJob): String {
    val what = when (j.kind) {
        tools.fmc.companion.wire.JobKind.HTTP -> tools.fmc.companion.wire.parseHttpCall(j.spec)
            ?.let { "${it.method} ${it.url.removePrefix("https://")}" } ?: str(R.string.job_web_request)
        tools.fmc.companion.wire.JobKind.WEATHER -> str(R.string.cap_weather)
        else -> str(R.string.cap_calendar)
    }
    val into = if (j.target == tools.fmc.companion.wire.PushKind.WIDGET) str(R.string.job_into_widget, what) else what
    return if (j.minutes % 60 == 0) str(R.string.job_every_h, j.minutes / 60, into) else str(R.string.job_every_min, j.minutes, into)
}
