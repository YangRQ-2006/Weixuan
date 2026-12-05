package cn.yangrq.weixuan.agent.device

import android.graphics.Rect
import kotlin.math.roundToInt

internal enum class ScrollAxis {
    HORIZONTAL,
    VERTICAL,
}

/**
 * 一次滚动的位移幅度。
 *
 * FULL 走惯常的 60% 屏幅；SMALL 只滚 30%，用于把目标项「微调进视野」——
 * 小屏上整屏翻动经常越过目标，模型只能再反向滚一次并重新观察，
 * 而在本地模型上每次观察都是一次带图的完整 prefill。
 */
internal enum class ScrollAmount {
    FULL,
    SMALL,
    ;

    fun nearFraction(): Float = if (this == SMALL) SMALL_NEAR_FRACTION else NEAR_FRACTION

    fun farFraction(): Float = if (this == SMALL) SMALL_FAR_FRACTION else FAR_FRACTION

    companion object {
        const val NEAR_FRACTION = 0.2f
        const val FAR_FRACTION = 0.8f
        const val SMALL_NEAR_FRACTION = 0.35f
        const val SMALL_FAR_FRACTION = 0.65f

        fun parse(value: String?): ScrollAmount =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: FULL
    }
}

/**
 * 滚动方向表示希望显示的新内容所在方向，而不是手指移动方向。
 */
internal enum class ScrollDirection(
    val axis: ScrollAxis,
    val scrollDeltaSign: Int,
) {
    UP(ScrollAxis.VERTICAL, -1),
    DOWN(ScrollAxis.VERTICAL, 1),
    LEFT(ScrollAxis.HORIZONTAL, -1),
    RIGHT(ScrollAxis.HORIZONTAL, 1),
    ;

    fun gestureWithin(bounds: Rect, amount: ScrollAmount = ScrollAmount.FULL): ScrollGesture? {
        if (bounds.isEmpty) return null

        val axisStart = if (axis == ScrollAxis.VERTICAL) bounds.top else bounds.left
        val axisEndExclusive = if (axis == ScrollAxis.VERTICAL) bounds.bottom else bounds.right
        if (axisEndExclusive - axisStart < MIN_GESTURE_SPAN_PX) return null

        val near = pointOnAxis(axisStart, axisEndExclusive, amount.nearFraction())
        val far = pointOnAxis(axisStart, axisEndExclusive, amount.farFraction())
        val perpendicular = if (axis == ScrollAxis.VERTICAL) {
            midpoint(bounds.left, bounds.right)
        } else {
            midpoint(bounds.top, bounds.bottom)
        }

        val startAxis = if (scrollDeltaSign > 0) far else near
        val endAxis = if (scrollDeltaSign > 0) near else far
        return if (axis == ScrollAxis.VERTICAL) {
            ScrollGesture(
                start = ScrollPoint(perpendicular, startAxis),
                end = ScrollPoint(perpendicular, endAxis),
            )
        } else {
            ScrollGesture(
                start = ScrollPoint(startAxis, perpendicular),
                end = ScrollPoint(endAxis, perpendicular),
            )
        }
    }

    companion object {
        fun parse(value: String): ScrollDirection? =
            entries.firstOrNull { direction -> direction.name.equals(value.trim(), ignoreCase = true) }

        private const val MIN_GESTURE_SPAN_PX = 2

        private fun pointOnAxis(start: Int, endExclusive: Int, fraction: Float): Int {
            val endInclusive = endExclusive - 1
            return (start + (endInclusive - start) * fraction)
                .roundToInt()
                .coerceIn(start, endInclusive)
        }

        private fun midpoint(start: Int, endExclusive: Int): Int =
            (start + (endExclusive - start) / 2).coerceAtMost(endExclusive - 1)
    }
}

internal data class ScrollPoint(
    val x: Int,
    val y: Int,
)

internal data class ScrollGesture(
    val start: ScrollPoint,
    val end: ScrollPoint,
)
