package tools.fmc.companion.wire

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CardsTest {
    private fun card(o: JSONObject): Card = when {
        o.has("view") -> Card.View(o.getInt("view"))
        o.has("mapped") -> Card.Mapped(o.getInt("mapped"))
        else -> o.getJSONArray("widgets").let { a ->
            Card.Widgets(List(a.length()) { i -> a.getJSONObject(i).let { CardWidget(it.getInt("id"), it.getInt("param")) } })
        }
    }

    @Test fun cardListsMatchSdk() {
        val ok = Vectors.cards.getJSONArray("ok")
        for (i in 0 until ok.length()) {
            val o = ok.getJSONObject(i)
            val f = CardFormat.of(o.getString("device"))
            val l = o.getJSONObject("list")
            val cards = l.getJSONArray("cards")
            val list = CardList(l.getBoolean("wrap"), List(cards.length()) { card(cards.getJSONObject(it)) })
            assertContentEquals(hex(o.getString("hex")), f.encode(list))
            assertEquals(list, f.decode(hex(o.getString("hex"))))
        }
        val bad = Vectors.cards.getJSONArray("bad")
        for (i in 0 until bad.length()) {
            val b = bad.getJSONObject(i)
            assertFailsWith<CardError.Unreadable>(b.getString("hex")) { CardFormat.of(b.getString("device")).decode(hex(b.getString("hex"))) }
        }
    }

    @Test fun cardLimits() {
        val w = CardWidget(1)
        for (cards in listOf(List(9) { Card.View(1) }, listOf(Card.Widgets(emptyList())), listOf(Card.Widgets(List(5) { w })),
            listOf(Card.View(0)), listOf(Card.Mapped(1)), listOf(Card.Widgets(listOf(CardWidget(1, 256)))))) {
            assertFailsWith<CardError.Invalid> { CardFormat.PRO2.encode(CardList(false, cards)) }
        }
    }

    /** The watch's side of 0x906D under a session key. */
    private class CardWatch : Link {
        val key = ByteArray(16) { 5 }
        var stored = byteArrayOf(1, 0, 1, 2, 0xB2.toByte(), 0)
        var ack = 0
        private var handler: ((String, ByteArray) -> Unit)? = null
        private val parser = StockParser()
        override fun onNotify(handler: (String, ByteArray) -> Unit) { this.handler = handler }
        override suspend fun write(uuid: String, data: ByteArray) {
            assertEquals(Uuid.CMD_WRITE, uuid)
            val (cmd, p) = parser.feed(data, key) ?: return
            assertEquals(StockCmd.CARD_LIST, cmd)
            val get = p.contentEquals(byteArrayOf(0))
            if (!get && ack == 0) stored = p
            for (f in stockFrames(StockCmd.CARD_LIST_REP, if (get) stored else byteArrayOf(ack.toByte()), key)) handler?.invoke(Uuid.CMD_NOTIFY, f)
        }
    }

    @Test fun cardsReadAndWrite() = runBlocking {
        val w = CardWatch()
        val s = StockSession(w, key = w.key)
        val list = s.cards(CardFormat.PRO2)
        assertEquals(CardList(false, listOf(Card.View(0xB2))), list)
        val more = list.copy(cards = listOf(Card.Widgets(listOf(CardWidget(0x40, 1)))) + list.cards)
        assertEquals(more, s.setCards(more, CardFormat.PRO2))
        w.ack = 1
        assertFailsWith<CardError.Refused> { s.setCards(more, CardFormat.PRO2) }
        Unit
    }

    @Test fun tilesFillTwoRows() {
        fun at(vararg wide: Boolean) = CardFormat.places(wide.toList())?.map { listOf(it.col, it.row) }
        assertEquals(emptyList(), at())
        assertEquals(listOf(listOf(0, 0), listOf(1, 0), listOf(0, 1), listOf(1, 1)), at(false, false, false, false))
        assertEquals(listOf(listOf(0, 0), listOf(0, 1), listOf(1, 1)), at(true, false, false))
        // the watch leaves a wide one beside a small one, cut off
        assertEquals(listOf(listOf(0, 0), listOf(1, 0), listOf(0, 1)), at(false, true, false))
        assertEquals(null, at(true, true, false))
        assertEquals(null, at(false, false, false, false, false))
    }

    @Test fun wideTilesGoFirstWhenTheyWouldBeCutOff() {
        assertEquals(listOf(0, 1, 2), CardFormat.arrange(listOf(false, false, true)))
        assertEquals(listOf(1, 0), CardFormat.arrange(listOf(false, true)))
        assertEquals(listOf(1, 0, 2), CardFormat.arrange(listOf(false, true, false)))
        assertEquals(null, CardFormat.arrange(listOf(false, true, true)))
        assertEquals(null, CardFormat.arrange(listOf(false, false, false, true)))
    }

    @Test fun freeCells() {
        fun at(vararg wide: Boolean) = CardFormat.free(wide.toList()).map { listOf(it.col, it.row) }
        assertEquals(listOf(listOf(0, 0), listOf(1, 0), listOf(0, 1), listOf(1, 1)), at())
        assertEquals(listOf(listOf(1, 0), listOf(0, 1), listOf(1, 1)), at(false))
        assertEquals(listOf(listOf(0, 1), listOf(1, 1)), at(true))
        assertEquals(listOf(listOf(1, 1)), at(true, false))
        assertEquals(emptyList(), at(true, true))
    }

    @Test fun draggedTiles() {
        // ids from 100 are wide
        fun c(vararg ids: Int) = Card.Widgets(ids.map { CardWidget(it) })
        fun move(cards: List<Card>, card: Int, tile: Int, to: Int, at: Int?) = CardFormat.move(cards, card, tile, to, at) { it.id >= 100 }
        assertEquals(listOf(c(2, 1, 3)), move(listOf(c(1, 2, 3)), 0, 0, 0, 1))
        assertEquals(listOf(c(2, 3, 1)), move(listOf(c(1, 2, 3)), 0, 0, 0, null))
        assertEquals(listOf(c(2), c(3, 1)), move(listOf(c(1, 2), c(3)), 0, 0, 1, null))
        assertEquals(listOf(c(2), c(1, 3)), move(listOf(c(1, 2), c(3)), 0, 0, 1, 0))
        assertEquals(listOf(c(), c(3, 1)), move(listOf(c(1), c(3)), 0, 0, 1, null))
        assertEquals(listOf(c(), c(100, 1)), move(listOf(c(100), c(1)), 0, 0, 1, null))
        assertEquals(listOf(c(4), c(2, 3, 1, 5)), move(listOf(c(1), c(2, 3, 4, 5)), 0, 0, 1, 2))
        assertEquals(null, move(listOf(c(1), c(2, 3, 4, 5)), 0, 0, 1, null))
        assertEquals(null, move(listOf(c(1, 2, 3, 4), c(100, 101)), 0, 0, 1, 0))
        assertEquals(null, move(listOf(c(1), Card.View(5)), 0, 0, 1, null))
    }

    @Test fun screensAroundTheFace() {
        // "4 5|1 2 3": the face between 5 and 1
        fun strip(n: Int) = CardStrip.of((1..n).toList())
        fun text(s: CardStrip<Int>) = s.cards.take(s.face).joinToString(" ") + "|" + s.cards.drop(s.face).joinToString(" ")
        assertEquals("4 5|1 2 3", text(strip(5)))
        assertEquals("|", text(strip(0)))
        assertEquals("|1", text(strip(1)))
        assertEquals(listOf(1, 2, 3, 4, 5), strip(5).stored)
        assertEquals(listOf(4, 5, 1, 2, 3), (0 until 5).map(strip(5)::number))
        assertEquals("9 4 5|1 2 3", text(strip(5).add(9, true)))
        assertEquals("4 5|1 2 3 9", text(strip(5).add(9, false)))
        assertEquals("4|1 2 3", text(strip(5).remove(1)))
        assertEquals("5 4|1 2 3", text(strip(5).move(0, 1)))
        assertEquals("4|1 5 2 3", text(strip(5).move(1, 2)))
        assertEquals("3 4 5|1 2", text(strip(5).move(4, 0)))
        assertEquals("1 4 5|2 3", text(strip(5).move(2, -1)))
        assertEquals("5|1 2 3 4", text(strip(5).move(0, 5)))
        assertEquals("4|5 1 2 3", text(strip(5).step(1, true)))
        assertEquals("4 5 1|2 3", text(strip(5).step(2, false)))
        assertEquals("5 4|1 2 3", text(strip(5).step(0, true)))
        assertEquals("4 5|1 2 3", text(strip(5).step(0, false)))
    }
}
