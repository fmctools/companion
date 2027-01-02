package tools.fmc.companion.wire

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

// Saved requests (docs/miniapp-rpc.md, `http.saved`): web requests an app's settings page writes down on the phone.
// The watch names one and gives its values; it never sees the address, the ids or the keys in it, and with only
// `saved:<host>` allowed it can't send anything else there. Port of WireKit SavedRequests.swift.

const val SAVED_MAX = 64
const val SAVED_BYTES_MAX = 64 shl 10

/** The longest reply `keep` cuts: a saved request's, and a settings page's. */
const val KEEP_DOWNLOAD_MAX = 1 shl 20
const val KEEP_PAGE_DOWNLOAD_MAX = 4 shl 20

/** The user's answer for a cap, null when there is none. A saved request runs with its own or with `http:` (any request
 *  to that host); a host allowed or denied for saved requests only isn't asked about for more. */
fun capGrant(grants: Map<String, Boolean>, cap: String): Boolean? {
    val host = cap.substringAfter(':')
    return grants[cap] ?: when {
        cap.startsWith("saved:") -> grants["http:$host"]
        cap.startsWith("http:") && "saved:$host" in grants -> false
        else -> null
    }
}

/** A value the watch gives: a number from `min` to `max`, or (`min` null) a text of at most `max` bytes. */
private class SavedParam(val min: Double?, val max: Double) {
    val number get() = min != null

    fun takes(v: String) = if (min == null) v.toByteArray().size in 1..max.toInt()
        else NUMBER.matches(v) && v.toDouble() in min..max

    companion object {
        /** JSON's own, at most 9 digits and 3 decimals. */
        val NUMBER = Regex("-?(0|[1-9][0-9]{0,8})(\\.[0-9]{1,3})?")
    }
}

private val bad get() = RpcError(RpcStatus.BAD_REQUEST)

/** One request as the page wrote it; BAD_REQUEST for one the phone wouldn't keep. */
class SavedRequest(o: JSONObject) {
    private val method = o.opt("method") as? String ?: throw bad
    private val url = o.opt("url") as? String ?: throw bad
    private val body = if (o.isNull("body")) "" else o.opt("body") as? String ?: throw bad
    val keep: List<String>? = if (o.isNull("keep")) null else keepList(o.opt("keep") as? JSONArray ?: throw bad) ?: throw bad
    private val params = (if (o.isNull("params")) JSONArray() else o.opt("params") as? JSONArray ?: throw bad).let { a ->
        List(a.length()) { i ->
            val p = a.opt(i) as? JSONObject ?: throw bad
            val min = (p.opt("min") as? Number)?.toDouble()
            val max = (p.opt("max") as? Number)?.toDouble() ?: throw bad
            when (p.opt("type")) {
                "number" -> SavedParam(min?.takeIf { it <= max } ?: throw bad, max)
                "text" -> SavedParam(null, max.takeIf { it in 1.0..100.0 } ?: throw bad)
                else -> throw bad
            }
        }
    }
    private val json = body.trimStart().let { it.startsWith("{") || it.startsWith("[") }
    val host: String

    init {
        val end = url.indexOfAny(charArrayOf('/', '?'), startIndex = minOf(8, url.length)).let { if (it < 0) url.length else it }
        val origin = url.substring(0, end)
        // `$1` only after the host, so no value of the watch's can change where the request goes
        if (url.length > 2048 || !url.startsWith("https://") || origin.any { it in "$@\\" } ||
            url.any { it !in '!'..'~' || it in "\"#<>\\^`{|}" }) throw bad
        host = httpHost(origin.toByteArray(), max = 2048)?.let(::headerHost) ?: throw bad
        if (method !in HttpCall.METHODS || (method == "GET" && body.isNotEmpty()) || body.toByteArray().size > 4096 || params.size > 9) throw bad
        // a text outside a JSON string would be JSON of the watch's: with "x" for each it isn't JSON any more
        val probe = params.map { if (it.number) "0" else "x" }
        fill(url, false, probe)
        val filled = fill(body, json, probe)
        if (json && !jsonWords(filled)) throw bad
    }

    /** The request with the watch's values in place of `$1`…`$9`; BAD_REQUEST for a value it doesn't take. */
    fun call(values: List<ByteArray>): HttpCall {
        val v = values.map { utf8(it) ?: throw bad }
        if (v.size != params.size || !params.indices.all { params[it].takes(v[it]) }) throw bad
        val u = fill(url, false, v)
        // "." and ".." go up in the path: another address than the page's
        if (u.substringBefore('?').split("/").any { it.replace("%2e", ".", ignoreCase = true) in listOf(".", "..") }) throw bad
        return HttpCall(method, u, host, fill(body, json, v).toByteArray())
    }

    /** `$1`…`$9` replaced in one pass. In JSON a number takes the quotes around it along and a text is escaped;
     *  elsewhere a text is percent-encoded. */
    private fun fill(t: String, json: Boolean, v: List<String>): String {
        val out = StringBuilder()
        var i = 0
        while (i < t.length) {
            val n = if (t[i] == '$' && i + 1 < t.length) t[i + 1] - '1' else -1
            if (n !in 0..8) { out.append(t[i++]); continue }
            val p = params.getOrNull(n) ?: throw bad
            val quoted = json && i > 0 && t[i - 1] == '"' && t.getOrNull(i - 2) != '\\' && t.getOrNull(i + 2) == '"'
            i += 2
            when {
                p.number && quoted -> { out.setLength(out.length - 1); out.append(v[n]); i++ }
                p.number -> out.append(v[n])
                json -> out.append(jsonText(v[n]).drop(1).dropLast(1))
                else -> out.append(percentEncode(v[n]))
            }
        }
        return out.toString()
    }
}

