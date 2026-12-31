package com.arnoldsroom

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import kotlin.math.abs
import kotlin.math.ln

// One song from the phone's own music library (MediaStore).
data class SongItem(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val track: Int = 0,
    val uri: String,
    // The album's own artist tag, when the file carries one
    // (May, 2026-11-22): keeps two artists' same-named albums
    // apart and compilations together. Blank when untagged.
    val albumArtist: String = "",
    // The year tag, 0 when the file carries none.
    val year: Int = 0
)

// Shared, process-wide view of the music player's state. The service
// writes it; the Compose UI (library, full player, pop-up mini
// player) reads it, so every surface stays in step with the one
// ExoPlayer living in the service.
object MusicState {
    var queue by mutableStateOf<List<SongItem>>(emptyList())
    var index by mutableStateOf(0)
    var playing by mutableStateOf(false)
    // True while the player INTENDS to be playing (playWhenReady),
    // including the buffering dips between tracks when `playing`
    // flickers false. The room ambience watches this so it never
    // jumps in over a song that is only mid-breath (May, 2026-11-10).
    var wantsPlay by mutableStateOf(false)
    var hasMedia by mutableStateOf(false)
    var positionMs by mutableStateOf(0L)
    var durationMs by mutableStateOf(0L)
    var shuffle by mutableStateOf(false)
    var repeatMode by mutableStateOf(0) // 0 = off, 1 = all, 2 = one
    var speed by mutableStateOf(1f)
    // Five-band equalizer (60 Hz, 230 Hz, 910 Hz, 3.6 kHz,
    // 14 kHz) plus a separate loudness/volume boost. Levels are
    // whole decibels; the service maps them onto however many
    // bands the phone's audio hardware actually provides.
    var eqEnabled by mutableStateOf(true)
    var eqLevelsDb by mutableStateOf(listOf(0, 0, 0, 0, 0))
    var volumeBoostDb by mutableStateOf(0)
    var audioEffectsReady by mutableStateOf(false)
    // True only when playback was paused because Bluetooth /
    // headphones disconnected. It also holds the room ambience
    // quiet, so nothing else in the app jumps onto the phone
    // speaker in a store. Cleared by an explicit play tap.
    var pausedForAudioDisconnect by mutableStateOf(false)
    var sleepMinutes by mutableStateOf(0)
    val current: SongItem? get() = queue.getOrNull(index)
}

// May's own music player (2026-11-10): plays the audio files on her
// phone with the same depth as the video player — queue, shuffle,
// repeat, speed, sleep timer, resume positions — and, like the
// radio, it lives in a foreground service so the music keeps playing
// when she leaves the app. The notification carries prev /
// play-pause / next / stop.
class MusicService : Service() {
    private var player: ExoPlayer? = null
    private var session: MediaSessionCompat? = null
    private val handler = Handler(Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null
    private var tickCount = 0
    private var lastSongId = -1L
    private var equalizer: Equalizer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var effectsSessionId = 0
    private var disconnectReceiverRegistered = false

    companion object {
        const val ACTION_PLAY_QUEUE = "com.arnoldsroom.music.PLAY_QUEUE"
        const val ACTION_TOGGLE = "com.arnoldsroom.music.TOGGLE"
        const val ACTION_PAUSE = "com.arnoldsroom.music.PAUSE"
        const val ACTION_NEXT = "com.arnoldsroom.music.NEXT"
        const val ACTION_PREV = "com.arnoldsroom.music.PREV"
        const val ACTION_SEEK = "com.arnoldsroom.music.SEEK"
        const val ACTION_SET_SHUFFLE = "com.arnoldsroom.music.SET_SHUFFLE"
        const val ACTION_SET_REPEAT = "com.arnoldsroom.music.SET_REPEAT"
        const val ACTION_SET_SPEED = "com.arnoldsroom.music.SET_SPEED"
        const val ACTION_SET_SLEEP = "com.arnoldsroom.music.SET_SLEEP"
        const val ACTION_SET_AUDIO_SETTINGS = "com.arnoldsroom.music.SET_AUDIO_SETTINGS"
        const val ACTION_STOP = "com.arnoldsroom.music.STOP"
        const val EXTRA_INDEX = "index"
        const val EXTRA_POS = "pos"
        const val EXTRA_BOOL = "bool"
        const val EXTRA_INT = "int"
        const val EXTRA_FLOAT = "float"
        const val EXTRA_STRING = "string"
        private const val CHANNEL_ID = "music_player"
        private const val NOTIF_ID = 43
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun pauseForAudioDisconnect() {
        val p = player ?: return
        if (!p.isPlaying && !p.playWhenReady) return
        // Bluetooth/headphones went away (May, 2026-12-31):
        // pause here instead of letting Android reroute the song
        // to the phone speaker at car volume. Nothing resumes
        // until she presses play herself.
        MusicState.pausedForAudioDisconnect = true
        try { p.pause() } catch (e: Exception) { }
        MusicState.playing = false
        MusicState.wantsPlay = false
        savePos()
        updateSessionState()
        postNotification()
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pauseForAudioDisconnect()
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val bluetoothTypes = setOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_HEARING_AID
            )
            if (removedDevices.none { it.type in bluetoothTypes }) return
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val bluetoothStillConnected = try {
                audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    ?.any { it.type in bluetoothTypes } == true
            } catch (e: Exception) { false }
            if (!bluetoothStillConnected) pauseForAudioDisconnect()
        }
    }

