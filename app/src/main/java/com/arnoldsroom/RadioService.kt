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
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

// Shared, process-wide view of the stream's state. The service writes
// it; the app's UI reads it (Compose state, so the radio pop-up updates
// itself when the stream connects, stops, or errors out).
object RadioState {
    var playing by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    // Set when Bluetooth/headphones disconnect stopped the
    // stream, so the room ambience does not jump onto the
    // phone speaker either. Cleared by an explicit play tap.
    var pausedForAudioDisconnect by mutableStateOf(false)
}

// Nightwave Plaza as a foreground service (May, 2026-11-10): the radio
// keeps playing when she leaves the app, and the notification it lives
// behind can stop it. Without the service, Android would kill the
// stream soon after the app went to the background.
class RadioService : Service() {
    private var player: MediaPlayer? = null
    private var disconnectReceiverRegistered = false

    companion object {
        const val ACTION_PLAY = "com.arnoldsroom.radio.PLAY"
        const val ACTION_STOP = "com.arnoldsroom.radio.STOP"
        private const val CHANNEL_ID = "plaza_radio"
        private const val NOTIF_ID = 42
        private const val STREAM_URL = "https://radio.plaza.one/mp3"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopForAudioDisconnect() {
        if (!RadioState.playing && !RadioState.buffering) return
        // Bluetooth/headphones went away (May, 2026-12-31):
        // stop the stream rather than rerouting it to the phone
        // speaker. She can press play again when she wants it.
        RadioState.pausedForAudioDisconnect = true
        stopStream()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                stopForAudioDisconnect()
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
            if (!bluetoothStillConnected) stopForAudioDisconnect()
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
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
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

    private fun buildNotification(text: String): Notification {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Nightwave Plaza radio", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, RadioService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Nightwave Plaza")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun postNotification(text: String) {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try { mgr.notify(NOTIF_ID, buildNotification(text)) } catch (e: Exception) { }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        registerDisconnectGuards()
        when (intent?.action) {
            ACTION_STOP -> {
                stopStream()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                RadioState.pausedForAudioDisconnect = false
                // PLAY (or a plain start): go foreground right away —
                // Android requires it within seconds of the start call.
                startForeground(NOTIF_ID, buildNotification("Connecting…"))
                if (player == null) startStream()
            }
        }
        return START_STICKY
    }

    private fun startStream() {
        RadioState.buffering = true
        try {
            val mp = MediaPlayer()
            mp.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setDataSource(STREAM_URL)
            mp.setOnPreparedListener { p ->
                RadioState.buffering = false
                try {
                    p.start()
                    RadioState.playing = true
                    postNotification("● LIVE — vaporwave radio")
                } catch (e: Exception) { }
            }
            mp.setOnErrorListener { _, _, _ ->
                stopStream()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                true
            }
            player = mp
            mp.prepareAsync()
        } catch (e: Exception) {
            RadioState.buffering = false
        }
    }

    private fun stopStream() {
        try { player?.stop() } catch (e: Exception) { }
        try { player?.release() } catch (e: Exception) { }
        player = null
        RadioState.playing = false
        RadioState.buffering = false
    }

    // Swiping the app away in the task switcher stops the radio
    // too (May, 2026-11-10): same rule as the music player.
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopStream()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopStream()
        unregisterDisconnectGuards()
        super.onDestroy()
    }
}
