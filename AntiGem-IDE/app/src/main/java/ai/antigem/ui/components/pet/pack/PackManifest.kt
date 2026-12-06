package ai.antigem.ui.components.pet.pack

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

/*
 * A picture pet ("pet pack"): one pack.json plus PNG/WebP sprite sheets. The format is dsh-Go's schema 1 (so their packs
 * import unchanged and ours open there), plus one optional "antigem" block with what only AntiGem uses (moves for the
 * menu and the tricks, speech lines, colour looks, frame events, body motion). Unknown keys are kept and ignored.
 * docs/pets/pack-format.md is the author guide.
 */

/** A problem that stops an import; [code] is stable (shown with [detail] to the user and to models). */
internal class PackError(val code: String, val detail: String = "") : Exception(if (detail.isEmpty()) code else "$code: $detail")

/** Limits on everything a pack may bring (zip bombs, giant pictures, huge JSON). */
internal object PackLimits {
    const val ZIP_BYTES = 64L * 1024 * 1024
    const val EXPANDED_BYTES = 96L * 1024 * 1024
    const val ENTRIES = 512
    const val JSON_BYTES = 512 * 1024
    const val SHEETS = 96
    const val SHEET_BYTES = 12L * 1024 * 1024
    const val SHEET_SIDE = 4096
    /** One decoded sheet (w × h × 4). */
    const val SHEET_DECODED = 24L * 1024 * 1024
    const val NAME_CHARS = 120
    const val FRAMES = 4096
    const val ANIMS = 256
}

/** A box in art pixels. */
internal data class PBox(val x: Float, val y: Float, val w: Float, val h: Float) {
    val right get() = x + w
    val bottom get() = y + h
    fun union(o: PBox): PBox {
        val l = min(x, o.x)
        val t = min(y, o.y)
        return PBox(l, t, max(right, o.right) - l, max(bottom, o.bottom) - t)
    }
    fun toJson(): JSONObject = JSONObject().put("x", num(x)).put("y", num(y)).put("w", num(w)).put("h", num(h))

    companion object {
        fun parse(o: JSONObject?, what: String, positive: Boolean = true): PBox {
            if (o == null) throw PackError("pack-schema", what)
            val b = PBox(o.reqF("x", what), o.reqF("y", what), o.reqF("w", what), o.reqF("h", what))
            if (positive && (b.w <= 0f || b.h <= 0f)) throw PackError("pack-schema", "$what: w and h must be > 0")
            return b
        }

        fun opt(o: JSONObject?): PBox? = o?.let { runCatching { parse(it, "box") }.getOrNull() }
    }
}

/** A number for JSON: whole numbers as Int (pack.json stays integer where it was). */
internal fun num(v: Float): Number = if (v == v.toInt().toFloat()) v.toInt() else v.toDouble()

internal class PFrame(val cell: Int, val ms: Int)

internal class PAnim(
    val name: String,
    val sheet: String,
    val frameW: Int,
    val frameH: Int,
    val cols: Int,
    /** Where a cell sits on the canvas (art px); a cell is frameW × frameH sheet px drawn into it. */
    val box: PBox,
    val frames: List<PFrame>,
    val loop: Boolean
) {
    val totalMs: Long = frames.sumOf { it.ms.toLong() }
    val usedCells: Int get() = frames.maxOf { it.cell } + 1
    val rows: Int get() = (usedCells + cols - 1) / cols
}

internal class PTier(val min: Int, val anim: String)
internal class PIdleItem(val anim: String, val ms: Long, val weight: Int)
internal class PBonus(val anims: List<String>, val chance: Float)

internal class PHitBoxes(
    val default: PBox?,
    val wide: PBox?,
    val sleeping: PBox?,
    val byAnim: Map<String, PBox>,
    val wideAnims: Set<String>,
    val sleepingAnims: Set<String>
)

/** Body motion AntiGem adds on top of the pictures (the code-drawn pets' bob, squash, tilt...); 0 = off. */
internal class PackMotion(
    val bob: Float,
    val breathe: Float,
    val squash: Float,
    val tilt: Float,
    val spin: Boolean,
    val shadow: Float,
    /** Body height multiplier (the pack's contentBox drawn this much bigger). */
    val size: Float
)

/** Something that happens when an animation reaches a frame: an effect, a haptic tick, a line. */
internal class PackEvent(val frame: Int, val fx: String?, val count: Int, val haptic: String?, val say: String?)

