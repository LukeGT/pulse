package com.kei.pulse.data

import com.kei.pulse.model.FanCurve
import com.kei.pulse.model.FanCurvePoint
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
            curve = FanCurve(listOf(FanCurvePoint(30, 20))) // the vendor floor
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

    @Test fun `with the off setting a target inside the dead zone is held at the spin-up duty`() {
        val w = mutableListOf<Int>()
        val c = FanCurveController(writeDuty = { w += it }, readRpm = { null }, writePower = {}).apply {
            period = 50000; slewPerSecond = 20; allowOff = true
            curve = FanCurve(listOf(FanCurvePoint(30, 5)))
        }
        c.setTarget(30)
        repeat(3) { c.slew(1000) }
        assertEquals(20, c.appliedPercent)
        assertEquals(10000, w.last())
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

    // --- 0 % = OFF (duty 0 + power state 0) with hysteresis ---

    private class Log { val ev = mutableListOf<String>() }

    private fun offController(log: Log) =
        FanCurveController(writeDuty = { log.ev += "duty$it" }, readRpm = { null }, writePower = { log.ev += if (it) "on" else "off" }).apply {
            period = 50000
            allowOff = true
            curve = FanCurve(listOf(FanCurvePoint(30, 0), FanCurvePoint(40, 0), FanCurvePoint(50, 30), FanCurvePoint(90, 100)))
            slewPerSecond = 100
        }

    @Test fun `target 0 writes duty 0 then power off, and turning back on powers first then writes duty`() {
        val l = Log(); val c = offController(l)
        c.setTarget(35); c.slew(1000)
        assertEquals(listOf("duty0", "off"), l.ev)
        l.ev.clear()
        c.setTarget(70); c.slew(1000)
        assertEquals("power on before the duty", "on", l.ev.first())
        assertTrue(l.ev[1].startsWith("duty") && l.ev[1] != "duty0")
    }

    @Test fun `an off fan re-asserts the power state and duty when the vendor moves them`() {
        val l = Log(); val c = offController(l)
        c.setTarget(35); c.slew(1000); l.ev.clear()
        c.slew(500); assertTrue("no churn while steady", l.ev.isEmpty())
        c.slew(2000); assertEquals(listOf("off"), l.ev) // periodic state re-assert
        l.ev.clear()
        assertTrue(c.reconcileActualDuty(10000)) // vendor re-pinned the duty
        c.reassertCurrentDuty()
        assertEquals(listOf("duty0", "off"), l.ev)
    }

    @Test fun `once off it stays off until the curve wants more at 3C above the switch-off temp`() {
        val l = Log(); val c = offController(l)
        c.setTarget(40); c.slew(1000)  // off, switched off at 40
        c.setTarget(42); c.slew(1000)  // curve already > 0 here but inside the band
        assertEquals(0, c.appliedPercent)
        c.setTarget(43); c.slew(1000)
        assertTrue(c.appliedPercent > 0)
    }

    @Test fun `the thermal override beats off`() {
        val l = Log(); val c = offController(l)
        c.setTarget(35); c.slew(1000)
        c.setTarget(FanCurve.THERMAL_OVERRIDE_C); c.slew(1000)
        assertEquals(100, c.appliedPercent)
        assertEquals("on", l.ev.first { it == "on" })
    }

    @Test fun `a thermal floor target beats off`() {
        val l = Log(); val c = offController(l)
        c.setTarget(35); c.slew(1000)
        c.setTargetPercent(45); c.slew(1000)
        assertTrue(c.appliedPercent > 0)
    }

    @Test fun `reset powers an off fan back on`() {
        val l = Log(); val c = offController(l)
        c.setTarget(35); c.slew(1000); l.ev.clear()
        c.reset()
        assertEquals(listOf("on"), l.ev)
    }

    @Test fun `hold target mode can go off with the same hysteresis, and a forced floor overrides`() {
        val l = Log(); val c = offController(l)
        c.setTargetPercent(0, hysteresisTempC = 40); c.slew(1000)
        assertEquals(0, c.appliedPercent)
        c.setTargetPercent(10, hysteresisTempC = 42); c.slew(1000)
        assertEquals("inside the 3C band", 0, c.appliedPercent)
        c.setTargetPercent(10, hysteresisTempC = 43); c.slew(1000)
        assertTrue(c.appliedPercent > 0)
        c.setTargetPercent(0, hysteresisTempC = 50); c.slew(1000)
        c.setTargetPercent(45); c.slew(1000) // thermal floor: no hysteresis temp
        assertTrue(c.appliedPercent >= 45)
    }

    // --- setting OFF (default): exactly the 20 % floor ---

    @Test fun `without the off setting a curve of 0 is clamped to the 20 percent floor and never powers off`() {
        val l = Log()
        val c = FanCurveController(writeDuty = { l.ev += "duty$it" }, readRpm = { null }, writePower = { l.ev += "power$it" }).apply {
            period = 50000; slewPerSecond = 100
            curve = FanCurve(listOf(FanCurvePoint(30, 0), FanCurvePoint(90, 100)))
        }
        c.setTarget(30); repeat(3) { c.slew(1000) }
        assertEquals(20, c.appliedPercent)
        assertEquals(listOf("duty10000"), l.ev)
        c.setTargetPercent(0); c.slew(1000)
        assertEquals(20, c.appliedPercent)
    }

    @Test fun `switching the setting off while the fan is off powers it on and clamps to the floor at once`() {
        val l = Log(); val c = offController(l)
        c.setTarget(35); c.slew(1000); l.ev.clear()
        c.allowOff = false
        c.slew(1000)
        assertEquals(20, c.appliedPercent)
        assertEquals(listOf("on", "duty10000"), l.ev)
    }

    @Test fun `powering on from off jumps straight to the spin-up duty`() {
        val l = Log(); val c = offController(l).apply { slewPerSecond = 10 }
        c.setTarget(35); c.slew(1000); l.ev.clear()
        c.setTarget(70); c.slew(1000) // 10 %/s would crawl 0 -> 10; it must land on 20
        assertEquals(20, c.appliedPercent)
        assertEquals(listOf("on", "duty10000"), l.ev)
    }

    @Test fun `ramping down to a target of 0 goes straight to off once below the spin-up duty`() {
        val l = Log(); val c = offController(l).apply { slewPerSecond = 10 }
        c.setTarget(70); repeat(3) { c.slew(1000) }
        assertTrue(c.appliedPercent >= 20)
        c.setTarget(35)
        var passes = 0
        while (c.appliedPercent != 0 && passes++ < 20) {
            c.slew(1000)
            assertTrue("never sits in the dead zone", c.appliedPercent == 0 || c.appliedPercent >= 20)
        }
        assertEquals(0, c.appliedPercent)
        assertEquals("off", l.ev.last())
    }
}
