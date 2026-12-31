package tools.fmc.companion

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.withContext
import org.json.JSONObject

const val FMC = "https://fmc.tools"

class ServerError(val status: Int, message: String) : Exception(message)

/** A refusal from fmc.tools, with PocketBase's own message when it has one. */
fun serverError(status: Int, body: String) =
    ServerError(status, runCatching { JSONObject(body).getString("message") }.getOrNull() ?: str(R.string.request_failed, status))

/** One request to fmc.tools; the body as text. A non-2xx reply throws with PocketBase's own message. */
suspend fun http(method: String, url: String, json: JSONObject? = null, token: String? = null): String =
    withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            token?.let { c.setRequestProperty("Authorization", it) }
            if (json != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(json.toString().toByteArray()) }
            }
            val status = c.responseCode
            val body = (if (status in 200..299) c.inputStream else c.errorStream)?.use { String(it.readBytes()) } ?: ""
            if (status !in 200..299) throw serverError(status, body)
            body
        } finally {
            c.disconnect()
        }
    }

/** A partial response must start at byte 0; a 200 ignored our Range and is read only as far as needed. */
internal fun headerResponseOk(status: Int, contentRange: String?): Boolean =
    status == 200 || (status == 206 && contentRange?.trim()?.lowercase()?.startsWith("bytes 0-") == true)

private fun downloadError(status: Int) = ServerError(status, runCatching { str(R.string.download_failed, status) }.getOrDefault("HTTP $status"))

/** The first [first] bytes of a package for its header; null if the server does not answer with them. */
suspend fun downloadHeader(url: String, first: Int = 64): ByteArray? = try {
    download(url, first)
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** `first`: only that many bytes from the start (a Range request; a server that ignores it is read only that far). */
/** [progress]: 0…1 and the size in bytes, at most once a percent, once the server sent the size. */
suspend fun download(url: String, first: Int? = null, progress: ((Double, Long) -> Unit)? = null): ByteArray = withContext(Dispatchers.IO) {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        first?.let { c.setRequestProperty("Range", "bytes=0-${it - 1}") }
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        val status = c.responseCode
        if (status !in 200..299 || (first != null && !headerResponseOk(status, c.getHeaderField("Content-Range"))))
            throw downloadError(status)
        if (first != null) return@withContext c.inputStream.use { readUpTo(it, first) }
        val total = c.contentLengthLong
        if (progress == null || total <= 0) return@withContext c.inputStream.use { it.readBytes() }
        val out = java.io.ByteArrayOutputStream(total.toInt())
        val buf = ByteArray(64 shl 10)
        var last = -1
        c.inputStream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                val fraction = out.size().toDouble() / total
                if ((fraction * 100).toInt() != last) { last = (fraction * 100).toInt(); progress(fraction, total) }
            }
        }
        out.toByteArray()
    } finally {
        c.disconnect()
    }
}

private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()

/**
 * A request for the miniapp services (and the weather): (status, body), any status. OkHttp, since HttpURLConnection
 * refuses PATCH. `User-Agent: FMC-Companion`, then `headers`; cookies from and into `cookies`. Redirects followed
 * only within the same host (301-303 turn into a GET without the body); at most `max` bytes read (+1 to tell a
 * longer body). `timeoutMs` bounds connect and each read; the dispatcher's budget bounds the whole.
 */
suspend fun fetch(
    url: String, timeoutMs: Int = 6000, max: Int = 1 shl 20, method: String = "GET", body: ByteArray = ByteArray(0),
    headers: List<Pair<String, String>> = emptyList(), cookies: CookieJar = CookieJar.NO_COOKIES,
): Pair<Int, ByteArray> = withContext(Dispatchers.IO) {
    val c = client.newBuilder().cookieJar(cookies).connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS).writeTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS).build()
    var u = url.toHttpUrl()
    var m = method
    var b = body
    repeat(5) {
        val req = Request.Builder().url(u).header("User-Agent", "FMC-Companion")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .method(m, if (m == "GET" || (m == "DELETE" && b.isEmpty())) null else b.toRequestBody())
            .build()
        c.newCall(req).execute().use { r ->
            val next = r.header("Location")?.let { u.resolve(it) }
            if (r.code in 300..399 && next != null) {
                if (!next.isHttps || !next.host.equals(u.host, ignoreCase = true)) return@withContext r.code to ByteArray(0)
                if (r.code in 301..303) { m = "GET"; b = ByteArray(0) }
                u = next
                return@repeat
            }
            return@withContext r.code to (r.body?.byteStream()?.use { readUpTo(it, max + 1) } ?: ByteArray(0))
        }
    }
    throw ServerError(310, str(R.string.too_many_redirects))
}

/** InputStream.readNBytes is API 33. */
private fun readUpTo(input: java.io.InputStream, n: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val b = ByteArray(8192)
    while (out.size() < n) {
        val k = input.read(b, 0, minOf(b.size, n - out.size()))
        if (k < 0) break
        out.write(b, 0, k)
    }
    return out.toByteArray()
}
