package demo.kt.domain

interface ScorePolicy {
    fun evaluate(raw: Int): Int
}

class DefaultScorePolicy : ScorePolicy {
    override fun evaluate(raw: Int): Int = normalizeScore(raw)
}

fun normalizeScore(raw: Int): Int = raw.coerceIn(0, 100)

fun normalizeScore(raw: Double): Double = raw.coerceIn(0.0, 100.0)

fun String.toBadge(): String = "[$this]"
