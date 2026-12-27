package com.kei.pulse.model

/**
 * Android's thermal headroom (`PowerManager.getThermalHeadroom`): 1.0 is the SEVERE line, so holding it near 1.0
 * keeps the device short of CRITICAL. The API returns NaN when called faster than about once a second or when the
 * device doesn't support it, so this samples at most every [MIN_INTERVAL_MS], reuses the last good value between
 * calls, and reports null (the caller falls back to the temperature) once that value is older than [STALE_MS].
 */
class ThermalHeadroomSampler(private val read: (forecastSeconds: Int) -> Float) {
    private var lastValue: Float? = null
    private var lastGoodMs = Long.MIN_VALUE
    private var lastCallMs = Long.MIN_VALUE

    @Synchronized
    fun sample(nowMs: Long): Float? {
        if (lastCallMs == Long.MIN_VALUE || nowMs - lastCallMs >= MIN_INTERVAL_MS) {
            lastCallMs = nowMs
            val v = runCatching { read(FORECAST_SECONDS) }.getOrDefault(Float.NaN)
            if (v.isFinite() && v >= 0f) {
                lastValue = v
                lastGoodMs = nowMs
            }
        }
        return lastValue?.takeIf { nowMs - lastGoodMs <= STALE_MS }
    }

    companion object {
        const val FORECAST_SECONDS = 10
        const val MIN_INTERVAL_MS = 1_100L
        const val STALE_MS = 10_000L
        const val TARGET_DEFAULT = 1.0f
        const val TARGET_MIN = 0.80f
        const val TARGET_MAX = 1.20f

        /** The displayed "thermal load": headroom as a whole percent, 100 = Android's severe line. */
        fun loadPercent(headroom: Float): Int = Math.round(headroom * 100f)

        /** Dashboard colour position (0 calm .. 1 hot): 1.0 (SEVERE) is the midpoint, 1.4 and up is red. */
        fun meterFraction(headroom: Float): Float = ((headroom - 0.6f) / 0.8f).coerceIn(0f, 1f)
    }
}
