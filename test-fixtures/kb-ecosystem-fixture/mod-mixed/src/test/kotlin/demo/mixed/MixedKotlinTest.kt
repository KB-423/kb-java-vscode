package demo.mixed

import demo.core.DefaultGreeter

class MixedKotlinTest {
    fun verify(): String {
        val presenter = MixedPresenter("One", "Two")
        return presenter.present(DefaultGreeter(), 75)
    }
}
