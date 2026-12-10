package com.ytremote.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.VolumeProviderCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import androidx.media.app.NotificationCompat as MediaNotificationCompat

/**
 * Работает, пока открыт пульт и комп доступен:
 *  - уведомление с кнопками ⏮ ⏯ ⏭ в шторке и на экране блокировки;
 *  - MediaSession: управление с гарнитуры, часов, экрана блокировки;
 *  - качелька громкости телефона управляет громкостью компа (удалённая громкость);
 *  - кнопки проводных и Bluetooth-наушников управляют компом;
 *  - обновление виджета.
 * Новости с компа приходят пушем (одно постоянное соединение /api/events);
 * если оно не держится — запасной путь: опрос раз в полторы секунды.
 */
class RemoteService : Service() {

    companion object {
        private const val CHANNEL_ID = "pult_controls"
        private const val NOTIFICATION_ID = 7
        const val ACTION_START = "com.ytremote.app.START"
        const val ACTION_STOP = "com.ytremote.app.STOP"
        const val ACTION_CMD = "com.ytremote.app.CMD"
        const val EXTRA_CMD = "cmd"
        private const val POLL_MS = 1500L
        private const val GIVE_UP_MS = 3 * 60 * 1000L
        private const val STREAM_STALE_MS = 25000L

        @Volatile
        var running = false
            private set

        fun start(ctx: Context) {
            val intent = Intent(ctx, RemoteService::class.java).setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(ctx, intent)
            } catch (e: Exception) {
                // Android может запретить запуск из фона — тогда просто без уведомления.
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, RemoteService::class.java))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var session: MediaSessionCompat
    private lateinit var volumeProvider: VolumeProviderCompat

    private var title = ""
    private var artist = ""
    private var artUrl = ""
    private var art: Bitmap? = null
    private var playing = false
    private var active = false
    private var positionMs = 0L
    private var durationMs = 0L
    private var lastOk = System.currentTimeMillis()
    // Что последний раз отдали системе: от этого она сама двигает полосу на экране блокировки.
    private var statePos = 0L
    private var stateAt = 0L
    private var statePlaying = false
    private var stateActive = false
    private var buffering = false
    private var stateBuffering = false

