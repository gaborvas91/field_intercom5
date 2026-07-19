package com.fieldintercom.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin

/**
 * Mic is only ever opened while the user is actively transmitting (PTT held
 * or latched on). Playback runs continuously so incoming audio is heard the
 * instant it arrives. Because a phone never captures its own speaker output
 * while listening, and the server never sends a phone its own voice back,
 * there is no feedback path to fight.
 *
 * Sidetone: while transmitting, it feels dead and unnatural to hear nothing
 * of your own voice. We feed a reduced-volume copy of the mic straight to a
 * second, independent AudioTrack -- entirely local, no network round trip --
 * so it stays essentially instantaneous. Android mixes multiple concurrent
 * AudioTracks in hardware/HAL, so this needs no manual sample mixing.
 */
class AudioEngine(
    private val context: Context,
    private val onFrameCaptured: (ByteArray) -> Unit
) {

    companion object {
        private const val TAG = "AudioEngine"
    }

    private var audioTrack: AudioTrack? = null
    private var sidetoneTrack: AudioTrack? = null
    private var audioRecord: AudioRecord? = null

    @Volatile private var capturing = false
    private var captureThread: Thread? = null

    @Volatile var sidetoneEnabled = true
    @Volatile private var sidetoneVolume = 0.2f

    private val sampleRate = Protocol.SAMPLE_RATE
    private val frameBytes = Protocol.FRAME_BYTES

    private fun buildAudioTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        // A generous buffer (not just bare minimum) trades a little latency for
        // reliability -- PERFORMANCE_MODE_LOW_LATENCY's very small buffers were
        // demonstrably causing "disabled due to previous underrun" on real
        // hardware (confirmed in logs), which is worse than slightly-higher
        // latency: a broken low-latency track is not an improvement.
        val bufSize = maxOf(minBuf * 3, frameBytes * 6)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "AudioTrack failed to initialize (state=${track.state})")
        }
        return track
    }

    private fun logAvailableDevices(direction: Int) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val devices = audioManager.getDevices(direction)
        val label = if (direction == AudioManager.GET_DEVICES_INPUTS) "input" else "output"
        Log.d(TAG, "Available $label devices: " +
            devices.joinToString { "${deviceTypeName(it.type)}(${it.productName})" })
    }

    private fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "BUILTIN_EARPIECE"
        else -> "type_$type"
    }

    /** Finds a connected headset input device, if any -- explicitly picking this,
     *  rather than trusting default audio routing, is what actually makes some
     *  devices (Samsung's stack among them) use the headset mic instead of
     *  silently falling back to the built-in one. */
    private fun findPreferredInputDevice(): AudioDeviceInfo? {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        logAvailableDevices(AudioManager.GET_DEVICES_INPUTS)
        val preferredTypes = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        )
        val match = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type in preferredTypes }
        Log.d(TAG, if (match != null)
            "Selected input device: ${deviceTypeName(match.type)}"
        else
            "No headset input device found -- will use whatever the OS defaults to (likely built-in mic)")
        return match
    }

    private fun findPreferredOutputDevice(): AudioDeviceInfo? {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        logAvailableDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val preferredTypes = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        )
        val match = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type in preferredTypes }
        Log.d(TAG, if (match != null)
            "Selected output device: ${deviceTypeName(match.type)}"
        else
            "No headset output device found -- using default (built-in speaker)")
        return match
    }

    fun startPlayback() {
        audioTrack = buildAudioTrack()
        findPreferredOutputDevice()?.let { audioTrack?.preferredDevice = it }
        audioTrack?.play()
        Log.d(TAG, "Main playback track state=${audioTrack?.state} playState=${audioTrack?.playState}")

        sidetoneTrack = buildAudioTrack()
        findPreferredOutputDevice()?.let { sidetoneTrack?.preferredDevice = it }
        sidetoneTrack?.setVolume(sidetoneVolume)
        // Not started yet -- only plays while actively transmitting (see startCapture/stopCapture).
    }

    private var playFrameCount = 0

    /** Called on the network receive thread as mixed audio frames from other talkers arrive. */
    fun playFrame(pcm: ByteArray) {
        val result = audioTrack?.write(pcm, 0, pcm.size) ?: return
        if (result < 0) {
            Log.e(TAG, "audioTrack.write() returned error code $result " +
                "(state=${audioTrack?.state} playState=${audioTrack?.playState})")
        }
        playFrameCount++
        if (playFrameCount % 50 == 0) { // roughly every second at 20ms/frame
            Log.d(TAG, "Playback: $playFrameCount frames written so far, " +
                "last write result=$result, playState=${audioTrack?.playState}")
        }
    }

    /** volume: 0.0 (silent) to 1.0 (full). Controls the "everyone else" stream. */
    fun setVolume(volume: Float) {
        audioTrack?.setVolume(volume.coerceIn(0f, 1f))
    }

    /** How much of your own voice you hear back while transmitting. 0.0 = off. */
    fun setSidetoneVolume(volume: Float) {
        sidetoneVolume = volume.coerceIn(0f, 1f)
        sidetoneTrack?.setVolume(sidetoneVolume)
        sidetoneEnabled = sidetoneVolume > 0f
    }

    fun startCapture() {
        if (capturing) return
        capturing = true

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf, frameBytes * 2)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize
        )

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize (state=${audioRecord?.state}) -- mic capture will not work")
            capturing = false
            return
        }

        // Explicitly pick the headset as the input device rather than trusting
        // default OS routing -- this is the actual fix for "headset mic silent":
        // some devices' audio policy silently keeps using the built-in mic
        // otherwise, even with a headset connected and MODE_IN_COMMUNICATION set.
        findPreferredInputDevice()?.let { device ->
            val applied = audioRecord?.setPreferredDevice(device) ?: false
            Log.d(TAG, "setPreferredDevice(${deviceTypeName(device.type)}) applied=$applied")
        }

        try {
            audioRecord?.startRecording()
        } catch (e: IllegalStateException) {
            Log.e(TAG, "AudioRecord.startRecording() failed", e)
            capturing = false
            return
        }

        if (audioRecord?.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            Log.e(TAG, "AudioRecord did not enter RECORDING state -- mic capture will not work")
            capturing = false
            return
        }

        if (sidetoneEnabled) {
            sidetoneTrack?.play()
            Log.d(TAG, "Sidetone track state=${sidetoneTrack?.state} playState=${sidetoneTrack?.playState} volume=$sidetoneVolume")
        }

        captureThread = Thread {
            val buffer = ByteArray(frameBytes)
            var framesSinceLog = 0
            var peakSinceLog = 0
            while (capturing) {
                val read = audioRecord?.read(buffer, 0, frameBytes) ?: -1
                if (read == frameBytes) {
                    val peak = buffer.toList().chunked(2)
                        .maxOfOrNull { b -> abs(((b[1].toInt() shl 8) or (b[0].toInt() and 0xFF)).toShort().toInt()) }
                        ?: 0
                    peakSinceLog = maxOf(peakSinceLog, peak)
                    framesSinceLog++
                    // ~500ms of frames at 20ms/frame = 25 frames -- logged periodically
                    // for the whole capture session, not just once, so we can tell a
                    // genuinely silent mic from just a quiet first instant.
                    if (framesSinceLog >= 25) {
                        Log.d(TAG, "Capture peak amplitude over last ${framesSinceLog} frames: $peakSinceLog" +
                            if (peakSinceLog < 50) " -- suspiciously quiet, mic may not be actually engaged" else "")
                        framesSinceLog = 0
                        peakSinceLog = 0
                    }
                    onFrameCaptured(buffer.copyOf())
                    if (sidetoneEnabled) {
                        val sidetoneResult = sidetoneTrack?.write(buffer, 0, read) ?: 0
                        if (sidetoneResult < 0) {
                            Log.e(TAG, "sidetoneTrack.write() returned error code $sidetoneResult " +
                                "(state=${sidetoneTrack?.state} playState=${sidetoneTrack?.playState})")
                        }
                    }
                } else if (read != null && read < 0) {
                    Log.e(TAG, "AudioRecord.read() returned error code $read")
                }
            }
        }
        captureThread?.start()
    }

    fun stopCapture() {
        if (!capturing) return
        capturing = false
        captureThread?.join(200)
        captureThread = null
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null

        // Stop and clear the sidetone track so it doesn't hold or replay any
        // trailing buffered audio the next time it starts.
        sidetoneTrack?.pause()
        sidetoneTrack?.flush()
    }

    fun release() {
        stopCapture()
        audioTrack?.stop()
        audioTrack?.release()
        audioTrack = null
        sidetoneTrack?.stop()
        sidetoneTrack?.release()
        sidetoneTrack = null
    }

    // ---------------- Alert tones ----------------
    // Short, self-contained one-shot sounds, independent of the main playback
    // track, so they're unmistakably different from normal intercom audio.

    /** Pleasant two-note "ta-daa" chime for an incoming text message. */
    fun playMessageChime() {
        val segments = listOf(880.0 to 120, 1175.0 to 220)
        playToneSequence(segments, AudioAttributes.USAGE_NOTIFICATION_EVENT)
    }

    /** Deliberately different and more urgent: three low, insistent buzzes,
     *  played on the alarm stream so it stands out from a normal notification. */
    fun playDisconnectAlert() {
        val segments = listOf(
            330.0 to 220, 0.0 to 90,
            330.0 to 220, 0.0 to 90,
            330.0 to 220, 0.0 to 90,
        )
        playToneSequence(segments, AudioAttributes.USAGE_ALARM)
    }

    /** Higher-pitched, quick double-beep for "back in range" -- clearly
     *  different in both pitch and rhythm from the low disconnect alarm and
     *  from the message chime. */
    fun playReconnectAlert() {
        val segments = listOf(
            1400.0 to 90, 0.0 to 60,
            1400.0 to 90,
        )
        playToneSequence(segments, AudioAttributes.USAGE_NOTIFICATION_EVENT)
    }

    private fun playToneSequence(segments: List<Pair<Double, Int>>, usage: Int) {
        val totalSamples = segments.sumOf { (_, ms) -> sampleRate * ms / 1000 }
        val buffer = ShortArray(totalSamples)
        var offset = 0
        for ((freq, ms) in segments) {
            val n = sampleRate * ms / 1000
            for (i in 0 until n) {
                val sample = if (freq <= 0.0) {
                    0.0
                } else {
                    // Fade the first/last few ms of each note in and out a little
                    // so notes don't click against each other.
                    val fadeLen = (sampleRate * 8 / 1000).coerceAtMost(n / 2)
                    val fade = when {
                        i < fadeLen -> i.toDouble() / fadeLen
                        i > n - fadeLen -> (n - i).toDouble() / fadeLen
                        else -> 1.0
                    }
                    sin(2.0 * Math.PI * freq * i / sampleRate) * fade * 0.6
                }
                buffer[offset + i] = (sample * Short.MAX_VALUE).toInt().toShort()
            }
            offset += n
        }

        val bytes = ByteArray(buffer.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(buffer)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bytes.size)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(bytes, 0, bytes.size)
        track.play()

        val durationMs = segments.sumOf { it.second } + 200L
        Thread {
            Thread.sleep(durationMs)
            try {
                track.stop()
                track.release()
            } catch (e: Exception) {
                // already released/stopped -- fine
            }
        }.start()
    }
}
