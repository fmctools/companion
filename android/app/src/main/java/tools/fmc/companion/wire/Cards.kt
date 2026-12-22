package tools.fmc.companion.wire

// The cards left of the watch face (what Nothing X calls widgets): stock command 0x906D, port of cmf-watch-sdk
// src/wp2apps/cards.py; docs/recon.md "Widget cards" there. One list, read and written whole. It needs the stock
// session, as the dial list does: the watch doesn't take it under K. Port of ios/WireKit Cards.swift.

/** A tile on a card. [param] belongs to the widget: the app slot + 1 for [CardFormat.appWidget], 0 its "Apps" tile. */
data class CardWidget(val id: Int, val param: Int = 0)

sealed class Card {
    /** 1..4 tiles. */
    data class Widgets(val widgets: List<CardWidget>) : Card()

    /** A whole stock view, or a watch app's page. */
    data class View(val view: Int) : Card()

    /** Watch 3 Pro: a stock view by the number its firmware maps to one. */
    data class Mapped(val key: Int) : Card()
}

/** [wrap]: the pages wrap around. */
data class CardList(val wrap: Boolean, val cards: List<Card>) {
    companion object {
        const val MAX_CARDS = 8
        const val MAX_WIDGETS = 4
    }
}

data class TilePlace(val col: Int, val row: Int, val wide: Boolean)

sealed class CardError(message: String) : Exception(message) {
    /** A reply this app can't read whole: writing the list back would lose the rest. */
    data object Unreadable : CardError("unreadable card list")

    /** More cards, tiles or a larger number than the watch takes. */
    data object Invalid : CardError("invalid card list")
    data object Refused : CardError("the watch refused the card list")
}

/** How a model writes the list (`Wire` in cards.py, `Fmt` in its fw/wp2-core/src/cards.rs). */
enum class CardFormat(
    private val paramBytes: Int,
    /** The stub's own widget: a watch app's card, or the Apps menu. */
    val appWidget: Int,
    /** `pageView + slot`: that app as a whole page. */
    val pageView: Int,
    private val mapped: Boolean,
    /** How many cards the pager shows: the Watch Pro 2 stores 8 and shows 7. */
    val shown: Int,
    /** The grid on the 466 px panel: where it starts, a small tile's side, the gap. */
    val origin: Int, val tile: Int, val gap: Int,
    /** The first stub with the app widget. */
    val appStub: Long,
) {
    PRO2(1, 0x40, 0xF8, false, 7, 61, 166, 12, 5),
    PRO3(2, 0x18, 0x151, true, 8, 46, 180, 14, 32);

    /** `01 ‖ wrap ‖ count ‖ cards`: the set request, and a get's reply. */
    fun encode(list: CardList): ByteArray {
        if (list.cards.size > CardList.MAX_CARDS) throw CardError.Invalid
        return buf {
            u8(1); u8(if (list.wrap) 1 else 0); u8(list.cards.size)
            for (card in list.cards) when (card) {
                is Card.Widgets -> {
                    if (card.widgets.size !in 1..CardList.MAX_WIDGETS) throw CardError.Invalid
                    u8(1); u8(card.widgets.size)
                    for (w in card.widgets) {
                        if (w.id !in 0..0xFF || w.param !in 0 until (1 shl 8 * paramBytes)) throw CardError.Invalid
                        u8(w.id); u8(w.param and 0xFF)
                        if (paramBytes == 2) u8(w.param shr 8)
                    }
                }
                is Card.View -> {
                    if (card.view !in 1..0xFFFF) throw CardError.Invalid
                    u8(2); u8(card.view and 0xFF); u8(card.view shr 8)
                }
                is Card.Mapped -> {
                    if (!mapped || card.key !in 0..0xFFFF) throw CardError.Invalid
                    u8(3); u8(card.key and 0xFF); u8(card.key shr 8)
                }
            }
        }
    }

    fun decode(reply: ByteArray): CardList {
        fun u8(i: Int) = reply.getOrNull(i)?.toInt()?.and(0xFF) ?: throw CardError.Unreadable
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        if (u8(0) != 1) throw CardError.Unreadable
        val wrap = u8(1) != 0
        val size = 1 + paramBytes
        var at = 3
        val cards = List(u8(2)) {
            val kind = u8(at)
            when {
                kind == 1 -> {
                    val n = u8(at + 1)
                    val first = at + 2
                    at = first + size * n
                    Card.Widgets(List(n) { k ->
                        val i = first + size * k
                        CardWidget(u8(i), if (paramBytes == 2) u16(i + 1) else u8(i + 1))
                    })
                }
                kind == 2 || kind == 3 && mapped -> {
                    val v = u16(at + 1)
                    at += 3
                    if (kind == 2) Card.View(v) else Card.Mapped(v)
                }
                else -> throw CardError.Unreadable
            }
        }
        return CardList(wrap, cards)
    }

    companion object {
        /** [device]: `watchDevice`'s id. */
        fun of(device: String) = if (device == "watch_3_pro") PRO3 else PRO2

        /**
         * Where the watch puts each tile (wide or not) of a card: two rows in list order, a wide one ends its row. It
         * doesn't move down after a lone small one: it runs off the screen there. null: more than two rows.
         */
        fun places(wide: List<Boolean>): List<TilePlace>? {
            if (wide.size > CardList.MAX_WIDGETS) return null
            var col = 0
            var row = 0
            return wide.map { w ->
                if (row > 1) return null
                TilePlace(col, row, w).also { if (w || col > 0) { col = 0; row++ } else col = 1 }
            }
        }

        /** The order nearest to this one that the watch shows whole: as it is, or the wide ones first. null: too many tiles. */
        fun arrange(wide: List<Boolean>): List<Int>? = listOf(wide.indices.toList(), wide.indices.sortedByDescending { wide[it] })
            .firstOrNull { order -> places(order.map { wide[it] })?.none { it.wide && it.col > 0 } == true }

        /** The small cells left on a card, the one the watch fills next first. */
        fun free(wide: List<Boolean>): List<TilePlace> {
            val taken = places(wide) ?: return emptyList()
            return listOf(0 to 0, 1 to 0, 0 to 1, 1 to 1).filter { (col, row) -> taken.none { it.row == row && (it.wide || it.col == col) } }
                .map { (col, row) -> TilePlace(col, row, false) }
        }

        /**
         * A tile dragged to another place: before tile [at] of card [to], or behind its last one (null). On a card
         * without room it swaps with the tile it is dropped on. null: it fits neither way.
         */
        fun move(cards: List<Card>, card: Int, tile: Int, to: Int, at: Int?, isWide: (CardWidget) -> Boolean): List<Card>? {
            val src = (cards.getOrNull(card) as? Card.Widgets)?.widgets ?: return null
            val dst = (cards.getOrNull(to) as? Card.Widgets)?.widgets ?: return null
            val w = src.getOrNull(tile) ?: return null
            fun arranged(ws: List<CardWidget>) = arrange(ws.map(isWide))?.map { ws[it] }
            fun List<CardWidget>.with(i: Int?) = toMutableList().also { it.add(minOf(i ?: size, size), w) }
            fun put(vararg new: Pair<Int, List<CardWidget>>) = cards.toMutableList().also { new.forEach { (i, ws) -> it[i] = Card.Widgets(ws) } }
            val rest = src.filterIndexed { i, _ -> i != tile }
            if (card == to) return arranged(rest.with(at))?.let { put(to to it) }
            arranged(dst.with(at))?.let { return put(card to rest, to to it) }
            val other = at?.let(dst::getOrNull) ?: return null
            val a = arranged(src.toMutableList().also { it[tile] = other }) ?: return null
            val b = arranged(dst.toMutableList().also { it[at] = w }) ?: return null
            return put(card to a, to to b)
        }
    }
}

