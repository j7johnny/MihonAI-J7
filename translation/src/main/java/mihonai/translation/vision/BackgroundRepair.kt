package mihonai.translation.vision

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import mihonai.translation.layout.Box
import mihonai.translation.ocr.OnnxRuntime
import mihonai.translation.ocr.Pixels
import mihonai.translation.render.PageEraser
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** 補好的一塊背景，左上角在整頁的 ([left], [top])。 */
class Patch(val left: Int, val top: Int, val pixels: Pixels)

/** 要補的一塊：整頁的 ([left], [top]) 開始的 [image]，其中 [mask] 是 true 的點要補。 */
class Hole(val left: Int, val top: Int, val image: Pixels, val mask: BooleanArray)

/**
 * MI-GAN（Picsart，MIT）：很小的補圖模型。輸入、輸出都是 0～255 的 RGB，遮罩 255 是保留、0 是要補的；
 * 裁切、縮放到 512×512、再貼回去，都已經包在模型裡。
 */
internal class MiGan(model: ByteArray, threads: Int) : AutoCloseable {

    private val environment = OnnxRuntime.environment
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(threads)
        environment.createSession(model, options)
    }

    /** 把 [hole] 是 true 的點補起來，回傳一樣大的圖。 */
    fun fill(image: Pixels, hole: BooleanArray): Pixels {
        val size = image.width * image.height
        val rgb = ByteBuffer.allocateDirect(size * 3)
        for (shift in listOf(16, 8, 0)) for (i in 0 until size) rgb.put((image.argb[i] shr shift).toByte())
        val mask = ByteBuffer.allocateDirect(size)
        for (i in 0 until size) mask.put(if (hole[i]) 0 else -1)
        rgb.rewind()
        mask.rewind()
        val h = image.height.toLong()
        val w = image.width.toLong()
        return tensor(rgb, longArrayOf(1, 3, h, w)).use { a ->
            tensor(mask, longArrayOf(1, 1, h, w)).use { b ->
                session.run(mapOf("image" to a, "mask" to b)).use { result ->
                    val out = (result[0] as OnnxTensor).byteBuffer
                    fun channel(c: Int, i: Int) = out.get(c * size + i).toInt() and 0xFF
                    Pixels(
                        image.width,
                        image.height,
                        IntArray(size) { i ->
                            (0xFF shl 24) or (channel(0, i) shl 16) or (channel(1, i) shl 8) or channel(2, i)
                        },
                    )
                }
            }
        }
    }

    private fun tensor(data: ByteBuffer, shape: LongArray) =
        OnnxTensor.createTensor(environment, data, shape, OnnxJavaType.UINT8)

    override fun close() = session.close()
}

/** 決定哪些地方值得用模型補、怎麼切成幾塊。補一塊要一兩秒，所以能合就合，看不出差別的就不補。 */
object BackgroundRepair {

    /** 模型內部的大小：不超過就不會變模糊。 */
    private const val PIECE = 512
    private const val MIN_CONTEXT = 48
    private const val MAX_PIECES = 6

    /** 四周相鄰的點平均差不到這麼多：顏色平順，往內擴散就看不出來了。 */
    private const val SMOOTH = 3f

    /** [lines] 是要抹掉的每一行字（四角）。 */
    fun holes(image: Pixels, lines: List<List<Float>>): List<Hole> {
        val quads = lines.map(PageEraser::expand)
        val regions = quads.map { PageEraser.bounds(it).clip(image.width, image.height) }
            .filter { !it.isEmpty && !isSmooth(image, it) }
        return pieces(regions, image.width, image.height).map { piece ->
            val crop = image.crop(piece)
            val mask = BooleanArray(piece.width * piece.height)
            for (quad in quads) {
                val region = PageEraser.bounds(quad)
                for (y in max(region.top, piece.top) until min(region.bottom, piece.bottom)) {
                    for (x in max(region.left, piece.left) until min(region.right, piece.right)) {
                        if (PageEraser.inside(quad, x + 0.5f, y + 0.5f)) {
                            mask[(y - piece.top) * piece.width + x - piece.left] = true
                        }
                    }
                }
            }
            Hole(piece.left, piece.top, crop, mask)
        }
    }

    /** 相近的合成一塊，每塊四周留一些原圖給模型參考。 */
    internal fun pieces(regions: List<Box>, width: Int, height: Int): List<Box> {
        val groups = ArrayList<Box>()
        for (region in regions.sortedBy { it.top }) {
            val i = groups.indexOfFirst { fits(union(it, region)) }
            if (i >= 0) groups[i] = union(groups[i], region) else groups += region
        }
        return groups.sortedByDescending { it.width.toLong() * it.height }.take(MAX_PIECES).map { box ->
            val context = max(MIN_CONTEXT, max(box.width, box.height) / 4)
            val dx = max(context, (PIECE - box.width) / 2)
            val dy = max(context, (PIECE - box.height) / 2)
            Box(box.left - dx, box.top - dy, box.right + dx, box.bottom + dy).clip(width, height)
        }
    }

    private fun fits(box: Box) = max(box.width, box.height) <= PIECE - 2 * MIN_CONTEXT

    private fun union(a: Box, b: Box) =
        Box(min(a.left, b.left), min(a.top, b.top), max(a.right, b.right), max(a.bottom, b.bottom))

    private fun isSmooth(image: Pixels, region: Box): Boolean {
        val outer = region.inflate(max(6, min(region.width, region.height) / 4)).clip(image.width, image.height)
        var sum = 0L
        var count = 0
        for (y in outer.top until outer.bottom - 1) {
            for (x in outer.left until outer.right - 1) {
                if (x + 1 >= region.left && x < region.right && y + 1 >= region.top && y < region.bottom) continue
                val here = green(image, x, y)
                sum += abs(here - green(image, x + 1, y)) + abs(here - green(image, x, y + 1))
                count += 2
            }
        }
        return count == 0 || sum < count * SMOOTH
    }

    private fun green(image: Pixels, x: Int, y: Int) = (image.argb[y * image.width + x] shr 8) and 0xFF

    private fun Pixels.crop(box: Box): Pixels {
        val out = IntArray(box.width * box.height)
        for (y in 0 until box.height) {
            val from = (box.top + y) * width + box.left
            argb.copyInto(out, y * box.width, from, from + box.width)
        }
        return Pixels(box.width, box.height, out)
    }
}
