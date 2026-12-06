package ai.antigem.ui.components.pet.pack

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Turns a pack's sprite sheets into what the phone draws, once (at import, and again only when the pet's size changes a
 * lot): every cell trimmed to the pixels it really has, pixel-identical cells stored once (across animations too),
 * smooth art scaled down to what this phone shows at this size (never up), and each animation's cells packed into a few
 * atlas pages (one texture upload, one draw call per frame). Repeated frames in a row merge into one longer frame, so
 * the pet wakes up only when the picture really changes.
 *
 * Measured on dsh-Go's packs (2026-12-03): whale 138.6 MB of decoded sheets → 98.7 MB trimmed and de-duplicated (its
 * 5× art moves in 1/5-pixel steps, so it can't shrink without loss); pink fish 103.5 MB → about 20 MB at the standard
 * size. Big packs are then loaded one animation at a time within a memory budget (PackAtlas).
 */

internal class BFrame(
    /** Atlas page, or -1 for an empty cell. */
    val page: Int,
    val sx: Int, val sy: Int, val sw: Int, val sh: Int,
    /** Where the trimmed cell's top-left sits on the canvas, art px. */
    val dx: Float, val dy: Float,
    /** Art px the cell covers. */
    val dw: Float, val dh: Float,
    val ms: Int,
    /** The first original frame index this frame stands for (frame events use it). */
    val orig: Int
)

internal class BAnim(val name: String, val pages: IntArray, val frames: Array<BFrame>, val loop: Boolean) {
    val totalMs: Long = frames.sumOf { it.ms.toLong() }
    /** One picture only: nothing to schedule. */
    val still: Boolean = frames.size <= 1
}

internal class BPage(val file: String, val w: Int, val h: Int) {
    val bytes: Long get() = w.toLong() * h * 4
}

/** A bake on disk: [u] baked px per art px (smooth art), the pages and every animation's frames. */
internal class BakedIndex(val u: Float, val pages: List<BPage>, val anims: Map<String, BAnim>, val dir: File, val cells: Int) {
    val bytes: Long = pages.sumOf { it.bytes }
    fun animBytes(name: String): Long = anims[name]?.pages?.sumOf { pages[it].bytes } ?: 0L

    companion object {
        fun read(dir: File): BakedIndex? = runCatching {
            val o = JSONObject(File(dir, "index.json").readText())
            if (o.optInt("v") != PackBaker.VERSION) return null
            val pj = o.getJSONArray("pages")
            val pages = (0 until pj.length()).map { i -> pj.getJSONObject(i).let { BPage(it.getString("f"), it.getInt("w"), it.getInt("h")) } }
            val aj = o.getJSONObject("anims")
            val anims = HashMap<String, BAnim>()
            for (name in aj.keys()) {
                val a = aj.getJSONObject(name)
                val pa = a.getJSONArray("p")
                val fa = a.getJSONArray("f")
                val frames = Array(fa.length()) { i ->
                    val f = fa.getJSONArray(i)
                    BFrame(
                        f.getInt(0), f.getInt(1), f.getInt(2), f.getInt(3), f.getInt(4),
                        f.getDouble(5).toFloat(), f.getDouble(6).toFloat(), f.getDouble(7).toFloat(), f.getDouble(8).toFloat(),
                        f.getInt(9), f.getInt(10)
                    )
                }
                anims[name] = BAnim(name, IntArray(pa.length()) { pa.getInt(it) }, frames, a.optBoolean("loop", true))
            }
            BakedIndex(o.getDouble("u").toFloat(), pages, anims, dir, o.optInt("cells"))
        }.getOrNull()
    }
}

internal object PackBaker {
    /** Bump when the baked files change shape: every pack is baked again on first use. */
    const val VERSION = 3
    private const val PAGE_MAX = 2048
    private const val PAD = 1
    const val THUMB_PX = 160

    /** Art px → px the phone draws for a pack at [bodyPx] (the contentBox height on screen). */
    fun drawScale(m: PackManifest, bodyPx: Float): Float = bodyPx * (m.ext.motion?.size ?: 1f) / m.contentBox.h

    /**
     * Baked px per art px for drawing at [k] px per art px: 1× pixel art stays 1 (drawn with whole pixels); other
     * art is kept no finer than drawn (rounded up to a step, so small size changes don't bake again), never finer
     * than the sheets.
     */
    fun bakeUnit(m: PackManifest, k: Float): Float {
        val sheet = sheetUnit(m)
        if (m.pixelArt && sheet <= 1.001f) return 1f
        val need = if (m.pixelArt) ceil(k) else ceil(k * 4f) / 4f
        return min(sheet, max(need, 0.25f))
    }

