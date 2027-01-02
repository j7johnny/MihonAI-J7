package mihonai.translation.ocr

import mihonai.translation.layout.Box
import mihonai.translation.layout.TextInk
import mihonai.translation.render.PageEraser
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 被圖片的上緣或下緣切到的字。條漫的來源把一長條切成好幾張圖，對話框常被切成上下兩半：
 * 只看得到半個字時讀出來、翻出來都不對。這裡只是把它們記下來；這一頁照樣翻、照樣畫，
 * 下一張圖接得上時才換成接起來翻的（見 [mihonai.translation.render.Seam]）。
 *
 * 字只是靠近邊緣不算（偵測框本來就比字大一圈、又被限制在圖裡，一般漫畫的旁白也常貼著頁緣），要有下面其中一種證據：
 * 1. 筆畫真的碰到最邊緣那一列；
 * 2. 這塊字和邊緣之間有一排被切斷的筆畫：切口穿過下一行字的中間，那半行矮到偵測不到，這塊字看起來是完整的
 *    （用真的條漫切出來量，被切到的句子有一半是這種）；
 * 3. 字就在邊緣旁邊，而它的對話框到邊緣都沒有封口（剛好切在兩行字、兩個字中間）。
 *    一般漫畫裡對話框被頁緣切掉、字又貼著頁緣時也會符合，所以這只是「可能」，接不接得上由 Seam 再確認。
 *
 * 只看底色乾淨的字：畫在圖畫上的字分不出邊緣那些點是筆畫還是圖畫。
 */
internal object CutText {

    /** 偵測框離邊緣這麼近算貼著（和 [PageReader.shifted] 一樣）。 */
    private const val TOUCH = 2

    /** 邊緣那一列至少要有這麼多點是筆畫。 */
    private const val MIN_INK = 2

    /** 整列幾乎都是：那是貼著邊緣的框線，不是筆畫。 */
    private const val MAX_INK_RATIO = 0.9f

    /** 字和邊緣之間有這麼大比例是底色，才算對話框沒有封口。 */
    private const val OPEN_RATIO = 0.8f

    /** 字離邊緣不到這麼多行高，中間才可能是被切掉一半的一行。 */
    private const val HALF_LINE = 1.3f

    /** 邊緣那一列至少有這麼多筆被切斷的筆畫才算一行字：對話框的框線穿過邊緣只有一兩處。 */
    private const val MIN_STROKES = 4

    /** 被上緣、下緣切到的每一塊字的範圍（[TextBlock.box]）。 */
    class Found(val top: List<Box>, val bottom: List<Box>)

    fun find(image: Pixels, blocks: List<TextBlock>) = Found(
        blocks.filter { isCut(image, it, atTop = true) }.map { it.box },
        blocks.filter { isCut(image, it, atTop = false) }.map { it.box },
    )

    private fun isCut(image: Pixels, block: TextBlock, atTop: Boolean): Boolean {
        val size = glyphSize(block)
        val gap = if (atTop) block.box.top else image.height - block.box.bottom
        if (gap > size * HALF_LINE) return false
        val background = background(image, block, size) ?: return false
        if (!PageEraser.isFlat(image, block.corners, background)) return false

        val touching = block.lines.filter { (if (atTop) it.box.top else image.height - it.box.bottom) <= TOUCH }
        if (touching.any { hasInk(image, it.box, atTop, background) }) return true
        if (hasCutLine(image, block.box, size, atTop, background)) return true

        if (gap > size / 2) return false
        val bubble = block.bubble ?: return false
        // 對話框的偵測框沒有文字的準，放寬一點
        val margin = if (atTop) bubble.top else image.height - bubble.bottom
        return margin <= max(TOUCH, size / 2) && isOpen(image, block.box, atTop, background)
    }

