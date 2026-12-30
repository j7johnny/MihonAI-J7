package mihonai.translation.ocr

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 辨識到的一行字（直排時是一欄）。 */
class OcrLine(val text: String, val box: TextBox, val confidence: Float, val vertical: Boolean)

/**
 * 每個 PP-OCR 模型自己的設定（模型作者建議的值）。
 * [detMaxSide]：偵測前把影像縮到較長邊不超過多少。
 * [stripBudget]：很長的圖（長寬比超過 2，例如手機螢幕、條漫）改用「3:4 的頁面在 [detMaxSide] 時的像素量」，
 * 不然整張縮到長邊 [detMaxSide] 字會太小。
 * [thresh]、[boxThresh]、[unclip]：偵測後處理（見 [DbBoxes.find]）。
 */
data class PaddleParams(
    val detMaxSide: Int = 1600,
    val stripBudget: Boolean = false,
    val thresh: Float = 0.2f,
    val boxThresh: Float = 0.45f,
    val unclip: Float = 1.4f,
) {
    companion object {
        /** PaddlePaddle 官方的 PP-OCRv6 small（數字來自模型附的 inference.yml）。 */
        val STOCK = PaddleParams()

        /** Kellenok 的 PP-OCRv6_manga（數字來自模型說明：thresh 0.15、box_thresh 0.25、unclip 1.5、長邊 960）。 */
        val MANGA = PaddleParams(detMaxSide = 960, stripBudget = true, thresh = 0.15f, boxThresh = 0.25f, unclip = 1.5f)
    }
}

/**
 * PP-OCR（PaddleOCR 的偵測＋辨識模型）的整個流程，純 Kotlin：
 * 影像 → 偵測模型 → 文字框 → 每個框裁下來（直排的轉成橫的）→ 辨識模型 → 文字。
 *
 * 前處理、後處理照 PaddleOCR 官方的做法（模型附的 inference.yml 與 RapidOCR 的實作）。
 * 直排文字（漫畫對話框）它會一欄一欄框出來、轉 90 度再讀，不會像以前把相鄰的欄橫著讀。
 */
