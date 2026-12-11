package demo.core

interface Greeter {
    fun greet(target: String): String
}

class DefaultGreeter : Greeter {
    override fun greet(target: String): String = "Hello, $target"
}

fun clampRange(value: Int, low: Int, high: Int): Int {
    if (value < low) return low
    if (value > high) return high
    return value
}

fun clampRange(value: Double, low: Double, high: Double): Double {
    if (value < low) return low
    if (value > high) return high
    return value
}
