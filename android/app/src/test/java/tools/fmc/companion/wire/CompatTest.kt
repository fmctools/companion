package tools.fmc.companion.wire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** face-compat-vectors.json, as ios/WireKit CompatTests.swift. */
class CompatTest {
    private fun kind(r: FaceRefusal?) = when (r) {
        null -> null
        FaceRefusal.NotAWatchface -> "unreadable"
        is FaceRefusal.UnknownWidget -> "unknownWidget"
        is FaceRefusal.Pro3Widget -> "pro3Widget"
        is FaceRefusal.Pro2A8 -> "a8"
        is FaceRefusal.Pro2Etc2 -> "etc2Heavy"
        else -> r.toString()
    }

    @Test fun refusesAsTheSite() = runBlocking {
        val v = Vectors.compat
        assertEquals(PRO2_FACES_STUB, v.getLong("minStub"))
        assertEquals(PRO2_TESTED_BYTES, v.getInt("testedBytes"))
        val faces = v.getJSONArray("faces")
        val wrong = mutableListOf<String>()
        for (i in 0 until faces.length()) {
            val f = faces.getJSONObject(i)
            val name = f.getString("name")
            val bin = hex(f.getString("hex"))
            val want = f.optJSONArray("widgets")?.let { a ->
                (0 until a.length()).map { a.getJSONObject(it).let { w -> ProcWidget(w.getInt("type"), w.getBoolean("hasImages")) } }
            }
            if (procWidgets(bin) != want) wrong += "$name widgets: ${procWidgets(bin)}"
            val checks = f.getJSONArray("checks")
            for (j in 0 until checks.length()) {
                val c = checks.getJSONObject(j)
                val device = if (c.isNull("device")) null else c.getString("device")
                val stub = if (c.isNull("stub")) null else c.getLong("stub")
                val refuse = c.optJSONObject("refuse")
                var asked = false
                val r = watchCompat(bin, device) { asked = true; stub }
                val detail = when (r) {
                    is FaceRefusal.UnknownWidget -> r.type == refuse?.getInt("type")
                    is FaceRefusal.Pro3Widget -> r.type == refuse?.getInt("type")
                    is FaceRefusal.Pro2A8 -> r.heavyBytes == refuse?.takeIf { it.getBoolean("heavy") }?.getInt("bytes")
                    is FaceRefusal.Pro2Etc2 -> r.bytes == refuse?.getInt("bytes")
                    else -> true
                }
                if (kind(r) != refuse?.getString("kind") || asked != c.getBoolean("asked") || !detail)
                    wrong += "$name $device stub $stub: $r asked $asked"
            }
        }
        assertEquals(emptyList(), wrong)
    }
}
