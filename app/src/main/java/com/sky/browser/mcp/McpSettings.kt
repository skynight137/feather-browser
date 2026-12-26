package com.sky.browser.mcp

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import androidx.core.content.edit

/**
 * Persistent configuration for the embedded MCP server.
 *
 * Default OFF. The pairing token is generated with [SecureRandom] and stored
 * AES-256-GCM encrypted under an AndroidKeyStore key in private preferences;
 * the plaintext only ever exists in memory and in the Settings UI.
 *
 * Threat model: whoever holds the token controls the browser session
 * (tabs, page content, and — when separately opted in — arbitrary JS and
 * cookies). Treat the token like a password.
 */
object McpSettings {

    const val PORT = 8931
    const val PATH = "/mcp"

    private const val PREFS = "mcp_server"
    private const val KEY_ALIAS = "sky_mcp_token_key"

    data class State(
        val enabled: Boolean = false,
        val allowEvaluateJs: Boolean = false,
        val allowCookies: Boolean = false,
        val allowPrivateTabs: Boolean = false,
        /** null = all non-private profiles in scope; otherwise explicit set. */
        val allowedProfileIds: Set<String>? = null,
        val running: Boolean = false,
        val log: List<McpLogEntry> = emptyList()
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var cachedToken: String? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _state.value = State(
            enabled = p.getBoolean("enabled", false),
            allowEvaluateJs = p.getBoolean("allow_evaluate_js", false),
            allowCookies = p.getBoolean("allow_cookies", false),
            allowPrivateTabs = p.getBoolean("allow_private", false),
            allowedProfileIds = p.getString("allowed_profiles", null)
                ?.let { raw -> runCatching { JSONArray(raw) }.getOrNull() }
                ?.let { arr -> (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toSet() },
            log = McpLog.entriesFromJson(p.getString("mcp_log", null))
        )
    }

    private fun requirePrefs(): SharedPreferences =
        prefs ?: error("McpSettings.init not called")

    private fun update(transform: (State) -> State) {
        _state.value = transform(_state.value)
    }

    fun setEnabled(value: Boolean) {
        requirePrefs().edit { putBoolean("enabled", value) }
        update { it.copy(enabled = value) }
    }

    fun setAllowEvaluateJs(value: Boolean) {
        requirePrefs().edit { putBoolean("allow_evaluate_js", value) }
        update { it.copy(allowEvaluateJs = value) }
    }

    fun setAllowCookies(value: Boolean) {
        requirePrefs().edit { putBoolean("allow_cookies", value) }
        update { it.copy(allowCookies = value) }
    }

    fun setAllowPrivateTabs(value: Boolean) {
        requirePrefs().edit { putBoolean("allow_private", value) }
        update { it.copy(allowPrivateTabs = value) }
    }

    /** null restores "all non-private profiles". */
    fun setAllowedProfileIds(ids: Set<String>?) {
        requirePrefs().edit {
            if (ids == null) remove("allowed_profiles")
            else putString("allowed_profiles", JSONArray(ids.toList()).toString())
        }
        update { it.copy(allowedProfileIds = ids) }
    }

    fun setRunning(value: Boolean) = update { it.copy(running = value) }

    fun profileInScope(profileId: String): Boolean {
        if (profileId == "private_session") return _state.value.allowPrivateTabs
        val allowed = _state.value.allowedProfileIds ?: return true
        return profileId in allowed
    }

    // ---- Token ----

    /** Returns the current token, generating and storing one on first use. */
    @Synchronized
    fun token(): String {
        cachedToken?.let { return it }
        val p = requirePrefs()
        val stored = p.getString("token_enc", null)
        val plain = stored?.let { decrypt(it) }
        if (!plain.isNullOrBlank()) {
            cachedToken = plain
            return plain
        }
        return regenerateToken()
    }

    @Synchronized
    fun regenerateToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        requirePrefs().edit { putString("token_enc", encrypt(token)) }
        cachedToken = token
        log(McpLogEntry(System.currentTimeMillis(), "token_regenerated", true, 0))
        return token
    }

