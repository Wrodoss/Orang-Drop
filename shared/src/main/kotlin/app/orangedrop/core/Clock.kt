package app.orangedrop.core

/** Time source, injectable so expiry and rate-limit logic can be tested without sleeping. */
fun interface Clock {
    fun nowMs(): Long

    companion object {
        val SYSTEM: Clock = Clock { java.lang.System.currentTimeMillis() }
    }
}
