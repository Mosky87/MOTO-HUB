// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.safety

import android.content.Context

enum class CrashDetectionPlacement(val label: String) {
    POCKET("Jacket / pocket"),
    HANDLEBAR("Handlebar mount")
}

enum class CrashDetectionSensitivity(
    val label: String,
    val impactThresholdG: Float
) {
    HIGH("High (3.0g)", 3.0f),
    MEDIUM("Medium (4.0g)", 4.0f),
    LOW("Low (5.5g)", 5.5f)
}

/**
 * Opt-in preferences for Phase 1 dry-run crash detection telemetry.
 * Off by default so nothing runs until the rider explicitly enables the lab.
 */
object CrashDetectionPreferences {
    private const val PREFERENCES = "moto_hub_crash_detection"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PLACEMENT = "placement"
    private const val KEY_SENSITIVITY = "sensitivity"
    private const val KEY_LAST_SUMMARY = "last_summary"

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun placement(context: Context): CrashDetectionPlacement {
        val raw = prefs(context).getString(KEY_PLACEMENT, null)
        return CrashDetectionPlacement.entries.firstOrNull { it.name == raw }
            ?: CrashDetectionPlacement.POCKET
    }

    fun setPlacement(context: Context, placement: CrashDetectionPlacement) {
        prefs(context).edit().putString(KEY_PLACEMENT, placement.name).apply()
    }

    fun sensitivity(context: Context): CrashDetectionSensitivity {
        val raw = prefs(context).getString(KEY_SENSITIVITY, null)
        return CrashDetectionSensitivity.entries.firstOrNull { it.name == raw }
            ?: CrashDetectionSensitivity.MEDIUM
    }

    fun setSensitivity(context: Context, sensitivity: CrashDetectionSensitivity) {
        prefs(context).edit().putString(KEY_SENSITIVITY, sensitivity.name).apply()
    }

    fun lastSummary(context: Context): String? =
        prefs(context).getString(KEY_LAST_SUMMARY, null)

    fun setLastSummary(context: Context, summary: String) {
        prefs(context).edit().putString(KEY_LAST_SUMMARY, summary).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
