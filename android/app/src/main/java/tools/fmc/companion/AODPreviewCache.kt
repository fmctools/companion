package tools.fmc.companion

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tools.fmc.companion.wire.aodThumbnail

/**
 * Bounded in-memory cache of the always-on-screen thumbnail for a face's bin URL.
 *
 * The face page used to download the whole face file on every open just to show the AOD switch. Repeat opens now
 * reuse the decoded image for the same bin URL; a new filename is a new URL and is fetched again. Failed fetches
 * and files with no AOD thumbnail are not cached, so a later open retries. Concurrent opens of the same URL share
 * one fetch. iOS: AODPreviewCache.
 */
class AODPreviewCache<T : Any>(
    capacity: Int = 24,
    private val fetch: suspend (String) -> ByteArray = { download(it) },
    @Suppress("UNCHECKED_CAST")
    private val render: suspend (ByteArray) -> T? = {
        withContext(Dispatchers.Default) { aodThumbnail(it)?.bitmap() as T? }
    },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val capacity = capacity.coerceAtLeast(1)
    private val lock = Any()
    /** Least-recently-used first. */
    private val images = LinkedHashMap<String, T>()
    private val running = HashMap<String, CompletableDeferred<T?>>()

    /** The AOD thumbnail for [url], or null when the download or decode failed. */
    suspend fun image(url: String): T? {
        var cached: T? = null
        var leading: CompletableDeferred<T?>? = null
        var following: CompletableDeferred<T?>? = null
        synchronized(lock) {
            val hit = images[url]
            if (hit != null) {
                images.remove(url)
                images[url] = hit
                cached = hit
            } else {
                val active = running[url]
                if (active == null) {
                    val job = CompletableDeferred<T?>()
                    running[url] = job
                    leading = job
                } else {
                    following = active
                }
            }
        }
        cached?.let { return it }
        leading?.let { job ->
            scope.launch {
                val image = runCatching { fetch(url) }.getOrNull()?.let { bin ->
                    runCatching { render(bin) }.getOrNull()
                }
                synchronized(lock) {
                    running.remove(url)
                    if (image != null) {
                        images.remove(url)
                        images[url] = image
                        while (images.size > capacity) {
                            images.remove(images.entries.iterator().next().key)
                        }
                    }
                }
                job.complete(image)
            }
            return job.await()
        }
        return following!!.await()
    }

    companion object {
        val shared = AODPreviewCache<ImageBitmap>()
    }
}
