package com.kenadams.armeasure

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.DateFormat
import java.util.Date

/**
 * Entry point: wires the AR GL surface, the 2D overlay, and the bottom bar together.
 *
 * Flow:
 *  - DISTANCE mode: tap point A, tap point B → measurement completes and saves.
 *  - HEIGHT mode: tap top of object, tap its base → vertical height completes and saves.
 *  - Undo removes the last point; Clear removes everything; History lists saved records.
 */
class MainActivity : AppCompatActivity(), HitListener {

    private lateinit var arView: ArSessionView
    private lateinit var overlay: MeasureOverlayView
    private lateinit var statusText: TextView
    private lateinit var readoutText: TextView
    private lateinit var unitsButton: Button

    private val appState = AppState()
    private lateinit var store: MeasurementStore

    /** Pending (uncompleted) measurement points in world space, tap order. */
    private val pendingWorld = mutableListOf<FloatArray>()
    /** Anchors backing [pendingWorld]; parallel list. */
    private val pendingAnchors = mutableListOf<com.google.ar.core.Anchor>()

    /** Completed measurements kept for redraw: worldA, worldB, label. */
    private val completedLines = mutableListOf<Triple<FloatArray, FloatArray, String>>()

    private var lastMeasurement: Measurement? = null
    private var permissionDenied = false

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                permissionDenied = false
                startAr()
            } else {
                permissionDenied = true
                statusText.setText(R.string.status_need_permission)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Catch-and-report any startup crash so it shows on screen instead of
        // flashing closed. Also logged to logcat as ARMeasure/CRASH.
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Uncaught exception", throwable)
            try {
                runOnUiThread {
                    statusText.text =
                        "CRASH: ${throwable.javaClass.simpleName}: ${throwable.message ?: "(no message)"}\n"
                            .plus(throwable.stackTrace.take(6).joinToString("\n") {
                                "at ${it.className}.${it.methodName}(${it.fileName?.substringAfterLast('/') ?: "?"}:${it.lineNumber})"
                            })
                }
                Thread.sleep(12000)
            } catch (_: Throwable) {}
            defaultHandler?.uncaughtException(thread, throwable)
        }

        setContentView(R.layout.activity_main)

        store = MeasurementStore(this)
        statusText = findViewById(R.id.status_text)
        readoutText = findViewById(R.id.readout_text)
        unitsButton = findViewById(R.id.btn_units)
        overlay = findViewById(R.id.overlay)

        // Build the AR surface programmatically: its constructor needs the hit
        // listener and app state, so it cannot be inflated from XML.
        val surfaceContainer = findViewById<android.widget.FrameLayout>(R.id.ar_surface)
        arView = ArSessionView(this, this, appState)
        surfaceContainer.addView(
            arView,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // GL surface taps feed the hit-test pipeline.
        arView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                arView.handleTap(event.x, event.y)
                true
            } else {
                false
            }
        }

        findViewById<Button>(R.id.btn_distance).setOnClickListener { setMode(Mode.DISTANCE) }
        findViewById<Button>(R.id.btn_height).setOnClickListener { setMode(Mode.HEIGHT) }
        unitsButton.setOnClickListener { toggleUnits() }
        findViewById<Button>(R.id.btn_undo).setOnClickListener { undoPoint() }
        findViewById<Button>(R.id.btn_clear).setOnClickListener { clearAll() }
        findViewById<Button>(R.id.btn_history).setOnClickListener { showHistory() }

        setMode(Mode.DISTANCE)
        refreshOverlay()

        // Give the GL surface time to attach and initialize before starting AR.
        surfaceContainer.postDelayed({
            if (hasCameraPermission()) {
                startAr()
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }, 500)
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun startAr() {
        statusText.setText(R.string.status_starting)
        arView.prepareAsync { ready ->
            if (ready) {
                statusText.setText(R.string.status_ready)
            }
            // Failure messages arrive via onSessionError.
        }
    }

    // ---- mode / units ---------------------------------------------------------

    private fun setMode(mode: Mode) {
        appState.mode = mode
        clearPendingPoints()
        statusText.setText(modeHint(mode))
    }

    private fun modeHint(mode: Mode): Int =
        if (mode == Mode.DISTANCE) R.string.status_distance_hint else R.string.status_height_hint

    private fun toggleUnits() {
        appState.imperial = !appState.imperial
        unitsButton.text = getString(
            if (appState.imperial) R.string.units_ft else R.string.units_m
        )
        lastMeasurement?.let { m ->
            readoutText.text = Units.format(m.valueMeters, appState.imperial)
        }
        // Relabel completed lines with the new unit.
        rebuildCompletedLabels()
        refreshOverlay()
    }

    private fun rebuildCompletedLabels() {
        for (i in completedLines.indices) {
            val t = completedLines[i]
            val meters = Geometry.distance(t.first, t.second)
            completedLines[i] = Triple(t.first, t.second, Units.format(meters, appState.imperial))
        }
    }

    // ---- HitListener (main thread) ----------------------------------------------

    override fun onDistanceHit(anchor: com.google.ar.core.Anchor, world: FloatArray) {
        if (pendingWorld.size >= 2) {
            // Third tap while a measurement is pending: start a new one.
            clearPendingPoints()
        }
        pendingAnchors.add(anchor)
        pendingWorld.add(world.copyOf())

        if (pendingWorld.size == 2) {
            val value = Geometry.distance(pendingWorld[0], pendingWorld[1])
            if (value < 0.005) {
                statusText.setText(R.string.err_no_floor)
                clearPendingPoints()
            } else {
                val label = Units.format(value, appState.imperial)
                completedLines.add(
                    Triple(pendingWorld[0].copyOf(), pendingWorld[1].copyOf(), label)
                )
                finishMeasurement(Mode.DISTANCE, value)
            }
        } else {
            statusText.setText(R.string.status_pick_second)
        }
        refreshOverlay()
    }

    override fun onHeightHit(
        topAnchor: com.google.ar.core.Anchor,
        topWorld: FloatArray,
        floorAnchor: com.google.ar.core.Anchor,
        floorWorld: FloatArray
    ) {
        // Height = vertical component between the two tapped points.
        val dy = kotlin.math.abs((topWorld[1] - floorWorld[1]).toDouble())
        // Remove temp anchors; the line stays drawn via world-space copies.
        arView.removeAnchor(topAnchor)
        arView.removeAnchor(floorAnchor)
        if (dy < 0.02) {
            statusText.setText(R.string.err_no_floor)
            refreshOverlay()
            return
        }
        val label = Units.format(dy, appState.imperial)
        completedLines.add(Triple(topWorld.copyOf(), floorWorld.copyOf(), label))
        finishMeasurement(Mode.HEIGHT, dy)
        refreshOverlay()
    }

    override fun onNoFloorHit() {
        Toast.makeText(this, getString(R.string.err_no_floor), Toast.LENGTH_SHORT).show()
    }

    override fun onTrackingChanged(tracking: Boolean) {
        runOnUiThread {
            if (tracking) {
                statusText.setText(modeHint(appState.mode))
                refreshOverlay()
            } else {
                statusText.setText(R.string.status_tracking_lost)
            }
        }
    }

    override fun onSessionError(message: String) {
        if (message.isNotBlank()) {
            runOnUiThread { statusText.setText(message) }
        }
    }

    private fun finishMeasurement(type: Mode, valueMeters: Double) {
        lastMeasurement = Measurement(type, emptyList(), valueMeters, System.currentTimeMillis())
        readoutText.text = Units.format(valueMeters, appState.imperial)
        readoutText.visibility = TextView.VISIBLE
        statusText.setText(R.string.status_saved)
        store.save(type.name, valueMeters, lastMeasurement!!.timestamp)
        clearPendingPoints()
    }

    // ---- point bookkeeping -------------------------------------------------------

    private fun undoPoint() {
        if (pendingAnchors.isNotEmpty()) {
            val anchor = pendingAnchors.removeAt(pendingAnchors.size - 1)
            pendingWorld.removeAt(pendingWorld.size - 1)
            arView.removeAnchor(anchor)
            readoutText.visibility = TextView.INVISIBLE
            lastMeasurement = null
        } else if (completedLines.isNotEmpty()) {
            completedLines.removeAt(completedLines.size - 1)
            lastMeasurement = null
            readoutText.visibility = TextView.INVISIBLE
        } else {
            arView.removeLastAnchor()
        }
        refreshOverlay()
    }

    private fun clearAll() {
        clearPendingPoints()
        completedLines.clear()
        arView.clearAnchors()
        readoutText.visibility = TextView.INVISIBLE
        lastMeasurement = null
        statusText.setText(modeHint(appState.mode))
        refreshOverlay()
    }

    private fun clearPendingPoints() {
        for (a in pendingAnchors) arView.removeAnchor(a)
        pendingAnchors.clear()
        pendingWorld.clear()
    }

    /** Recomputes overlay state by projecting current world points to screen. */
    private fun refreshOverlay() {
        val w = overlay.width.toFloat()
        val h = overlay.height.toFloat()
        if (w <= 0f || h <= 0f) return

        val view = arView.cameraState.viewMatrix
        val proj = arView.cameraState.projMatrix
        val out = FloatArray(2)

        val completed = mutableListOf<MeasureOverlayView.CompletedLine>()
        for (line in completedLines) {
            val a = FloatArray(2)
            val b = FloatArray(2)
            val okA = Geometry.projectToScreen(view, proj, line.first, w, h, a)
            val okB = Geometry.projectToScreen(view, proj, line.second, w, h, b)
            if (okA && okB) {
                completed.add(MeasureOverlayView.CompletedLine(a, b, line.third))
            }
        }

        val pending = mutableListOf<FloatArray>()
        for (p in pendingWorld) {
            if (Geometry.projectToScreen(view, proj, p, w, h, out)) {
                pending.add(out.copyOf())
            }
        }

        // Dashed live hint: from the first pending point toward screen center where
        // the user should aim the next tap.
        val live = if (pending.isNotEmpty() && arView.cameraState.tracking) {
            FloatArray(2).also { it[0] = w / 2f; it[1] = h / 2f }
        } else null

        overlay.state = MeasureOverlayView.OverlayState(
            pendingPoints = pending,
            livePoint = live,
            completed = completed
        )
    }

    // ---- history ------------------------------------------------------------------

    private fun showHistory() {
        val items = store.loadAll()
        val df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val lines = if (items.isEmpty()) {
            arrayOf(getString(R.string.history_empty))
        } else {
            items.asReversed().map { item ->
                val type = if (item.type == Mode.HEIGHT.name) "Height" else "Distance"
                "$type  ${Units.format(item.valueMeters, appState.imperial)}\n${df.format(Date(item.timestamp))}"
            }.toTypedArray()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.btn_history)
            .setItems(lines) { d, _ -> d.dismiss() }
            .setPositiveButton(R.string.history_clear) { _, _ ->
                store.clearAll()
                completedLines.clear()
                refreshOverlay()
            }
            .setNegativeButton(R.string.history_close, null)
            .show()
    }

    // ---- lifecycle ------------------------------------------------------------------

    /** Periodic overlay refresh so projected points track camera motion. */
    private val refreshTicker = object : Runnable {
        override fun run() {
            refreshOverlay()
            overlay.postDelayed(this, 33)
        }
    }

    override fun onResume() {
        super.onResume()
        arView.onResume()
        if (!permissionDenied) arView.resumeSession()
    }

    override fun onPause() {
        super.onPause()
        arView.onPause()
        arView.pauseSession()
    }

    override fun onStart() {
        super.onStart()
        overlay.post(refreshTicker)
    }

    override fun onStop() {
        super.onStop()
        overlay.removeCallbacks(refreshTicker)
    }

    companion object {
        private const val TAG = "ARMeasure"
    }
}
