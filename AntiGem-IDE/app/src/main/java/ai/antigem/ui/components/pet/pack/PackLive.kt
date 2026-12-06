package ai.antigem.ui.components.pet.pack

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import ai.antigem.data.attention.AttentionHub
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArraySet

/**
 * When picture pets show only still frames: Android's Battery Saver, "Remove animations" (animator scale 0), or the phone
 * running hot (thermal status severe or worse). Cheap to read every frame change: system values are cached and
 * refreshed by broadcasts / listeners (the animator scale at most every 5 s below Android 13).
 */
internal object PackPower {
    @Volatile private var saver = false
    @Volatile private var hot = false
    @Volatile private var noAnim = false
    @Volatile private var animCheckedAt = 0L
    private var started = false
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        val pm = app.getSystemService(PowerManager::class.java) ?: return
        saver = pm.isPowerSaveMode
        runCatching {
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    saver = pm.isPowerSaveMode
                    changed()
                }
            }, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        }
        if (Build.VERSION.SDK_INT >= 29) runCatching {
            hot = pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
            pm.addThermalStatusListener { s ->
                hot = s >= PowerManager.THERMAL_STATUS_SEVERE
                changed()
            }
        }
        if (Build.VERSION.SDK_INT >= 33) runCatching {
            noAnim = !ValueAnimator.areAnimatorsEnabled()
            ValueAnimator.registerDurationScaleChangeListener { scale ->
                noAnim = scale == 0f
                changed()
            }
        }
    }

    private fun changed() = Handler(Looper.getMainLooper()).post { listeners.forEach { it() } }

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }

    /** Still frames only now. */
    fun still(): Boolean {
        if (Build.VERSION.SDK_INT in 26..32) {
            val now = SystemClock.uptimeMillis()
            if (now - animCheckedAt > 5000) {
                animCheckedAt = now
                noAnim = !ValueAnimator.areAnimatorsEnabled()
            }
        }
        return saver || hot || noAnim
    }

    /** Why (for Settings): null when animating normally. */
    fun reason(): String? = when {
        saver -> "saver"
        noAnim -> "animations"
        hot -> "hot"
        else -> null
    }
}

/**
 * What the agents are doing, for the picture pets' states (dsh-Go's reduction): how many chats run (working tiers
 * 1 / 2 / 3+), how many of them run subagents (juggling), whether any is past thinking into tools (working), and
 * whether one compacts its context (sweeping). From AttentionHub's chat states; listeners hear about changes on the
 * main thread so a resting pet wakes up for them.
 */
internal object PackSignals {
    @Volatile var running = 0
        private set
    @Volatile var subagents = 0
        private set
    @Volatile var tools = false
        private set
    @Volatile var compacting = false
        private set
    private var started = false
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun start() {
        if (started) return
        started = true
        PetPacks.scope.launch {
            AttentionHub.chats.collect { chats ->
                var run = 0
                var sub = 0
                var tool = false
                var compact = false
                for (c in chats.values) {
                    if (c.state != AttentionHub.WORKING) continue
                    // Teams feeds the pet its own way: its members' chats are not counted here
                    if (ai.antigem.data.agent.HiddenChats.isQuiet(c.id)) continue
                    run++
                    val step = c.step ?: continue
                    when {
                        step.kind == "agent" -> sub++
                        step.text.contains("compact", ignoreCase = true) -> compact = true
                        step.kind != "plan" -> tool = true
                    }
                }
                if (run != running || sub != subagents || tool != tools || compact != compacting) {
                    running = run
                    subagents = sub
                    tools = tool
                    compacting = compact
                    Handler(Looper.getMainLooper()).post { listeners.forEach { it() } }
                }
            }
        }
    }

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
}

/**
 * pet_play and Settings' "Try it" chips: a state, reaction, move or animation to show on the live pets for a while.
 * Each SpritePetArt picks the newest command up on its next step.
 */
internal object PackRemote {
    class Command(val what: String, val ms: Long, val seq: Long, val at: Long)

    @Volatile var last: Command? = null
        private set
    private var seq = 0L
    private val listeners = CopyOnWriteArraySet<(Command) -> Unit>()

    fun play(what: String, ms: Long) {
        val c = Command(what, ms.coerceIn(300, 60_000), ++seq, SystemClock.uptimeMillis())
        last = c
        Handler(Looper.getMainLooper()).post { listeners.forEach { it(c) } }
    }

    fun listen(l: (Command) -> Unit) { listeners += l }
    fun unlisten(l: (Command) -> Unit) { listeners -= l }
    val hasListeners: Boolean get() = listeners.isNotEmpty()
}
