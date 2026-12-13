package com.kenadams.armeasure

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.ar.core.Anchor
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import io.github.sceneview.ar.ARScene
import io.github.sceneview.ar.ARSceneView
import io.github.sceneview.ar.arcore.createAnchorOrNull
import io.github.sceneview.ar.arcore.isValid
import io.github.sceneview.ar.node.AnchorNode
import io.github.sceneview.ar.rememberARCameraNode
import io.github.sceneview.rememberCollisionSystem
import io.github.sceneview.rememberEngine
import io.github.sceneview.rememberMaterialLoader
import io.github.sceneview.rememberModelLoader
import io.github.sceneview.rememberNodes
import io.github.sceneview.rememberOnGestureListener
import io.github.sceneview.rememberView
import java.nio.ByteOrder
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.max

private const val TAG = "ARMeasure"

/**
 * AR measurement screen: Sceneview ARScene (camera passthrough + planes +
 * hit-test plumbing) with a center pointer, tap-to-place markers, live line
 * preview, and completed distance/height measurements.
 *
 * Interaction model follows the maulik22995/AR-Measure reference: a red
 * pointer tracks the screen-center hit test every frame; tapping the screen
 * (or the Add button) drops a marker at the pointer. Two markers complete a
 * measurement: DISTANCE = 3D distance, HEIGHT = vertical component.
 */
