package com.kei.pulse.model

/**
 * The autocalibrate duty sweep, with the fan's I/O injected. The fan is powered ON first: with "Allow fan to turn
 * off" the Custom fan may sit at power state 0 (off), where every duty write would read 0 RPM and the sweep would
 * learn nothing. The sweep only writes plain duties (never OFF or hysteresis), so it behaves as upstream whatever
 * the setting; the Custom fan service stands down while it runs and re-asserts its own state afterwards.
 */
object FanSweep {
    suspend fun run(
        steps: List<Int>,
        period: Int,
        powerOn: () -> Unit,
        writeDuty: (Int) -> Unit,
        settle: suspend () -> Unit,
        readRpm: () -> Int?,
    ): List<FanCalibrationSample> {
        powerOn()
        return steps.map { pct ->
            writeDuty(FanCurve.percentToDuty(pct, period))
            settle()
            FanCalibrationSample(pct, readRpm() ?: 0)
        }
    }
}
