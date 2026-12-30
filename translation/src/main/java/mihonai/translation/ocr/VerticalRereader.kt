package mihonai.translation.ocr

import mihonai.translation.layout.Box
import mihonai.translation.vision.BubbleDetector
import mihonai.translation.vision.Bubbles
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * ML Kit 讀橫排很準，讀直排常常認錯字。所以整頁讀過一次之後，把直排的字一個一個切開，
 * 一欄排成橫的一行，整頁的字排在一張白紙上，再讀一次。
 *
 * 第一次的結果用來判斷每一塊字的方向和大小；第二次沒讀到的欄，留用第一次的。
 */
internal class VerticalRereader(private val reader: LineReader) {

    fun read(image: Pixels, first: List<OcrLine>, found: Bubbles): List<OcrLine> {
        val texts = texts(found)
        val areas = texts.mapNotNull { area(image, it, first, isBubble = false) } +
            withoutText(found.bubbles, texts).mapNotNull { area(image, it, first, isBubble = true) }
        if (areas.isEmpty()) return first
        val columns = areas.flatMap { it.columns }
        // 太大的紙很佔記憶體，字多的時候分成幾張
        for (part in columns.chunked(MAX_ROWS)) readSheet(part)
        return merge(first, areas)
    }

    /** 一塊直排的字。[box]：找到的範圍。 */
    private class Area(val box: Box, val columns: List<Column>)

    /** 一欄字。[box]：在原圖上的範圍（包括旁邊的注音）。[dots]：整欄都是「……」。 */
    private class Column(val box: Box, val glyphs: List<Gray>, val dots: Boolean) {
        var text = ""
        var confidence = 0f
    }

    /** 一欄在裁下來的圖上的左右；[right] 包括注音。 */
    private class Span(val from: Int, val until: Int, var right: Int = until) {
        val size get() = until - from
    }

    private fun texts(found: Bubbles): List<Box> = found.texts + found.freeTexts.filter { free ->
        found.texts.none { BubbleDetector.overlap(free, it) >= 0.5f }
    }

    /** 找到對話框、卻沒找到裡面的字在哪裡。 */
    private fun withoutText(bubbles: List<Box>, texts: List<Box>) = bubbles.filter { bubble ->
        texts.none {
            (it.left + it.right) / 2 in bubble.left..bubble.right &&
                (it.top + it.bottom) / 2 in bubble.top..bubble.bottom
        }
    }

    private fun area(image: Pixels, box: Box, first: List<OcrLine>, isBubble: Boolean): Area? {
        // 只有一個字的看不出方向
        val known = first.filter { it.text.length > 1 && isIn(it.box, box) }
        val upright = known.filter { it.vertical }
        val vertical = if (known.isEmpty()) null else upright.size * 2 >= known.size
        val size = if (upright.isEmpty()) null else median(upright.map { it.box.right - it.box.left })
        // 整個對話框的話往內縮一點，框線才會碰到邊、被去掉
        val region = if (isBubble) {
            box.inflate(-max(2, min(box.width, box.height) / 25)).takeIf { !it.isEmpty } ?: return null
        } else {
            region(image, box, upright, size) ?: return null
        }

        val gray = Gray.of(image, region)
        val inverted = gray.values.count { it < DARK } * 2 >= gray.values.size
        // 白字黑底的反過來，之後一律是黑字
        if (inverted) for (i in gray.values.indices) gray.values[i] = 255 - gray.values[i]
        val ink = ink(gray)
        val (spans, width) = columns(ink, vertical, size) ?: return null
        val clean = gray.keepNear(ink)
        val columns = spans.zip(cells(ink, spans, width)).mapNotNull { (span, cuts) ->
            val rows = ink.rows(span)
            val glyphs = cuts.mapNotNull { (from, until) -> glyph(clean, ink, span, from, until, width) }
            if (glyphs.isEmpty()) return@mapNotNull null
            Column(
                Box(
                    region.left + span.from,
                    region.top + rows.first().from,
                    region.left + span.right,
                    region.top + rows.last().until,
                ),
                glyphs,
                dots = span.size < width * 0.3f && rows.size >= 3,
            )
        }
        return if (columns.isEmpty()) null else Area(box, columns)
    }

