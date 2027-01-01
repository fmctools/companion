package tools.fmc.companion

import kotlin.test.Test
import kotlin.test.assertEquals

class AppOrderTest {
    @Test fun movingARowKeepsEveryAppOnTheWatchInTheSavedOrder() {
        val apps = listOf("clock", "timer", "weather", "notes").mapIndexed { i, name ->
            WatchApp(name, slot = i)
        }
        assertEquals(
            listOf("clock", "weather", "notes", "timer"),
            AppOrder.moved(apps, 1, 3, listOf("clock", "timer", "weather", "notes")),
        )
    }
}
