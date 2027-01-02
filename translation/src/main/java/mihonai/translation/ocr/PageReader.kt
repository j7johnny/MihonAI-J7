package mihonai.translation.ocr

import mihonai.translation.SourceLanguage
import mihonai.translation.layout.Box
import mihonai.translation.vision.BubbleDetector
import mihonai.translation.vision.Bubbles
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** 要一起翻譯的一塊字。[lines] 照閱讀順序；[bubble] 是它所在的對話框（沒有框的字是 null）。 */
class TextBlock(val lines: List<OcrLine>, val bubble: Box? = null) {
    val box = Box(
        floor(lines.minOf { it.box.left }).toInt(),
        floor(lines.minOf { it.box.top }).toInt(),
        ceil(lines.maxOf { it.box.right }).toInt(),
        ceil(lines.maxOf { it.box.bottom }).toInt(),
    )
    val vertical = lines.count { it.vertical } * 2 > lines.size

    /** 每一行的四角：x0, y0, x1, y1…。 */
    val corners: List<List<Float>>
        get() = lines.map { line -> List(8) { if (it % 2 == 0) line.box.xs[it / 2] else line.box.ys[it / 2] } }
    val text: String = text(SourceLanguage.JAPANESE)

    /** 幾行接成一句。怎麼接要看原文的語言（見 [SourceLanguage.join]）。 */
    fun text(language: SourceLanguage): String = language.join(lines.map { it.text })
}

/** 一行一行讀出圖上的字（座標是圖上的像素）。 */
fun interface LineReader {
    fun read(image: Pixels): List<OcrLine>
}

/** PP-OCR：長圖切成幾段分別找字，找到的框再一起讀。 */
class PaddleReader(private val ocr: PaddleOcr) : LineReader {

    override fun read(image: Pixels): List<OcrLine> {
        val boxes = PageReader.tiles(image.width, image.height).flatMap { (top, bottom) ->
            PageReader.shifted(ocr.detect(image.rows(top, bottom)), { it }, image.height, top, bottom) { _, box -> box }
        }
        return ocr.read(image, PageReader.removeDuplicates(boxes) { it })
    }
}

/**
 * 整頁漫畫 → 照閱讀順序排好的文字塊。[findBubbles] 找不到對話框時照字的距離分段。
 * [rereadVertical]：直排的字排成橫的再讀一次（見 [VerticalRereader]），需要 [findBubbles]。
 */
