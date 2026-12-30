package mihonai.translation.vision

import mihonai.translation.layout.Box
import mihonai.translation.ocr.ImageOps
import mihonai.translation.ocr.OcrModel
import mihonai.translation.ocr.PageReader
import mihonai.translation.ocr.Pixels
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 一頁上找到的東西：[bubbles] 是對話框，[texts] 是對話框裡文字的範圍，[freeTexts] 是對話框外面的字。 */
class Bubbles(val bubbles: List<Box>, val texts: List<Box>, val freeTexts: List<Box> = emptyList())

/**
 * 找出對話框在哪裡。模型是 ascon-bubble（YOLOX-tiny，Apache-2.0）：輸入一張 448×448 的圖，
 * 輸出 4116 個候選，每個是中心、寬高、「有東西」的分數和三種類別的分數。
 */
internal class BubbleDetector(private val model: OcrModel) : AutoCloseable by model {

    private class Candidate(val kind: Int, val score: Float, val box: Box)

    fun detect(image: Pixels): Bubbles {
        val found = PageReader.tiles(image.width, image.height).flatMap { (top, bottom) ->
            candidates(image.rows(top, bottom)).map { Candidate(it.kind, it.score, it.box.shift(top)) }
        }
        val kept = suppress(found)
        fun boxes(kind: Int) = kept.filter { it.kind == kind }.map { it.box }
        return Bubbles(boxes(BUBBLE), boxes(TEXT), boxes(FREE_TEXT))
    }

    private fun candidates(tile: Pixels): List<Candidate> {
        val scale = SIZE.toFloat() / max(tile.width, tile.height)
        val w = (tile.width * scale).roundToInt().coerceIn(1, SIZE)
        val h = (tile.height * scale).roundToInt().coerceIn(1, SIZE)
        val small = FloatArray(3 * w * h)
        ImageOps.resizeNormalized(tile, w, h, ZERO, RAW, small)
        // 縮好的圖放在左上角，其餘補灰色
        val input = FloatArray(3 * SIZE * SIZE) { PADDING }
        for (c in 0 until 3) {
            for (y in 0 until h) {
                val from = (c * h + y) * w
                small.copyInto(input, (c * SIZE + y) * SIZE, from, from + w)
            }
        }
        val out = model.run(input, intArrayOf(1, 3, SIZE, SIZE))
        val columns = out.shape.last()
        return (0 until out.data.size / columns).mapNotNull { row ->
            fun value(i: Int) = out.data[row * columns + i]
            if (value(CLASSES - 1) < MIN_SCORE) return@mapNotNull null
            val kind = (0 until columns - CLASSES).maxBy { value(CLASSES + it) }
            val score = value(CLASSES - 1) * value(CLASSES + kind)
            if (score < MIN_SCORE) return@mapNotNull null
            val box = Box(
                ((value(0) - value(2) / 2) / scale).roundToInt(),
                ((value(1) - value(3) / 2) / scale).roundToInt(),
                ((value(0) + value(2) / 2) / scale).roundToInt(),
                ((value(1) + value(3) / 2) / scale).roundToInt(),
            ).clip(tile.width, tile.height)
            Candidate(kind, score, box).takeIf { !box.isEmpty }
        }
    }

    /** 同一個東西會有好幾個候選：分數最高的留下，和它大部分重疊的丟掉。 */
    private fun suppress(found: List<Candidate>): List<Candidate> {
        val kept = ArrayList<Candidate>()
        for (candidate in found.sortedByDescending { it.score }) {
            if (kept.none { it.kind == candidate.kind && overlap(it.box, candidate.box) > MAX_OVERLAP }) {
                kept +=
                    candidate
            }
        }
        return kept
    }

    companion object {
        private const val SIZE = 448
        private const val PADDING = 114f
        private const val MIN_SCORE = 0.4f
        private const val MAX_OVERLAP = 0.5f

        /** 每個候選的第 5 欄起是各類別的分數。 */
        private const val CLASSES = 5
        private const val BUBBLE = 0
        private const val TEXT = 1
        private const val FREE_TEXT = 2

        // 模型吃的是 0～255 的原始顏色
        private val ZERO = FloatArray(3)
        private val RAW = FloatArray(3) { 1 / 255f }

        private fun area(box: Box) = box.width.toFloat() * box.height

        private fun common(a: Box, b: Box): Float {
            val w = min(a.right, b.right) - max(a.left, b.left)
            val h = min(a.bottom, b.bottom) - max(a.top, b.top)
            return if (w <= 0 || h <= 0) 0f else w.toFloat() * h
        }

        /** 重疊的比例。條漫切成幾段時，同一個對話框在切口會有大小兩個，所以和小的那個比。 */
        internal fun overlap(a: Box, b: Box): Float = common(a, b) / max(1f, min(area(a), area(b)))

        private fun Box.shift(dy: Int) = copy(top = top + dy, bottom = bottom + dy)
    }
}
