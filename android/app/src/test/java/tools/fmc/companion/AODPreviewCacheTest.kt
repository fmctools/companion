package tools.fmc.companion

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class AODPreviewCacheTest {
    private val a = "https://fmc.tools/api/files/c/id/face.bin"
    private val b = "https://fmc.tools/api/files/c/id/other.bin"

    @Test fun cachesByURL() = runBlocking {
        val fetches = AtomicInteger()
        val image = Any()
        val cache = AODPreviewCache<Any>(capacity = 4, fetch = {
            fetches.incrementAndGet()
            byteArrayOf(1)
        }, render = { image })

        assertSame(image, cache.image(a))
        assertSame(image, cache.image(a))
        assertSame(image, cache.image(b))
        assertEquals(2, fetches.get())
    }

    @Test fun failureIsNotCached() = runBlocking {
        val attempts = AtomicInteger()
        val image = Any()
        val cache = AODPreviewCache<Any>(capacity = 4, fetch = {
            if (attempts.incrementAndGet() == 1) error("timed out")
            byteArrayOf(1)
        }, render = { image })

        assertEquals(null, cache.image(a))
        assertSame(image, cache.image(a))
        assertEquals(2, attempts.get())
    }

    @Test fun non2xxFailureIsNotCached() = runBlocking {
        val attempts = AtomicInteger()
        val image = Any()
        val cache = AODPreviewCache<Any>(capacity = 4, fetch = {
            val status = if (attempts.incrementAndGet() == 1) 404 else 200
            requireSuccess(status) { "failed $it" }
            byteArrayOf(1)
        }, render = { image })

        assertEquals(null, cache.image(a))
        assertSame(image, cache.image(a))
        assertEquals(2, attempts.get())
    }

    @Test fun missingThumbnailIsNotCached() = runBlocking {
        val renders = AtomicInteger()
        val image = Any()
        val cache = AODPreviewCache<Any>(capacity = 4, fetch = { byteArrayOf(1) }, render = {
            if (renders.incrementAndGet() == 1) null else image
        })

        assertEquals(null, cache.image(a))
        assertSame(image, cache.image(a))
        assertEquals(2, renders.get())
    }

    @Test fun coalescesConcurrentOpens() = runBlocking {
        val fetches = AtomicInteger()
        val image = Any()
        val cache = AODPreviewCache<Any>(capacity = 4, fetch = {
            fetches.incrementAndGet()
            delay(50)
            byteArrayOf(1)
        }, render = { image })

        val first = async { cache.image(a) }
        val second = async { cache.image(a) }
        val x = first.await()
        val y = second.await()
        assertSame(image, x)
        assertSame(image, y)
        assertEquals(1, fetches.get())
    }

    @Test fun evictsOldestPastCapacity() = runBlocking {
        val urls = (0..2).map { "https://fmc.tools/api/files/c/id/$it.bin" }
        val fetches = AtomicInteger()
        val cache = AODPreviewCache<Any>(capacity = 2, fetch = {
            fetches.incrementAndGet()
            byteArrayOf(1)
        }, render = { Any() })

        for (url in urls) cache.image(url)
        assertEquals(3, fetches.get())
        // the most recent two stay; the oldest is fetched again
        cache.image(urls[1])
        cache.image(urls[2])
        assertEquals(3, fetches.get())
        cache.image(urls[0])
        assertEquals(4, fetches.get())
    }

    @Test fun only2xxHTTPResponsesCount() {
        for (code in listOf(200, 204, 299)) assertEquals(code, requireSuccess(code) { "failed $it" })
        for (code in listOf(300, 404, 500)) {
            val error = assertFailsWith<ServerError> { requireSuccess(code) { "failed $it" } }
            assertEquals(code, error.status)
        }
    }
}