    /** 要裁下來的範圍：找到的範圍常常少了最後一個字，上下多留一點。 */
    private fun region(image: Pixels, box: Box, upright: List<OcrLine>, size: Float?): Box? {
        val spare = ((size ?: 0f) * 0.4f).roundToInt()
        val top = min(box.top, upright.minOfOrNull { it.box.top.roundToInt() } ?: box.top) - spare
        val bottom = max(box.bottom, upright.maxOfOrNull { it.box.bottom.roundToInt() } ?: box.bottom) + spare
        val margin = max(6, (min(box.width, bottom - top) * 0.1f).roundToInt())
        return Box(box.left, top, box.right, bottom).inflate(margin).clip(image.width, image.height)
            .takeIf { !it.isEmpty }
    }

    /** 哪些點是字。對話框的線、圖的線條會碰到裁切的邊，字不會：連到邊上的都不算。 */
    private fun ink(gray: Gray): Ink {
        val w = gray.width
        val h = gray.height
        val edge = BooleanArray(w * h)
        val waiting = IntArray(w * h)
        var count = 0
        fun visit(x: Int, y: Int) {
            val i = y * w + x
            // 淡的邊緣也算連著，線才不會斷
            if (edge[i] || gray.values[i] >= FAINT) return
            edge[i] = true
            waiting[count++] = i
        }
        for (x in 0 until w) {
            visit(x, 0)
            visit(x, h - 1)
        }
        for (y in 0 until h) {
            visit(0, y)
            visit(w - 1, y)
        }
        while (count > 0) {
            val i = waiting[--count]
            for (y in max(0, i / w - 1)..min(h - 1, i / w + 1)) {
                for (x in max(0, i % w - 1)..min(w - 1, i % w + 1)) visit(x, y)
            }
        }
        return Ink(w, h, BooleanArray(w * h) { gray.values[it] < DARK && !edge[it] })
    }

    /** 每一欄（由右到左）和一個字的寬度；是橫排的話回傳 null。 */
    private fun columns(ink: Ink, knownVertical: Boolean?, knownSize: Float?): Pair<List<Span>, Float>? {
        val columns = runs(ink.width) { x -> (0 until ink.height).any { ink[x, it] } }
        val rows = ink.rows(Span(0, ink.width))
        if (columns.isEmpty()) return null
        if (knownVertical != true && !looksVertical(columns, rows, knownVertical)) return null

        var size = knownSize ?: percentile(columns.map { it.size.toFloat() }, 0.8f)
        val merged = ArrayList<Span>()
        for (span in columns) {
            // 一個字左右兩半分開的併回去
            val last = merged.lastOrNull()
            if (last != null && span.until - last.from <= size * 1.1f) {
                merged[merged.lastIndex] = Span(last.from, span.until)
            } else {
                merged += span
            }
        }
        val wide = merged.map { it.size.toFloat() }.filter { it > size * 0.6f }
        if (wide.isNotEmpty()) size = if (wide.size < 3) wide.max() else percentile(wide, 0.75f)
        if (size < MIN_SIZE) return null

        val kept = ArrayList<Span>()
        for (span in merged) {
            val inside = ink.rows(span)
            val tall = inside.last().until - inside.first().from
            // 細的欄：整欄都是「……」「ー」的留下；其他的是注音或碎屑，不讀，但緊跟在一欄右邊的要一起抹掉
            if (span.size >= size * 0.62f || (span.size < size * 0.3f && tall > size * 0.8f)) {
                kept += span
            } else {
                kept.lastOrNull()?.takeIf { it.size >= size * 0.62f && span.until - it.until <= size * 0.7f }?.right =
                    span.until
            }
        }
        return if (kept.isEmpty()) null else kept.asReversed().toList() to size
    }

    /** 直排時，欄和欄之間的空比字和字之間的空大。第一次讀成橫排的，要很明顯才推翻。 */
    private fun looksVertical(columns: List<Span>, rows: List<Span>, known: Boolean?): Boolean {
        if (columns.size < 2 || rows.size < 2) {
            return known == null &&
                rows.last().until - rows.first().from > (columns.last().until - columns.first().from) * 1.5f
        }
        fun gap(spans: List<Span>) = median(spans.zipWithNext { a, b -> (b.from - a.until).toFloat() })
        return gap(columns) > gap(rows) * (if (known == null) 1.2f else 1.4f)
    }

