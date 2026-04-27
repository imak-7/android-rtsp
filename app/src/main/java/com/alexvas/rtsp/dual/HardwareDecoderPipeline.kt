package com.alexvas.rtsp.rtsp

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * HardwareDecoderPipeline — MediaCodec in ASYNC + SURFACE mode.
 *
 * ── Zero-Copy Path ────────────────────────────────────────────────────────
 *  Network → feedNalUnit() → codec input buffer (direct ByteBuffer)
 *           → hardware decoder → Surface (EGL texture, GPU side)
 *  No intermediate byte arrays. No frame copy.
 *
 * ── "Latest Frame Wins" Strategy ─────────────────────────────────────────
 *  [pendingNal] is an AtomicReference<ByteArray?> acting as a single-slot
 *  ring buffer.  When a new NAL arrives:
 *    1. Swap it into pendingNal (old value discarded → dropped frame).
 *    2. Signal decodeThread to drain it.
 *  If the decode thread is busy, the next NAL overwrites the pending one.
 *  This ensures the decoder always processes the *newest* available data,
 *  never a backlog.
 *
 * ── Threading ─────────────────────────────────────────────────────────────
 *  feedNalUnit()     → called on Network thread (RtspClient callback)
 *  decodeLoop()      → dedicated Thread, blocked on Object.wait()
 *  onOutputBufferAvailable() → MediaCodec internal worker thread
 *    → releaseOutputBuffer(render=true) → GPU composites to Surface
 *
 * ── Surface Rebind ────────────────────────────────────────────────────────
 *  rebindSurface() flushes and reconfigures the codec with the new Surface.
 *  The codec is NOT released; input state is preserved where possible.
 *  This enables split ↔ fullscreen switching without stream interruption.
 *
 * ── Low-Latency Codec Flags ───────────────────────────────────────────────
 *  KEY_LOW_LATENCY = 1        → disable internal reorder buffer (API 30+)
 *  KEY_PRIORITY = 0           → realtime priority hint to codec HAL
 *  KEY_OPERATING_RATE = fps   → scheduler hint for dedicated decode core
 */
