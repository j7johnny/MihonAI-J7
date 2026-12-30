package mihonai.translation.layout

import mihonai.translation.vision.BubbleShape
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 直排的字照對話框的形狀排，用放得下的最大字級。
 *
 * 先試整齊的排法（每欄一樣長）；對話框是橢圓時，角落放不下會讓字變得很小，
 * 這時改成每一欄各自有多長排多長（中間的欄長、兩邊的短）。
 */
object BubbleText {

    /** 一欄：中心在 [centerX]，從 [top] 開始往下排 [cells]。 */
    class Column(val centerX: Float, val top: Float, val cells: List<String>)

    class Layout(val size: Float, val columns: List<Column>)

    /** 字離框線至少要有字級的這麼多倍。 */
    const val MARGIN = 0.22f

    /** 參差不齊的排法，字要大這麼多才值得。 */
    private const val WORTH_RAGGED = 1.12f
    private const val STEP = 0.95f

    /** [smallest] 也放不下時回傳 null。 */
    fun fit(cells: List<String>, shape: BubbleShape, text: Box, smallest: Float, largest: Float): Layout? {
        val anchors = anchors(shape, text)
        val sizes = sizes(smallest, largest)
        val even = sizes.firstNotNullOfOrNull { size -> even(cells, shape, anchors, size) }
        if (even != null && even.size * WORTH_RAGGED >= sizes.first()) return even
        val ragged = sizes.takeWhile { it > (even?.size ?: 0f) * WORTH_RAGGED }
            .firstNotNullOfOrNull { size -> anchors.firstNotNullOfOrNull { ragged(cells, shape, it, size) } }
        return ragged ?: even
    }

    /** 沒有對話框的字：直接排在原文的範圍 [box] 裡，真的放不下就超出去一點。 */
    fun fill(cells: List<String>, box: Box, smallest: Float, largest: Float): Layout {
        val grid = VerticalText.fit(cells, box.width.toFloat(), box.height.toFloat(), smallest, largest)
        val positions = VerticalText.positions(cells, grid.rows)
        val top = (box.top + box.bottom - (positions.maxOf { it.second } + 1) * grid.advance) / 2f
        val right = (box.left + box.right + grid.width) / 2f
        val columns = List(grid.columns) { column ->
            Column(
                right - column * (grid.size + grid.gap) - grid.size / 2f,
                top,
                cells.filterIndexed { i, _ -> positions[i].first == column },
            )
        }
        return Layout(grid.size, columns)
    }

    /** 由大到小要試的字級。 */
    fun sizes(smallest: Float, largest: Float): List<Float> =
        generateSequence(largest) { it * STEP }.takeWhile { it > smallest }.toList() + smallest

    /** 字的中心可以放在哪裡：對話框的重心，不行再試原文的位置。 */
    fun anchors(shape: BubbleShape, text: Box): List<Pair<Float, Float>> =
        listOf(shape.centerX to shape.centerY, (text.left + text.right) / 2f to (text.top + text.bottom) / 2f)

    private fun even(
        cells: List<String>,
        shape: BubbleShape,
        anchors: List<Pair<Float, Float>>,
        size: Float,
    ): Layout? {
        val advance = size * VerticalText.ADVANCE
        val pitch = size * (1 + VerticalText.COLUMN_GAP)
        val target = ln(shape.bounds.height.toFloat() / max(1, shape.bounds.width))
        val maxRows = floor(shape.bounds.height / advance).toInt()
        // 同樣的字級有好幾種排法，挑整體比例最接近對話框的
        val options = (1..maxRows).map { rows -> VerticalText.positions(cells, rows) }
            .distinct()
            .sortedBy { positions ->
                val height = (positions.maxOf { it.second } + 1) * advance
                val width = (positions.maxOf { it.first } + 1) * pitch
                abs(ln(height / width) - target)
            }
        for (positions in options) {
            val count = positions.maxOf { it.first } + 1
            val height = (positions.maxOf { it.second } + 1) * advance
            val contents = List(count) { column -> cells.filterIndexed { i, _ -> positions[i].first == column } }
            for ((x, y) in anchors) {
                val columns = contents.mapIndexed { i, content ->
                    Column(x + ((count - 1) / 2f - i) * pitch, y - height / 2, content)
                }
                if (columns.all { shape.contains(box(it, size).inflate(margin(size))) }) return Layout(size, columns)
            }
        }
        return null
    }

    private fun ragged(cells: List<String>, shape: BubbleShape, anchor: Pair<Float, Float>, size: Float): Layout? {
        val advance = size * VerticalText.ADVANCE
        val pitch = size * (1 + VerticalText.COLUMN_GAP)
        val content = cells.filter { it != VerticalText.NEW_COLUMN }
        val most = (shape.bounds.width / pitch).toInt() + 1
        for (count in 2..most) {
            val spans =
                List(count) { i -> span(shape, anchor.first + ((count - 1) / 2f - i) * pitch, anchor.second, size) }
            val room = spans.map { if (it == null) 0 else floor((it.second - it.first) / advance).toInt() }
            if (room.any { it == 0 } || room.sum() < content.size) continue

            val columns = ArrayList<Column>(count)
            var from = 0
            for (i in 0 until count) {
                val left = content.size - from
                // 照每一欄放得下的比例分，最後一欄才不會只剩一個字
                val share = (left * room[i].toFloat() / room.drop(i).sum()).roundToInt()
                var take = share.coerceIn(min(left, left - room.drop(i + 1).sum()).coerceAtLeast(0), min(left, room[i]))
                // 句尾的標點不放在欄首
                while (from + take < content.size && content[from + take] in VerticalText.NOT_AT_START &&
                    take < room[i]
                ) {
                    take++
                }
                val (top, bottom) = spans[i]!!
                if (take > 0) {
                    columns += Column(
                        anchor.first + ((count - 1) / 2f - i) * pitch,
                        (top + bottom - take * advance) / 2,
                        content.subList(from, from + take),
                    )
                }
                from += take
            }
            if (from == content.size && columns.none { it.cells.first() in VerticalText.NOT_AT_START }) {
                return Layout(size, columns)
            }
        }
        return null
    }

    /** 中心在 [x] 的一欄，從 [y] 往上下最多能延伸到哪裡。 */
    private fun span(shape: BubbleShape, x: Float, y: Float, size: Float): Pair<Float, Float>? {
        val left = (x - size / 2).toInt() - margin(size)
        val right = (x + size / 2).toInt() + margin(size)
        val step = max(1, (size / 4).toInt())
        fun free(top: Int) = shape.contains(Box(left, top, right, top + step))
        val middle = y.toInt()
        if (!free(middle)) return null
        var top = middle
        while (free(top - step)) top -= step
        var bottom = middle + step
        while (free(bottom)) bottom += step
        return (top + margin(size)).toFloat() to (bottom - margin(size)).toFloat()
    }

    fun margin(size: Float): Int = max(1, (size * MARGIN).roundToInt())

    private fun box(column: Column, size: Float) = Box(
        (column.centerX - size / 2).toInt(),
        column.top.toInt(),
        (column.centerX + size / 2).toInt(),
        (column.top + column.cells.size * size * VerticalText.ADVANCE).toInt(),
    )
}
