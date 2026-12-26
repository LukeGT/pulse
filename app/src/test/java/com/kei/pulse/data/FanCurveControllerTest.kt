package com.kei.pulse.data

import com.kei.pulse.model.FanCalibrationSample
import com.kei.pulse.model.FanCurve
import com.kei.pulse.model.FanCurvePoint
import com.kei.pulse.model.FanRpmModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Custom fan engine drives the fan as a CONTINUOUS slew, not a stepped jump: the slow telemetry tick
 * sets a target ([setTarget]); a fast loop eases the applied % toward it by a small amount each pass and
 * WRITES the duty every pass ([slew]) — that write is also the re-assert that beats the vendor fan service.
 * Asserts the ramp is gradual (so the fan doesn't audibly step), the 90°C override snaps to full for safety,
 * the floor holds, and a higher slew rate ramps faster. Live writes are verified on-device.
 */
class FanCurveControllerTest {
    private fun controller(writes: MutableList<Int>) =
        FanCurveController(writeDuty = { writes += it }, readRpm = { 4800 }).apply {
            period = 50000
            curve = FanCurve(listOf(FanCurvePoint(30, 40), FanCurvePoint(90, 100)))
            slewPerSecond = 20 // 20%/s; with dt=1000ms below that's 20% per slew call
        }

    @Test fun `slew ramps toward the target gradually instead of jumping`() {
        val w = mutableListOf<Int>()
        val c = controller(w)
        c.setTarget(80) // curve@80 = 90% (interp 40@30..100@90); applied starts at the 20% floor
        c.slew(1000)    // one 20% step: 20 -> 40, NOT a jump to 90
        assertEquals(40, c.appliedPercent)
        assertEquals(FanCurve.percentToDuty(40, 50000), w.last())
    }

    @Test fun `slew reaches the target after enough passes`() {
        val w = mutableListOf<Int>()
        val c = controller(w)
        c.setTarget(80) // target 90%
        repeat(4) { c.slew(1000) } // 20 ->40 ->60 ->80 ->90
        assertEquals(90, c.appliedPercent)
    }

    @Test fun `slew writes while ramping then stops once it holds the target`() {
        // In manual mode the vendor never resets the duty, so re-writing the same value is needless (and it
        // corrupts the RPM tach). Write only on change: writes during the ramp, silent while holding.
        val w = mutableListOf<Int>()
        val c = controller(w)
        c.slewPerSecond = 100 // big step → reaches the target in one slew
        c.setTarget(50)       // curve@50 = 60%
        c.slew(1000)          // 20 -> 60: a write
        val afterReach = w.size
        c.slew(1000); c.slew(1000) // holding at 60 → no further writes
        assertEquals(afterReach, w.size)
        assertTrue("should write at least once while ramping", afterReach >= 1)
    }

    @Test fun `the first slew always writes, even when already sitting at the floor`() {
        val w = mutableListOf<Int>()
        val c = FanCurveController(writeDuty = { w += it }, readRpm = { null }).apply {
            period = 50000; slewPerSecond = 20
            curve = FanCurve(listOf(FanCurvePoint(30, 5))) // clamps to the 20% floor
        }
        c.setTarget(30)
        c.slew(1000)
        assertEquals(1, w.size)       // forced first write even though the applied % didn't move
        assertEquals(10000, w.last()) // 20% of 50000
    }

    @Test fun `thermal override snaps to full instantly even at a crawl slew rate`() {
        val w = mutableListOf<Int>()
        val c = controller(w)
        c.slewPerSecond = 1 // easing alone would crawl; the override must JUMP for safety
        c.setTarget(FanCurve.THERMAL_OVERRIDE_C)
        c.slew(300)
        assertEquals(100, c.appliedPercent)
        assertEquals(50000, w.last())
    }

    @Test fun `never writes below the 20 percent floor for a low curve`() {
        val w = mutableListOf<Int>()
        val c = FanCurveController(writeDuty = { w += it }, readRpm = { null }).apply {
            period = 50000; slewPerSecond = 20
            curve = FanCurve(listOf(FanCurvePoint(30, 5))) // below floor → clamps to 20%
        }
        c.setTarget(30)
        c.slew(1000)
        assertEquals(10000, w.last()) // 20% of 50000
    }

    @Test fun `a higher slew rate reaches the target in fewer passes`() {
        val slow = controller(mutableListOf()).apply { slewPerSecond = 5 }
        val fast = controller(mutableListOf()).apply { slewPerSecond = 30 }
        slow.setTarget(80); fast.setTarget(80) // target 90%
        slow.slew(1000); fast.slew(1000)
        assertTrue("fast (${fast.appliedPercent}) should lead slow (${slow.appliedPercent})",
            fast.appliedPercent > slow.appliedPercent)
    }

    @Test fun `reset returns the applied percent to the floor`() {
        val c = controller(mutableListOf())
        c.setTarget(80); repeat(4) { c.slew(1000) }
        c.reset()
        assertEquals(FanCurve.MIN_PERCENT, c.appliedPercent)
    }

    @Test fun `re-asserts the duty after something re-pins the node underneath us`() {
        // The Odin vendor fan daemon re-pins the duty node even in manual passthrough (observed live: PULSE
        // commanded 20% but the node read 50%). Write-on-change alone never corrects a value changed under us.
        // After reconcileActualDuty sees the node drift, the next slew must re-write PULSE's intended duty.
        val w = mutableListOf<Int>()
        val c = controller(w)
        c.slewPerSecond = 100
        c.setTarget(50)              // curve@50 = 60% → duty 30000
        c.slew(1000)                 // 20 -> 60: writes 30000
        c.slew(1000)                 // holding at 60 → no write (write-on-change)
        val beforeReassert = w.size
        assertTrue("a drift is reported", c.reconcileActualDuty(25000)) // node re-pinned to 50% (25000) ≠ 30000
        c.slew(1000)                 // must re-assert our 60%
        assertEquals("a re-pin forces exactly one re-assert write", beforeReassert + 1, w.size)
        assertEquals(FanCurve.percentToDuty(60, 50000), w.last())
    }

    @Test fun `does not re-assert when the live node still matches what we wrote`() {
        // RP6/Thor leave the duty alone — reconcile with the matching value must NOT force a needless write
        // (a blind re-write every tick is exactly the 20%<->vendor oscillation we must avoid).
        val w = mutableListOf<Int>()
        val c = controller(w)
        c.slewPerSecond = 100
        c.setTarget(50)              // 60% → duty 30000
        c.slew(1000)
        val held = w.size
        assertFalse("a match is not a drift", c.reconcileActualDuty(FanCurve.percentToDuty(60, 50000)))
        c.slew(1000)
        assertEquals("no drift → no extra write", held, w.size)
    }

    @Test fun `reassertCurrentDuty immediately re-writes the current applied duty without ramping`() {
        // When the vendor steals the node mid-cadence we re-pin our CURRENT value right away (not at the next
        // slow ramp tick) so the fan never audibly spins up. It writes now and does not advance the ramp.
        val w = mutableListOf<Int>()
        val c = controller(w)
        c.slewPerSecond = 100
        c.setTarget(50)          // 60% → 30000
        c.slew(1000)             // applied -> 60, writes 30000
        val held = w.size
        val appliedBefore = c.appliedPercent
        c.reconcileActualDuty(25000) // vendor stole the node
        c.reassertCurrentDuty()      // re-pin our 60% immediately
        assertEquals("re-pins exactly once", held + 1, w.size)
        assertEquals(30000, w.last())
        assertEquals("ramp position unchanged", appliedBefore, c.appliedPercent)
    }

    @Test fun `a null duty read never forces a re-assert`() {
        val w = mutableListOf<Int>()
        val c = controller(w)
        c.slewPerSecond = 100
        c.setTarget(50)
        c.slew(1000)
        val held = w.size
        c.reconcileActualDuty(null) // unreadable node → can't conclude drift, leave write-on-change alone
        c.slew(1000)
        assertEquals(held, w.size)
    }

    @Test fun `rpm reads back from the injected reader`() {
        assertEquals(4800, controller(mutableListOf()).rpm())
    }

    // "Allow fan to turn off (0%)": OFF = duty 0 + power state 0; the spin-up floor is 20%.
    private fun offController(log: MutableList<String>, allowOff: Boolean = true) =
        FanCurveController(
            writeDuty = { log += "duty$it" }, readRpm = { null }, writePower = { log += if (it) "on" else "off" },
        ).apply {
            period = 50000; slewPerSecond = 100; this.allowOff = allowOff
            curve = FanCurve(
                listOf(FanCurvePoint(30, 0), FanCurvePoint(40, 0), FanCurvePoint(50, 30), FanCurvePoint(90, 100)),
            )
        }

    @Test fun `with allow-off a 0 percent target writes duty 0 then power off, and restarts power first`() {
        val log = mutableListOf<String>()
        val c = offController(log)
        c.setTarget(35); c.slew(1000)
        assertEquals(listOf("duty0", "off"), log)
        log.clear()
        c.setTarget(70); c.slew(1000) // restart: power on before the duty, jumping straight to the 20% spin-up
        assertEquals("on", log.first())
        assertEquals("duty${FanCurve.percentToDuty(c.appliedPercent, 50000)}", log.last())
    }

    @Test fun `a target in the stall zone runs at the spin-up floor and a stopped fan jumps to it`() {
        val log = mutableListOf<String>()
        val c = offController(log).apply { curve = FanCurve(listOf(FanCurvePoint(30, 10))) }
        c.setTarget(35); c.slew(1000)
        assertEquals(listOf("duty10000"), log) // 10% is the stall zone: run at 20%, never write 5000
    }

    @Test fun `the curve restarts the fan only once the temp is above where it switched off`() {
        val log = mutableListOf<String>()
        val c = offController(log)
        c.setTarget(40); c.slew(1000) // off at 40
        c.setTarget(42); c.slew(1000) // curve wants 15 here, but 42 < 40 + 3: stays off
        assertEquals(0, c.appliedPercent)
        c.setTarget(48); c.slew(1000)
        assertTrue(c.appliedPercent >= FanCurve.MIN_PERCENT)
    }

    @Test fun `the thermal override and a hand-back power the fan on`() {
        val log = mutableListOf<String>()
        val c = offController(log)
        c.setTarget(35); c.slew(1000); log.clear()
        c.setTarget(FanCurve.THERMAL_OVERRIDE_C); c.slew(1000)
        assertEquals(listOf("on", "duty50000"), log)
        c.setTarget(35); c.slew(1000)
        log.clear(); c.reset()
        assertEquals(listOf("on"), log)
    }

    @Test fun `with the switch off the floor stays at 20 percent and the power state is never touched`() {
        val log = mutableListOf<String>()
        val c = offController(log, allowOff = false)
        c.setTarget(35); c.slew(1000)
        assertEquals(FanCurve.MIN_PERCENT, c.appliedPercent)
        assertFalse(log.any { it == "on" || it == "off" })
    }

    @Test fun `turning the switch off while the fan is off powers it back on at the floor`() {
        val log = mutableListOf<String>()
        val c = offController(log)
        c.setTarget(35); c.slew(1000); log.clear()
        c.allowOff = false
        c.setTarget(35); c.slew(1000)
        assertEquals(listOf("on", "duty10000"), log)
    }
    @Test fun `reassertCurrentDuty writes duty 0 and power off when off, and duty when running`() {
        val log = mutableListOf<String>()
        val c = offController(log)
        c.setTarget(35); c.slew(1000); log.clear()
        assertTrue(c.isOff)
        c.reassertCurrentDuty()
        assertEquals(listOf("duty0", "off"), log)

        log.clear()
        c.setTarget(70); c.slew(1000); log.clear()
        assertFalse(c.isOff)
        c.reassertCurrentDuty()
        assertEquals(listOf("duty${FanCurve.percentToDuty(c.appliedPercent, 50000)}"), log)
    }

    @Test fun `aborting a ramp-down below the floor jumps straight back to the floor`() {
        val log = mutableListOf<String>()
        val c = offController(log).apply { slewPerSecond = 10 }
        c.setTargetPercent(0)
        c.slew(1500) // snaps cleanly to 0 instead of lingering below the sustain floor
        assertEquals(0, c.appliedPercent)
        c.setTargetPercent(50)
        c.slew(1000) // jumps 0 -> 20, then slews +10 -> 30 (no wasted ticks climbing 0 -> 20)
        assertEquals(30, c.appliedPercent)
    }

    // --- Kick-start + calibrated sustain minimum (when allowOff is enabled) ---

    private fun kickstartController(
        log: MutableList<String>,
        allowOff: Boolean = true,
        minStart: Int = 20,
        minSustain: Int = 10,
    ) = FanCurveController(
        writeDuty = { log += "duty$it" }, readRpm = { null }, writePower = { log += if (it) "on" else "off" },
    ).apply {
        period = 50000
        slewPerSecond = 20 // 6% per 300ms pass
        this.allowOff = allowOff
        this.minStartPercent = minStart
        this.minSustainPercent = minSustain
    }

    @Test fun `starting from off to a low sustain target kick-starts at minStart then slews down`() {
        val log = mutableListOf<String>()
        val c = kickstartController(log, minStart = 20, minSustain = 10)
        // First turn the fan off.
        c.setTargetPercent(0); c.slew(1000)
        assertEquals(0, c.appliedPercent)
        log.clear()

        // Request 12% (in [minSustain=10, minStart=20)): must power on and hold 20% for KICKSTART_MS (1500ms).
        c.setTargetPercent(12)
        c.slew(300) // triggers start from OFF -> jumps to 20%, arms 1500ms timer
        assertEquals(20, c.appliedPercent)
        assertEquals(listOf("on", "duty10000"), log)

        // During the 1500ms kick-start window (4 x 300ms = 1200ms elapsed), stays at 20% with no new writes.
        repeat(4) { c.slew(300) }
        assertEquals(20, c.appliedPercent)
        assertEquals(listOf("on", "duty10000"), log)

        // At 1500ms elapsed, kick-start expires and slews down toward 12% (writing duty below 20%!).
        c.slew(300) // 20 - 6 = 14% -> duty 7000
        assertEquals(14, c.appliedPercent)
        assertEquals("duty7000", log.last())
        c.slew(300) // 14 - 6 -> clamped to target 12% -> duty 6000
        assertEquals(12, c.appliedPercent)
        assertEquals("duty6000", log.last())
    }

    @Test fun `starting from off to a target at or above minStart slews up immediately without holding`() {
        val log = mutableListOf<String>()
        val c = kickstartController(log, minStart = 20, minSustain = 10)
        c.setTargetPercent(0); c.slew(1000); log.clear()

        c.setTargetPercent(50)
        c.slew(1000) // starts at 20 + 20%/s = 40%
        assertEquals(40, c.appliedPercent)
        assertEquals(listOf("on", "duty20000"), log)
    }

    @Test fun `already spinning fan ramps smoothly down to low sustain speed without shutting off`() {
        val log = mutableListOf<String>()
        val c = kickstartController(log, minStart = 20, minSustain = 10)
        c.setTargetPercent(50); repeat(2) { c.slew(1000) } // spinning at 50%
        assertEquals(50, c.appliedPercent)
        log.clear()

        c.setTargetPercent(12)
        c.slew(1000) // 50 -> 30
        assertEquals(30, c.appliedPercent)
        c.slew(1000) // 30 -> 12
        assertEquals(12, c.appliedPercent)
        assertEquals("duty6000", log.last())
        assertFalse("must never power off while ramping down to sustain speed", log.contains("off"))
    }

    @Test fun `non-zero target below minSustain clamps up to minSustain`() {
        val log = mutableListOf<String>()
        val c = kickstartController(log, minStart = 20, minSustain = 10)
        c.setTargetPercent(5)
        c.slew(1000) // from 20 down toward clamped 10
        assertEquals(10, c.appliedPercent)
        assertEquals(listOf("duty5000"), log)
    }

    @Test fun `with allowOff disabled calibrated minSustain is ignored and 20 percent floor holds`() {
        val log = mutableListOf<String>()
        val c = kickstartController(log, allowOff = false, minStart = 18, minSustain = 8)
        c.setTargetPercent(10)
        c.slew(1000)
        assertEquals(FanCurve.MIN_PERCENT, c.appliedPercent)
        assertEquals(listOf("duty10000"), log)
        assertFalse(log.any { it == "on" || it == "off" })
    }

    // --- Closed-loop RPM-feedback kick-start & runtime stall detector ---

    private fun odinRpmModel(settleLagMs: Long = 1_200L): FanRpmModel = FanRpmModel.fit(
        listOf(
            FanCalibrationSample(20, 4800), FanCalibrationSample(18, 4500), FanCalibrationSample(16, 4200),
            FanCalibrationSample(14, 3600), FanCalibrationSample(12, 3300), FanCalibrationSample(10, 2700),
            FanCalibrationSample(8, 2100), FanCalibrationSample(6, 1800),
        ),
        settleLagMs = settleLagMs,
    )!!

    @Test fun `closed-loop kick exits immediately once liveRpm reaches expectedRpm for minSustain even when target is higher`() {
        val log = mutableListOf<String>()
        val calLogs = mutableListOf<String>()
        var liveRpm: Int? = 0
        val model = odinRpmModel()
        val c = FanCurveController(
            writeDuty = { log += "duty$it" }, readRpm = { liveRpm }, writePower = { log += if (it) "on" else "off" },
        ).apply {
            period = 50000
            slewPerSecond = 20
            allowOff = true
            minStartPercent = 12
            minSustainPercent = 6
            rpmModel = model
            onLog = { calLogs += it }
        }
        // Start from OFF.
        c.setTargetPercent(0); c.slew(1000); log.clear()

        // Request 10% (> minSustain=6%; expectedRpm(6) ~ 1700, expectedRpm(10) ~ 2600): enters kick at 12%.
        c.setTargetPercent(10)
        c.slew(120)
        assertTrue(c.isKicking)
        assertEquals(12, c.appliedPercent)

        // Still below expectedRpm(minSustain=6) (~1700 RPM): stays in kick.
        liveRpm = 1200
        c.slew(120)
        assertTrue(c.isKicking)
        assertEquals(12, c.appliedPercent)

        // Reaches 1800 RPM >= expectedRpm(minSustain=6) (still < expectedRpm(10)): exits kick IMMEDIATELY to 10%!
        liveRpm = 1800
        c.slew(120)
        assertFalse(c.isKicking)
        assertEquals(10, c.appliedPercent)
        assertEquals("duty5000", log.last())
        assertTrue(calLogs.any { it.contains("kick-exit: reason=rpm") })
    }

    @Test fun `closed-loop kick falls back to 1500ms timer when tach returns null`() {
        val log = mutableListOf<String>()
        val c = FanCurveController(
            writeDuty = { log += "duty$it" }, readRpm = { null }, writePower = { log += if (it) "on" else "off" },
        ).apply {
            period = 50000; slewPerSecond = 20; allowOff = true
            minStartPercent = 12; minSustainPercent = 6; rpmModel = odinRpmModel()
        }
        c.setTargetPercent(0); c.slew(1000); log.clear()
        c.setTargetPercent(8)
        c.slew(300) // enters kick
        repeat(4) { c.slew(300) } // 1200ms elapsed: still kicking
        assertTrue(c.isKicking)
        c.slew(300) // 1500ms elapsed: timer fallback exits kick
        assertFalse(c.isKicking)
        assertTrue(c.appliedPercent < 12)
    }

    @Test fun `closed-loop kick respects 3000ms safety timeout when tach stays at 0`() {
        val calLogs = mutableListOf<String>()
        val c = FanCurveController(
            writeDuty = {}, readRpm = { 0 }, writePower = {},
        ).apply {
            period = 50000; slewPerSecond = 20; allowOff = true
            minStartPercent = 12; minSustainPercent = 6; rpmModel = odinRpmModel()
            onLog = { calLogs += it }
        }
        c.setTargetPercent(0); c.slew(1000)
        c.setTargetPercent(8)
        c.slew(300) // enters kick
        repeat(9) { c.slew(300) } // 2700ms elapsed: still kicking
        assertTrue(c.isKicking)
        c.slew(300) // 3000ms elapsed: safety timeout exits kick
        assertFalse(c.isKicking)
        assertTrue(calLogs.any { it.contains("kick-exit: reason=timeout") })
    }

    @Test fun `stall detector ignores settle lag and 1-or-2 transient glitches`() {
        var liveRpm: Int? = 2100
        val raised = mutableListOf<Int>()
        val c = FanCurveController(
            writeDuty = {}, readRpm = { liveRpm }, writePower = {},
        ).apply {
            period = 50000; slewPerSecond = 100; allowOff = true
            minStartPercent = 12; minSustainPercent = 6; rpmModel = odinRpmModel(settleLagMs = 1_200L)
            onMinSustainRaised = { raised += it }
        }
        c.setTargetPercent(8)
        c.slew(300) // duty changes 20 -> 8, steadyMs resets to 0

        // During settleLagMs (3 x 300 = 900ms < 1200ms), even 0 RPM must NOT trigger stall.
        liveRpm = 0
        repeat(3) { c.slew(300) }
        assertTrue("must not trigger during settle lag", raised.isEmpty())

        // Past settleLagMs (1200ms), 2 failing ticks followed by a normal reading resets the streak.
        c.slew(300) // steadyMs = 1200 -> fail #1
        c.slew(300) // fail #2
        liveRpm = 2100
        c.slew(300) // normal -> resets streak to 0
        liveRpm = 0
        c.slew(300) // fail #1
        c.slew(300) // fail #2
        assertTrue("must not trigger on fewer than 3 consecutive failing ticks", raised.isEmpty())
        assertEquals(6, c.minSustainPercent)
    }

    @Test fun `stall detector triggers after 3 consecutive failing ticks and turns off when target is below new floor`() {
        val log = mutableListOf<String>()
        val raised = mutableListOf<Int>()
        var liveRpm: Int? = 2100
        val c = FanCurveController(
            writeDuty = { log += "duty$it" }, readRpm = { liveRpm }, writePower = { log += if (it) "on" else "off" },
        ).apply {
            period = 50000; slewPerSecond = 100; allowOff = true
            minStartPercent = 12; minSustainPercent = 6; rpmModel = odinRpmModel(settleLagMs = 1_200L)
            onMinSustainRaised = { raised += it }
        }
        c.setTargetPercent(8)
        c.slew(300) // moves to 8%, steadyMs = 0
        repeat(4) { c.slew(300) } // steadyMs = 1200ms, spinning normally at 2100 RPM

        // Fan stalls at 8% for 3 consecutive ticks -> newMinSustain = 10%, target (8) < 10 -> turns OFF!
        liveRpm = 0
        c.slew(300) // fail #1
        c.slew(300) // fail #2
        assertEquals(6, c.minSustainPercent)
        c.slew(300) // fail #3 -> stall confirmed!
        assertEquals(listOf(10), raised)
        assertEquals(10, c.minSustainPercent)
        assertEquals(0, c.appliedPercent)
        assertTrue(log.contains("off"))
        // Subsequent slew stays OFF until a higher target is commanded.
        c.slew(300)
        assertEquals(0, c.appliedPercent)
    }

    @Test fun `stall detector re-kicks immediately when target is at or above new minSustain`() {
        val log = mutableListOf<String>()
        val raised = mutableListOf<Int>()
        var liveRpm: Int? = 3300 // normal RPM at 12%
        val c = FanCurveController(
            writeDuty = { log += "duty$it" }, readRpm = { liveRpm }, writePower = { log += if (it) "on" else "off" },
        ).apply {
            period = 50000; slewPerSecond = 100; allowOff = true
            minStartPercent = 12; minSustainPercent = 6; rpmModel = odinRpmModel(settleLagMs = 1_200L)
            onMinSustainRaised = { raised += it }
        }
        c.setTargetPercent(12)
        c.slew(300) // moves to 12% (== minStart)
        repeat(4) { c.slew(300) } // settled at 12% spinning normally at 3300 RPM
        assertTrue(raised.isEmpty())
        log.clear()

        // Stall at 12% (minStart=12 -> newMinSustain = (12+2).coerceAtMost(12) = 12, target 12 >= 12 -> re-kicks!)
        liveRpm = 0
        c.slew(300); c.slew(300); c.slew(300)
        assertEquals(listOf(12), raised)
        assertEquals(12, c.minSustainPercent)
        assertTrue("must enter kick-start to recover spin", c.isKicking)
        assertEquals(12, c.appliedPercent)
        assertFalse("must not power off when target >= newMinSustain", log.contains("off"))
    }
}
