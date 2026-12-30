package mihonai.translation.render

import mihonai.translation.layout.Box
import mihonai.translation.ocr.Pixels
import mihonai.translation.vision.Patch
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

    /** 素色的背景：直接塗成 [background]。直接改寫 [image]。 */
    fun paint(image: Pixels, lines: List<List<Float>>, background: Int) {
        for (line in lines) {
            expand(line).forEachPoint(Box(0, 0, image.width, image.height)) { x, y ->
                image.argb[y * image.width + x] = background
            }
        }
    }

    /** 背景是圖畫：有補好的背景（[patches]）就貼上，沒有的話從四周把顏色往內擴散。直接改寫 [image]。 */
    fun repair(image: Pixels, lines: List<List<Float>>, patches: List<Patch>) {
        for (line in lines.map(::expand)) {
            val region = bounds(line).clip(image.width, image.height)
            if (region.isEmpty) continue
            val patch = patches.firstOrNull { covers(it, region) }
            if (patch == null) inpaint(image, line, region) else paste(image, line, region, patch)
        }
    }

    private fun covers(patch: Patch, region: Box) = region.left >= patch.left && region.top >= patch.top &&
        region.right <= patch.left + patch.pixels.width && region.bottom <= patch.top + patch.pixels.height

    private fun paste(image: Pixels, line: FloatArray, region: Box, patch: Patch) = line.forEachPoint(region) { x, y ->
        image.argb[y * image.width + x] = patch.pixels.argb[(y - patch.top) * patch.pixels.width + x - patch.left]
    }

    /** 原文周圍幾乎都是 [background]：可以直接塗掉。 */
    fun isFlat(image: Pixels, lines: List<List<Float>>, background: Int): Boolean =
        isFlatAround(image, lines.map { bounds(it.toFloatArray()).clip(image.width, image.height) }, background)

    private fun isFlatAround(image: Pixels, regions: List<Box>, background: Int): Boolean {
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

    private fun inpaint(image: Pixels, line: FloatArray, region: Box) {
        // 多留一圈原圖當作擴散的來源
        val outer = region.inflate(1).clip(image.width, image.height)
        val w = outer.width
        val h = outer.height
        val mask = BooleanArray(w * h)
        line.forEachPoint(outer) { x, y -> mask[(y - outer.top) * w + x - outer.left] = true }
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

    internal fun near(a: Int, b: Int): Boolean =
        abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) <= TOLERANCE &&
            abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) <= TOLERANCE &&
            abs((a and 0xFF) - (b and 0xFF)) <= TOLERANCE

    /** 偵測框有時會切到筆畫的末端，抹的時候往外多抹一點，才不會留下黑點。 */
    internal fun expand(q: List<Float>): FloatArray {
        val width = hypot(q[2] - q[0], q[3] - q[1])
        val height = hypot(q[6] - q[0], q[7] - q[1])
        val margin = min(width, height) * EXPAND_RATIO
        // 沿上邊、沿左邊的單位向量
        val ux = (q[2] - q[0]) / max(1f, width) * margin
        val uy = (q[3] - q[1]) / max(1f, width) * margin
        val vx = (q[6] - q[0]) / max(1f, height) * margin
        val vy = (q[7] - q[1]) / max(1f, height) * margin
        return floatArrayOf(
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

    internal fun bounds(q: FloatArray) = Box(
        floor(minOf(q[0], q[2], q[4], q[6])).toInt(),
        floor(minOf(q[1], q[3], q[5], q[7])).toInt(),
        ceil(maxOf(q[0], q[2], q[4], q[6])).toInt(),
        ceil(maxOf(q[1], q[3], q[5], q[7])).toInt(),
    )

    /** 對 [area] 裡、落在這個凸四邊形（四角順時針排列）裡的每一點呼叫 [action]。一列一列算出從哪裡到哪裡。 */
    internal inline fun FloatArray.forEachPoint(area: Box, action: (x: Int, y: Int) -> Unit) {
        val region = bounds(this)
        for (y in max(region.top, area.top) until min(region.bottom, area.bottom)) {
            var from = max(region.left, area.left).toFloat()
            var to = min(region.right, area.right) - 1f
            for (i in 0..3) {
                val j = (i + 1) % 4
                val dy = this[j * 2 + 1] - this[i * 2 + 1]
                // 在這一邊的內側：inner - dy * x >= 0（點取像素的中心）
                val inner = (this[j * 2] - this[i * 2]) * (y + 0.5f - this[i * 2 + 1]) + dy * (this[i * 2] - 0.5f)
                when {
                    dy > 0 -> to = min(to, floor(inner / dy))
                    dy < 0 -> from = max(from, ceil(inner / dy))
                    inner < 0 -> to = from - 1
                }
            }
            for (x in from.toInt()..to.toInt()) action(x, y)
        }
    }
}
