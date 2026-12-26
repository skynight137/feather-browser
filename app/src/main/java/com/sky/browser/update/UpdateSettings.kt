package com.sky.browser.update

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Update channel chosen in Settings. */
enum class UpdateSource(val id: String, val label: String) {
    STABLE("stable", "Stable"),
    BETA("beta", "Beta");

    companion object {
        fun fromId(id: String?): UpdateSource =
            entries.firstOrNull { it.id == id } ?: STABLE
    }
}

/**
 * Auto-update preferences (Xi, 2026-12-26): source beta/stable.
 * Stable tracks the official Latest release (published only when Xi
 * says so, L-017); beta tracks the rolling `dev` prerelease.
 * Auto-check defaults ON; the check itself is periodic (AlarmManager,
 * see [UpdateCheckReceiver]) plus a throttled check on app launch.
 */
object UpdateSettings {

    private const val PREFS = "auto_update"
    private const val KEY_SOURCE = "source"
    private const val KEY_AUTO_CHECK = "auto_check"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_LAST_NOTIFIED_CODE = "last_notified_code"
    private const val KEY_PENDING_URL = "pending_url"
    private const val KEY_PENDING_NAME = "pending_name"
    private const val KEY_PENDING_CODE = "pending_code"
    private const val KEY_PENDING_SHA256 = "pending_sha256"

    private val _source = MutableStateFlow(UpdateSource.STABLE)
    val source: StateFlow<UpdateSource> = _source.asStateFlow()

    private val _autoCheck = MutableStateFlow(true)
    val autoCheck: StateFlow<Boolean> = _autoCheck.asStateFlow()

    @Volatile private var prefs: SharedPreferences? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _source.value = UpdateSource.fromId(p.getString(KEY_SOURCE, null))
        _autoCheck.value = p.getBoolean(KEY_AUTO_CHECK, true)
    }

    private fun requirePrefs(): SharedPreferences =
        prefs ?: error("UpdateSettings.init not called")

    fun setSource(value: UpdateSource) {
        requirePrefs().edit { putString(KEY_SOURCE, value.id) }
        _source.value = value
        // A pending update from the other channel is no longer relevant.
        clearPending()
    }

    fun setAutoCheck(value: Boolean) {
        requirePrefs().edit { putBoolean(KEY_AUTO_CHECK, value) }
        _autoCheck.value = value
    }

    fun lastCheckMs(): Long = requirePrefs().getLong(KEY_LAST_CHECK_MS, 0L)

    fun recordCheck(nowMs: Long) {
        requirePrefs().edit { putLong(KEY_LAST_CHECK_MS, nowMs) }
    }

    fun lastNotifiedCode(): Int = requirePrefs().getInt(KEY_LAST_NOTIFIED_CODE, 0)

    fun recordNotified(code: Int) {
        requirePrefs().edit { putInt(KEY_LAST_NOTIFIED_CODE, code) }
    }

    /** The newest update found, kept so the notification tap can act on it. */
    fun savePending(info: UpdateInfo) {
        requirePrefs().edit {
            putString(KEY_PENDING_URL, info.apkUrl)
            putString(KEY_PENDING_NAME, info.versionName)
            putInt(KEY_PENDING_CODE, info.versionCode)
            putString(KEY_PENDING_SHA256, info.sha256)
        }
    }

    fun pending(): UpdateInfo? {
        val p = requirePrefs()
        val url = p.getString(KEY_PENDING_URL, null) ?: return null
        val name = p.getString(KEY_PENDING_NAME, null) ?: return null
        return UpdateInfo(
            versionName = name,
            versionCode = p.getInt(KEY_PENDING_CODE, 0),
            apkUrl = url,
            sha256 = p.getString(KEY_PENDING_SHA256, null),
            source = _source.value
        )
    }

    fun clearPending() {
        requirePrefs().edit {
            remove(KEY_PENDING_URL)
            remove(KEY_PENDING_NAME)
            remove(KEY_PENDING_CODE)
            remove(KEY_PENDING_SHA256)
        }
    }
}
