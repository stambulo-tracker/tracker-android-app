package com.stambulo.tracker.service

internal class HeartbeatRetryPolicy(private val nowMillis: () -> Long) {
    private var failureStartedAt: Long? = null

    val isRecovering: Boolean get() = failureStartedAt != null

    fun failed() {
        if (failureStartedAt == null) failureStartedAt = nowMillis()
    }

    fun succeeded() {
        failureStartedAt = null
    }

    fun nextDelayMillis(): Long {
        val startedAt = failureStartedAt ?: return NORMAL_INTERVAL_MILLIS
        return when (nowMillis() - startedAt) {
            in 0 until FAST_RECOVERY_WINDOW_MILLIS -> FAST_INTERVAL_MILLIS
            in FAST_RECOVERY_WINDOW_MILLIS until RECOVERY_WINDOW_MILLIS -> RECOVERY_INTERVAL_MILLIS
            else -> NORMAL_INTERVAL_MILLIS
        }
    }

    private companion object {
        const val NORMAL_INTERVAL_MILLIS = 120_000L
        const val FAST_INTERVAL_MILLIS = 20_000L
        const val RECOVERY_INTERVAL_MILLIS = 30_000L
        const val FAST_RECOVERY_WINDOW_MILLIS = 120_000L
        const val RECOVERY_WINDOW_MILLIS = 600_000L
    }
}