class PaddleOcr(
    private val det: OcrModel,
    private val rec: OcrModel,
    /** 辨識模型的字表（不含開頭的空白符號和結尾的空格）。 */
    private val keys: List<String>,
    val params: PaddleParams = PaddleParams.STOCK,
) {
    fun recognize(image: Pixels, maxLines: Int = MAX_LINES): List<OcrLine> = read(image, detect(image), maxLines)

    // ── 偵測 ────────────────────────────────────────────────────

    fun detect(image: Pixels, maxSide: Int = params.detMaxSide): List<TextBox> {
        val (w, h) = detSize(image.width, image.height, maxSide, params.stripBudget)
        val input = FloatArray(3 * w * h)
        ImageOps.resizeNormalized(image, w, h, DET_MEAN, DET_STD, input)
        val out = det.run(input, intArrayOf(1, 3, h, w))
        // 輸出是 [1, 1, h, w]
        val oh = out.shape[out.shape.size - 2]
        val ow = out.shape[out.shape.size - 1]
        return DbBoxes.find(
            out.data, ow, oh,
            scaleX = image.width.toFloat() / ow, scaleY = image.height.toFloat() / oh,
            imageWidth = image.width, imageHeight = image.height,
            thresh = params.thresh, boxThresh = params.boxThresh, unclip = params.unclip,
        )
    }

    // ── 辨識 ────────────────────────────────────────────────────

    fun read(image: Pixels, boxes: List<TextBox>, maxLines: Int = MAX_LINES): List<OcrLine> {
        class Item(val box: TextBox, val vertical: Boolean, val ratio: Float)

        val items = boxes.mapNotNull { b ->
            val w = b.width
            val h = b.height
            if (w < 2f || h < 2f) return@mapNotNull null
            // 又高又窄的框是直排：轉 90 度（逆時針）變成橫的再讀，模型就是這樣訓練的
            val vertical = h >= w * VERTICAL_RATIO
            Item(b, vertical, if (vertical) h / w else w / h)
        }
            // 整頁密密麻麻的字（報紙、說明書）會有幾百行，全部讀完要很久：只讀比較大的
            .sortedByDescending { it.box.width * it.box.height }
            .take(maxLines)
            .sortedBy { it.ratio }

        val out = ArrayList<OcrLine>(items.size)
        var from = 0
        while (from < items.size) {
            val rows = rec.rowsPerRun
            val batch = items.subList(from, min(items.size, from + rows))
            from += batch.size
            // 這一批裡最寬的決定輸入的寬度；比較窄的右邊補 0（一行一行來時，補多少由模型自己決定）
            val minRatio = if (rows == 1) 0f else REC_MIN_WIDTH.toFloat() / REC_HEIGHT
            val maxRatio = max(minRatio, batch.maxOf { it.ratio })
            val width = ceil(REC_HEIGHT * maxRatio).toInt().coerceIn(1, REC_MAX_WIDTH)
            val plane = REC_HEIGHT * width
            val input = FloatArray(batch.size * 3 * plane)
            for ((i, item) in batch.withIndex()) {
                val w = min(width, max(1, ceil(REC_HEIGHT * item.ratio).toInt()))
                ImageOps.cropNormalized(image, item.box, item.vertical, w, REC_HEIGHT, width, input, i * 3 * plane)
            }
            val result = rec.runArgmax(input, intArrayOf(batch.size, 3, REC_HEIGHT, width))
            val steps = result.shape[1]
            for ((i, item) in batch.withIndex()) {
                val (text, confidence) = Ctc.decode(result.data, i * steps * 2, steps, keys)
                if (text.isNotBlank() && confidence >= REC_MIN_CONFIDENCE) {
                    out += OcrLine(text.trim(), item.box, confidence, item.vertical)
                }
            }
        }
        // 由上到下、由左到右（和辨識的順序無關，呼叫端通常還會再整理）
        return out.sortedWith(compareBy({ it.box.top }, { it.box.left }))
    }

    companion object {
        // 以下的數字來自模型附的 inference.yml（PP-OCRv6_small_det / _rec；manga 版相同）
        internal val DET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        internal val DET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        private const val REC_HEIGHT = 48
        private const val REC_MIN_WIDTH = 320
        private const val REC_MAX_WIDTH = 2400
        private const val REC_MIN_CONFIDENCE = 0.5f

        /** 一次最多讀幾行（大的優先）。 */
        const val MAX_LINES = 300

        private const val VERTICAL_RATIO = 1.5f

        /**
         * 偵測用的影像大小：照比例縮到較長邊不超過 [maxSide]（不放大），寬高取 32 的倍數（模型的要求）。
         * [stripBudget] 時，長寬比超過 2 的圖改成「像素量和 3:4、長邊 [maxSide] 的頁面一樣」。
         */
        fun detSize(width: Int, height: Int, maxSide: Int, stripBudget: Boolean = false): Pair<Int, Int> {
            val long = max(width, height).toFloat()
            val short = min(width, height).toFloat()
            val scale = if (stripBudget && long > short * 2) {
                min(1f, kotlin.math.sqrt(0.75f * maxSide * maxSide / (long * short)))
            } else {
                min(1f, maxSide.toFloat() / long)
            }
            fun fit(v: Int) = max(32, ((v * scale) / 32f).roundToInt() * 32)
            return fit(width) to fit(height)
        }
    }
}

/** 辨識模型輸出的解碼（CTC）：連續重複的算一個，空白符號（0）跳過。 */
object Ctc {
    /**
     * [pairs] 從 [offset] 開始是 [steps] 組「位置、機率」。位置 0 是空白符號，1 起對應 [keys]，
     * 再多一個是空格。回傳文字和平均機率。
     */
    fun decode(pairs: FloatArray, offset: Int, steps: Int, keys: List<String>): Pair<String, Float> {
        val sb = StringBuilder()
        var sum = 0f
        var count = 0
        var previous = 0
        for (t in 0 until steps) {
            val index = pairs[offset + t * 2].toInt()
            if (index != 0 && index != previous) {
                when {
                    index - 1 < keys.size -> sb.append(keys[index - 1])
                    index - 1 == keys.size -> sb.append(' ')
                }
                sum += pairs[offset + t * 2 + 1]
                count++
            }
            previous = index
        }
        return sb.toString() to if (count == 0) 0f else sum / count
    }
}

/** 影像的縮放與裁切，直接寫成模型要的浮點數（BGR、一個顏色一整面）。 */
object ImageOps {

    /**
     * 一個方向的縮放：[from] 格縮成 [to] 格。輸出的每一格平均取 [count] 個點，
     * 每個點落在原圖的 [low] 和 [high] 兩格之間，[part] 是靠近 [high] 的比例。
     */
    private class Axis(from: Int, to: Int) {
        private val step = from.toFloat() / to