class PageReader(
    private val reader: LineReader,
    private val rereadVertical: Boolean = false,
    private val findBubbles: (Pixels) -> Bubbles? = { null },
) {
    fun read(image: Pixels): List<TextBlock> {
        val first = reader.read(image)
        // 要再讀一次的話，第一次整頁都沒讀到也可能是漏讀
        if (first.isEmpty() && !rereadVertical) return emptyList()
        val found = findBubbles(image)
        val lines = if (rereadVertical && found != null) {
            VerticalRereader(reader).read(image, first, found)
        } else {
            first
        }
        if (lines.isEmpty()) return emptyList()
        return readingOrder(group(lines, found))
    }

    companion object {
        /** 條漫的一張圖常有上萬像素高，整張縮小字會糊掉：切成重疊的幾段分別找字。 */
        internal fun tiles(width: Int, height: Int): List<Pair<Int, Int>> {
            if (height <= width * 2) return listOf(0 to height)
            val size = width * 3 / 2
            val step = width
            return buildList {
                var top = 0
                while (top + size < height) {
                    add(top to top + size)
                    top += step
                }
                add(max(0, height - size) to height)
            }
        }

        /** 一段（從 [top] 到 [bottom]）裡找到的東西換回整張圖的座標。碰到切口的可能只有一半，丟掉；相鄰的那一段會看到完整的。 */
        internal fun <T> shifted(
            found: List<T>,
            box: (T) -> TextBox,
            height: Int,
            top: Int,
            bottom: Int,
            move: (T, TextBox) -> T,
        ): List<T> {
            if (top == 0 && bottom == height) return found
            return found
                .filter { (top == 0 || box(it).top > 2) && (bottom == height || box(it).bottom < bottom - top - 2) }
                .map { item ->
                    box(item).let { b -> move(item, TextBox(b.xs, FloatArray(4) { b.ys[it] + top }, b.score)) }
                }
        }

        /** 不同對話框的字絕不合在一起；同一個對話框裡、偵測成同一段的字一定合在一起。 */
        internal fun group(lines: List<OcrLine>, found: Bubbles?): List<TextBlock> {
            if (found == null) return PaddleLayout.arrange(lines).map { TextBlock(it.lines) }
            return lines.groupBy { line ->
                found.bubbles.filter { covers(it, line.box) }.minByOrNull {
                    it.width *
                        it.height
                }
            }
                .flatMap { (bubble, members) ->
                    val blocks = PaddleLayout.arrange(members).map { TextBlock(it.lines, bubble) }
                    // 圖畫的線條偶爾會被讀成一個字：對話框外面單獨一個字，偵測也說那裡沒有字，就不要
                    if (bubble == null) {
                        return@flatMap blocks.filter { block ->
                            block.text.count { it.isLetter() } > 1 ||
                                found.freeTexts.any { BubbleDetector.overlap(it, block.box) > 0.3f }
                        }
                    }
                    blocks.groupBy { block ->
                        val text = found.texts.filter { it.holdsCenterOf(block.box) }
                            .minByOrNull { it.width * it.height }
                        // 沒有對到哪一段的自己一塊
                        (text ?: block) to block.vertical
                    }.values.map { same ->
                        val ordered = if (same.first().vertical) {
                            same.sortedByDescending { it.box.right }.flatMap { it.lines }
                        } else {
                            rowOrder(same.flatMap { it.lines })
                        }
                        TextBlock(ordered, bubble)
                    }
                }
        }

        /**
         * 橫排的讀法：由上到下；同一列（上下大部分重疊）的由左到右。
         * 字和字之間有空格的語言，一行常被偵測成幾段，上緣只差一兩個像素：照上緣排的話，一句話的字會前後顛倒。
         */
        internal fun rowOrder(lines: List<OcrLine>): List<OcrLine> {
            val rows = ArrayList<MutableList<OcrLine>>()
            for (line in lines.sortedBy { it.box.top }) {
                val row = rows.lastOrNull()?.takeIf { row ->
                    val first = row.first().box
                    min(first.bottom, line.box.bottom) - max(first.top, line.box.top) >
                        min(first.bottom - first.top, line.box.bottom - line.box.top) / 2
                }
                if (row != null) row += line else rows += mutableListOf(line)
            }
            return rows.flatMap { row -> row.sortedBy { it.box.left } }
        }

        private fun Box.holdsCenterOf(o: Box) =
            (o.left + o.right) / 2 in left until right && (o.top + o.bottom) / 2 in top until bottom

        /** 這一行大部分在 [area] 裡。 */
        private fun covers(area: Box, line: TextBox): Boolean {
            val w = min(line.right, area.right.toFloat()) - max(line.left, area.left.toFloat())
            val h = min(line.bottom, area.bottom.toFloat()) - max(line.top, area.top.toFloat())
            return w > 0 && h > 0 && w * h > area(line) * 0.7f
        }

        internal fun <T> removeDuplicates(items: List<T>, boxOf: (T) -> TextBox): List<T> {
            val kept = ArrayList<T>()
            for (item in items.sortedByDescending { area(boxOf(it)) }) {
                val box = boxOf(item)
                val duplicate = kept.map(boxOf).any { other ->
                    val w = min(box.right, other.right) - max(box.left, other.left)
                    val h = min(box.bottom, other.bottom) - max(box.top, other.top)
                    w > 0 && h > 0 && w * h > area(box) * 0.6f
                }
                if (!duplicate) kept += item
            }
            return kept
        }

        private fun area(box: TextBox) = (box.right - box.left) * (box.bottom - box.top)

        /** 漫畫的大致順序：由上到下一排一排；同一排直排文字由右到左，橫排由左到右。只影響給模型的前後文。 */
        internal fun readingOrder(blocks: List<TextBlock>): List<TextBlock> {
            val rows = ArrayList<MutableList<TextBlock>>()
            for (block in blocks.sortedBy { it.box.top }) {
                val row = rows.lastOrNull()?.takeIf { row ->
                    val first = row.first().box
                    (block.box.top + block.box.bottom) / 2 < first.bottom
                }
                if (row != null) row += block else rows += mutableListOf(block)
            }
            val rightToLeft = blocks.count { it.vertical } * 2 >= blocks.size
            return rows.flatMap { row ->
                if (rightToLeft) row.sortedByDescending { it.box.right } else row.sortedBy { it.box.left }
            }
        }
    }
}
