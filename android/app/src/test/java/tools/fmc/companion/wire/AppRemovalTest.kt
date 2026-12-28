package tools.fmc.companion.wire

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRemovalTest {
    private val app = PackageHeader(0, "dial", 3, 42)
    private val selected = LoaderState(Stub(29, 4), null, mapOf(1 to app), watchId = "A")
    private val face = FigosApp("dial", "Dial", 1200, 3)
    private val figos = selected.copy(apps = emptyMap(), figos = true, figosApps = listOf(face))

    @Test fun requiresTheOriginalWatchAndLoaderType() {
        assertFalse(selected.matchesRemoval("B", selected, 1, "dial"))
        assertFalse(selected.copy(watchId = null).matchesRemoval(null, selected, 1, "dial"))
        assertFalse(selected.matchesRemoval("A", null, 1, "dial"))
        assertFalse(selected.matchesRemoval("A", selected.copy(figos = true), 1, "dial"))
        assertFalse(figos.matchesRemoval("A", figos.copy(figos = false), FIGOS_SLOT, "dial"))
    }

    @Test fun requiresTheSameAppHeaderInTheSameSlot() {
        fun matches(vararg apps: Pair<Int, PackageHeader>) =
            selected.matchesRemoval("A", selected.copy(apps = mapOf(*apps)), 1, "dial")
        assertTrue(matches(1 to app))
        assertFalse(matches())
        assertFalse(matches(2 to app))
        assertFalse(matches(1 to app.copy(name = "other")))
        assertFalse(matches(1 to app.copy(version = 4)))
        assertFalse(matches(1 to app.copy(crc = 99)))
        val loader = selected.copy(apps = mapOf(1 to app.copy(kind = 1)))
        assertFalse(loader.matchesRemoval("A", loader, 1, "dial"))
    }

    @Test fun figosUsesPackageIdVersionAndSizeEvenForFaces() {
        fun matches(apps: List<FigosApp>?) =
            figos.matchesRemoval("A", figos.copy(figosApps = apps), FIGOS_SLOT, "dial")
        assertTrue(matches(listOf(face.copy(id = "other"), face.copy(running = true))))
        assertFalse(matches(null))
        assertFalse(matches(emptyList()))
        assertFalse(matches(listOf(face.copy(id = "other"))))
        assertFalse(matches(listOf(face.copy(version = 4))))
        assertFalse(matches(listOf(face.copy(bytes = 1201))))
        assertFalse(matches(listOf(face, face)))
        assertFalse(figos.matchesRemoval("A", figos, 1, "dial"))
    }
}
