package ai.antigem.data.agent.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * How the Local agent (on-device models) chats. A null sampling value means "the model's own default" (from Google's
 * model list). The context size of each model is kept by the bridge (it is also OpenCode's), see LocalLlmBridgeClient.
 */
data class LocalChatSettings(
    /** What the model reads before every chat. Nothing else is added: no app context, no memory, no tools. */
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    /** Randomness, 0 (focused) … 2 (wild). */
    val temperature: Double? = null,
    /** Each word is picked from the K likeliest ones. */
    val topK: Int? = null,
    /** Each word is picked from the likeliest ones that together reach P. */
    val topP: Double? = null,
    /** Longest answer in tokens; 0 = until the context is full. */
    val maxOutput: Int = 2048,
    /** Let a model that can (Gemma 4) reason before it answers. */
    val thinking: Boolean = false,
    /** Summarize older messages by itself when the chat fills [compactAtPercent] of the context. */
    val autoCompact: Boolean = true,
    val compactAtPercent: Int = 80
) {
    companion object {
        const val DEFAULT_SYSTEM_PROMPT = "You are a helpful assistant running on the user's phone. Answer clearly and concisely."
    }
}

class LocalAgentPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("local_agent_prefs", Context.MODE_PRIVATE)

    private val _model = MutableStateFlow(prefs.getString(KEY_MODEL, "").orEmpty())
    /** The model id for new chats (blank = the first downloaded one). */
    val model: StateFlow<String> = _model.asStateFlow()

    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<LocalChatSettings> = _settings.asStateFlow()

    private fun read() = LocalChatSettings(
        systemPrompt = prefs.getString(KEY_SYSTEM, null) ?: LocalChatSettings.DEFAULT_SYSTEM_PROMPT,
        temperature = prefs.getFloat(KEY_TEMPERATURE, -1f).takeIf { it >= 0f }?.toDouble(),
        topK = prefs.getInt(KEY_TOP_K, -1).takeIf { it > 0 },
        topP = prefs.getFloat(KEY_TOP_P, -1f).takeIf { it > 0f }?.toDouble(),
        maxOutput = prefs.getInt(KEY_MAX_OUTPUT, 2048),
        thinking = prefs.getBoolean(KEY_THINKING, false),
        autoCompact = prefs.getBoolean(KEY_AUTO_COMPACT, true),
        compactAtPercent = prefs.getInt(KEY_COMPACT_AT, 80)
    )

    fun setModel(id: String) {
        prefs.edit().putString(KEY_MODEL, id).apply()
        _model.value = id
    }

    fun update(change: (LocalChatSettings) -> LocalChatSettings) {
        val s = change(_settings.value)
        prefs.edit()
            .putString(KEY_SYSTEM, s.systemPrompt)
            .putFloat(KEY_TEMPERATURE, s.temperature?.toFloat() ?: -1f)
            .putInt(KEY_TOP_K, s.topK ?: -1)
            .putFloat(KEY_TOP_P, s.topP?.toFloat() ?: -1f)
            .putInt(KEY_MAX_OUTPUT, s.maxOutput)
            .putBoolean(KEY_THINKING, s.thinking)
            .putBoolean(KEY_AUTO_COMPACT, s.autoCompact)
            .putInt(KEY_COMPACT_AT, s.compactAtPercent.coerceIn(50, 95))
            .apply()
        _settings.value = s.copy(compactAtPercent = s.compactAtPercent.coerceIn(50, 95))
    }

    companion object {
        private const val KEY_MODEL = "model"
        private const val KEY_SYSTEM = "system_prompt"
        private const val KEY_TEMPERATURE = "temperature"
        private const val KEY_TOP_K = "top_k"
        private const val KEY_TOP_P = "top_p"
        private const val KEY_MAX_OUTPUT = "max_output"
        private const val KEY_THINKING = "thinking"
        private const val KEY_AUTO_COMPACT = "auto_compact"
        private const val KEY_COMPACT_AT = "compact_at"

        @Volatile private var instance: LocalAgentPreferences? = null

        /** One instance for the app (the chat backend and Settings share it). */
        fun get(context: Context): LocalAgentPreferences =
            instance ?: synchronized(this) { instance ?: LocalAgentPreferences(context).also { instance = it } }
    }
}
