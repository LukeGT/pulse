package com.kei.pulse.data

import com.kei.pulse.model.FanCurve
import com.kei.pulse.root.RootSupport
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Drives the Odin 3 fan from a [FanCurve] as a CONTINUOUS slew so the fan ramps smoothly instead of
 * audibly stepping. Two cadences:
 *  - [setTarget] (slow, ~1s telemetry tick) picks the curve's % for the live SoC temp — the goal.
 *  - [slew] (fast, ~300ms loop) eases the applied % toward that goal by [slewPerSecond] × dt and WRITES the
 *    duty every pass. That write is also the re-assert that beats the vendor fan service (it re-pins the 20%
 *    floor every ~2–4s); a tight loop with tiny increments holds the fan steady AND sounds smooth.
 *
 * Safety: at/above [FanCurve.THERMAL_OVERRIDE_C] the slew SNAPS straight to 100% (never ramps into an
 * overheat). 0 % means OFF: duty 0 and power state 0, re-asserted by the same loop; the thermal override snaps to 100 % first.
 * Device I/O is injected so the slew logic is unit-testable; the companion supplies the real sysfs impls.
 * The caller assigns the *effective* curve (any Cooler/Quieter bias already folded in) and decides when to
 * drive — see [FanController.customFanAvailable]; stopping (just stop calling [slew]) hands the fan back.
 */
