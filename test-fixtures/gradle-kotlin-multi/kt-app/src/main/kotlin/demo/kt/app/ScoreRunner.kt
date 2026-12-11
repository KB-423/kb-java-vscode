package demo.kt.app

import demo.kt.domain.DefaultScorePolicy
import demo.kt.domain.ScorePolicy
import demo.kt.domain.normalizeScore
import demo.kt.domain.toBadge
import demo.kt.generated.GeneratedRegistry
import kotlin.math.max
import kotlin.math.min

class ScoreRunner(private val policy: ScorePolicy = DefaultScorePolicy()) {
    fun run(label: String, raw: Int): String {
        val bounded = min(max(policy.evaluate(raw), 0), 100)
        val normalized = normalizeScore(bounded)
        return "${label.toBadge()}:${GeneratedRegistry.SCHEMA_VERSION}=$normalized"
    }
}

fun main() {
    val runner = ScoreRunner()
    println(runner.run("kotlin", 88))
}
