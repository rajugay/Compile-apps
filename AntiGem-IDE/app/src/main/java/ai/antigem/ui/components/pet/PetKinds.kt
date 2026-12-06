package ai.antigem.ui.components.pet

import ai.antigem.i18n.L
import org.json.JSONObject

/** Every pet. [id] is what Settings saves; [emoji] follows its name in "I'm …!", [treatEmoji] is on the menu's Treat chip. */
enum class PetKind(val id: String, val emoji: String, val treatEmoji: String, val specialEmoji: String) {
    GEMMY("gemmy", "💜", "⭐", "✨"),
    KITSU("kitsu", "🦊", "🍣", "🔥"),
    FROST("frost", "🐻‍❄️", "🐟", "🪓"),
    BEEP("beep", "🤖", "🔋", "📡"),
    MOCHI("mochi", "🐱", "🥛", "😽"),
    CINDER("cinder", "🐉", "🌶️", "🔥"),
    MIST("mist", "👻", "🍬", "🌫️"),
    LOTL("lotl", "🦎", "🦐", "🫧"),
    /** A picture pet from a pet pack ([PetSettings.packId]); its name, treat and move come from the pack. */
    PACK("pack", "🐾", "🍪", "✨");

    val displayName: String get() = when (this) {
        GEMMY -> L.pets.gemmy.name
        KITSU -> L.pets.kitsu.name
        FROST -> L.pets.frost.name
        BEEP -> L.pets.beep.name
        MOCHI -> L.pets.mochi.name
        CINDER -> L.pets.cinder.name
        MIST -> L.pets.mist.name
        LOTL -> L.pets.lotl.name
        PACK -> L.pets.packs.kindName
    }

    /** A few words under the name in the pet grid. */
    val tag: String get() = when (this) {
        GEMMY -> L.pets.gemmy.tag
        KITSU -> L.pets.kitsu.tag
        FROST -> L.pets.frost.tag
        BEEP -> L.pets.beep.tag
        MOCHI -> L.pets.mochi.tag
        CINDER -> L.pets.cinder.tag
        MIST -> L.pets.mist.tag
        LOTL -> L.pets.lotl.tag
        PACK -> L.pets.packs.kindTag
    }

    /** What it is and does (the pet's own settings page). */
    val about: String get() = when (this) {
        GEMMY -> L.pets.gemmy.about
        KITSU -> L.pets.kitsu.about
        FROST -> L.pets.frost.about
        BEEP -> L.pets.beep.about
        MOCHI -> L.pets.mochi.about
        CINDER -> L.pets.cinder.about
        MIST -> L.pets.mist.about
        LOTL -> L.pets.lotl.about
        PACK -> L.pets.packs.kindAbout
    }

    /** The color sets (palette index = position); each pet's art has the same count. */
    val lookNames: List<String> get() = when (this) {
        GEMMY -> listOf(L.pets.looks.classic, L.pets.looks.mint, L.pets.looks.sunset, L.pets.looks.midnight)
        KITSU -> listOf(L.pets.looks.amber, L.pets.looks.snow, L.pets.looks.spirit, L.pets.looks.shadow)
        FROST -> listOf(L.pets.looks.polar, L.pets.looks.arctic, L.pets.looks.honey, L.pets.looks.cocoa)
        BEEP -> listOf(L.pets.looks.silver, L.pets.looks.retro, L.pets.looks.rose, L.pets.looks.gold)
        MOCHI -> listOf(L.pets.looks.snow, L.pets.looks.ginger, L.pets.looks.tuxedo, L.pets.looks.tabby)
        CINDER -> listOf(L.pets.looks.ember, L.pets.looks.jade, L.pets.looks.sapphire, L.pets.looks.amethyst)
        MIST -> listOf(L.pets.looks.classic, L.pets.looks.mint, L.pets.looks.lilac, L.pets.looks.pumpkin)
        LOTL -> listOf(L.pets.looks.pink, L.pets.looks.wild, L.pets.looks.gold, L.pets.looks.blue)
        PACK -> emptyList()
    }

