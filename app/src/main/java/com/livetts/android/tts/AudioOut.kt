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

    /** 保护 [track] 的创建 / 取消 / 关闭（[cancel] 可从任意线程调用）。 */
    private val trackLock = Any()

    /**
     * RC03 DS-05：协作式取消标志。
     *
     * [cancel] 置位；[playBlockingPcm16] 在每个写入 / 轮询检查点看到它就立即收尾返回，
     * 不再出声。**一次性**：置位后该实例的播放调用直接返回 0（Voice 每段都新建
     * AudioOut，所以不需要 reset）。
     */
    @Volatile
    private var cancelRequested: Boolean = false

    /** Set from the audio-focus listener (main thread); read from the TTS worker. */
    @Volatile
    private var focusLost: Boolean = false

    /**
     * 立即中止本实例正在进行的播放（切卡 / 打断 / 释放）。可从任意线程调用。
     *
     * 只置标志不够：playBlocking 可能阻塞在 `AudioTrack.write(WRITE_BLOCKING)` 或
     * 5 ms 轮询里。这里先 pause + flush 把阻塞的 write 解开，播放循环随后在检查点
     * 退出；`close()` 由调用方的 finally 负责。track 为 null（尚未开播）时只置标志。
     */
    fun cancel() {
        cancelRequested = true
        val t = synchronized(trackLock) { track }
        if (t != null) {
            try {
                t.pause()
            } catch (e: Exception) {
                Log.w(TtsConfig.TAG, "cancel pause failed: ${e.message}")
            }
            try {
                t.flush()
            } catch (e: Exception) {
                Log.w(TtsConfig.TAG, "cancel flush failed: ${e.message}")
            }
        }
    }

    /**
     * Plays [pcm] (float32, mono, [sampleRate]) and returns only after the audio
     * has actually finished playing. Returns elapsed wall-clock milliseconds.
     */
    fun playBlocking(pcm: FloatArray): Long = playBlockingPcm16(toPcm16(pcm))

    fun playBlockingPcm16(pcm: ShortArray): Long {
        if (closed) throw TtsSynthesisException("AudioOut is closed")
        if (pcm.isEmpty()) return 0L
        // 已取消（切卡 / 打断）：不建轨、不出声，直接返回 0（调用方日志里 play=0ms 可见）
        if (cancelRequested) return 0L

        val track = ensureTrack(pcm.size * 2)
        focusLost = false
        val focusGranted = requestFocus()
        val start = SystemClock.elapsedRealtime()
        val totalFrames = pcm.size
        var written = 0
        var cancelled = false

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

            while (written < pcm.size) {
                if (cancelRequested) {
                    cancelled = true
                    break
                }
                val count = track.write(pcm, written, pcm.size - written, AudioTrack.WRITE_BLOCKING)
                // cancel() 会 pause + flush，阻塞中的 write 可能返回负数/0；先看取消标志
                if (cancelRequested) {
                    cancelled = true
                    break
                }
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
            if (cancelRequested) cancelled = true

            if (!cancelled) {
                try {
                    track.play()
                } catch (e: IllegalStateException) {
                    throw TtsSynthesisException("AudioTrack.play() failed: ${e.message}", e)
                }

                val expectedMs = totalFrames * 1000L / sampleRate
                val deadline = start + expectedMs + PLAYBACK_TIMEOUT_MARGIN_MS
                while (true) {
                    if (cancelRequested) {
                        cancelled = true
                        break
                    }
                    val head = track.playbackHeadPosition
                    if (head >= totalFrames) break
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
            }
            if (cancelled) {
                Log.w(
                    TtsConfig.TAG,
                    "playback cancelled at $written/$totalFrames samples " +
                        "(${SystemClock.elapsedRealtime() - start} ms)"
                )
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

    private fun ensureTrack(bytes: Int): AudioTrack = synchronized(trackLock) {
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
        created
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
        cancelRequested = true
        val t = synchronized(trackLock) {
            val cur = track
            track = null
            cur
        }
        try {
            t?.stop()
        } catch (ignored: Exception) {
        }
        try {
            t?.release()
        } catch (ignored: Exception) {
        }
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