    /**
     * 最邊緣那一列，在這一行字的左右範圍裡有沒有筆畫。要連著裡面那一列也是：筆畫是穿過邊緣的，不會只有一列。
     * 不是筆畫的：一路畫到這一行另一頭外面的直線（格線）；從旁邊伸進來的（掃描的黑邊、沿著邊緣的框線）。
     */
    private fun hasInk(image: Pixels, line: TextBox, atTop: Boolean, background: Int): Boolean {
        val left = max(0, floor(line.left).toInt())
        val right = min(image.width, ceil(line.right).toInt())
        val edge = if (atTop) 0 else image.height - 1
        val inner = (if (atTop) 1 else image.height - 2).coerceIn(0, image.height - 1)
        val beyond = (if (atTop) ceil(line.bottom).toInt() else floor(line.top).toInt() - 1).coerceIn(
            0,
            image.height - 1,
        )
        fun isInk(x: Int, y: Int) = !PageEraser.near(image.argb[y * image.width + x], background)
        if (listOf(left - 1, right).any { it in 0 until image.width && isInk(it, edge) }) return false
        val ink = (left until right).count { x -> isInk(x, edge) && isInk(x, inner) && !isInk(x, beyond) }
        return ink >= MIN_INK && ink < (right - left) * MAX_INK_RATIO
    }

    /**
     * 這塊字和邊緣之間有被切掉一半的一行字：最邊緣那一列（連著裡面那一列）有一排被切斷的筆畫。
     * 不是的：中間隔著一條橫線（對話框在這張圖裡封口了，邊緣的是外面的圖畫）；很寬的一段、或一路連到這塊字的範圍外面
     * （沿著邊緣的框線、從旁邊伸進來的圖畫）；只有一兩處（對話框的框線穿過邊緣）。
     */
    private fun hasCutLine(image: Pixels, text: Box, size: Int, atTop: Boolean, background: Int): Boolean {
        val box = text.clip(image.width, image.height)
        val left = max(0, box.left - size / 2)
        val right = min(image.width, box.right + size / 2)
        fun isInk(x: Int, y: Int) = !PageEraser.near(image.argb[y * image.width + x], background)

        /** 這一列在 [from] 到 [to] 之間，每一段連著的筆畫：(從哪裡, 到哪裡)。 */
        fun runs(from: Int, to: Int, ink: (Int) -> Boolean): List<Pair<Int, Int>> {
            val found = ArrayList<Pair<Int, Int>>()
            var start = -1
            for (x in from..to) {
                val on = x < to && ink(x)
                if (on && start < 0) start = x
                if (!on && start >= 0) {
                    found += start to x
                    start = -1
                }
            }
            return found
        }

        val between = if (atTop) 0 until box.top else box.bottom until image.height
        val closed = between.any { y ->
            runs(box.left, box.right) { isInk(it, y) }.any { (from, to) -> to - from > size * 2 }
        }
        if (closed) return false
        val edge = if (atTop) 0 else image.height - 1
        val inner = (if (atTop) 1 else image.height - 2).coerceIn(0, image.height - 1)
        val strokes = runs(left, right) { isInk(it, edge) && isInk(it, inner) }
            .count { (from, to) -> from > left && to < right && to - from <= size }
        return strokes >= MIN_STROKES
    }

    /** 從字到邊緣，一欄一欄看過去都是底色：中間沒有框線擋著。偵測框貼著邊緣時也要看最邊緣那幾列，框線可能就畫在那裡。 */
    private fun isOpen(image: Pixels, text: Box, atTop: Boolean, background: Int): Boolean {
        val box = text.clip(image.width, image.height)
        val rows = if (atTop) {
            0 until min(image.height, max(box.top, TOUCH + 1))
        } else {
            max(0, min(box.bottom, image.height - TOUCH - 1)) until image.height
        }
        val clear = (box.left until box.right).count { x ->
            rows.all { y -> PageEraser.near(image.argb[y * image.width + x], background) }
        }
        return clear >= box.width * OPEN_RATIO
    }

    /** 這塊字四周的底色。 */
    private fun background(image: Pixels, block: TextBlock, size: Int): Int? {
        val box = block.box.clip(image.width, image.height)
        if (box.isEmpty) return null
        val region = box.inflate(max(4, size / 3)).clip(image.width, image.height)
        val pixels = IntArray(region.width * region.height)
        for (y in 0 until region.height) {
            val from = (region.top + y) * image.width + region.left
            image.argb.copyInto(pixels, y * region.width, from, from + region.width)
        }
        val inner = Box(box.left - region.left, box.top - region.top, box.right - region.left, box.bottom - region.top)
        return TextInk.sample(pixels, region.width, inner)?.background
    }

    /** 一個字大約多大：每一行比較短的那一邊，取中間的。 */
    private fun glyphSize(block: TextBlock): Int {
        val sizes = block.lines.map { min(it.box.width, it.box.height) }.sorted()
        return max(1, sizes[sizes.size / 2].toInt())
    }
}