    /** The pet's one extra choice (tail count, axe, bell), or null. */
    val optionLabel: String? get() = when (this) {
        KITSU -> L.pets.kitsu.option
        FROST -> L.pets.frost.option
        MOCHI -> L.pets.mochi.option
        else -> null
    }

    val optionValues: List<String> get() = when (this) {
        KITSU -> listOf("1", "3", "5", "7", "9")
        FROST, MOCHI -> listOf(L.common.on, L.common.off)
        else -> emptyList()
    }

    val defaultOption: Int get() = when (this) {
        KITSU -> 4 // nine tails
        else -> 0
    }

    /** The signature move's name on the long-press menu and in Settings. */
    fun specialLabel(look: PetLook): String = when (this) {
        GEMMY -> L.pets.gemmy.special
        KITSU -> L.pets.kitsu.special
        FROST -> if (look.option(this) == 0) L.pets.frost.special else L.pets.frost.specialNoAxe
        BEEP -> L.pets.beep.special
        MOCHI -> L.pets.mochi.special
        CINDER -> L.pets.cinder.special
        MIST -> L.pets.mist.special
        LOTL -> L.pets.lotl.special
        PACK -> L.pets.packs.special
    }

    companion object {
        fun of(id: String?): PetKind = entries.firstOrNull { it.id == id } ?: GEMMY
        /** The code-drawn pets (the gallery's first part). */
        val drawn: List<PetKind> get() = entries.filter { it != PACK }
    }
}

/** One pet's look: color set, its extra option (-1 = the pet's default) and a nickname ("" = its own name). */
data class PetLook(val palette: Int = 0, val option: Int = -1, val nickname: String = "") {
    fun option(kind: PetKind): Int = if (option in kind.optionValues.indices) option else kind.defaultOption
    fun name(kind: PetKind): String = nickname.trim().ifEmpty { kind.displayName }
}

/** Ready-made battery / smoothness settings: still after [restAfter] s (0 = never), hover and moving frame rates. */
enum class PetPower(val restAfter: Int, val idleFps: Int, val moveFps: Int) {
    SAVER(2, 20, 30),
    BALANCED(5, 30, 0),
    LIVELY(15, 30, 0),
    ALWAYS(0, 30, 0)
}

/**
 * Settings → Pets (saved as one JSON text). On/off stays the old "Gemmy enabled" switch, so existing choices carry over.
 * [restAfterS] / [sleepAfterS] 0 = never; [moveFps] 0 = every screen frame; [activity] 0 off … 3 often.
 * [outside]: also over the home screen and other apps (PetFloating), [outsideWhen] [OUTSIDE_ALWAYS] or [OUTSIDE_WORKING].
 * [outsideDoubleTap]: what a double-tap on it does there: [TAP_NOTHING] (it spins), [TAP_FLOAT] / [TAP_APP] (the chat
 * that needs the user, in the floating window / in AntiGem).
 */
