package ua.livetranslate.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.flow.MutableStateFlow
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Status(val active: Boolean = false, val paused: Boolean = false,
                  val message: String = "Готовий до запуску", val caption: String = "", val mixer: String = "", val sourceLabel: String = "")

class App : Application() {
    val options = MutableStateFlow(Options())
    val status = MutableStateFlow(Status())
    private val prefs by lazy { getSharedPreferences("translation", MODE_PRIVATE) }
    val hasKey get() = prefs.contains("secret")

    override fun onCreate() {
        super.onCreate()
        with(prefs) {
            if (contains("package")) edit().remove("package").apply()
            options.value = Options(getString("lang", "uk")!!,
                getString("model", models.first())!!, getString("voice", "")!!,
                getBoolean("spoken", true), getBoolean("captions", true), getBoolean("bubble", true),
                getFloat("volume", 1f), getFloat("font", 19f), getFloat("opacity", .78f),
                getFloat("original", .2f), getBoolean("duck", true), getFloat("underVoice", .08f))
        }
    }

    fun update(o: Options) {
        options.value = o
        prefs.edit().putString("lang", o.language)
            .putString("model", o.model).putString("voice", o.voice)
            .putBoolean("spoken", o.spoken).putBoolean("captions", o.captions)
            .putBoolean("bubble", o.bubble).putFloat("volume", o.volume)
            .putFloat("font", o.font).putFloat("opacity", o.opacity)
            .putFloat("original", o.original).putBoolean("duck", o.duck)
            .putFloat("underVoice", o.underVoice).apply()
    }

    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("gemini", null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder("gemini",
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        return generator.generateKey()
    }

    fun saveKey(key: String) {
        if (key.isEmpty()) {
            prefs.edit().remove("secret").apply()
            return
        }
        require(key.all { it.code in 33..126 })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret())
        val bytes = cipher.iv + cipher.doFinal(key.toByteArray())
        prefs.edit().putString("secret", Base64.getEncoder().encodeToString(bytes)).apply()
    }

    fun readKey(): String {
        val bytes = Base64.getDecoder().decode(prefs.getString("secret", "")!!)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, bytes, 0, 12))
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }
}

val Context.app get() = applicationContext as App
fun Context.command(action: String) {
    if (app.status.value.active) startService(Intent(this, TranslateService::class.java).setAction(action))
}
