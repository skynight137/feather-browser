package com.sky.browser.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.sky.browser.foreground.KeepRunForegroundService
import com.sky.browser.foreground.KeepRunForegroundSettings

/**
 * Settings > Keep run Foreground: its own feature, independent of MCP.
 * ON keeps Sky rendering in the background with the active page shown
 * live in a notification; works with the MCP server off.
 */
fun LazyListScope.keepRunForegroundItems() {
    item(key = "keep_run_foreground_section") {
        val context = LocalContext.current
        remember { KeepRunForegroundSettings.init(context) }
        val enabled by KeepRunForegroundSettings.enabled.collectAsState()
        GlassySettingsCard(
            title = "KEEP RUN FOREGROUND",
            icon = Icons.Default.Visibility
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Keep run Foreground",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Keep Sky running in the background and show the active page " +
                            "live in a notification, like an in-app browser preview. " +
                            "Independent of the MCP server. Uses more battery.",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = {
                        KeepRunForegroundSettings.setEnabled(it)
                        KeepRunForegroundService.sync(context)
                    }
                )
            }
        }
    }
}