data class PetSettings(
    val kind: PetKind = PetKind.GEMMY,
    val size: Float = 1f,
    val opacity: Float = 1f,
    val activity: Int = 2,
    val wander: Boolean = true,
    val sleepAfterS: Int = 50,
    val speech: Boolean = true,
    val bubbleTime: Float = 1f,
    val agentReact: Boolean = true,
    val haptics: Boolean = true,
    val effects: Boolean = true,
    val hideWithKeyboard: Boolean = false,
    val restAfterS: Int = 5,
    val idleFps: Int = 30,
    val moveFps: Int = 0,
    val outside: Boolean = false,
    val outsideWhen: Int = OUTSIDE_ALWAYS,
    val outsideDoubleTap: Int = TAP_NOTHING,
    val looks: Map<PetKind, PetLook> = emptyMap(),
    /** The picture pet shown when [kind] is [PetKind.PACK]. */
    val packId: String = "",
    /** Each picture pet's own look (colours, speed, mirror, size, name). */
    val packLooks: Map<String, ai.antigem.ui.components.pet.pack.PackLook> = emptyMap(),
    /** Picture pets while an agent works: 0 full, 1 calm (short bursts), 2 still. */
    val workAnim: Int = 1
) {
    fun look(k: PetKind = kind): PetLook = looks[k] ?: PetLook()
    fun withLook(k: PetKind, look: PetLook) = copy(looks = looks + (k to look))
    fun packLook(id: String = packId): ai.antigem.ui.components.pet.pack.PackLook = packLooks[id] ?: ai.antigem.ui.components.pet.pack.PackLook()
    fun withPackLook(id: String, l: ai.antigem.ui.components.pet.pack.PackLook) = copy(packLooks = packLooks + (id to l))
    /** Shows the picture pet [id]. */
    fun withPack(id: String) = copy(kind = PetKind.PACK, packId = id)
    val usesPack: Boolean get() = kind == PetKind.PACK && packId.isNotEmpty()

    /** The pet's name as shown (nickname, the pack's name, or the pet's own). */
    fun displayName(): String = if (kind == PetKind.PACK) {
        packLook().nickname.trim().ifEmpty { ai.antigem.ui.components.pet.pack.PetPacks.info(packId)?.name ?: L.pets.packs.kindName }
    } else look().name(kind)

    /** The preset these values match, or null (custom). */
    val power: PetPower? get() = PetPower.entries.firstOrNull { it.restAfter == restAfterS && it.idleFps == idleFps && it.moveFps == moveFps }
    fun withPower(p: PetPower) = copy(restAfterS = p.restAfter, idleFps = p.idleFps, moveFps = p.moveFps)

    internal fun tuning() = PetTuning(
        restAfterS = if (restAfterS <= 0) NEVER_S else restAfterS.toFloat(),
        sleepAfterS = if (sleepAfterS <= 0) NEVER_S else sleepAfterS.toFloat(),
        trickEvery = when (activity) {
            0 -> 0f
            1 -> 2f
            3 -> 0.5f
            else -> 1f
        },
        wander = wander,
        speech = speech,
        bubbleTime = bubbleTime,
        agentReact = agentReact,
        haptics = haptics,
        effects = effects,
        idleFps = idleFps,
        moveFps = moveFps
    )

    fun toJson(): String = JSONObject().apply {
        put("kind", kind.id)
        put("size", size.toDouble())
        put("opacity", opacity.toDouble())
        put("activity", activity)
        put("wander", wander)
        put("sleepAfter", sleepAfterS)
        put("speech", speech)
        put("bubble", bubbleTime.toDouble())
        put("agent", agentReact)
        put("haptics", haptics)
        put("effects", effects)
        put("hideKb", hideWithKeyboard)
        put("restAfter", restAfterS)
        put("idleFps", idleFps)
        put("moveFps", moveFps)
        put("outside", outside)
        put("outsideWhen", outsideWhen)
        put("outsideTap", outsideDoubleTap)
        put("looks", JSONObject().apply {
            looks.forEach { (k, l) -> put(k.id, JSONObject().put("p", l.palette).put("o", l.option).put("n", l.nickname)) }
        })
        put("pack", packId)
        put("workAnim", workAnim)
        put("packLooks", JSONObject().apply {
            packLooks.forEach { (id, l) ->
                put(id, JSONObject().put("l", l.look).put("h", l.hue.toDouble()).put("s", l.sat.toDouble()).put("b", l.bright.toDouble())
                    .put("sp", l.speed.toDouble()).put("m", l.mirror).put("z", l.size.toDouble()).put("n", l.nickname))
            }
        })
    }.toString()

    companion object {
        val SIZES = 0.6f..1.6f
        val OPACITIES = 0.35f..1f
        val REST_AFTER = listOf(2, 5, 10, 15, 30, 60, 0)
        val SLEEP_AFTER = listOf(30, 50, 120, 300, 0)
        val IDLE_FPS = listOf(15, 20, 30, 60)
        val MOVE_FPS = listOf(30, 60, 0)
        /** Outside AntiGem: always, or only while an agent works. */
        const val OUTSIDE_ALWAYS = 0
        const val OUTSIDE_WORKING = 1
        /** Double-tap over other apps: nothing new (it spins), the chat in the floating window, or in AntiGem. */
        const val TAP_NOTHING = 0
        const val TAP_FLOAT = 1
        const val TAP_APP = 2

        fun fromJson(json: String?): PetSettings {
            if (json.isNullOrBlank()) return PetSettings()
            return runCatching {
                val o = JSONObject(json)
                val looks = HashMap<PetKind, PetLook>()
                o.optJSONObject("looks")?.let { lo ->
                    lo.keys().forEach { id ->
                        val k = PetKind.entries.firstOrNull { it.id == id } ?: return@forEach
                        val l = lo.optJSONObject(id) ?: return@forEach
                        looks[k] = PetLook(
                            palette = l.optInt("p", 0).coerceIn(0, 3),
                            option = l.optInt("o", -1),
                            nickname = l.optString("n", "").take(24)
                        )
                    }
                }
                val packLooks = HashMap<String, ai.antigem.ui.components.pet.pack.PackLook>()
                o.optJSONObject("packLooks")?.let { pl ->
                    pl.keys().forEach { id ->
                        val l = pl.optJSONObject(id) ?: return@forEach
                        packLooks[id] = ai.antigem.ui.components.pet.pack.PackLook(
                            look = l.optInt("l", 0).coerceIn(0, 8),
                            hue = l.optDouble("h", 0.0).toFloat().coerceIn(-180f, 180f),
                            sat = l.optDouble("s", 1.0).toFloat().coerceIn(0f, 2f),
                            bright = l.optDouble("b", 0.0).toFloat().coerceIn(-0.5f, 0.5f),
                            speed = l.optDouble("sp", 1.0).toFloat().coerceIn(0.25f, 3f),
                            mirror = l.optBoolean("m", false),
                            size = l.optDouble("z", 1.0).toFloat().coerceIn(0.5f, 2f),
                            nickname = l.optString("n", "").take(24)
                        )
                    }
                }
                val packId = o.optString("pack", "")
                val kind0 = PetKind.of(o.optString("kind"))
                PetSettings(
                    kind = if (kind0 == PetKind.PACK && packId.isEmpty()) PetKind.GEMMY else kind0,
                    size = o.optDouble("size", 1.0).toFloat().coerceIn(SIZES.start, SIZES.endInclusive),
                    opacity = o.optDouble("opacity", 1.0).toFloat().coerceIn(OPACITIES.start, OPACITIES.endInclusive),
                    activity = o.optInt("activity", 2).coerceIn(0, 3),
                    wander = o.optBoolean("wander", true),
                    sleepAfterS = o.optInt("sleepAfter", 50).coerceAtLeast(0),
                    speech = o.optBoolean("speech", true),
                    bubbleTime = o.optDouble("bubble", 1.0).toFloat().coerceIn(0.5f, 2.5f),
                    agentReact = o.optBoolean("agent", true),
                    haptics = o.optBoolean("haptics", true),
                    effects = o.optBoolean("effects", true),
                    hideWithKeyboard = o.optBoolean("hideKb", false),
                    restAfterS = o.optInt("restAfter", 5).coerceAtLeast(0),
                    idleFps = o.optInt("idleFps", 30).coerceIn(10, 120),
                    moveFps = o.optInt("moveFps", 0).coerceIn(0, 120),
                    outside = o.optBoolean("outside", false),
                    outsideWhen = o.optInt("outsideWhen", OUTSIDE_ALWAYS).coerceIn(OUTSIDE_ALWAYS, OUTSIDE_WORKING),
                    outsideDoubleTap = o.optInt("outsideTap", TAP_NOTHING).coerceIn(TAP_NOTHING, TAP_APP),
                    looks = looks,
                    packId = packId,
                    packLooks = packLooks,
                    workAnim = o.optInt("workAnim", 1).coerceIn(0, 2)
                )
            }.getOrDefault(PetSettings())
        }
    }
}