    /** The finest sheet px per art px over all animations. */
    fun sheetUnit(m: PackManifest): Float = m.animations.values.maxOf { max(it.frameW / it.box.w, it.frameH / it.box.h) }

    private class Ref(val page: Int, val x: Int, val y: Int, val w: Int, val h: Int)

    /** A cell waiting for a place on a page. */
    private class Pending(val key: String, val srcL: Int, val srcT: Int, val srcW: Int, val srcH: Int, val w: Int, val h: Int) {
        var page = 0
        var x = 0
        var y = 0
    }

    /**
     * Bakes [m] (its sheets in [src]) at [u] into [out] (emptied first). [progress] 0..1. Throws [PackError] for sheets
     * that are missing or too big; cells outside their sheet stay empty (a warning in the result).
     */
    fun bake(src: File, m: PackManifest, u: Float, out: File, progress: (Float) -> Unit = {}): Pair<BakedIndex, List<String>> {
        out.deleteRecursively()
        out.mkdirs()
        val warnings = ArrayList<String>()
        val pages = ArrayList<BPage>()
        val known = HashMap<String, Ref>()
        val animsOut = LinkedHashMap<String, BAnim>()
        val index = JSONObject().put("v", VERSION).put("u", u.toDouble())
        val animsJ = JSONObject()

        // decode each sheet once: animations sharing one (Codex pets: all of them) reuse it
        val order = m.animations.values.toList()
        val lastUse = HashMap<String, Int>()
        order.forEachIndexed { i, a -> lastUse[a.sheet] = i }
        val sheets = HashMap<String, Bitmap>()
        val reduced = HashMap<String, Pair<Int, Bitmap>>() // sheet → (halvings, bitmap)
        var buf = IntArray(0)
        var thumbDone = false
        val idleName = m.idle.name

        try {
            order.forEachIndexed { ai, a ->
                val sheet = sheets.getOrPut(a.sheet) { decodeSheet(File(src, a.sheet), a.sheet) }
                val sxr = a.frameW / a.box.w
                val syr = a.frameH / a.box.h
                val fx = min(1f, u / sxr)
                val fy = min(1f, u / syr)
                val exact = fx >= 0.999f && fy >= 0.999f
                // big reductions: halve the sheet first (a box filter), so the last bilinear step stays ≥ 0.5
                var halvings = 0
                while (min(fx, fy) * (1 shl halvings) < 0.5f) halvings++
                val drawFrom: Bitmap = if (halvings == 0) sheet else {
                    val r = reduced[a.sheet]
                    if (r != null && r.first == halvings) r.second else {
                        r?.second?.recycle()
                        var b = sheet
                        repeat(halvings) {
                            val nb = Bitmap.createScaledBitmap(b, max(1, b.width / 2), max(1, b.height / 2), true)
                            if (b !== sheet) b.recycle()
                            b = nb
                        }
                        reduced[a.sheet] = halvings to b
                        b
                    }
                }
                val div = (1 shl halvings).toFloat()

                // every distinct cell: trim, hash, place
                val cellKey = HashMap<Int, String>() // non-empty cells → their picture's key
                val cellBox = HashMap<Int, FloatArray>() // dx, dy, dw, dh in art px
                val pending = ArrayList<Pending>()
                val pendingByKey = HashMap<String, Pending>()
                for (cell in a.frames.map { it.cell }.distinct()) {
                    val cx = (cell % a.cols) * a.frameW
                    val cy = (cell / a.cols) * a.frameH
                    if (cx + a.frameW > sheet.width || cy + a.frameH > sheet.height) {
                        warnings += "${a.name}: cell $cell is outside ${a.sheet} (drawn empty)"
                        continue
                    }
                    val n = a.frameW * a.frameH
                    if (buf.size < n) buf = IntArray(n)
                    sheet.getPixels(buf, 0, a.frameW, cx, cy, a.frameW, a.frameH)
                    var l = a.frameW
                    var t = a.frameH
                    var r = -1
                    var b = -1
                    for (y in 0 until a.frameH) {
                        val row = y * a.frameW
                        for (x in 0 until a.frameW) {
                            if (buf[row + x] ushr 24 != 0) {
                                if (x < l) l = x
                                if (x > r) r = x
                                if (y < t) t = y
                                b = y
                            }
                        }
                    }
                    if (r < 0) continue
                    val tw = r - l + 1
                    val th = b - t + 1
                    // two independent 64-bit hashes of the trimmed pixels: equal pictures share one cell
                    var h1 = -0x340d631b7bdddcdbL
                    var h2 = 0x2545F4914F6CDD1DL
                    for (y in t..b) {
                        val row = y * a.frameW
                        for (x in l..r) {
                            val p = buf[row + x].toLong()
                            h1 = (h1 xor p) * 0x100000001b3L
                            h2 = (h2 + p) * -0x61c8864680b583ebL
                            h2 = h2 xor (h2 ushr 29)
                        }
                    }
                    val ow = max(1, (tw * fx).roundToInt())
                    val oh = max(1, (th * fy).roundToInt())
                    val key = "${tw}x$th:$h1:$h2:${ow}x$oh"
                    cellBox[cell] = floatArrayOf(a.box.x + l / sxr, a.box.y + t / syr, tw / sxr, th / syr)

                    if (!thumbDone && a.name == idleName && cell == a.frames[0].cell) {
                        thumbDone = true
                        writeThumb(sheet, Rect(cx + l, cy + t, cx + r + 1, cy + b + 1), m.pixelArt, File(out, "thumb.png"))
                    }
                    cellKey[cell] = key
                    if (key in known || key in pendingByKey) continue
                    Pending(key, cx + l, cy + t, tw, th, ow, oh).also {
                        pending += it
                        pendingByKey[key] = it
                    }
                }

                // shelf-pack this animation's new cells into its own pages (tallest first), at the page width that
                // leaves the least empty space (a half-filled last shelf on a 2048 px page wastes a lot)
                val firstPage = pages.size
                if (pending.isNotEmpty()) {
                    val sorted = pending.sortedByDescending { it.h }
                    val maxW = sorted.maxOf { it.w } + 2 * PAD
                    val avgW = sorted.sumOf { it.w + PAD }.toFloat() / sorted.size
                    val candidates = (1..sorted.size).map { c -> min(PAGE_MAX, max(maxW, (c * avgW).toInt() + 2 * PAD)) }.toSortedSet()
                    var bestW = PAGE_MAX
                    var bestArea = Long.MAX_VALUE
                    for (w in candidates) {
                        val area = shelfPack(sorted, w, firstPage, null, null)
                        if (area < bestArea) {
                            bestArea = area
                            bestW = w
                        }
                    }
                    val widths = ArrayList<Int>()
                    val heights = ArrayList<Int>()
                    shelfPack(sorted, bestW, firstPage, widths, heights)
                    val page = firstPage + widths.size - 1
                    val paint = Paint().apply { isFilterBitmap = !exact; isAntiAlias = false; isDither = false }
                    val srcRect = Rect()
                    val dstRect = Rect()
                    for (pi in 0..(page - firstPage)) {
                        val w = max(1, widths[pi])
                        val h = max(1, heights[pi])
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bmp)
                        for (p in sorted) {
                            if (p.page != firstPage + pi) continue
                            if (halvings == 0) srcRect.set(p.srcL, p.srcT, p.srcL + p.srcW, p.srcT + p.srcH)
                            else srcRect.set(
                                (p.srcL / div).toInt(), (p.srcT / div).toInt(),
                                ceil((p.srcL + p.srcW) / div).toInt().coerceAtMost(drawFrom.width),
                                ceil((p.srcT + p.srcH) / div).toInt().coerceAtMost(drawFrom.height)
                            )
                            dstRect.set(p.x, p.y, p.x + p.w, p.y + p.h)
                            canvas.drawBitmap(drawFrom, srcRect, dstRect, paint)
                        }
                        val name = "p${firstPage + pi}.png"
                        FileOutputStream(File(out, name)).use { s -> bmp.compress(Bitmap.CompressFormat.PNG, 100, s) }
                        bmp.recycle()
                        pages += BPage(name, w, h)
                    }
                    for (p in pending) known[p.key] = Ref(p.page, p.x, p.y, p.w, p.h)
                }

                // frames, with repeats in a row merged into one
                val frames = ArrayList<BFrame>()
                val usedPages = sortedSetOf<Int>()
                a.frames.forEachIndexed { fi, f ->
                    val ref = cellKey[f.cell]?.let { known[it] }
                    val box = cellBox[f.cell]
                    val bf = if (ref == null || box == null) BFrame(-1, 0, 0, 0, 0, 0f, 0f, 0f, 0f, f.ms, fi)
                    else BFrame(ref.page, ref.x, ref.y, ref.w, ref.h, box[0], box[1], box[2], box[3], f.ms, fi)
                    if (bf.page >= 0) usedPages += bf.page
                    val last = frames.lastOrNull()
                    if (last != null && sameCell(last, bf)) {
                        frames[frames.size - 1] = BFrame(last.page, last.sx, last.sy, last.sw, last.sh, last.dx, last.dy, last.dw, last.dh, last.ms + bf.ms, last.orig)
                    } else {
                        frames += bf
                    }
                }
                val bAnim = BAnim(a.name, usedPages.toIntArray(), frames.toTypedArray(), a.loop)
                animsOut[a.name] = bAnim
                animsJ.put(a.name, JSONObject().apply {
                    put("p", JSONArray(bAnim.pages.toList()))
                    put("loop", a.loop)
                    put("f", JSONArray().apply {
                        for (f in frames) put(JSONArray().put(f.page).put(f.sx).put(f.sy).put(f.sw).put(f.sh)
                            .put(f.dx.toDouble()).put(f.dy.toDouble()).put(f.dw.toDouble()).put(f.dh.toDouble()).put(f.ms).put(f.orig))
                    })
                })

                // done with this sheet once no later animation uses it
                if (lastUse[a.sheet] == ai) {
                    sheets.remove(a.sheet)?.recycle()
                    reduced.remove(a.sheet)?.second?.recycle()
                }
                progress((ai + 1f) / order.size)
            }
        } finally {
            sheets.values.forEach { it.recycle() }
            reduced.values.forEach { it.second.recycle() }
        }