/** A colour look made from the pack's own pictures (applied by a colour filter while drawing: no extra memory). */
internal class PackLookDef(val name: String, val hue: Float, val sat: Float, val bright: Float, val contrast: Float)

/** The "antigem" block. Everything optional. */
internal class PackExt(
    val emoji: String,
    val tag: String,
    val about: String,
    val treat: String,
    val specialName: String,
    val specialEmoji: String,
    val specialAnim: String?,
    val specialLine: String,
    /** AntiGem's own moves and moods → animations: dance, special, eat, wave, hop, spin, yawn, look, love, happy, surprised, dizzy, angry. */
    val moves: Map<String, List<String>>,
    /** null: worked out from the pictures (a single picture gets bob, breathing and a shadow). */
    val motion: PackMotion?,
    val events: Map<String, List<PackEvent>>,
    val lines: Map<String, List<String>>,
    val looks: List<PackLookDef>
) {
    companion object {
        val EMPTY = PackExt("🐾", "", "", "🍪", "", "✨", null, "", emptyMap(), null, emptyMap(), emptyMap(), emptyList())
    }
}

internal class PackManifest(
    val id: String,
    val name: String,
    val author: String,
    val license: String,
    val source: String,
    val pixelArt: Boolean,
    val scale: Int,
    val canvasW: Float,
    val canvasH: Float,
    val anchorX: Float,
    val baseline: Float,
    val contentBox: PBox,
    val animations: Map<String, PAnim>,
    val states: Map<String, List<String>>,
    val tiers: Map<String, List<PTier>>,
    val minDisplay: Map<String, Long>,
    val autoReturn: Map<String, Long>,
    val playMs: Map<String, Long>,
    val wakeMs: Long?,
    val reactions: Map<String, List<String>>,
    val roamAnim: String?,
    /** Which way the art faces: "left", "right" or "front" (never mirrored). */
    val roamFaces: String,
    val sleepAfterMs: Long?,
    val hitBoxes: PHitBoxes?,
    val idlePool: List<PIdleItem>,
    val bonus: Map<String, PBonus>,
    val ext: PackExt,
    /** Things that were left out (bad references...): the pack still works. */
    val warnings: List<String>
) {
    fun anim(name: String?): PAnim? = name?.let { animations[it] }

    /** The first animation of [state] that exists, or null. */
    fun primary(state: String): PAnim? = states[state]?.firstNotNullOfOrNull { animations[it] }

    /** The animation for [state] at busy [tier] (largest `min` ≤ tier), else its primary. */
    fun forTier(state: String, tier: Int): PAnim? {
        tiers[state]?.firstOrNull { it.min <= tier }?.let { t -> animations[t.anim]?.let { return it } }
        return primary(state)
    }

    fun reaction(kind: String): List<PAnim> = reactions[kind].orEmpty().mapNotNull { animations[it] }
    fun move(kind: String): List<PAnim> = ext.moves[kind].orEmpty().mapNotNull { animations[it] }

    val idle: PAnim get() = primary(PackStates.IDLE) ?: animations.values.first()

    /** How long one play of [a] lasts when it is a reaction or a one-off clip. */
    fun playMsOf(a: PAnim): Long = playMs[a.name] ?: if (a.loop) max(a.totalMs, 1200L) else a.totalMs

    fun minDisplayOf(state: String): Long = minDisplay[state] ?: PackStates.DEFAULT_MIN_DISPLAY[state] ?: 0L
    fun autoReturnOf(state: String): Long? = autoReturn[state] ?: PackStates.DEFAULT_AUTO_RETURN[state]

    /** The body box touches count on while [a] shows (dsh-Go's lookup: byAnim → sleeping → wide → default → contentBox). */
    fun hitBoxFor(a: PAnim?): PBox {
        val h = hitBoxes ?: return contentBox
        if (a != null) {
            h.byAnim[a.name]?.let { return it }
            if (a.name in h.sleepingAnims) h.sleeping?.let { return it }
            if (a.name in h.wideAnims) h.wide?.let { return it }
        }
        return h.default ?: contentBox
    }

    /** Every frame of every animation, and how many distinct cells. */
    val frameCount: Int get() = animations.values.sumOf { it.frames.size }
}

