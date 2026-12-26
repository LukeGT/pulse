package com.kei.pulse.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Autocalibrate: an EVGA-style duty→RPM sweep is reduced to (a) the fan's real min-spin % — the lowest
 * duty that actually moves air on THIS unit — and (b) a recommended temp→% curve anchored to that
 * min-spin. Pure; the live sweep (writing duty, reading the tach) is verified on-device.
 */
class FanCalibrationTest {

    /** A clean sweep: fan starts moving around 30%, RPM rises with duty. */
    private fun risingSweep() = listOf(
        FanCalibrationSample(20, 0),
        FanCalibrationSample(30, 1200),
        FanCalibrationSample(40, 2600),
        FanCalibrationSample(60, 4200),
        FanCalibrationSample(80, 5400),
        FanCalibrationSample(100, 6000),
    )

    @Test fun `min-spin is the lowest duty where the fan actually starts moving air`() {
        val cal = FanCalibration.fromSweep(risingSweep())
        // 20% reads 0 RPM (stalled); 30% is the first duty with a real RPM rise → that's min-spin.
        assertEquals(30, cal.minSpinPercent)
    }

    @Test fun `max rpm is the top of the observed sweep`() {
        assertEquals(6000, FanCalibration.fromSweep(risingSweep()).maxRpm)
    }

    @Test fun `min-spin never drops below the vendor-safe floor`() {
        // A fan that already spins at the lowest swept duty must still not calibrate below MIN_PERCENT.
        val cal = FanCalibration.fromSweep(
            listOf(FanCalibrationSample(5, 1000), FanCalibrationSample(100, 6000)),
        )
        assertTrue("min-spin ${cal.minSpinPercent} < floor", cal.minSpinPercent >= FanCurve.MIN_PERCENT)
    }

    @Test fun `recommended curve runs from min-spin when cool to 100 percent at the thermal trip`() {
        val curve = FanCalibration.fromSweep(risingSweep()).recommendedCurve
        val pts = curve.points.sortedBy { it.tempC }
        assertEquals("cool anchor = min-spin", 30, pts.first().percent)
        assertEquals("hot anchor temp = thermal trip", FanCurve.THERMAL_OVERRIDE_C, pts.last().tempC)
        assertEquals("hot anchor = full", 100, pts.last().percent)
    }

    @Test fun `recommended curve is monotonic non-decreasing`() {
        val pts = FanCalibration.fromSweep(risingSweep()).recommendedCurve.points.sortedBy { it.tempC }
        for (i in 1 until pts.size) {
            assertTrue("percent dropped at ${pts[i].tempC}C", pts[i].percent >= pts[i - 1].percent)
        }
    }

    @Test fun `an unreadable tach (all-zero rpm) falls back to the safe default curve`() {
        val cal = FanCalibration.fromSweep(
            listOf(FanCalibrationSample(20, 0), FanCalibrationSample(100, 0)),
        )
        assertEquals(FanCurve.DEFAULT, cal.recommendedCurve)
        assertEquals(FanCurve.MIN_PERCENT, cal.minSpinPercent)
        assertEquals(0, cal.maxRpm)
    }

    @Test fun `no samples falls back to the safe default curve`() {
        val cal = FanCalibration.fromSweep(emptyList())
        assertEquals(FanCurve.DEFAULT, cal.recommendedCurve)
        assertEquals(FanCurve.MIN_PERCENT, cal.minSpinPercent)
    }

    // --- adaptive: each fan's own RPM-vs-duty curve, anchored to its measured idle temp ---

    @Test fun `comfort percent is the duty at a comfortable working RPM, not full blast`() {
        // maxRpm 10000; comfort target = 60% of that = 6000 RPM, first reached at 40% duty.
        val cal = FanCalibration.fromSweep(
            listOf(
                FanCalibrationSample(20, 0), FanCalibrationSample(40, 6000),
                FanCalibrationSample(60, 9000), FanCalibrationSample(100, 10000),
            ),
        )
        assertEquals(40, cal.comfortPercent)
    }

    @Test fun `the curve stays at or below the comfort level until it gets hot`() {
        // Below the hot knee the fan should be quiet (≤ comfort); it only ramps toward full near the trip.
        val cal = FanCalibration.fromSweep(risingSweep(), idleTempC = 45)
        val belowHot = cal.recommendedCurve.percentFor(70) // 70°C is still "normal", not hot
        assertTrue("curve at 70C ($belowHot) should not exceed comfort (${cal.comfortPercent})",
            belowHot <= cal.comfortPercent)
    }

