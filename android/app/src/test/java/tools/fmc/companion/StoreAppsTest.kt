package tools.fmc.companion

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class StoreAppsTest {
    @Test
    fun matchesBySlugOrNameAndSkipsSvg() {
        val m = StoreApps.parse("""{"items":[
            {"collectionId":"c1","icon":"i.svg","id":"a","name":"Workout","slug":"workout"},
            {"collectionId":"c1","icon":"sky.png","id":"b","name":"Sky Hop","slug":"sky-hop","package":"sky.wp2app"}]}""")
        assertEquals("Sky Hop", m["sky-hop"]?.name)
        assertEquals("$FMC/api/files/c1/b/sky.png", m["sky hop"]?.icon)
        assertNull(m["workout"]!!.icon)
        assertEquals("$FMC/api/files/c1/b/sky.wp2app", m["sky-hop"]?.pkg)
        assertNull(m["workout"]!!.pkg)
    }

    @Test
    fun versionTextDecodesTheStoreBuildNumber() {
        assertEquals("0.2.0", versionText(2048))
        assertEquals("1.2.3", versionText((1L shl 20) or (2L shl 10) or 3))
        assertEquals("1", versionText(1)) // SDK examples: a plain number
    }

    @Test
    fun figosListingsByDevice() {
        val m = StoreApps.parse("""{"items":[
            {"collectionId":"c1","icon":"","id":"a","name":"Tally","slug":"tally","device":"figos"},
            {"collectionId":"c1","icon":"","id":"b","name":"Snake","slug":"snake","device":""}]}""")
        assertTrue(m["tally"]!!.figos)
        assertFalse(m["snake"]!!.figos)
    }

    @Test
    fun figosFacesByDeviceAndCategory() {
        val m = StoreApps.parse("""{"items":[
            {"collectionId":"c1","icon":"","id":"a","name":"Analog","slug":"analog","device":"figos","description":"Hands.\n\nCategory: Watch faces"},
            {"collectionId":"c1","icon":"","id":"b","name":"Tally","slug":"tally","device":"figos","description":"Next to the watch face"},
            {"collectionId":"c1","icon":"","id":"c","name":"Dial","slug":"dial","device":"","description":"Category: Watch faces"}]}""")
        assertTrue(m["analog"]!!.figosFace)
        assertFalse(m["tally"]!!.figosFace)
        assertFalse(m["dial"]!!.figosFace) // the App Loader's, not figOS's
    }

    @Test
    fun aFigosAppDoesNotTakeAnothersName() {
        val both = listOf("""{"collectionId":"c1","icon":"","id":"a","name":"Calendar","slug":"calendar","device":""}""",
            """{"collectionId":"c1","icon":"","id":"b","name":"Calendar","slug":"agenda","device":"figos"}""")
        for (items in listOf(both, both.reversed())) {
            val m = StoreApps.parse("""{"items":[${items.joinToString(",")}]}""")
            assertFalse(m["calendar"]!!.figos)
            assertTrue(m["agenda"]!!.figos)
        }
    }
}

/** The store's load state and bounded header reader against a made-up fmc.tools. */
class StoreAppsLoadTest {
    private fun packageHeader(name: String, version: Long = 1024): ByteArray {
        val b = ByteArray(64)
        "WP2A".toByteArray().copyInto(b, 0)
        name.toByteArray().take(24).toByteArray().copyInto(b, 8)
        for (i in 0..3) b[32 + i] = ((version shr (8 * i)) and 0xff).toByte()
        return b
    }

