val greetingPrefix = "hello"

fun formatGreeting(target: String, times: Int): String = "$greetingPrefix:$target:$times"

val output = formatGreeting("kts", 3)
println(output)