    /** 每一欄從哪裡到哪裡是一個字。直排的字距固定，所以整塊共用一個字距，找切到的筆畫最少的切法。 */
    private fun cells(ink: Ink, spans: List<Span>, size: Float): List<List<Pair<Int, Int>>> {
        val profiles = spans.map { span ->
            FloatArray(ink.height) { y -> (span.from until span.until).count { ink[it, y] } / size }
        }
        var best: List<List<Int>> = emptyList()
        var bestCost = Float.MAX_VALUE
        for (step in 0..PITCHES) {
            val pitch = size * (0.94f + 0.03f * step)
            val cuts = profiles.map { cut(it, pitch) }
            // 字距越大，切的刀數越少，除以刀數才公平
            val cost = cuts.sumOf { it.first.toDouble() }.toFloat() / max(1, cuts.sumOf { it.second.size - 1 })
            if (cost < bestCost - 1e-6f) {
                bestCost = cost
                best = cuts.map { it.second }
            }
        }
        return best.map { it.zipWithNext() }
    }

    /** [profile] 是每一列有多少筆畫。回傳切到的筆畫（字距不均勻也算代價）和每一刀的位置。 */
    private fun cut(profile: FloatArray, pitch: Float): Pair<Float, List<Int>> {
        val first = profile.indexOfFirst { it > 0 }
        val end = profile.indexOfLast { it > 0 } + 1
        val n = end + pitch.roundToInt() + 2
        val cost = FloatArray(n) { Float.MAX_VALUE }
        val from = IntArray(n) { -1 }
        // 「一」「ー」的上面本來就空半格
        for (y in max(0, (first - pitch * 0.5f).roundToInt())..first) cost[y] = 0f
        val steps = max(2, (pitch * 0.78f).roundToInt())..(pitch * 1.25f).roundToInt()
        for (y in first + 1 until n) {
            val here = profile.getOrElse(y) { 0f }
            for (step in steps) {
                if (step > y || cost[y - step] == Float.MAX_VALUE) continue
                val uneven = (step - pitch) / pitch
                val total = cost[y - step] + 6 * uneven * uneven + here
                if (total < cost[y]) {
                    cost[y] = total
                    from[y] = y - step
                }
            }
        }
        val last = (end until n).minBy { cost[it] }
        return cost[last] to generateSequence(last) { from[it].takeIf { y -> y >= 0 } }.toList().asReversed()
    }

    /** 切下一個字，縮放好、放進一個方格裡。 */
    private fun glyph(gray: Gray, ink: Ink, span: Span, from: Int, until: Int, size: Float): Gray? {
        val rows = ink.rows(span, max(0, from), min(ink.height, until))
        if (rows.isEmpty()) return null
        val top = rows.first().from
        val bottom = rows.last().until
        val used = (span.from until span.until).filter { x -> (top until bottom).any { ink[x, it] } }
        val left = used.first()
        val right = used.last() + 1

        val scale = CELL * 0.9f / size
        val scaled = gray.crop(left, top, right, bottom).resize(
            max(1, ((right - left) * scale).roundToInt()),
            max(1, ((bottom - top) * scale).roundToInt()),
        )
        // 直的「ー」「…」「〜」轉成橫的。「！」中間斷一次，不轉
        val turned = right - left < size * 0.3f && bottom - top > size * 0.55f && rows.size != 2
        val glyph = if (turned) scaled.turnLeft() else scaled

        val square = Gray.white(max(CELL, glyph.width), CELL)
        val offset = (left + right - span.from - span.until) / 2f
        // 直排的小字（っゃ）和標點靠右上，橫排靠左下
        val small = !turned && right - left < size * 0.8f && offset > size * 0.05f
        val x = when {
            turned -> (square.width - glyph.width) / 2
            small -> (CELL * 0.12f).roundToInt()
            else -> (offset * scale + (CELL - glyph.width) / 2f).roundToInt()
        }
        val y = if (small) CELL - glyph.height - 3 else (CELL - glyph.height) / 2
        square.draw(
            glyph,
            x.coerceIn(0, max(0, square.width - glyph.width)),
            y.coerceIn(0, max(0, CELL - glyph.height)),
        )
        return square
    }