    @Test fun `the curve is anchored to the measured idle temperature`() {
        val cool = FanCalibration.fromSweep(risingSweep(), idleTempC = 48).recommendedCurve
            .points.minByOrNull { it.tempC }!!
        assertEquals(48, cool.tempC) // the quiet/min-spin anchor sits at the device's real idle temp
    }

    @Test fun `two different fans produce two different curves (it actually adapts)`() {
        val quietFan = FanCalibration.fromSweep(
            listOf(FanCalibrationSample(20, 0), FanCalibrationSample(40, 4500), FanCalibrationSample(100, 5000)),
        )
        val rampyFan = FanCalibration.fromSweep(
            listOf(FanCalibrationSample(20, 0), FanCalibrationSample(60, 1500), FanCalibrationSample(100, 6000)),
        )
        assertNotEquals(quietFan.recommendedCurve, rampyFan.recommendedCurve)
    }

    @Test fun `the message gives the fan levels it learned and never an RPM`() {
        assertEquals(
            "Fan calibrated: 30 % at idle, 60 % for everyday play.",
            FanCalibration.fromSweep(risingSweep()).message(),
        )
    }

    @Test fun `a sensor that reads nothing is not called a calibration`() {
        val silent = FanCalibration.fromSweep(listOf(FanCalibrationSample(20, 0), FanCalibrationSample(100, 0)))
        val message = "The fan's sensor gave no reading, so PULSE set its standard curve."
        assertEquals(message, silent.message())
        assertEquals(FanCurve.DEFAULT, silent.recommendedCurve)
        assertEquals(message, FanCalibration.fromSweep(emptyList()).message())
    }

    // --- two-way startup/sustain sweep (when allowFanOff is enabled) ---

    @Test fun `two-way sweep finds startup barrier with margin and lower sustain minimum`() {
        val up = listOf(
            FanCalibrationSample(2, 0), FanCalibrationSample(10, 0),
            FanCalibrationSample(16, 0), FanCalibrationSample(18, 1200),
            FanCalibrationSample(20, 1800),
        )
        val full = listOf(
            FanCalibrationSample(40, 4500), FanCalibrationSample(60, 7200),
            FanCalibrationSample(80, 9500), FanCalibrationSample(100, 12000),
        )
        val down = listOf(
            FanCalibrationSample(22, 2100), FanCalibrationSample(16, 1400),
            FanCalibrationSample(12, 950), FanCalibrationSample(10, 700),
            FanCalibrationSample(8, 0), FanCalibrationSample(6, 0),
        )
        val cal = FanCalibration.fromStartupSustainSweep(up, down, full, idleTempC = 42)
        // First reliable upward spin at 18% + 2% margin = 20%; downward stays spinning at 10% before stalling at 8%.
        assertEquals(20, cal.minStartPercent)
        assertEquals(10, cal.minSustainPercent)
        assertEquals(10, cal.minSpinPercent)
        assertEquals(12000, cal.maxRpm)
        assertEquals(60, cal.comfortPercent)
        assertEquals(10, cal.recommendedCurve.points.minByOrNull { it.tempC }!!.percent)
        assertEquals(
            "Fan calibrated: starts at 20 %, sustains down to 10 %, 60 % for everyday play.",
            cal.message(),
        )
    }

    @Test fun `two-way sweep ignores an isolated upward tach glitch`() {
        val up = listOf(
            FanCalibrationSample(6, 0),
            FanCalibrationSample(8, 300), // single-step glitch followed by 0
            FanCalibrationSample(10, 0),
            FanCalibrationSample(16, 1100),
            FanCalibrationSample(18, 1500),
        )
        val down = listOf(
            FanCalibrationSample(20, 1800), FanCalibrationSample(12, 800), FanCalibrationSample(10, 0),
        )
        val cal = FanCalibration.fromStartupSustainSweep(up, down, listOf(FanCalibrationSample(100, 10000)))
        assertEquals(18, cal.minStartPercent) // 16 + 2 margin, not 8 + 2
        assertEquals(12, cal.minSustainPercent)
    }

    @Test fun `two-way sweep with unreadable tach returns null bounds and default curve`() {
        val cal = FanCalibration.fromStartupSustainSweep(
            upSamples = listOf(FanCalibrationSample(2, 0), FanCalibrationSample(20, 0)),
            downSamples = listOf(FanCalibrationSample(20, 0), FanCalibrationSample(2, 0)),
            fullSweepSamples = listOf(FanCalibrationSample(100, 0)),
        )
        assertEquals(null, cal.minStartPercent)
        assertEquals(null, cal.minSustainPercent)
        assertEquals(FanCurve.DEFAULT, cal.recommendedCurve)
    }

