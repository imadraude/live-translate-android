package ua.livetranslate.app

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.*

data class Source(val label: String, val uid: Int)

@Suppress("DEPRECATION")
suspend fun Context.awaitSource(status: (String) -> Unit): Source? {
    val detector = SinglePlayer(applicationInfo.uid)
    var previous = ""
    val deadline = android.os.SystemClock.elapsedRealtime() + 60000
    while (android.os.SystemClock.elapsedRealtime() < deadline) {
        delay(500)
        val uid = withContext(Dispatchers.IO) { detector.observe(playingSessions().keys) }
        val candidate = uid?.let {
            val pm = packageManager
            val pkg = pm.getPackagesForUid(it)?.singleOrNull() ?: return@let null
            val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@let null
            if (info.uid == it) Source(info.loadLabel(pm).toString(), it) else null
        }
        val message = when {
            detector.ambiguous -> "Кілька плеєрів. Залиште звук лише в одному"
            candidate != null -> "Джерело звуку · ${candidate.label}"
            uid != null -> "Не вдалося визначити назву плеєра"
            else -> "Увімкніть відтворення в потрібному застосунку"
        }
        if (message != previous) {
            status(message)
            if (candidate != null || detector.ambiguous)
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            previous = message
        }
        if (candidate != null) {
            delay(1400)
            val confirmed = withContext(Dispatchers.IO) { detector.observe(playingSessions().keys) }
            if (candidate.uid == confirmed) return candidate
        }
    }
    return null
}
