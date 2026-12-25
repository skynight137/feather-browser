package com.com.sky.browser.diagnostics

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.webkit.WebView
import com.com.sky.browser.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Freeze diagnostics: frame timing while Settings is open, per-section
 * first-composition timing, and a main-thread watchdog that records
 * stalls >1s with the main thread's stack trace. Everything is capped
 * in memory (stalls also appended to a capped file) and exported as one
 * JSON file the user can send back. No network, no identifiers beyond
 * device model / versions.
 */
object Diagnostics {

    private const val FRAME_CAP = 4000
    private const val STALL_CAP = 20
    private const val STALL_THRESHOLD_MS = 1000L

    // ---- Frame stats (recorded while Settings visible) ----
    private val frameDurationsMs = ArrayDeque<Long>()
    @Volatile private var recording = false
    private var lastFrameNanos = 0L
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!recording) return
            if (lastFrameNanos != 0L) {
                val ms = (frameTimeNanos - lastFrameNanos) / 1_000_000
                synchronized(frameDurationsMs) {
                    frameDurationsMs.addLast(ms)
                    while (frameDurationsMs.size > FRAME_CAP) frameDurationsMs.removeFirst()
                }
            }
            lastFrameNanos = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun startFrameRecording() {
        if (recording) return
        recording = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stopFrameRecording() {
        recording = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    // ---- Settings section composition timing ----
    data class SectionTiming(val firstComposeMs: Long, val heightPx: Int, val compositions: Int)
    private val sections = ConcurrentHashMap<String, SectionTiming>()

    fun recordSection(key: String, composeMs: Long, heightPx: Int) {
        sections.merge(key, SectionTiming(composeMs, heightPx, 1)) { old, new ->
            SectionTiming(
                firstComposeMs = old.firstComposeMs,
                heightPx = if (new.heightPx > 0) new.heightPx else old.heightPx,
                compositions = old.compositions + if (new.firstComposeMs > 0) 1 else 0
            )
        }
    }

    // ---- Main-thread watchdog ----
    data class Stall(val atEpochMs: Long, val durationMs: Long, val mainStack: String)
    private val stalls = CopyOnWriteArrayList<Stall>()
    @Volatile private var watchdogStarted = false
    @Volatile private var appContext: Context? = null

    fun startWatchdog(context: Context) {
        if (watchdogStarted) return
        watchdogStarted = true
        appContext = context.applicationContext
        loadPersistedStalls()
        val mainHandler = Handler(Looper.getMainLooper())
        Thread({
            while (true) {
                val sentAt = System.currentTimeMillis()
                val ack = java.util.concurrent.atomic.AtomicLong(0L)
                mainHandler.post { ack.set(System.currentTimeMillis()) }
                Thread.sleep(STALL_THRESHOLD_MS)
                val ackAt = ack.get()
                if (ackAt == 0L) {
                    // Main thread did not run our heartbeat within 1s.
                    val stack = Looper.getMainLooper().thread.stackTrace
                        .take(40).joinToString("\n") { "  at $it" }
                    // Wait for the ack to measure the full stall, cap 30s.
                    var waited = STALL_THRESHOLD_MS
                    while (ack.get() == 0L && waited < 30_000L) {
                        Thread.sleep(250); waited += 250
                    }
                    val duration = (if (ack.get() != 0L) ack.get() else System.currentTimeMillis()) - sentAt
                    recordStall(Stall(sentAt, duration, stack))
                }
                Thread.sleep(500)
            }
        }, "sky-watchdog").apply { isDaemon = true }.start()
    }

    private fun recordStall(stall: Stall) {
        stalls.add(stall)
        while (stalls.size > STALL_CAP) stalls.removeAt(0)
        runCatching {
            val file = stallFile() ?: return
            file.appendText(stallToJson(stall).toString() + "\n")
            // Cap file at ~256KB by keeping the tail.
            if (file.length() > 256 * 1024) {
                val lines = file.readLines().takeLast(STALL_CAP)
                file.writeText(lines.joinToString("\n") + "\n")
            }
        }
    }

    private fun stallFile(): File? =
        appContext?.let { File(it.filesDir, "diagnostics-stalls.jsonl") }

    private fun loadPersistedStalls() {
        runCatching {
            val file = stallFile() ?: return
            if (!file.exists()) return
            file.readLines().takeLast(STALL_CAP).forEach { line ->
                runCatching {
                    val o = JSONObject(line)
                    stalls.add(Stall(o.optLong("at"), o.optLong("durationMs"), o.optString("mainStack")))
                }
            }
        }
    }

    private fun stallToJson(s: Stall): JSONObject = JSONObject()
        .put("at", s.atEpochMs)
        .put("durationMs", s.durationMs)
        .put("mainStack", s.mainStack)

    fun clearStalls() {
        stalls.clear()
        runCatching { stallFile()?.delete() }
    }

    // ---- Export ----
    fun exportJson(extra: JSONObject = JSONObject()): String {
        val frames = synchronized(frameDurationsMs) { frameDurationsMs.toList() }
        val sorted = frames.sorted()
        fun pct(p: Double): Long =
            if (sorted.isEmpty()) 0 else sorted[((sorted.size - 1) * p).toInt()]
        val root = JSONObject()
            .put("app", "sky-browser")
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            .put("webView", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName}" }
                }.getOrNull() ?: "unknown"
            } else "unknown (API <26)")
            .put("exportedAtEpochMs", System.currentTimeMillis())
            .put("settingsFrames", JSONObject()
                .put("count", frames.size)
                .put("p50Ms", pct(0.50)).put("p95Ms", pct(0.95)).put("p99Ms", pct(0.99))
                .put("maxMs", sorted.lastOrNull() ?: 0)
                .put("over32Ms", frames.count { it > 32 })
                .put("over100Ms", frames.count { it > 100 })
                .put("over500Ms", frames.count { it > 500 }))
            .put("settingsSections", JSONArray().apply {
                sections.entries.sortedBy { it.key }.forEach { (key, t) ->
                    put(JSONObject()
                        .put("section", key)
                        .put("firstComposeMs", t.firstComposeMs)
                        .put("heightPx", t.heightPx)
                        .put("compositions", t.compositions))
                }
            })
            .put("mainThreadStallsOver1s", JSONArray().apply {
                stalls.forEach { put(stallToJson(it)) }
            })
        extra.keys().forEach { root.put(it, extra.get(it)) }
        return root.toString(2)
    }
}