/** Builds the art for [kind] in [look] at [d] px per dp (already times the user's size). */
internal fun createPetArt(kind: PetKind, look: PetLook, d: Float): PetArt {
    val p = look.palette.coerceIn(0, 3)
    val o = look.option(kind)
    return when (kind) {
        PetKind.GEMMY -> GemmyArt(d, p)
        PetKind.KITSU -> KitsuArt(d, p, tails = intArrayOf(1, 3, 5, 7, 9)[o.coerceIn(0, 4)])
        PetKind.FROST -> FrostArt(d, p, axe = o == 0)
        PetKind.BEEP -> BeepArt(d, p)
        PetKind.MOCHI -> MochiArt(d, p, bell = o == 0)
        PetKind.CINDER -> CinderArt(d, p)
        PetKind.MIST -> MistArt(d, p)
        PetKind.LOTL -> LotlArt(d, p)
        PetKind.PACK -> GemmyArt(d, p) // a pack needs its id: see createArtFor
    }
}

/**
 * The art for the pet in [s]: a picture pet from its pack, or a code-drawn one. A pack that is missing (deleted) or
 * still being prepared shows Gemmy meanwhile. [live]: the pet on screen (not a Settings preview): it may ask for the
 * pack to be prepared again at the size it is shown.
 */