        // 縮小很多時，一個點取附近幾個點的平均，不然細的筆畫會斷掉
        val count = samples(step)
        val low = IntArray(to * count)
        val high = IntArray(to * count)
        val part = FloatArray(to * count)

        init {
            for (i in low.indices) {
                val at = (i / count * step + step * (i % count + 0.5f) / count - 0.5f).coerceIn(0f, from - 1f)
                low[i] = at.toInt()
                high[i] = min(from - 1, low[i] + 1)
                part[i] = at - low[i]
            }
        }
    }

    /** 整張影像縮成 [w]×[h]，每個顏色減 [mean] 除 [std]（顏色先除以 255）。先縮橫的再縮直的，每一列只算一次。 */
    fun resizeNormalized(src: Pixels, w: Int, h: Int, mean: FloatArray, std: FloatArray, out: FloatArray) {
        val across = Axis(src.width, w)
        val down = Axis(src.height, h)
        // 縮好橫向的幾列，三個顏色依序各 w 個
        val rows = Array(8) { FloatArray(3 * w) }
        val rowOf = IntArray(rows.size) { -1 }
        fun row(y: Int): FloatArray {
            val slot = y % rows.size
            if (rowOf[slot] != y) {
                shrinkRow(src, y, across, rows[slot], w)
                rowOf[slot] = y
            }
            return rows[slot]
        }

        val sum = FloatArray(3 * w)
        for (y in 0 until h) {
            sum.fill(0f)
            for (k in y * down.count until (y + 1) * down.count) {
                val top = row(down.low[k])
                val bottom = row(down.high[k])
                val t = down.part[k]
                for (i in sum.indices) sum[i] += top[i] + (bottom[i] - top[i]) * t
            }
            for (c in 0 until 3) {
                val from = (2 - c) * w
                val to = (c * h + y) * w
                val scale = 1f / (across.count * down.count * 255f * std[c])
                val shift = mean[c] / std[c]
                for (x in 0 until w) out[to + x] = sum[from + x] * scale - shift
            }
        }
    }

    private fun shrinkRow(src: Pixels, y: Int, axis: Axis, out: FloatArray, w: Int) {
        val argb = src.argb
        val start = y * src.width
        for (x in 0 until w) {
            var r = 0f
            var g = 0f
            var b = 0f
            for (k in x * axis.count until (x + 1) * axis.count) {
                val p = argb[start + axis.low[k]]
                val q = argb[start + axis.high[k]]
                val t = axis.part[k]
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                r += pr + (((q shr 16) and 0xFF) - pr) * t
                g += pg + (((q shr 8) and 0xFF) - pg) * t
                b += pb + ((q and 0xFF) - pb) * t
            }
            out[x] = r
            out[w + x] = g
            out[2 * w + x] = b
        }
    }