    // Пуш: отдельный поток держит соединение с компом и читает новости по мере появления.
    @Volatile
    private var streamAlive = 0L
    @Volatile
    private var streamConn: HttpURLConnection? = null
    private var streamThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /** Фоновая задача; после остановки сервиса молча игнорируется. */
    private fun bg(block: () -> Unit) {
        try {
            io.execute(block)
        } catch (e: Exception) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        createChannel()
        session = MediaSessionCompat(this, "PultSession")
        session.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() = command("play")
            override fun onPause() = command("pause")
            override fun onSkipToNext() = command("next")
            override fun onSkipToPrevious() = command("prev")
            override fun onStop() = command("pause")
            override fun onSeekTo(pos: Long) {
                positionMs = pos
                pushState(force = true)
                bg { Servers.control(this@RemoteService, "seek", pos / 1000.0) }
            }
        })
        volumeProvider = object : VolumeProviderCompat(VolumeProviderCompat.VOLUME_CONTROL_ABSOLUTE, 100, 50) {
            override fun onSetVolumeTo(volume: Int) {
                currentVolume = volume
                bg { Servers.volume(this@RemoteService, level = volume) }
            }

            override fun onAdjustVolume(direction: Int) {
                if (direction == 0) return
                currentVolume = (currentVolume + direction * 4).coerceIn(0, 100)
                val target = currentVolume
                bg { Servers.volume(this@RemoteService, level = target) }
            }
        }
        session.setPlaybackToRemote(volumeProvider)
        @Suppress("DEPRECATION")
        session.setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS)
        session.isActive = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android требует показать уведомление сразу после запуска.
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CMD -> intent.getStringExtra(EXTRA_CMD)?.let { command(it) }
        }
        main.removeCallbacks(pollTask)
        main.post(pollTask)
        startStream()
        primeMediaButtons(force = intent?.action == ACTION_START)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        val conn = streamConn
        streamConn = null
        if (conn != null) Thread { try { conn.disconnect() } catch (e: Exception) { } }.start()
        session.isActive = false
        session.release()
        io.shutdownNow()
        PultWidget.update(this, title, artist, false, connected = false)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ команды

    private fun command(cmd: String) {
        when (cmd) {
            "toggle" -> playing = !playing
            "play" -> playing = true
            "pause" -> playing = false
        }
        refreshSession()
        bg {
            Servers.control(this, cmd)
            main.postDelayed({ main.removeCallbacks(pollTask); main.post(pollTask) }, 400)
        }
    }

    // ------------------------------------------------------------------ опрос компа

    private val pollTask = object : Runnable {
        override fun run() {
            // Пока пуш на связи (пинг раз в 15 с), опрашивать не нужно.
            if (SystemClock.elapsedRealtime() - streamAlive > STREAM_STALE_MS) bg { poll() }
            main.postDelayed(this, POLL_MS)
        }
    }

    private fun poll() {
        val server = Servers.current(this) ?: return
        val now = Servers.request(this, server, "/api/now", timeoutMs = 3000)
        if (now == null || now.optInt("_code") != 200) {
            if (System.currentTimeMillis() - lastOk > GIVE_UP_MS) main.post { stopSelf() }
            return
        }
        handleNow(now)
    }

    // ------------------------------------------------------------------ пуш

    private fun startStream() {
        if (streamThread?.isAlive == true) return
        val t = Thread({ streamLoop() }, "pult-events")
        t.isDaemon = true
        streamThread = t
        t.start()
    }

    private fun streamLoop() {
        var fails = 0
        while (running) {
            val server = Servers.current(this)
            if (server == null) {
                pause(3000)
                continue
            }
            var conn: HttpURLConnection? = null
            try {
                conn = Servers.open(this, server, "/api/events", readTimeoutMs = 40000)
                conn.setRequestProperty("Accept", "text/event-stream")
                streamConn = conn
                if (conn.responseCode != 200) throw java.io.IOException("HTTP " + conn.responseCode)
                fails = 0
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    var event = ""
                    val data = StringBuilder()
                    while (running) {
                        val line = reader.readLine() ?: break
                        when {
                            line.isEmpty() -> {
                                streamAlive = SystemClock.elapsedRealtime()
                                if (event != "ping" && data.isNotEmpty()) {
                                    try {
                                        val obj = JSONObject(data.toString())
                                        obj.put("_code", 200)
                                        bg { handleNow(obj) }
                                    } catch (e: Exception) {
                                    }
                                }
                                event = ""
                                data.setLength(0)
                                // Пользователь выбрал другой комп — переподключаемся к нему.
                                if (Servers.current(this) != server) break
                            }
                            line.startsWith("event:") -> event = line.substring(6).trim()
                            line.startsWith("data:") -> {
                                if (data.isNotEmpty()) data.append('\n')
                                data.append(line.substring(5).trimStart())
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                fails++
            } finally {
                try {
                    conn?.disconnect()
                } catch (e: Exception) {
                }
                streamConn = null
            }
            streamAlive = 0L
            if (running) pause(if (fails > 5) 15000L else 2000L)
        }
    }

    private fun pause(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
        }
    }

    // ------------------------------------------------------------------ новое состояние с компа

    private fun handleNow(now: JSONObject) {
        lastOk = System.currentTimeMillis()
        val newActive = now.optBoolean("active")
        val newTitle = now.optString("title")
        val newArtist = now.optString("artist")
        val newArtUrl = now.optString("art")
        val newPlaying = newActive && !now.optBoolean("paused", true)
        val newBuffering = newPlaying && now.optBoolean("buffering", false)
        // Позиция снята сервером чуть раньше — добавляем, сколько с тех пор прошло, иначе полоса прыгает назад.
        val age = (now.optDouble("server_time", 0.0) - now.optDouble("updated", 0.0)).coerceIn(0.0, 3.0)
        val playingNow = newPlaying && !newBuffering
        val pos = ((now.optDouble("t", 0.0) + if (playingNow) age else 0.0) * 1000).toLong()
        val dur = (now.optDouble("d", 0.0) * 1000).toLong()
        val vol = now.optJSONObject("volume")

        val artChanged = newArtUrl != artUrl
        if (artChanged) {
            artUrl = newArtUrl
            // Обложка локального файла приходит адресом на самом компе ("/local/art/…") — с токеном.
            art = when {
                newArtUrl.startsWith("/") -> Servers.current(this)?.let { downloadBitmap(it + newArtUrl, it) }
                newArtUrl.isNotBlank() -> downloadBitmap(newArtUrl)
                else -> null
            }
        }
        main.post {
            val changed = newTitle != title || newArtist != artist || newPlaying != playing || newActive != active
            val metaChanged = newTitle != title || newArtist != artist || artChanged || kotlin.math.abs(dur - durationMs) > 1500
            title = newTitle
            artist = newArtist
            playing = newPlaying
            active = newActive
            buffering = newBuffering
            positionMs = pos
            durationMs = dur
            if (vol != null) volumeProvider.currentVolume = vol.optInt("level", volumeProvider.currentVolume)
            if (metaChanged) pushMeta()
            pushState(force = changed || metaChanged)
            if (changed) {
                if (playing) primeMediaButtons()
                updateNotification()
                PultWidget.update(this, title, artist, playing, connected = true)
            }
        }
    }

    private fun downloadBitmap(url: String, server: String? = null): Bitmap? = try {
        val conn = if (server != null) Servers.open(this, server, url.removePrefix(server))
                   else URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 6000
        try {
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    private fun refreshSession() {
        pushMeta()
        pushState(force = true)
    }

    private fun pushMeta() {
        val meta = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title.ifBlank { "ПК Пульт" })
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
        art?.let { meta.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it) }
        session.setMetadata(meta.build())
    }

    /**
     * Позицию отдаём системе, только если она заметно разошлась с тем, что система насчитала сама.
     * Иначе экран блокировки каждые полторы секунды дёргает полосу назад.
     */
    private fun pushState(force: Boolean) {
        val nowMs = SystemClock.elapsedRealtime()
        val expected = statePos + if (statePlaying) nowMs - stateAt else 0L
        val drift = kotlin.math.abs(expected - positionMs)
        val moving = playing && !buffering
        if (!force && moving == statePlaying && active == stateActive && buffering == stateBuffering && drift < 2500) return
        statePos = positionMs
        stateAt = nowMs
        statePlaying = moving
        stateActive = active
        stateBuffering = buffering
        val actions = PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_SEEK_TO
        val state = when {
            !active -> PlaybackStateCompat.STATE_STOPPED
            buffering -> PlaybackStateCompat.STATE_BUFFERING
            playing -> PlaybackStateCompat.STATE_PLAYING
            else -> PlaybackStateCompat.STATE_PAUSED
        }
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(state, positionMs, if (moving) 1f else 0f, nowMs)
                .build()
        )
    }

    // ------------------------------------------------------------------ уведомление

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Управление музыкой на ПК", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun cmdIntent(cmd: String, code: Int): PendingIntent {
        val i = Intent(this, RemoteService::class.java).setAction(ACTION_CMD).putExtra(EXTRA_CMD, cmd)
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun buildNotification(): android.app.Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = Intent(this, RemoteService::class.java).setAction(ACTION_STOP)
        val pc = Servers.currentPc(this)?.name ?: "ПК"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title.ifBlank { "ПК Пульт" })
            .setContentText(if (artist.isNotBlank()) artist else "Подключено к $pc")
            .setSubText(pc)
            .setLargeIcon(art)
            .setContentIntent(open)
            .setDeleteIntent(PendingIntent.getService(this, 9, stop, PendingIntent.FLAG_IMMUTABLE))
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(playing)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .addAction(R.drawable.ic_prev, "Назад", cmdIntent("prev", 1))
            .addAction(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                if (playing) "Пауза" else "Играть",
                cmdIntent("toggle", 2)
            )
            .addAction(R.drawable.ic_next, "Дальше", cmdIntent("next", 3))
            .setStyle(
                MediaNotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------------------ кнопки наушников

    private var lastPrime = 0L

    /**
     * Android отдаёт кнопки наушников (проводных и Bluetooth) тому приложению, которое последним
     * само воспроизводило звук. Пульт звук не играет — музыка-то на компе, — поэтому кнопки уходили
     * в другой плеер. Чтобы они доставались пульту, проигрываем четверть секунды тишины.
     * Не чаще раза в минуту; другим приложениям это не мешает.
     */
    private fun primeMediaButtons(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastPrime < 60_000) return
        lastPrime = now
        bg {
            try {
                val rate = 8000
                val silence = ShortArray(rate / 4)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(silence.size * 2)
                    .build()
                track.write(silence, 0, silence.size)
                track.play()
                Thread.sleep(400)
                track.stop()
                track.release()
            } catch (e: Exception) {
            }
        }
    }
}