internal fun createArtFor(s: PetSettings, d: Float, live: Boolean = true): PetArt {
    if (s.kind == PetKind.PACK) {
        val lp = ai.antigem.ui.components.pet.pack.PetPacks.load(s.packId)
        if (lp != null) return ai.antigem.ui.components.pet.pack.SpritePetArt(d, lp, s.packLook(), s.workAnim, live)
        return GemmyArt(d, 0)
    }
    return createPetArt(s.kind, s.look(), d)
}

/** Picture pet [packId] in [look] (Settings previews). */
internal fun createPackArt(packId: String, look: ai.antigem.ui.components.pet.pack.PackLook, workAnim: Int, d: Float): PetArt? =
    ai.antigem.ui.components.pet.pack.PetPacks.load(packId)?.let { ai.antigem.ui.components.pet.pack.SpritePetArt(d, it, look, workAnim, live = false) }

/** What the pet in [s] says (a picture pet: its pack's lines, AntiGem's own where it has none). */
internal fun linesFor(s: PetSettings): PetLines = if (s.kind == PetKind.PACK) packLines(s.packId, s.displayName())
else PetLines(s.kind, s.look().name(s.kind), axe = s.look().option(s.kind) == 0)

internal fun packLines(packId: String, name: String): PetLines {
    val m = ai.antigem.ui.components.pet.pack.PetPacks.load(packId)?.manifest
    return PetLines(PetKind.PACK, name, custom = m?.ext?.lines.orEmpty(), emoji = m?.ext?.emoji ?: PetKind.PACK.emoji,
        special = m?.ext?.specialLine.orEmpty())
}

/** The menu's signature-move and treat chips. */
internal class PetMenuLabels(val specialEmoji: String, val specialLabel: String, val treatEmoji: String)

internal fun menuLabelsFor(s: PetSettings): PetMenuLabels {
    if (s.kind == PetKind.PACK) {
        val ext = ai.antigem.ui.components.pet.pack.PetPacks.load(s.packId)?.manifest?.ext
        return PetMenuLabels(ext?.specialEmoji ?: PetKind.PACK.specialEmoji, ext?.specialName?.ifEmpty { null } ?: L.pets.packs.special, ext?.treat ?: PetKind.PACK.treatEmoji)
    }
    return PetMenuLabels(s.kind.specialEmoji, s.kind.specialLabel(s.look()), s.kind.treatEmoji)
}