    @Test fun `two-way sweep records lowest step when fan never stalls`() {
        val up = listOf(FanCalibrationSample(10, 0), FanCalibrationSample(12, 900), FanCalibrationSample(14, 1200))
        val down = listOf(FanCalibrationSample(14, 1200), FanCalibrationSample(6, 500), FanCalibrationSample(2, 300))
        val cal = FanCalibration.fromStartupSustainSweep(up, down, listOf(FanCalibrationSample(100, 10000)))
        assertEquals(14, cal.minStartPercent)
        assertEquals(2, cal.minSustainPercent)
    }

    // --- Statistical stall-knee rejection on downward sweep ---

    @Test fun `real Odin 3 downward sweeps reject 4 percent stall knee and yield 6 percent sustain`() {
        val up = listOf(
            FanCalibrationSample(12, 0), FanCalibrationSample(14, 2400), FanCalibrationSample(16, 3900),
        )
        val full = listOf(FanCalibrationSample(100, 14700))
        val runs = listOf(
            // Run 1: 18%->4500, 16%->4200
            listOf(
                FanCalibrationSample(20, 4800), FanCalibrationSample(18, 4500), FanCalibrationSample(16, 4200),
                FanCalibrationSample(14, 3600), FanCalibrationSample(12, 3300), FanCalibrationSample(10, 2700),
                FanCalibrationSample(8, 2100), FanCalibrationSample(6, 1800), FanCalibrationSample(4, 300),
                FanCalibrationSample(2, 0),
            ),
            // Run 2: 18%->4200, 16%->3900
            listOf(
                FanCalibrationSample(20, 4800), FanCalibrationSample(18, 4200), FanCalibrationSample(16, 3900),
                FanCalibrationSample(14, 3600), FanCalibrationSample(12, 3300), FanCalibrationSample(10, 2700),
                FanCalibrationSample(8, 2100), FanCalibrationSample(6, 1800), FanCalibrationSample(4, 300),
                FanCalibrationSample(2, 0),
            ),
            // Run 3: 18%->4500, 16%->3900
            listOf(
                FanCalibrationSample(20, 4800), FanCalibrationSample(18, 4500), FanCalibrationSample(16, 3900),
                FanCalibrationSample(14, 3600), FanCalibrationSample(12, 3300), FanCalibrationSample(10, 2700),
                FanCalibrationSample(8, 2100), FanCalibrationSample(6, 1800), FanCalibrationSample(4, 300),
                FanCalibrationSample(2, 0),
            ),
        )
        runs.forEachIndexed { idx, down ->
            val cal = FanCalibration.fromStartupSustainSweep(up, down, full)
            assertEquals("run ${idx + 1} minSustain", 6, cal.minSustainPercent)
            assertTrue(
                "run ${idx + 1} should record knee rejection at 4%: ${cal.stallKneeDetail}",
                cal.stallKneeDetail?.startsWith("knee-reject: pct=4 rpm=300") == true,
            )
            // Verify p < 0.001 was logged in the rejection detail.
            val pMatch = Regex("p=([0-9.]+)").find(cal.stallKneeDetail!!)
            assertTrue("run ${idx + 1} p < 0.001 (got ${pMatch?.groupValues?.get(1)})",
                (pMatch?.groupValues?.get(1)?.toDouble() ?: 1.0) < 0.001)
        }
    }

    @Test fun `clean linear downward sweep with no knee accepts all spinning points`() {
        val up = listOf(FanCalibrationSample(14, 0), FanCalibrationSample(16, 3900), FanCalibrationSample(18, 4200))
        val down = listOf(
            FanCalibrationSample(20, 4800), FanCalibrationSample(18, 4350), FanCalibrationSample(16, 3900),
            FanCalibrationSample(14, 3450), FanCalibrationSample(12, 3000), FanCalibrationSample(10, 2550),
            FanCalibrationSample(8, 2100), FanCalibrationSample(6, 1650), FanCalibrationSample(4, 1200),
            FanCalibrationSample(2, 0),
        )
        val cal = FanCalibration.fromStartupSustainSweep(up, down, listOf(FanCalibrationSample(100, 14700)))
        assertEquals(4, cal.minSustainPercent)
        assertEquals(null, cal.stallKneeDetail)
    }

