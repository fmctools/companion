package tools.fmc.companion.wire

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

/** As ios/WireKit ThumbnailTests.swift. */
class ThumbnailTest {
    @Test fun aodThumbnailIsTheAlwaysOnScreens() {
        fun px(v: Int) = IntArray(16 * 4) { if (it % 4 == 3) 255 else v }
        fun screen(tag: Int, i: Int) = FaceNode(tag).apply {
            subs = listOf(FaceNode(TAG_PREVIEW).apply {
                subs = listOf(FaceNode(0x08).apply { prefix = ByteArray(5); refType = 0x01; images = listOf(i) })
            })
        }
        val res = mutableListOf(encodePixels(px(0), 4, 4, 4), encodePixels(px(255), 4, 4, 4))
        val name = "Thumb".toByteArray() + ByteArray(11)
        val both = buildBin(FaceBin(name, listOf(screen(0x21, 0), screen(TAG_AOD, 1)), res))
        assertContentEquals(px(255), (aodThumbnail(both) as Thumbnail.Rgba).px)
        assertNull(aodThumbnail(buildBin(FaceBin(name, listOf(screen(0x21, 0)), res))))
    }
}
