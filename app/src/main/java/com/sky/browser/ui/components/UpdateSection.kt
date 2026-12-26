package com.sky.browser.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sky.browser.BuildConfig
import com.sky.browser.update.UpdateManager
import com.sky.browser.update.UpdateSettings
import com.sky.browser.update.UpdateSource

/**
 * Settings > Updates: auto-update source beta/stable (Xi, 2026-12-26).
 * Stable tracks the official Latest release; beta tracks the rolling
 * dev prerelease. Periodic check notifies; download & install always
 * waits for the user's tap and the system install prompt.
 */
fun LazyListScope.updateItems() {
    item(key = "updates_section") {
        val context = LocalContext.current
        LaunchedEffect(context) { UpdateManager.init(context) }
        val source by UpdateSettings.source.collectAsState()
        val autoCheck by UpdateSettings.autoCheck.collectAsState()
        val status by UpdateManager.status.collectAsState()

        GlassySettingsCard(
            title = "UPDATES",
            icon = Icons.Default.SystemUpdate
        ) {
            Text(
                text = "Current version ${BuildConfig.VERSION_NAME}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (BuildConfig.FDROID) {
                Text(
                    text = "Updates are delivered by F-Droid in this build.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                return@GlassySettingsCard
            }
            Text(
                text = "Update source",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            UpdateSource.entries.forEach { option ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    RadioButton(
                        selected = source == option,
                        onClick = {
                            UpdateSettings.setSource(option)
                            UpdateManager.schedulePeriodicCheck(context)
                        }
                    )
                    Column {
                        Text(
                            text = option.label,
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = when (option) {
                                UpdateSource.STABLE ->
                                    "Official releases only"
                                UpdateSource.BETA ->
                                    "Rolling dev builds, newest fixes first"
                            },
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Check automatically",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Daily + on-launch check for a newer " +
                            "${source.label.lowercase()} build; nothing installs without your tap.",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = autoCheck,
                    onCheckedChange = {
                        UpdateSettings.setAutoCheck(it)
                        UpdateManager.schedulePeriodicCheck(context)
                    }
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            val statusText = when (val s = status) {
                UpdateManager.Status.Idle -> null
                UpdateManager.Status.Checking -> "Checking…"
                is UpdateManager.Status.UpToDate ->
                    "Up to date on ${s.source.label.lowercase()}"
                is UpdateManager.Status.Available ->
                    "Update available: ${s.info.versionName} (${s.info.source.label.lowercase()})"
                is UpdateManager.Status.Downloading -> "Downloading… ${s.percent}%"
                is UpdateManager.Status.Failed -> s.message
            }
            if (statusText != null) {
                Text(
                    text = statusText,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
            Row {
                OutlinedButton(
                    onClick = { UpdateManager.checkNow(context, notify = false) },
                    enabled = status !is UpdateManager.Status.Checking &&
                        status !is UpdateManager.Status.Downloading
                ) { Text("Check now") }
                if (status is UpdateManager.Status.Available) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = { UpdateManager.downloadAndInstall(context) }
                    ) { Text("Download & install") }
                }
            }
        }
    }
}
