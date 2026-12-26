package com.sky.browser.foreground

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Keep run Foreground is its own feature, independent of the MCP server:
 * ON keeps the browser rendering in the background and shows the active
 * page live in a foreground-service notification. Works with MCP off.
 * Default OFF, persisted. Migrates the v1.1.35 MCP-option value once.
 */
object KeepRunForegroundSettings {

    private const val PREFS = "keep_run_foreground"
    private const val KEY_ENABLED = "enabled"

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile private var prefs: SharedPreferences? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        if (!p.contains(KEY_ENABLED)) {
            // v1.1.35 shipped this as an MCP option; carry the value over.
            val legacy = app.getSharedPreferences("mcp_server", Context.MODE_PRIVATE)
                .getBoolean("keep_run_foreground", false)
            p.edit { putBoolean(KEY_ENABLED, legacy) }
        }
        _enabled.value = p.getBoolean(KEY_ENABLED, false)
    }

    fun setEnabled(value: Boolean) {
        (prefs ?: error("KeepRunForegroundSettings.init not called"))
            .edit { putBoolean(KEY_ENABLED, value) }
        _enabled.value = value
    }
}
