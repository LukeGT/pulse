package com.kei.pulse.data

import com.kei.pulse.model.FanCurve
import com.kei.pulse.model.FanRpmModel
import com.kei.pulse.root.RootSupport
import kotlin.math.abs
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
 * overheat). The applied % can never write below the vendor-safe floor ([FanCurve.percentToDuty] clamps).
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

    /** "Allow fan to turn off": targets may reach 0 % (duty 0 + power off); otherwise the 20 % floor holds. */
    var allowOff: Boolean = false

    /** Calibrated minimum duty % to start the fan from a stop (kick-start pulse); used when [allowOff] is on. */
    var minStartPercent: Int = FanCurve.MIN_PERCENT

    /** Calibrated minimum duty % to keep a spinning fan running without stalling; used when [allowOff] is on. */
    var minSustainPercent: Int = FanCurve.MIN_PERCENT

    /** Calibrated low-end linear RPM model; enables closed-loop kick-start and runtime stall detection. */
    var rpmModel: FanRpmModel? = null

    /** Optional callback invoked when runtime stall detection raises [minSustainPercent]. */
    var onMinSustainRaised: ((Int) -> Unit)? = null

    /** Optional diagnostic logger for kick-start / stall events. */
    var onLog: ((String) -> Unit)? = null

    private var appliedF: Float = FanCurve.MIN_PERCENT.toFloat()
    private var targetPercent: Int = FanCurve.MIN_PERCENT
    private var forceFull: Boolean = false
    private var poweredOff: Boolean = false // we wrote power state 0 and have not switched it back on
    private var offAtTempC: Int? = null // temp where the curve switched the fan off, for the restart hysteresis
    private var kickActive: Boolean = false // true while holding [effectiveStartFloor] after starting from OFF
    private var kickElapsedMs: Long = 0L
    private var steadyDutyPercent: Int = -1
    private var steadyMs: Long = 0L
    private var consecutiveStallTicks: Int = 0
    @Volatile private var lastWrittenDuty: Int = -1 // -1 = nothing written yet → force the first write

    val appliedPercent: Int @Synchronized get() = appliedF.roundToInt()
    val isKicking: Boolean @Synchronized get() = kickActive
    val isOff: Boolean @Synchronized get() = allowOff && appliedPercent == FanCurve.OFF_PERCENT

    private val effectiveSustainFloor: Int
        get() = if (allowOff) minSustainPercent.coerceIn(1, 100) else FanCurve.MIN_PERCENT

    private val effectiveStartFloor: Int
        get() = if (allowOff) minStartPercent.coerceIn(effectiveSustainFloor, 100) else FanCurve.MIN_PERCENT

    /** The duty the fan is meant to hold right now (0 when off). */
    val intendedDuty: Int
        @Synchronized get() = if (isOff) 0 else FanCurve.percentToDuty(appliedPercent, period, effectiveSustainFloor)

    /**
     * Pick the goal % for [tempC] from the curve. At/above the thermal trip, latch a snap-to-full. Once the
     * curve has switched the fan off it only restarts [OFF_HYSTERESIS_C] above that temp, so it can't flap.
     */
    @Synchronized
    fun setTarget(tempC: Int) {
        forceFull = tempC >= FanCurve.THERMAL_OVERRIDE_C
        var target = if (forceFull) 100 else curve.percentFor(tempC).coerceAtLeast(FanCurve.floorFor(allowOff))
        if (target == FanCurve.OFF_PERCENT) {
            offAtTempC = offAtTempC ?: tempC
        } else {
            if (allowOff && !forceFull && offAtTempC?.let { tempC < it + OFF_HYSTERESIS_C } == true) {
                target = FanCurve.OFF_PERCENT
            } else {
                offAtTempC = null
            }
        }
        targetPercent = target
    }

    /** Set the goal duty % directly (the closed-loop [FanTempController] path, which bypasses the curve). The
     *  caller already applied its own thermal-trip safety, so [percent] == 100 just slews to full normally. */
    @Synchronized
    fun setTargetPercent(percent: Int) {
        forceFull = false
        offAtTempC = null
        targetPercent = percent.coerceIn(FanCurve.floorFor(allowOff), 100)
    }

    /**
     * Ease the applied % toward the target by at most [slewPerSecond] × [dtMillis], then write the duty —
     * but ONLY when it actually changed. In manual mode the vendor never resets the duty, so re-writing the
     * same value every tick is needless AND it corrupts the gpio5_pwm2 RPM tach (it reads 0 mid-write). Writing
     * on change keeps the ramp smooth while letting the tach settle so RPM reads cleanly when the fan holds.
     */
    @Synchronized
    fun slew(dtMillis: Long) {
        if (forceFull) {
            kickActive = false
            kickElapsedMs = 0L
            appliedF = 100f // safety: jump to full at the thermal trip, don't ramp into an overheat
        } else {
            val sustainFloor = effectiveSustainFloor
            val startFloor = effectiveStartFloor
            val maxStep = max(1f, slewPerSecond * dtMillis / 1000f)
            // Clamp non-zero targets below the sustain floor up to sustainFloor so the fan never stalls.
            val target = when {
                targetPercent == FanCurve.OFF_PERCENT && allowOff -> 0f
                targetPercent in 1 until sustainFloor -> sustainFloor.toFloat()
                else -> targetPercent.coerceAtLeast(sustainFloor).toFloat()
            }
            val wasOff = appliedF == 0f || poweredOff
            if (wasOff) {
                if (target > 0f) {
                    // Starting from OFF: jump to startFloor to overcome static friction.
                    appliedF = startFloor.toFloat()
                    if (target < startFloor.toFloat()) {
                        // Target is in [sustainFloor, startFloor): enter kick-start at startFloor.
                        kickActive = true
                        kickElapsedMs = 0L
                        consecutiveStallTicks = 0
                        steadyMs = 0L
                        onLog?.invoke(
                            "kick-start: start=$startFloor% target=${target.roundToInt()}% mode=${if (rpmModel != null) "rpm" else "timer"}",
                        )
                    } else {
                        kickActive = false
                        kickElapsedMs = 0L
                        appliedF = (appliedF + maxStep).coerceAtMost(target)
                    }
                } else {
                    kickActive = false
                    kickElapsedMs = 0L
                    appliedF = 0f
                }
            } else if (target == 0f) {
                kickActive = false
                kickElapsedMs = 0L
                val next = (appliedF - maxStep).coerceAtLeast(0f)
                // Don't linger in the stall zone below sustainFloor when shutting off.
                appliedF = if (next < sustainFloor.toFloat()) 0f else next
            } else if (kickActive) {
                if (target >= startFloor.toFloat()) {
                    // Target climbed to/above startFloor: end kick-start and slew upward normally.
                    kickActive = false
                    kickElapsedMs = 0L
                    appliedF = (appliedF + maxStep).coerceAtMost(target)
                } else {
                    kickElapsedMs += dtMillis
                    val model = rpmModel
                    val targetPct = target.roundToInt()
                    if (model != null) {
                        val liveRpm = readRpm()
                        if (liveRpm != null) {
                            val sustainRpm = model.expectedRpm(sustainFloor)
                            if (liveRpm > 0 && liveRpm >= sustainRpm) {
                                // Closed-loop exit: fan cleared static friction and reached sustain RPM — hand off immediately.
                                kickActive = false
                                appliedF = target
                                onLog?.invoke(
                                    "kick-exit: reason=rpm elapsedMs=$kickElapsedMs liveRpm=$liveRpm sustainRpm=${sustainRpm.roundToInt()} minSustain=$sustainFloor% target=$targetPct%",
                                )
                            } else if (kickElapsedMs >= KICKSTART_TIMEOUT_MS) {
                                // Safety timeout so a dead/stuck tach can never wedge kick forever.
                                kickActive = false
                                appliedF = (appliedF - maxStep).coerceAtLeast(target)
                                onLog?.invoke(
                                    "kick-exit: reason=timeout elapsedMs=$kickElapsedMs liveRpm=$liveRpm target=$targetPct%",
                                )
                            } else {
                                appliedF = startFloor.toFloat()
                            }
                        } else if (kickElapsedMs >= KICKSTART_MS) {
                            // Unreadable tach: fall back to the blind timer.
                            kickActive = false
                            appliedF = (appliedF - maxStep).coerceAtLeast(target)
                            onLog?.invoke(
                                "kick-exit: reason=timer-fallback elapsedMs=$kickElapsedMs target=$targetPct%",
                            )
                        } else {
                            appliedF = startFloor.toFloat()
                        }
                    } else if (kickElapsedMs >= KICKSTART_MS) {
                        kickActive = false
                        appliedF = (appliedF - maxStep).coerceAtLeast(target)
                    } else {
                        appliedF = startFloor.toFloat()
                    }
                }
            } else {
                if (appliedF < sustainFloor.toFloat()) {
                    appliedF = target.coerceAtMost(sustainFloor.toFloat())
                }
                appliedF = when {
                    target > appliedF -> (appliedF + maxStep).coerceAtMost(target)
                    target < appliedF -> (appliedF - maxStep).coerceAtLeast(target)
                    else -> appliedF
                }
            }
        }
        applyOutput()
        checkRuntimeStall(dtMillis)
    }

    private fun applyOutput() {
        if (isOff) { // OFF = duty 0 and power state 0, as SleepFan writes it
            if (lastWrittenDuty != 0) { writeDuty(0); lastWrittenDuty = 0 }
            if (!poweredOff) { writePower(false); poweredOff = true }
            return
        }
        powerOnIfOff() // state first, then the duty
        val duty = intendedDuty
        if (duty != lastWrittenDuty) {
            writeDuty(duty)
            lastWrittenDuty = duty
        }
    }

    private fun checkRuntimeStall(dtMillis: Long) {
        val model = rpmModel
        if (!allowOff || isOff || kickActive || forceFull || model == null) {
            steadyDutyPercent = if (isOff) 0 else appliedPercent
            steadyMs = 0L
            consecutiveStallTicks = 0
            return
        }
        val currentDuty = appliedPercent
        if (steadyDutyPercent < 0 || abs(currentDuty - steadyDutyPercent) >= 1) {
            steadyDutyPercent = currentDuty
            steadyMs = 0L
            consecutiveStallTicks = 0
            return
        }
        steadyMs += dtMillis
        if (steadyMs < model.settleLagMs) return
        val liveRpm = readRpm() ?: return
        if (!model.isStallOutlier(currentDuty, liveRpm)) {
            consecutiveStallTicks = 0
            return
        }
        consecutiveStallTicks++
        if (consecutiveStallTicks < STALL_CONFIRM_TICKS) return

        // Confirmed stall: raise minSustainPercent and either turn OFF or immediately re-kick.
        val startFloor = effectiveStartFloor
        val newMinSustain = (currentDuty + STALL_RAISE_STEP_PERCENT).coerceAtMost(startFloor)
        val expectedRpm = model.expectedRpm(currentDuty).roundToInt()
        minSustainPercent = newMinSustain
        onMinSustainRaised?.invoke(newMinSustain)
        consecutiveStallTicks = 0
        steadyMs = 0L
        onLog?.invoke(
            "stall-detected: duty=$currentDuty% rpm=$liveRpm expectedRpm=$expectedRpm newMinSustain=$newMinSustain% target=$targetPercent%",
        )
        if (targetPercent < newMinSustain) {
            targetPercent = FanCurve.OFF_PERCENT
            appliedF = 0f
            kickActive = false
            kickElapsedMs = 0L
            steadyDutyPercent = 0
        } else {
            appliedF = startFloor.toFloat()
            kickActive = true
            kickElapsedMs = 0L
            steadyDutyPercent = startFloor
        }
        applyOutput()
    }

    private fun powerOnIfOff() {
        if (poweredOff) { writePower(true); poweredOff = false }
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
    @Synchronized
    fun reconcileActualDuty(actualDuty: Int?): Boolean {
        if (actualDuty != null && actualDuty != lastWrittenDuty) {
            lastWrittenDuty = -1 // something changed the node underneath us → re-write our value next slew
            return true
        }
        return false
    }

    /**
     * Immediately re-write the CURRENT applied duty (no ramp advance). Used right after [reconcileActualDuty]
     * flags that something stole the node, so we re-pin our value within the fast re-check cadence instead of
     * waiting for the next (slower) [slew] — the difference between an inaudible correction and a brief rev.
     */
    @Synchronized
    fun reassertCurrentDuty() {
        val duty = intendedDuty
        if (isOff) {
            writeDuty(0)
            lastWrittenDuty = 0
            writePower(false)
            poweredOff = true
        } else {
            powerOnIfOff()
            writeDuty(duty)
            lastWrittenDuty = duty
        }
    }

    /** Live fan RPM from the tach node, or null if unreadable. */
    fun rpm(): Int? = readRpm()

    /** Forget the eased state so a new session re-slews from the floor (and forces the next write). */
    @Synchronized
    fun reset() {
        powerOnIfOff() // never leave the fan switched off behind a stopped session
        offAtTempC = null
        kickActive = false
        kickElapsedMs = 0L
        steadyDutyPercent = -1
        steadyMs = 0L
        consecutiveStallTicks = 0
        appliedF = effectiveStartFloor.toFloat()
        targetPercent = effectiveStartFloor
        forceFull = false
        lastWrittenDuty = -1
    }

    companion object {
        const val DEFAULT_PERIOD = 50000

        /** After the curve switches the fan off, it restarts only this many °C above the switch-off temp. */
        const val OFF_HYSTERESIS_C = 3

        /** Fallback duration (ms) to hold [minStartPercent] when no RPM model or tach is available. */
        const val KICKSTART_MS = 1_500L

        /** Safety timeout (ms) for closed-loop kick-start so a dead/stuck tach can never wedge kick forever. */
        const val KICKSTART_TIMEOUT_MS = 3_000L

        /** Consecutive steady stall-outlier ticks required before confirming a runtime stall. */
        const val STALL_CONFIRM_TICKS = 3

        /** Step (%) added to the stalled duty when runtime stall detection raises [minSustainPercent]. */
        const val STALL_RAISE_STEP_PERCENT = 2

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