/** What the page saves, `{name: request, or null to delete it}`; BAD_REQUEST if any of it is wrong. */
private fun savedPatch(patch: String): Map<String, SavedRequest?> {
    val o = runCatching { JSONObject(patch) }.getOrNull() ?: throw bad
    return o.keys().asSequence().associate { storageKey(it.toByteArray()) to
        if (o.isNull(it)) null else SavedRequest(o.opt(it) as? JSONObject ?: throw bad) }
}

/** The hosts a page's patch sends to. */
fun savedHosts(patch: String): List<String> = savedPatch(patch).values.mapNotNull { it?.host }.distinct().sorted()

/** The names in the store. */
fun savedNames(stored: String?): List<String> = stored?.let { JSONObject(it).keys().asSequence().sorted().toList() } ?: emptyList()

/** The store with the page's patch in it, null when it's empty: all of it or, with an error, nothing. */
fun savedMerge(stored: String?, patch: String): String? {
    savedPatch(patch)
    val o = JSONObject(stored ?: "{}")
    val p = JSONObject(patch)
    for (k in p.keys()) if (p.isNull(k)) o.remove(k) else o.put(k, p.get(k))
    if (o.length() == 0) return null
    return o.toString().also { if (o.length() > SAVED_MAX || it.toByteArray().size > SAVED_BYTES_MAX) throw RpcError(RpcStatus.TOO_LARGE) }
}

/** `name_len:u8 ‖ name ‖ (len:u8 ‖ value)*` against the store: the request, and the fields its reply is cut to.
 *  NOT_FOUND: no request of that name. */
fun savedCall(stored: String?, args: ByteArray): Pair<HttpCall, List<String>?> {
    val parts = mutableListOf<ByteArray>()
    var i = 0
    while (i < args.size) {
        val end = i + 1 + args.u8(i)
        if (end > args.size) throw bad
        parts += args.copyOfRange(i + 1, end)
        i = end
    }
    val name = storageKey(parts.firstOrNull() ?: throw bad)
    val r = stored?.let { JSONObject(it).optJSONObject(name) } ?: throw RpcError(RpcStatus.NOT_FOUND)
    return SavedRequest(r).let { it.call(parts.drop(1)) to it.keep }
}

private val KEEP_FIELD = Regex("[A-Za-z0-9_-]{1,64}(\\.[A-Za-z0-9_-]{1,64})*")

/** The fields a reply is cut to: at most 16, a dot goes into an object; null: not that. */
fun keepList(a: JSONArray): List<String>? = List(a.length()) { a.opt(it) as? String ?: return null }
    .takeIf { l -> l.size <= 16 && l.all { it.length <= 64 && KEEP_FIELD.matches(it) } }

/** A JSON reply cut to `fields` (a dotted name goes into objects): an object becomes a flat object of the fields it
 *  has, in `fields` order, `{"state":"on","attributes.brightness":128}`; an array, an array of those for its objects.
 *  Nothing for an empty list or a reply that isn't JSON. */
fun keepFields(body: ByteArray, fields: List<String>): ByteArray {
    if (fields.isEmpty()) return ByteArray(0)
    val any = runCatching { JSONTokener(utf8(body) ?: return ByteArray(0)).nextValue() }.getOrNull() ?: return ByteArray(0)
    fun lookup(o: JSONObject, path: String): Any? {
        var at: Any? = o
        for (part in path.split(".")) at = (at as? JSONObject)?.let { if (it.has(part)) it.get(part) else null }
        return at
    }
    fun one(o: JSONObject) = "{" + fields.mapNotNull { f -> lookup(o, f)?.let { jsonText(f) + ":" + jsonText(it) } }.joinToString(",") + "}"
    return when (any) {
        is JSONObject -> one(any)
        is JSONArray -> "[" + (0 until any.length()).mapNotNull { (any.get(it) as? JSONObject)?.let(::one) }.joinToString(",") + "]"
        else -> return ByteArray(0)
    }.toByteArray()
}

private fun utf8(b: ByteArray): String? =
    runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString() }.getOrNull()

/** Unreserved characters as they are, the rest `%XX`. */
internal fun percentEncode(v: String) = v.toByteArray().joinToString("") { b ->
    val ch = (b.toInt() and 0xFF).toChar()
    if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-._~") ch.toString() else "%%%02X".format(b.toInt() and 0xFF)
}

/** JSON text of a value, slashes as they are (as WireKit writes it). */
private fun jsonText(v: Any?): String = when (v) {
    null, JSONObject.NULL -> "null"
    is String -> buildString {
        append('"')
        for (c in v) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }
    is Boolean, is Int, is Long -> v.toString()
    is Number -> v.toDouble().let { d -> if (d == Math.floor(d) && !d.isInfinite() && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString() }
    is JSONObject -> "{" + v.keys().asSequence().joinToString(",") { jsonText(it) + ":" + jsonText(v.get(it)) } + "}"
    is JSONArray -> "[" + (0 until v.length()).joinToString(",") { jsonText(v.get(it)) } + "]"
    else -> jsonText(v.toString())
}

private val JSON_WORD = Regex("-?[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?|true|false|null")

/** Whether everything outside the strings of `s` is JSON's own: brackets, numbers, true, false, null. */
private fun jsonWords(s: String): Boolean {
    var i = 0
    while (i < s.length) {
        val start = i
        when (s[i]) {
            '"' -> {
                i++
                while (i < s.length && s[i] != '"') i += if (s[i] == '\\') 2 else 1
                if (i++ >= s.length) return false
            }
            in "{}[],: \t\r\n" -> i++
            else -> {
                while (i < s.length && s[i] !in "{}[],: \t\r\n\"") i++
                if (!JSON_WORD.matches(s.substring(start, i))) return false
            }
        }
    }
    return true
}
