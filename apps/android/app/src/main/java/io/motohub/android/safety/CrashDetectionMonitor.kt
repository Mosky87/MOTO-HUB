// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.safety

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import io.motohub.android.R
import io.motohub.android.session.ProjectionEventLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Receives the "I'm OK" action from the local dry-run check-in notification.
 */
class CrashCheckInReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != CrashDetectionMonitor.ACTION_CANCEL_CHECK_IN) return
        CrashDetectionMonitor.cancelActiveCheckIn(context)
    }
}

/**
 * Phase 1 dry-run motorcycle crash-detection sensor & telemetry collector.
 *
 * Collects linear acceleration, gyroscope, gravity orientation, and optional GPS speed during
 * active MOTO-HUB sessions to calibrate motorcycle bump/impact thresholds on real rides.
 * Phase 1 NEVER sends SMS messages or places phone calls; it only logs telemetry and shows a
 * local check-in notification.
 */
class CrashDetectionMonitor(
    context: Context,
    private val sessionLabel: String
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var sensorManager: SensorManager? = null
    private var locationManager: LocationManager? = null
    private var engine: CrashDetectionEngine? = null
    private var placement: CrashDetectionPlacement = CrashDetectionPlacement.POCKET
    private var sensitivity: CrashDetectionSensitivity = CrashDetectionSensitivity.MEDIUM
    private var startedAtMs: Long = 0L
    private var lastPeriodicSummaryAtMs: Long = 0L
    private var lastLocation: Location? = null
    private var usingRawAccelerometerFallback = false
    private val gravityEstimate = FloatArray(3)
    private var running = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            synchronized(this@CrashDetectionMonitor) {
                if (!running) return
                val nowMs = SystemClock.elapsedRealtime()
                val activeEngine = engine ?: return
                handleEvents(activeEngine.onTick(nowMs))
                if (nowMs - lastPeriodicSummaryAtMs >= PERIODIC_SUMMARY_INTERVAL_MS) {
                    lastPeriodicSummaryAtMs = nowMs
                    logSummary(prefix = "Periodic telemetry")
                }
            }
            mainHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            synchronized(this@CrashDetectionMonitor) {
                if (!running) return
                val activeEngine = engine ?: return
                val nowMs = SystemClock.elapsedRealtime()
                when (event.sensor.type) {
                    Sensor.TYPE_LINEAR_ACCELERATION -> {
                        handleEvents(
                            activeEngine.onLinearAcceleration(
                                event.values[0],
                                event.values[1],
                                event.values[2],
                                nowMs
                            )
                        )
                    }
                    Sensor.TYPE_ACCELEROMETER -> if (usingRawAccelerometerFallback) {
                        gravityEstimate[0] = ALPHA * gravityEstimate[0] + (1f - ALPHA) * event.values[0]
                        gravityEstimate[1] = ALPHA * gravityEstimate[1] + (1f - ALPHA) * event.values[1]
                        gravityEstimate[2] = ALPHA * gravityEstimate[2] + (1f - ALPHA) * event.values[2]
                        activeEngine.onGravitySample(
                            gravityEstimate[0],
                            gravityEstimate[1],
                            gravityEstimate[2]
                        )
                        handleEvents(
                            activeEngine.onLinearAcceleration(
                                event.values[0] - gravityEstimate[0],
                                event.values[1] - gravityEstimate[1],
                                event.values[2] - gravityEstimate[2],
                                nowMs
                            )
                        )
                    }
                    Sensor.TYPE_GRAVITY -> {
                        activeEngine.onGravitySample(event.values[0], event.values[1], event.values[2])
                    }
                    Sensor.TYPE_GYROSCOPE -> {
                        activeEngine.onGyroSample(event.values[0], event.values[1], event.values[2])
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val locationListener = LocationListener { location ->
        synchronized(this@CrashDetectionMonitor) {
            if (!running) return@LocationListener
            lastLocation = location
            if (location.hasSpeed()) {
                val speedKmh = location.speed * 3.6f
                engine?.let { handleEvents(it.onSpeedSample(speedKmh, SystemClock.elapsedRealtime())) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start() {
        if (running) return
        placement = CrashDetectionPreferences.placement(appContext)
        sensitivity = CrashDetectionPreferences.sensitivity(appContext)
        val newEngine = CrashDetectionEngine(impactThresholdG = sensitivity.impactThresholdG)
        engine = newEngine
        startedAtMs = SystemClock.elapsedRealtime()
        lastPeriodicSummaryAtMs = startedAtMs
        lastLocation = null
        gravityEstimate.fill(0f)

        val sm = appContext.getSystemService(SensorManager::class.java)
        sensorManager = sm
        val linearAccel = sm?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val rawAccel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gravity = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY)
        val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        usingRawAccelerometerFallback = linearAccel == null && rawAccel != null
        val primaryAccel = linearAccel ?: rawAccel
        if (sm == null || primaryAccel == null) {
            ProjectionEventLog.warning(
                "CRASH",
                "Crash telemetry disabled for $sessionLabel: no accelerometer available on this phone."
            )
            return
        }

        sm.registerListener(sensorListener, primaryAccel, SensorManager.SENSOR_DELAY_GAME)
        gravity?.let { sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        gyro?.let { sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME) }

        var gpsActive = false
        val hasFineLocation = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (hasFineLocation) {
            runCatching {
                val lm = appContext.getSystemService(LocationManager::class.java)
                locationManager = lm
                if (lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        GPS_MIN_TIME_MS,
                        0f,
                        locationListener,
                        Looper.getMainLooper()
                    )
                    gpsActive = true
                }
            }
        }

        running = true
        activeMonitor.set(this)
        mainHandler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
        ProjectionEventLog.record(
            "CRASH",
            "Phase 1 dry-run crash telemetry started ($sessionLabel, placement=${placement.name}, " +
                "sensitivity=${sensitivity.name}/${sensitivity.impactThresholdG}g, " +
                "sensor=${if (usingRawAccelerometerFallback) "raw-accel" else "linear-accel"}, " +
                "gyro=${gyro != null}, gps=$gpsActive)."
        )
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        mainHandler.removeCallbacks(tickRunnable)
        runCatching { sensorManager?.unregisterListener(sensorListener) }
        runCatching { locationManager?.removeUpdates(locationListener) }
        activeMonitor.compareAndSet(this, null)
        dismissCheckInNotification(appContext)
        logSummary(prefix = "Ride telemetry summary")
        engine = null
    }

    @Synchronized
    private fun cancelFromNotification() {
        val activeEngine = engine ?: return
        activeEngine.cancelCheckIn("rider tapped I'm OK")?.let { cancelled ->
            handleEvents(listOf(cancelled))
        }
        dismissCheckInNotification(appContext)
    }

    private fun handleEvents(events: List<CrashDetectionEngine.Event>) {
        for (event in events) {
            when (event) {
                is CrashDetectionEngine.Event.SubThresholdBump -> {
                    val speedText = event.speedKmh?.let { "${"%.1f".format(Locale.US, it)}km/h" } ?: "n/a"
                    ProjectionEventLog.debug(
                        "CRASH",
                        "Sub-threshold bump (${placement.name}): accel=${"%.2f".format(Locale.US, event.accelG)}g, " +
                            "gyro=${"%.0f".format(Locale.US, event.gyroDps)}deg/s, speed=$speedText."
                    )
                    appendCsvRow("BUMP", event.accelG, event.gyroDps, 0f, event.speedKmh, "sub-threshold")
                }
                is CrashDetectionEngine.Event.PotentialImpact -> {
                    val s = event.snapshot
                    ProjectionEventLog.warning(
                        "CRASH",
                        "Potential impact detected (${placement.name}): peak=${"%.2f".format(Locale.US, s.peakAccelG)}g, " +
                            "gyro=${"%.0f".format(Locale.US, s.peakGyroDps)}deg/s, " +
                            "preSpeed=${s.preImpactSpeedKmh?.let { "%.1f".format(Locale.US, it) } ?: "n/a"}km/h; " +
                            "monitoring stillness."
                    )
                    appendCsvRow("POTENTIAL_IMPACT", s.peakAccelG, s.peakGyroDps, s.tiltDeltaDeg, s.preImpactSpeedKmh, "monitoring")
                }
                is CrashDetectionEngine.Event.ImpactDismissedStillRiding -> {
                    val s = event.snapshot
                    ProjectionEventLog.record(
                        "CRASH",
                        "Potential impact auto-dismissed (${event.reason}): peak=${"%.2f".format(Locale.US, s.peakAccelG)}g, " +
                            "tilt=${"%.0f".format(Locale.US, s.tiltDeltaDeg)}deg."
                    )
                    appendCsvRow("DISMISSED_RIDING", s.peakAccelG, s.peakGyroDps, s.tiltDeltaDeg, s.currentSpeedKmh, event.reason)
                }
                is CrashDetectionEngine.Event.CheckInStarted -> {
                    val s = event.snapshot
                    ProjectionEventLog.warning(
                        "CRASH",
                        "Dry-run check-in started (${event.countdownSeconds}s): peak=${"%.2f".format(Locale.US, s.peakAccelG)}g, " +
                            "tilt=${"%.0f".format(Locale.US, s.tiltDeltaDeg)}deg. No SMS/call will be sent in Phase 1."
                    )
                    appendCsvRow("CHECK_IN_STARTED", s.peakAccelG, s.peakGyroDps, s.tiltDeltaDeg, s.currentSpeedKmh, "dry-run")
                    showCheckInNotification(appContext, event.countdownSeconds, s.peakAccelG)
                }
                is CrashDetectionEngine.Event.CheckInCancelled -> {
                    val s = event.snapshot
                    ProjectionEventLog.record(
                        "CRASH",
                        "Dry-run check-in cancelled (${event.reason}): peak=${"%.2f".format(Locale.US, s.peakAccelG)}g."
                    )
                    appendCsvRow("CHECK_IN_CANCELLED", s.peakAccelG, s.peakGyroDps, s.tiltDeltaDeg, s.currentSpeedKmh, event.reason)
                    dismissCheckInNotification(appContext)
                }
                is CrashDetectionEngine.Event.DryRunWouldAlert -> {
                    val s = event.snapshot
                    val coords = lastLocation?.let {
                        "${"%.5f".format(Locale.US, it.latitude)},${"%.5f".format(Locale.US, it.longitude)}"
                    } ?: "no-gps-fix"
                    ProjectionEventLog.error(
                        "CRASH",
                        "DRY-RUN WOULD ALERT: countdown expired with no rider response " +
                            "(peak=${"%.2f".format(Locale.US, s.peakAccelG)}g, " +
                            "gyro=${"%.0f".format(Locale.US, s.peakGyroDps)}deg/s, " +
                            "tilt=${"%.0f".format(Locale.US, s.tiltDeltaDeg)}deg, coords=$coords). " +
                            "No SMS/call sent in Phase 1."
                    )
                    appendCsvRow("DRY_RUN_WOULD_ALERT", s.peakAccelG, s.peakGyroDps, s.tiltDeltaDeg, s.currentSpeedKmh, coords)
                    dismissCheckInNotification(appContext)
                }
            }
        }
    }

    private fun logSummary(prefix: String) {
        val activeEngine = engine ?: return
        val s = activeEngine.summary()
        val durationMin = ((SystemClock.elapsedRealtime() - startedAtMs) / 60_000L).coerceAtLeast(0L)
        val line = "$prefix ($sessionLabel, placement=${placement.name}, sensitivity=${sensitivity.name}): " +
            "duration=${durationMin}m, maxAccel=${"%.2f".format(Locale.US, s.maxAccelG)}g, " +
            "maxGyro=${"%.0f".format(Locale.US, s.maxGyroDps)}deg/s, " +
            "spikes(>2g=${s.spikesOver2g}, >3g=${s.spikesOver3g}, >4g=${s.spikesOver4g}), " +
            "impacts=${s.potentialImpacts}, dismissedRiding=${s.dismissedStillRiding}, " +
            "checkIns=${s.checkInsStarted}, cancelled=${s.checkInsCancelled}, wouldAlert=${s.dryRunAlerts}."
        ProjectionEventLog.record("CRASH", line)
        CrashDetectionPreferences.setLastSummary(
            appContext,
            "Max ${"%.2f".format(Locale.US, s.maxAccelG)}g · " +
                "${s.spikesOver2g} bumps >2g · ${s.potentialImpacts} impacts · " +
                "${s.dryRunAlerts} dry-run alerts (${durationMin}m, ${placement.name.lowercase(Locale.US)})"
        )
    }

    private fun appendCsvRow(
        eventType: String,
        accelG: Float,
        gyroDps: Float,
        tiltDeg: Float,
        speedKmh: Float?,
        note: String
    ) {
        runCatching {
            val file = telemetryFile(appContext)
            if (!file.exists()) {
                file.writeText(CSV_HEADER)
            }
            val ts = ISO_FORMAT.format(Date())
            val lat = lastLocation?.latitude?.let { "%.5f".format(Locale.US, it) } ?: ""
            val lon = lastLocation?.longitude?.let { "%.5f".format(Locale.US, it) } ?: ""
            val speed = speedKmh?.let { "%.1f".format(Locale.US, it) } ?: ""
            val safeNote = note.replace(",", ";").replace("\n", " ")
            file.appendText(
                "$ts,$sessionLabel,${placement.name},${sensitivity.name},$eventType," +
                    "${"%.2f".format(Locale.US, accelG)},${"%.0f".format(Locale.US, gyroDps)}," +
                    "${"%.0f".format(Locale.US, tiltDeg)},$speed,$lat,$lon,$safeNote\n"
            )
        }
    }

    companion object {
        const val ACTION_CANCEL_CHECK_IN = "io.motohub.android.safety.ACTION_CANCEL_CHECK_IN"
        private const val CHANNEL_ID = "crash_detection_dry_run_v1"
        private const val NOTIFICATION_ID = 4309
        private const val TICK_INTERVAL_MS = 1_000L
        private const val GPS_MIN_TIME_MS = 1_000L
        private const val PERIODIC_SUMMARY_INTERVAL_MS = 5 * 60 * 1_000L
        private const val ALPHA = 0.8f
        private const val CSV_HEADER =
            "timestamp_iso,session,placement,sensitivity,event_type,accel_g,gyro_dps,tilt_deg,speed_kmh,lat,lon,note\n"
        private val ISO_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)

        private val activeMonitor = AtomicReference<CrashDetectionMonitor?>(null)

        fun telemetryFile(context: Context): File =
            File(context.applicationContext.filesDir, "crash_telemetry.csv")

        fun cancelActiveCheckIn(context: Context) {
            activeMonitor.get()?.cancelFromNotification()
            dismissCheckInNotification(context.applicationContext)
        }

        /** Triggers a standalone dry-run notification from the Diagnostics lab for desk testing. */
        fun triggerDeskDryRunTest(context: Context) {
            val app = context.applicationContext
            val running = activeMonitor.get()
            if (running != null) {
                synchronized(running) {
                    running.engine?.let { eng ->
                        running.handleEvents(listOf(eng.triggerSimulatedCheckIn(SystemClock.elapsedRealtime())))
                    }
                }
            } else {
                ProjectionEventLog.warning(
                    "CRASH",
                    "Desk dry-run test triggered from Diagnostics lab (simulated 4.50g impact, no SMS/call)."
                )
                showCheckInNotification(app, countdownSeconds = 30, peakG = 4.5f)
            }
        }

        /** Shares the collected CSV telemetry file through Android's share sheet, or null if empty. */
        fun buildShareCsvIntent(context: Context): Intent? {
            val app = context.applicationContext
            val source = telemetryFile(app)
            if (!source.isFile || source.length() == 0L) return null
            val shareDir = File(app.cacheDir, "shared-diagnostics").apply { mkdirs() }
            val exportFile = File(shareDir, "motohub-crash-telemetry.csv")
            source.copyTo(exportFile, overwrite = true)
            val uri = FileProvider.getUriForFile(
                app,
                "${app.packageName}.fileprovider",
                exportFile
            )
            return Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_SUBJECT, "MOTO-HUB crash detection telemetry (Phase 1 dry-run)")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        private fun showCheckInNotification(context: Context, countdownSeconds: Int, peakG: Float) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Crash detection (dry-run test)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Local dry-run check-in alerts while calibrating crash detection."
            }
            manager.createNotificationChannel(channel)

            val cancelIntent = PendingIntent.getBroadcast(
                context,
                1,
                Intent(context, CrashCheckInReceiver::class.java).setAction(ACTION_CANCEL_CHECK_IN),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Dry-run crash check-in (${"%.1f".format(Locale.US, peakG)}g)")
                .setContentText("Are you OK? Dry-run countdown: ${countdownSeconds}s (no SMS or call will be sent).")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setOngoing(true)
                .addAction(R.drawable.ic_notification, "I'm OK (cancel)", cancelIntent)
                .build()

            runCatching { manager.notify(NOTIFICATION_ID, notification) }
        }

        private fun dismissCheckInNotification(context: Context) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            }
        }
    }
}