    private fun registerDisconnectGuards() {
        if (disconnectReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            disconnectReceiverRegistered = true
        } catch (e: Exception) { }
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, handler)
        } catch (e: Exception) { }
    }

    private fun unregisterDisconnectGuards() {
        if (disconnectReceiverRegistered) {
            try { unregisterReceiver(noisyReceiver) } catch (e: Exception) { }
            disconnectReceiverRegistered = false
        }
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (e: Exception) { }
    }

    override fun onCreate() {
        super.onCreate()
        registerDisconnectGuards()
    }

    private fun prefs() = getSharedPreferences("arnolds_room", Context.MODE_PRIVATE)

    private fun loadAudioSettings() {
        val p = prefs()
        MusicState.eqEnabled = p.getBoolean("music_eq_enabled", true)
        val levels = (p.getString("music_eq_levels_db", "0,0,0,0,0") ?: "0,0,0,0,0")
            .split(",").mapNotNull { it.toIntOrNull() }
        MusicState.eqLevelsDb = if (levels.size == 5) {
            levels.map { it.coerceIn(-15, 15) }
        } else {
            listOf(0, 0, 0, 0, 0)
        }
        MusicState.volumeBoostDb = p.getInt("music_volume_boost_db", 0).coerceIn(0, 12)
    }

    private fun saveAudioSettings() {
        prefs().edit()
            .putBoolean("music_eq_enabled", MusicState.eqEnabled)
            .putString("music_eq_levels_db", MusicState.eqLevelsDb.joinToString(","))
            .putInt("music_volume_boost_db", MusicState.volumeBoostDb)
            .apply()
    }

    private fun releaseAudioEffects() {
        try { equalizer?.release() } catch (e: Exception) { }
        try { loudnessEnhancer?.release() } catch (e: Exception) { }
        equalizer = null
        loudnessEnhancer = null
        effectsSessionId = 0
        MusicState.audioEffectsReady = false
    }

    private fun applyAudioEffects() {
        try {
            equalizer?.let { eq ->
                eq.enabled = MusicState.eqEnabled
                if (MusicState.eqEnabled) {
                    val range = eq.bandLevelRange
                    val minLevel = range.getOrNull(0)?.toInt() ?: -1500
                    val maxLevel = range.getOrNull(1)?.toInt() ?: 1500
                    // The UI always offers the same five bands.
                    // Map each hardware band to the nearest one
                    // (by pitch ratio), so this still works on a
                    // phone whose equalizer has more or fewer.
                    val targetsMilliHz = listOf(60_000, 230_000, 910_000, 3_600_000, 14_000_000)
                    for (band in 0 until eq.numberOfBands.toInt()) {
                        val center = eq.getCenterFreq(band.toShort()).coerceAtLeast(1)
                        val targetIndex = targetsMilliHz.indices.minByOrNull { i ->
                            abs(ln(center.toDouble() / targetsMilliHz[i].toDouble()))
                        } ?: 0
                        val levelDb = MusicState.eqLevelsDb.getOrElse(targetIndex) { 0 }
                        val levelMilliBel = (levelDb * 100).coerceIn(minLevel, maxLevel)
                        eq.setBandLevel(band.toShort(), levelMilliBel.toShort())
                    }
                }
            }
            loudnessEnhancer?.let { boost ->
                boost.setTargetGain(MusicState.volumeBoostDb.coerceIn(0, 12) * 100)
                boost.enabled = MusicState.volumeBoostDb > 0
            }
            MusicState.audioEffectsReady = equalizer != null || loudnessEnhancer != null
        } catch (e: Exception) {
            MusicState.audioEffectsReady = false
        }
    }

    private fun attachAudioEffects(sessionId: Int) {
        if (sessionId <= 0) return
        if (sessionId == effectsSessionId && (equalizer != null || loudnessEnhancer != null)) {
            applyAudioEffects()
            return
        }
        releaseAudioEffects()
        effectsSessionId = sessionId
        try { equalizer = Equalizer(0, sessionId) } catch (e: Exception) { equalizer = null }
        try { loudnessEnhancer = LoudnessEnhancer(sessionId) } catch (e: Exception) { loudnessEnhancer = null }
        applyAudioEffects()
    }

    // Freeze fix (May, 2026-12-13): leave the app with a song
    // paused for a while and Android may kill this service (and
    // its ExoPlayer) while the screen still shows the song. The
    // old toggle then talked to a null player and did nothing,
    // so she had to go back and re-pick the song. Now the queue,
    // index and position are kept in prefs, and any play / next /
    // previous / seek rebuilds the player from them on the spot.
    // (Picking a song fresh still starts it from the beginning;
    // this memory is only for resurrecting a killed player.)
    private fun savePos() {
        try {
            val q = MusicState.queue
            if (q.isEmpty()) return
            val encoded = q.joinToString("\u001e") { song ->
                listOf(song.id.toString(), song.title, song.artist, song.album,
                    song.durationMs.toString(), song.track.toString(), song.uri,
                    song.albumArtist, song.year.toString()).joinToString("\u001f")
            }
            prefs().edit()
                .putString("music_queue", encoded)
                .putInt("music_index", MusicState.index)
                .putLong("music_pos", MusicState.positionMs)
                .apply()
        } catch (e: Exception) { }
    }

    private fun restoreQueueFromPrefs(): Boolean {
        if (MusicState.queue.isNotEmpty()) return true
        return try {
            val encoded = prefs().getString("music_queue", null) ?: return false
            val songs = encoded.split("\u001e").mapNotNull { rec ->
                val f = rec.split("\u001f")
                if (f.size < 9) null else SongItem(
                    id = f[0].toLongOrNull() ?: 0L, title = f[1], artist = f[2], album = f[3],
                    durationMs = f[4].toLongOrNull() ?: 0L, track = f[5].toIntOrNull() ?: 0,
                    uri = f[6], albumArtist = f[7], year = f[8].toIntOrNull() ?: 0
                )
            }
            if (songs.isEmpty()) return false
            MusicState.queue = songs
            MusicState.index = prefs().getInt("music_index", 0).coerceIn(0, songs.size - 1)
            MusicState.positionMs = prefs().getLong("music_pos", 0L)
            MusicState.durationMs = songs[MusicState.index].durationMs
            MusicState.hasMedia = true
            true
        } catch (e: Exception) { false }
    }

    // Returns a live, prepared player, rebuilding it from the
    // queue if Android killed the old one while paused.
    private fun ensureRestored(index: Int = MusicState.index, pos: Long = MusicState.positionMs): ExoPlayer? {
        val existing = player
        if (existing != null && existing.mediaItemCount > 0 &&
            existing.playbackState != Player.STATE_IDLE) return existing
        if (!restoreQueueFromPrefs()) return existing
        val q = MusicState.queue
        val idx = index.coerceIn(0, q.size - 1)
        val p = ensurePlayer()
        p.setMediaItems(q.map { MediaItem.fromUri(it.uri) }, idx, pos.coerceAtLeast(0L))
        p.shuffleModeEnabled = MusicState.shuffle
        p.repeatMode = when (MusicState.repeatMode) {
            1 -> Player.REPEAT_MODE_ALL
            2 -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        p.setPlaybackSpeed(MusicState.speed)
        p.prepare()
        MusicState.hasMedia = true
        MusicState.index = idx
        MusicState.durationMs = q[idx].durationMs
        lastSongId = q[idx].id
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        return p
    }

    private val ticker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null) {
                MusicState.positionMs = p.currentPosition.coerceAtLeast(0L)
                val d = p.duration
                if (d > 0) MusicState.durationMs = d
                if (++tickCount % 10 == 0) savePos()
            }
            handler.postDelayed(this, 500)
        }
    }

    private fun buildNotification(): Notification {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Music player", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        fun svcAction(action: String, code: Int): PendingIntent =
            PendingIntent.getService(
                this, code,
                Intent(this, MusicService::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        val song = MusicState.current
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(song?.title ?: "Music")
            .setContentText(song?.artist ?: "Arnold's Room music player")
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_previous, "Previous", svcAction(ACTION_PREV, 10))
            .addAction(
                if (MusicState.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (MusicState.playing) "Pause" else "Play",
                svcAction(ACTION_TOGGLE, 11)
            )
            .addAction(android.R.drawable.ic_media_next, "Next", svcAction(ACTION_NEXT, 12))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", svcAction(ACTION_STOP, 13))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOngoing(MusicState.playing)
            .build()
    }

    private fun postNotification() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try { mgr.notify(NOTIF_ID, buildNotification()) } catch (e: Exception) { }
    }


    private fun updateSessionState() {
        val s = session ?: return
        val p = player ?: return
        try {
            val state = when {
                p.isPlaying -> PlaybackStateCompat.STATE_PLAYING
                p.playbackState == Player.STATE_BUFFERING -> PlaybackStateCompat.STATE_BUFFERING
                else -> PlaybackStateCompat.STATE_PAUSED
            }
            s.setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setActions(
                        PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                            PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_STOP or
                            PlaybackStateCompat.ACTION_SEEK_TO
                    )
                    .setState(state, p.currentPosition.coerceAtLeast(0L), if (p.isPlaying) MusicState.speed else 0f)
                    .build()
            )
            val song = MusicState.current
            s.setMetadata(
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, song?.title ?: "Music")
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, song?.artist ?: "")
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, song?.album ?: "")
                    .putLong(
                        MediaMetadataCompat.METADATA_KEY_DURATION,
                        if (MusicState.durationMs > 0) MusicState.durationMs else (song?.durationMs ?: 0L)
                    )
                    .build()
            )
        } catch (e: Exception) { }
    }

    private fun ensurePlayer(): ExoPlayer {
        loadAudioSettings()
        player?.let { return it }
        val p = ExoPlayer.Builder(
            this,
            DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        )
            // Android's own guard: pause when Bluetooth/headphones
            // disconnect instead of blasting from the speaker.
            .setHandleAudioBecomingNoisy(true)
            .build()
        p.setWakeMode(C.WAKE_MODE_LOCAL)
        p.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true
        )
        // Give the player its own audio session up front so the
        // equalizer and volume boost can attach to this music
        // only, not to every sound the phone makes.
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val sessionId = audioManager.generateAudioSessionId()
            if (sessionId > 0) {
                p.audioSessionId = sessionId
                attachAudioEffects(sessionId)
            }
        } catch (e: Exception) { }
        p.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                attachAudioEffects(audioSessionId)
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val cur = player ?: return
                MusicState.index = cur.currentMediaItemIndex
                MusicState.positionMs = 0L
                MusicState.current?.let {
                    lastSongId = it.id
                    MusicState.durationMs = it.durationMs
                }
                updateSessionState()
                postNotification()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                MusicState.playing = isPlaying
                if (!isPlaying) savePos()
                updateSessionState()
                postNotification()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                MusicState.wantsPlay = playWhenReady
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    MusicState.playing = false
                    MusicState.wantsPlay = false
                    postNotification()
                }
                if (playbackState == Player.STATE_READY) {
                    val d = player?.duration ?: 0L
                    if (d > 0) MusicState.durationMs = d
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // A file the phone can't decode: skip it rather than
                // dying in silence, when there's somewhere to skip to.
                val cur = player ?: return
                if (cur.hasNextMediaItem()) cur.seekToNextMediaItem() else { MusicState.playing = false; MusicState.wantsPlay = false }
            }
        })
        player = p
        if (session == null) {
            session = MediaSessionCompat(this, "ArnoldsRoomMusic").apply {
                setCallback(object : MediaSessionCompat.Callback() {
                    override fun onPlay() {
                        MusicState.pausedForAudioDisconnect = false
                        this@MusicService.player?.play()
                    }
                    override fun onPause() { this@MusicService.player?.pause() }
                    override fun onSkipToNext() {
                        MusicState.pausedForAudioDisconnect = false
                        val pl = this@MusicService.player ?: return
                        if (pl.hasNextMediaItem()) pl.seekToNextMediaItem()
                        pl.play()
                    }
                    override fun onSkipToPrevious() {
                        MusicState.pausedForAudioDisconnect = false
                        val pl = this@MusicService.player ?: return
                        if (pl.currentPosition > 3000) pl.seekTo(0)
                        else if (pl.hasPreviousMediaItem()) pl.seekToPreviousMediaItem()
                        else pl.seekTo(0)
                        pl.play()
                    }
                    override fun onStop() { stopEverything() }
                    override fun onSeekTo(pos: Long) { this@MusicService.player?.seekTo(pos) }
                })
                isActive = true
            }
        }
        return p
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        registerDisconnectGuards()
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopEverything()
            return START_NOT_STICKY
        }
        // Any other start must go foreground promptly (the app uses
        // startForegroundService for queue starts).
        try { startForeground(NOTIF_ID, buildNotification()) } catch (e: Exception) { }
        when (action) {
            ACTION_PLAY_QUEUE -> {
                MusicState.pausedForAudioDisconnect = false
                val q = MusicState.queue
                if (q.isNotEmpty()) {
                    val p = ensurePlayer()
                    val idx = (intent.getIntExtra(EXTRA_INDEX, 0)).coerceIn(0, q.size - 1)
                    val pos = intent.getLongExtra(EXTRA_POS, 0L)
                    p.setMediaItems(q.map { MediaItem.fromUri(it.uri) }, idx, pos)
                    p.shuffleModeEnabled = MusicState.shuffle
                    p.repeatMode = when (MusicState.repeatMode) {
                        1 -> Player.REPEAT_MODE_ALL
                        2 -> Player.REPEAT_MODE_ONE
                        else -> Player.REPEAT_MODE_OFF
                    }
                    p.setPlaybackSpeed(MusicState.speed)
                    p.prepare()
                    p.play()
                    MusicState.hasMedia = true
                    MusicState.wantsPlay = true
                    MusicState.index = idx
                    MusicState.durationMs = q[idx].durationMs
                    lastSongId = q[idx].id
                    handler.removeCallbacks(ticker)
                    handler.post(ticker)
                    savePos()
                    updateSessionState()
                    postNotification()
                }
            }
            ACTION_TOGGLE -> {
                val p = player
                if (p != null && p.isPlaying) {
                    p.pause(); savePos()
                } else {
                    // Paused, ended, or killed while she was away:
                    // rebuild if needed and play from where it froze.
                    val live = ensureRestored()
                    if (live != null) {
                        MusicState.pausedForAudioDisconnect = false
                        if (live.playbackState == Player.STATE_ENDED) live.seekTo(0)
                        live.play()
                        MusicState.wantsPlay = true
                        updateSessionState(); postNotification()
                    }
                }
            }
            ACTION_PAUSE -> { player?.pause(); savePos() }
            ACTION_NEXT -> {
                MusicState.pausedForAudioDisconnect = false
                val p = ensureRestored()
                if (p != null) {
                    if (p.hasNextMediaItem()) p.seekToNextMediaItem()
                    p.play()
                }
            }
            ACTION_PREV -> {
                MusicState.pausedForAudioDisconnect = false
                val p = ensureRestored()
                if (p != null) {
                    // Standard music-player manners: more than a few
                    // seconds in, "previous" restarts the song.
                    if (p.currentPosition > 3000) p.seekTo(0)
                    else if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem()
                    else p.seekTo(0)
                    p.play()
                }
            }
            ACTION_SEEK -> {
                val target = intent.getLongExtra(EXTRA_POS, 0L)
                val p = ensureRestored(pos = target)
                p?.seekTo(target)
                MusicState.positionMs = target
                savePos()
            }
            ACTION_SET_SHUFFLE -> {
                val on = intent.getBooleanExtra(EXTRA_BOOL, false)
                MusicState.shuffle = on
                player?.shuffleModeEnabled = on
            }
            ACTION_SET_REPEAT -> {
                val mode = intent.getIntExtra(EXTRA_INT, 0)
                MusicState.repeatMode = mode
                player?.repeatMode = when (mode) {
                    1 -> Player.REPEAT_MODE_ALL
                    2 -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            }
            ACTION_SET_SPEED -> {
                val f = intent.getFloatExtra(EXTRA_FLOAT, 1f)
                MusicState.speed = f
                player?.setPlaybackSpeed(f)
            }
            ACTION_SET_AUDIO_SETTINGS -> {
                MusicState.eqEnabled = intent.getBooleanExtra(EXTRA_BOOL, MusicState.eqEnabled)
                val levels = (intent.getStringExtra(EXTRA_STRING) ?: "")
                    .split(",").mapNotNull { it.toIntOrNull() }
                if (levels.size == 5) {
                    MusicState.eqLevelsDb = levels.map { it.coerceIn(-15, 15) }
                }
                MusicState.volumeBoostDb = intent.getIntExtra(EXTRA_INT, MusicState.volumeBoostDb)
                    .coerceIn(0, 12)
                saveAudioSettings()
                applyAudioEffects()
            }
            ACTION_SET_SLEEP -> {
                val mins = intent.getIntExtra(EXTRA_INT, 0)
                MusicState.sleepMinutes = mins
                sleepRunnable?.let { handler.removeCallbacks(it) }
                sleepRunnable = null
                if (mins > 0) {
                    val r = Runnable {
                        player?.pause()
                        MusicState.sleepMinutes = 0
                    }
                    sleepRunnable = r
                    handler.postDelayed(r, mins * 60_000L)
                }
            }
        }
        return START_STICKY
    }

    private fun stopEverything() {
        savePos()
        sleepRunnable?.let { handler.removeCallbacks(it) }
        handler.removeCallbacks(ticker)
        try { player?.stop() } catch (e: Exception) { }
        try { player?.release() } catch (e: Exception) { }
        player = null
        releaseAudioEffects()
        MusicState.playing = false
        MusicState.wantsPlay = false
        MusicState.pausedForAudioDisconnect = false
        MusicState.hasMedia = false
        MusicState.queue = emptyList()
        MusicState.index = 0
        MusicState.positionMs = 0L
        MusicState.durationMs = 0L
        MusicState.sleepMinutes = 0
        lastSongId = -1L
        try { session?.isActive = false } catch (e: Exception) { }
        try { session?.release() } catch (e: Exception) { }
        session = null
        unregisterDisconnectGuards()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // Swiping the app away in the task switcher stops the music
    // (May, 2026-11-10): background play is for when the app is
    // still open in the background, not for closing it outright.
    // (Her call: this goes for the music player specifically —
    // the radio keeps its own behavior.)
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopEverything()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        savePos()
        handler.removeCallbacks(ticker)
        try { player?.release() } catch (e: Exception) { }
        player = null
        releaseAudioEffects()
        // Keep MusicState's song/queue: the screen may still be
        // showing it when she returns, and the next play tap
        // rebuilds the player from the saved spot (2026-12-13).
        MusicState.playing = false
        MusicState.wantsPlay = false
        try { session?.release() } catch (e: Exception) { }
        session = null
        unregisterDisconnectGuards()
        super.onDestroy()
    }
}
