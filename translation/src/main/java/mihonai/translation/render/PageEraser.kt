package mihonai.translation.render

import mihonai.translation.layout.Box
import mihonai.translation.ocr.Pixels
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** 抹掉原文。純像素運算，不依賴 Android。 */
internal object PageEraser {

    /** 和底色差這麼多以內算同一個顏色（掃描、JPEG 的雜訊）。 */
    private const val TOLERANCE = 28

    /** 字周圍有這麼大比例是底色，就當成素色的對話框。 */
    private const val FLAT_RATIO = 0.92f

    private const val DIFFUSION_STEPS = 48
    private const val EXPAND_RATIO = 0.12f

    /**
     * 直接改寫 [image]。素色背景填 [background] 並回傳 true；
     * 背景是圖畫時，從文字框四周把顏色往內擴散補起來，回傳 false。
     */
    fun erase(image: Pixels, lines: List<List<Float>>, background: Int): Boolean {
        val flat = isFlat(image, lines.map { bounds(it).clip(image.width, image.height) }, background)
        for (line in lines.map(::expand)) {
            val region = bounds(line).clip(image.width, image.height)
            if (region.isEmpty) continue
            if (flat) fill(image, line, region, background) else inpaint(image, line, region)
        }
        return flat
    }

    /**
     * 從原文的範圍往四邊擴張，只要新的一排幾乎都是底色就繼續，碰到對話框的框線就停。
     * 中文常比日文短但排法不同，多一點空間字才不用縮小。[others] 是其他文字塊，不能佔用。
     */
    fun grow(image: Pixels, box: Box, background: Int, others: List<Box>): Box {
        var area = box.clip(image.width, image.height)
        if (area.isEmpty) return box
        val limitX = max(8, box.width / 2)
        val limitY = max(8, box.height / 3)
        val open = BooleanArray(4) { true }
        while (open.any { it }) {
            for (side in 0..3) {
                if (!open[side]) continue
                val next = when (side) {
                    0 -> area.copy(left = area.left - 1)
                    1 -> area.copy(right = area.right + 1)
                    2 -> area.copy(top = area.top - 1)
                    else -> area.copy(bottom = area.bottom + 1)
                }
                val strip = when (side) {
                    0 -> next.copy(right = area.left)
                    1 -> next.copy(left = area.right)
                    2 -> next.copy(bottom = area.top)
                    else -> next.copy(top = area.bottom)
                }
                val allowed = next.left >= max(0, box.left - limitX) &&
                    next.right <= min(image.width, box.right + limitX) &&
                    next.top >= max(0, box.top - limitY) &&
                    next.bottom <= min(image.height, box.bottom + limitY) &&
                    others.none { it.intersects(strip) } &&
                    ratio(image, strip, background) > 0.98f
                if (allowed) area = next else open[side] = false
            }
        }
        // 擴張到的地方緊貼框線，往回留一點空隙；但不能比原本的範圍小
        val margin = max(2, min(box.width, box.height) / 20)
        return Box(
            min(box.left, area.left + margin),
            min(box.top, area.top + margin),
            max(box.right, area.right - margin),
            max(box.bottom, area.bottom - margin),
        ).clip(image.width, image.height)
    }

    /** [box] 裡幾乎都是底色，沒有碰到對話框的框線（要在抹掉原文之後檢查）。 */
    fun isClear(image: Pixels, box: Box, background: Int): Boolean {
        val inside = box.clip(image.width, image.height)
        return !inside.isEmpty && ratio(image, inside, background) > 0.995f
    }

    private fun isFlat(image: Pixels, regions: List<Box>, background: Int): Boolean {
        var same = 0
        var total = 0
        for (region in regions) {
            val outer = region.inflate(max(2, min(region.width, region.height) / 8)).clip(image.width, image.height)
            for (y in outer.top until outer.bottom) {
                for (x in outer.left until outer.right) {
                    if (regions.any { x in it.left until it.right && y in it.top until it.bottom }) continue
                    total++
                    if (near(image.argb[y * image.width + x], background)) same++
                }
            }
        }
        return total == 0 || same >= total * FLAT_RATIO
    }

    private fun fill(image: Pixels, line: List<Float>, region: Box, color: Int) {
        for (y in region.top until region.bottom) {
            for (x in region.left until region.right) {
                if (inside(line, x + 0.5f, y + 0.5f)) image.argb[y * image.width + x] = color
            }
        }
    }

