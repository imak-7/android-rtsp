package com.alexvas.rtsp.ui

import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import com.drone.rtsp.overlay.OsdOverlayView
import com.drone.rtsp.rtsp.RtspManager

/**
 * ViewModeController — manages split/fullscreen view transitions.
 *
 * CRITICAL CONSTRAINT: Streams must NOT be restarted on mode switch.
 *
 * IMPLEMENTATION:
 *  ViewMode.SPLIT      → both SurfaceViews visible, 50/50 horizontal split.
 *  ViewMode.RGB_FULL   → rgbSurface fills parent; thermalSurface is GONE.
 *  ViewMode.THERMAL_FULL → thermalSurface fills parent; rgbSurface is GONE.
 *
 * When a SurfaceView is GONE:
 *  - Android destroys its underlying Surface (SurfaceHolder callback fires).
 *  - We must rebind the stream to a new Surface when the view becomes visible again.
 *
 * SURFACE LIFECYCLE STRATEGY:
 *  SurfaceViews that go INVISIBLE (not GONE) retain their Surface — but they
 *  still consume GPU compositor resources.  We use GONE to free resources, and
 *  handle the Surface destruction/creation via SurfaceHolder.Callback.
 *
 *  On GONE → VISIBLE transition:
 *   surfaceCreated() fires → we call rtspManager.rebindXxxSurface(newSurface).
 *   The stream was never stopped; the decoder simply resumes output to the new Surface.
 *
 * SWITCHING LATENCY:
 *  ConstraintSet.applyTo() + View.requestLayout() completes in <16ms (one frame).
 *  Actual switching is UI-thread layout only — no codec or network work.
 *
 * OSD OVERLAY:
 *  OsdOverlayView sits above both SurfaceViews in Z-order. Its visibility
 *  tracks the active video surface so overlays render in the right position.
 */
class ViewModeController(
    private val root: ConstraintLayout,
    val rgbSurface: SurfaceView,
    val thermalSurface: SurfaceView,
    private val rgbOverlay: OsdOverlayView,
    private val thermalOverlay: OsdOverlayView,
    private val rtspManager: RtspManager,
) {
    enum class ViewMode { SPLIT, RGB_FULL, THERMAL_FULL }

    private var currentMode: ViewMode = ViewMode.SPLIT

    // ── Constraint sets (pre-built for zero-allocation switching) ─────────

    private val splitConstraints = ConstraintSet()
    private val rgbFullConstraints = ConstraintSet()
    private val thermalFullConstraints = ConstraintSet()

    init {
        buildConstraints()
        applyMode(ViewMode.SPLIT, force = true)
    }

    // ── Public ────────────────────────────────────────────────────────────

    fun toggleMode(mode: ViewMode) {
        if (mode == currentMode) return
        applyMode(mode)
    }

    fun currentMode() = currentMode

    // ── Private ───────────────────────────────────────────────────────────

    private fun applyMode(mode: ViewMode, force: Boolean = false) {
        if (!force && mode == currentMode) return
        currentMode = mode

        val cs = when (mode) {
            ViewMode.SPLIT -> splitConstraints
            ViewMode.RGB_FULL -> rgbFullConstraints
            ViewMode.THERMAL_FULL -> thermalFullConstraints
        }

        // Single layout pass — no animation for <50ms target
        cs.applyTo(root)

        // Overlay visibility
        rgbOverlay.visibility = when (mode) {
            ViewMode.SPLIT, ViewMode.RGB_FULL -> View.VISIBLE
            ViewMode.THERMAL_FULL -> View.GONE
        }
        thermalOverlay.visibility = when (mode) {
            ViewMode.SPLIT, ViewMode.THERMAL_FULL -> View.VISIBLE
            ViewMode.RGB_FULL -> View.GONE
        }
    }

    // ── Constraint setup ─────────────────────────────────────────────────

    private fun buildConstraints() {
        val rootId = root.id
        val rgbId = rgbSurface.id
        val thermalId = thermalSurface.id

        // SPLIT: 50/50 horizontal
        splitConstraints.clone(root)
        splitConstraints.apply {
            connect(rgbId, ConstraintSet.START, rootId, ConstraintSet.START)
            connect(rgbId, ConstraintSet.TOP, rootId, ConstraintSet.TOP)
            connect(rgbId, ConstraintSet.BOTTOM, rootId, ConstraintSet.BOTTOM)
            connect(rgbId, ConstraintSet.END, thermalId, ConstraintSet.START)
            setVisibility(rgbId, View.VISIBLE)

            connect(thermalId, ConstraintSet.END, rootId, ConstraintSet.END)
            connect(thermalId, ConstraintSet.TOP, rootId, ConstraintSet.TOP)
            connect(thermalId, ConstraintSet.BOTTOM, rootId, ConstraintSet.BOTTOM)
            connect(thermalId, ConstraintSet.START, rgbId, ConstraintSet.END)
            setVisibility(thermalId, View.VISIBLE)

            createHorizontalChain(
                rootId, ConstraintSet.LEFT,
                rootId, ConstraintSet.RIGHT,
                intArrayOf(rgbId, thermalId),
                floatArrayOf(1f, 1f),
                ConstraintSet.CHAIN_SPREAD,
            )
        }

        // RGB FULL
        rgbFullConstraints.clone(root)
        rgbFullConstraints.apply {
            connect(rgbId, ConstraintSet.START, rootId, ConstraintSet.START)
            connect(rgbId, ConstraintSet.END, rootId, ConstraintSet.END)
            connect(rgbId, ConstraintSet.TOP, rootId, ConstraintSet.TOP)
            connect(rgbId, ConstraintSet.BOTTOM, rootId, ConstraintSet.BOTTOM)
            setVisibility(rgbId, View.VISIBLE)
            setVisibility(thermalId, View.GONE)
        }

        // THERMAL FULL
        thermalFullConstraints.clone(root)
        thermalFullConstraints.apply {
            connect(thermalId, ConstraintSet.START, rootId, ConstraintSet.START)
            connect(thermalId, ConstraintSet.END, rootId, ConstraintSet.END)
            connect(thermalId, ConstraintSet.TOP, rootId, ConstraintSet.TOP)
            connect(thermalId, ConstraintSet.BOTTOM, rootId, ConstraintSet.BOTTOM)
            setVisibility(thermalId, View.VISIBLE)
            setVisibility(rgbId, View.GONE)
        }
    }

    /**
     * Called by MainActivity when a SurfaceView's Surface is recreated
     * (after GONE → VISIBLE transition). Rebinds without stream restart.
     */
    fun onRgbSurfaceRecreated(surface: android.view.Surface) {
        rtspManager.rebindRgbSurface(surface)
    }

    fun onThermalSurfaceRecreated(surface: android.view.Surface) {
        rtspManager.rebindThermalSurface(surface)
    }
}