/** dsh-Go's state names, priorities and default timings (docs/pets/README.en.md §3, §5). */
internal object PackStates {
    const val IDLE = "idle"
    const val THINKING = "thinking"
    const val WORKING = "working"
    const val JUGGLING = "juggling"
    const val SWEEPING = "sweeping"
    const val NOTIFICATION = "notification"
    const val ATTENTION = "attention"
    const val ERROR = "error"
    const val CARRYING = "carrying"
    const val SLEEPING = "sleeping"
    const val WAKING = "waking"
    const val ROAM = "roam"

    val ALL = listOf(IDLE, THINKING, WORKING, JUGGLING, SWEEPING, NOTIFICATION, ATTENTION, ERROR, CARRYING, SLEEPING, WAKING)
    val REACTIONS = listOf("tapLeft", "tapRight", "tickle", "annoyed", "drag")
    val MOVES = listOf("dance", "special", "eat", "wave", "hop", "spin", "yawn", "look", "love", "happy", "surprised", "dizzy", "angry")
    val LINES = listOf("hello", "name", "tap", "work", "done", "waiting", "error", "wake", "grab", "fling", "ouch", "dizzy", "angry", "dance", "eat", "special", "nap", "bye")

    fun priority(s: String): Int = when (s) {
        ERROR -> 8
        NOTIFICATION -> 7
        SWEEPING -> 6
        ATTENTION -> 5
        CARRYING, JUGGLING -> 4
        WORKING -> 3
        THINKING -> 2
        IDLE, WAKING -> 1
        else -> 0
    }

    fun isOneOff(s: String) = s == ATTENTION || s == ERROR || s == WAKING

    val DEFAULT_MIN_DISPLAY = mapOf(
        ATTENTION to 5200L, ERROR to 4800L, SWEEPING to 5600L, NOTIFICATION to 3200L, CARRYING to 3200L, WORKING to 1000L, THINKING to 1000L
    )
    val DEFAULT_AUTO_RETURN = mapOf(ATTENTION to 5200L, ERROR to 4800L, SWEEPING to 300_000L, CARRYING to 3200L)

    /** A state with no animation of its own borrows the first of these that the pack has (dsh-Go: always idle). */
    val FALLBACK = mapOf(
        THINKING to listOf(WORKING),
        WORKING to listOf(THINKING),
        JUGGLING to listOf(WORKING, THINKING),
        SWEEPING to listOf(WORKING, THINKING),
        CARRYING to listOf(WORKING, THINKING),
        NOTIFICATION to listOf(ATTENTION),
        ATTENTION to emptyList(),
        ERROR to emptyList(),
        SLEEPING to emptyList(),
        WAKING to emptyList()
    )
}

// ---------------------------------------------------------------------------------------------- parsing

private fun JSONObject.reqF(key: String, what: String): Float {
    if (!has(key)) throw PackError("pack-schema", "$what.$key")
    val v = optDouble(key, Double.NaN)
    if (v.isNaN() || v.isInfinite()) throw PackError("pack-schema", "$what.$key")
    return v.toFloat()
}

private fun JSONObject.reqInt(key: String, what: String, lo: Int, hi: Int): Int {
    if (!has(key)) throw PackError("pack-schema", "$what.$key")
    val v = optDouble(key, Double.NaN)
    if (v.isNaN() || v != Math.floor(v) || v < lo || v > hi) throw PackError("pack-schema", "$what.$key must be a whole number $lo–$hi")
    return v.toInt()
}

private fun JSONObject.str(key: String, maxLen: Int = 400): String = optString(key, "").let { if (it == "null") "" else it }.trim().take(maxLen)

/** A string or an array of strings. */
private fun names(v: Any?): List<String> = when (v) {
    is String -> listOf(v).filter { it.isNotBlank() }
    is JSONArray -> (0 until v.length()).mapNotNull { v.optString(it, "").takeIf { s -> s.isNotBlank() } }
    else -> emptyList()
}

/** A safe flat file name for a sheet (no folders, no dot files). */
internal fun safeSheetName(n: String): Boolean =
    n.isNotEmpty() && n.length <= PackLimits.NAME_CHARS && !n.startsWith(".") && '/' !in n && '\\' !in n && '\u0000' !in n &&
        ':' !in n && (n.lowercase().endsWith(".png") || n.lowercase().endsWith(".webp"))

internal object PackParser {

    fun parse(text: String): PackManifest {
        if (text.length > PackLimits.JSON_BYTES) throw PackError("pack-size", "pack.json is over 512 KB")
        val o = try {
            JSONObject(text.removePrefix("﻿"))
        } catch (e: Exception) {
            throw PackError("json-invalid", e.message ?: "")
        }
        return parse(o)
    }

