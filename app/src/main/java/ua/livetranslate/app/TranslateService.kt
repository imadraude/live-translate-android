package ua.livetranslate.app

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.*
import android.os.*
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.*

const val STOP = "stop"
const val TOGGLE = "toggle"
const val START = "start"
const val REFRESH = "refresh"

fun android.content.Context.openApp() = PendingIntent.getActivity(this, 0,
    Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

class TranslateTile : TileService() {
    override fun onStartListening() {
        val s = app.status.value
        qsTile?.apply {
            state = if (s.active && !s.paused) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = if (!s.active) "Відкрити" else if (s.paused) "Продовжити" else "Пауза"
            updateTile()
        }
    }

    @Suppress("DEPRECATION")
    override fun onClick() {
        if (app.status.value.active) {
            command(TOGGLE)
            Handler(mainLooper).postDelayed({ onStartListening() }, 300)
        } else if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(openApp())
        else startActivityAndCollapse(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

class TranslateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var projection: MediaProjection? = null
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (projection != null) finish("Система зупинила захоплення")
        }
    }
    private var reader: Job? = null
    private var live: Live? = null
    private var mixer: SourceMixer? = null
    private var speaker: Speaker? = null
    private var clearCaption: Job? = null
    private var newLine = true
    private var source: Source? = null
    private val overlay by lazy { Overlay(this) }
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?) = null

    private fun notification(): Notification {
        fun action(text: String, name: String): Notification.Action {
            val target = Intent(this, TranslateService::class.java).setAction(name)
            return Notification.Action.Builder(null, text, PendingIntent.getService(this, 0, target,
                PendingIntent.FLAG_IMMUTABLE)).build()
        }
        val s = app.status.value
        return Notification.Builder(this, "translation")
            .setContentTitle(source?.let { "Live Translate · ${it.label}" } ?: "Live Translate")
            .setContentText(s.message).setSmallIcon(R.drawable.signal_icon)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(openApp())
            .addAction(action(if (s.paused) "Продовжити" else "Пауза", TOGGLE))
            .addAction(action("Зупинити", STOP)).build()
    }

    private fun show(message: String) {
        app.status.value = app.status.value.copy(message = message)
        notifications.notify(1, notification())
        overlay.render()
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when {
            intent?.action == START && projection == null -> {
                notifications.createNotificationChannel(NotificationChannel("translation",
                    "Переклад", NotificationManager.IMPORTANCE_LOW))
                app.status.value = Status(true, message = "Запуск…")
                try {
                    startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                    val grant = requireNotNull(intent.getParcelableExtra<Intent>("grant"))
                    projection = requireNotNull(getSystemService(MediaProjectionManager::class.java)
                        .getMediaProjection(Activity.RESULT_OK, grant))
                    projection!!.registerCallback(callback, Handler(mainLooper))
                    scope.launch { app.options.collect { refresh() } }
                    resume()
                } catch (_: Exception) {
                    finish("Захоплення недоступне. Перевірте дозволи й джерело")
                }
            }
            projection == null -> stopSelf()
            intent?.action == STOP -> finish("Переклад завершено")
            intent?.action == TOGGLE -> {
                if (app.status.value.paused) resume() else {
                    halt()
                    app.status.value = Status(true, true, sourceLabel = source?.label.orEmpty())
                    show("На паузі")
                }
            }
            intent?.action == REFRESH -> refresh()
        }
        return START_NOT_STICKY
    }

    private fun refresh() {
        val o = app.options.value
        if (!o.spoken) resetSpeaker()
        speaker?.volume = o.volume
        if (!o.captions) caption("")
        overlay.render()
    }

    private fun resume() {
        val p = projection ?: return
        val o = app.options.value
        app.status.value = Status(true, sourceLabel = source?.label.orEmpty())
        show(if (source == null) "Очікую на джерело звуку…" else "Підготовка…")
        reader = scope.launch {
            val selected = source ?: try {
                awaitSource { msg -> show(msg) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (selected == null) {
                finish("Не вдалося визначити джерело. Запустіть відео та спробуйте ще раз")
                return@launch
            }
            source = selected
            val uid = selected.uid
            app.status.value = app.status.value.copy(sourceLabel = selected.label)
            show("Підготовка…")
            val key = try {
                withContext(Dispatchers.IO) { app.readKey() }
            } catch (e: Exception) {
                if (isActive) finish("Збережіть ключ Gemini ще раз")
                return@launch
            }
            val session = Live(key, o, ::show, ::receive, ::finish)
            live = session
            session.connect()
            try {
                if (checkSelfPermission(android.Manifest.permission.DUMP) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                    mixer = SourceMixer(scope, uid, app)
                capture(p, uid) { bytes ->
                    mixer?.prepare(bytes)
                    session.frame(bytes)
                }
            } catch (e: Exception) {
                if (isActive) finish("Не вдалося захопити звук. Перезапустіть переклад")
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
            if (speaker == null) speaker = Speaker(scope, o.volume, { mixer?.voice(it) }) { finish("Помилка відтворення озвучки") }
            data.audio.forEach { speaker?.play(it) }
        }
        if (o.captions && !data.text.isNullOrEmpty()) {
            val old = if (newLine) "" else app.status.value.caption
            caption((old + data.text).takeLast(320))
            newLine = false
        }
        if (data.end) newLine = true
    }

    private fun caption(text: String) {
        app.status.value = app.status.value.copy(caption = text)
        overlay.render()
        clearCaption?.cancel()
        if (text.isNotEmpty()) clearCaption = scope.launch {
            delay(5500)
            app.status.value = app.status.value.copy(caption = "")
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
        halt()
        overlay.close()
        val p = projection
        projection = null
        source = null
        p?.unregisterCallback(callback)
        p?.stop()
    }

    private fun finish(message: String) {
        app.status.value = Status(message = message)
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay.close()
        overlay.render()
    }

    override fun onDestroy() {
        scope.cancel()
        release()
        if (app.status.value.active) app.status.value = Status(message = "Сеанс завершено")
        super.onDestroy()
    }
}
