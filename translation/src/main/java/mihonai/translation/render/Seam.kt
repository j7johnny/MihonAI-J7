package mihonai.translation.render

import mihonai.translation.PageTranslation
import mihonai.translation.TranslatedBlock
import mihonai.translation.layout.Box
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.TextBlock
import mihonai.translation.ocr.TextBox
import mihonai.translation.vision.BubbleDetector
import mihonai.translation.vision.Patch
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 條漫的一句話被切成上下兩張圖時，把上一張的最下面和下一張的最上面接成一帶，當成一張小圖讀字、翻譯、畫上譯文，
 * 再從接縫切開，各自貼回自己那一張圖，取代兩張圖各自翻的那半句。
 *
 * 每張圖自己的結果不變（只看那張圖的內容，半句也照翻）；接縫的另外存，接不起來時就只是沒有它，和以前一樣。
 * 這裡是像素和座標的部分，不依賴 Android。
 */
internal object Seam {

    /** 被切到的字四周多留圖片寬度的幾分之一：對話框比字大一圈。 */
    private const val MARGIN = 6

    /** 貼回去時，隔這麼近的改動合成一塊。 */
    private const val GAP = 16

    /** 兩個範圍重疊到這個比例（和小的那個比）算是同一個地方的字。 */
    private const val MIN_OVERLAP = 0.3f

    /** 接縫上下兩列至少要有這麼多點不是底色，而且其中這麼大比例上下一樣，才算同一條切出來的。 */
    private const val MIN_CONTENT = 2
    private const val MIN_SAME = 0.7f

    /**
     * 一張圖靠接縫的那一邊。[cut] 是被接縫切到的字；[done] 是其他的字，它們是完整的，那張圖自己翻就好
     * （都是那張圖上的座標）。
     */
    class Edge(val width: Int, val height: Int, val cut: List<Box>, val done: List<Box>) {
        companion object {
            fun top(page: PageTranslation) = of(page, page.cutTop)

            fun bottom(page: PageTranslation) = of(page, page.cutBottom)

            private fun of(page: PageTranslation, cut: List<Box>) =
                Edge(page.width, page.height, cut, page.blocks.map { it.box } - cut.toSet())
        }
    }

    /** 接起來的那一帶：前 [above] 列來自上一張圖的最下面，其餘來自下一張圖的最上面。 */
    class Band(val pixels: Pixels, val above: Int)

    /** 接縫的結果用兩張圖的鑰匙一起決定：同一張圖接在不同的圖下面是不同的句子。 */
    fun key(upper: String, lower: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest("$upper\n$lower".toByteArray())
        return "seam-" + hash.joinToString("") { "%02x".format(it) }
    }

    /** 有字被接縫切到，而且兩張圖一樣寬。是不是真的同一條切出來的，要看了圖才知道（[continues]）。 */
    fun isOpen(upper: Edge, lower: Edge) =
        upper.width == lower.width && (upper.cut.isNotEmpty() || lower.cut.isNotEmpty())

    /**
     * 上一張圖取最下面幾列、下一張圖取最上面幾列。要蓋住被切到的字；另一邊可能沒讀到那半句，所以兩邊取一樣多。
     * 太長的（超過寬度的 1.5 倍）不管，很矮的圖就整張。
     */
    fun rows(upper: Edge, lower: Edge): Pair<Int, Int> {
        val reach = max(
            upper.cut.maxOfOrNull { upper.height - it.top } ?: 0,
            lower.cut.maxOfOrNull { it.bottom } ?: 0,
        )
        val rows = (reach + upper.width / MARGIN).coerceIn(upper.width / 4, upper.width * 3 / 2)
        return min(rows, upper.height) to min(rows, lower.height)
    }

    /** [upper] 是上一張圖的最下面幾列，[lower] 是下一張圖的最上面幾列。 */
    fun join(upper: Pixels, lower: Pixels): Band {
        require(upper.width == lower.width) { "Different widths: ${upper.width}, ${lower.width}" }
        val argb = IntArray(upper.width * (upper.height + lower.height))
        upper.argb.copyInto(argb, 0, 0, upper.width * upper.height)
        lower.argb.copyInto(argb, upper.width * upper.height, 0, lower.width * lower.height)
        return Band(Pixels(upper.width, upper.height + lower.height, argb), upper.height)
    }

    /**
     * 兩張圖是不是同一條切出來的：接縫上下兩列，有東西（不是那一列的底色）的地方要幾乎一樣，
     * 被切開的筆畫、對話框的框線都會上下對得起來。一般漫畫相鄰的兩頁各畫各的，對不起來；
     * 兩列都只有底色也不算，沒有東西可以證明。
     */
    fun continues(band: Band): Boolean {
        val width = band.pixels.width
        val argb = band.pixels.argb
        val upper = (band.above - 1) * width
        val lower = band.above * width
        val upperBackground = median(argb, upper, width)
        val lowerBackground = median(argb, lower, width)

        // 斜的筆畫每一列會偏一點，所以也和左右各一點比
        fun matches(x: Int, row: Int, other: Int) =
            (max(0, x - 1)..min(width - 1, x + 1)).any { PageEraser.near(argb[row + x], argb[other + it]) }
        var content = 0
        var same = 0
        for (x in 0 until width) {
            val plain = PageEraser.near(argb[upper + x], upperBackground) &&
                PageEraser.near(argb[lower + x], lowerBackground)
            if (plain) continue
            content++
            if (matches(x, upper, lower) && matches(x, lower, upper)) same++
        }
        return content >= MIN_CONTENT && same >= content * MIN_SAME
    }