        index.put("pages", JSONArray().apply { pages.forEach { put(JSONObject().put("f", it.file).put("w", it.w).put("h", it.h)) } })
        index.put("anims", animsJ)
        index.put("cells", known.size)
        File(out, "index.json").writeText(index.toString())
        return BakedIndex(u, pages, animsOut, out, known.size) to warnings
    }

    /**
     * Places [sorted] (tallest first) on shelves of pages [pageW] wide (≤ [PAGE_MAX] tall), numbered from [firstPage];
     * fills [widths] / [heights] per page when given. Returns the total page area.
     */
    private fun shelfPack(sorted: List<Pending>, pageW: Int, firstPage: Int, widths: MutableList<Int>?, heights: MutableList<Int>?): Long {
        var page = firstPage
        var x = PAD
        var y = PAD
        var shelf = 0
        var usedW = 0
        var area = 0L
        fun close() {
            val h = y + shelf + PAD
            area += usedW.toLong() * h
            widths?.add(usedW)
            heights?.add(h)
        }
        for (p in sorted) {
            if (x + p.w + PAD > pageW && x > PAD) { // next shelf
                x = PAD
                y += shelf + PAD
                shelf = 0
            }
            if (y + p.h + PAD > PAGE_MAX && y > PAD) { // next page
                close()
                page++
                x = PAD
                y = PAD
                shelf = 0
                usedW = 0
            }
            p.page = page
            p.x = x
            p.y = y
            x += p.w + PAD
            shelf = max(shelf, p.h)
            usedW = max(usedW, x)
        }
        close()
        return area
    }

    private fun sameCell(a: BFrame, b: BFrame) = a.page == b.page && a.sx == b.sx && a.sy == b.sy && a.sw == b.sw && a.sh == b.sh && a.dx == b.dx && a.dy == b.dy

    /** Decodes a sheet after checking its size from the header alone. */
    fun decodeSheet(f: File, name: String): Bitmap {
        if (!f.isFile) throw PackError("sheet-missing", name)
        if (f.length() > PackLimits.SHEET_BYTES) throw PackError("sheet-size", "$name is over 12 MB")
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) throw PackError("png-invalid", "$name is not a picture the phone can open")
        if (o.outWidth > PackLimits.SHEET_SIDE || o.outHeight > PackLimits.SHEET_SIDE) throw PackError("sheet-size", "$name is over 4096 px on a side")
        if (o.outWidth.toLong() * o.outHeight * 4 > PackLimits.SHEET_DECODED) throw PackError("sheet-size", "$name is too big decoded")
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
            inMutable = false
        }
        return BitmapFactory.decodeFile(f.path, opts) ?: throw PackError("png-invalid", "$name could not be decoded")
    }

    private fun writeThumb(sheet: Bitmap, r: Rect, pixelArt: Boolean, to: File) {
        val s = min(THUMB_PX.toFloat() / r.width(), THUMB_PX.toFloat() / r.height())
        val k = if (pixelArt && s >= 1f) kotlin.math.floor(s) else s
        val w = max(1, (r.width() * k).roundToInt())
        val h = max(1, (r.height() * k).roundToInt())
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawBitmap(sheet, r, Rect(0, 0, w, h), Paint().apply { isFilterBitmap = !pixelArt || s < 1f })
        FileOutputStream(to).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }
}
