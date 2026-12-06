package ai.antigem.ui.components.pet.pack

import ai.antigem.ui.components.pet.FaceSpec
import ai.antigem.ui.components.pet.Mood
import ai.antigem.ui.components.pet.P_HEART
import ai.antigem.ui.components.pet.P_SPARKLE
import ai.antigem.ui.components.pet.P_Z
import ai.antigem.ui.components.pet.PetArt
import ai.antigem.ui.components.pet.PetSim
import ai.antigem.ui.components.pet.Trick
import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** The user's choices for one picture pet (Settings → Pets → its page). */
data class PackLook(
    /** 0 = the pictures as they are, 1… = the pack's own looks. */
    val look: Int = 0,
    /** Extra colour on top: hue turn (degrees), saturation (×), brightness (−1…1). */
    val hue: Float = 0f,
    val sat: Float = 1f,
    val bright: Float = 0f,
    /** Animation speed (×). */
    val speed: Float = 1f,
    /** Faces the other way. */
    val mirror: Boolean = false,
    /** Body size on top of the pet size (×). */
    val size: Float = 1f,
    val nickname: String = ""
) {
    val customColor: Boolean get() = hue != 0f || sat != 1f || bright != 0f
}

/** What "the agent works" animations do: play all the time, play in short bursts, or stay still. */
internal object WorkMode {
    const val FULL = 0
    const val CALM = 1
    const val STILL = 2
}

/*
 * A picture pet: PetSim stays the brain (gestures, moods, tricks, sleep, the agent's state, rest/wake power rules) and
 * this draws one atlas cell per frame, chosen by dsh-Go's state reduction plus AntiGem's own moves.
 *
 * Power: the picture only changes when its frame does, so between changes the frame loop parks (zero CPU) until the
 * next change ([msUntilChange]); idle holds a still frame once the pet "goes still" (Settings), busy states follow the
 * Full / Calm / Still choice, Battery Saver / "Remove animations" / a hot phone mean still frames. Nothing is allocated
 * per frame.
 */
