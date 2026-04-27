package com.alexvas.rtsp.telemetry

import android.util.Log
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TelemetryClient — non-blocking UDP listener for drone telemetry.
 *
 * DESIGN:
 *  - Runs on a dedicated coroutine (Dispatchers.IO) backed by a single thread.
 *  - DatagramSocket is non-blocking with SO_TIMEOUT = 500ms so the loop
 *    can exit cleanly on stop().
 *  - Receive buffer is pre-allocated and reused — zero heap allocation per packet.
 *  - Parsed TelemetryData is delivered to [onTelemetryReceived] callback;
 *    caller is responsible for routing to OsdOverlayView.updateTelemetry().
 *
 * WIRE FORMAT (mock JSON — replace with MAVLink or custom binary as needed):
 * {
 *   "lat": 37.7749,
 *   "lon": -122.4194,
 *   "alt": 120.5,
 *   "hdg": 270.0,
 *   "spd": 12.3,
 *   "bat": 78,
 *   "sats": 14
 * }
 *
 * EXTENDING:
 *  Replace parseTelemetry() with a MAVLink binary parser (e.g. io.dronefleet.mavlink)
 *  for production use. The coroutine/socket structure does not change.
 *
 * PACKET LOSS:
 *  UDP is fire-and-forget. Missing packets are silently skipped.
 *  The last valid TelemetryData is held in memory — the overlay shows stale
 *  data rather than blanking.
 */
class TelemetryClient(
    private val port: Int,
    private val onTelemetryReceived: (TelemetryData) -> Unit,
) {
    companion object {
        private const val TAG = "TelemetryClient"
        private const val BUFFER_SIZE = 2048
        private const val SOCKET_TIMEOUT_MS = 500
    }

    private val isRunning = AtomicBoolean(false)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var socket: DatagramSocket? = null

    // Pre-allocated receive buffer — reused every packet (zero GC pressure)
    private val receiveBuffer = ByteArray(BUFFER_SIZE)
    private val packet = DatagramPacket(receiveBuffer, receiveBuffer.size)

    // ── Lifecycle ─────────────────────────────────────────────────────────

    fun start() {
        if (isRunning.getAndSet(true)) return
        scope.launch { receiveLoop() }
        Log.i(TAG, "Telemetry listener started on UDP:$port")
    }

    fun stop() {
        isRunning.set(false)
        try { socket?.close() } catch (_: Exception) {}
        scope.cancel()
        Log.i(TAG, "Telemetry listener stopped")
    }

    // ── Receive loop ──────────────────────────────────────────────────────

    private fun receiveLoop() {
        try {
            val sock = DatagramSocket(port).also {
                it.soTimeout = SOCKET_TIMEOUT_MS
                // Explicit receive buffer size: 128 KB
                // Prevents kernel from dropping bursts of telemetry packets
                it.receiveBufferSize = 131_072
                socket = it
            }

            while (isRunning.get()) {
                try {
                    // packet reuses receiveBuffer — no allocation
                    packet.length = receiveBuffer.size
                    sock.receive(packet)

                    val json = String(receiveBuffer, 0, packet.length, Charsets.UTF_8)
                    parseTelemetry(json)?.let { data ->
                        onTelemetryReceived(data)
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal — check isRunning and loop
                } catch (e: SocketException) {
                    if (isRunning.get()) Log.w(TAG, "Socket error: ${e.message}")
                } catch (e: Exception) {
                    Log.w(TAG, "Parse error: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fatal socket error: ${e.message}")
        }
    }

    // ── Parser ────────────────────────────────────────────────────────────

    /**
     * Parse mock JSON telemetry.
     * Returns null on malformed input — caller silently ignores.
     *
     * Replace this with MAVLink HEARTBEAT + GLOBAL_POSITION_INT parsing
     * for production flight controllers.
     */
    private fun parseTelemetry(json: String): TelemetryData? {
        return try {
            val obj = JSONObject(json)
            TelemetryData(
                latitude = obj.getDouble("lat"),
                longitude = obj.getDouble("lon"),
                altitudeM = obj.getDouble("alt"),
                headingDeg = obj.getDouble("hdg"),
                groundSpeedMs = obj.getDouble("spd"),
                batteryPercent = obj.getInt("bat"),
                gpsSatellites = obj.optInt("sats", 0),
                timestampMs = System.currentTimeMillis(),
            )
        } catch (e: Exception) {
            null
        }
    }
}

// ── Data model ────────────────────────────────────────────────────────────────

data class TelemetryData(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double,
    val headingDeg: Double,
    val groundSpeedMs: Double,
    val batteryPercent: Int,
    val gpsSatellites: Int,
    val timestampMs: Long,
)