    private inner class FakeStore {
        var apps = listOf("calendar" to "Calendar", "notes" to "Notes")
        var listStatus = 200
        var listDelayMs = 0L
        var headerDelayMs = 0L
        var listRequests = 0
        var headerRequests = 0
        var activeHeaders = 0
        var maxActiveHeaders = 0

        suspend fun http(url: String): String {
            listRequests++
            if (listDelayMs > 0) delay(listDelayMs)
            if (listStatus != 200) throw ServerError(listStatus, "HTTP $listStatus")
            val items = apps.joinToString(",") { (slug, name) ->
                """{"id":"$slug","collectionId":"c","slug":"$slug","name":"$name","icon":"","package":"app.wp2app"}"""
            }
            return """{"items":[$items]}"""
        }

        suspend fun header(url: String): ByteArray? {
            synchronized(this) {
                headerRequests++
                activeHeaders++
                maxActiveHeaders = maxOf(maxActiveHeaders, activeHeaders)
            }
            try {
                if (headerDelayMs > 0) delay(headerDelayMs)
                val slug = url.substringAfter("api/files/c/").substringBefore('/')
                return packageHeader(slug)
            } finally {
                synchronized(this) { activeHeaders-- }
            }
        }

        fun store() = StoreAppsModel(httpGet = { http(it) }, fetchHeader = { header(it) })
    }

    @Test
    fun aWorkingLoadSetsLoadedAndReadsHeaders() = runBlocking {
        val fake = FakeStore()
        val store = fake.store()
        store.load()
        assertTrue(store.loaded)
        assertFalse(store.loading)
        assertNull(store.error)
        assertEquals(listOf("calendar", "notes"), store.all.map { it.slug })
        assertEquals(1024L, store.latest("Calendar")?.version)
        assertEquals(1024L, store.latest("Notes")?.version)
        assertEquals(1, fake.listRequests)
        assertEquals(2, fake.headerRequests)
    }

    @Test
    fun aFailedInitialLoadSetsAnErrorAndALaterLoadClearsIt() = runBlocking {
        val fake = FakeStore().apply { listStatus = 503; apps = listOf("calendar" to "Calendar") }
        val store = fake.store()
        store.load()
        assertFalse(store.loaded)
        assertFalse(store.loading)
        assertEquals("HTTP 503", store.error)
        assertTrue(store.all.isEmpty())

        fake.listStatus = 200
        store.load()
        assertTrue(store.loaded)
        assertNull(store.error)
        assertEquals(listOf("calendar"), store.all.map { it.slug })
        assertEquals(1, fake.headerRequests)
    }

