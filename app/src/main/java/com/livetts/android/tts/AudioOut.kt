package com.livetts.android.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import kotlin.math.round

/**
 * Blocking 22050 Hz mono 16-bit playback.
 *
 * Why 16-bit: the task fixes this format, and it is 44,100 B/s for 22050 mono,
 * half the traffic of ENCODING_PCM_FLOAT. The conversion mirrors the PC reference
 * `probe\run_tts.py` exactly:
 *
 *     clip(x, -1, 1); round(x * 32767); cast to int16
 *
 * `rint` is round-half-to-even, matching numpy.round. Math.round (half up) would
 * differ on exact .5 ties, i.e. very rarely, by one LSB.
 *
 * Playback completion is decided by read()ing the real playback head position,
 * not by sleeping for the audio duration. A fixed sleep is what made the
 * HarmonyOS engine return early and cut off the tail (SPEC section 7).
 * Polling is 5 ms; the loop also stops on audio-focus loss and on a watchdog.
 *
 * The AudioTrack is created once and reused. Create/stop/release churn is a known
 * problem in the HarmonyOS implementation and buys nothing in MODE_STREAM here.
 *
 * TODO(audio): SPEC section 7 leaves two choices unmeasured on Android:
 *   1) 22050 Hz direct output (this file) vs pre-resampling to the device rate;
 *   2) ENCODING_PCM_16BIT (task requirement) vs ENCODING_PCM_FLOAT (fewer LSBs).
 * Both need a real-device listening / latency comparison before changing.
 */