    /** 每一欄排成一行，讀出來的字放回那一欄。 */
    private fun readSheet(columns: List<Column>) {
        val height = columns.size * ROW + 2 * MARGIN
        // 太窄的圖會被當成條漫切成幾段讀
        val width = max(columns.maxOf { column -> column.glyphs.sumOf { it.width } } + 2 * MARGIN, (height + 1) / 2)
        val sheet = Gray.white(width, height)
        columns.forEachIndexed { row, column ->
            var x = MARGIN
            for (glyph in column.glyphs) {
                sheet.draw(glyph, x, MARGIN + row * ROW)
                x += glyph.width
            }
        }
        val lines = reader.read(sheet.toPixels()).groupBy { line ->
            val middle = (line.box.top + line.box.bottom) / 2
            ((middle - MARGIN - CELL / 2f) / ROW).roundToInt().coerceIn(columns.indices)
        }
        for ((row, parts) in lines) {
            columns[row].text = parts.sortedBy { it.box.left }.joinToString("") { it.text }
            columns[row].confidence = parts.minOf { it.confidence }
        }
    }

    private fun merge(first: List<OcrLine>, areas: List<Area>): List<OcrLine> {
        val result = ArrayList(first)
        for (area in areas) {
            val (read, unread) = area.columns.partition { column -> column.text.any { it.isLetterOrDigit() } }
            if (read.isEmpty()) continue
            result.removeAll { old ->
                (isIn(old.box, area.box) || read.any { covers(it, old) }) && unread.none { covers(it, old) }
            }
            // 只有點的欄 ML Kit 常常不回報，但譯文貼上去之前要抹掉
            for (column in read + unread.filter { it.dots && result.none { old -> covers(it, old) } }) {
                val text = if (column in read) column.text else "……"
                result += OcrLine(text, column.box.toTextBox(column.confidence), column.confidence, vertical = true)
            }
        }
        return result
    }

    /** 第一次讀到的 [line] 就是這一欄。 */
    private fun covers(column: Column, line: OcrLine) = line.vertical &&
        (line.box.left + line.box.right) / 2 in column.box.left.toFloat()..column.box.right.toFloat() &&
        line.box.bottom > column.box.top && line.box.top < column.box.bottom

    private fun Box.toTextBox(score: Float) = TextBox(
        floatArrayOf(left.toFloat(), right.toFloat(), right.toFloat(), left.toFloat()),
        floatArrayOf(top.toFloat(), top.toFloat(), bottom.toFloat(), bottom.toFloat()),
        score,
    )

    /** 哪些點是字。 */
    private class Ink(val width: Int, val height: Int, private val dots: BooleanArray) {
        operator fun get(x: Int, y: Int) = dots[y * width + x]

        /** 這一欄裡，有筆畫的是哪幾段。 */
        fun rows(span: Span, from: Int = 0, until: Int = height) =
            runs(until - from) { y -> (span.from until span.until).any { this[it, from + y] } }
                .map { Span(it.from + from, it.until + from) }
    }

    /** 灰階的圖，0 是黑、255 是白。 */
    private class Gray(val width: Int, val height: Int, val values: IntArray) {

        fun crop(left: Int, top: Int, right: Int, bottom: Int) = Gray(
            right - left,
            bottom - top,
            IntArray((right - left) * (bottom - top)) { i ->
                values[(top + i / (right - left)) * width + left + i % (right - left)]
            },
        )

        /** 只留字和緊鄰的一圈，去掉的線條和網點變成白的。 */
        fun keepNear(ink: Ink) = Gray(
            width,
            height,
            IntArray(width * height) { i ->
                val x = i % width
                val y = i / width
                val near = (max(0, y - 1)..min(height - 1, y + 1)).any { v ->
                    (max(0, x - 1)..min(width - 1, x + 1)).any { u -> ink[u, v] }
                }
                if (near) values[i] else 255
            },
        )

        fun resize(w: Int, h: Int): Gray {
            val across = Weights(width, w)
            val down = Weights(height, h)
            val half = FloatArray(w * height)
            for (y in 0 until height) {
                for (x in 0 until w) half[y * w + x] = across.sum(x) { values[y * width + it].toFloat() }
            }
            return Gray(
                w,
                h,
                IntArray(w * h) { i -> down.sum(i / w) { half[it * w + i % w] }.roundToInt().coerceIn(0, 255) },
            )
        }

