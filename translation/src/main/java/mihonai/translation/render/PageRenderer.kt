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
import mihonai.translation.layout.BubbleText
import mihonai.translation.layout.TextInk
import mihonai.translation.layout.VerticalText
import mihonai.translation.ocr.Pixels
import mihonai.translation.ocr.TextBlock
import mihonai.translation.vision.BackgroundRepair
import mihonai.translation.vision.BubbleShape
import mihonai.translation.vision.Hole
import mihonai.translation.vision.Patch
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** 把譯文畫到原圖上：抹掉原文、找出對話框裡能用的空間、照原本的方向和顏色排字。 */
class PageRenderer {

    private val typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)

    /** 底色和字的顏色，以及背景是不是素色（多半是對話框）。 */
    private class Style(val ink: TextInk, val flat: Boolean)

    private fun style(image: Pixels, block: TranslatedBlock) = style(image, block.box, block.lines)

    private fun style(image: Pixels, box: Box, lines: List<List<Float>>): Style {
        val ink = sampleInk(image, box, lines)
        return Style(ink, PageEraser.isFlat(image, lines, ink.background))
    }

    /** 直接畫在圖上的字（多半是狀聲詞）。底色乾淨的不算：可能是旁白，或沒偵測到的對話框。 */
    internal fun isOnArtwork(image: Pixels, block: TextBlock): Boolean =
        block.bubble == null && !style(image, block.box, block.corners).flat

    /** 字後面是圖畫、要用模型補的地方（素色的對話框不用）。補好之後交給 [render]。 */
    internal fun holes(image: Pixels, page: PageTranslation): List<Hole> {
        val lines = page.blocks.filter { it.target.isNotBlank() && !style(image, it).flat }.flatMap { it.lines }
        return if (lines.isEmpty()) emptyList() else BackgroundRepair.holes(image, lines)
    }

    internal fun render(image: Pixels, page: PageTranslation, patches: List<Patch> = emptyList()): Bitmap {
        val blocks = page.blocks.filter { it.target.isNotBlank() }
        // 先全部量好、抹掉，再畫字，才不會抹到隔壁剛畫好的譯文
        val styles = blocks.map { style(image, it) }
        blocks.zip(styles) { block, style ->
            if (style.flat) {
                PageEraser.paint(image, block.lines, style.ink.background)
            } else {
                PageEraser.repair(image, block.lines, patches)
            }
        }
        val shapes = blocks.zip(styles) { block, style ->
            if (!style.flat) return@zip null
            val others = blocks.filter { it !== block }.map { it.box }
            BubbleShape.find(image, block.box, style.ink.background, block.bubble, others)
        }
        val bitmap = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(image.argb, 0, image.width, 0, 0, image.width, image.height)
        val canvas = Canvas(bitmap)
        for ((i, block) in blocks.withIndex()) drawText(canvas, image, block, styles[i], shapes[i])
        return bitmap
    }

    private fun sampleInk(image: Pixels, box: Box, lines: List<List<Float>>): TextInk {
        val region = box.inflate(max(4, glyphSize(lines) / 3)).clip(image.width, image.height)
        val pixels = IntArray(region.width * region.height)
        for (y in 0 until region.height) {
            val from = (region.top + y) * image.width + region.left
            image.argb.copyInto(pixels, y * region.width, from, from + region.width)
        }
        val inner = Box(
            box.left - region.left,
            box.top - region.top,
            box.right - region.left,
            box.bottom - region.top,
        )
        return TextInk.sample(pixels, region.width, inner) ?: TextInk(WHITE, BLACK)
    }

    private fun drawText(
        canvas: Canvas,
        image: Pixels,
        block: TranslatedBlock,
        style: Style,
        shape: BubbleShape?,
    ) {
        val original = glyphSize(block.lines).toFloat()
        val smallest = min(original, max(MIN_TEXT_PX, image.width / 90f))
        val largest = max(smallest, original * 1.15f)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = this@PageRenderer.typeface
            // 標點的位置和部分字形依語言不同
            textLocale = Locale.TRADITIONAL_CHINESE
        }
        val draw = if (block.vertical) {
            planVertical(canvas, block, shape, smallest, largest, paint)
        } else {
            planHorizontal(canvas, block, shape, smallest, largest, paint)
        } ?: return

        if (!style.flat) {
            // 背景是圖畫：加上反差色的描邊，字才看得清楚
            paint.style = Paint.Style.STROKE
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeWidth = original * 0.22f
            paint.color = TextInk.readableOn(style.ink.text)
            draw()
        }
        paint.style = Paint.Style.FILL
        paint.color = style.ink.text
        draw()
    }

    private fun planVertical(
        canvas: Canvas,
        block: TranslatedBlock,
        shape: BubbleShape?,
        smallest: Float,
        largest: Float,
        paint: TextPaint,
    ): (() -> Unit)? {
        val cells = VerticalText.cells(block.target)
        if (cells.isEmpty()) return null
        val layout = shape?.let { BubbleText.fit(cells, it, block.box, smallest, largest) }
            ?: BubbleText.fill(cells, block.box, smallest, largest)
        return {
            paint.textSize = layout.size
            paint.textAlign = Paint.Align.CENTER
            val advance = layout.size * VerticalText.ADVANCE
            val metrics = paint.fontMetrics
            val baseline = (advance - metrics.ascent - metrics.descent) / 2f
            for (column in layout.columns) {
                column.cells.forEachIndexed { row, cell ->
                    // 兩位數字併成一格（縱中橫）時壓窄到一個字寬
                    paint.textScaleX = 1f
                    paint.textScaleX = min(1f, layout.size / max(1f, paint.measureText(cell)))
                    canvas.drawText(cell, column.centerX, column.top + row * advance + baseline, paint)
                }
            }
            paint.textScaleX = 1f
        }
    }

    private fun planHorizontal(
        canvas: Canvas,
        block: TranslatedBlock,
        shape: BubbleShape?,
        smallest: Float,
        largest: Float,
        paint: TextPaint,
    ): () -> Unit {
        val text = block.target
        fun layout(size: Float, width: Int): StaticLayout {
            paint.textSize = size
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, max(1, width))
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                // 每行差不多長，不要最後一行只剩一兩個字
                .setBreakStrategy(LineBreaker.BREAK_STRATEGY_BALANCED)
                .build()
        }
        fun plan(size: Float, layout: StaticLayout, left: Float, top: Float): () -> Unit = {
            paint.textSize = size
            canvas.save()
            canvas.translate(left, top)
            layout.draw(canvas)
            canvas.restore()
        }

        val sizes = BubbleText.sizes(smallest, largest)
        if (shape != null) {
            val anchors = BubbleText.anchors(shape, block.box)
            for (size in sizes) {
                val margin = BubbleText.margin(size)
                // 對話框上下兩頭比較窄：換窄一點、多幾行，常常就放得下
                for (ratio in WIDTHS) {
                    val layout = layout(size, (shape.bounds.width * ratio).toInt())
                    if (layout.height > shape.bounds.height) break
                    // 標點不放在行首（例如「哎呀？」換行「！！」）
                    if ((1 until layout.lineCount).any { text[layout.getLineStart(it)] in NOT_AT_START }) continue
                    for ((x, y) in anchors) {
                        val left = x - layout.width / 2f
                        val top = y - layout.height / 2f
                        val fits = (0 until layout.lineCount).all { line ->
                            shape.contains(
                                Box(
                                    (left + layout.getLineLeft(line)).toInt() - margin,
                                    (top + layout.getLineTop(line)).toInt(),
                                    (left + layout.getLineRight(line)).toInt() + margin,
                                    (top + layout.getLineBottom(line)).toInt(),
                                ),
                            )
                        }
                        if (fits) return plan(size, layout, left, top)
                    }
                }
            }
        }
        val box = block.box
        val size = sizes.firstOrNull { layout(it, box.width).height <= box.height } ?: smallest
        val layout = layout(size, box.width)
        return plan(size, layout, box.left.toFloat(), (box.top + box.bottom - layout.height) / 2f)
    }

    /** 原文一個字大約多大。偵測框比字本身大一圈，所以打個折。 */
    private fun glyphSize(lines: List<List<Float>>): Int {
        val sizes = lines.map { q ->
            min(
                kotlin.math.hypot(q[2] - q[0], q[3] - q[1]),
                kotlin.math.hypot(q[6] - q[0], q[7] - q[1]),
            )
        }.sorted()
        return max(1, (sizes[sizes.size / 2] * 0.85f).toInt())
    }

    private companion object {
        const val NOT_AT_START = "，。、！？：；…」』）!?,.:;)"
        const val MIN_TEXT_PX = 10f
        val WIDTHS = listOf(0.95f, 0.85f, 0.75f, 0.65f, 0.55f, 0.45f)
        const val BLACK = 0xFF000000.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
    }
}