    /** 一列裡每個顏色分量各自的中位數：一半以上是底色時就是底色。 */
    private fun median(argb: IntArray, from: Int, width: Int): Int =
        listOf(16, 8, 0).fold(0xFF shl 24) { color, shift ->
            val values = IntArray(width) { (argb[from + it] shr shift) and 0xFF }.also { it.sort() }
            color or (values[width / 2] shl shift)
        }

    /**
     * [blocks] 是在接起來的那一帶讀到的字。只留和被切到的字同一個地方的；
     * 裡面屬於某張圖其他（完整）的字的那幾行拿掉，那些由那張圖自己翻。
     */
    fun select(blocks: List<TextBlock>, upper: Edge, lower: Edge, above: Int): List<TextBlock> {
        val cut = moved(upper.cut, above - upper.height) + moved(lower.cut, above)
        val done = moved(upper.done, above - upper.height) + moved(lower.done, above)
        return blocks.mapNotNull { block ->
            val lines = block.lines.filterNot { line -> done.any { overlaps(it, line.box.bounds()) } }
            when {
                lines.none { line -> cut.any { overlaps(it, line.box.bounds()) } } -> null
                lines.size == block.lines.size -> block
                else -> TextBlock(lines, block.bubble)
            }
        }
    }

    /**
     * 接縫上翻出來的句子（[seam]，座標是接起來那一帶的）能不能取代兩張圖各自翻的半句：
     * 那些半句的每一行都要被蓋到，不然換上去之後會有一行原文沒人處理。蓋不到就不換，兩張圖維持各翻各的。
     */
    fun replaces(seam: List<TranslatedBlock>, upper: PageTranslation, lower: PageTranslation, above: Int): Boolean {
        fun lines(blocks: List<TranslatedBlock>, dy: Int) =
            moved(blocks.flatMap { it.lines }.map { PageEraser.bounds(it.toFloatArray()) }, dy)
        val drawn = lines(seam, 0)
        val own = lines(upper.blocks.filter { it.box in upper.cutBottom }, above - upper.height) +
            lines(lower.blocks.filter { it.box in lower.cutTop }, above)
        return drawn.isNotEmpty() && own.all { line -> drawn.any { overlaps(it, line) } }
    }

    /**
     * 這一頁自己翻的字裡還要畫的。[top]、[bottom]：那一邊的接縫有沒有換上接起來翻的譯文；
     * 有的話，被那一邊切到的半句不要再抹、再畫，不然會和貼上去的疊在一起。
     */
    fun own(page: PageTranslation, top: Boolean, bottom: Boolean): List<TranslatedBlock> =
        page.blocks.filterNot { (top && it.box in page.cutTop) || (bottom && it.box in page.cutBottom) }

    private fun moved(boxes: List<Box>, dy: Int) = boxes.map { it.copy(top = it.top + dy, bottom = it.bottom + dy) }

    private fun TextBox.bounds() = Box(
        floor(left).toInt(),
        floor(top).toInt(),
        ceil(right).toInt(),
        ceil(bottom).toInt(),
    )

    private fun overlaps(a: Box, b: Box) = BubbleDetector.overlap(a, b) > MIN_OVERLAP

    /**
     * 畫好譯文的那一帶（[after]）和原本的（[before]）比，有改的地方切成幾塊，從接縫（第 [above] 列）分成上下兩份：
     * 前一份的座標換成上一張圖的（它有 [upperHeight] 列），後一份換成下一張圖的。之後用 [paste] 貼回去。
     */
    fun strips(before: Pixels, after: Pixels, above: Int, upperHeight: Int): Pair<List<Patch>, List<Patch>> {
        fun part(top: Int, bottom: Int, dy: Int) = changed(before, after, top, bottom).map { box ->
            val argb = IntArray(box.width * box.height)
            for (y in 0 until box.height) {
                val from = (box.top + y) * after.width + box.left
                after.argb.copyInto(argb, y * box.width, from, from + box.width)
            }
            Patch(box.left, box.top + dy, Pixels(box.width, box.height, argb))
        }
        return part(0, above, upperHeight - above) to part(above, before.height, -above)
    }

    /** 第 [top] 列到第 [bottom] 列之間有改的地方：左右連在一起（或隔得很近）的算一塊。 */
    private fun changed(before: Pixels, after: Pixels, top: Int, bottom: Int): List<Box> {
        val width = before.width
        // 每一欄有改的最上面和最下面一列
        val first = IntArray(width) { bottom }
        val last = IntArray(width) { -1 }
        for (y in top until bottom) {
            for (x in 0 until width) {
                if (before.argb[y * width + x] == after.argb[y * width + x]) continue
                first[x] = min(first[x], y)
                last[x] = y
            }
        }
        val boxes = ArrayList<Box>()
        var x = 0
        while (x < width) {
            if (last[x] < 0) {
                x++
                continue
            }
            var box = Box(x, first[x], x + 1, last[x] + 1)
            x++
            while (x < width && x - box.right < GAP) {
                if (last[x] >= 0) box = Box(box.left, min(box.top, first[x]), x + 1, max(box.bottom, last[x] + 1))
                x++
            }
            boxes += box
        }
        return boxes
    }

    /** 把 [strips] 的結果貼到那一張圖上。直接改寫 [image]。 */
    fun paste(image: Pixels, patches: List<Patch>) {
        for (patch in patches) {
            val from = patch.pixels
            val area = Box(patch.left, patch.top, patch.left + from.width, patch.top + from.height)
                .clip(image.width, image.height)
            if (area.isEmpty) continue
            for (y in area.top until area.bottom) {
                val start = (y - patch.top) * from.width + area.left - patch.left
                from.argb.copyInto(image.argb, y * image.width + area.left, start, start + area.width)
            }
        }
    }
}
