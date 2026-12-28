package tools.fmc.companion

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tools.fmc.companion.wire.Card
import tools.fmc.companion.wire.CardList

class WidgetWatchTest {
    private val model = WidgetsModel
    private val layout = CardList(false, listOf(Card.View(1)))

    @AfterTest fun reset() = model.selectWatch(null, "watch_pro_2")

    private fun edit(id: String?) {
        model.selectWatch(id, "watch_pro_2")
        model.show(layout)
        model.add(Card.View(2), 1)
        assertTrue(model.changed)
    }

    @Test fun sameWatchKeepsDraft() {
        edit("A")
        val draft = model.draft
        model.selectWatch("A", "watch_pro_2")
        assertEquals(layout, model.onWatch)
        assertEquals(draft, model.draft)
    }

    @Test fun sameModelAndLayoutOnAnotherWatchCannotMatchSaveBaseline() {
        edit("A")
        model.selectWatch("B", "watch_pro_2")
        assertNull(model.onWatch)
        assertTrue(model.cards.isEmpty())
    }

    @Test fun unknownWatchesCannotShareDrafts() {
        edit(null)
        model.selectWatch(null, "watch_pro_2")
        assertNull(model.onWatch)
        assertTrue(model.cards.isEmpty())
    }

    @Test fun changedModelClearsDraft() {
        edit("A")
        model.selectWatch("A", "watch_3_pro")
        assertNull(model.onWatch)
        assertTrue(model.cards.isEmpty())
    }
}