class FanCurveController(
    private val writeDuty: (Int) -> Unit = Companion::writeDutyToDevice,
    private val readRpm: () -> Int? = Companion::readRpmFromDevice,
    private val writePower: (Boolean) -> Unit = Companion::writePowerToDevice,
) {
    var curve: FanCurve = FanCurve.DEFAULT
    var slewPerSecond: Int = FanCurve.DEFAULT_SLEW
    var period: Int = DEFAULT_PERIOD

    /**
     * The opt-in "allow fan off" setting. Off (default) = upstream behaviour, the [FanCurve.MIN_PERCENT] floor
     * everywhere. On = targets may reach [FanCurve.OFF_PERCENT] (duty 0 + power state 0). Turning it off again
     * while the fan is off powers it back on and clamps up to the floor at the next [slew].
     */
    var allowOff: Boolean = false
    private val floor: Int get() = FanCurve.floorFor(allowOff)

    /** The PWM duty the fan is meant to hold right now (0 when off). */
    val intendedDuty: Int get() = FanCurve.percentToDuty(appliedF.roundToInt(), period, floor)

    // A session starts at the vendor floor: that is the duty the Custom-mode entry pin leaves the fan on.
    private var appliedF: Float = FanCurve.MIN_PERCENT.toFloat()
    private var targetPercent: Int = FanCurve.MIN_PERCENT
    /** Temp at which the curve last switched the fan OFF; null while it is not being held off ([OFF_HYSTERESIS_C]). */
    private var offSinceTempC: Int? = null
    /** The power switch is believed to be 0 (we wrote it); false forces the next off pass to write it. */
    private var poweredOff = false
    private var sinceStateWriteMs = 0L
    private var forceFull: Boolean = false
    @Volatile private var lastWrittenDuty: Int = -1 // -1 = nothing written yet → force the first write

    val appliedPercent: Int get() = appliedF.roundToInt()

    /** Pick the goal % for [tempC] from the curve. At/above the thermal trip, latch a snap-to-full. */
    fun setTarget(tempC: Int) {
        forceFull = tempC >= FanCurve.THERMAL_OVERRIDE_C
        if (forceFull) {
            offSinceTempC = null
            targetPercent = 100
            return
        }
        targetPercent = withOffHysteresis(curve.percentFor(tempC, floor), tempC)
    }

    /** Once the fan switched off, a later non-zero wish only counts at least OFF_HYSTERESIS_C above the temp
     *  where it switched off, so the fan can't flap around the threshold. */
    private fun withOffHysteresis(wanted: Int, tempC: Int): Int = when {
        wanted == FanCurve.OFF_PERCENT -> { if (offSinceTempC == null) offSinceTempC = tempC; wanted }
        offSinceTempC?.let { tempC < it + OFF_HYSTERESIS_C } == true -> FanCurve.OFF_PERCENT
        else -> { offSinceTempC = null; wanted }
    }

    /** Set the goal duty % directly (the closed-loop [FanTempController] path, which bypasses the curve). The
     *  caller already applied its own thermal-trip safety, so [percent] == 100 just slews to full normally. */
    fun setTargetPercent(percent: Int, hysteresisTempC: Int? = null) {
        forceFull = false
        val p = percent.coerceIn(floor, 100)
        // Hold Target passes its temp so its off/on gets the curve's hysteresis; a forced target (thermal floor) clears it.
        targetPercent = if (hysteresisTempC != null) withOffHysteresis(p, hysteresisTempC) else p
        if (hysteresisTempC == null && p > FanCurve.OFF_PERCENT) offSinceTempC = null
    }

    /**
     * Ease the applied % toward the target by at most [slewPerSecond] × [dtMillis], then write the duty —
     * but ONLY when it actually changed. In manual mode the vendor never resets the duty, so re-writing the
     * same value every tick is needless AND it corrupts the gpio5_pwm2 RPM tach (it reads 0 mid-write). Writing
     * on change keeps the ramp smooth while letting the tach settle so RPM reads cleanly when the fan holds.
     */
    fun slew(dtMillis: Long) {
        if (!allowOff) { // switched off while the fan was off: power on and clamp up now, don't ramp from 0
            powerOnIfOff()
            if (appliedF < floor) appliedF = floor.toFloat()
        }
        if (forceFull) {
            appliedF = 100f // safety: jump to full at the thermal trip, don't ramp into an overheat
        } else {
            val maxStep = max(1f, slewPerSecond * dtMillis / 1000f)
            val target = deadZoneClamped(targetPercent.coerceAtLeast(floor)).toFloat()
            appliedF = when {
                target > appliedF -> (appliedF + maxStep).coerceAtMost(target)
                target < appliedF -> (appliedF - maxStep).coerceAtLeast(target)
                else -> appliedF
            }
        }
        if (allowOff && !forceFull) appliedF = leaveDeadZone(appliedF)
        sinceStateWriteMs += dtMillis
        if (allowOff && appliedPercent == FanCurve.OFF_PERCENT) {
            // OFF = duty 0 AND power state 0 (what SleepFan writes). The state is re-asserted every
            // STATE_REASSERT_MS because the vendor service may switch the fan back on without touching the duty.
            if (lastWrittenDuty != 0) { writeDuty(0); lastWrittenDuty = 0 }
            if (!poweredOff || sinceStateWriteMs >= STATE_REASSERT_MS) {
                writePower(false)
                poweredOff = true
                sinceStateWriteMs = 0
            }
            return
        }
        powerOnIfOff() // state first, then the duty (the vendor's own wake order)
        val duty = intendedDuty
        if (duty != lastWrittenDuty) {
            writeDuty(duty)
            lastWrittenDuty = duty
        }
    }

    /**
     * The fan does not spin below ~[FanCurve.MIN_PERCENT] duty, so with "allow fan off" the range between OFF and
     * that spin-up point is a dead zone the fan must never sit in or crawl through: a target inside it is held at
     * the spin-up duty (0 stays off), a ramp that would enter it from above goes straight to off (target 0), and
     * powering on jumps straight to the spin-up duty. (A calibrated minimum spin is not persisted, so the spin-up
     * point is the vendor floor.)
     */
    private fun deadZoneClamped(percent: Int): Int =
        if (percent in (FanCurve.OFF_PERCENT + 1) until FanCurve.MIN_PERCENT) FanCurve.MIN_PERCENT else percent

    private fun leaveDeadZone(applied: Float): Float =
        if (applied > FanCurve.OFF_PERCENT && applied < FanCurve.MIN_PERCENT) {
            if (deadZoneClamped(targetPercent.coerceAtLeast(floor)) == FanCurve.OFF_PERCENT) FanCurve.OFF_PERCENT.toFloat()
            else FanCurve.MIN_PERCENT.toFloat()
        } else applied

    private fun powerOnIfOff() {
        if (poweredOff) {
            writePower(true)
            poweredOff = false
        }
    }

    /**
     * Reconcile against the live duty node. The Odin 3 vendor fan daemon RE-PINS the duty even in manual
     * passthrough (`fan_mode=6`) — observed live: PULSE commanded 20% but the node read 50%, and [slew]'s
     * write-on-change never corrected it (`lastWrittenDuty` still matched our intended value, so it skipped
     * the write while the vendor's value sat on the hardware). If [actualDuty] no longer matches what we last
     * wrote, force the next [slew] to re-assert our duty and return true. A null read (unreadable) or a
     * matching value is a no-op returning false — RP6/Thor leave the duty alone, so this never writes there
     * and can't cause oscillation.
     */
    fun reconcileActualDuty(actualDuty: Int?): Boolean {
        if (actualDuty != null && actualDuty != lastWrittenDuty) {
            lastWrittenDuty = -1 // something changed the node underneath us → re-write our value next slew
            poweredOff = false // and may have switched the fan on: an OFF fan re-writes the power state too
            return true
        }
        return false
    }

    /**
     * Immediately re-write the CURRENT applied duty (no ramp advance). Used right after [reconcileActualDuty]
     * flags that something stole the node, so we re-pin our value within the fast re-check cadence instead of
     * waiting for the next (slower) [slew] — the difference between an inaudible correction and a brief rev.
     */
    fun reassertCurrentDuty() {
        if (allowOff && appliedPercent == FanCurve.OFF_PERCENT) {
            writeDuty(0)
            lastWrittenDuty = 0
            writePower(false)
            poweredOff = true
            sinceStateWriteMs = 0
            return
        }
        val duty = intendedDuty
        writeDuty(duty)
        lastWrittenDuty = duty
    }

    /** Live fan RPM from the tach node, or null if unreadable. */
    fun rpm(): Int? = readRpm()

    /** Forget the eased state so a new session re-slews from the floor (and forces the next write). */
    fun reset() {
        powerOnIfOff() // never leave the fan switched off behind a stopped session (the hand-back also rewrites fan_mode)
        appliedF = FanCurve.MIN_PERCENT.toFloat()
        targetPercent = FanCurve.MIN_PERCENT
        offSinceTempC = null
        forceFull = false
        lastWrittenDuty = -1
    }

    companion object {
        const val DEFAULT_PERIOD = 50000

        /** After switching off, the curve must want > 0 at a temp this many °C above the switch-off temp to restart. */
        const val OFF_HYSTERESIS_C = 3

        /** While off, re-write the power state this often (the vendor may re-enable the fan; duty drift is caught separately). */
        const val STATE_REASSERT_MS = 2_000L

        /** Fan power switch (1 on / 0 off); a no-op on fans without one. */
        fun writePowerToDevice(on: Boolean) {
            val path = FanController.hardware.statePath ?: return
            RootSupport.runRootCommand("echo ${if (on) 1 else 0} > $path")
        }

        /**
         * Set true while a one-shot external driver (the autocalibrate sweep) is writing the fan PWM duty
         * directly. The foreground service's fan paths no-op while it's set so the two don't fight over the
         * duty node. Same-process @Volatile (the service runs in the app process). The sweep MUST clear it in
         * a `finally` so a crashed/cancelled sweep can never strand the fan out of PULSE's control.
         */
        @Volatile var externalControlActive: Boolean = false

        fun writeDutyToDevice(duty: Int) {
            RootSupport.runRootCommand("echo $duty > ${FanController.FAN_DUTY_PATH}")
        }

        fun readRpmFromDevice(): Int? =
            RootSupport.runRootCommand("cat ${FanController.FAN_SPEED_PATH} 2>/dev/null")?.trim()?.toIntOrNull()

        /** The live PWM duty value (0..period) — reliable, unlike the [readRpmFromDevice] tach. */
        fun readDutyFromDevice(): Int? =
            RootSupport.runRootCommand("cat ${FanController.FAN_DUTY_PATH} 2>/dev/null")?.trim()?.toIntOrNull()

        /** The duty scale: read from the period node (AYN 50000), or the fan's fixed scale (AYANEO pwm 255). */
        fun readPeriodFromDevice(): Int? {
            val hw = FanController.hardware
            val path = hw.periodPath ?: return hw.fixedPeriod
            return RootSupport.runRootCommand("cat $path 2>/dev/null")?.trim()?.toIntOrNull()
        }
    }
}
