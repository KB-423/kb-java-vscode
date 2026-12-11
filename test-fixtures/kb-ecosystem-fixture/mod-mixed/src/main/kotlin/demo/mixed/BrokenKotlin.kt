package demo.mixed

fun brokenKotlin(): String {
    val bad: NonExistentKotlinType = TODO()
    return 123
}
