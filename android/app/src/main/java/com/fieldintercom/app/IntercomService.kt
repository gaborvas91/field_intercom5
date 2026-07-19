package com.fieldintercom.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat

class IntercomService : Service() {

    interface StatusListener {
        fun onStatusChanged(status: NetworkClient.ConnectionStatus)
    }

    /** Optional listener the latency test screen attaches while it's open. */
    interface DiagnosticsListener {
        /** Called whenever an audio frame arrives carrying a non-zero origin timestamp --
         *  i.e. during an active loopback test, this is a frame of the phone's own voice
         *  coming back through the full pipeline. */
        fun onLoopbackFrame(originTimestampMs: Long)
    }

    interface MuteListener {
        fun onMuteChanged(muted: Boolean)
    }

    interface MicKillListener {
        fun onMicKilled()
    }

    interface ForceLogoutListener {
        fun onForceLogout()
    }

    interface MessageListener {
        fun onTextMessage(text: String)
    }

    private val binder = LocalBinder()
    inner class LocalBinder : Binder() {
        fun getService(): IntercomService = this@IntercomService
    }

    // Each of these immediately pushes current state to a newly attached
    // listener, not just future changes -- otherwise a listener that attaches
    // *after* a state change already happened (a very common race: the
    // network thread can flip to CONNECTED before an Activity has finished
    // binding) would silently miss it and show stale info until the next
    // actual change.
    var statusListener: StatusListener? = null
        set(value) {
            field = value
            value?.onStatusChanged(lastKnownStatus)
        }

    var muteListener: MuteListener? = null
        set(value) {
            field = value
            value?.onMuteChanged(isForceMuted)
        }

    var diagnosticsListener: DiagnosticsListener? = null
    var messageListener: MessageListener? = null
    var micKillListener: MicKillListener? = null
    var forceLogoutListener: ForceLogoutListener? = null

    private var lastKnownStatus = NetworkClient.ConnectionStatus.CONNECTING
    var isForceMuted = false
        private set

    private lateinit var networkClient: NetworkClient
    private lateinit var audioEngine: AudioEngine
    private lateinit var audioManager: AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    var isTransmitting = false
        private set

    // Alerts are gated by a hard cooldown, separately for "just went out of
    // range" and "just came back" -- this guarantees at most one alert per
    // direction per cooldown window, no matter how many times the underlying
    // connection status flaps around in between.
    private var lastDisconnectAlertAt = 0L
    private var lastReconnectAlertAt = 0L
    @Volatile private var warningsMuted = false

    companion object {
        private const val CHANNEL_ID = "intercom_channel"
        private const val NOTIFICATION_ID = 1
        private const val ALERT_COOLDOWN_MS = 8000L
    }

