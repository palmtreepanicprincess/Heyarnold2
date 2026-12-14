package com.arnoldsroom

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat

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
        const val ACTION_STOP = "com.arnoldsroom.music.STOP"
        const val EXTRA_INDEX = "index"
        const val EXTRA_POS = "pos"
        const val EXTRA_BOOL = "bool"
        const val EXTRA_INT = "int"
        const val EXTRA_FLOAT = "float"
        private const val CHANNEL_ID = "music_player"
        private const val NOTIF_ID = 43
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun prefs() = getSharedPreferences("arnolds_room", Context.MODE_PRIVATE)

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
        player?.let { return it }
        val p = ExoPlayer.Builder(
            this,
            DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        ).build()
        p.setWakeMode(C.WAKE_MODE_LOCAL)
        p.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true
        )
        p.addListener(object : Player.Listener {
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
                    override fun onPlay() { this@MusicService.player?.play() }
                    override fun onPause() { this@MusicService.player?.pause() }
                    override fun onSkipToNext() {
                        val pl = this@MusicService.player ?: return
                        if (pl.hasNextMediaItem()) pl.seekToNextMediaItem()
                        pl.play()
                    }
                    override fun onSkipToPrevious() {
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
                        if (live.playbackState == Player.STATE_ENDED) live.seekTo(0)
                        live.play()
                        MusicState.wantsPlay = true
                        updateSessionState(); postNotification()
                    }
                }
            }
            ACTION_PAUSE -> { player?.pause(); savePos() }
            ACTION_NEXT -> {
                val p = ensureRestored()
                if (p != null) {
                    if (p.hasNextMediaItem()) p.seekToNextMediaItem()
                    p.play()
                }
            }
            ACTION_PREV -> {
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
        MusicState.playing = false
        MusicState.wantsPlay = false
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
        // Keep MusicState's song/queue: the screen may still be
        // showing it when she returns, and the next play tap
        // rebuilds the player from the saved spot (2026-12-13).
        MusicState.playing = false
        MusicState.wantsPlay = false
        try { session?.release() } catch (e: Exception) { }
        session = null
        super.onDestroy()
    }
}
