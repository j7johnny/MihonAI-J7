package mihonai.translation.ocr

import mihonai.translation.layout.Box
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** 要一起翻譯的一塊字。[lines] 照閱讀順序。 */
class TextBlock(val lines: List<OcrLine>) {
    val box = Box(
        floor(lines.minOf { it.box.left }).toInt(),
        floor(lines.minOf { it.box.top }).toInt(),
        ceil(lines.maxOf { it.box.right }).toInt(),
        ceil(lines.maxOf { it.box.bottom }).toInt(),
    )
    val vertical = lines.count { it.vertical } * 2 > lines.size
    val text: String = lines.fold("") { joined, line ->
        // 英文等用空格分詞的文字，換行處要補空格；日文、中文直接相連
        val space = joined.lastOrNull().isLatin() && line.text.firstOrNull().isLatin()
        if (space) "$joined ${line.text}" else joined + line.text
    }

    private fun Char?.isLatin() = this != null && code < 0x250 && !isWhitespace()
}

/** 整頁漫畫 → 照閱讀順序排好的文字塊。 */
class PageReader(private val ocr: PaddleOcr) {

    fun read(image: Pixels): List<TextBlock> {
        val boxes = tiles(image.width, image.height).flatMap { (top, bottom) -> detect(image, top, bottom) }
        val lines = ocr.read(image, removeDuplicates(boxes))
        return readingOrder(PaddleLayout.arrange(lines).map { TextBlock(it.lines) })
    }

    private fun detect(image: Pixels, top: Int, bottom: Int): List<TextBox> {
        if (top == 0 && bottom == image.height) return ocr.detect(image)
        val tile = Pixels(
            image.width,
            bottom - top,
            image.argb.copyOfRange(top * image.width, bottom * image.width),
        )
        return ocr.detect(tile)
            // 碰到切口的字可能只有一半；相鄰的那一段重疊夠多，會看到完整的
            .filter { (top == 0 || it.top > 2) && (bottom == image.height || it.bottom < tile.height - 2) }
            .map { box -> TextBox(box.xs, FloatArray(4) { box.ys[it] + top }, box.score) }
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

        internal fun removeDuplicates(boxes: List<TextBox>): List<TextBox> {
            val kept = ArrayList<TextBox>()
            for (box in boxes.sortedByDescending { area(it) }) {
                val duplicate = kept.any { other ->
                    val w = min(box.right, other.right) - max(box.left, other.left)
                    val h = min(box.bottom, other.bottom) - max(box.top, other.top)
                    w > 0 && h > 0 && w * h > area(box) * 0.6f
                }
                if (!duplicate) kept += box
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
