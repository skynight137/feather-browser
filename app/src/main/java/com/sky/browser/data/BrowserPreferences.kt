package com.com.sky.browser.data

import android.content.Context
import android.content.SharedPreferences
import com.com.sky.browser.browser.AppThemeMode
import com.com.sky.browser.browser.DownloadProvider
import com.com.sky.browser.browser.HttpsMode
import com.com.sky.browser.browser.NewTabStyle
import com.com.sky.browser.browser.ReaderTheme
import com.com.sky.browser.browser.SearchEngine

class BrowserPreferences(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "sky_browser_preferences"
        private const val KEY_SEARCH_ENGINE = "pref_search_engine"
        private const val KEY_THEME_MODE = "pref_theme_mode"
        private const val KEY_USE_MATERIAL_YOU = "pref_use_material_you"
        private const val KEY_NEW_TAB_STYLE = "pref_new_tab_style"
        private const val KEY_HTTPS_MODE = "pref_https_mode"
        private const val KEY_DOWNLOAD_PROVIDER = "pref_download_provider"
        private const val KEY_WEATHER_ON_NEW_TAB = "pref_weather_on_new_tab"
        private const val KEY_WEATHER_FAHRENHEIT = "pref_weather_fahrenheit"
        private const val KEY_TOOLBAR_POSITION = "pref_toolbar_position"
        private const val KEY_TOTAL_BLOCKED_COUNT = "pref_total_blocked_count"
        private const val KEY_TOTAL_TRACKERS_BLOCKED = "pref_total_trackers_blocked"
        private const val KEY_TOTAL_ADS_BLOCKED = "pref_total_ads_blocked"
        private const val KEY_INITIALIZED_SHORTCUT_PROFILES = "pref_initialized_shortcut_profiles"
        private const val KEY_STRIP_TRACKING_PARAMS = "pref_strip_tracking_params"
        private const val KEY_SEND_PRIVACY_SIGNALS = "pref_send_privacy_signals"
        private const val KEY_HIDE_COOKIE_BANNERS = "pref_hide_cookie_banners"
        private const val KEY_DEFAULT_TEXT_ZOOM = "pref_default_text_zoom"
        private const val KEY_LEGACY_PROFILE_CLEANUP_DONE = "pref_legacy_profile_cleanup_done"
        private const val KEY_LAST_PROFILE_ID = "pref_last_profile_id"
        private const val KEY_READER_THEME = "pref_reader_theme"
        private const val KEY_READER_FONT_SIZE = "pref_reader_font_size"
        private const val KEY_READER_IS_SERIF = "pref_reader_is_serif"
    }

    fun getTotalBlockedCount(): Long {
        return prefs.getLong(KEY_TOTAL_BLOCKED_COUNT, 0L)
    }

    fun setTotalBlockedCount(count: Long) {
        prefs.edit().putLong(KEY_TOTAL_BLOCKED_COUNT, count).apply()
    }

    fun getTotalTrackersBlocked(): Long {
        return prefs.getLong(KEY_TOTAL_TRACKERS_BLOCKED, 0L)
    }

    fun setTotalTrackersBlocked(count: Long) {
        prefs.edit().putLong(KEY_TOTAL_TRACKERS_BLOCKED, count).apply()
    }

    fun getTotalAdsBlocked(): Long {
        return prefs.getLong(KEY_TOTAL_ADS_BLOCKED, 0L)
    }

    fun setTotalAdsBlocked(count: Long) {
        prefs.edit().putLong(KEY_TOTAL_ADS_BLOCKED, count).apply()
    }

    fun resetPrivacyStats() {
        prefs.edit()
            .putLong(KEY_TOTAL_BLOCKED_COUNT, 0L)
            .putLong(KEY_TOTAL_TRACKERS_BLOCKED, 0L)
            .putLong(KEY_TOTAL_ADS_BLOCKED, 0L)
            .apply()
    }

    fun getToolbarPosition(): com.sky.browser.browser.ToolbarPosition {
        val name = prefs.getString(KEY_TOOLBAR_POSITION, com.sky.browser.browser.ToolbarPosition.BOTTOM.name)
        return try {
            com.sky.browser.browser.ToolbarPosition.valueOf(name ?: com.sky.browser.browser.ToolbarPosition.BOTTOM.name)
        } catch (e: Exception) {
            com.sky.browser.browser.ToolbarPosition.BOTTOM
        }
    }

    fun setToolbarPosition(pos: com.sky.browser.browser.ToolbarPosition) {
        prefs.edit().putString(KEY_TOOLBAR_POSITION, pos.name).apply()
    }

    fun wereDefaultShortcutsSeeded(profileId: String): Boolean =
        prefs.getStringSet(KEY_INITIALIZED_SHORTCUT_PROFILES, emptySet())?.contains(profileId) == true

    fun isLegacyProfileCleanupDone(): Boolean =
        prefs.getBoolean(KEY_LEGACY_PROFILE_CLEANUP_DONE, false)

    fun markLegacyProfileCleanupDone() {
        prefs.edit().putBoolean(KEY_LEGACY_PROFILE_CLEANUP_DONE, true).apply()
    }

    fun markDefaultShortcutsSeeded(profileId: String) {
        val seeded = prefs.getStringSet(KEY_INITIALIZED_SHORTCUT_PROFILES, emptySet())
            ?.toMutableSet()
            ?: mutableSetOf()
        seeded += profileId
        prefs.edit().putStringSet(KEY_INITIALIZED_SHORTCUT_PROFILES, seeded).apply()
    }

    fun isWeatherOnNewTab(): Boolean {
        return prefs.getBoolean(KEY_WEATHER_ON_NEW_TAB, true)
    }

    fun setWeatherOnNewTab(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WEATHER_ON_NEW_TAB, enabled).apply()
    }

    fun isWeatherFahrenheit(): Boolean {
        return prefs.getBoolean(KEY_WEATHER_FAHRENHEIT, false)
    }

    fun setWeatherFahrenheit(fahrenheit: Boolean) {
        prefs.edit().putBoolean(KEY_WEATHER_FAHRENHEIT, fahrenheit).apply()
    }

    fun getSearchEngine(): SearchEngine {
        val name = prefs.getString(KEY_SEARCH_ENGINE, SearchEngine.GOOGLE.name)
        return try {
            SearchEngine.valueOf(name ?: SearchEngine.GOOGLE.name)
        } catch (e: Exception) {
            SearchEngine.GOOGLE
        }
    }

    fun setSearchEngine(engine: SearchEngine) {
        prefs.edit().putString(KEY_SEARCH_ENGINE, engine.name).apply()
    }

    fun getThemeMode(): AppThemeMode {
        val name = prefs.getString(KEY_THEME_MODE, AppThemeMode.SYSTEM.name)
        return try {
            AppThemeMode.valueOf(name ?: AppThemeMode.SYSTEM.name)
        } catch (e: Exception) {
            AppThemeMode.SYSTEM
        }
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    fun getUseMaterialYou(): Boolean {
        return prefs.getBoolean(KEY_USE_MATERIAL_YOU, true)
    }

    fun setUseMaterialYou(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USE_MATERIAL_YOU, enabled).apply()
    }

    fun getNewTabStyle(): NewTabStyle {
        val name = prefs.getString(KEY_NEW_TAB_STYLE, NewTabStyle.PRODUCTIVITY.name)
        return try {
            NewTabStyle.valueOf(name ?: NewTabStyle.PRODUCTIVITY.name)
        } catch (e: Exception) {
            NewTabStyle.PRODUCTIVITY
        }
    }

    fun setNewTabStyle(style: NewTabStyle) {
        prefs.edit().putString(KEY_NEW_TAB_STYLE, style.name).apply()
    }





    fun getHttpsMode(): HttpsMode {
        val name = prefs.getString(KEY_HTTPS_MODE, HttpsMode.PREFER_HTTPS.name)
        return try {
            HttpsMode.valueOf(name ?: HttpsMode.PREFER_HTTPS.name)
        } catch (e: Exception) {
            HttpsMode.PREFER_HTTPS
        }
    }

    fun setHttpsMode(mode: HttpsMode) {
        prefs.edit().putString(KEY_HTTPS_MODE, mode.name).apply()
    }



    fun getDownloadProvider(): DownloadProvider {
        val name = prefs.getString(KEY_DOWNLOAD_PROVIDER, DownloadProvider.BUILT_IN.name)
        return try {
            DownloadProvider.valueOf(name ?: DownloadProvider.BUILT_IN.name)
        } catch (e: Exception) {
            DownloadProvider.BUILT_IN
        }
    }

    fun setDownloadProvider(provider: DownloadProvider) {
        prefs.edit().putString(KEY_DOWNLOAD_PROVIDER, provider.name).apply()
    }

    fun isStripTrackingParamsEnabled(): Boolean {
        return prefs.getBoolean(KEY_STRIP_TRACKING_PARAMS, true)
    }

    fun setStripTrackingParamsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STRIP_TRACKING_PARAMS, enabled).apply()
    }

    fun isSendPrivacySignalsEnabled(): Boolean {
        return prefs.getBoolean(KEY_SEND_PRIVACY_SIGNALS, true)
    }

    fun setSendPrivacySignalsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SEND_PRIVACY_SIGNALS, enabled).apply()
    }

    fun isHideCookieBannersEnabled(): Boolean {
        return prefs.getBoolean(KEY_HIDE_COOKIE_BANNERS, true)
    }

    fun setHideCookieBannersEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HIDE_COOKIE_BANNERS, enabled).apply()
    }

    fun getDefaultTextZoom(): Int {
        return prefs.getInt(KEY_DEFAULT_TEXT_ZOOM, 100).coerceIn(50, 200)
    }

    fun setDefaultTextZoom(zoomPercent: Int) {
        prefs.edit().putInt(KEY_DEFAULT_TEXT_ZOOM, zoomPercent.coerceIn(50, 200)).apply()
    }

    /** Last active normal profile, restored on restart (validated by caller). */
    fun getLastProfileId(): String? =
        prefs.getString(KEY_LAST_PROFILE_ID, null)?.takeIf { it.isNotBlank() }

    fun setLastProfileId(profileId: String) {
        prefs.edit().putString(KEY_LAST_PROFILE_ID, profileId).apply()
    }

    fun getReaderTheme(): ReaderTheme {
        val name = prefs.getString(KEY_READER_THEME, ReaderTheme.SEPIA.name)
        return try {
            ReaderTheme.valueOf(name ?: ReaderTheme.SEPIA.name)
        } catch (e: Exception) {
            ReaderTheme.SEPIA
        }
    }

    fun setReaderTheme(theme: ReaderTheme) {
        prefs.edit().putString(KEY_READER_THEME, theme.name).apply()
    }

    fun getReaderFontSize(): Int = prefs.getInt(KEY_READER_FONT_SIZE, 18).coerceIn(12, 28)

    fun setReaderFontSize(size: Int) {
        prefs.edit().putInt(KEY_READER_FONT_SIZE, size.coerceIn(12, 28)).apply()
    }

    fun isReaderSerif(): Boolean = prefs.getBoolean(KEY_READER_IS_SERIF, true)

    fun setReaderSerif(isSerif: Boolean) {
        prefs.edit().putBoolean(KEY_READER_IS_SERIF, isSerif).apply()
    }
}

