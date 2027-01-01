package tools.fmc.companion

import tools.fmc.companion.wire.KeyValueStore
import tools.fmc.companion.wire.LoaderState
import tools.fmc.companion.wire.PackageHeader
import tools.fmc.companion.wire.Stub
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PageValuesTest {
    @Test fun transfersAndReadsUseTheirOwnWatch() {
        val saved = mutableMapOf<String?, MutableMap<String, String?>>()
        val pages = WatchPages("first") { id ->
            val data = saved.getOrPut(id) { mutableMapOf() }
            LocalPages(data) { name, page -> data[name] = page }
        }
        val header = PackageHeader(0, "timer", 1, 10)
        pages.bundled.replace("timer", "one", header)
        val other = LoaderState(Stub(14, 4), null, emptyMap(), watchId = "second")
        pages.reconcile(other, "first")
        assertNull(pages.bundled.html("timer"))
        assertEquals("one", pages.forWatch("first").html("timer"))
        pages.bundled.replace("timer", "two", header)
        pages.forWatch("first").replace("timer", "updated", header)
        assertEquals("two", pages.bundled.html("timer"))
        pages.reconcile(other.copy(watchId = "first", apps = mapOf(1 to header)), "second")
        assertEquals("updated", pages.bundled.html("timer"))
        pages.forWatch("second").replace("timer", null)
        assertEquals("updated", pages.bundled.html("timer"))
        assertNull(pages.forWatch("second").html("timer"))
    }

    @Test fun oversizedFileStopsAfterOneExtraByte() {
        val limit = 1 shl 20
        assertEquals(limit, AppUpdates.readPackage(ByteArray(limit).inputStream())?.size)
        val input = ByteArray(limit + 100).inputStream()
        assertNull(AppUpdates.readPackage(input))
        assertEquals(99, input.available())
    }

    @Test fun pageBelongsToTheInstalledBuild() {
        val header = PackageHeader(0, "timer", 1, 10)
        val saved = mutableMapOf<String, String?>()
        fun reopen() = LocalPages(saved) { name, page -> saved[name] = page }
        val names = listOf("timer")
        val first = reopen()
        first.replace("timer", "a|b", header)
        assertTrue(first.storePageNames(names).isEmpty())
        val offline = reopen()
        assertEquals("a|b", offline.html("timer"))
        offline.reconcile(listOf(header))
        assertEquals("a|b", offline.html("timer"))
        offline.replace("timer", null)
        assertEquals(names, offline.storePageNames(names))
        for (apps in listOf(emptyList(), listOf(header.copy(crc = 11)), listOf(header.copy(version = 2)))) {
            offline.replace("timer", "page", header)
            offline.reconcile(apps)
            assertNull(reopen().html("timer"))
        }
    }

    @Test fun previewDoesNotReadOrChangeTheInstalledApp() {
        val dir = createTempDirectory().toFile()
        try {
            val store = KeyValueStore(dir)
            val installed = PageValues("weather", store, bundled = true, preview = false)
            val preview = PageValues("weather", store, bundled = false, preview = true)
            for (page in listOf(installed, preview)) {
                for (call in listOf("get", "set", "haptic")) assertTrue(page.allows(call))
                for (call in listOf("request", "headers", "setHeader", "login", "logout")) assertFalse(page.allows(call))
                assertFailsWith<Refused> { page.set("key", "Bearer abc") }
            }
            store.put("weather", "key", "Bearer abc".toByteArray())
            assertNull(installed.get("key"))
            installed.set("city", "London")
            assertNull(preview.get("city"))
            preview.set("city", "Madrid")
            assertEquals("Madrid", preview.get("city"))
            preview.set("city", "")
            assertNull(preview.get("city"))
            assertEquals("London", installed.get("city"))
        } finally { dir.deleteRecursively() }
    }
}