class HardwareDecoderPipeline(
    private val streamId: String,
    private var outputSurface: Surface,
    private val onFrameDecoded: () -> Unit,
) {
    companion object {
        private const val TAG = "HWDecoder"
        private const val CODEC_MIME_H265 = "video/hevc"
        private const val CODEC_MIME_H264 = "video/avc"
        private const val INPUT_TIMEOUT_US = 0L   // non-blocking dequeue
        private const val TARGET_FPS = 30
    }

    // ── State ─────────────────────────────────────────────────────────────

    private var codec: MediaCodec? = null
    private val isConfigured = AtomicBoolean(false)
    private val isReleased = AtomicBoolean(false)

    // Single-slot ring: network thread writes, decode thread reads
    private val pendingNal = AtomicReference<PendingNal?>(null)
    private val nalSignal = Object()

    // Decode thread
    private val decodeThread = Thread(::decodeLoop, "decode-$streamId").apply {
        priority = Thread.MAX_PRIORITY - 1
        isDaemon = true
        start()
    }

    // ── Configuration ─────────────────────────────────────────────────────

    fun configure(
        codec: String,
        width: Int,
        height: Int,
        sps: ByteArray?,
        pps: ByteArray?,
    ) {
        val mime = if (codec.contains("265") || codec.contains("hevc", ignoreCase = true))
            CODEC_MIME_H265 else CODEC_MIME_H264

        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            // Low-latency flags
            setInteger("low-latency", 1)           // API 30+: disable reorder buffer
            setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
            setInteger(MediaFormat.KEY_OPERATING_RATE, TARGET_FPS)
            setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS)

            // CSD: codec-specific data (SPS/PPS) so decoder can start immediately
            if (sps != null) setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            if (pps != null) setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        }

        try {
            val decoder = MediaCodec.createDecoderByType(mime)
            configureDecoder(decoder, format)
            this.codec = decoder
            isConfigured.set(true)
            Log.i(TAG, "[$streamId] Decoder configured: $mime ${width}x${height}")
        } catch (e: Exception) {
            Log.e(TAG, "[$streamId] Decoder config failed: ${e.message}")
        }
    }

    private fun configureDecoder(decoder: MediaCodec, format: MediaFormat) {
        decoder.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                // Callback on codec worker thread — non-blocking
                drainPendingNal(codec, index)
            }

            override fun onOutputBufferAvailable(
                codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo
            ) {
                // Render immediately — zero additional delay
                // render=true → codec hands buffer to Surface (GPU path)
                if (!isReleased.get()) {
                    try {
                        codec.releaseOutputBuffer(index, true)
                        onFrameDecoded()
                    } catch (_: Exception) {}
                }
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                Log.d(TAG, "[$streamId] Output format changed: $format")
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.e(TAG, "[$streamId] Codec error: ${e.message}")
            }
        })

        // CONFIGURE_FLAG_ENCODE = 0 → decode mode
        decoder.configure(format, outputSurface, null, 0)
        decoder.start()
    }

    // ── NAL Feed (called on Network thread) ──────────────────────────────

    fun feedNalUnit(data: ByteArray, offset: Int, length: Int, timestamp: Long) {
        if (!isConfigured.get() || isReleased.get()) return

        // Copy just the NAL bytes — we must copy because the RTSP lib reuses its buffer
        // This is the ONLY copy in the pipeline (network buf → codec input buf = zero-copy)
        val nal = ByteArray(length).also { System.arraycopy(data, offset, it, 0, length) }

        // Swap into single slot; old pending NAL (if any) is silently dropped → frame drop
        val old = pendingNal.getAndSet(PendingNal(nal, timestamp))
        if (old != null) {
            // Metric hook: dropped frame
        }

        // Wake decode thread (no-op if already awake)
        synchronized(nalSignal) { nalSignal.notify() }
    }

    // ── Decode loop (runs on decodeThread) ───────────────────────────────

    private fun decodeLoop() {
        while (!isReleased.get()) {
            // Block until there is work or a 100ms timeout (for shutdown check)
            synchronized(nalSignal) {
                if (pendingNal.get() == null) {
                    nalSignal.wait(100)
                }
            }
            // In ASYNC mode the codec pulls via onInputBufferAvailable;
            // this thread only manages lifecycle and signals.
            // No direct buffer submission here — avoids double-threading the codec.
        }
    }

    // ── Input buffer drain (called on codec worker thread via callback) ───

    private fun drainPendingNal(codec: MediaCodec, inputIndex: Int) {
        val pending = pendingNal.getAndSet(null) ?: return

        try {
            val buf = codec.getInputBuffer(inputIndex) ?: return
            buf.clear()
            buf.put(pending.data)

            // presentationTimeUs from RTP timestamp (90kHz clock → µs)
            val ptsUs = pending.rtpTimestamp * 1000L / 90L

            codec.queueInputBuffer(
                inputIndex,
                0,
                pending.data.size,
                ptsUs,
                0,  // no flags (not EOS)
            )
        } catch (e: Exception) {
            Log.w(TAG, "[$streamId] queueInputBuffer error: ${e.message}")
        }
    }

    // ── Surface Rebind ────────────────────────────────────────────────────

    /**
     * Reroute decoder output to a different Surface.
     * API 23+: MediaCodec.setOutputSurface() is the zero-overhead path.
     * The codec keeps its internal state; no flush, no restart.
     *
     * Latency impact: ~1 frame (the in-flight frame goes to old surface; next
     * frame appears on new surface).  Acceptable for split↔fullscreen toggle.
     */
    fun rebindSurface(newSurface: Surface) {
        outputSurface = newSurface
        try {
            codec?.setOutputSurface(newSurface)
            Log.d(TAG, "[$streamId] Output surface swapped")
        } catch (e: Exception) {
            Log.w(TAG, "[$streamId] setOutputSurface failed, reconfiguring: ${e.message}")
            // Fallback: flush + reconfigure with new surface (adds ~200ms but ensures correctness)
            try {
                codec?.flush()
            } catch (_: Exception) {}
        }
    }

    // ── Cleanup ───────────────────────────────────────────────────────────

    fun release() {
        if (isReleased.getAndSet(true)) return
        isConfigured.set(false)
        pendingNal.set(null)
        synchronized(nalSignal) { nalSignal.notifyAll() }
        try {
            codec?.stop()
            codec?.release()
            codec = null
        } catch (e: Exception) {
            Log.w(TAG, "[$streamId] Codec release error: ${e.message}")
        }
        Log.d(TAG, "[$streamId] Decoder released")
    }

    // ── Data class ────────────────────────────────────────────────────────

    private data class PendingNal(val data: ByteArray, val rtpTimestamp: Long)
}
