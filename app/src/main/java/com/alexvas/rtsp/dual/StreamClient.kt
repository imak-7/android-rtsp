package com.alexvas.rtsp.rtsp

import android.util.Log
import android.view.Surface
import com.alexeyvasilyev.rtsp.RtspClient
import com.alexeyvasilyev.rtsp.RtspClientListener
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * StreamClient wraps the alexeyvasilyev RTSP client.
 *
 * LATENCY STRATEGY:
 *  - frame queue size = 1  → decoder never backlogs; old frames are immediately discarded.
 *  - VIDEO_FRAMERATE_LIMIT not set → decoder runs as fast as hardware permits.
 *  - Surface-mode decoding → frames go GPU-texture path, zero byte-copy.
 *  - Freeze detection via lastFrameTs watchdog (coroutine, not UI thread).
 *
 * TRANSPORT:
 *  - Tries UDP first (lowest latency, single-packet frames).
 *  - Falls back to TCP if UDP fails (keepAlive/re-order overhead accepted).
 *
 * THREADING:
 *  - Network I/O: dedicated Thread created by RtspClient internally.
 *  - Decode: MediaCodec async callback on codec worker thread.
 *  - Render: codec releases buffer directly to Surface (GPU thread).
 *  - Watchdog: coroutine on [watchdogScope] — never touches UI thread.
 */
