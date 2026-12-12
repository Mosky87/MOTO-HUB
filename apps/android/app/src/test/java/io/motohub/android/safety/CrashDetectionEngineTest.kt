// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.safety

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashDetectionEngineTest {

    private val g = CrashDetectionEngine.GRAVITY_MS2

    @Test
    fun `stays disarmed when stationary so garage or pocket drops never trigger an impact`() {
        val engine = CrashDetectionEngine(impactThresholdG = 4.0f)

        engine.onSpeedSample(0f, nowMs = 1_000L)
        val events = engine.onLinearAcceleration(6.0f * g, 0f, 0f, nowMs = 2_000L)

        assertEquals(CrashDetectionEngine.State.DISARMED, engine.state)
        assertTrue(events.none { it is CrashDetectionEngine.Event.PotentialImpact })
        assertEquals(0, engine.summary().potentialImpacts)
    }

    @Test
    fun `pothole spike followed by continued riding auto-dismisses without check-in`() {
        val engine = CrashDetectionEngine(impactThresholdG = 4.0f)

        engine.onSpeedSample(55f, nowMs = 1_000L)
        assertEquals(CrashDetectionEngine.State.ARMED, engine.state)

        val impactEvents = engine.onLinearAcceleration(0f, 4.8f * g, 0f, nowMs = 2_000L)
        assertEquals(CrashDetectionEngine.State.POTENTIAL_IMPACT, engine.state)
        assertTrue(impactEvents.any { it is CrashDetectionEngine.Event.PotentialImpact })

        // Rider keeps going at 50 km/h past the 2s settle window
        val dismissEvents = engine.onSpeedSample(50f, nowMs = 4_500L)
        assertEquals(CrashDetectionEngine.State.ARMED, engine.state)
        assertTrue(dismissEvents.any { it is CrashDetectionEngine.Event.ImpactDismissedStillRiding })

        val summary = engine.summary()
        assertEquals(1, summary.potentialImpacts)
        assertEquals(1, summary.dismissedStillRiding)
        assertEquals(0, summary.checkInsStarted)
    }

    @Test
    fun `impact followed by stillness triggers check-in and then dry-run alert if unanswered`() {
        val engine = CrashDetectionEngine(
            impactThresholdG = 4.0f,
            stillnessWindowMs = 12_000L,
            checkInCountdownMs = 30_000L
        )

        engine.onGravitySample(0f, 9.8f, 0f)
        engine.onSpeedSample(60f, nowMs = 1_000L)
        engine.onGyroSample(0f, 0f, 3.5f) // ~200 deg/s
        engine.onLinearAcceleration(5.2f * g, 0f, 0f, nowMs = 2_000L)
        assertEquals(CrashDetectionEngine.State.POTENTIAL_IMPACT, engine.state)

        // Motorcycle comes to a full stop on its side (~90 deg tilt change)
        engine.onGravitySample(9.8f, 0f, 0f)
        engine.onSpeedSample(0f, nowMs = 5_000L)
        assertTrue(engine.onLinearAcceleration(0.1f * g, 0f, 0f, nowMs = 10_000L).isEmpty())
        assertEquals(CrashDetectionEngine.State.POTENTIAL_IMPACT, engine.state)

        // At +12s stillness window expires -> check-in starts
        val checkInEvents = engine.onLinearAcceleration(0.05f * g, 0f, 0f, nowMs = 14_000L)
        assertEquals(CrashDetectionEngine.State.CHECK_IN_ACTIVE, engine.state)
        val started = checkInEvents.filterIsInstance<CrashDetectionEngine.Event.CheckInStarted>().single()
        assertEquals(30, started.countdownSeconds)
        assertTrue(started.snapshot.tiltDeltaDeg >= 85f)

        // At +30s countdown expires -> dry-run would alert
        val alertEvents = engine.onTick(nowMs = 44_000L)
        assertEquals(CrashDetectionEngine.State.DISARMED, engine.state)
        assertTrue(alertEvents.any { it is CrashDetectionEngine.Event.DryRunWouldAlert })

        val summary = engine.summary()
        assertEquals(1, summary.checkInsStarted)
        assertEquals(1, summary.dryRunAlerts)
    }

    @Test
    fun `rider cancelling during check-in prevents dry-run alert and rearms`() {
        val engine = CrashDetectionEngine(
            impactThresholdG = 4.0f,
            stillnessWindowMs = 5_000L,
            checkInCountdownMs = 30_000L
        )

        engine.onSpeedSample(40f, nowMs = 1_000L)
        engine.onLinearAcceleration(4.5f * g, 0f, 0f, nowMs = 2_000L)
        engine.onSpeedSample(0f, nowMs = 4_000L)
        engine.onLinearAcceleration(0.05f * g, 0f, 0f, nowMs = 7_000L)
        assertEquals(CrashDetectionEngine.State.CHECK_IN_ACTIVE, engine.state)

        val cancelled = engine.cancelCheckIn("rider tapped OK")
        assertNotNull(cancelled)
        assertEquals(CrashDetectionEngine.State.ARMED, engine.state)
        assertTrue(engine.onTick(nowMs = 50_000L).isEmpty())
        assertEquals(1, engine.summary().checkInsCancelled)
        assertEquals(0, engine.summary().dryRunAlerts)
    }

    @Test
    fun `tracks peak G and debounced bump buckets across a ride`() {
        val engine = CrashDetectionEngine(impactThresholdG = 5.5f)
        engine.onSpeedSample(50f, nowMs = 1_000L)

        engine.onLinearAcceleration(2.3f * g, 0f, 0f, nowMs = 2_000L)
        engine.onLinearAcceleration(2.4f * g, 0f, 0f, nowMs = 2_200L) // same 1s bump window -> debounced
        val bumpEvents = engine.onLinearAcceleration(3.4f * g, 0f, 0f, nowMs = 4_000L)
        engine.onLinearAcceleration(4.2f * g, 0f, 0f, nowMs = 6_000L)

        assertTrue(bumpEvents.any { it is CrashDetectionEngine.Event.SubThresholdBump })
        val summary = engine.summary()
        assertTrue(summary.maxAccelG >= 4.19f)
        assertEquals(3, summary.spikesOver2g)
        assertEquals(2, summary.spikesOver3g)
        assertEquals(1, summary.spikesOver4g)
        assertEquals(0, summary.potentialImpacts)
    }
}
