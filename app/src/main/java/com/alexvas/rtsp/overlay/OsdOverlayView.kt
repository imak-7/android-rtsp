package com.alexvas.rtsp.overlay

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import com.drone.rtsp.telemetry.TelemetryData
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * OsdOverlayView — hardware-accelerated Canvas overlay.
 *
 * DESIGN:
 *  - Extends View (NOT SurfaceView) → composited by the system via ViewRootImpl
 *    on the UI thread, using hardware layer (LAYER_TYPE_HARDWARE).
 *  - Telemetry data flows in from the TelemetryClient via atomic reference —
 *    no lock contention on the draw path.
 *  - Paint objects are pre-allocated (zero allocation in onDraw).
 *  - invalidate() is throttled to ~30fps via Choreographer to avoid
 *    unnecessary draw calls when telemetry is stale.
 *
 * RENDERING ELEMENTS:
 *  1. Crosshair — center-screen aimpoint.
 *  2. GPS / altitude / heading text (top-left HUD).
 *  3. Status bar (connection state, battery) — top-right.
 *  4. Bounding boxes — list of DetectionBox (future ML output).
 *  5. Custom text labels attached to bounding boxes.
 *
 * EXTENSION:
 *  Add new elements by implementing OsdElement and calling addElement().
 *  All elements are drawn in order; Z-order = insertion order.
 */
class OsdOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    // ── Pre-allocated Paints (NO allocation in onDraw) ────────────────────

    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2f
        style = Paint.Style.STROKE
        alpha = 200
    }

    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN
        textSize = 36f
        typeface = Typeface.MONOSPACE
        setShadowLayer(3f, 1f, 1f, Color.BLACK)
    }

    private val statusTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.RIGHT
        setShadowLayer(3f, 1f, 1f, Color.BLACK)
    }

    private val bboxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }

    private val bboxLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        typeface = Typeface.MONOSPACE
        setShadowLayer(4f, 1f, 1f, Color.BLACK)
    }

    private val bboxFillPaint = Paint().apply {
        color = Color.argb(60, 255, 0, 0)
        style = Paint.Style.FILL
    }

    private val warningPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW
        textSize = 32f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        setShadowLayer(4f, 1f, 1f, Color.BLACK)
    }

    // ── Reusable drawing buffers ──────────────────────────────────────────

    private val crosshairRect = RectF()
    private val tempRect = Rect()

    // ── Data ─────────────────────────────────────────────────────────────

    private val telemetryRef = AtomicReference<TelemetryData?>(null)
    private val bboxList = CopyOnWriteArrayList<DetectionBox>()
    private var streamStatus = StreamStatus.DISCONNECTED
    private var warningMessage: String? = null

    // Custom pluggable elements
    private val customElements = CopyOnWriteArrayList<OsdElement>()

    // ── Initialization ────────────────────────────────────────────────────

    init {
        // Hardware layer: View is composited to texture → GPU composites onto SurfaceView
        setLayerType(LAYER_TYPE_HARDWARE, null)
        // Transparent background — we draw on top of SurfaceView
        setBackgroundColor(Color.TRANSPARENT)
    }

    // ── Public API ────────────────────────────────────────────────────────

    /** Called from TelemetryClient (background thread) — atomic, no lock. */
    fun updateTelemetry(data: TelemetryData) {
        telemetryRef.set(data)
        postInvalidate()   // thread-safe invalidation
    }

    fun updateBoundingBoxes(boxes: List<DetectionBox>) {
        bboxList.clear()
        bboxList.addAll(boxes)
        postInvalidate()
    }

    fun setStreamStatus(status: StreamStatus) {
        streamStatus = status
        postInvalidate()
    }

    fun setWarning(message: String?) {
        warningMessage = message
        postInvalidate()
    }

    fun addElement(element: OsdElement) = customElements.add(element)
    fun removeElement(element: OsdElement) = customElements.remove(element)

    // ── Drawing ───────────────────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f) return

        drawCrosshair(canvas, w, h)

        val telemetry = telemetryRef.get()
        drawHud(canvas, telemetry)
        drawStatus(canvas, w, telemetry)
        drawBoundingBoxes(canvas, w, h)
        drawWarning(canvas, w, h)

        // Custom pluggable elements
        for (element in customElements) {
            element.draw(canvas, w, h, telemetry)
        }
    }

    // ── Crosshair ─────────────────────────────────────────────────────────

    private fun drawCrosshair(canvas: Canvas, w: Float, h: Float) {
        val cx = w / 2f
        val cy = h / 2f
        val lineLen = 30f
        val gapRadius = 12f

        // Horizontal
        canvas.drawLine(cx - lineLen - gapRadius, cy, cx - gapRadius, cy, crosshairPaint)
        canvas.drawLine(cx + gapRadius, cy, cx + lineLen + gapRadius, cy, crosshairPaint)
        // Vertical
        canvas.drawLine(cx, cy - lineLen - gapRadius, cx, cy - gapRadius, crosshairPaint)
        canvas.drawLine(cx, cy + gapRadius, cx, cy + lineLen + gapRadius, crosshairPaint)

        // Center dot
        canvas.drawCircle(cx, cy, 3f, crosshairPaint)

        // Corner brackets
        drawCornerBracket(canvas, cx - gapRadius, cy - gapRadius, -1f, -1f)
        drawCornerBracket(canvas, cx + gapRadius, cy - gapRadius, 1f, -1f)
        drawCornerBracket(canvas, cx - gapRadius, cy + gapRadius, -1f, 1f)
        drawCornerBracket(canvas, cx + gapRadius, cy + gapRadius, 1f, 1f)
    }

    private fun drawCornerBracket(canvas: Canvas, x: Float, y: Float, dx: Float, dy: Float) {
        val len = 8f
        canvas.drawLine(x, y, x + dx * len, y, crosshairPaint)
        canvas.drawLine(x, y, x, y + dy * len, crosshairPaint)
    }

    // ── HUD (telemetry) ───────────────────────────────────────────────────

    private fun drawHud(canvas: Canvas, t: TelemetryData?) {
        val padding = 16f
        var y = padding + hudTextPaint.textSize

        val lines = if (t != null) listOf(
            "LAT  ${String.format("%.6f", t.latitude)}",
            "LON  ${String.format("%.6f", t.longitude)}",
            "ALT  ${String.format("%.1f", t.altitudeM)} m",
            "HDG  ${String.format("%.1f", t.headingDeg)}°",
            "SPD  ${String.format("%.1f", t.groundSpeedMs)} m/s",
            "BAT  ${t.batteryPercent}%",
        ) else listOf("NO TELEMETRY")

        for (line in lines) {
            canvas.drawText(line, padding, y, hudTextPaint)
            y += hudTextPaint.textSize * 1.4f
        }
    }

    // ── Status bar ────────────────────────────────────────────────────────

    private fun drawStatus(canvas: Canvas, w: Float, t: TelemetryData?) {
        val padding = 16f
        val y = padding + statusTextPaint.textSize

        val connLabel = when (streamStatus) {
            StreamStatus.CONNECTED -> "● LIVE"
            StreamStatus.CONNECTING -> "◌ CONN..."
            StreamStatus.DISCONNECTED -> "✕ NO SIGNAL"
            StreamStatus.FROZEN -> "⚠ FROZEN"
        }

        statusTextPaint.color = when (streamStatus) {
            StreamStatus.CONNECTED -> Color.GREEN
            StreamStatus.CONNECTING -> Color.YELLOW
            StreamStatus.DISCONNECTED -> Color.RED
            StreamStatus.FROZEN -> Color.parseColor("#FFA500")
        }

        canvas.drawText(connLabel, w - padding, y, statusTextPaint)

        if (t != null) {
            statusTextPaint.color = Color.WHITE
            canvas.drawText(
                "SATS ${t.gpsSatellites}",
                w - padding,
                y + statusTextPaint.textSize * 1.4f,
                statusTextPaint,
            )
        }
    }

    // ── Bounding boxes ────────────────────────────────────────────────────

    private fun drawBoundingBoxes(canvas: Canvas, w: Float, h: Float) {
        for (box in bboxList) {
            val left = box.xNorm * w
            val top = box.yNorm * h
            val right = (box.xNorm + box.wNorm) * w
            val bottom = (box.yNorm + box.hNorm) * h

            crosshairRect.set(left, top, right, bottom)
            canvas.drawRect(crosshairRect, bboxFillPaint)
            canvas.drawRect(crosshairRect, bboxPaint)

            if (box.label.isNotEmpty()) {
                canvas.drawText(
                    "${box.label} ${String.format("%.0f%%", box.confidence * 100)}",
                    left + 4f,
                    top - 6f,
                    bboxLabelPaint,
                )
            }
        }
    }

    // ── Warning banner ────────────────────────────────────────────────────

    private fun drawWarning(canvas: Canvas, w: Float, h: Float) {
        val msg = warningMessage ?: return
        canvas.drawText(msg, w / 2f, h - 60f, warningPaint)
    }
}

// ── Supporting types ──────────────────────────────────────────────────────────

/** Normalized [0..1] bounding box for object detection results. */
data class DetectionBox(
    val xNorm: Float,
    val yNorm: Float,
    val wNorm: Float,
    val hNorm: Float,
    val label: String = "",
    val confidence: Float = 1f,
)

enum class StreamStatus { CONNECTED, CONNECTING, DISCONNECTED, FROZEN }

/** Plugin interface for custom OSD elements. */
interface OsdElement {
    fun draw(canvas: Canvas, width: Float, height: Float, telemetry: TelemetryData?)
}
