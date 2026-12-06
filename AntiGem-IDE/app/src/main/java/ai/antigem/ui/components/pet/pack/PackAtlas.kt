package ai.antigem.ui.components.pet.pack

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.util.concurrent.Executors

/*
 * The baked atlas pages in memory, shared by every picture pet on screen (in the app and over other apps).
 *
 * - Small packs (all pages ≤ [ALL_RESIDENT]) are decoded whole and kept: no decode while it plays.
 * - Bigger ones keep their idle pages for good and the rest in an LRU within [BUDGET]; the player asks for the
 *   animation it is about to need (an agent started: thinking / working) so the switch is instant. Until a page is
 *   ready the previous picture stays.
 * - Android 8+: pages are HARDWARE bitmaps (pixels in graphics memory, uploaded once, not on the app's heap). A canvas
 *   that turns out to be software-drawn switches every page back to normal bitmaps.
 * One background thread decodes; callers are told on the main thread.
 */
internal object PackAtlas {
    private const val TAG = "PackAtlas"
    const val BUDGET = 12L * 1024 * 1024
    const val ALL_RESIDENT = 6L * 1024 * 1024

    /** [lastUsed]: when it was last drawn (uptime ms); pages drawn just now are never dropped (no decode loops). */
    private class Entry(val bitmap: ImageBitmap, val bytes: Long, var pinned: Boolean, var lastUsed: Long)

    /** A page drawn within this long stays even over the budget (the animation on screen needs all its pages). */
    private const val IN_USE_MS = 2500L

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "pet-atlas").apply { priority = Thread.NORM_PRIORITY - 1 } }

    // main thread only
    private val cache = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private val loading = HashMap<String, MutableList<() -> Unit>>()
    private var used = 0L

    /** Set when a picture pet was drawn on a canvas without hardware acceleration: HARDWARE pages can't be drawn there. */
    @Volatile var softwareOnly = Build.VERSION.SDK_INT < 26
        private set

    private fun key(idx: BakedIndex, page: Int) = idx.dir.path + "#" + page

    /** The page if decoded (main thread); null otherwise (ask with [request]). */
    fun page(idx: BakedIndex, page: Int): ImageBitmap? = cache[key(idx, page)]?.let { e ->
        e.lastUsed = android.os.SystemClock.uptimeMillis()
        e.bitmap
    }

    /** True when every page of [anim] is decoded. */
    fun ready(idx: BakedIndex, anim: BAnim): Boolean = anim.pages.all { cache.containsKey(key(idx, it)) }

    /** Decodes [anim]'s pages in the background (unless there); [onReady] on the main thread once each arrives. */
    fun request(idx: BakedIndex, anim: BAnim, pinned: Boolean = false, onReady: () -> Unit) {
        for (p in anim.pages) request(idx, p, pinned, onReady)
    }

    fun request(idx: BakedIndex, page: Int, pinned: Boolean, onReady: () -> Unit) {
        val k = key(idx, page)
        cache[k]?.let { e ->
            if (pinned && !e.pinned) e.pinned = true
            return
        }
        loading[k]?.let { it += onReady; return }
        val pg = idx.pages.getOrNull(page) ?: return
        loading[k] = mutableListOf(onReady)
        val file = File(idx.dir, pg.file)
        val bytes = pg.bytes
        val hw = !softwareOnly
        worker.execute {
            val bmp = runCatching { decode(file, hw) }.onFailure { Log.w(TAG, "page ${file.name}: ${it.message}") }.getOrNull()
            main.post {
                val waiting = loading.remove(k).orEmpty()
                if (bmp == null) return@post
                cache.remove(k)?.let { used -= it.bytes }
                cache[k] = Entry(bmp.asImageBitmap(), bytes, pinned, android.os.SystemClock.uptimeMillis())
                used += bytes
                trim()
                waiting.forEach { it() }
            }
        }
    }

    /** Everything of a small pack stays; of a big one, its idle animation's pages. */
    fun warm(idx: BakedIndex, idle: BAnim?, onReady: () -> Unit) {
        if (idx.bytes <= ALL_RESIDENT) {
            for (p in idx.pages.indices) request(idx, p, pinned = true, onReady)
        } else if (idle != null) {
            request(idx, idle, pinned = true, onReady)
        }
    }

    private fun decode(f: File, hw: Boolean): Bitmap? {
        val o = BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = if (hw && Build.VERSION.SDK_INT >= 26) Bitmap.Config.HARDWARE else Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(f.path, o)
    }

    /**
     * Unpinned pages go, least recently drawn first, until they fit [BUDGET] (pinned pages, the idle ones, don't
     * count). A page drawn in the last [IN_USE_MS] stays even over the budget: dropping it would only decode it again.
     */
    private fun trim() {
        var free = 0L
        for (e in cache.values) if (!e.pinned) free += e.bytes
        if (free <= BUDGET) return
        val now = android.os.SystemClock.uptimeMillis()
        val it = cache.entries.iterator()
        while (free > BUDGET && it.hasNext()) {
            val e = it.next().value
            if (e.pinned || now - e.lastUsed < IN_USE_MS) continue
            used -= e.bytes
            free -= e.bytes
            it.remove()
        }
    }

    /** A bake was replaced or a pack removed: its pages go. */
    fun forget(dir: File) {
        val prefix = dir.path + "#"
        val it = cache.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key.startsWith(prefix)) {
                used -= e.value.bytes
                it.remove()
            }
        }
        loading.keys.removeAll { it.startsWith(prefix) }
    }

    /** Low on memory: only the pinned pages stay. */
    fun trimToPinned() {
        val it = cache.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (!e.value.pinned) {
                used -= e.value.bytes
                it.remove()
            }
        }
    }

    /** No picture pet on screen any more: unpin everything (the LRU may drop it). */
    fun unpinAll() {
        cache.values.forEach { it.pinned = false }
        trim()
    }

    /** A software canvas can't draw HARDWARE bitmaps: switch for good and decode again. */
    fun onSoftwareCanvas() {
        if (softwareOnly) return
        softwareOnly = true
        cache.clear()
        used = 0
    }

    val usedBytes: Long get() = used
}
