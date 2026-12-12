package com.kenadams.armeasure

import androidx.compose.ui.graphics.Color
import com.google.ar.core.Anchor
import com.google.ar.core.Pose
import dev.romainguy.kotlin.math.Quaternion
import io.github.sceneview.ar.arcore.ARSession
import io.github.sceneview.ar.node.AnchorNode
import io.github.sceneview.collision.Vector3
import io.github.sceneview.loaders.MaterialLoader
import io.github.sceneview.math.Position
import io.github.sceneview.math.Scale
import io.github.sceneview.math.Transform
import io.github.sceneview.node.CubeNode
import io.github.sceneview.node.CylinderNode
import io.github.sceneview.node.Node
import kotlin.math.sqrt

/**
 * Sceneview node helpers for measurement points and lines.
 *
 * Marker/line geometry and the line-pose math are borrowed from the
 * maulik22995/AR-Measure reference (NodeHelper.kt): markers are thin blue
 * cylinders pinned by anchors; a "line" is a stretched CubeNode whose anchor
 * sits at the segment midpoint, rotated with a look-at quaternion so its
 * local Z axis spans the two endpoints.
 */
object ArNodes {

    const val MARKER = "***"
    const val LINE = "***"
    const val POINTER = "***"
    const val POINTER_LINE = "***"

    /** Blue marker cylinder pinned to [anchor] (a tapped measurement point). */
    fun createMarkerPointNode(
        engine: com.google.android.filament.Engine,
        materialLoader: MaterialLoader,
        anchor: Anchor,
    ): AnchorNode {
        val anchorNode = AnchorNode(engine = engine, anchor = anchor)
        val marker = CylinderNode(
            engine = engine,
            radius = 0.010f,
            height = 0.005f,
            materialInstance = materialLoader.createColorInstance(Color.Blue),
        )
        anchorNode.addChildNode(marker)
        anchorNode.name = MARKER
        return anchorNode
    }

    /** Red center-pointer cylinder (follows the screen-center hit test). */
    fun createPointerNode(
        engine: com.google.android.filament.Engine,
        materialLoader: MaterialLoader,
        anchor: Anchor,
    ): AnchorNode {
        val anchorNode = AnchorNode(engine = engine, anchor = anchor)
        val pointer = CylinderNode(
            engine = engine,
            radius = 0.010f,
            height = 0.0001f,
            materialInstance = materialLoader.createColorInstance(Color.Red),
        )
        anchorNode.addChildNode(pointer)
        anchorNode.name = POINTER
        return anchorNode
    }

    /**
     * Permanent measurement line between two nodes: an anchored CubeNode at
     * the segment midpoint, scaled to (thickness, thickness, length) and
     * rotated so local Z spans the endpoints.
     */
    fun createMeasureLine(
        engine: com.google.android.filament.Engine,
        materialLoader: MaterialLoader,
        session: ARSession,
        startNode: Node,
        endNode: Node,
    ): AnchorNode {
        val p1 = startNode.worldPosition.toVector3()
        val p2 = endNode.worldPosition.toVector3()
        val difference = Vector3.subtract(p1, p2)
        val length = difference.length()
        val mid = calculateMidPosition(p1, p2)
        val quat = calculateQuaternion(startNode.worldPosition, endNode.worldPosition)
        val pose = Pose(mid.toFloatArray(), quat.toFloatArray())
        val lineAnchorNode = AnchorNode(engine, session.createAnchor(pose))
        lineAnchorNode.name = LINE
        val cube = CubeNode(
            engine,
            materialInstance = materialLoader.createColorInstance(Color.Yellow),
        )
        cube.transform = Transform(scale = Scale(0.005f, 0.001f, length))
        lineAnchorNode.addChildNode(cube)
        return lineAnchorNode
    }

    /**
     * Re-anchors [lineAnchorNode] so it spans [startNode]..[endNode] (live
     * preview line). Same math as the reference's updateLineAnchor.
     */
    fun updateLineAnchor(
        startNode: Node,
        endNode: Node,
        lineAnchorNode: AnchorNode,
        arSession: ARSession,
    ) {
        val point1 = startNode.worldPosition
        val point2 = endNode.worldPosition
        val p1 = point1.toVector3()
        val p2 = point2.toVector3()
        val difference = Vector3.subtract(p1, p2)
        val mid = calculateMidPosition(p1, p2)
        val quat = calculateQuaternion(point1, point2)
        val pose = Pose(mid.toFloatArray(), quat.toFloatArray())
        lineAnchorNode.anchor = arSession.createAnchor(pose)
        lineAnchorNode.childNodes.firstOrNull()?.apply {
            transform = Transform(scale = Scale(0.005f, 0.001f, difference.length()))
        }
    }

    /** Hides the live line again (scale 0) when no measurement is pending. */
    fun hideLine(lineAnchorNode: AnchorNode) {
        lineAnchorNode.childNodes.firstOrNull()?.apply {
            transform = Transform(scale = Scale(0f, 0f, 0f))
        }
    }

    /**
     * Look-at quaternion aligning local Z with the p1->p2 direction.
     * Mirrors the reference's calculateQuaternion: lookRotation comes from
     * Sceneview's collision Quaternion; the returned kotlin-math Quaternion
     * is what Pose(...) needs (collision.Quaternion has no toFloatArray).
     */
    private fun calculateQuaternion(point1: Position, point2: Position): Quaternion {
        val difference = Vector3.subtract(point1.toVector3(), point2.toVector3())
        val direction = difference.normalized()
        val rotationFromAToB = io.github.sceneview.collision.Quaternion.lookRotation(
            direction,
            Vector3.up()
        )
        return Quaternion(
            rotationFromAToB.x,
            rotationFromAToB.y,
            rotationFromAToB.z,
            rotationFromAToB.w
        )
    }

    private fun calculateMidPosition(p1: Vector3, p2: Vector3): Position =
        Vector3.add(p1, p2).scaled(0.5f).toPosition()

    private fun Position.toVector3(): Vector3 = Vector3(x, y, z)

    private fun Vector3.toPosition(): Position =
        io.github.sceneview.math.Position(x, y, z)

    /** 3D distance between two Sceneview positions, in meters. */
    fun distanceMeters(a: Position, b: Position): Double =
        sqrt(
            ((a.x - b.x) * (a.x - b.x) +
                (a.y - b.y) * (a.y - b.y) +
                (a.z - b.z) * (a.z - b.z)).toDouble()
        )
}
