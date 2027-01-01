package com.quizkey.app.ai

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.net.URI

enum class AiProvider(val displayName: String, val defaultEndpoint: String, val defaultModel: String) {
    OPENAI_COMPATIBLE(
        displayName = "OpenAI-Compatible",
        defaultEndpoint = "https://api.openai.com/v1/chat/completions",
        defaultModel = "gpt-4o-mini"
    ),
    ANTHROPIC(
        displayName = "Anthropic Claude",
        defaultEndpoint = "https://api.anthropic.com/v1/messages",
        defaultModel = "claude-sonnet-4-20250514"
    ),
    GEMINI(
        displayName = "Google Gemini",
        defaultEndpoint = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent",
        defaultModel = "gemini-2.0-flash"
    )
}

data class AiSettings(
    val provider: AiProvider = AiProvider.GEMINI,
    val apiKey: String = "",
    val endpoint: String = AiProvider.GEMINI.defaultEndpoint,
    val model: String = AiProvider.GEMINI.defaultModel,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 90_000,
    val maxRetries: Int = 2,
    val baseRetryDelayMs: Long = 1_000L
)

/**
 * Stores AI API credentials securely using AndroidX EncryptedSharedPreferences
 * (backed by Android Keystore). Reports encryption status honestly if Keystore
 * initialization fails on an unusual device.
 */
object AiConfigStore {
    private const val PREF_FILE = "quiz_key_secure_prefs"
    private const val KEY_PROVIDER = "ai_provider"
    private const val KEY_API_KEY = "ai_api_key"
    private const val KEY_ENDPOINT = "ai_endpoint"
    private const val KEY_MODEL = "ai_model"
    private const val KEY_CONNECT_TIMEOUT = "ai_connect_timeout_ms"
    private const val KEY_READ_TIMEOUT = "ai_read_timeout_ms"
    private const val KEY_MAX_RETRIES = "ai_max_retries"
    private const val KEY_RETRY_DELAY = "ai_retry_delay_ms"

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    @Volatile
    var isEncryptedStorageActive: Boolean = true
        private set

    private fun prefs(context: Context): SharedPreferences {
        return cachedPrefs ?: synchronized(this) {
            cachedPrefs ?: runCatching {
                val masterKey = MasterKey.Builder(context.applicationContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                isEncryptedStorageActive = true
                EncryptedSharedPreferences.create(
                    context.applicationContext,
                    PREF_FILE,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            }.getOrElse {
                isEncryptedStorageActive = false
                context.applicationContext.getSharedPreferences(PREF_FILE + "_fallback", Context.MODE_PRIVATE)
            }.also { cachedPrefs = it }
        }
    }

    /**
     * Validates provider configuration before sending any network request.
     * Returns null when valid, or a user-facing error message otherwise.
     */
    fun validateSettings(settings: AiSettings): String? {
        if (settings.apiKey.isBlank()) return "API key is missing. Configure it in Settings."
        if (settings.model.isBlank()) return "Model name is required."
        if (settings.endpoint.isBlank()) return "Endpoint URL is required."

        val uri = runCatching { URI(settings.endpoint.trim()) }.getOrNull()
            ?: return "Endpoint URL is malformed."
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase() ?: ""
        val isLocalhost = host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2"
        if (scheme != "https" && !(scheme == "http" && isLocalhost)) {
            return "Endpoint URL must use HTTPS (HTTP is only allowed for localhost endpoints)."
        }
        if (settings.connectTimeoutMs !in 1_000..120_000) {
            return "Connect timeout must be between 1s and 120s."
        }
        if (settings.readTimeoutMs !in 5_000..300_000) {
            return "Read timeout must be between 5s and 300s."
        }
        if (settings.maxRetries !in 0..5) {
            return "Max retries must be between 0 and 5."
        }
        return null
    }

    fun load(context: Context): AiSettings {
        val p = prefs(context)
        val provider = runCatching {
            AiProvider.valueOf(p.getString(KEY_PROVIDER, AiProvider.GEMINI.name) ?: AiProvider.GEMINI.name)
        }.getOrDefault(AiProvider.GEMINI)
        return AiSettings(
            provider = provider,
            apiKey = p.getString(KEY_API_KEY, "") ?: "",
            endpoint = p.getString(KEY_ENDPOINT, provider.defaultEndpoint) ?: provider.defaultEndpoint,
            model = p.getString(KEY_MODEL, provider.defaultModel) ?: provider.defaultModel,
            connectTimeoutMs = p.getInt(KEY_CONNECT_TIMEOUT, 15_000),
            readTimeoutMs = p.getInt(KEY_READ_TIMEOUT, 90_000),
            maxRetries = p.getInt(KEY_MAX_RETRIES, 2),
            baseRetryDelayMs = p.getLong(KEY_RETRY_DELAY, 1_000L)
        )
    }

    fun save(context: Context, settings: AiSettings) {
        prefs(context).edit()
            .putString(KEY_PROVIDER, settings.provider.name)
            .putString(KEY_API_KEY, settings.apiKey.trim())
            .putString(KEY_ENDPOINT, settings.endpoint.trim())
            .putString(KEY_MODEL, settings.model.trim())
            .putInt(KEY_CONNECT_TIMEOUT, settings.connectTimeoutMs.coerceIn(1_000, 120_000))
            .putInt(KEY_READ_TIMEOUT, settings.readTimeoutMs.coerceIn(5_000, 300_000))
            .putInt(KEY_MAX_RETRIES, settings.maxRetries.coerceIn(0, 5))
            .putLong(KEY_RETRY_DELAY, settings.baseRetryDelayMs.coerceIn(200L, 10_000L))
            .apply()
    }
}
