import kotlin.math.min

fun clampValue(v: Int): Int = min(v, 42)

fun main() {
    val result = clampValue(99)
    println(result)
}