    override fun onCreate() {
        super.onCreate()

        audioEngine = AudioEngine(this) { pcm -> networkClient.sendAudioFrame(pcm) }
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        setUpAudioRouting()

        networkClient = NetworkClient(object : NetworkClient.Listener {
            override fun onStatusChanged(status: NetworkClient.ConnectionStatus) {
                mainHandler.post {
                    val wasConnected = lastKnownStatus == NetworkClient.ConnectionStatus.CONNECTED
                    val wasOutOfRange = lastKnownStatus == NetworkClient.ConnectionStatus.OUT_OF_RANGE
                    lastKnownStatus = status
                    statusListener?.onStatusChanged(status)

                    val now = SystemClock.elapsedRealtime()

                    if (wasConnected && status == NetworkClient.ConnectionStatus.OUT_OF_RANGE) {
                        if (!warningsMuted && now - lastDisconnectAlertAt >= ALERT_COOLDOWN_MS) {
                            lastDisconnectAlertAt = now
                            audioEngine.playDisconnectAlert()
                            vibrate(longArrayOf(0, 300, 150, 300, 150, 300))
                        }
                    } else if (wasOutOfRange && status == NetworkClient.ConnectionStatus.CONNECTED) {
                        if (!warningsMuted && now - lastReconnectAlertAt >= ALERT_COOLDOWN_MS) {
                            lastReconnectAlertAt = now
                            audioEngine.playReconnectAlert()
                            vibrate(longArrayOf(0, 150))
                        }
                    }
                }
            }

            override fun onAudioReceived(pcm: ByteArray, originTimestampMs: Long) {
                audioEngine.playFrame(pcm)
                if (originTimestampMs != 0L) {
                    mainHandler.post { diagnosticsListener?.onLoopbackFrame(originTimestampMs) }
                }
            }

            override fun onMuteChanged(muted: Boolean) {
                mainHandler.post {
                    isForceMuted = muted
                    if (muted) stopTalking()
                    muteListener?.onMuteChanged(muted)
                }
            }

            override fun onMicKill() {
                mainHandler.post {
                    stopTalking()
                    micKillListener?.onMicKilled()
                }
            }

            override fun onForceLogout() {
                mainHandler.post {
                    stopTalking()
                    networkClient.forceStop()
                    forceLogoutListener?.onForceLogout()
                }
            }

            override fun onTextMessage(text: String) {
                mainHandler.post {
                    audioEngine.playMessageChime()
                    vibrate(longArrayOf(0, 80, 60, 80))
                    messageListener?.onTextMessage(text)
                }
            }
        })

        audioEngine.startPlayback()
        startForegroundNotification()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun login(serverAddress: String, password: String, deviceName: String, callback: (Boolean) -> Unit) {
        networkClient.login(serverAddress, password, deviceName) { success ->
            mainHandler.post { callback(success) }
        }
    }

    fun setVolume(volume: Float) {
        audioEngine.setVolume(volume)
    }

    fun setSidetoneVolume(volume: Float) {
        audioEngine.setSidetoneVolume(volume)
    }

    fun setWarningsMuted(muted: Boolean) {
        warningsMuted = muted
    }

    /** callback(roundTripMs) is invoked on the main thread when the reply arrives. */
    fun pingTest(callback: (Long) -> Unit) {
        networkClient.sendPing { rtt -> mainHandler.post { callback(rtt) } }
    }

    fun startLoopbackTest() = networkClient.startLoopbackTest()
    fun stopLoopbackTest() = networkClient.stopLoopbackTest()

    fun startTalking() {
        if (isTransmitting || isForceMuted) return
        isTransmitting = true
        audioEngine.startCapture()
    }

    fun stopTalking() {
        if (!isTransmitting) return
        isTransmitting = false
        audioEngine.stopCapture()
    }

    fun logout() {
        stopTalking()
        networkClient.logout()
    }

    override fun onDestroy() {
        stopTalking()
        networkClient.logout()
        audioEngine.release()
        tearDownAudioRouting()
        super.onDestroy()
    }

    /**
     * Without this, some devices (Samsung's audio stack on Android 8-10,
     * including the S9, is a known offender) won't properly engage a wired
     * headset's microphone even though it's plugged in -- capture silently
     * returns silence instead of the headset mic's signal, which is exactly
     * "the button works but there's no audio at all, not even sidetone"
     * symptom. MODE_IN_COMMUNICATION tells the OS this is a live two-way
     * voice session, which is what makes it actually route the headset mic
     * (and, for Bluetooth headsets, is also required for the SCO link).
     *
     * isSpeakerphoneOn=true keeps the *default* output on the loud main
     * speaker (matching the original hands-free design) when no headset is
     * connected -- a connected wired/Bluetooth headset takes routing
     * priority over this automatically once one is attached.
     */
    private fun setUpAudioRouting() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = true
    }

    private fun tearDownAudioRouting() {
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = false
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    private fun vibrate(pattern: LongArray) {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = getSystemService(VibratorManager::class.java)
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        vibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }
}