class AudioOut(
    private val context: Context? = null,
    private val sampleRate: Int = TtsConfig.SAMPLE_RATE,
) : AutoCloseable {

    private var track: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null
    private var audioManager: AudioManager? = null
    private var closed: Boolean = false

    /** Set from the audio-focus listener (main thread); read from the TTS worker. */
    @Volatile
    private var focusLost: Boolean = false

    /**
     * 最近一次 [playBlocking] 是否**真的播到了结尾**。
     *
     * true = playbackHeadPosition 到达总帧数（正常播完）；false = 空音频 / 音频焦点丢失 /
     * 看门狗超时 / 抛异常。首次 AI 语音提示只有在 true 且耗时 > 0 时才写「已播过」标记，
     * 被打断或没出声的情况下次会重试（宁可重复不可漏播）。
     */
    @Volatile
    var lastPlaybackCompleted: Boolean = false
        private set

    /**
     * Plays [pcm] (float32, mono, [sampleRate]) and returns only after the audio
     * has actually finished playing. Returns elapsed wall-clock milliseconds.
     */
    fun playBlocking(pcm: FloatArray): Long = playBlockingPcm16(toPcm16(pcm))

    fun playBlockingPcm16(pcm: ShortArray): Long {
        if (closed) throw TtsSynthesisException("AudioOut is closed")
        lastPlaybackCompleted = false
        if (pcm.isEmpty()) return 0L

        val track = ensureTrack(pcm.size * 2)
        focusLost = false
        val focusGranted = requestFocus()
        val start = SystemClock.elapsedRealtime()
        val totalFrames = pcm.size

        try {
            // Reset the playback head so the position read below is per-utterance.
            // The calls are individually guarded: AudioTrack throws IllegalStateException
            // when a transition is not valid, and a stale head must not abort playback.
            try {
                track.flush()
                track.stop()
            } catch (e: IllegalStateException) {
                Log.w(TtsConfig.TAG, "resetting AudioTrack before playback failed: ${e.message}")
            }

            var written = 0
            while (written < pcm.size) {
                val count = track.write(pcm, written, pcm.size - written, AudioTrack.WRITE_BLOCKING)
                if (count < 0) {
                    throw TtsSynthesisException(
                        "AudioTrack.write failed with $count after $written/${pcm.size} samples " +
                            "(ERROR_DEAD_OBJECT=-6, ERROR_BAD_VALUE=-2, ERROR_INVALID_OPERATION=-3)"
                    )
                }
                if (count == 0) {
                    throw TtsSynthesisException(
                        "AudioTrack.write returned 0 at $written/${pcm.size} samples"
                    )
                }
                written += count
            }

            try {
                track.play()
            } catch (e: IllegalStateException) {
                throw TtsSynthesisException("AudioTrack.play() failed: ${e.message}", e)
            }

            val expectedMs = totalFrames * 1000L / sampleRate
            val deadline = start + expectedMs + PLAYBACK_TIMEOUT_MARGIN_MS
            while (true) {
                val head = track.playbackHeadPosition
                if (head >= totalFrames) {
                    lastPlaybackCompleted = true
                    break
                }
                if (focusLost) {
                    Log.w(TtsConfig.TAG, "audio focus lost, stopping playback at $head/$totalFrames")
                    break
                }
                if (SystemClock.elapsedRealtime() > deadline) {
                    Log.w(
                        TtsConfig.TAG,
                        "playback watchdog fired at $head/$totalFrames frames " +
                            "($expectedMs ms expected); stopping"
                    )
                    break
                }
                Thread.sleep(POLL_INTERVAL_MS)
            }
        } finally {
            try {
                track.stop()
            } catch (e: IllegalStateException) {
                Log.w(TtsConfig.TAG, "stopping AudioTrack failed: ${e.message}")
            }
            abandonFocus(focusGranted)
        }
        val elapsed = SystemClock.elapsedRealtime() - start
        Log.i(
            TtsConfig.TAG,
            "played $totalFrames samples (${totalFrames / sampleRate.toDouble()} s) in $elapsed ms"
        )
        return elapsed
    }

    /** PCM conversion, public so the WAV writer / tests can reuse it. */
    fun toPcm16(pcm: FloatArray): ShortArray {
        val out = ShortArray(pcm.size)
        for (index in pcm.indices) {
            val clamped = pcm[index].coerceIn(-1.0f, 1.0f).toDouble()
            out[index] = round(clamped * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    // ----------------------------------------------------------------- track

    private fun ensureTrack(bytes: Int): AudioTrack {
        val existing = track
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) return existing
        existing?.release()
        track = null

        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            throw TtsSynthesisException(
                "AudioTrack.getMinBufferSize($sampleRate, MONO, 16BIT) = $minBuffer; " +
                    "this device rejects 22050 Hz 16-bit mono"
            )
        }
        val bufferBytes = maxOf(minBuffer, minOf(bytes, MAX_TRACK_BUFFER_BYTES))
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val created = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferBytes)
                .build()
        } catch (e: Exception) {
            throw TtsSynthesisException("AudioTrack.Builder failed: ${e.message}", e)
        }
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            created.release()
            throw TtsSynthesisException(
                "AudioTrack state=${created.state} after build; 22050 Hz mono 16-bit unsupported"
            )
        }
        track = created
        Log.i(
            TtsConfig.TAG,
            "AudioTrack ready: ${sampleRate} Hz mono 16-bit, buffer=$bufferBytes B"
        )
        return created
    }

    // ----------------------------------------------------------------- focus

    private fun requestFocus(): Boolean {
        val service = context ?: return false
        val manager = service.getSystemService(AudioManager::class.java) ?: return false
        audioManager = manager
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    focusLost = true
                }
            }
            .build()
        focusRequest = request
        val result = manager.requestAudioFocus(request)
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TtsConfig.TAG, "audio focus not granted ($result); playing anyway")
            return false
        }
        return true
    }

    private fun abandonFocus(granted: Boolean) {
        if (!granted) return
        val manager = audioManager ?: return
        val request = focusRequest ?: return
        try {
            manager.abandonAudioFocusRequest(request)
        } catch (e: Exception) {
            Log.w(TtsConfig.TAG, "abandonAudioFocusRequest failed: ${e.message}")
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            track?.stop()
        } catch (ignored: Exception) {
        }
        try {
            track?.release()
        } catch (ignored: Exception) {
        }
        track = null
        if (focusRequest != null) abandonFocus(true)
        focusRequest = null
        audioManager = null
        Log.i(TtsConfig.TAG, "AudioOut closed")
    }

    private companion object {
        const val POLL_INTERVAL_MS = 5L
        const val PLAYBACK_TIMEOUT_MARGIN_MS = 2_000L
        const val MAX_TRACK_BUFFER_BYTES = 1 shl 20
    }
}
