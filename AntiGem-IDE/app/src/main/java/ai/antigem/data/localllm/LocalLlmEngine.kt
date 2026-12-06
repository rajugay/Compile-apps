package ai.antigem.data.localllm

import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Runs the On-device agent's models with LiteRT-LM (what Google AI Edge Gallery uses): one model loaded at a time, on
 * the GPU unless the user picked the CPU (or the GPU fails).
 *
 * The native library is not in the APK: the bridge downloads it (pkg/localllm) and it is loaded here with System.load.
 * LiteRT-LM's own loader checks whether the library is already loaded before it looks in the APK, so this is enough.
 *
 * Speed comes from keeping conversations: LiteRT-LM keeps a conversation's tokens (its KV cache) between messages.
 * [generate] compares the chat with what a kept conversation already has and sends only the new message; a
 * conversation is rebuilt only when the history changed (an edit, a regenerated answer, a compaction…).
 */
object LocalLlmEngine {
    private const val TAG = "LocalLlmEngine"

    /** How long a loaded model stays in memory without requests. */
    private const val IDLE_UNLOAD_MS = 10 * 60_000L

    /** Kept conversations per loaded model (the open chat, and e.g. a compaction beside it). */
    private const val MAX_SLOTS = 2

    /** What the engine is doing, for the settings page. */
    data class State(val loadedModel: String? = null, val backend: String? = null, val loading: String? = null, val error: String? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** One message of the chat: [role] "user" or "assistant"; [images]: TGA-encoded images (see [encodeImage]). */
    data class ChatMessage(val role: String, val text: String, val images: List<ByteArray> = emptyList()) {
        /** For comparing what a conversation already has with the chat (the saved text may be trimmed). */
        val key: String get() = role + "\u0000" + text.trim() + "\u0000" + images.joinToString(",") { it.contentHashCode().toString() }
    }

    data class Request(
        val model: LocalLlmModel,
        val runtimePath: String,
        val backend: String,
        val system: String,
        val messages: List<ChatMessage>,
        val temperature: Double?,
        val topP: Double?,
        val maxTokens: Int?,
        val topK: Int? = null,
        /** Let models that can (Gemma 4) think before answering; the thinking streams to [Sink.onThought]. */
        val thinking: Boolean = false,
        /** Keeps this chat's conversation apart from others (the chat id). */
        val slotId: String? = null,
        /** The chat has images: the model is loaded with its vision part (more memory). */
        val vision: Boolean = false
    )

    /** What the model produces, as it streams. */
    interface Sink {
        fun onText(delta: String)
        fun onThought(delta: String)
    }

    /** [totalTokens]: what the conversation holds now (its share of the context), 0 when not known (a stopped answer). */
    data class Result(val text: String, val completionTokens: Int, val totalTokens: Int = 0, val thought: String = "")

    class ContextOverflowException(message: String) : Exception(message)

    private class Slot(val key: String, val conversation: Conversation, var consumed: List<String>, var lastUsed: Long)

    /** [backend]: what the user picked; [used]: what runs it (the CPU when the GPU failed). */
    private class Loaded(val engine: Engine, val modelPath: String, val context: Int, val backend: String, val used: String, val vision: Boolean) {
        val slots = mutableListOf<Slot>()
    }

    private val lock = ReentrantLock()
    @Volatile private var loaded: Loaded? = null
    /** Stop was pressed while a model was loading: it is closed as soon as the load returns. */
    @Volatile private var stopLoading = false
    private var runtimeLoaded: String? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var idleJob: Job? = null

    private fun loadRuntime(path: String) {
        if (runtimeLoaded != null) return
        val f = File(path)
        require(f.isFile) { "The LiteRT-LM runtime is not downloaded (Settings → On-device)." }
        System.load(f.absolutePath)
        runtimeLoaded = f.absolutePath
    }

    /** The engine for [req]'s model, loading it (and unloading another) when needed. The caller holds [lock]. */
    private fun engineFor(req: Request): Loaded {
        val path = req.model.path ?: error("${req.model.name} is not downloaded")
        loaded?.let { if (it.modelPath == path && it.context == req.model.context && it.backend == req.backend && (it.vision || !req.vision)) return it }
        unloadLocked()
        loadRuntime(req.runtimePath)
        _state.value = State(loading = req.model.name)
        stopLoading = false
        fun create(backend: String): Engine {
            val config = EngineConfig(
                modelPath = path,
                backend = if (backend == "cpu") Backend.CPU() else Backend.GPU(),
                // the vision part runs on the GPU (Google's Gallery does the same: it must for Gemma 3n)
                visionBackend = if (req.vision) Backend.GPU() else null,
                maxNumTokens = req.model.context,
                cacheDir = null
            )
            val engine = Engine(config)
            engine.initialize()
            // Stop while loading: a load can't be interrupted, so the model is dropped right after it
            if (stopLoading) {
                runCatching { engine.close() }
                _state.value = State()
                throw java.util.concurrent.CancellationException("Loading stopped")
            }
            return engine
        }
        val started = System.currentTimeMillis()
        val (engine, used) = try {
            create(req.backend) to req.backend
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (req.backend != "gpu") {
                _state.value = State(error = e.message)
                throw e
            }
            // some GPUs (or drivers) can't run a model: the CPU is slower but works
            Log.w(TAG, "GPU load failed, falling back to the CPU", e)
            try {
                create("cpu") to "cpu (GPU failed)"
            } catch (e2: Exception) {
                _state.value = State(error = e2.message)
                throw e2
            }
        }
        Log.i(TAG, "Loaded ${req.model.id} on $used in ${System.currentTimeMillis() - started} ms (context ${req.model.context})")
        return Loaded(engine, path, req.model.context, req.backend, used, req.vision).also {
            loaded = it
            _state.value = State(loadedModel = req.model.name, backend = used)
        }
    }

    private fun unloadLocked() {
        val l = loaded ?: return
        loaded = null
        l.slots.forEach { runCatching { it.conversation.close() } }
        l.slots.clear()
        runCatching { l.engine.close() }
        _state.value = State()
    }

    /**
     * Frees the model's memory (after the running answer, if any; never blocks the caller). [modelPath]: only when that
     * model is the loaded one. A model still loading is dropped as soon as its load returns.
     */
    fun unload(modelPath: String? = null) {
        if (_state.value.loading != null) stopLoading = true
        scope.launch {
            lock.withLock {
                if (modelPath == null || loaded?.modelPath == modelPath) unloadLocked()
            }
        }
    }

    /** [model] is loaded now (same file and context size). */
    fun isLoaded(model: LocalLlmModel): Boolean = loaded?.let { it.modelPath == model.path && it.context == model.context } == true

    /**
     * [image] (JPEG, PNG…) as LiteRT-LM reads images: uncompressed 32-bit TGA, as Google's Gallery app sends them,
     * shrunk to at most [maxSide] pixels. Null when it can't be decoded.
     */
    fun encodeImage(image: ByteArray, maxSide: Int = 1024): ByteArray? {
        var bmp = android.graphics.BitmapFactory.decodeByteArray(image, 0, image.size) ?: return null
        val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
        if (scale < 1f) {
            bmp = android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        }
        if (bmp.config != android.graphics.Bitmap.Config.ARGB_8888) bmp = bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false) ?: return null
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val tga = ByteArray(20 + w * h * 4)
        tga[0] = 2 // id length 2 (padding, so the pixels start aligned)
        tga[2] = 2 // uncompressed true-color
        tga[12] = (w and 0xFF).toByte(); tga[13] = ((w shr 8) and 0xFF).toByte()
        tga[14] = (h and 0xFF).toByte(); tga[15] = ((h shr 8) and 0xFF).toByte()
        tga[16] = 32 // bits per pixel
        tga[17] = 0x28 // top-down, 8 alpha bits
        val buffer = java.nio.ByteBuffer.wrap(tga).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.position(20)
        buffer.asIntBuffer().put(pixels) // ARGB ints, little endian: B G R A
        return tga
    }

