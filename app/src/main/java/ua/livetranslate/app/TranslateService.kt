package ua.livetranslate.app

import android.app.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.*
import android.net.ConnectivityManager
import android.net.Network
import android.os.*
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update

private const val SERVICE_TAG = "LiveTranslate.Service"

const val STOP = "stop"
const val TOGGLE = "toggle"
const val START = "start"
const val REFRESH = "refresh"

fun Context.openApp() = PendingIntent.getActivity(
    this, 0,
    Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
    PendingIntent.FLAG_IMMUTABLE
)

internal fun trimCaption(text: String, maxChars: Int = 320): String {
    if (text.length <= maxChars) return text
    val tail = text.takeLast(maxChars)
    val space = tail.indexOf(' ')
    return if (space in 1..40) tail.substring(space + 1) else tail
}

internal fun captionClearDelayMs(
    audioRemainingMs: Long,
    minMs: Long = 5500L,
    tailMs: Long = 2000L
): Long = maxOf(minMs, audioRemainingMs.coerceAtLeast(0L) + tailMs)

class TranslateTile : TileService() {
    override fun onStartListening() {
        val s = app.status.value
        qsTile?.apply {
            state = if (s.active && !s.paused) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = when {
                !s.active -> getString(R.string.tile_open)
                s.paused -> getString(R.string.tile_resume)
                else -> getString(R.string.tile_pause)
            }
            updateTile()
        }
    }

    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    override fun onClick() {
        if (app.status.value.active) {
            command(TOGGLE)
        } else if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(openApp())
        else startActivityAndCollapse(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

class TranslateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var projection: MediaProjection? = null
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (projection != null) finish(getString(R.string.status_system_stopped))
        }
    }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            live?.onNetworkAvailable()
        }
    }
    private var networkRegistered = false
    private var optionsJob: Job? = null
    private var reader: Job? = null
    private var live: Live? = null
    @Volatile private var mixer: SourceMixer? = null
    private var speaker: Speaker? = null
    private var clearCaption: Job? = null
    private var newLine = true
    private var source: Source? = null
    private val overlay by lazy { Overlay(this) }
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private val connectivity get() = getSystemService(ConnectivityManager::class.java)

    override fun onBind(intent: Intent?) = null

    private fun liveMessages() = LiveMessages(
        connecting = getString(R.string.live_connecting),
        reconnecting = getString(R.string.live_reconnecting),
        translating = getString(R.string.live_translating),
        silence = getString(R.string.live_silence),
        waitingAudio = getString(R.string.live_waiting_audio),
        invalidKey = getString(R.string.live_invalid_key),
        invalidConfig = getString(R.string.live_invalid_config),
        quota = getString(R.string.live_quota),
        lost = getString(R.string.live_lost),
        retrying = { attempt, max -> getString(R.string.live_retrying, attempt, max) }
    )

    private fun syncTile() {
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, TranslateTile::class.java))
        }
    }

    private fun notification(): Notification {
        fun action(code: Int, text: String, name: String): Notification.Action {
            val target = Intent(this, TranslateService::class.java).setAction(name)
            return Notification.Action.Builder(
                null, text,
                PendingIntent.getService(this, code, target, PendingIntent.FLAG_IMMUTABLE)
            ).build()
        }
        val s = app.status.value
        val title = source?.let { getString(R.string.notification_title_with_source, it.label) }
            ?: getString(R.string.app_name)
        return Notification.Builder(this, "translation")
            .setContentTitle(title)
            .setContentText(s.message).setSmallIcon(R.drawable.signal_icon)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(openApp())
            .addAction(action(1, getString(if (s.paused) R.string.action_resume else R.string.action_pause), TOGGLE))
            .addAction(action(2, getString(R.string.action_stop), STOP)).build()
    }

    private fun show(message: String) {
        app.status.update { it.copy(message = message) }
        notifications.notify(1, notification())
        overlay.render()
    }

    private fun registerNetwork() {
        if (networkRegistered) return
        runCatching {
            connectivity?.registerDefaultNetworkCallback(networkCallback)
            networkRegistered = true
        }.onFailure { Log.w(SERVICE_TAG, "registerDefaultNetworkCallback failed", it) }
    }

    private fun unregisterNetwork() {
        if (!networkRegistered) return
        networkRegistered = false
        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when {
            intent?.action == START && projection == null -> {
                notifications.createNotificationChannel(
                    NotificationChannel(
                        "translation",
                        getString(R.string.notification_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
                app.status.value = Status(true, message = getString(R.string.status_starting))
                try {
                    startForeground(
                        1, notification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                    val grant = requireNotNull(intent.getParcelableExtra<Intent>("grant"))
                    projection = requireNotNull(
                        getSystemService(MediaProjectionManager::class.java)
                            .getMediaProjection(Activity.RESULT_OK, grant)
                    )
                    projection!!.registerCallback(callback, Handler(mainLooper))
                    registerNetwork()
                    optionsJob?.cancel()
                    optionsJob = scope.launch { app.options.collect { refresh() } }
                    syncTile()
                    resume()
                } catch (e: Exception) {
                    Log.e(SERVICE_TAG, "Failed to start MediaProjection session", e)
                    finish(getString(R.string.status_capture_unavailable))
                }
            }
            intent?.action == START && projection != null -> {
                runCatching {
                    startForeground(
                        1, notification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                }
            }
            projection == null -> stopSelf()
            intent?.action == STOP -> finish(getString(R.string.status_finished))
            intent?.action == TOGGLE -> {
                if (app.status.value.paused) {
                    resume()
                } else {
                    halt()
                    app.status.value = Status(true, true, sourceLabel = source?.label.orEmpty())
                    show(getString(R.string.status_paused))
                    syncTile()
                }
            }
            intent?.action == REFRESH -> refresh(checkPermission = true)
        }
        return START_NOT_STICKY
    }

    private fun refresh(checkPermission: Boolean = false) {
        val o = app.options.value
        if (!o.spoken) resetSpeaker()
        speaker?.volume = o.volume
        if (!o.captions) caption("")
        overlay.render(checkPermission = checkPermission)
    }

    private fun resume() {
        val p = projection ?: return
        val o = app.options.value
        val previousReader = reader
        app.status.value = Status(true, sourceLabel = source?.label.orEmpty())
        show(getString(if (source == null) R.string.status_waiting_source else R.string.status_preparing))
        syncTile()
        var pendingLiveStatus: String? = null
        reader = scope.launch {
            previousReader?.cancelAndJoin()
            if (o.spoken && speaker == null) {
                speaker = Speaker(scope, o.volume, { mixer?.voice(it) }) {
                    finish(getString(R.string.status_playback_error))
                }
            }
            val keyDeferred = async(Dispatchers.IO) { runCatching { app.readKey() } }
            val warmupJob = launch {
                val key = keyDeferred.await().getOrElse { e ->
                    if (e is CancellationException) throw e
                    Log.w(SERVICE_TAG, "Failed to decrypt API key", e)
                    if (isActive) finish(getString(R.string.status_reenter_key))
                    return@launch
                }
                if (!isActive) return@launch
                val session = Live(
                    key = key,
                    options = o,
                    status = { msg ->
                        if (source == null) pendingLiveStatus = msg else show(msg)
                    },
                    reply = ::receive,
                    fail = ::finish,
                    messages = liveMessages()
                )
                live = session
                session.connect()
            }
            val selected = source ?: try {
                awaitSource { msg -> show(msg) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(SERVICE_TAG, "awaitSource failed", e)
                null
            }
            if (selected == null) {
                finish(getString(R.string.status_source_not_found))
                return@launch
            }
            source = selected
            val uid = selected.uid
            app.status.update { it.copy(sourceLabel = selected.label) }
            show(pendingLiveStatus ?: getString(R.string.status_preparing))
            warmupJob.join()
            val session = live ?: return@launch
            try {
                mixer?.close()
                mixer = null
                if (checkSelfPermission(android.Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED)
                    mixer = SourceMixer(scope, uid, app)
                capture(p, uid) { bytes ->
                    mixer?.prepare(bytes)
                    session.frame(bytes)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(SERVICE_TAG, "Audio capture failed", e)
                if (isActive) finish(getString(R.string.status_capture_failed))
            }
        }
    }

    private fun receive(data: Protocol.Reply) {
        val o = app.options.value
        if (data.interrupt) {
            resetSpeaker()
            caption("")
            newLine = true
        }
        if (o.spoken && data.audio.isNotEmpty()) {
            if (speaker == null) {
                speaker = Speaker(scope, o.volume, { mixer?.voice(it) }) {
                    finish(getString(R.string.status_playback_error))
                }
            }
            data.audio.forEach { speaker?.play(it) }
        }
        if (o.captions && !data.text.isNullOrEmpty()) {
            val old = if (newLine) "" else app.status.value.caption
            caption(trimCaption(old + data.text, 320))
            newLine = false
        }
        if (data.end) newLine = true
    }

    private fun caption(text: String) {
        app.status.update { it.copy(caption = text) }
        overlay.render()
        clearCaption?.cancel()
        if (text.isNotEmpty()) clearCaption = scope.launch {
            var waitMs = captionClearDelayMs(speaker?.remainingMs() ?: 0L)
            var guard = 0
            while (waitMs > 0L && guard++ < 8) {
                delay(waitMs)
                val remaining = speaker?.remainingMs() ?: 0L
                waitMs = if (remaining > 0L) remaining + 1500L else 0L
            }
            app.status.update { it.copy(caption = "") }
            overlay.render()
        }
    }

    private fun resetSpeaker() {
        speaker?.close()
        speaker = null
        mixer?.reset()
    }

    private fun halt() {
        reader?.cancel()
        mixer?.close()
        mixer = null
        live?.close()
        live = null
        resetSpeaker()
        newLine = true
        clearCaption?.cancel()
    }

    private fun release() {
        optionsJob?.cancel()
        optionsJob = null
        unregisterNetwork()
        halt()
        overlay.close()
        val p = projection
        projection = null
        source = null
        p?.unregisterCallback(callback)
        p?.stop()
    }

    private fun finish(message: String) {
        release()
        app.status.value = Status(message = message)
        syncTile()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay.onBoundsChanged()
    }

    override fun onDestroy() {
        release()
        scope.cancel()
        if (app.status.value.active) {
            app.status.value = Status(message = getString(R.string.status_session_ended))
            syncTile()
        }
        super.onDestroy()
    }
}