internal class SpritePetArt(
    d: Float,
    val pack: LoadedPack,
    private val look: PackLook,
    private val workMode: Int,
    /** The pet on screen (not a Settings preview): asks for a bake that fits the size it is shown at. */
    live: Boolean = true
) : PetArt(d) {
    val m: PackManifest = pack.manifest
    private var idx: BakedIndex = pack.index

    private val motion: PackMotion = m.ext.motion ?: autoMotion()
    override val bobScale = motion.bob
    override val breatheScale = motion.breathe
    override val squashScale = motion.squash
    override val tiltScale = motion.tilt
    override val spinScale = if (motion.spin) 1f else 0f
    override val shadowAlpha = motion.shadow
    override val proceduralIdle = motion.bob > 0f || motion.breathe > 0f
    override val ownSleepFx = !m.states[PackStates.SLEEPING].isNullOrEmpty()

    /** Body radius → art px: the contentBox is [PetPacks.BODY_R] radii tall (× the pack's and the user's size). */
    val unitBaked: Float get() = idx.u
    val k: Float = run {
        val raw = PackBaker.drawScale(m, PetPacks.BODY_R * r) * look.size
        if (live) {
            val want = PackBaker.bakeUnit(m, raw)
            if (abs(want - idx.u) > 0.01f) PetPacks.requestBake(pack.id, want)
        }
        if (m.pixelArt && idx.u <= 1.001f) max(1f, raw.roundToInt().toFloat()) else raw
    }
    /** Where the feet line sits below the body center (px): on the ground shadow. */
    private val feet = 1.22f * r

    override val face: FaceSpec = FaceSpec(
        mouthY = (feet + (m.contentBox.y + m.contentBox.h * 0.42f - m.baseline) * k) / r,
        headTop = (feet + (m.contentBox.y - m.baseline) * k) / r
    )
    override val badgeX: Float = ((m.contentBox.right - m.anchorX) * k / r).coerceIn(0.3f, 3f)
    override val badgeY: Float = face.headTop + 0.15f

    private val filter: ColorFilter? = colorFilter()
    private val quality = if (m.pixelArt && idx.u <= 1.001f) FilterQuality.None else FilterQuality.Low

    // ---------------------------------------------------------------------------------------------- the player

    private var sim: PetSim? = null
    private val poke: () -> Unit = { sim?.poke() }

    // the state
    private var shown = PackStates.IDLE
    private var shownAt = 0L
    private var tier = 1
    private var lowerTierSince = 0L
    private var oneOff: String? = null
    private var oneOffAt = 0L
    private var stateAnim: String? = null
    private var stateStart = 0L
    private var intro: String? = null
    private var introUntil = 0L
    // calm bursts while busy / asleep
    private var burstUntil = 0L
    private var nextBurst = 0L
    // a reaction on top (tap, tickle, a trick, a mood...)
    private var react: String? = null
    private var reactStart = 0L
    private var reactUntil = 0L
    private var reactLoop = false
    // a forced state / animation (pet_play, Try it)
    private var forced: String? = null
    private var forcedState: String? = null
    private var forcedStart = 0L
    private var forcedUntil = 0L
    // what the body does
    private var roaming = false
    private var roamStart = 0L
    private var lastTrick = Trick.NONE
    private var lastMood = Mood.NORMAL
    private var held = false
    private var heldStart = 0L

    // what is drawn
    private var curAnim: BAnim? = null
    private var curPAnim: PAnim? = null
    private var curFrame = -1
    private var curMirror = false
    /** The last frame that could be drawn (its page was ready). */
    private var drawFrame: BFrame? = null
    private var drawMirror = false
    private var drawAnimName: String? = null
    private var fadeFrame: BFrame? = null
    private var fadeMirror = false
    private var fadeStart = 0L
    private var wakeIn = Long.MAX_VALUE

    private val dragAnim: PAnim? = m.reaction("drag").firstOrNull()
    private val restBox: PBox = m.contentBox.union(m.idle.box)
    private val pool: List<PIdleItem> = m.idlePool
    private val poolWeight = pool.sumOf { it.weight }

    private fun autoMotion(): PackMotion {
        // one picture (an AI-made or single-image pet): AntiGem's own body motion brings it to life
        val single = (idx.anims[m.idle.name]?.frames?.size ?: 1) <= 1
        return if (single) PackMotion(bob = 1f, breathe = 1f, squash = 1f, tilt = 1f, spin = true, shadow = 1f, size = 1f)
        else PackMotion(bob = 0f, breathe = 0f, squash = 0.5f, tilt = 0.7f, spin = false, shadow = 0f, size = 1f)
    }

    private fun colorFilter(): ColorFilter? {
        val base = m.ext.looks.getOrNull(look.look - 1)
        val hue = (base?.hue ?: 0f) + look.hue
        val sat = (base?.sat ?: 1f) * look.sat
        val bright = (base?.bright ?: 0f) + look.bright
        val contrast = base?.contrast ?: 1f
        if (hue == 0f && sat == 1f && bright == 0f && contrast == 1f) return null
        val cm = ColorMatrix()
        if (sat != 1f) cm.timesAssign(ColorMatrix().apply { setToSaturation(sat) })
        if (hue != 0f) cm.timesAssign(hueMatrix(hue))
        if (contrast != 1f || bright != 0f) {
            val t = (1f - contrast) * 127.5f + bright * 255f
            cm.timesAssign(ColorMatrix(floatArrayOf(contrast, 0f, 0f, 0f, t, 0f, contrast, 0f, 0f, t, 0f, 0f, contrast, 0f, t, 0f, 0f, 0f, 1f, 0f)))
        }
        return ColorFilter.colorMatrix(cm)
    }

    private fun hueMatrix(deg: Float): ColorMatrix {
        val a = Math.toRadians(deg.toDouble())
        val c = cos(a).toFloat()
        val s = sin(a).toFloat()
        val lr = 0.213f
        val lg = 0.715f
        val lb = 0.072f
        return ColorMatrix(floatArrayOf(
            lr + c * (1 - lr) + s * (-lr), lg + c * (-lg) + s * (-lg), lb + c * (-lb) + s * (1 - lb), 0f, 0f,
            lr + c * (-lr) + s * 0.143f, lg + c * (1 - lg) + s * 0.140f, lb + c * (-lb) + s * (-0.283f), 0f, 0f,
            lr + c * (-lr) + s * (-(1 - lr)), lg + c * (-lg) + s * lg, lb + c * (1 - lb) + s * lb, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        ))
    }

    // ---------------------------------------------------------------------------------------------- PetSim hooks

    override fun attach(s: PetSim) {
        if (sim === s) return
        sim = s
        PackSignals.start()
        PackSignals.listen(poke)
        PackPower.listen(poke)
        PackAtlas.warm(idx, idx.anims[m.idle.name], poke)
        val now = SystemClock.uptimeMillis()
        shownAt = now
        stateStart = now
        stateAnim = m.idle.name
        // just switched to this pet: it says hello with its waking / tickle picture if it has one
    }

    override fun detach(s: PetSim) {
        if (sim !== s) return
        PackSignals.unlisten(poke)
        PackPower.unlisten(poke)
        sim = null
    }

    override fun quietTrick(t: Trick): Boolean = !proceduralIdle &&
        (t == Trick.LOOK_AROUND || t == Trick.YAWN || t == Trick.WAVE || t == Trick.SPECIAL || (t == Trick.SPIN && !motion.spin))

    override fun needsFrames(): Boolean = fadeFrame != null && SystemClock.uptimeMillis() - fadeStart < FADE_MS

    override fun msUntilChange(s: PetSim): Long = wakeIn

    /** Packs draw their own working look; only a pack without one gets AntiGem's sparkles. */
    override fun workTick(s: PetSim) {
        if (m.states[PackStates.THINKING].isNullOrEmpty() && m.states[PackStates.WORKING].isNullOrEmpty()) super.workTick(s)
    }

    override fun celebrate(s: PetSim) {}

    override fun onCue(s: PetSim, cue: Int) {
        val now = SystemClock.uptimeMillis()
        when (cue) {
            CUE_PRESS -> {
                // the finger is down: get the tap and drag pictures ready
                prefetch(m.reaction(if (s.touchSide < 0) "tapLeft" else "tapRight").firstOrNull())
                prefetch(dragAnim)
            }
            CUE_TAP -> reactWith(m.reaction(if (s.touchSide < 0) "tapLeft" else "tapRight").ifEmpty { m.reaction("tapRight") + m.reaction("tapLeft") }, now)
            CUE_TICKLE, CUE_DOUBLE -> reactWith(m.reaction("tickle").ifEmpty { m.move("happy") }, now)
            CUE_ANNOYED -> reactWith(m.move("angry").ifEmpty { m.reaction("annoyed") }.ifEmpty { listOfNotNull(m.primary(PackStates.ERROR)) }, now, minMs = 1600)
            CUE_DIZZY -> reactWith(m.move("dizzy").ifEmpty { listOfNotNull(m.primary(PackStates.ERROR)) }, now, minMs = 1600)
            CUE_DONE -> startOneOff(PackStates.ATTENTION, now)
            CUE_FAILED -> startOneOff(PackStates.ERROR, now)
            CUE_WAKE -> startOneOff(PackStates.WAKING, now)
            CUE_NEEDS_YOU -> prefetch(m.primary(PackStates.NOTIFICATION))
        }
        wakeIn = 0
    }

    override fun onRemote(s: PetSim, what: String, ms: Long): Boolean {
        val now = SystemClock.uptimeMillis()
        val w = what.trim()
        when {
            w in PackStates.ALL -> {
                forcedState = w
                forced = null
            }
            w in m.animations -> {
                forced = w
                forcedState = null
            }
            w in PackStates.REACTIONS && m.reaction(w).isNotEmpty() -> {
                forced = m.reaction(w).random().name
                forcedState = null
            }
            w in PackStates.MOVES && m.move(w).isNotEmpty() -> {
                forced = m.move(w).random().name
                forcedState = null
            }
            else -> return false
        }
        forcedStart = now
        forcedUntil = now + ms
        forced?.let { prefetch(m.anim(it)) }
        s.poke()
        return true
    }

    private fun startOneOff(state: String, now: Long) {
        // a lower one-off doesn't cut a higher one short
        val cur = oneOff
        if (cur != null && PackStates.priority(cur) > PackStates.priority(state) && now - oneOffAt < oneOffLength(cur)) return
        oneOff = state
        oneOffAt = now
        prefetch(m.primary(state))
    }

    private fun oneOffLength(state: String): Long = when (state) {
        PackStates.WAKING -> m.wakeMs ?: m.primary(PackStates.WAKING)?.let { m.playMsOf(it) }?.coerceIn(400, 6000) ?: 1500L
        else -> m.autoReturnOf(state) ?: max(m.minDisplayOf(state), 3000L)
    }

    private fun reactWith(options: List<PAnim>, now: Long, minMs: Long = 0L) {
        val a = options.randomOrNull() ?: return
        react = a.name
        reactStart = now
        reactUntil = now + max(minMs, (m.playMsOf(a) / speed()).toLong())
        reactLoop = a.loop
        prefetch(a)
    }

    private fun speed() = look.speed.coerceIn(0.25f, 4f)

    private fun prefetch(a: PAnim?) {
        val b = a?.let { idx.anims[it.name] } ?: return
        PackAtlas.request(idx, b, false, poke)
    }

    /** Every simulation step: pick the picture. Allocation-free. */
    override fun afterStep(s: PetSim) {
        if (sim !== s) attach(s)
        val now = SystemClock.uptimeMillis()
        if (pack.index !== idx) onNewBake()
        var wake = Long.MAX_VALUE

        // --- what the body does (tricks and moods the code-drawn pets show with their face) ---
        if (s.trick != lastTrick) {
            val t = s.trick
            lastTrick = t
            if (t != Trick.NONE && t != Trick.WANDER) trickPicture(s, t, now)
        }
        val mood = s.mood()
        if (mood != lastMood) {
            lastMood = mood
            if (react == null || now >= reactUntil) when (mood) {
                Mood.LOVE -> reactWith(m.move("love"), now)
                Mood.SURPRISED -> reactWith(m.move("surprised"), now)
                Mood.HAPPY -> if (s.trick == Trick.NONE) reactWith(m.move("happy"), now)
                else -> Unit
            }
        }
        if (s.held != held) {
            held = s.held
            heldStart = now
            if (held) prefetch(dragAnim)
        }
        val moving = !s.held && (s.trick == Trick.WANDER || abs(s.vx) > 30f * s.d)
        if (moving != roaming) {
            roaming = moving
            roamStart = now
        }

        // --- the state (dsh-Go's reduction) ---
        val level = levelState(s)
        val levelTier = levelTier(level)
        if (levelTier >= tier) {
            tier = levelTier
            lowerTierSince = 0L
        } else if (lowerTierSince == 0L) {
            lowerTierSince = now
        } else if (now - lowerTierSince >= TIER_HOLD) {
            tier = levelTier
            lowerTierSince = 0L
        }
        if (lowerTierSince != 0L) wake = min(wake, lowerTierSince + TIER_HOLD)

        var state = level
        oneOff?.let { o ->
            val age = now - oneOffAt
            val end = oneOffLength(o)
            when {
                age >= end -> oneOff = null
                PackStates.priority(level) > PackStates.priority(o) && age >= m.minDisplayOf(o) -> oneOff = null
                else -> {
                    state = o
                    wake = min(wake, oneOffAt + end)
                }
            }
        }
        // a level state stays its minimum time before a lower one takes over (a blink of "waiting" still shows)
        if (state != shown && PackStates.priority(state) < PackStates.priority(shown) && !PackStates.isOneOff(shown)) {
            val hold = shownAt + m.minDisplayOf(shown)
            if (now < hold) {
                state = shown
                wake = min(wake, hold)
            }
        }
        forcedState?.let { fs -> if (now < forcedUntil) state = fs else forcedState = null }
        if (state != shown) {
            shown = state
            shownAt = now
        }
        val wantAnim = animForState(state, tier)
        if (wantAnim?.name != stateAnim) {
            stateAnim = wantAnim?.name
            stateStart = now
            intro = null
            // an intro clip (dsh-Go's bonus: chance 1 = always) before the state's own loop
            if (state != PackStates.IDLE && wantAnim != null) {
                val b = m.bonus[state]
                val variants = m.states[state].orEmpty().drop(1)
                val pick = when {
                    b != null && Random.nextFloat() < b.chance -> b.anims.randomOrNull()
                    b == null && variants.isNotEmpty() && Random.nextInt(3) == 0 -> variants.random()
                    else -> null
                }
                m.anim(pick)?.let {
                    intro = it.name
                    introUntil = now + (m.playMsOf(it) / speed()).toLong()
                    prefetch(it)
                }
            }
            burstUntil = now + CALM_FIRST
            nextBurst = burstUntil + Random.nextLong(CALM_GAP_MIN, CALM_GAP_MAX)
            prefetch(wantAnim)
        }

        // --- choose what plays now: forced > held > reaction > roam > intro > state ---
        val still = PackPower.still()
        var name: String? = null
        var start = 0L
        var frozen = still
        var mirror = look.mirror

        if (forced != null && now < forcedUntil) {
            name = forced
            start = forcedStart
            wake = min(wake, forcedUntil)
        } else if (forced != null) {
            forced = null
        }
        if (name == null && held && dragAnim != null) {
            name = dragAnim.name
            start = heldStart
        }
        if (name == null && react != null) {
            if (now < reactUntil) {
                name = react
                start = reactStart
                wake = min(wake, reactUntil)
            } else {
                react = null
            }
        }
        if (name == null && roaming && state == PackStates.IDLE) {
            val roam = m.anim(m.roamAnim)
            if (roam != null) {
                name = roam.name
                start = roamStart
                val right = s.vx > 0f
                mirror = mirror xor when (m.roamFaces) {
                    "left" -> right
                    "right" -> !right
                    else -> false
                }
            }
        }
        if (name == null && intro != null) {
            if (now < introUntil) {
                name = intro
                start = stateStart
                wake = min(wake, introUntil)
            } else {
                intro = null
                stateStart = introUntil // the loop starts from its first frame when the intro ends
            }
        }
        if (name == null) {
            name = stateAnim ?: m.idle.name
            start = stateStart
            if (!frozen) {
                when (state) {
                    PackStates.IDLE, PackStates.WAKING, PackStates.ATTENTION, PackStates.ERROR -> {
                        // idle: lively right after a touch (the user's "goes still after"), then a still frame
                        if (state == PackStates.IDLE && s.idleTime > s.tuning.restAfterS) frozen = true
                    }
                    else -> when (if (state == PackStates.SLEEPING && workMode == WorkMode.FULL) WorkMode.CALM else workMode) {
                        WorkMode.STILL -> frozen = true
                        WorkMode.CALM -> {
                            if (now >= burstUntil) {
                                if (now >= nextBurst) {
                                    // a burst: whole loops, about 2–3 s, back to the first frame
                                    val loop = idx.anims[stateAnim ?: m.idle.name]?.totalMs?.let { (it / speed()).toLong() }?.coerceAtLeast(1L) ?: 2000L
                                    val loops = max(1L, (CALM_BURST + loop - 1) / loop)
                                    stateStart = now
                                    start = now
                                    burstUntil = now + min(loops * loop, 6000L)
                                    nextBurst = burstUntil + Random.nextLong(CALM_GAP_MIN, CALM_GAP_MAX)
                                    wake = min(wake, burstUntil)
                                } else {
                                    frozen = true
                                    wake = min(wake, nextBurst)
                                }
                            } else {
                                wake = min(wake, burstUntil)
                            }
                        }
                    }
                }
            }
        }

        // --- the frame of that animation now ---
        val animName: String = name ?: m.idle.name
        val anim = idx.anims[animName] ?: idx.anims[m.idle.name] ?: return
        val pAnim = m.anim(anim.name)
        var fi = 0
        if (!frozen && !anim.still) {
            val elapsed = ((now - start).coerceAtLeast(0L) * speed()).toLong()
            val total = anim.totalMs.coerceAtLeast(1L)
            if (!anim.loop && elapsed >= total) {
                fi = anim.frames.size - 1
            } else {
                var t = if (anim.loop) elapsed % total else elapsed
                var i = 0
                while (i < anim.frames.size - 1 && t >= anim.frames[i].ms) {
                    t -= anim.frames[i].ms
                    i++
                }
                fi = i
                val untilNext = ((anim.frames[i].ms - t) / speed()).toLong().coerceAtLeast(1L)
                if (anim.loop || i < anim.frames.size - 1) wake = min(wake, now + untilNext)
            }
        }
        if (anim !== curAnim || fi != curFrame || mirror != curMirror) {
            val animChanged = anim !== curAnim
            val frameChanged = animChanged || fi != curFrame
            curAnim = anim
            curPAnim = pAnim
            curFrame = fi
            curMirror = mirror
            val f = anim.frames[fi]
            if (f.page < 0 || PackAtlas.page(idx, f.page) != null) {
                // crossfade smooth art between animations (pixel art cuts: a blend smears its edges)
                if (animChanged && !m.pixelArt && !still && drawFrame != null && drawAnimName != anim.name) {
                    fadeFrame = drawFrame
                    fadeMirror = drawMirror
                    fadeStart = now
                }
                drawFrame = f
                drawMirror = mirror
                drawAnimName = anim.name
                if (frameChanged) fireEvents(s, anim.name, f.orig)
            } else {
                PackAtlas.request(idx, anim, false, poke)
                curAnim = null // try again when the page arrives (poke)
            }
        }
        if (fadeFrame != null && now - fadeStart >= FADE_MS) fadeFrame = null
        wakeIn = if (wake == Long.MAX_VALUE) Long.MAX_VALUE else (wake - now).coerceAtLeast(0L)
    }

    private fun levelState(s: PetSim): String = when {
        s.sleeping -> PackStates.SLEEPING
        s.waitingBadge > 0 -> PackStates.NOTIFICATION
        s.agentWorking -> when {
            PackSignals.compacting -> PackStates.SWEEPING
            PackSignals.subagents > 0 -> PackStates.JUGGLING
            PackSignals.tools || PackSignals.running > 1 -> PackStates.WORKING
            else -> PackStates.THINKING
        }
        else -> PackStates.IDLE
    }

    private fun levelTier(state: String): Int = when (state) {
        PackStates.WORKING -> PackSignals.running.coerceIn(1, 3)
        PackStates.JUGGLING -> PackSignals.subagents.coerceIn(1, 2)
        else -> 1
    }

    /** The state's animation: its tier's, then its own, then a related state's ([PackStates.FALLBACK]), then idle. */
    private fun animForState(state: String, tier: Int): PAnim? {
        m.forTier(state, tier)?.let { return it }
        PackStates.FALLBACK[state]?.forEach { alt -> m.forTier(alt, tier)?.let { return it } }
        return m.idle
    }

    private fun trickPicture(s: PetSim, t: Trick, now: Long) {
        val options: List<PAnim> = when (t) {
            Trick.DANCE -> m.move("dance").ifEmpty { listOfNotNull(m.primary(PackStates.JUGGLING) ?: m.primary(PackStates.ATTENTION)) }
            Trick.SPECIAL -> listOfNotNull(m.anim(m.ext.specialAnim)).ifEmpty { m.move("special") }.ifEmpty { m.reaction("tickle") }
                .ifEmpty { listOfNotNull(m.primary(PackStates.ATTENTION)) }
            Trick.EAT -> m.move("eat").ifEmpty { listOfNotNull(m.primary(PackStates.ATTENTION)) }
            Trick.SPIN -> m.move("spin").ifEmpty { m.reaction("tickle") }
            Trick.WAVE -> m.move("wave")
            Trick.HOP -> m.move("hop")
            Trick.YAWN -> m.move("yawn")
            Trick.LOOK_AROUND -> m.move("look")
            else -> emptyList()
        }
        if (options.isNotEmpty()) {
            reactWith(options, now, minMs = (s.trickDur * 1000f).toLong())
            return
        }
        // no picture of its own: one of the pack's idle extras (dsh-Go's idle pool)
        if ((t == Trick.WAVE || t == Trick.HOP || t == Trick.YAWN || t == Trick.LOOK_AROUND) && poolWeight > 0 && s.trick != Trick.NONE) {
            var r = Random.nextInt(poolWeight)
            for (item in pool) {
                if (r < item.weight) {
                    val a = m.anim(item.anim) ?: return
                    react = a.name
                    reactStart = now
                    reactUntil = now + (item.ms / speed()).toLong()
                    reactLoop = a.loop
                    prefetch(a)
                    return
                }
                r -= item.weight
            }
        }
    }

    private fun fireEvents(s: PetSim, anim: String, orig: Int) {
        val list = m.ext.events[anim] ?: return
        for (e in list) {
            if (e.frame != orig) continue
            when (e.fx) {
                "hearts" -> s.burst(P_HEART, e.count)
                "sparkles", "stars" -> s.burst(P_SPARKLE, e.count)
                "z" -> s.spawn(P_Z, s.x + r * 0.55f, s.y + face.headTop * r)
            }
            when (e.haptic) {
                "light" -> s.light()
                "strong" -> s.strong()
            }
            e.say?.let { s.say(it, 2f) }
        }
    }

    private fun onNewBake() {
        PackAtlas.forget(idx.dir)
        idx = pack.index
        curAnim = null
        drawFrame = null
        fadeFrame = null
        PackAtlas.warm(idx, idx.anims[m.idle.name], poke)
    }

    // ---------------------------------------------------------------------------------------------- drawing

    override fun DrawScope.drawCharacter(s: PetSim, mood: Mood) {
        val native = drawContext.canvas.nativeCanvas
        if (!native.isHardwareAccelerated && !PackAtlas.softwareOnly) {
            PackAtlas.onSoftwareCanvas()
            curAnim = null
            s.poke()
            return
        }
        val fade = fadeFrame
        val cur = drawFrame
        if (fade != null && cur != null) {
            // old × (1 − t) plus new × t in one layer: a true crossfade, the body never turns see-through
            val t = ((SystemClock.uptimeMillis() - fadeStart) / FADE_MS.toFloat()).coerceIn(0f, 1f)
            val save = native.saveLayer(null, null)
            drawFrame(fade, fadeMirror, 1f - t, BlendMode.SrcOver)
            drawFrame(cur, drawMirror, t, BlendMode.Plus)
            native.restoreToCount(save)
        } else if (cur != null) {
            drawFrame(cur, drawMirror, 1f, BlendMode.SrcOver)
        }
    }

    private fun DrawScope.drawFrame(f: BFrame, mirror: Boolean, alpha: Float, blend: BlendMode) {
        if (f.page < 0 || alpha <= 0.01f) return
        val img = PackAtlas.page(idx, f.page) ?: return
        val left = ((f.dx - m.anchorX) * k)
        val top = feet + (f.dy - m.baseline) * k
        val w = max(1, (f.dw * k).roundToInt())
        val h = max(1, (f.dh * k).roundToInt())
        if (mirror) {
            withTransform({ scale(-1f, 1f, Offset.Zero) }) {
                drawImage(img, IntOffset(f.sx, f.sy), IntSize(f.sw, f.sh), IntOffset(left.roundToInt(), top.roundToInt()), IntSize(w, h), alpha = alpha, colorFilter = filter, blendMode = blend, filterQuality = quality)
            }
        } else {
            drawImage(img, IntOffset(f.sx, f.sy), IntSize(f.sw, f.sh), IntOffset(left.roundToInt(), top.roundToInt()), IntSize(w, h), alpha = alpha, colorFilter = filter, blendMode = blend, filterQuality = quality)
        }
    }

    private val treatPaint by lazy {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            textSize = 1.7f
        }
    }

    override fun DrawScope.drawTreat() {
        drawContext.canvas.nativeCanvas.drawText(m.ext.treat, 0f, 0.6f, treatPaint)
    }

    // ---------------------------------------------------------------------------------------------- window and touch

    /** px around the body center of [b] (art px), mirrored around the anchor when [mirror]. */
    private fun boxPx(b: PBox, mirror: Boolean, out: FloatArray) {
        var l = (b.x - m.anchorX) * k
        var rr = (b.right - m.anchorX) * k
        if (mirror) {
            val t = -l
            l = -rr
            rr = t
        }
        out[0] = l
        out[1] = feet + (b.y - m.baseline) * k
        out[2] = rr
        out[3] = feet + (b.bottom - m.baseline) * k
    }

    private val tmp = FloatArray(4)

    private fun unionInto(out: FloatArray, b: FloatArray) {
        out[0] = min(out[0], b[0]); out[1] = min(out[1], b[1]); out[2] = max(out[2], b[2]); out[3] = max(out[3], b[3])
    }

    /**
     * The window over other apps: the idle body, grown only toward where the picture on screen now reaches (a thought
     * cloud up, a laptop to the side) and around the lifted pose while held, plus room for hops and the shadow. A bigger
     * window takes taps from the app below even where it is see-through, so it never takes more than this.
     */
    override fun windowFrame(s: PetSim, out: FloatArray) {
        boxPx(restBox, look.mirror, out)
        curPAnim?.let { a -> boxPx(a.box, drawMirror, tmp); unionInto(out, tmp) }
        if (s.held) dragAnim?.let { a -> boxPx(a.box, drawMirror, tmp); unionInto(out, tmp) }
        val w = out[2] - out[0]
        val h = out[3] - out[1]
        val tilt = if (s.held && tiltScale > 0f) 0.3f * max(w, h) * tiltScale else 0f
        out[0] -= 0.1f * w + tilt
        out[2] += 0.1f * w + tilt
        out[1] -= 0.9f * r + tilt // hops
        out[3] = max(out[3] + tilt, if (shadowAlpha > 0f) 1.55f * r else out[3]) + 0.1f * r
        // the waiting badge
        out[2] = max(out[2], (badgeX + 0.5f) * r)
        out[1] = min(out[1], (badgeY - 0.5f) * r)
    }

    override fun hitFrame(s: PetSim, out: FloatArray): Boolean {
        boxPx(m.contentBox, look.mirror, out)
        boxPx(m.hitBoxFor(curPAnim), drawMirror, tmp)
        unionInto(out, tmp)
        val pad = 0.15f * r
        out[0] -= pad; out[1] -= pad; out[2] += pad; out[3] += pad
        return true
    }

    companion object {
        const val FADE_MS = 180L
        private const val TIER_HOLD = 5000L
        private const val CALM_FIRST = 4000L
        private const val CALM_BURST = 2200L
        private const val CALM_GAP_MIN = 8000L
        private const val CALM_GAP_MAX = 14000L
    }
}