    fun parse(o: JSONObject): PackManifest {
        val warnings = ArrayList<String>()
        if (o.optInt("schema", -1) != 1) throw PackError("pack-schema", "schema must be 1")
        val id = o.str("id", 200)
        if (id.isEmpty()) throw PackError("pack-schema", "id")
        val canvas = o.optJSONObject("canvas") ?: throw PackError("pack-schema", "canvas")
        val cw = canvas.reqF("w", "canvas")
        val ch = canvas.reqF("h", "canvas")
        if (cw <= 0f || ch <= 0f || cw > 65536f || ch > 65536f) throw PackError("pack-schema", "canvas")
        val anchor = o.optJSONObject("anchor")
        val anchorX = anchor?.optDouble("x", cw / 2.0)?.toFloat() ?: (cw / 2f)
        val baseline = anchor?.optDouble("baseline", ch.toDouble())?.toFloat() ?: ch
        val contentBox = PBox.parse(o.optJSONObject("contentBox"), "contentBox")
        val scale = o.optDouble("scale", 1.0).let { if (it.isNaN() || it < 1.0 || it > 4096.0) 1 else it.toInt() }

        // animations
        val animsJ = o.optJSONObject("animations") ?: throw PackError("pack-schema", "animations")
        if (animsJ.length() == 0) throw PackError("pack-schema", "animations is empty")
        if (animsJ.length() > PackLimits.ANIMS) throw PackError("pack-size", "more than ${PackLimits.ANIMS} animations")
        val anims = LinkedHashMap<String, PAnim>()
        var frameTotal = 0
        val sheets = HashSet<String>()
        for (name in animsJ.keys()) {
            val a = animsJ.optJSONObject(name) ?: throw PackError("pack-schema", "animations.$name")
            val what = "animations.$name"
            val sheet = a.optString("sheet", "")
            if (!safeSheetName(sheet)) throw PackError("sheet-name", "$what.sheet \"$sheet\"")
            sheets += sheet
            val frameW = a.reqInt("frameW", what, 1, PackLimits.SHEET_SIDE)
            val frameH = a.reqInt("frameH", what, 1, PackLimits.SHEET_SIDE)
            val cols = a.reqInt("cols", what, 1, PackLimits.SHEET_SIDE)
            val box = PBox.parse(a.optJSONObject("box"), "$what.box")
            val fj = a.optJSONArray("frames") ?: throw PackError("pack-schema", "frames of $name")
            if (fj.length() == 0) throw PackError("pack-schema", "frames of $name")
            val frames = ArrayList<PFrame>(fj.length())
            for (i in 0 until fj.length()) {
                val f = fj.optJSONObject(i) ?: throw PackError("pack-schema", "frames of $name")
                frames += PFrame(f.reqInt("i", "$what.frames[$i]", 0, 1_000_000), f.reqInt("ms", "$what.frames[$i]", 1, 3_600_000))
            }
            frameTotal += frames.size
            if (frameTotal > PackLimits.FRAMES) throw PackError("pack-size", "more than ${PackLimits.FRAMES} frames")
            anims[name] = PAnim(name, sheet, frameW, frameH, cols, box, frames, a.optBoolean("loop", true))
        }
        if (sheets.size > PackLimits.SHEETS) throw PackError("sheet-count", "more than ${PackLimits.SHEETS} sheets")
        fun known(n: String, where: String): Boolean {
            if (n in anims) return true
            warnings += "$where: no animation \"$n\" (left out)"
            return false
        }

        // states
        val statesJ = o.optJSONObject("states") ?: throw PackError("pack-schema", "states")
        val states = LinkedHashMap<String, List<String>>()
        for (k in statesJ.keys()) {
            val list = names(statesJ.opt(k)).filter { known(it, "states.$k") }
            if (list.isNotEmpty()) states[k] = list
        }
        if (states[PackStates.IDLE].isNullOrEmpty()) throw PackError("pack-schema", "states.idle must name an animation")

        val tiers = HashMap<String, List<PTier>>()
        o.optJSONObject("tiers")?.let { tj ->
            for (k in tj.keys()) {
                val arr = tj.optJSONArray(k) ?: continue
                val list = (0 until arr.length()).mapNotNull { i ->
                    val t = arr.optJSONObject(i) ?: return@mapNotNull null
                    val an = t.optString("anim", "")
                    if (!known(an, "tiers.$k")) null else PTier(t.optInt("min", 1).coerceAtLeast(1), an)
                }.sortedByDescending { it.min }
                if (list.isNotEmpty()) tiers[k] = list
            }
        }

        val timings = o.optJSONObject("timings")
        fun msMap(key: String): Map<String, Long> {
            val m = HashMap<String, Long>()
            timings?.optJSONObject(key)?.let { j -> for (k in j.keys()) j.optLong(k, -1).takeIf { it in 1..3_600_000 }?.let { m[k] = it } }
            return m
        }
        val wakeMs = timings?.optLong("wakeMs", -1)?.takeIf { it in 1..60_000 }

        // reactions: a name or a list; numbered keys (tickle2, tickle3) join their base when it exists
        val reactions = LinkedHashMap<String, MutableList<String>>()
        o.optJSONObject("reactions")?.let { rj ->
            val keys = rj.keys().asSequence().toList()
            for (k in keys) {
                val base = k.trimEnd { it.isDigit() }
                val target = if (base != k && base.isNotEmpty() && base in keys) base else k
                for (n in names(rj.opt(k))) if (known(n, "reactions.$k")) reactions.getOrPut(target) { ArrayList() } += n
            }
        }

        val roam = o.optJSONObject("roam")
        val roamAnim = roam?.optString("anim", "")?.takeIf { it.isNotBlank() && known(it, "roam.anim") }
            ?: states[PackStates.ROAM]?.firstOrNull()
        val faces = roam?.optString("faces", "")?.lowercase()?.takeIf { it in setOf("left", "right", "front") }
            ?: if (roam?.has("flip") == true && !roam.optBoolean("flip", true)) "front" else "left"

        val hitBoxes = o.optJSONObject("hitBoxes")?.let { h ->
            val by = HashMap<String, PBox>()
            h.optJSONObject("byAnim")?.let { b -> for (k in b.keys()) PBox.opt(b.optJSONObject(k))?.let { by[k] = it } }
            PHitBoxes(
                PBox.opt(h.optJSONObject("default")), PBox.opt(h.optJSONObject("wide")), PBox.opt(h.optJSONObject("sleeping")), by,
                names(h.opt("wideAnims")).toSet(), names(h.opt("sleepingAnims")).toSet()
            )
        }

        val idlePool = ArrayList<PIdleItem>()
        o.optJSONObject("idlePool")?.optJSONArray("anims")?.let { arr ->
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val an = it.optString("anim", "")
                if (!known(an, "idlePool")) continue
                val a = anims.getValue(an)
                idlePool += PIdleItem(an, it.optLong("ms", a.totalMs).coerceIn(100, 120_000), it.optInt("weight", 1).coerceIn(1, 1000))
            }
        }
        if (idlePool.isEmpty()) {
            // dsh-Go: without a pool, the idle state's other animations are the idle extras
            states[PackStates.IDLE].orEmpty().drop(1).forEach { n -> anims[n]?.let { idlePool += PIdleItem(n, max(it.totalMs, 1500L), 1) } }
        }

