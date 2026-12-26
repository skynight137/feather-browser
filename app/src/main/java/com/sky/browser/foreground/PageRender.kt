package com.sky.browser.foreground

import androidx.core.graphics.withTranslation
import androidx.core.graphics.get
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.webkit.WebView
import androidx.core.graphics.createBitmap
import java.util.concurrent.ConcurrentHashMap

/**
 * Offscreen page render for Keep run Foreground (its own feature,
 * independent of MCP); the MCP screenshot tool reuses it when on.
 *
 * A hardware-accelerated WebView with no window (app backgrounded)
 * composites nothing into a software canvas, so a one-shot draw() of a
 * static, already-loaded page yields a blank white bitmap. Keeping the
 * WebView on a software layer and redrawing it periodically (the
 * Keep-run-Foreground loop) means the display list is replayed into the
 * canvas every cycle, static pages included; the screenshot tool then
 * returns that same fresh render instead of drawing cold.
 *
 * All functions here must run on the main thread.
 */
object PageRender {

    /** True while render() restores scroll; scroll listener must not poke (feedback loop). */
    @Volatile var suppressScrollPoke: Boolean = false
        private set

    /** Latest non-blank render per tab, from the periodic loop. */
    private class Cached(val bitmap: Bitmap, val atMs: Long)
    private val cache = ConcurrentHashMap<String, Cached>()

    // Max age must exceed the render heartbeat (15s) or screenshot
    // almost always finds the cache expired and cold-draws blank.
    fun cached(tabId: String, maxAgeMs: Long = 20_000): Bitmap? {
        val entry = cache[tabId] ?: return null
        if (System.currentTimeMillis() - entry.atMs > maxAgeMs) return null
        if (entry.bitmap.isRecycled) return null
        return entry.bitmap
    }

    fun clearCache() {
        cache.values.forEach { runCatching { if (!it.bitmap.isRecycled) it.bitmap.recycle() } }
        cache.clear()
    }

    /** True when sampled pixels are (near-)uniform white/transparent. */
    fun isBlank(bitmap: Bitmap): Boolean {
        val stepX = (bitmap.width / 16).coerceAtLeast(1)
        val stepY = (bitmap.height / 16).coerceAtLeast(1)
        var x = stepX / 2
        while (x < bitmap.width) {
            var y = stepY / 2
            while (y < bitmap.height) {
                val px = bitmap[x, y]
                if (Color.alpha(px) > 8) {
                    if (Color.red(px) < 248 || Color.green(px) < 248 || Color.blue(px) < 248) {
                        return false
                    }
                }
                y += stepY
            }
            x += stepX
        }
        return true
    }

    /**
     * Render [webView] offscreen at display size, downscaled to
     * [maxWidth]. Forces a software layer (left in place while
     * Keep-run-Foreground is on so the next cycle redraws cheaply),
     * measures/layouts when the tab never got a window layout pass,
     * draws, and falls back to capturePicture when the draw is blank.
     * Returns null when nothing non-blank could be produced.
     * Non-blank results are cached under [tabId] when given.
     */
    fun render(webView: WebView, tabId: String? = null, maxWidth: Int = 720): Bitmap? {
        return runCatching {
            runCatching { webView.onResume() }
            runCatching { webView.resumeTimers() }
            if (webView.layerType != View.LAYER_TYPE_SOFTWARE) {
                webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            }
            var width = webView.width
            var height = webView.height
            if (width <= 0 || height <= 0) {
                val metrics = webView.resources.displayMetrics
                width = metrics.widthPixels.coerceAtLeast(1)
                height = metrics.heightPixels.coerceAtLeast(1)
            }
            if (width <= 0 || height <= 0 || width > 8192 || height > 8192) return null
            // Force a layout pass even when sized: an attached but
            // backgrounded WebView gets no vsync/window traversal, so
            // invalidate() alone never regenerates the display list on
            // a real GPU device (emulator software rendering hides
            // this). measure/layout + invalidate makes Chromium replay.
            // Preserve scroll: layout() can reset scroll to top, which
            // froze the notification preview at page top after the
            // user scrolled (Xi bug).
            val scrollX = webView.scrollX
            val scrollY = webView.scrollY
            webView.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            webView.layout(0, 0, width, height)
            if (webView.scrollX != scrollX || webView.scrollY != scrollY) {
                suppressScrollPoke = true
                try { webView.scrollTo(scrollX, scrollY) } finally { suppressScrollPoke = false }
            }
            webView.invalidate()
            val scale = minOf(1f, maxWidth.toFloat() / width)
            val bitmap = createBitmap(
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            canvas.scale(scale, scale)
            webView.draw(canvas)
            if (isBlank(bitmap)) {
                @Suppress("DEPRECATION")
                val picture = runCatching { webView.capturePicture() }.getOrNull()
                if (picture != null && picture.width > 0 && picture.height > 0) {
                    // capturePicture is the whole page; offset by the
                    // current scroll so a scrolled page previews the
                    // scrolled viewport, not the top.
                    canvas.drawColor(Color.WHITE)
                    canvas.withTranslation(-scrollX.toFloat(), -scrollY.toFloat()) {
                        picture.draw(canvas)
                    }
                }
            }
            if (isBlank(bitmap)) {
                bitmap.recycle()
                return null
            }
            if (tabId != null) {
                cache.put(tabId, Cached(bitmap, System.currentTimeMillis()))
                    ?.bitmap?.let { old -> if (old !== bitmap && !old.isRecycled) old.recycle() }
            }
            bitmap
        }.getOrNull()
    }
}