    private fun scheduleIdleUnload() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_UNLOAD_MS)
            if (lock.tryLock()) try { unloadLocked() } finally { lock.unlock() }
        }
    }

    /** Loads [req]'s model ahead of the first message (the first load on the GPU takes a few seconds). */
    fun warmUp(req: Request) {
        scope.launch {
            runCatching { lock.withLock { engineFor(req) } }.onFailure { Log.w(TAG, "warm up failed", it) }
            scheduleIdleUnload()
        }
    }

    /**
     * Answers the chat's last user message: blocks until the model finished (or [cancel] stopped it), streaming into
     * [sink]. One request runs at a time; others wait.
     */
    fun generate(req: Request, sink: Sink): Result = lock.withLock {
        idleJob?.cancel()
        try {
            generateLocked(req, sink)
        } finally {
            scheduleIdleUnload()
        }
    }

    private fun generateLocked(req: Request, sink: Sink): Result {
        val l = engineFor(req)
        val pending = req.messages.lastOrNull()?.takeIf { it.role == "user" }
            ?: error("The chat has no new message for the model")
        val history = req.messages.dropLast(1)
        val key = slotKey(req)
        val historyKeys = history.map { it.key }

        var slot = l.slots.firstOrNull { it.key == key && it.consumed == historyKeys }
        if (slot == null) {
            // a new chat, or the history changed: start the conversation over with the history as its first messages
            l.slots.firstOrNull { it.key == key }?.let { old -> runCatching { old.conversation.close() }; l.slots.remove(old) }
            while (l.slots.size >= MAX_SLOTS) {
                val oldest = l.slots.minBy { it.lastUsed }
                runCatching { oldest.conversation.close() }
                l.slots.remove(oldest)
            }
            val conv = l.engine.createConversation(
                ConversationConfig(
                    systemInstruction = req.system.takeIf { it.isNotBlank() }?.let { Contents.of(it) },
                    initialMessages = history.map { m ->
                        if (m.role == "assistant") Message.model(if (m.text.isBlank()) Contents.of(emptyList<Content>()) else Contents.of(m.text))
                        else userMessage(m)
                    },
                    samplerConfig = SamplerConfig(
                        topK = req.topK?.takeIf { it > 0 } ?: req.model.top_k.takeIf { it > 0 } ?: 40,
                        topP = req.topP ?: req.model.top_p.takeIf { it > 0 } ?: 0.95,
                        temperature = req.temperature ?: req.model.temperature.takeIf { it > 0 } ?: 0.8
                    )
                )
            )
            slot = Slot(key, conv, historyKeys, System.currentTimeMillis())
            l.slots.add(slot)
        }
        slot.lastUsed = System.currentTimeMillis()

        val text = StringBuilder()
        val thoughts = StringBuilder()
        var chunks = 0
        val done = java.util.concurrent.CountDownLatch(1)
        var failure: Throwable? = null
        val conv = slot.conversation
        conv.sendMessageAsync(
            userMessage(pending),
            object : MessageCallback {
                override fun onMessage(message: Message) {
                    val delta = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                    val thought = message.channels["thought"]
                    if (!thought.isNullOrEmpty()) {
                        thoughts.append(thought)
                        sink.onThought(thought)
                    }
                    if (delta.isNotEmpty()) {
                        chunks++
                        text.append(delta)
                        sink.onText(delta)
                    }
                }

                override fun onDone() = done.countDown()

                override fun onError(throwable: Throwable) {
                    failure = throwable
                    done.countDown()
                }
            },
            mapOf("enable_thinking" to req.thinking),
            maxOutputToken = req.maxTokens?.takeIf { it > 0 }
        )
        done.await()
        val err = failure
        if (err != null) {
            // the conversation may hold half an answer now: never reuse it
            runCatching { conv.close() }
            l.slots.remove(slot)
            if (err is java.util.concurrent.CancellationException) return Result(text.toString(), chunks, thought = thoughts.toString())
            val msg = err.message.orEmpty()
            if (Regex("(?i)too long|exceed|max(imum)?[_ ]?(num)?[_ ]?tokens|context").containsMatchIn(msg)) {
                throw ContextOverflowException("The chat no longer fits in the model's ${l.context}-token context. ($msg)")
            }
            throw IllegalStateException(msg.ifBlank { "The model stopped with an error" }, err)
        }
        slot.consumed = historyKeys + pending.key + ChatMessage("assistant", text.toString()).key
        val total = runCatching { conv.getTokenCount() }.getOrDefault(0)
        return Result(text.toString(), chunks.coerceAtLeast(1), total, thoughts.toString())
    }

    /** A user message: its images first, then its text (the order Google's Gallery app uses). */
    private fun userMessage(m: ChatMessage): Message =
        if (m.images.isEmpty()) Message.user(m.text)
        else Message.user(Contents.of(m.images.map { Content.ImageBytes(it) } + listOfNotNull(m.text.takeIf { it.isNotBlank() }?.let { Content.Text(it) })))

    /** The sampler is fixed when a conversation is made, so a changed setting starts a new one. */
    private fun slotKey(req: Request): String =
        req.slotId.orEmpty() + "|" + req.model.id + "|" + req.model.context + "|" + req.system.hashCode() + "|" +
            req.temperature + "|" + req.topP + "|" + req.topK

    /** Closes the kept conversation of [slotId] (a deleted or compacted chat). */
    fun forget(slotId: String) {
        scope.launch {
            lock.withLock {
                val l = loaded ?: return@withLock
                l.slots.filter { it.key.startsWith("$slotId|") }.forEach { runCatching { it.conversation.close() }; l.slots.remove(it) }
            }
        }
    }

    /** Stops the answer being written, or the model being loaded for it (the chat's stop button). */
    fun cancel() {
        if (_state.value.loading != null) stopLoading = true
        val l = loaded ?: return
        l.slots.toList().forEach { runCatching { it.conversation.cancelProcess() } }
    }
}
