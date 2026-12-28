package dev.tvdive

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder

/** Names for the microphones Android reports, so the log and phone page are readable. */
object MicInfo {
    fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built-in mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "usb device"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb headset"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headset"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "remote submix"
        AudioDeviceInfo.TYPE_TELEPHONY -> "telephony"
        AudioDeviceInfo.TYPE_HDMI -> "hdmi"
        AudioDeviceInfo.TYPE_FM_TUNER -> "fm tuner"
        AudioDeviceInfo.TYPE_TV_TUNER -> "tv tuner"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "line in"
        AudioDeviceInfo.TYPE_IP -> "ip"
        AudioDeviceInfo.TYPE_BUS -> "bus"
        else -> "type $type"
    }

    fun describe(device: AudioDeviceInfo?): String {
        if (device == null) return "unknown device"
        return typeName(device.type) + " \"" + device.productName + "\""
    }

    fun inputs(ctx: Context): List<AudioDeviceInfo> {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        } catch (e: Exception) {
            emptyList()
        }
    }
}

/**
 * Records 16 kHz mono 16-bit audio on its own thread and hands out 50 ms chunks.
 *
 * Android has several "recording sources" and a box may only feed real sound to some of them.
 * With [probe] on (used by the mic check on the setup screen), a source that gives nothing but
 * digital silence is dropped after a moment and the next one is tried. The first source that
 * delivers real sound is reported through [onWorkingSource] so it can be used straight away next time.
 *
 * All callbacks run on the recording thread.
 */
class Mic(
    private val ctx: Context,
    private val preferredType: Int,
    private val preferredSource: Int,
    private val probe: Boolean,
    private val onChunk: (ByteArray) -> Unit,
    private val onLevel: (Int) -> Unit,
    private val onInfo: (String) -> Unit,
    private val onWorkingSource: (Int) -> Unit,
    private val onError: (String) -> Unit
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        val t = Thread({ record() }, "tvdive-mic")
        thread = t
        t.start()
    }

    /** Asks the recording thread to stop, and waits up to [waitMs] for it to let go of the microphone. */
    fun stop(waitMs: Long = 0) {
        running = false
        val t = thread
        if (waitMs > 0 && t != null && t !== Thread.currentThread()) {
            try {
                t.join(waitMs)
            } catch (ignored: InterruptedException) {
            }
        }
    }

    private fun record() {
        val order = sourceOrder(preferredSource)
        try {
            // In probe mode, walk the list once looking for a source with real sound.
            if (probe) {
                var anyOpened = false
                for (source in order) {
                    if (!running) return
                    when (session(source, giveUpOnSilence = true)) {
                        Outcome.STOPPED -> return
                        Outcome.SILENT -> {
                            anyOpened = true
                            AppLog.add("mic", sourceName(source) + " gave only silence, trying the next source")
                        }
                        Outcome.UNAVAILABLE -> Unit
                    }
                }
                if (running && anyOpened) onInfo(SILENT_NOTE)
            }
            // Normal mode, or nothing but silence everywhere: stay on the first source that opens.
            for (source in order) {
                if (!running) return
                when (session(source, giveUpOnSilence = false)) {
                    Outcome.STOPPED, Outcome.SILENT -> return
                    Outcome.UNAVAILABLE -> Unit
                }
            }
            if (running) onError("No microphone could be opened on this device.")
        } catch (e: Exception) {
            onError("Microphone error: " + (e.message ?: e.javaClass.simpleName))
        } finally {
            running = false
        }
    }

    private enum class Outcome { STOPPED, SILENT, UNAVAILABLE }

    /** Records from one source until stopped. Returns early when it cannot be opened, or (if asked) stays silent. */
    @SuppressLint("MissingPermission")
    private fun session(source: Int, giveUpOnSilence: Boolean): Outcome {
        val minBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufferSize = maxOf(minBuffer, RATE) // at least half a second of room
        val recorder = try {
            AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize)
        } catch (e: Exception) {
            AppLog.add("mic", sourceName(source) + " cannot be used: " + e.message)
            return Outcome.UNAVAILABLE
        }
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                AppLog.add("mic", sourceName(source) + " did not open")
                return Outcome.UNAVAILABLE
            }
            if (preferredType > 0) {
                val wanted = MicInfo.inputs(ctx).firstOrNull { it.type == preferredType }
                if (wanted != null) recorder.setPreferredDevice(wanted)
            }
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                AppLog.add("mic", sourceName(source) + " did not start (another app may be using the microphone)")
                return Outcome.UNAVAILABLE
            }
            val routed = try {
                recorder.routedDevice
            } catch (e: Exception) {
                null
            }
            onInfo("recording with " + sourceName(source) + " from " + MicInfo.describe(routed))

            val buffer = ByteArray(CHUNK_BYTES)
            var totalBytes = 0L
            var heardSomething = false
            var warnedSilent = false
            while (running) {
                val n = recorder.read(buffer, 0, buffer.size)
                if (n < 0) {
                    onError("Microphone read error $n.")
                    running = false
                    return Outcome.STOPPED
                }
                if (n == 0) continue

                var sumSquares = 0.0
                var nonZero = false
                var i = 0
                while (i + 1 < n) {
                    val sample = (buffer[i].toInt() and 0xff) or (buffer[i + 1].toInt() shl 8)
                    if (sample != 0) nonZero = true
                    sumSquares += (sample * sample).toDouble()
                    i += 2
                }
                if (nonZero && !heardSomething) {
                    heardSomething = true
                    onWorkingSource(source)
                }
                val rms = Math.sqrt(sumSquares / maxOf(n / 2, 1)) / 32768.0
                onLevel(levelPercent(rms))
                onChunk(buffer.copyOf(n))

                totalBytes += n
                if (!heardSomething && totalBytes > SILENCE_BYTES) {
                    if (giveUpOnSilence) return Outcome.SILENT
                    if (!warnedSilent) {
                        warnedSilent = true
                        onInfo(SILENT_NOTE)
                    }
                }
            }
            return Outcome.STOPPED
        } finally {
            try {
                recorder.stop()
            } catch (ignored: Exception) {
            }
            try {
                recorder.release()
            } catch (ignored: Exception) {
            }
        }
    }

    companion object {
        const val RATE = 16000
        const val CHUNK_BYTES = 1600 // 50 ms of 16 kHz mono 16-bit audio
        const val SILENT_NOTE = "the mic is sending pure silence"
        private const val SILENCE_BYTES = RATE * 2L * 3L / 2L // one and a half seconds

        private val SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )

        /** The sources to try, starting with the one that worked before (if any). */
        fun sourceOrder(preferred: Int): List<Int> {
            val order = ArrayList<Int>()
            if (SOURCES.contains(preferred)) order.add(preferred)
            for (source in SOURCES) if (source != preferred) order.add(source)
            return order
        }

        /** Maps loudness to 0..100 on a decibel scale: -60 dB is 0 and -10 dB is 100. */
        fun levelPercent(rms: Double): Int {
            val db = 20.0 * Math.log10(rms + 1e-7)
            return ((db + 60.0) * 2.0).toInt().coerceIn(0, 100)
        }

        fun sourceName(source: Int): String = when (source) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            MediaRecorder.AudioSource.MIC -> "MIC"
            MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
            MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
            MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
            else -> "source $source"
        }
    }
}