@Composable
fun MeasureScreen(
    innerPadding: PaddingValues,
    activity: MainActivity,
    store: MeasurementStore,
) {
    // --- Sceneview engine plumbing (same proven remembers as the reference) ---
    val engine = rememberEngine()
    val modelLoader = rememberModelLoader(engine)
    val materialLoader = rememberMaterialLoader(engine)
    val cameraNode = rememberARCameraNode(engine)
    val childNodes = rememberNodes()
    val view = rememberView(engine)
    val collisionSystem = rememberCollisionSystem(view)

    var arSceneView by remember { mutableStateOf<ARSceneView?>(null) }
    var frame by remember { mutableStateOf<Frame?>(null) }

    // --- App state ---
    var mode by remember { mutableStateOf(Mode.DISTANCE) }
    var imperial by remember { mutableStateOf(false) }
    var statusRes by remember { mutableStateOf(R.string.status_distance_hint) }
    var lastMarker by remember { mutableStateOf<AnchorNode?>(null) }
    var pointerNode by remember { mutableStateOf<AnchorNode?>(null) }
    var pointerLine by remember { mutableStateOf<AnchorNode?>(null) }
    var liveDistance by remember { mutableFloatStateOf(0f) }
    var lastValue by remember { mutableStateOf<Double?>(null) }
    var trackingFailure by remember { mutableStateOf<TrackingFailureReason?>(null) }
    var sessionError by remember { mutableStateOf<String?>(null) }
    var showHistory by remember { mutableStateOf(false) }
    // Room mode: floor corners tapped in order (+ segment lines between them).
    var roomCorners by remember { mutableStateOf(listOf<AnchorNode>()) }
    var roomSegments by remember { mutableStateOf(listOf<AnchorNode>()) }
    // Object mode: composite readout text (e.g. "1.24 × 0.85 × 0.42 m").
    var customReadout by remember { mutableStateOf<String?>(null) }

    fun hintFor(m: Mode): Int = when (m) {
        Mode.DISTANCE -> R.string.status_distance_hint
        Mode.HEIGHT -> R.string.status_height_hint
        Mode.ROOM -> R.string.status_room_hint
        Mode.OBJECT -> R.string.status_object_hint
    }

    fun unitLabel(): String = if (imperial) "ft" else "m"

    /** Drops a marker at [anchor]; second marker completes the measurement. */
    fun addPointAt(anchor: Anchor) {
        customReadout = null
        val session = arSceneView?.session ?: return
        val marker = ArNodes.createMarkerPointNode(engine, materialLoader, anchor)
        childNodes += marker
        val prev = lastMarker
        if (prev == null) {
            lastMarker = marker
            statusRes = R.string.status_pick_second
        } else {
            val a = prev.worldPosition
            val b = marker.worldPosition
            val value = when (mode) {
                Mode.DISTANCE -> ArNodes.distanceMeters(a, b)
                Mode.HEIGHT -> kotlin.math.abs((a.y - b.y).toDouble())
                else -> ArNodes.distanceMeters(a, b)
            }
            val tooSmall = if (mode == Mode.DISTANCE) value < 0.005 else value < 0.02
            if (tooSmall) {
                // Undo the pair (line, new marker, previous marker).
                childNodes.removeLastOrNull()
                childNodes.removeLastOrNull()
                childNodes.removeLastOrNull()
                lastMarker = null
                statusRes = R.string.err_no_floor
            } else {
                childNodes += ArNodes.createMeasureLine(engine, materialLoader, session, prev, marker)
                lastValue = value
                store.save(mode.name, value, System.currentTimeMillis())
                statusRes = R.string.status_saved
                lastMarker = null
            }
        }
    }

    /** Room mode: taps add floor corners; segments connect them in order. */
    fun addRoomCorner(anchor: Anchor) {
        val session = arSceneView?.session ?: return
        val marker = ArNodes.createMarkerPointNode(engine, materialLoader, anchor)
        childNodes += marker
        val corners = roomCorners
        corners.lastOrNull()?.let { prev ->
            val seg = ArNodes.createMeasureLine(engine, materialLoader, session, prev, marker)
            childNodes += seg
            roomSegments = roomSegments + seg
        }
        roomCorners = corners + marker
        statusRes =
            if (roomCorners.size >= 3) R.string.status_room_done else R.string.status_room_hint
    }

    /** Room mode: finish — compute floor dimensions/area/perimeter and save. */
    fun finishRoom() {
        val corners = roomCorners
        if (corners.size < 3) {
            statusRes = R.string.status_room_need_three
            return
        }
        val pts = corners.map {
            val p = it.worldPosition
            floatArrayOf(p.x, p.y, p.z)
        }
        val result = Geometry.roomDims(pts)
        val u = unitLabel()
        val dims = "${Units.num(result.width, imperial)} × ${Units.num(result.length, imperial)} $u"
        customReadout = dims
        lastValue = null
        statusRes = R.string.status_saved
        store.save(
            Mode.ROOM.name,
            result.area,
            System.currentTimeMillis(),
            "$dims · ${Units.formatArea(result.area, imperial)} · perim ${Units.num(result.perimeter, imperial)} $u",
        )
    }

    /**
     * Object mode (depth API): region-grow the 16-bit depth image around the
     * screen-center hit and report the object's extent as a camera-space
     * bounding box — width × height × front-to-back thickness.
     */
    fun measureObject() {
        val f = frame
        if (f == null) {
            statusRes = R.string.err_depth_nodata
            return
        }
        val depthImg = try {
            f.acquireDepthImage16Bits()
        } catch (e: Exception) {
            Log.w(TAG, "Depth image not available", e)
            null
        }
        if (depthImg == null) {
            statusRes = R.string.err_depth_nodata
            return
        }
        try {
            val intr = f.camera.getImageIntrinsics()
            val focal = intr.focalLength
            val principal = intr.principalPoint
            val imgDims = intr.imageDimensions
            val dw = depthImg.width
            val dh = depthImg.height
            val plane = depthImg.planes[0]
            val rowStride = plane.rowStride
            val buf = plane.buffer

            // 16-bit depth in mm. Endianness is hedged by checking that the
            // seed depth is plausible; if not, re-read with the other order.
            fun readAll(littleEndian: Boolean): IntArray {
                val out = IntArray(dw * dh)
                val ordered = buf.order(
                    if (littleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
                )
                var pos = 0
                for (y in 0 until dh) {
                    for (x in 0 until dw) {
                        out[y * dw + x] = ordered.getShort(pos).toInt() and 0xFFFF
                        pos += 2
                    }
                    pos += rowStride - dw * 2
                }
                return out
            }
            val seedIdx = (dh / 2) * dw + (dw / 2)
            fun plausible(mm: Int) = mm in 200..15000
            var depths = readAll(true)
            if (!plausible(depths[seedIdx])) {
                depths = readAll(false)
                if (!plausible(depths[seedIdx])) {
                    statusRes = R.string.err_depth_unavailable
                    return
                }
            }

            // Region-grow around the seed (8-neighbourhood, depth tolerance),
            // capped so a bleed into the background can't run away.
            val seedMM = depths[seedIdx]
            val tol = max(60, (0.25 * seedMM).toInt())
            val region = BooleanArray(dw * dh)
            val queue = ArrayDeque<Int>()
            region[seedIdx] = true
            queue.add(seedIdx)
            val maxPixels = (dw * dh * 0.35).toInt()
            var count = 0
            while (queue.isNotEmpty() && count < maxPixels) {
                val idx = queue.removeFirst()
                count++
                val x = idx % dw
                val y = idx / dw
                val d = depths[idx]
                for (ny in (y - 1)..(y + 1)) {
                    if (ny < 0 || ny >= dh) continue
                    for (nx in (x - 1)..(x + 1)) {
                        if (nx < 0 || nx >= dw) continue
                        val nIdx = ny * dw + nx
                        if (region[nIdx]) continue
                        val nd = depths[nIdx]
                        if (nd in 1..65000 && abs(nd - d) <= tol) {
                            region[nIdx] = true
                            queue.add(nIdx)
                        }
                    }
                }
            }

            // Unproject region pixels with the pinhole model (camera-image
            // intrinsics scaled to depth-image pixels) and take the
            // camera-space bounding box.
            val sx = dw.toDouble() / imgDims[0]
            val sy = dh.toDouble() / imgDims[1]
            val fxD = focal[0] * sx
            val fyD = focal[1] * sy
            val cxD = principal[0] * sx
            val cyD = principal[1] * sy
            var minX = Double.MAX_VALUE
            var maxX = -Double.MAX_VALUE
            var minY = Double.MAX_VALUE
            var maxY = -Double.MAX_VALUE
            var minZ = Double.MAX_VALUE
            var maxZ = -Double.MAX_VALUE
            for (idx in region.indices) {
                if (!region[idx]) continue
                val d = depths[idx] / 1000.0
                val px = (idx % dw - cxD) * d / fxD
                val py = (idx / dw - cyD) * d / fyD
                if (px < minX) minX = px
                if (px > maxX) maxX = px
                if (py < minY) minY = py
                if (py > maxY) maxY = py
                if (d < minZ) minZ = d
                if (d > maxZ) maxZ = d
            }
            val w = maxX - minX
            val h = maxY - minY
            val thickness = maxZ - minZ
            if (count < 30 || w < 0.02 || h < 0.02) {
                statusRes = R.string.err_object_unresolved
                return
            }
            val u = unitLabel()
            val dims =
                "${Units.num(w, imperial)} × ${Units.num(h, imperial)} × ${Units.num(thickness, imperial)} $u"
            customReadout = dims
            lastValue = null
            statusRes = R.string.status_saved
            store.save(Mode.OBJECT.name, w, System.currentTimeMillis(), dims)
        } finally {
            depthImg.close()
        }
    }

    fun undo() {
        if (mode == Mode.ROOM && roomCorners.isNotEmpty()) {
            // Remove the last corner and the segment leading into it.
            val toRemove = mutableListOf<AnchorNode>()
            val segs = roomSegments
            if (segs.isNotEmpty()) {
                toRemove += segs.last()
                roomSegments = segs.dropLast(1)
            }
            toRemove += roomCorners.last()
            roomCorners = roomCorners.dropLast(1)
            childNodes.removeAll(toRemove)
            customReadout = null
            statusRes =
                if (roomCorners.size >= 3) R.string.status_room_done else R.string.status_room_hint
            return
        }
        val idx = childNodes.indexOfLast { it.name == ArNodes.MARKER || it.name == ArNodes.LINE }
        if (idx >= 0) childNodes.removeAt(idx)
        lastMarker = childNodes.findLast { it.name == ArNodes.MARKER } as? AnchorNode
        val pl = pointerLine
        if (lastMarker == null && pl != null) {
            ArNodes.hideLine(pl)
        }
        lastValue = null
        statusRes = if (lastMarker != null) R.string.status_pick_second else hintFor(mode)
    }

    fun clearAll() {
        childNodes.clear()
        lastMarker = null
        pointerNode = null
        pointerLine = null
        liveDistance = 0f
        lastValue = null
        roomCorners = emptyList()
        roomSegments = emptyList()
        customReadout = null
        statusRes = hintFor(mode)
    }

    fun setMode(newMode: Mode) {
        if (mode != newMode) {
            mode = newMode
            clearAll()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        ARScene(
            activity = activity,
            modifier = Modifier.fillMaxSize(),
            childNodes = childNodes,
            engine = engine,
            view = view,
            modelLoader = modelLoader,
            collisionSystem = collisionSystem,
            onViewCreated = { arSceneView = this },
            onViewUpdated = { arSceneView = this },
            onSessionFailed = { e ->
                Log.e(TAG, "AR session failed", e)
                sessionError = e.message ?: e.javaClass.simpleName
            },
            sessionConfiguration = { _, config ->
                config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                // Disable unused features for faster processing.
                // Depth sensing powers Object mode (Galaxy S26 Ultra: Depth API OK).
                config.depthMode = Config.DepthMode.AUTOMATIC
                config.cloudAnchorMode = Config.CloudAnchorMode.DISABLED
                config.instantPlacementMode = Config.InstantPlacementMode.DISABLED
                config.lightEstimationMode = Config.LightEstimationMode.DISABLED
            },
            cameraNode = cameraNode,
            planeRenderer = true,
            onTrackingFailureChanged = { reason ->
                trackingFailure = reason
            },
            onGestureListener = rememberOnGestureListener(
                onSingleTapUp = { event, _ ->
                    val f = frame
                    if (f != null) {
                        val hits = f.hitTest(event.x, event.y).filter {
                            (it.trackable as? Plane)?.isPoseInPolygon(it.hitPose) == true
                        }
                        hits.firstOrNull { it.isValid(depthPoint = true, point = true) }
                            ?.createAnchorOrNull()
                            ?.let { anchor ->
                                when (mode) {
                                    Mode.ROOM -> addRoomCorner(anchor)
                                    // Object mode taps do nothing; use the button.
                                    Mode.OBJECT -> Unit
                                    else -> addPointAt(anchor)
                                }
                            }
                    }
                },
            ),
            onSessionUpdated = { _, updatedFrame ->
                frame = updatedFrame
                if (updatedFrame.camera.trackingState == TrackingState.TRACKING) {
                    trackingFailure = null
                    val sv = arSceneView
                    if (sv != null) {
                        val hits = updatedFrame.hitTest(sv.width / 2f, sv.height / 2f).filter {
                            (it.trackable as? Plane)?.isPoseInPolygon(it.hitPose) == true
                        }
                        hits.firstOrNull { it.isValid(depthPoint = true, point = true) }
                            ?.createAnchorOrNull()
                            ?.let { anchorHit ->
                                // Center pointer follows the hit test (reference pattern).
                                val pointer = pointerNode
                                if (pointer == null) {
                                    val p = ArNodes.createPointerNode(engine, materialLoader, anchorHit)
                                    childNodes += p
                                    pointerNode = p
                                    // Live line host: invisible until a first marker exists.
                                    val lineAnchor = io.github.sceneview.ar.node.AnchorNode(
                                        engine, anchorHit
                                    )
                                    lineAnchor.name = ArNodes.POINTER_LINE
                                    val cube = io.github.sceneview.node.CubeNode(
                                        engine,
                                        materialInstance = materialLoader.createColorInstance(Color.Yellow),
                                    )
                                    cube.transform = io.github.sceneview.math.Transform(
                                        scale = io.github.sceneview.math.Scale(0f, 0f, 0f)
                                    )
                                    lineAnchor.addChildNode(cube)
                                    childNodes += lineAnchor
                                    pointerLine = lineAnchor
                                } else {
                                    pointer.anchor = anchorHit
                                }
                                // Live preview line + distance from the pending marker.
                                val lm = lastMarker
                                val pl = pointerLine
                                val session = sv.session
                                if (lm != null && pl != null && session != null) {
                                    ArNodes.updateLineAnchor(lm, pointerNode!!, pl, session)
                                    liveDistance =
                                        ArNodes.distanceMeters(lm.worldPosition, pointerNode!!.worldPosition).toFloat()
                                } else if (pl != null) {
                                    ArNodes.hideLine(pl)
                                    liveDistance = 0f
                                }
                            }
                    }
                }
            },
        )

        // --- Status bar (top) ---
        // innerPadding keeps the banner clear of the status bar and the
        // punch-hole camera cutout (edge-to-edge display).
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(innerPadding)
                .padding(12.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(statusRes),
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            val err = sessionError
            if (err != null) {
                Text(
                    text = "AR error: $err",
                    color = Color.Yellow,
                    textAlign = TextAlign.Center,
                )
            }
        }

        // --- Live / last measurement readout (center) ---
        val readout = customReadout
            ?: lastValue?.let { Units.format(it, imperial) }
            ?: liveDistance.toDouble()
                .takeIf { liveDistance > 0f }
                ?.let { Units.format(it, imperial) }
        if (readout != null) {
            Text(
                text = readout,
                fontSize = 44.sp,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }

        // --- Tracking failure overlay ---
        val failure = trackingFailure
        if (failure != null && failure != TrackingFailureReason.NONE) {
            Text(
                text = stringResource(R.string.status_tracking_failed, failure.name),
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                    .padding(12.dp),
            )
        }

        // --- Bottom controls ---
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(innerPadding)
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { setMode(Mode.DISTANCE) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (mode == Mode.DISTANCE)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) { Text(stringResource(R.string.mode_distance)) }
                Button(
                    onClick = { setMode(Mode.HEIGHT) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (mode == Mode.HEIGHT)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) { Text(stringResource(R.string.mode_height)) }
                Button(
                    onClick = { setMode(Mode.ROOM) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (mode == Mode.ROOM)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) { Text(stringResource(R.string.mode_room)) }
                Button(
                    onClick = { setMode(Mode.OBJECT) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (mode == Mode.OBJECT)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) { Text(stringResource(R.string.mode_object)) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { imperial = !imperial }) {
                    Text(stringResource(if (imperial) R.string.units_ft else R.string.units_m))
                }
                Button(onClick = { undo() }) { Text(stringResource(R.string.btn_undo)) }
                Button(onClick = { clearAll() }) { Text(stringResource(R.string.btn_clear)) }
                Button(onClick = { showHistory = true }) { Text(stringResource(R.string.btn_history)) }
            }
            Button(
                onClick = {
                    when (mode) {
                        Mode.ROOM -> finishRoom()
                        Mode.OBJECT -> measureObject()
                        else -> {
                            // Add at the center pointer (Add-button path, same as reference).
                            val anchor = pointerNode?.anchor
                            if (anchor != null) addPointAt(anchor)
                        }
                    }
                },
                enabled = mode != Mode.ROOM || roomCorners.size >= 3,
                modifier = Modifier.padding(top = 4.dp),
            ) {
                Text(
                    text = stringResource(
                        when (mode) {
                            Mode.ROOM -> R.string.btn_room_done
                            Mode.OBJECT -> R.string.btn_measure_object
                            else -> R.string.btn_add_point
                        }
                    ),
                    fontSize = 18.sp,
                )
            }
        }

        // --- History dialog ---
        if (showHistory) {
            val items = store.loadAll()
            val df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            AlertDialog(
                onDismissRequest = { showHistory = false },
                title = { Text(stringResource(R.string.btn_history)) },
                text = {
                    Column {
                        if (items.isEmpty()) {
                            Text(stringResource(R.string.history_empty))
                        } else {
                            items.asReversed().forEach { item ->
                                val type = when (item.type) {
                                    Mode.HEIGHT.name -> "Height"
                                    Mode.ROOM.name -> "Room"
                                    Mode.OBJECT.name -> "Object"
                                    else -> "Distance"
                                }
                                val valueText =
                                    item.detail ?: Units.format(item.valueMeters, imperial)
                                Text(
                                    "$type  $valueText\n" +
                                        df.format(Date(item.timestamp))
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        store.clearAll()
                        showHistory = false
                    }) { Text(stringResource(R.string.history_clear)) }
                },
                dismissButton = {
                    TextButton(onClick = { showHistory = false }) {
                        Text(stringResource(R.string.history_close))
                    }
                },
            )
        }
    }
}
