package tools.fmc.companion.wire

// Which watch, on which firmware, a face is safe on (fmc_frontend editor/core/format/compat.ts assertWatchCompat):
// by its procedural widgets (0x82 with a 0x5c body), and on a Watch Pro 2 by the Watch 3 Pro's image formats.
// Port of ios/WireKit Compat.swift, which says why it reads the raw bytes.

/** The stub release that draws widget types 4…7 on a Watch Pro 2 (`PRO2_FACES_STUB`). */
const val PRO2_FACES_STUB = 12L

/** Decoded bytes a screen is known to load on a Watch Pro 2 (`PRO2_TESTED_BYTES`); not its limit, which is unknown. */
const val PRO2_TESTED_BYTES = 1_955_000

/** [hasImages]: the firmware's first-image lookup finds a list, so it creates a type 4. */
data class ProcWidget(val type: Int, val hasImages: Boolean)

/** `procWidgets`: the widgets as the firmware would read them; null when the tree can't be walked. */
fun procWidgets(d: ByteArray): List<ProcWidget>? {
    // past the end reads as 0, where the site's typed array reads undefined: no compare below tells them apart
    fun b(o: Int) = if (o < d.size) d[o].toInt() and 0xFF else 0
    fun u16(o: Int) = b(o) or (b(o + 1) shl 8)
    val found = mutableListOf<ProcWidget>()

    fun widget(at: Int, len: Int) {
        val body = at + 3
        // the firmware's search: it steps into a tag with bit 0x20 and over any other
        var i = 0
        while (len > 3 && i < len && body + i + 2 < d.size) {
            val p = body + i
            val n = u16(p + 1)
            if (b(p) == 0x5c && len - i >= n + 3) {
                // body+0 is the struct: its list sits at +0x15 of the node, inside it or past its end
                val list = b(body + 0x15)
                val count = b(body + 0x16)
                val hasImages = b(body) != 0x01 || (count != 0 && list and 0xF != 0 && (list shr 5) in listOf(0, 1, 3))
                found += ProcWidget(u16(p + 3), hasImages)
                return
            }
            i += 3 + if (b(p) and 0x20 != 0) 0 else n
        }
    }

    // layers of a screen or a group; the root's children are screens. false: it doesn't walk
    fun walk(from: Int, end: Int, root: Boolean = false): Boolean {
        var at = from
        while (at < end) {
            if (at + 3 > end) return false
            val next = at + 3 + u16(at + 1)
            if (next > end) return false
            val tag = b(at)
            if (tag == 0x82) widget(at, next - at - 3)
            else if ((tag == 0x68 || root && (tag == 0x21 || tag == TAG_AOD)) && !walk(at + 3, next)) return false
            at = next
        }
        return true
    }

    if (d.size < 2 * FACE_HEADER + 3 || b(FACE_HEADER) != TAG_ROOT) return null
    val end = FACE_HEADER + 3 + u16(FACE_HEADER + 1)
    if (end > d.size - FACE_HEADER || !walk(FACE_HEADER + 3, end, root = true)) return null
    return found
}

/** `stockSafe`: safe on [device] without a stub that draws the Watch 3 Pro's widgets. */
internal fun stockSafe(w: ProcWidget, device: String?) = when {
    w.type <= 3 -> true
    device == "watch_3_pro" -> w.type <= 7
    // a Watch Pro 2 drops an imageless type 4 in the parser, before it gets to the table
    else -> device == "watch_pro_2" && w.type == 4 && !w.hasImages
}

/** `drawnFormats`: the colour formats of everything a screen can draw, the face picker's thumbnail left out. */
internal fun drawnFormats(screen: FaceNode, res: List<FaceResource>): Set<Int> {
    val formats = mutableSetOf<Int>()
    fun walk(n: FaceNode) {
        if (n.tag == TAG_PREVIEW) return
        n.images?.forEach { formats += res[it].cf }
        n.subs?.forEach(::walk)
    }
    walk(screen)
    return formats
}

/** `unpackedBytes`: a screen with A8 (14) and ETC2 (28) as cf 5, which is how a Watch Pro 2 holds them. */
internal fun unpackedBytes(screen: FaceNode, res: List<FaceResource>) =
    screenBytes(screen, res.map { if (it.cf == 14 || it.cf == 28) FaceResource(5, it.w, it.h, ByteArray(0)) else it })

/**
 * `assertWatchCompat`: why this face would restart this watch, on its firmware, in a loop; null when it can go.
 * [device]: [watchDevice]'s id. [stub] is asked only when the answer depends on it (a Watch 3 Pro widget on a Watch
 * Pro 2); null counts as stock. Run it on the bytes that go out, after [fitForWatch] and [checkFace].
 */
suspend fun watchCompat(bin: ByteArray, device: String?, stub: suspend () -> Long?): FaceRefusal? {
    val widgets = procWidgets(bin) ?: return FaceRefusal.NotAWatchface
    widgets.firstOrNull { it.type > 7 }?.let { return FaceRefusal.UnknownWidget(it.type) }
    widgets.firstOrNull { !stockSafe(it, device) }?.let {
        val version = if (device == "watch_pro_2") stub() else null
        if ((version ?: 0) < PRO2_FACES_STUB) return FaceRefusal.Pro3Widget(it.type)
    }
    if (device != "watch_pro_2") return null
    val face = runCatching { parseBin(bin) }.getOrNull() ?: return FaceRefusal.NotAWatchface
    // nobody has seen what a Watch Pro 2 does with A8, thumbnail included: refused whatever the stub
    if (face.resources.any { it.cf == 14 }) {
        val need = face.screens.maxOfOrNull { unpackedBytes(it, face.resources) } ?: 0
        return FaceRefusal.Pro2A8(need.takeIf { it > PRO2_TESTED_BYTES })
    }
    for (s in face.screens) {
        if (28 !in drawnFormats(s, face.resources)) continue
        val bytes = unpackedBytes(s, face.resources)
        if (bytes > PRO2_TESTED_BYTES) return FaceRefusal.Pro2Etc2(bytes)
    }
    return null
}