    /** Constant-time bearer check. */
    fun tokenMatches(candidate: String?): Boolean {
        if (candidate.isNullOrBlank()) return false
        val expected = token().toByteArray(Charsets.UTF_8)
        val actual = candidate.trim().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(body, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String? = runCatching {
        val (ivB64, bodyB64) = stored.split(":", limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, secretKey(),
            GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP))
        )
        String(cipher.doFinal(Base64.decode(bodyB64, Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrNull()

    // ---- MCP log (minimal development records, capped, newest first) ----

    // Writes are coalesced like the old audit log: log() appends to an
    // in-memory pending list and (re)arms a 1s debounce; the flush (state
    // emission + prefs write) runs once on a background thread so MCP
    // requests never pay serialization on the request thread.
    private val logLock = Any()
    private val pendingLog = ArrayDeque<McpLogEntry>()
    private val logExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "mcp-log").apply { isDaemon = true }
    }
    private var logFlush: java.util.concurrent.ScheduledFuture<*>? = null

    fun log(entry: McpLogEntry) {
        synchronized(logLock) {
            pendingLog.addFirst(entry)
            while (pendingLog.size > McpLog.CAP) pendingLog.removeLast()
            logFlush?.cancel(false)
            logFlush = logExecutor.schedule({ flushLog() }, 1, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private fun flushLog() {
        val drained: List<McpLogEntry>
        synchronized(logLock) {
            if (pendingLog.isEmpty()) return
            drained = pendingLog.toList()
            pendingLog.clear()
        }
        val next = (drained + _state.value.log).take(McpLog.CAP)
        update { it.copy(log = next) }
        prefs?.edit { putString("mcp_log", McpLog.entriesToJson(next).toString()) }
    }

    private fun allLogEntries(): List<McpLogEntry> {
        val pending = synchronized(logLock) { pendingLog.toList() }
        return (pending + _state.value.log).take(McpLog.CAP)
    }

    /** MCP log as plain text for file export (never rendered in UI). */
    fun logExportText(): String {
        val all = allLogEntries()
        return buildString {
            appendLine("Sky MCP log (newest first, cap ${McpLog.CAP})")
            appendLine("tool result duration fg/bg domain title error — no URLs, scripts, or cookies")
            if (all.isEmpty()) appendLine("No MCP calls recorded.")
            else all.forEach { appendLine(it.toLine()) }
        }
    }

    /** MCP log as JSON, embedded in the diagnostics export. */
    fun logExportJson(): JSONArray = McpLog.entriesToJson(allLogEntries())

    fun logCount(): Int = allLogEntries().size

    fun clearLog() {
        synchronized(logLock) {
            pendingLog.clear()
            logFlush?.cancel(false)
        }
        update { it.copy(log = emptyList()) }
        prefs?.edit { remove("mcp_log"); remove("audit") }
    }

    @Volatile private var cachedLanAddress: String? = null
    @Volatile private var cachedLanAtMs: Long = 0L

    /**
     * Best-effort LAN IPv4 for display; null when unknown.
     *
     * Cached for 30s: enumerating network interfaces is a blocking syscall
     * walk that can take tens of ms on devices with many interfaces
     * (VPN/Tailscale), and this is called from Settings composition —
     * uncached, every recompose during scroll paid that cost on the main
     * thread and scrolling stuck around the MCP section.
     */
    fun lanAddress(): String? {
        val now = System.currentTimeMillis()
        if (now - cachedLanAtMs < 30_000L) return cachedLanAddress
        val fresh = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
        }.getOrNull()
        cachedLanAddress = fresh
        cachedLanAtMs = now
        return fresh
    }

    fun endpointDisplay(): String = "http://${lanAddress() ?: "<device-ip>"}:$PORT$PATH"

    /** Client config snippet with a placeholder token (never the real one in logs). */
    fun clientConfigSnippet(): String = JSONObject()
        .put("mcpServers", JSONObject().put("sky", JSONObject()
            .put("type", "http")
            .put("url", endpointDisplay())
            .put("headers", JSONObject().put("Authorization", "Bearer <TOKEN>"))))
        .toString(2)
}
