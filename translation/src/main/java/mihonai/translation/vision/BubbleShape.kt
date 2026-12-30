package mihonai.translation.vision

import mihonai.translation.layout.Box
import mihonai.translation.ocr.Pixels
import mihonai.translation.render.PageEraser
import kotlin.math.max
import kotlin.math.min

/**
 * 對話框裡能寫字的範圍（真正的形狀，不是外框）：橢圓、雲朵、爆炸框都可以。
 *
 * 做法：原文抹掉之後，從原文的位置開始往外「倒水」，流過所有和底色相同、相連的點，碰到框線就停。
 * 流到的地方就是對話框的內部。對話框沒有封口時水會流出去，所以只在偵測到的對話框（沒偵測到時是原文附近）裡找。
 */
class BubbleShape private constructor(private val area: Box, inside: BooleanArray) {

    /** 左上角到 (x, y) 之間有幾個點在裡面，任何矩形裡有幾點都能馬上算出來。 */
    private val sums = IntArray((area.width + 1) * (area.height + 1))

    /** 重心。 */
    val centerX: Float
    val centerY: Float
    val bounds: Box

    init {
        val w = area.width
        var sumX = 0L
        var sumY = 0L
        var left = w
        var top = area.height
        var right = 0
        var bottom = 0
        for (y in 0 until area.height) {
            var row = 0
            for (x in 0 until w) {
                if (inside[y * w + x]) {
                    row++
                    sumX += x
                    sumY += y
                    if (x < left) left = x
                    if (x >= right) right = x + 1
                    if (y < top) top = y
                    bottom = y + 1
                }
                sums[(y + 1) * (w + 1) + x + 1] = sums[y * (w + 1) + x + 1] + row
            }
        }
        val count = max(1, sums.last())
        centerX = area.left + sumX.toFloat() / count
        centerY = area.top + sumY.toFloat() / count
        bounds = Box(area.left + left, area.top + top, area.left + right, area.top + bottom)
    }

    /** [box] 整個都在對話框裡（容許極少數雜點）。 */
    fun contains(box: Box): Boolean {
        if (box.isEmpty || box.left < area.left || box.top < area.top) return false
        if (box.right > area.right || box.bottom > area.bottom) return false
        val stride = area.width + 1
        fun sum(x: Int, y: Int) = sums[(y - area.top) * stride + x - area.left]
        val count =
            sum(box.right, box.bottom) - sum(box.left, box.bottom) - sum(box.right, box.top) + sum(box.left, box.top)
        return count >= box.width.toLong() * box.height * MIN_INSIDE
    }

    companion object {
        private const val MIN_INSIDE = 0.995f

        /**
         * 辨識的框有時漏掉引號之類的一小筆，抹過之後會留在對話框裡。原文範圍附近、四周都是底色的小塊就是這種，塗掉。
         * 離原文遠的（愛心、小圖案）不動。
         */
        private fun cleanLeftovers(image: Pixels, area: Box, inside: BooleanArray, text: Box, background: Int) {
            val near = text.inflate(max(4, min(text.width, text.height) / 6)).clip(image.width, image.height)
            val w = area.width
            val seen = BooleanArray(inside.size)
            for (start in inside.indices) {
                if (inside[start] || seen[start]) continue
                if (!near.has(area.left + start % w, area.top + start / w)) continue
                val spot = arrayListOf(start)
                seen[start] = true
                var enclosed = true
                var next = 0
                while (next < spot.size) {
                    val i = spot[next++]
                    val x = i % w
                    val y = i / w
                    // 連到外面去的是框線或圖畫，不是殘留的筆畫
                    if (x == 0 || y == 0 || x == w - 1 || y == area.height - 1 ||
                        !near.has(area.left + x, area.top + y)
                    ) {
                        enclosed = false
                        break
                    }
                    for (j in intArrayOf(i - 1, i + 1, i - w, i + w)) {
                        if (!inside[j] && !seen[j]) {
                            seen[j] = true
                            spot += j
                        }
                    }
                }
                if (!enclosed) continue
                for (i in spot) {
                    inside[i] = true
                    image.argb[(area.top + i / w) * image.width + area.left + i % w] = background
                }
            }
        }

        private fun Box.has(x: Int, y: Int) = x in left until right && y in top until bottom

        /**
         * [text] 是原文的範圍（已經抹成 [background]），[bubble] 是偵測到的對話框，[others] 是其他文字，不能佔用。
         * 找不到時回傳 null。
         */
        fun find(image: Pixels, text: Box, background: Int, bubble: Box?, others: List<Box>): BubbleShape? {
            // 偵測框可能剛好切在框線上；多一點沒關係，框線會擋住
            val limit = bubble?.inflate(max(2, max(bubble.width, bubble.height) / 50))
                ?: Box(
                    text.left - max(8, text.width / 2),
                    text.top - max(8, text.height / 3),
                    text.right + max(8, text.width / 2),
                    text.bottom + max(8, text.height / 3),
                )
            val area = limit.clip(image.width, image.height)
            val start = Box(
                max(text.left, area.left),
                max(text.top, area.top),
                minOf(text.right, area.right),
                minOf(text.bottom, area.bottom),
            )
            if (start.isEmpty) return null

            val w = area.width
            val inside = BooleanArray(w * area.height)
            val queue = IntArray(inside.size)
            var size = 0
            fun visit(x: Int, y: Int) {
                val i = (y - area.top) * w + x - area.left
                if (inside[i] || !PageEraser.near(image.argb[y * image.width + x], background)) return
                if (others.any { it.has(x, y) }) return
                inside[i] = true
                queue[size++] = i
            }
            for (y in start.top until start.bottom) for (x in start.left until start.right) visit(x, y)
            var next = 0
            while (next < size) {
                val i = queue[next++]
                val x = area.left + i % w
                val y = area.top + i / w
                if (x > area.left) visit(x - 1, y)
                if (x < area.right - 1) visit(x + 1, y)
                if (y > area.top) visit(x, y - 1)
                if (y < area.bottom - 1) visit(x, y + 1)
            }
            if (size == 0) return null
            if (bubble != null) cleanLeftovers(image, area, inside, text, background)
            return BubbleShape(area, inside)
        }
    }
}
