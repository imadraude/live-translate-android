package ua.livetranslate.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

import java.util.Locale

data class Status(
    val active: Boolean = false,
    val paused: Boolean = false,
    val message: String = "",
    val caption: String = "",
    val mixer: String = "",
    val sourceLabel: String = ""
)

fun languageNameRes(code: String): Int? = when (code) {
    "uk" -> R.string.lang_uk
    "en" -> R.string.lang_en
    "pl" -> R.string.lang_pl
    "de" -> R.string.lang_de
    "fr" -> R.string.lang_fr
    "es" -> R.string.lang_es
    "it" -> R.string.lang_it
    "pt" -> R.string.lang_pt
    "nl" -> R.string.lang_nl
    "sv" -> R.string.lang_sv
    "cs" -> R.string.lang_cs
    "ro" -> R.string.lang_ro
    "tr" -> R.string.lang_tr
    "ja" -> R.string.lang_ja
    "ko" -> R.string.lang_ko
    "zh" -> R.string.lang_zh
    else -> null
}

class App : Application() {
    val options = MutableStateFlow(Options())
    val status = MutableStateFlow(Status())
    private val prefs by lazy { getSharedPreferences("translation", MODE_PRIVATE) }
    val hasKey get() = prefs.contains("secret")

    override fun onCreate() {
        super.onCreate()
        status.value = Status(message = getString(R.string.status_ready))
        val defaultLang = Locale.getDefault().language.takeIf { it in languageCodes } ?: "en"
        with(prefs) {
            if (contains("package")) edit { remove("package") }
            val lang = (getString("lang", defaultLang) ?: defaultLang).takeIf { it in languageCodes } ?: defaultLang
            val model = (getString("model", models.first()) ?: models.first()).takeIf { it in models } ?: models.first()
            val voice = (getString("voice", "") ?: "").takeIf { it in voices } ?: ""
            val instruction = (getString("instruction", "") ?: "").trim().take(MAX_INSTRUCTION_CHARS)
            val original = getFloat("original", .2f).coerceIn(.05f, 1f)
            val underVoice = getFloat("underVoice", .08f).coerceIn(.05f, original)
            options.value = Options(
                language = lang,
                model = model,
                voice = voice,
                instruction = instruction,
                spoken = getBoolean("spoken", true),
                captions = getBoolean("captions", true),
                bubble = getBoolean("bubble", true),
                volume = getFloat("volume", 1f).coerceIn(0f, 1f),
                font = getFloat("font", 19f).coerceIn(14f, 34f),
                opacity = getFloat("opacity", .78f).coerceIn(0f, 1f),
                original = original,
                duck = getBoolean("duck", true),
                underVoice = underVoice
            )
        }
    }

    fun update(o: Options, persist: Boolean = true) {
        options.value = o
        if (persist) persist(o)
    }

    fun persist(o: Options = options.value) {
        prefs.edit {
            putString("lang", o.language)
            putString("model", o.model)
            putString("voice", o.voice)
            putString("instruction", o.instruction.trim().take(MAX_INSTRUCTION_CHARS))
            putBoolean("spoken", o.spoken)
            putBoolean("captions", o.captions)
            putBoolean("bubble", o.bubble)
            putFloat("volume", o.volume)
            putFloat("font", o.font)
            putFloat("opacity", o.opacity)
            putFloat("original", o.original)
            putBoolean("duck", o.duck)
            putFloat("underVoice", o.underVoice)
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun secret(): SecretKey {
        val store = keyStore()
        (store.getKey("gemini", null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                "gemini",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    fun saveKey(key: String) {
        if (key.isEmpty()) {
            prefs.edit { remove("secret") }
            runCatching { keyStore().deleteEntry("gemini") }
            return
        }
        require(key.all { it.code in 33..126 })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret())
        val bytes = cipher.iv + cipher.doFinal(key.toByteArray())
        prefs.edit { putString("secret", Base64.getEncoder().encodeToString(bytes)) }
    }

    fun readKey(): String {
        val encoded = prefs.getString("secret", null)
        require(!encoded.isNullOrEmpty()) { "Missing secret key" }
        val bytes = Base64.getDecoder().decode(encoded)
        require(bytes.size > 12) { "Corrupted secret key" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, bytes, 0, 12))
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }
}

val Context.app get() = applicationContext as App
fun Context.command(action: String) {
    if (app.status.value.active) startService(Intent(this, TranslateService::class.java).setAction(action))
}