class StreamClient(
    private val streamId: String,
    private val url: String,
    private val username: String = "",
    private val password: String = "",
    private val listener: StreamEventListener,
) {
    companion object {
        private const val TAG = "StreamClient"
        private const val FREEZE_TIMEOUT_MS = 3_000L   // trigger reconnect if no frame for 3 s
        private const val RECONNECT_DELAY_MS = 1_000L
        private const val MAX_RECONNECT_ATTEMPTS = 10
    }

    // ── State ────────────────────────────────────────────────────────────────
    private var rtspClient: RtspClient? = null
    private var decoderPipeline: HardwareDecoderPipeline? = null
    private var currentSurface: Surface? = null

    private val isRunning = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)
    private val lastFrameTs = AtomicLong(0L)
    private var reconnectCount = 0

    private val clientScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var watchdogJob: Job? = null
    private var useTcp = false   // start with UDP

    // ── Public API ───────────────────────────────────────────────────────────

    fun start(surface: Surface) {
        if (isRunning.getAndSet(true)) return
        currentSurface = surface
        reconnectCount = 0
        connect()
        startWatchdog()
    }

    fun stop() {
        isRunning.set(false)
        watchdogJob?.cancel()
        clientScope.launch { disconnect() }
    }

    /**
     * Bind a new Surface without stopping the stream.
     * Called by ViewModeController on split ↔ fullscreen toggle.
     * The decoder pipeline re-routes output to the new Surface.
     * No RTSP session is torn down.
     */
    fun rebindSurface(newSurface: Surface) {
        currentSurface = newSurface
        decoderPipeline?.rebindSurface(newSurface)
        Log.d(TAG, "[$streamId] Surface rebound — stream NOT interrupted")
    }

    fun isConnected() = isConnected.get()

    // ── Connection ───────────────────────────────────────────────────────────

    private fun connect() {
        clientScope.launch {
            try {
                val surface = currentSurface ?: run {
                    Log.e(TAG, "[$streamId] No surface — cannot connect")
                    return@launch
                }

                // Build decoder pipeline BEFORE connecting so first IDR can be decoded immediately
                decoderPipeline = HardwareDecoderPipeline(
                    streamId = streamId,
                    outputSurface = surface,
                    onFrameDecoded = { lastFrameTs.set(System.currentTimeMillis()) },
                )

                val client = buildRtspClient(surface)
                rtspClient = client

                // RtspClient.start() is synchronous blocking — runs on this IO thread
                client.start()

            } catch (e: Exception) {
                Log.e(TAG, "[$streamId] Connection error: ${e.message}")
                scheduleReconnect()
            }
        }
    }

    private fun disconnect() {
        try {
            rtspClient?.stop()
            rtspClient = null
            decoderPipeline?.release()
            decoderPipeline = null
            isConnected.set(false)
        } catch (e: Exception) {
            Log.w(TAG, "[$streamId] Disconnect error: ${e.message}")
        }
    }

    private fun buildRtspClient(surface: Surface): RtspClient {
        val pipeline = decoderPipeline!!

        return RtspClient.Builder(url)
            .apply {
                if (username.isNotEmpty()) credentials(username, password)
                // UDP primary; TCP fallback toggled by useTcp flag
                requestVideo(true)
                requestAudio(false)   // drone ops: video only
                // alexeyvasilyev lib: frame queue = 1 → "latest frame wins" semantics
                videoFrameQueueSize(1)
                // Transport
                if (useTcp) {
                    Log.i(TAG, "[$streamId] Using TCP transport (fallback)")
                    rtpOverTcp(true)
                } else {
                    Log.i(TAG, "[$streamId] Using UDP transport (primary)")
                    rtpOverTcp(false)
                }
            }
            .listener(object : RtspClientListener {
                override fun onRtspConnected(sessionInfo: RtspClient.SessionInfo) {
                    Log.i(TAG, "[$streamId] RTSP connected — codec: ${sessionInfo.videoCodec}")
                    isConnected.set(true)
                    reconnectCount = 0
                    listener.onConnected(streamId)

                    // Configure decoder with SPS/PPS from SDP
                    pipeline.configure(
                        codec = sessionInfo.videoCodec,
                        width = sessionInfo.videoWidth,
                        height = sessionInfo.videoHeight,
                        sps = sessionInfo.videoSps,
                        pps = sessionInfo.videoPps,
                    )
                }

                override fun onRtspVideoNalUnitReceived(
                    data: ByteArray, offset: Int, length: Int, timestamp: Long
                ) {
                    // CRITICAL: Called on network thread.
                    // Hand off to decoder without blocking.
                    // HardwareDecoderPipeline uses a single-slot ring to drop stale frames.
                    pipeline.feedNalUnit(data, offset, length, timestamp)
                }

                override fun onRtspAudioSampleReceived(
                    data: ByteArray, offset: Int, length: Int, timestamp: Long
                ) { /* audio disabled */ }

                override fun onRtspDisconnected() {
                    Log.w(TAG, "[$streamId] RTSP disconnected")
                    isConnected.set(false)
                    listener.onDisconnected(streamId)
                    if (isRunning.get()) scheduleReconnect()
                }

                override fun onRtspFailedToConnect() {
                    Log.e(TAG, "[$streamId] Failed to connect (UDP=${ !useTcp })")
                    if (!useTcp) {
                        // Flip to TCP and retry immediately
                        useTcp = true
                        Log.i(TAG, "[$streamId] Switching to TCP fallback")
                    }
                    if (isRunning.get()) scheduleReconnect()
                }

                override fun onRtspFailed(message: String?) {
                    Log.e(TAG, "[$streamId] RTSP error: $message")
                    if (isRunning.get()) scheduleReconnect()
                }
            })
            .build()
    }

    // ── Watchdog ─────────────────────────────────────────────────────────────

    /**
     * Freeze detection: independent coroutine checks lastFrameTs.
     * If no frame arrives for FREEZE_TIMEOUT_MS the session is torn down
     * and rebuilt — WITHOUT touching the UI thread or the other stream.
     */
    private fun startWatchdog() {
        watchdogJob = clientScope.launch {
            delay(FREEZE_TIMEOUT_MS * 2)   // grace period on startup
            while (isRunning.get()) {
                delay(FREEZE_TIMEOUT_MS)
                if (isConnected.get()) {
                    val elapsed = System.currentTimeMillis() - lastFrameTs.get()
                    if (elapsed > FREEZE_TIMEOUT_MS) {
                        Log.w(TAG, "[$streamId] Stream freeze detected ($elapsed ms) — reconnecting")
                        listener.onFreezeDetected(streamId)
                        forceReconnect()
                    }
                }
            }
        }
    }

    private fun forceReconnect() {
        clientScope.launch {
            disconnect()
            delay(RECONNECT_DELAY_MS)
            if (isRunning.get()) connect()
        }
    }

    private fun scheduleReconnect() {
        if (reconnectCount >= MAX_RECONNECT_ATTEMPTS) {
            Log.e(TAG, "[$streamId] Max reconnect attempts reached")
            listener.onPermanentFailure(streamId)
            return
        }
        val delay = (RECONNECT_DELAY_MS * (reconnectCount + 1)).coerceAtMost(10_000L)
        reconnectCount++
        clientScope.launch {
            Log.i(TAG, "[$streamId] Reconnect attempt $reconnectCount in ${delay}ms")
            delay(delay)
            disconnect()
            if (isRunning.get()) connect()
        }
    }
}

// ── Event interface ───────────────────────────────────────────────────────────

interface StreamEventListener {
    fun onConnected(streamId: String)
    fun onDisconnected(streamId: String)
    fun onFreezeDetected(streamId: String)
    fun onPermanentFailure(streamId: String)
}
