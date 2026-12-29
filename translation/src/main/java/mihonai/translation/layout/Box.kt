package mihonai.translation.layout

import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.min

/** 影像上的矩形（像素；right、bottom 不含）。 */
@Serializable
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun intersects(o: Box): Boolean = left < o.right && o.left < right && top < o.bottom && o.top < bottom

    fun inflate(d: Int): Box = Box(left - d, top - d, right + d, bottom + d)

    fun clip(w: Int, h: Int): Box = Box(max(0, left), max(0, top), min(w, right), min(h, bottom))
}