    @Test
    fun loadingStaysTrueUntilAFailedLoadEnds() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = StoreAppsModel(
            httpGet = { started.complete(Unit); release.await(); throw IOException("offline") },
            fetchHeader = { null },
        )
        val job = launch { store.load() }
        started.await()
        assertTrue(store.loading)
        release.complete(Unit)
        job.join()
        assertFalse(store.loading)
        assertEquals("offline", store.error)
        assertFalse(store.loaded)
    }

    @Test
    fun anEmptySuccessIsNotAnError() = runBlocking {
        val fake = FakeStore().apply { apps = emptyList() }
        val store = fake.store()
        store.load()
        assertTrue(store.loaded)
        assertNull(store.error)
        assertTrue(store.all.isEmpty())
        assertEquals(0, fake.headerRequests)
    }

    @Test
    fun concurrentLoadsShareOneRequest() = runBlocking {
        val fake = FakeStore().apply { listDelayMs = 100; apps = listOf("calendar" to "Calendar") }
        val store = fake.store()
        List(3) { i -> async { store.load(force = i == 2) } }.awaitAll()
        assertEquals(1, fake.listRequests)
        assertTrue(store.loaded)
        assertEquals(listOf("calendar"), store.all.map { it.slug })
    }

    @Test
    fun aFailedRefreshKeepsTheOldListings() = runBlocking {
        val fake = FakeStore().apply { apps = listOf("calendar" to "Calendar") }
        val store = fake.store()
        store.load()
        assertTrue(store.loaded)

        fake.listStatus = 500
        store.load(force = true)
        assertTrue(store.loaded)
        assertFalse(store.loading)
        assertEquals("HTTP 500", store.error)
        assertEquals(listOf("calendar"), store.all.map { it.slug })
        assertEquals(1024L, store.latest("Calendar")?.version)

        fake.listStatus = 200
        fake.apps = listOf("notes" to "Notes")
        store.load(force = true)
        assertNull(store.error)
        assertEquals(listOf("notes"), store.all.map { it.slug })
    }

    @Test
    fun headerFetchesAreBounded() = runBlocking {
        val fake = FakeStore().apply {
            apps = (0 until 18).map { "app$it" to "App $it" }
            headerDelayMs = 30
        }
        val store = fake.store()
        store.load()
        assertEquals(18, fake.headerRequests)
        assertEquals(18, store.all.count { store.latest(it.slug) != null })
        assertTrue(fake.maxActiveHeaders <= StoreAppsModel.HEADER_CONCURRENCY)
        assertTrue(fake.maxActiveHeaders > 1)
    }

    @Test
    fun headerDownloadValidatesTheRangeAndReadsOnlyTheFirstBytes() = runBlocking {
        val header = packageHeader("calendar")
        HeaderServer(status = 206, contentRange = "bytes 0-63/8192", body = header).use { s ->
            val got = downloadHeader("http://127.0.0.1:${s.port}/app")
            assertTrue(header.contentEquals(got))
            val full = download("http://127.0.0.1:${s.port}/app", 64)
            assertTrue(header.contentEquals(full))
            assertEquals(listOf("bytes=0-63", "bytes=0-63"), s.ranges)
        }
    }

    @Test
    fun aPartialResponseNeedsBytesFromZero() = runBlocking {
        val header = packageHeader("calendar")
        HeaderServer(status = 206, contentRange = "bytes 64-127/8192", body = header).use { s ->
            assertNull(downloadHeader("http://127.0.0.1:${s.port}/app"))
        }
    }

    @Test
    fun aWrongRangeStatusPutsNoHeader() = runBlocking {
        HeaderServer(status = 416, body = ByteArray(0)).use { s ->
            assertNull(downloadHeader("http://127.0.0.1:${s.port}/app"))
        }
    }

    @Test
    fun aTwoHundredStopsAtTheHeader() = runBlocking {
        val header = packageHeader("calendar")
        HeaderServer(status = 200, body = header, rest = ByteArray(1 shl 20), restDelayMs = 150).use { s ->
            val got = downloadHeader("http://127.0.0.1:${s.port}/app")
            assertTrue(header.contentEquals(got))
            assertTrue(s.restAttempted.await(2, TimeUnit.SECONDS))
            assertFalse(s.restSent)
        }
    }

    /** A package endpoint on localhost: optional Content-Range, plus a delayed tail for a 200 ignoring Range. */
    private class HeaderServer(
        private val status: Int,
        private val contentRange: String? = null,
        private val body: ByteArray,
        private val rest: ByteArray = ByteArray(0),
        private val restDelayMs: Long = 0,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        val ranges = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val restAttempted = CountDownLatch(1)
        @Volatile var restSent = false

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { handle(socket) }
                }
            }
        }

        private fun handle(socket: java.net.Socket) {
            runCatching {
                socket.use { s ->
                    val r = s.getInputStream().bufferedReader()
                    r.readLine()
                    val headers = generateSequence { r.readLine()?.ifEmpty { null } }
                        .associate { h -> h.substringBefore(":").lowercase() to h.substringAfter(":").trim() }
                    ranges += headers["range"]
                    val out = s.getOutputStream()
                    val head = buildString {
                        append("HTTP/1.1 $status ${if (status == 206) "Partial Content" else "X"}\r\n")
                        contentRange?.let { append("Content-Range: $it\r\n") }
                        append("Content-Length: ${body.size + rest.size}\r\nConnection: close\r\n\r\n")
                    }
                    out.write(head.toByteArray())
                    if (body.isNotEmpty()) { out.write(body); out.flush() }
                    if (rest.isNotEmpty()) {
                        if (restDelayMs > 0) Thread.sleep(restDelayMs)
                        try {
                            var off = 0
                            while (off < rest.size) {
                                val n = minOf(8192, rest.size - off)
                                out.write(rest, off, n)
                                out.flush()
                                off += n
                            }
                            restSent = true
                        } catch (_: IOException) {
                            restSent = false
                        } finally {
                            restAttempted.countDown()
                        }
                    }
                }
            }
        }

        override fun close() = server.close()
    }
}