    private fun inpaint(image: Pixels, line: List<Float>, region: Box) {
        // 多留一圈原圖當作擴散的來源
        val outer = region.inflate(1).clip(image.width, image.height)
        val w = outer.width
        val h = outer.height
        val mask = BooleanArray(w * h) { i -> inside(line, outer.left + i % w + 0.5f, outer.top + i / w + 0.5f) }
        val source = IntArray(w * h) { i -> image.argb[(outer.top + i / w) * image.width + outer.left + i % w] }
        val channels = Array(3) { c -> FloatArray(w * h) { ((source[it] shr (16 - c * 8)) and 0xFF).toFloat() } }
        for (channel in channels) {
            seed(channel, mask, w, h)
            relax(channel, mask, w, h)
        }
        for (i in mask.indices) {
            if (!mask[i]) continue
            val (r, g, b) = channels.map { it[i].toInt().coerceIn(0, 255) }
            image.argb[(outer.top + i / w) * image.width + outer.left + i % w] =
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    /** 每個要補的點，先用左右、上下最近的原圖顏色依距離混合。 */
    private fun seed(channel: FloatArray, mask: BooleanArray, w: Int, h: Int) {
        val sum = FloatArray(w * h)
        val weight = FloatArray(w * h)
        fun sweep(count: Int, length: Int, index: (Int, Int) -> Int) {
            for (line in 0 until count) {
                for (range in listOf(0 until length, length - 1 downTo 0)) {
                    var value = Float.NaN
                    var distance = 0
                    for (step in range) {
                        val i = index(line, step)
                        if (!mask[i]) {
                            value = channel[i]
                            distance = 0
                        } else if (!value.isNaN()) {
                            distance++
                            sum[i] += value / distance
                            weight[i] += 1f / distance
                        }
                    }
                }
            }
        }
        sweep(h, w) { y, x -> y * w + x }
        sweep(w, h) { x, y -> y * w + x }
        for (i in mask.indices) if (mask[i] && weight[i] > 0f) channel[i] = sum[i] / weight[i]
    }

    private fun relax(channel: FloatArray, mask: BooleanArray, w: Int, h: Int) {
        repeat(DIFFUSION_STEPS) {
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = y * w + x
                    if (!mask[i]) continue
                    val left = channel[if (x > 0) i - 1 else i]
                    val right = channel[if (x < w - 1) i + 1 else i]
                    val up = channel[if (y > 0) i - w else i]
                    val down = channel[if (y < h - 1) i + w else i]
                    channel[i] = (left + right + up + down) / 4f
                }
            }
        }
    }

    private fun ratio(image: Pixels, box: Box, color: Int): Float {
        var same = 0
        for (y in box.top until box.bottom) {
            for (x in box.left until box.right) if (near(image.argb[y * image.width + x], color)) same++
        }
        return same.toFloat() / max(1, box.width * box.height)
    }

    private fun near(a: Int, b: Int): Boolean =
        abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) <= TOLERANCE &&
            abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) <= TOLERANCE &&
            abs((a and 0xFF) - (b and 0xFF)) <= TOLERANCE

    /** 偵測框有時會切到筆畫的末端，抹的時候往外多抹一點，才不會留下黑點。 */
    private fun expand(q: List<Float>): List<Float> {
        val width = hypot(q[2] - q[0], q[3] - q[1])
        val height = hypot(q[6] - q[0], q[7] - q[1])
        val margin = min(width, height) * EXPAND_RATIO
        // 沿上邊、沿左邊的單位向量
        val ux = (q[2] - q[0]) / max(1f, width) * margin
        val uy = (q[3] - q[1]) / max(1f, width) * margin
        val vx = (q[6] - q[0]) / max(1f, height) * margin
        val vy = (q[7] - q[1]) / max(1f, height) * margin
        return listOf(
            q[0] - ux - vx,
            q[1] - uy - vy,
            q[2] + ux - vx,
            q[3] + uy - vy,
            q[4] + ux + vx,
            q[5] + uy + vy,
            q[6] - ux + vx,
            q[7] - uy + vy,
        )
    }

    private fun bounds(q: List<Float>) = Box(
        floor(minOf(q[0], q[2], q[4], q[6])).toInt(),
        floor(minOf(q[1], q[3], q[5], q[7])).toInt(),
        ceil(maxOf(q[0], q[2], q[4], q[6])).toInt(),
        ceil(maxOf(q[1], q[3], q[5], q[7])).toInt(),
    )

    /** 點在凸四邊形裡（四角順時針排列）。 */
    private fun inside(q: List<Float>, x: Float, y: Float): Boolean {
        for (i in 0..3) {
            val j = (i + 1) % 4
            val cross = (q[j * 2] - q[i * 2]) * (y - q[i * 2 + 1]) - (q[j * 2 + 1] - q[i * 2 + 1]) * (x - q[i * 2])
            if (cross < 0) return false
        }
        return true
    }
}
