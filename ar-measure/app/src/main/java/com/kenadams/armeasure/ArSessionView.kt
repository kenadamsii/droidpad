package com.kenadams.armeasure

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * GL surface that owns the ARCore session. ARCore draws the camera passthrough itself,
 * so no scene geometry is rendered here; this view's jobs are:
 *
 *  1. keep [cameraState] fresh (view/proj matrices, camera position, tracking) so the
 *     main thread can project world points into the overlay;
 *  2. resolve taps into world points via hit testing and anchor them in the world;
 *  3. keep anchored [MeasurePoint]s in sync with their anchors each frame.
 *
 * Session callbacks that touch UI are posted to the main-thread [mainHandler].
 */
class ArSessionView(
    context: Context,
    private val hitListener: HitListener,
    private val appState: AppState
) : GLSurfaceView(context), GLSurfaceView.Renderer {

    private var session: Session? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val anchors = mutableListOf<Anchor>()
    private val trackedPoints = mutableListOf<MeasurePoint>()

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)

    @Volatile private var pendingHitX = -1f
    @Volatile private var pendingHitY = -1f

    /** Camera state shared with the overlay (GL thread writes, main thread reads). */
    val cameraState = CameraState()

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        setRenderer(this)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    // ---- session lifecycle -------------------------------------------------

    /**
     * Checks ARCore availability and creates the session. [onReady] is invoked on the
     * main thread with the result. Must be called once, after camera permission granted.
     */
    fun prepareAsync(onReady: (Boolean) -> Unit) {
        Thread {
            var installed = false
            var error: String? = null
            try {
                val activity = context as? android.app.Activity
                    ?: throw IllegalStateException("AR session requires an Activity context")
                val check = ArCoreApk.getInstance().requestInstall(activity, true)
                installed = check == ArCoreApk.InstallStatus.INSTALLED
                if (!installed) {
                    error = if (check == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                        // Play Store install flow launched; we'll re-check on resume.
                        context.getString(R.string.err_arcore_missing)
                    } else {
                        context.getString(R.string.err_no_ar)
                    }
                }
            } catch (e: Exception) {
                error = context.getString(R.string.err_session, e.message ?: "unknown")
                Log.e(TAG, "ARCore install check failed", e)
            }
            val ok = installed
            val msg = error
            mainHandler.post {
                if (ok) {
                    createSession()
                } else if (msg != null) {
                    hitListener.onSessionError(msg)
                }
                onReady(ok && session != null)
            }
        }.start()
    }

    @SuppressLint("MissingPermission") // caller grants CAMERA before preparing
    private fun createSession() {
        if (session != null) return
        try {
            val s = Session(context)
            val config = Config(s).apply {
                flashMode = Config.FlashMode.OFF
                depthMode = Config.DepthMode.DISABLED
            }
            s.configure(config)
            s.resume()
            session = s
            Log.i(TAG, "AR session created")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create AR session", e)
            mainHandler.post {
                hitListener.onSessionError(
                    context.getString(R.string.err_session, e.message ?: "unknown")
                )
            }
        }
    }

    fun pauseSession() {
        try { session?.pause() } catch (e: Exception) { Log.w(TAG, "pause failed", e) }
    }

    fun resumeSession() {
        try {
            session?.resume()
        } catch (e: Exception) {
            Log.w(TAG, "resume failed", e)
        }
    }

    /** Removes all anchors (Clear). Safe from any thread. */
    fun clearAnchors() {
        val doomed = synchronized(anchors) {
            val copy = anchors.toList()
            anchors.clear()
            copy
        }
        synchronized(trackedPoints) { trackedPoints.clear() }
        for (a in doomed) {
            try { a.detach() } catch (_: Exception) {}
        }
    }

    /** Removes a single anchor and its tracked point. */
    fun removeAnchor(anchor: com.google.ar.core.Anchor) {
        synchronized(anchors) { anchors.remove(anchor) }
        synchronized(trackedPoints) { trackedPoints.removeAll { it.anchor === anchor } }
        try { anchor.detach() } catch (_: Exception) {}
    }

    /** Removes the most recently added anchor (Undo). Returns true if one was removed.
     *  Call from the GL thread or with the session paused. */
    fun removeLastAnchor(): Boolean {
        val last: Anchor = synchronized(anchors) {
            if (anchors.isEmpty()) return false
            anchors.removeAt(anchors.size - 1)
        }
        synchronized(trackedPoints) {
            trackedPoints.removeAll { it.anchor === last }
        }
        try { last.detach() } catch (_: Exception) {}
        return true
    }

    fun anchorCount(): Int = synchronized(anchors) { anchors.size }

    // ---- taps ----------------------------------------------------------------

    /** Requests a hit test at screen coords [x], [y] (pixels). */
    fun handleTap(x: Float, y: Float) {
        pendingHitX = x
        pendingHitY = y
    }

    // ---- GLSurfaceView.Renderer ---------------------------------------------

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        val s = session ?: return
        val frame: Frame = try {
            s.update()
        } catch (e: Exception) {
            Log.e(TAG, "session.update failed", e)
            return
        }

        val camera = frame.camera
        if (camera.trackingState == TrackingState.TRACKING) {
            camera.getViewMatrix(viewMatrix, 0)
            camera.getProjectionMatrix(projMatrix, 0, NEAR_METERS, FAR_METERS)
            val pose = camera.pose
            val pos = FloatArray(3)
            pose.getTranslation(pos, 0)

            val cs = cameraState
            cs.viewMatrix = viewMatrix.copyOf()
            cs.projMatrix = projMatrix.copyOf()
            cs.cameraPosition = pos
            if (!cs.tracking) {
                cs.tracking = true
                mainHandler.post { hitListener.onTrackingChanged(true) }
            }

            // Sync anchored points with live anchor poses.
            synchronized(trackedPoints) {
                for (mp in trackedPoints) {
                    val t = FloatArray(3)
                    mp.anchor.pose.getTranslation(t, 0)
                    mp.world = t
                }
            }

            // Resolve one pending tap per frame.
            val x = pendingHitX
            if (x >= 0f) {
                val y = pendingHitY
                pendingHitX = -1f
                pendingHitY = -1f
                resolveTap(frame, x, y)
            }
        } else {
            if (cameraState.tracking) {
                cameraState.tracking = false
                mainHandler.post { hitListener.onTrackingChanged(false) }
            }
        }
    }

    private fun resolveTap(frame: Frame, x: Float, y: Float) {
        val results: List<HitResult> = try {
            frame.hitTest(x, y)
        } catch (e: Exception) {
            Log.e(TAG, "hitTest failed", e)
            emptyList()
        }
        // Prefer the hit closest to the camera with a valid pose.
        val hit = results.minByOrNull {
            val p = it.hitPose
            if (p == null) Float.MAX_VALUE else {
                val t = FloatArray(3)
                p.getTranslation(t, 0)
                val c = cameraState.cameraPosition
                val dx = t[0] - c[0]; val dy = t[1] - c[1]; val dz = t[2] - c[2]
                dx * dx + dy * dy + dz * dz
            }
        }
        val pose = hit?.hitPose
        if (pose == null) {
            mainHandler.post { hitListener.onNoFloorHit() }
            return
        }
        val world = FloatArray(3)
        pose.getTranslation(world, 0)

        val anchor = try {
            session?.createAnchor(pose)
        } catch (e: Exception) {
            Log.e(TAG, "createAnchor failed", e)
            null
        }
        if (anchor == null) {
            mainHandler.post { hitListener.onSessionError("Could not anchor point") }
            return
        }
        synchronized(anchors) { anchors.add(anchor) }
        synchronized(trackedPoints) {
            trackedPoints.add(MeasurePoint(anchor, world.copyOf()))
        }

        if (appState.mode == Mode.DISTANCE) {
            mainHandler.post { hitListener.onDistanceHit(anchor, world.copyOf()) }
        } else {
            // HEIGHT mode: 1st tap = top, 2nd tap = floor point; compute height.
            // Height = vertical drop between the two tapped points (both world-pinned).
            val pair: Pair<Anchor, Anchor>? = synchronized(trackedPoints) {
                if (trackedPoints.size >= 2) {
                    Pair(trackedPoints[trackedPoints.size - 2].anchor,
                         trackedPoints[trackedPoints.size - 1].anchor)
                } else null
            }
            if (pair != null) {
                val a = FloatArray(3); val b = FloatArray(3)
                pair.first.pose.getTranslation(a, 0)
                pair.second.pose.getTranslation(b, 0)
                mainHandler.post {
                    hitListener.onHeightHit(pair.first, a, pair.second, b)
                }
            }
        }
    }

    companion object {
        private const val TAG = "ArSessionView"
        private const val NEAR_METERS = 0.1f
        private const val FAR_METERS = 100f
    }
}
