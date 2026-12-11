package demo.mixed

import demo.core.CoreUtil
import demo.core.Greeter
import demo.core.clampRange
import demo.mixed.JavaMathHelper.clamp
import java.lang.Math.abs
import kotlin.math.max
import kotlin.math.min

fun clampScore(raw: Int): Int {
    val bounded = clamp(raw, 0, 100)
    val lo = min(bounded, 100)
    val hi = max(lo, 0)
    return clampRange(abs(hi), 0, 100)
}

class MixedPresenter(
    private val primaryTitle: String,
    private val secondaryTitle: String
) {
    fun present(greeter: Greeter, score: Int): String {
        val badge: String = CoreUtil.formatBadge(primaryTitle)
        return "$badge ${greeter.greet(secondaryTitle)} (${clampScore(score)})"
    }
}