/**
 * The cards as the watch's screens lie: a ring with the face in it. Right of the face come the list's first cards, left of it
 * the last ones; which side a card in the middle is drawn on is only the page's choice. Both watches do so whatever [CardList.wrap] says (emulator). [cards] go from left to right, the
 * face not counted; [face] of them are left of it.
 */
data class CardStrip<T>(val cards: List<T>, val face: Int) {
    /** The list's order. */
    val stored get() = cards.drop(face) + cards.take(face)

    /** A card's number in that order, from 1. */
    fun number(i: Int) = (if (i >= face) i - face else cards.size - face + i) + 1

    fun remove(i: Int) = CardStrip(cards.filterIndexed { k, _ -> k != i }, if (i < face) face - 1 else face)

    /** At the strip's left or right end. */
    fun add(card: T, left: Boolean) = if (left) CardStrip(listOf(card) + cards, face + 1) else CardStrip(cards + card, face)

    /** To the place of card [to], on its side of the face; -1 and `cards.size` are the ends. */
    fun move(i: Int, to: Int): CardStrip<T> {
        val rest = remove(i)
        val at = if (to >= cards.size) rest.cards.size else maxOf(to, 0)
        return CardStrip(rest.cards.toMutableList().also { it.add(at, cards[i]) }, rest.face + if (to < face) 1 else 0)
    }

    /** One place to the left or right, over the face too. */
    fun step(i: Int, right: Boolean): CardStrip<T> {
        if (i == if (right) face - 1 else face) return copy(face = if (right) face - 1 else face + 1)
        val j = if (right) i + 1 else i - 1
        return if (j in cards.indices) copy(cards = cards.toMutableList().also { it[i] = cards[j]; it[j] = cards[i] }) else this
    }

    companion object {
        fun <T> of(stored: List<T>): CardStrip<T> {
            val right = (stored.size + 1) / 2
            return CardStrip(stored.drop(right) + stored.take(right), stored.size - right)
        }
    }
}

suspend fun StockSession.cards(format: CardFormat): CardList = format.decode(cardsRequest(bytes(0)))

/** Replaces the list, then reads it back: the ack is `00` whatever the watch kept. */
suspend fun StockSession.setCards(list: CardList, format: CardFormat): CardList {
    if (cardsRequest(format.encode(list)).firstOrNull()?.toInt() != 0) throw CardError.Refused
    return cards(format)
}

private suspend fun StockSession.cardsRequest(p: ByteArray): ByteArray {
    inbox.drain()
    send(StockCmd.CARD_LIST, p)
    return next(setOf(StockCmd.CARD_LIST_REP)).second
}
