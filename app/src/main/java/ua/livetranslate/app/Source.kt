package ua.livetranslate.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.*

private const val SOURCE_TAG = "LiveTranslate.Source"

data class Source(val label: String, val uid: Int)

private fun PackageManager.resolveSource(uid: Int): Source? {
    val pkgs = getPackagesForUid(uid)?.takeIf { it.isNotEmpty() } ?: return null
    val chosen = pkgs.firstOrNull { getLaunchIntentForPackage(it) != null } ?: pkgs.first()
    val info = runCatching { getApplicationInfo(chosen, 0) }.getOrNull() ?: return null
    return if (info.uid == uid) Source(info.loadLabel(this).toString(), uid) else null
}

suspend fun Context.awaitSource(status: (String) -> Unit): Source? {
    val detector = SinglePlayer(applicationInfo.uid)
    var previous = ""
    val deadline = SystemClock.elapsedRealtime() + 60_000L
    while (SystemClock.elapsedRealtime() < deadline) {
        delay(350)
        val owners = withContext(Dispatchers.IO) {
            runCatching { playingSessions().keys }
                .onFailure { Log.w(SOURCE_TAG, "playingSessions scan failed", it) }
                .getOrNull()
        }
        val uid = owners?.let { detector.observe(it) }
        val candidate = uid?.let { packageManager.resolveSource(it) }
        val message = when {
            owners == null -> getString(R.string.source_no_dump)
            detector.ambiguous -> getString(R.string.source_ambiguous)
            candidate != null -> getString(R.string.source_found, candidate.label)
            uid != null -> getString(R.string.source_unknown_name)
            else -> getString(R.string.source_start_playback)
        }
        if (message != previous) {
            status(message)
            if (candidate != null || detector.ambiguous)
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            previous = message
        }
        if (candidate != null) {
            delay(700)
            val confirmed = withContext(Dispatchers.IO) {
                runCatching { detector.observe(playingSessions().keys) }
                    .onFailure { Log.w(SOURCE_TAG, "confirm scan failed", it) }
                    .getOrNull()
            }
            if (candidate.uid == confirmed) return candidate
        }
    }
    return null
}