/** What a pet says. Shared lines for everyone, plus each pet's own hello, taps, signature move and treat. */
internal class PetLines(
    private val kind: PetKind,
    private val petName: String,
    private val axe: Boolean = true,
    /** A picture pet's own lines by kind (hello, tap, work, done...): used first. */
    private val custom: Map<String, List<String>> = emptyMap(),
    private val emoji: String = kind.emoji,
    private val special: String = ""
) {
    private fun c(key: String): String? = custom[key]?.randomOrNull()?.replace("{name}", petName)

    fun name(): String = c("name") ?: L.pets.common.imName(petName, emoji)

    fun hello(): String = c("hello") ?: when (kind) {
        PetKind.GEMMY -> listOf("Hi! 👋", L.components.floatingMascot.heyThere, L.components.floatingMascot.helloFriend).random()
        PetKind.KITSU -> listOf("Hi! 👋", L.pets.kitsu.hello).random()
        PetKind.FROST -> listOf("Hi! 👋", L.pets.frost.hello).random()
        PetKind.BEEP -> listOf("Hi! 👋", L.pets.beep.hello).random()
        PetKind.MOCHI -> listOf("Hi! 👋", L.pets.mochi.hello).random()
        PetKind.CINDER -> listOf("Hi! 👋", L.pets.cinder.hello).random()
        PetKind.MIST -> listOf("Hi! 👋", L.pets.mist.hello).random()
        PetKind.LOTL -> listOf("Hi! 👋", L.pets.lotl.hello).random()
        PetKind.PACK -> listOf("Hi! 👋", L.components.floatingMascot.heyThere, L.components.floatingMascot.helloFriend).random()
    }

    fun tap(): String = c("tap") ?: (
        when (kind) {
            PetKind.GEMMY -> listOf(
                L.components.floatingMascot.heheThatTickles, L.components.floatingMascot.needAHand,
                L.components.floatingMascot.letsBuildSomethingCool, L.components.floatingMascot.bugsWhere,
                L.components.floatingMascot.youreDoingGreat, L.components.floatingMascot.coffeeBreak
            )
            PetKind.KITSU -> listOf(L.pets.kitsu.tap1, L.pets.kitsu.tap2, L.pets.kitsu.tap3, L.pets.kitsu.tap4, L.pets.kitsu.tap5)
            PetKind.FROST -> listOf(L.pets.frost.tap1, L.pets.frost.tap2, L.pets.frost.tap3, L.pets.frost.tap4, L.pets.frost.tap5)
            PetKind.BEEP -> listOf(L.pets.beep.tap1, L.pets.beep.tap2, L.pets.beep.tap3, L.pets.beep.tap4, L.pets.beep.tap5)
            PetKind.MOCHI -> listOf(L.pets.mochi.tap1, L.pets.mochi.tap2, L.pets.mochi.tap3, L.pets.mochi.tap4, L.pets.mochi.tap5)
            PetKind.CINDER -> listOf(L.pets.cinder.tap1, L.pets.cinder.tap2, L.pets.cinder.tap3, L.pets.cinder.tap4, L.pets.cinder.tap5)
            PetKind.MIST -> listOf(L.pets.mist.tap1, L.pets.mist.tap2, L.pets.mist.tap3, L.pets.mist.tap4, L.pets.mist.tap5)
            PetKind.LOTL -> listOf(L.pets.lotl.tap1, L.pets.lotl.tap2, L.pets.lotl.tap3, L.pets.lotl.tap4, L.pets.lotl.tap5)
            PetKind.PACK -> listOf(L.components.floatingMascot.heheThatTickles, L.components.floatingMascot.needAHand, L.components.floatingMascot.youreDoingGreat)
        } + name()
        ).random()

    fun special(): String = c("special") ?: when (kind) {
        PetKind.GEMMY -> L.pets.gemmy.specialLine
        PetKind.KITSU -> L.pets.kitsu.specialLine
        PetKind.FROST -> if (axe) L.pets.frost.specialLine else L.pets.frost.specialLineNoAxe
        PetKind.BEEP -> L.pets.beep.specialLine
        PetKind.MOCHI -> L.pets.mochi.specialLine
        PetKind.CINDER -> L.pets.cinder.specialLine
        PetKind.MIST -> L.pets.mist.specialLine
        PetKind.LOTL -> L.pets.lotl.specialLine
        PetKind.PACK -> special.ifEmpty { "✨" }
    }

    /** The second half of a two-part move (the ghost coming back, the bubble popping). */
    fun special2(): String = when (kind) {
        PetKind.MIST -> L.pets.mist.specialLine2
        PetKind.LOTL -> L.pets.lotl.pop
        else -> special()
    }

    fun eat(): String = c("eat") ?: listOf(
        L.pets.common.yum,
        when (kind) {
            PetKind.GEMMY -> L.pets.gemmy.eat
            PetKind.KITSU -> L.pets.kitsu.eat
            PetKind.FROST -> L.pets.frost.eat
            PetKind.BEEP -> L.pets.beep.eat
            PetKind.MOCHI -> L.pets.mochi.eat
            PetKind.CINDER -> L.pets.cinder.eat
            PetKind.MIST -> L.pets.mist.eat
            PetKind.LOTL -> L.pets.lotl.eat
            PetKind.PACK -> L.pets.common.yum
        }
    ).random()

    fun work(): String = c("work") ?: listOf(
        L.components.floatingMascot.onIt, "Thinking… 🤔", L.components.floatingMascot.agentIsCooking,
        when (kind) {
            PetKind.GEMMY -> L.components.floatingMascot.onIt
            PetKind.KITSU -> L.pets.kitsu.work
            PetKind.FROST -> L.pets.frost.work
            PetKind.BEEP -> L.pets.beep.work
            PetKind.MOCHI -> L.pets.mochi.work
            PetKind.CINDER -> L.pets.cinder.work
            PetKind.MIST -> L.pets.mist.work
            PetKind.LOTL -> L.pets.lotl.work
            PetKind.PACK -> L.components.floatingMascot.onIt
        }
    ).random()

    fun grab(): String = c("grab") ?: listOf("Woah! 😲", L.components.floatingMascot.whereAreWeGoing, L.components.floatingMascot.upWeGo, L.components.floatingMascot.carefulWithMe).random()
    fun fling(): String = c("fling") ?: listOf("Wheeee! 🚀", "Yaaay! 🎢", L.components.floatingMascot.woohoo).random()
    fun ouch(): String = c("ouch") ?: listOf("Ouch! 💫", L.components.floatingMascot.oof, "Bonk! 🤕").random()
    fun dizzy(): String = c("dizzy") ?: listOf(L.components.floatingMascot.woahDizzy, L.components.floatingMascot.theRoomIsSpinning).random()
    fun angry(): String = c("angry") ?: listOf(L.components.floatingMascot.heyStopPoking, L.components.floatingMascot.grrThatsEnough).random()
    fun wake(): String = c("wake") ?: listOf(L.components.floatingMascot.huhImAwake, L.components.floatingMascot.fiveMoreMinutes, L.components.floatingMascot.whaOhHi).random()
    fun done(): String = c("done") ?: listOf("Done! ✨", L.components.floatingMascot.taDa, L.components.floatingMascot.allFinished).random()
    fun dance(): String = c("dance") ?: L.components.floatingMascot.letsDance
    fun nap(): String = c("nap") ?: L.components.floatingMascot.napTime
    fun bye(): String = c("bye") ?: L.components.floatingMascot.byeBye
    /** A chat waits for the user ([appLine] is the app's own "X needs you"). */
    fun waiting(chatTitle: String, appLine: String): String = c("waiting")?.replace("{chat}", chatTitle) ?: appLine
    fun failed(line: String): String = c("error") ?: line

    companion object {
        val EMPTY get() = PetLines(PetKind.GEMMY, "Gemmy")
    }
}