    @Test fun `perfectly colinear downward points use 150 RPM floor without NaN or false rejection`() {
        val up = listOf(FanCalibrationSample(14, 0), FanCalibrationSample(16, 3200), FanCalibrationSample(18, 3600))
        // Exact slope 200 RPM/% (s = 0.0): next point 6% -> 1200 is exact, 4% -> 200 is a sharp knee.
        val down = listOf(
            FanCalibrationSample(20, 4000), FanCalibrationSample(18, 3600), FanCalibrationSample(16, 3200),
            FanCalibrationSample(14, 2800), FanCalibrationSample(12, 2400), FanCalibrationSample(10, 2000),
            FanCalibrationSample(8, 1600), FanCalibrationSample(6, 1200), FanCalibrationSample(4, 200),
        )
        val cal = FanCalibration.fromStartupSustainSweep(up, down, listOf(FanCalibrationSample(100, 12000)))
        assertEquals(6, cal.minSustainPercent)
        assertTrue(cal.stallKneeDetail?.contains("pct=4") == true)
    }

    @Test fun `fewer than 4 spinning downward points falls back gracefully to lowest spinning point`() {
        val up = listOf(FanCalibrationSample(14, 0), FanCalibrationSample(16, 2000), FanCalibrationSample(18, 2500))
        val down = listOf(
            FanCalibrationSample(18, 2500), FanCalibrationSample(16, 2000), FanCalibrationSample(14, 300),
            FanCalibrationSample(12, 0),
        )
        val cal = FanCalibration.fromStartupSustainSweep(up, down, listOf(FanCalibrationSample(100, 10000)))
        assertEquals(14, cal.minSustainPercent)
        assertEquals(null, cal.stallKneeDetail)
    }

    @Test fun `studentTSurvival matches known Student t critical values`() {
        // Exact one-sided upper tail P(T >= t) for df = 2, 4, 6, 10 at alpha = 0.05 and 0.01.
        assertEquals(0.05, FanCalibration.studentTSurvival(2.91998558, 2), 1e-5)
        assertEquals(0.01, FanCalibration.studentTSurvival(6.96455673, 2), 1e-5)
        assertEquals(0.05, FanCalibration.studentTSurvival(2.13184679, 4), 1e-5)
        assertEquals(0.01, FanCalibration.studentTSurvival(3.74694739, 4), 1e-5)
        assertEquals(0.05, FanCalibration.studentTSurvival(1.94318028, 6), 1e-5)
        assertEquals(0.01, FanCalibration.studentTSurvival(3.14266840, 6), 1e-5)
        assertEquals(0.05, FanCalibration.studentTSurvival(1.81246112, 10), 1e-5)
        assertEquals(0.01, FanCalibration.studentTSurvival(2.76376946, 10), 1e-5)
        assertEquals(0.5, FanCalibration.studentTSurvival(0.0, 6), 1e-9)
        assertEquals(0.95, FanCalibration.studentTSurvival(-1.94318028, 6), 1e-5)
    }

    // --- FanRpmModel ---

    @Test fun `FanRpmModel expectedRpm and isStallOutlier classify normal, low-side outlier, and zero rpm`() {
        val points = listOf(
            FanCalibrationSample(20, 4800), FanCalibrationSample(18, 4500), FanCalibrationSample(16, 4200),
            FanCalibrationSample(14, 3600), FanCalibrationSample(12, 3300), FanCalibrationSample(10, 2700),
            FanCalibrationSample(8, 2100), FanCalibrationSample(6, 1800),
        )
        val model = FanRpmModel.fit(points, settleLagMs = 1_100L)!!
        // settleLagMs clamped to [1200, 4000]
        assertEquals(FanRpmModel.MIN_SETTLE_LAG_MS, model.settleLagMs)
        assertEquals(8, model.sampleCount)
        assertTrue("expectedRpm(8) ~ 2250", model.expectedRpm(8) in 2000.0..2500.0)
        // Normal spinning point is NOT an outlier.
        assertEquals(false, model.isStallOutlier(8, 2100))
        // Hard stall (0 RPM) is always an outlier.
        assertEquals(true, model.isStallOutlier(8, 0))
        // Severe low-side drop (300 RPM at 4% where expected ~1250) is an outlier.
        assertEquals(true, model.isStallOutlier(4, 300))
        // Fewer than 4 points returns null.
        assertEquals(null, FanRpmModel.fit(points.take(3)))
    }
}
