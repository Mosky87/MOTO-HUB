// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.safety

import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Pure JVM state machine for motorcycle fall/crash detection (Phase 1 — dry-run telemetry).
 *
 * Pipeline:
 * 1. [State.DISARMED] until GPS speed reaches [armSpeedKmh] (prevents pocket/garage drops).
 * 2. [State.ARMED] watches linear acceleration spikes above [impactThresholdG].
 * 3. [State.POTENTIAL_IMPACT] monitors a [stillnessWindowMs] post-impact window:
 *    - If the rider keeps riding (speed >= [ridingResumeSpeedKmh] or sustained motion after
 *      [impactSettleMs]), auto-dismisses as [Event.ImpactDismissedStillRiding].
 *    - If the motorcycle/phone stays still for the full window, enters [State.CHECK_IN_ACTIVE]
 *      and emits [Event.CheckInStarted].
 * 4. [State.CHECK_IN_ACTIVE] runs a [checkInCountdownMs] local check-in window:
 *    - Rider tap ([cancelCheckIn]) or resumed riding emits [Event.CheckInCancelled].
 *    - Countdown expiry emits [Event.DryRunWouldAlert] (Phase 1 never sends SMS or calls).
 */
class CrashDetectionEngine(
    private val impactThresholdG: Float = 4.0f,
    private val armSpeedKmh: Float = DEFAULT_ARM_SPEED_KMH,
    private val ridingResumeSpeedKmh: Float = DEFAULT_RIDING_RESUME_SPEED_KMH,
    private val stationarySpeedKmh: Float = DEFAULT_STATIONARY_SPEED_KMH,
    private val stillAccelThresholdG: Float = DEFAULT_STILL_ACCEL_THRESHOLD_G,
    private val impactSettleMs: Long = DEFAULT_IMPACT_SETTLE_MS,
    private val stillnessWindowMs: Long = DEFAULT_STILLNESS_WINDOW_MS,
    private val motionDismissDurationMs: Long = DEFAULT_MOTION_DISMISS_DURATION_MS,
    private val checkInCountdownMs: Long = DEFAULT_CHECK_IN_COUNTDOWN_MS,
    private val subThresholdLogG: Float = DEFAULT_SUB_THRESHOLD_LOG_G,
    private val subThresholdThrottleMs: Long = DEFAULT_SUB_THRESHOLD_THROTTLE_MS
) {
    enum class State {
        DISARMED,
        ARMED,
        POTENTIAL_IMPACT,
        CHECK_IN_ACTIVE
    }

    data class Snapshot(
        val peakAccelG: Float,
        val peakGyroDps: Float,
        val tiltDeltaDeg: Float,
        val preImpactSpeedKmh: Float?,
        val currentSpeedKmh: Float?
    )

    sealed interface Event {
        data class SubThresholdBump(
            val accelG: Float,
            val gyroDps: Float,
            val speedKmh: Float?
        ) : Event

        data class PotentialImpact(val snapshot: Snapshot) : Event
        data class ImpactDismissedStillRiding(val snapshot: Snapshot, val reason: String) : Event
        data class CheckInStarted(val snapshot: Snapshot, val countdownSeconds: Int) : Event
        data class CheckInCancelled(val snapshot: Snapshot, val reason: String) : Event
        data class DryRunWouldAlert(val snapshot: Snapshot) : Event
    }

    data class TelemetrySummary(
        val maxAccelG: Float,
        val maxGyroDps: Float,
        val spikesOver2g: Int,
        val spikesOver3g: Int,
        val spikesOver4g: Int,
        val potentialImpacts: Int,
        val dismissedStillRiding: Int,
        val checkInsStarted: Int,
        val checkInsCancelled: Int,
        val dryRunAlerts: Int
    )

    var state: State = State.DISARMED
        private set

    private var lastSpeedKmh: Float? = null
    private var lastGravity: FloatArray? = null
    private var preImpactGravity: FloatArray? = null
    private var lastGyroDps: Float = 0f

    private var impactAtMs: Long = 0L
    private var impactPeakAccelG: Float = 0f
    private var impactPeakGyroDps: Float = 0f
    private var preImpactSpeedKmh: Float? = null
    private var postImpactMotionStartMs: Long? = null
    private var checkInStartedAtMs: Long = 0L

    private var lastSubThresholdBumpAtMs: Long? = null
    private var lastSpikesBucketAtMs: Long? = null

    private var maxAccelG: Float = 0f
    private var maxGyroDps: Float = 0f
    private var spikesOver2g: Int = 0
    private var spikesOver3g: Int = 0
    private var spikesOver4g: Int = 0
    private var potentialImpacts: Int = 0
    private var dismissedStillRiding: Int = 0
    private var checkInsStarted: Int = 0
    private var checkInsCancelled: Int = 0
    private var dryRunAlerts: Int = 0

    fun onGravitySample(gx: Float, gy: Float, gz: Float) {
        val norm = sqrt(gx * gx + gy * gy + gz * gz)
        if (norm < 1f) return
        lastGravity = floatArrayOf(gx / norm, gy / norm, gz / norm)
    }

    fun onGyroSample(wxRad: Float, wyRad: Float, wzRad: Float) {
        val magRad = sqrt(wxRad * wxRad + wyRad * wyRad + wzRad * wzRad)
        val dps = (magRad * RAD_TO_DEG).toFloat()
        lastGyroDps = dps
        if (dps > maxGyroDps) maxGyroDps = dps
        if (state == State.POTENTIAL_IMPACT && dps > impactPeakGyroDps) {
            impactPeakGyroDps = dps
        }
    }

    fun onSpeedSample(speedKmh: Float, nowMs: Long): List<Event> {
        lastSpeedKmh = speedKmh
        val events = mutableListOf<Event>()
        when (state) {
            State.DISARMED -> {
                if (speedKmh >= armSpeedKmh) {
                    state = State.ARMED
                }
            }
            State.ARMED -> Unit
            State.POTENTIAL_IMPACT -> {
                if (nowMs - impactAtMs >= impactSettleMs && speedKmh >= ridingResumeSpeedKmh) {
                    val snap = currentSnapshot()
                    dismissedStillRiding++
                    state = State.ARMED
                    clearImpactWindow()
                    events.add(Event.ImpactDismissedStillRiding(snap, "speed=${"%.1f".format(speedKmh)}km/h"))
                }
            }
            State.CHECK_IN_ACTIVE -> {
                if (speedKmh >= ridingResumeSpeedKmh) {
                    val snap = currentSnapshot()
                    checkInsCancelled++
                    state = State.ARMED
                    clearImpactWindow()
                    events.add(Event.CheckInCancelled(snap, "resumed riding (${"%.1f".format(speedKmh)}km/h)"))
                }
            }
        }
        return events
    }

    /**
     * Feeds one linear-acceleration sample (m/s^2, gravity already removed) at monotonic [nowMs].
     */
    fun onLinearAcceleration(ax: Float, ay: Float, az: Float, nowMs: Long): List<Event> {
        val accelG = sqrt(ax * ax + ay * ay + az * az) / GRAVITY_MS2
        if (accelG > maxAccelG) maxAccelG = accelG
        recordSpikeBuckets(accelG, nowMs)

        val events = mutableListOf<Event>()

        when (state) {
            State.DISARMED -> {
                if (accelG >= subThresholdLogG && isCooldownElapsed(lastSubThresholdBumpAtMs, nowMs, subThresholdThrottleMs)) {
                    lastSubThresholdBumpAtMs = nowMs
                    events.add(Event.SubThresholdBump(accelG, lastGyroDps, lastSpeedKmh))
                }
            }
            State.ARMED -> {
                if (accelG >= impactThresholdG) {
                    startImpactWindow(accelG, nowMs)
                    events.add(Event.PotentialImpact(currentSnapshot()))
                } else if (accelG >= subThresholdLogG && isCooldownElapsed(lastSubThresholdBumpAtMs, nowMs, subThresholdThrottleMs)) {
                    lastSubThresholdBumpAtMs = nowMs
                    events.add(Event.SubThresholdBump(accelG, lastGyroDps, lastSpeedKmh))
                }
            }
            State.POTENTIAL_IMPACT -> {
                if (accelG > impactPeakAccelG) impactPeakAccelG = accelG
                val elapsed = nowMs - impactAtMs
                if (elapsed >= impactSettleMs) {
                    val speed = lastSpeedKmh
                    val movingBySpeed = speed != null && speed >= ridingResumeSpeedKmh
                    if (movingBySpeed) {
                        val snap = currentSnapshot()
                        dismissedStillRiding++
                        state = State.ARMED
                        clearImpactWindow()
                        events.add(Event.ImpactDismissedStillRiding(snap, "speed=${"%.1f".format(speed)}km/h"))
                        return events
                    }
                    val movingByAccel = accelG >= stillAccelThresholdG
                    if (movingByAccel) {
                        val start = postImpactMotionStartMs ?: nowMs.also { postImpactMotionStartMs = it }
                        if (nowMs - start >= motionDismissDurationMs) {
                            val snap = currentSnapshot()
                            dismissedStillRiding++
                            state = State.ARMED
                            clearImpactWindow()
                            events.add(Event.ImpactDismissedStillRiding(snap, "sustained post-impact motion"))
                            return events
                        }
                    } else {
                        postImpactMotionStartMs = null
                    }
                }
                if (elapsed >= stillnessWindowMs) {
                    val speed = lastSpeedKmh
                    if (speed == null || speed <= stationarySpeedKmh) {
                        state = State.CHECK_IN_ACTIVE
                        checkInStartedAtMs = nowMs
                        checkInsStarted++
                        events.add(
                            Event.CheckInStarted(
                                snapshot = currentSnapshot(),
                                countdownSeconds = (checkInCountdownMs / 1_000L).toInt().coerceAtLeast(1)
                            )
                        )
                    } else {
                        val snap = currentSnapshot()
                        dismissedStillRiding++
                        state = State.ARMED
                        clearImpactWindow()
                        events.add(Event.ImpactDismissedStillRiding(snap, "speed=${"%.1f".format(speed)}km/h"))
                    }
                }
            }
            State.CHECK_IN_ACTIVE -> {
                if (nowMs - checkInStartedAtMs >= checkInCountdownMs) {
                    val snap = currentSnapshot()
                    dryRunAlerts++
                    state = State.DISARMED
                    clearImpactWindow()
                    events.add(Event.DryRunWouldAlert(snap))
                }
            }
        }
        return events
    }

    /** Advances time-based transitions even if sensor delivery pauses briefly. */
    fun onTick(nowMs: Long): List<Event> = onLinearAcceleration(0f, 0f, 0f, nowMs)

    /** Cancels an active check-in when the rider taps "I'm OK". */
    fun cancelCheckIn(reason: String = "rider confirmed OK"): Event.CheckInCancelled? {
        if (state != State.CHECK_IN_ACTIVE) return null
        val snap = currentSnapshot()
        checkInsCancelled++
        state = State.ARMED
        clearImpactWindow()
        return Event.CheckInCancelled(snap, reason)
    }

    /** Manually triggers a dry-run check-in for desk verification without needing an impact. */
    fun triggerSimulatedCheckIn(nowMs: Long): Event.CheckInStarted {
        impactAtMs = nowMs
        impactPeakAccelG = impactThresholdG + 0.5f
        impactPeakGyroDps = 180f
        preImpactSpeedKmh = lastSpeedKmh ?: 45f
        potentialImpacts++
        checkInsStarted++
        checkInStartedAtMs = nowMs
        state = State.CHECK_IN_ACTIVE
        return Event.CheckInStarted(
            snapshot = currentSnapshot(),
            countdownSeconds = (checkInCountdownMs / 1_000L).toInt().coerceAtLeast(1)
        )
    }

    fun summary(): TelemetrySummary = TelemetrySummary(
        maxAccelG = maxAccelG,
        maxGyroDps = maxGyroDps,
        spikesOver2g = spikesOver2g,
        spikesOver3g = spikesOver3g,
        spikesOver4g = spikesOver4g,
        potentialImpacts = potentialImpacts,
        dismissedStillRiding = dismissedStillRiding,
        checkInsStarted = checkInsStarted,
        checkInsCancelled = checkInsCancelled,
        dryRunAlerts = dryRunAlerts
    )

    private fun startImpactWindow(accelG: Float, nowMs: Long) {
        state = State.POTENTIAL_IMPACT
        impactAtMs = nowMs
        impactPeakAccelG = accelG
        impactPeakGyroDps = lastGyroDps
        preImpactSpeedKmh = lastSpeedKmh
        preImpactGravity = lastGravity?.copyOf()
        postImpactMotionStartMs = null
        potentialImpacts++
    }

    private fun clearImpactWindow() {
        impactAtMs = 0L
        impactPeakAccelG = 0f
        impactPeakGyroDps = 0f
        preImpactSpeedKmh = null
        preImpactGravity = null
        postImpactMotionStartMs = null
        checkInStartedAtMs = 0L
    }

    private fun recordSpikeBuckets(accelG: Float, nowMs: Long) {
        if (accelG < 2.0f) return
        // Debounce one physical bump into a single bucket count (1 s refractory period).
        if (!isCooldownElapsed(lastSpikesBucketAtMs, nowMs, 1_000L)) return
        lastSpikesBucketAtMs = nowMs
        spikesOver2g++
        if (accelG >= 3.0f) spikesOver3g++
        if (accelG >= 4.0f) spikesOver4g++
    }

    private fun isCooldownElapsed(lastMs: Long?, nowMs: Long, cooldownMs: Long): Boolean {
        return lastMs == null || nowMs - lastMs >= cooldownMs
    }

    private fun currentSnapshot(): Snapshot = Snapshot(
        peakAccelG = impactPeakAccelG,
        peakGyroDps = impactPeakGyroDps,
        tiltDeltaDeg = computeTiltDeltaDeg(preImpactGravity, lastGravity),
        preImpactSpeedKmh = preImpactSpeedKmh,
        currentSpeedKmh = lastSpeedKmh
    )

    companion object {
        const val GRAVITY_MS2 = 9.80665f
        private const val RAD_TO_DEG = 57.29577951308232
        const val DEFAULT_ARM_SPEED_KMH = 15.0f
        const val DEFAULT_RIDING_RESUME_SPEED_KMH = 10.0f
        const val DEFAULT_STATIONARY_SPEED_KMH = 5.0f
        const val DEFAULT_STILL_ACCEL_THRESHOLD_G = 0.55f
        const val DEFAULT_IMPACT_SETTLE_MS = 2_000L
        const val DEFAULT_STILLNESS_WINDOW_MS = 12_000L
        const val DEFAULT_MOTION_DISMISS_DURATION_MS = 3_000L
        const val DEFAULT_CHECK_IN_COUNTDOWN_MS = 30_000L
        const val DEFAULT_SUB_THRESHOLD_LOG_G = 2.5f
        const val DEFAULT_SUB_THRESHOLD_THROTTLE_MS = 5_000L

        internal fun computeTiltDeltaDeg(before: FloatArray?, after: FloatArray?): Float {
            if (before == null || after == null) return 0f
            val dot = (before[0] * after[0] + before[1] * after[1] + before[2] * after[2])
                .coerceIn(-1f, 1f)
            return (acos(dot.toDouble()) * RAD_TO_DEG).toFloat()
        }
    }
}