        /** 逆時針轉 90 度：由上到下變成由左到右。 */
        fun turnLeft() = Gray(
            height,
            width,
            IntArray(width * height) { i -> values[i % height * width + width - 1 - i / height] },
        )

        fun draw(other: Gray, left: Int, top: Int) {
            for (y in 0 until min(other.height, height - top)) {
                other.values.copyInto(
                    values,
                    (top + y) * width + left,
                    y * other.width,
                    y * other.width + min(other.width, width - left),
                )
            }
        }

        fun toPixels() =
            Pixels(width, height, IntArray(values.size) { (0xFF shl 24) or (values[it] * 0x010101) })

        companion object {
            fun white(width: Int, height: Int) = Gray(width, height, IntArray(width * height) { 255 })

            fun of(image: Pixels, box: Box) = Gray(
                box.width,
                box.height,
                IntArray(box.width * box.height) { i ->
                    val p = image.argb[(box.top + i / box.width) * image.width + box.left + i % box.width]
                    (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                },
            )
        }
    }

    /** 一個方向的縮放（bicubic）：輸出的每一格由哪幾格、各佔多少組成。縮小時多取幾格平均。 */
    private class Weights(from: Int, to: Int) {
        private val starts = IntArray(to)
        private val weights: List<FloatArray>

        init {
            val step = from.toFloat() / to
            val stretch = max(1f, step)
            weights = List(to) { i ->
                val center = (i + 0.5f) * step
                val start = max(0, floor(center - 2 * stretch + 0.5f).toInt())
                val end = min(from, ceil(center + 2 * stretch - 0.5f).toInt() + 1)
                starts[i] = start
                val raw = FloatArray(end - start) { cubic((start + it + 0.5f - center) / stretch) }
                val total = raw.sum()
                FloatArray(raw.size) { raw[it] / total }
            }
        }

        inline fun sum(i: Int, value: (Int) -> Float): Float {
            var total = 0f
            weights[i].forEachIndexed { k, weight -> total += weight * value(starts[i] + k) }
            return total
        }

        private fun cubic(distance: Float): Float {
            val x = abs(distance)
            return when {
                x < 1 -> (1.5f * x - 2.5f) * x * x + 1
                x < 2 -> ((-0.5f * x + 2.5f) * x - 4) * x + 2
                else -> 0f
            }
        }
    }

    private companion object {
        /** 排在紙上的字的大小、行距、四周留白。 */
        const val CELL = 48
        const val ROW = 74
        const val MARGIN = 24
        const val MAX_ROWS = 40

        /** 比這個暗的是筆畫；比 [FAINT] 暗的是筆畫淡淡的邊緣。 */
        const val DARK = 128
        const val FAINT = 200

        /** 比這個小的字放大了也讀不出來。 */
        const val MIN_SIZE = 10

        /** 試幾種字距：字寬的 0.94 倍起，每次加 0.03。 */
        const val PITCHES = 11

        inline fun runs(length: Int, filled: (Int) -> Boolean): List<Span> {
            val found = ArrayList<Span>()
            var start = -1
            for (i in 0..length) {
                val on = i < length && filled(i)
                if (on && start < 0) start = i
                if (!on && start >= 0) {
                    found += Span(start, i)
                    start = -1
                }
            }
            return found
        }

        /** [line] 有一半以上在 [area] 裡。 */
        fun isIn(line: TextBox, area: Box): Boolean {
            val w = min(line.right, area.right.toFloat()) - max(line.left, area.left.toFloat())
            val h = min(line.bottom, area.bottom.toFloat()) - max(line.top, area.top.toFloat())
            return w > 0 && h > 0 && w * h > (line.right - line.left) * (line.bottom - line.top) * 0.5f
        }

        fun median(values: List<Float>) = percentile(values, 0.5f)

        fun percentile(values: List<Float>, part: Float): Float {
            val sorted = values.sorted()
            val at = part * (sorted.size - 1)
            val low = at.toInt()
            return sorted[low] + (sorted[min(low + 1, sorted.lastIndex)] - sorted[low]) * (at - low)
        }
    }
}
