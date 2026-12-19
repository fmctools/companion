package tools.fmc.companion.wire

import java.io.File
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

/** app-catalog-vectors.json (tools/app-catalog-vectors.ts, the site's resolveCatalog), as iOS AppCatalogTests.swift. */
class AppCatalogTest {
    @Test fun catalogAsTheSite() {
        val cases = JSONArray(File(System.getProperty("vectors"), "app-catalog-vectors.json").readText())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val e = c.getJSONObject("expect")
            val got = resolveCatalog(c.getString("name"), c.getString("slug"), c.getString("summary"), c.getString("description"))
            assertEquals(c.getString("name"), e.getString("category"), got.category.id)
            assertEquals(c.getString("name"), e.getString("companion"), got.companion.id)
            assertEquals(c.getString("name"), e.optString("companionUrl").ifEmpty { null }, got.companionUrl)
        }
    }
}
