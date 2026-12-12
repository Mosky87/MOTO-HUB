// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.safety

import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.motohub.android.session.ProjectionEventLog
import io.motohub.android.ui.components.MonoLabel

/**
 * Self-contained Diagnostics card for Phase 1 dry-run crash detection data collection.
 */
@Composable
fun CrashDetectionLabCard() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(CrashDetectionPreferences.isEnabled(context)) }
    var placement by remember { mutableStateOf(CrashDetectionPreferences.placement(context)) }
    var sensitivity by remember { mutableStateOf(CrashDetectionPreferences.sensitivity(context)) }
    var lastSummary by remember { mutableStateOf(CrashDetectionPreferences.lastSummary(context)) }
    var hasCsv by remember { mutableStateOf(CrashDetectionMonitor.telemetryFile(context).let { it.isFile && it.length() > 0L }) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MonoLabel("SAFETY LAB · PHASE 1 DRY-RUN")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        "Crash detection telemetry (dry-run)",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "Collects peak G-force, gyroscope spin, tilt change, and GPS speed during " +
                            "rides to calibrate motorcycle crash thresholds. Never sends SMS or calls.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = { next ->
                        enabled = next
                        CrashDetectionPreferences.setEnabled(context, next)
                        ProjectionEventLog.record(
                            "CRASH",
                            "Crash detection dry-run telemetry changed to enabled=$next."
                        )
                    }
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Phone placement",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CrashDetectionPlacement.entries.forEach { option ->
                        FilterChip(
                            selected = placement == option,
                            onClick = {
                                placement = option
                                CrashDetectionPreferences.setPlacement(context, option)
                            },
                            label = { Text(option.label) }
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Impact threshold",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CrashDetectionSensitivity.entries.forEach { option ->
                        FilterChip(
                            selected = sensitivity == option,
                            onClick = {
                                sensitivity = option
                                CrashDetectionPreferences.setSensitivity(context, option)
                            },
                            label = { Text(option.label) }
                        )
                    }
                }
            }

            lastSummary?.let { summary ->
                Text(
                    summary,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        CrashDetectionMonitor.triggerDeskDryRunTest(context)
                        lastSummary = CrashDetectionPreferences.lastSummary(context)
                        hasCsv = CrashDetectionMonitor.telemetryFile(context).let { it.isFile && it.length() > 0L }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Test check-in")
                }
                OutlinedButton(
                    enabled = hasCsv,
                    onClick = {
                        CrashDetectionMonitor.buildShareCsvIntent(context)?.let { intent ->
                            context.startActivity(Intent.createChooser(intent, "Share crash telemetry CSV"))
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Share CSV")
                }
            }
        }
    }
}