    /**
     * 把 [box] 框住的那一行字裁下來、拉正，縮成 [w]×[h] 寫進 [out]（從 [offset] 開始，整面寬 [fullWidth]，
     * 右邊沒寫到的地方維持 0）。顏色換算成 -1～1。
     * [vertical]：直排，逆時針轉 90 度，讓「由上到下」變成「由左到右」。
     */
    fun cropNormalized(
        src: Pixels,
        box: TextBox,
        vertical: Boolean,
        w: Int,
        h: Int,
        fullWidth: Int,
        out: FloatArray,
        offset: Int,
    ) {
        // 框的三個角決定一個平行四邊形：0 左上、沿上邊到 1、沿左邊到 3。
        // 轉正之後往右走的方向（along）和往下走的方向（across）在原圖上是哪個方向：
        // 橫排就是沿上邊、沿左邊；直排（逆時針轉 90 度）往右是原本的由上到下，往下是原本的由右到左
        val start = if (vertical) 1 else 0
        val alongX = if (vertical) box.xs[3] - box.xs[0] else box.xs[1] - box.xs[0]
        val alongY = if (vertical) box.ys[3] - box.ys[0] else box.ys[1] - box.ys[0]
        val acrossX = if (vertical) box.xs[0] - box.xs[1] else box.xs[3] - box.xs[0]
        val acrossY = if (vertical) box.ys[0] - box.ys[1] else box.ys[3] - box.ys[0]
        // 輸出的一格對應到原圖多大（用來決定要不要取平均）
        val kAlong = samples((if (vertical) box.height else box.width) / w)
        val kAcross = samples((if (vertical) box.width else box.height) / h)

        val argb = src.argb
        val stride = src.width
        val maxX = (src.width - 1).toFloat()
        val maxY = (src.height - 1).toFloat()
        val plane = fullWidth * h
        val scale = 2f / (kAlong * kAcross * 255f)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var r = 0f
                var g = 0f
                var b = 0f
                for (j in 0 until kAcross) {
                    val across = (y + (j + 0.5f) / kAcross) / h
                    val fromX = box.xs[start] + across * acrossX - 0.5f
                    val fromY = box.ys[start] + across * acrossY - 0.5f
                    for (i in 0 until kAlong) {
                        // 在「轉正之後」的影像上的位置（0～1）
                        val along = (x + (i + 0.5f) / kAlong) / w
                        // 超出邊界用最邊緣的顏色
                        val fx = (fromX + along * alongX).coerceIn(0f, maxX)
                        val fy = (fromY + along * alongY).coerceIn(0f, maxY)
                        val x0 = fx.toInt()
                        val y0 = fy.toInt()
                        val right = if (x0 < stride - 1) 1 else 0
                        val below = if (y0 < src.height - 1) stride else 0
                        val at = y0 * stride + x0
                        val p00 = argb[at]
                        val p10 = argb[at + right]
                        val p01 = argb[at + below]
                        val p11 = argb[at + below + right]
                        val tx = fx - x0
                        val ty = fy - y0
                        val w11 = tx * ty
                        val w10 = tx - w11
                        val w01 = ty - w11
                        val w00 = 1f - tx - w01
                        r += ((p00 shr 16) and 0xFF) * w00 + ((p10 shr 16) and 0xFF) * w10 +
                            ((p01 shr 16) and 0xFF) * w01 + ((p11 shr 16) and 0xFF) * w11
                        g += ((p00 shr 8) and 0xFF) * w00 + ((p10 shr 8) and 0xFF) * w10 +
                            ((p01 shr 8) and 0xFF) * w01 + ((p11 shr 8) and 0xFF) * w11
                        b += (p00 and 0xFF) * w00 + (p10 and 0xFF) * w10 + (p01 and 0xFF) * w01 + (p11 and 0xFF) * w11
                    }
                }
                val to = offset + y * fullWidth + x
                out[to] = b * scale - 1f
                out[plane + to] = g * scale - 1f
                out[2 * plane + to] = r * scale - 1f
            }
        }
    }

    /** 縮小 [step] 倍時一個方向取幾個點平均（最多 4）。 */
    private fun samples(step: Float): Int = ceil(step - 0.25f).toInt().coerceIn(1, 4)
}

/** 辨識模型的字表：寫在模型附的 inference.yml 裡（PostProcess → character_dict），或是一行一個字的 .txt。 */
object PaddleKeys {
    /** 依檔名決定格式：.txt 是一行一個字，其他當作 inference.yml。 */
    fun load(fileName: String, content: String): List<String> =
        if (fileName.endsWith(".txt")) parseLines(content) else parse(content)

    /**
     * 一行一個字。只去掉換行，行裡的空白（全形空白、一般空格）都是字表裡的字；
     * 檔案最後的空行不算。
     */
    fun parseLines(content: String): List<String> {
        val lines = content.split('\n').map { it.removeSuffix("\r") }
        return if (lines.lastOrNull()?.isEmpty() == true) lines.dropLast(1) else lines
    }

    /**
     * 從 inference.yml 的內容取出字表。只認這個檔案實際用到的寫法：
     * 一行一個字，「- 字」或加單引號的「- '字'」（單引號本身寫成 ''''）。
     */
    fun parse(yaml: String): List<String> {
        val out = ArrayList<String>(20000)
        var inside = false
        for (raw in yaml.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (!inside) {
                if (line.trim() == "character_dict:") inside = true
                continue
            }
            // 只去掉一般的空格：字表裡有「全形空白」這個字，不能當成空白去掉（少一個字，後面全部會錯位）
            val item = line.trimStart(' ')
            if (!item.startsWith("-")) {
                // 字表結束（下一個欄位，或檔案結尾前的空行）
                if (item.isEmpty()) continue else break
            }
            var value = item.substring(1).removePrefix(" ").trimEnd(' ')
            if (value.length >= 2 && value.startsWith("'") && value.endsWith("'")) {
                value = value.substring(1, value.length - 1).replace("''", "'")
            } else if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            }
            if (value.isNotEmpty()) out += value
        }
        return out
    }
}