        val bonus = HashMap<String, PBonus>()
        o.optJSONObject("bonus")?.let { bj ->
            for (k in bj.keys()) {
                val b = bj.optJSONObject(k) ?: continue
                val list = names(b.opt("anims")).filter { known(it, "bonus.$k") }
                val chance = b.optDouble("chance", 0.0).toFloat().coerceIn(0f, 1f)
                if (list.isNotEmpty() && chance > 0f) bonus[k] = PBonus(list, chance)
            }
        }

        return PackManifest(
            id = id,
            name = o.str("name", 80).ifEmpty { id },
            author = o.str("author", 256),
            license = o.str("license", 256),
            source = o.str("source", 2048),
            pixelArt = o.optBoolean("pixelArt", true),
            scale = scale,
            canvasW = cw,
            canvasH = ch,
            anchorX = anchorX,
            baseline = baseline,
            contentBox = contentBox,
            animations = anims,
            states = states,
            tiers = tiers,
            minDisplay = msMap("minDisplay"),
            autoReturn = msMap("autoReturn"),
            playMs = msMap("playMs"),
            wakeMs = wakeMs,
            reactions = reactions,
            roamAnim = roamAnim,
            roamFaces = faces,
            sleepAfterMs = o.optJSONObject("sleep")?.optLong("afterMs", -1)?.takeIf { it in 1000..86_400_000 },
            hitBoxes = hitBoxes,
            idlePool = idlePool,
            bonus = bonus,
            ext = parseExt(o.optJSONObject("antigem"), anims, warnings),
            warnings = warnings
        )
    }

    private fun parseExt(e: JSONObject?, anims: Map<String, PAnim>, warnings: MutableList<String>): PackExt {
        if (e == null) return PackExt.EMPTY
        val moves = HashMap<String, List<String>>()
        e.optJSONObject("moves")?.let { mj ->
            for (k in mj.keys()) {
                val list = names(mj.opt(k)).filter { n -> (n in anims).also { if (!it) warnings += "antigem.moves.$k: no animation \"$n\"" } }
                if (list.isNotEmpty()) moves[k] = list
            }
        }
        val motion = e.optJSONObject("motion")?.let { m ->
            PackMotion(
                bob = m.optDouble("bob", 0.0).toFloat().coerceIn(0f, 3f),
                breathe = m.optDouble("breathe", 0.0).toFloat().coerceIn(0f, 3f),
                squash = m.optDouble("squash", 0.5).toFloat().coerceIn(0f, 2f),
                tilt = m.optDouble("tilt", 1.0).toFloat().coerceIn(0f, 2f),
                spin = m.optBoolean("spin", false),
                shadow = m.optDouble("shadow", 0.0).toFloat().coerceIn(0f, 1f),
                size = m.optDouble("size", 1.0).toFloat().coerceIn(0.3f, 3f)
            )
        }
        val events = HashMap<String, List<PackEvent>>()
        e.optJSONObject("events")?.let { ej ->
            for (k in ej.keys()) {
                val arr = ej.optJSONArray(k) ?: continue
                val list = (0 until arr.length()).mapNotNull { i ->
                    val v = arr.optJSONObject(i) ?: return@mapNotNull null
                    PackEvent(
                        frame = v.optInt("frame", 0).coerceAtLeast(0),
                        fx = v.optString("fx", "").takeIf { it in setOf("hearts", "sparkles", "z", "stars") },
                        count = v.optInt("count", 3).coerceIn(1, 12),
                        haptic = v.optString("haptic", "").takeIf { it == "light" || it == "strong" },
                        say = v.optString("say", "").trim().take(80).ifEmpty { null }
                    )
                }
                if (list.isNotEmpty()) events[k] = list
            }
        }
        val lines = HashMap<String, List<String>>()
        e.optJSONObject("lines")?.let { lj ->
            for (k in lj.keys()) {
                val list = names(lj.opt(k)).map { it.trim().take(80) }.filter { it.isNotEmpty() }.take(20)
                if (list.isNotEmpty()) lines[k] = list
            }
        }
        val looks = ArrayList<PackLookDef>()
        e.optJSONArray("looks")?.let { arr ->
            for (i in 0 until min(arr.length(), 8)) {
                val l = arr.optJSONObject(i) ?: continue
                looks += PackLookDef(
                    name = l.optString("name", "").trim().take(24).ifEmpty { "Look ${i + 1}" },
                    hue = l.optDouble("hue", 0.0).toFloat().coerceIn(-180f, 180f),
                    sat = l.optDouble("sat", 1.0).toFloat().coerceIn(0f, 3f),
                    bright = l.optDouble("bright", 0.0).toFloat().coerceIn(-1f, 1f),
                    contrast = l.optDouble("contrast", 1.0).toFloat().coerceIn(0f, 3f)
                )
            }
        }
        val special = e.optJSONObject("special")
        return PackExt(
            emoji = e.str("emoji", 16).ifEmpty { "🐾" },
            tag = e.str("tag", 40),
            about = e.str("about", 400),
            treat = e.str("treat", 16).ifEmpty { "🍪" },
            specialName = special?.str("name", 24).orEmpty(),
            specialEmoji = special?.str("emoji", 16)?.ifEmpty { null } ?: "✨",
            specialAnim = special?.optString("anim", "")?.takeIf { it in anims },
            specialLine = special?.str("line", 80).orEmpty(),
            moves = moves,
            motion = motion,
            events = events,
            lines = lines,
            looks = looks
        )
    }

    /** A folder name from a pack id: kept when it is already plain, else a slug plus a short hash (as dsh-Go does). */
    fun safeId(raw: String): String {
        val plain = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")
        val t = raw.trim()
        if (t.length in 1..48 && plain.matches(t)) return t
        val slug = t.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(32).ifEmpty { "pet" }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(t.toByteArray()).joinToString("") { "%02x".format(it) }.take(8)
        return "$slug-$hash"
    }
}
