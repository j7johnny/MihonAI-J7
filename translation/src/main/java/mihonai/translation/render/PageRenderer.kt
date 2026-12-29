package mihonai.translation.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import mihonai.translation.PageTranslation
import mihonai.translation.TranslatedBlock
import mihonai.translation.layout.Box
import mihonai.translation.layout.TextInk
import mihonai.translation.layout.VerticalText
import mihonai.translation.ocr.Pixels
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** 把譯文畫到原圖上：抹掉原文、找出對話框裡能用的空間、照原本的方向和顏色排字。 */
class PageRenderer {

    private val typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)

    fun render(image: Pixels, page: PageTranslation): Bitmap {
        val blocks = page.blocks.filter { it.target.isNotBlank() }
        // 先全部量好、抹掉，再畫字，才不會抹到隔壁剛畫好的譯文
        val areas = blocks.map { block ->
            val ink = sampleInk(image, block)
            val flat = PageEraser.erase(image, block.lines, ink.background)
            val others = blocks.filter { it !== block }.map { it.box }
            val area = if (flat) PageEraser.grow(image, block.box, ink.background, others) else block.box
            Triple(ink, flat, area)
        }
        val bitmap = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(image.argb, 0, image.width, 0, 0, image.width, image.height)
        val canvas = Canvas(bitmap)
        blocks.zip(areas) { block, (ink, flat, area) -> drawText(canvas, image, block, ink, flat, area) }
        return bitmap
    }

    private fun sampleInk(image: Pixels, block: TranslatedBlock): TextInk {
        val region = block.box.inflate(max(4, glyphSize(block) / 3)).clip(image.width, image.height)
        val pixels = IntArray(region.width * region.height)
        for (y in 0 until region.height) {
            val from = (region.top + y) * image.width + region.left
            image.argb.copyInto(pixels, y * region.width, from, from + region.width)
        }
        val inner = Box(
            block.box.left - region.left,
            block.box.top - region.top,
            block.box.right - region.left,
            block.box.bottom - region.top,
        )
        return TextInk.sample(pixels, region.width, inner) ?: TextInk(WHITE, BLACK)
    }

    private fun drawText(
        canvas: Canvas,
        image: Pixels,
        block: TranslatedBlock,
        ink: TextInk,
        flat: Boolean,
        area: Box,
    ) {
        val original = glyphSize(block).toFloat()
        val smallest = min(original, max(MIN_TEXT_PX, image.width / 90f))
        val largest = max(smallest, original * 1.15f)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = this@PageRenderer.typeface
            // 標點的位置和部分字形依語言不同
            textLocale = Locale.TRADITIONAL_CHINESE
        }

        fun drawAll(draw: () -> Unit) {
            if (!flat) {
                // 背景是圖畫：加上反差色的描邊，字才看得清楚
                paint.style = Paint.Style.STROKE
                paint.strokeJoin = Paint.Join.ROUND
                paint.strokeWidth = paint.textSize * 0.22f
                paint.color = TextInk.readableOn(ink.text)
                draw()
            }
            paint.style = Paint.Style.FILL
            paint.color = ink.text
            draw()
        }

        if (block.vertical) {
            drawVertical(canvas, block.target, area, smallest, largest, paint, ::drawAll)
        } else {
            drawHorizontal(canvas, block.target, area, smallest, largest, paint, ::drawAll)
        }
    }

    private fun drawVertical(
        canvas: Canvas,
        text: String,
        area: Box,
        smallest: Float,
        largest: Float,
        paint: TextPaint,
        drawAll: (() -> Unit) -> Unit,
    ) {
        val cells = VerticalText.cells(text)
        if (cells.isEmpty()) return
        val grid = VerticalText.fit(cells, area.width.toFloat(), area.height.toFloat(), smallest, largest)
        val positions = VerticalText.positions(cells, grid.rows)
        val usedRows = positions.maxOf { it.second } + 1
        val right = (area.left + area.right + grid.width) / 2f
        val top = (area.top + area.bottom - usedRows * grid.advance) / 2f
        paint.textSize = grid.size
        paint.textAlign = Paint.Align.CENTER
        val metrics = paint.fontMetrics
        val baseline = (grid.advance - metrics.ascent - metrics.descent) / 2f
        drawAll {
            cells.zip(positions) { cell, (column, row) ->
                if (column < 0) return@zip
                val x = right - column * (grid.size + grid.gap) - grid.size / 2f
                // 兩位數字併成一格（縱中橫）時壓窄到一個字寬
                paint.textScaleX = min(1f, grid.size / max(1f, paint.apply { textScaleX = 1f }.measureText(cell)))
                canvas.drawText(cell, x, top + row * grid.advance + baseline, paint)
            }
        }
        paint.textScaleX = 1f
    }

    private fun drawHorizontal(
        canvas: Canvas,
        text: String,
        area: Box,
        smallest: Float,
        largest: Float,
        paint: TextPaint,
        drawAll: (() -> Unit) -> Unit,
    ) {
        fun layout(size: Float): StaticLayout {
            paint.textSize = size
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, max(1, area.width))
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                // 每行差不多長，不要最後一行只剩一兩個字
                .setBreakStrategy(LineBreaker.BREAK_STRATEGY_BALANCED)
                .build()
        }
        var low = smallest
        var high = largest
        if (layout(high).height <= area.height) {
            low = high
        } else {
            repeat(7) {
                val middle = (low + high) / 2
                if (layout(middle).height <= area.height) low = middle else high = middle
            }
        }
        val layout = layout(low)
        drawAll {
            canvas.save()
            canvas.translate(area.left.toFloat(), (area.top + area.bottom - layout.height) / 2f)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    /** 原文一個字大約多大。偵測框比字本身大一圈，所以打個折。 */
    private fun glyphSize(block: TranslatedBlock): Int {
        val sizes = block.lines.map { q ->
            min(
                kotlin.math.hypot(q[2] - q[0], q[3] - q[1]),
                kotlin.math.hypot(q[6] - q[0], q[7] - q[1]),
            )
        }.sorted()
        return max(1, (sizes[sizes.size / 2] * 0.85f).toInt())
    }

    private companion object {
        const val MIN_TEXT_PX = 10f
        const val BLACK = 0xFF000000.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
    }
}
