package com.kenadams.armeasure

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * GL surface that owns the ARCore session. ARCore does NOT draw the camera
 * passthrough itself: the app registers an external OES texture with the
 * session ([Session.setCameraTextureNames]) and ARCore fills it with the
 * camera image during [Session.update]. This view's jobs are:
 *
 *  1. render the camera background (fullscreen quad sampling the OES texture)
 *     so the user sees the real world;
 *  2. keep [cameraState] fresh (view/proj matrices, camera position, tracking)
 *     so the main thread can project world points into the overlay;
 *  3. resolve taps into world points via hit testing and anchor them in the
 *     world;
 *  4. keep anchored [MeasurePoint]s in sync with their anchors each frame.
 *
 * Session callbacks that touch UI are posted to the main-thread [mainHandler].
 *
 * Pattern follows the official ARCore samples (BackgroundRenderer +
 * DisplayRotationHelper): texture created on the GL thread, registered with
 * the session every frame before update(), UV coords recomputed via
 * Frame.transformCoordinates2d when the display geometry changes, and
 * Session.setDisplayGeometry kept in sync with viewport/rotation.
 */
class ArSessionView(
    context: Context,
    private val hitListener: HitListener,
    private val appState: AppState
) : GLSurfaceView(context), GLSurfaceView.Renderer {

    @Volatile private var session: Session? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val anchors = mutableListOf<Anchor>()
    private val trackedPoints = mutableListOf<MeasurePoint>()

    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)

    @Volatile private var pendingHitX = -1f
    @Volatile private var pendingHitY = -1f

    /** Camera state shared with the overlay (GL thread writes, main thread reads). */
    val cameraState = CameraState()

    // ---- camera background (OES texture filled by ARCore) ------------------

    private var cameraTextureId = 0
    private var cameraProgram = 0
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var sTextureLoc = -1

    /** Fullscreen quad in normalized device coordinates (constant). */
    private val quadCoordArray = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val quadCoordBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(quadCoordArray.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(quadCoordArray); position(0) }

    /**
     * Quad texture coordinates. ARCore rewrites this array (shared with
     * [quadTexCoordBuffer]) via transformCoordinates2d whenever the display
     * geometry changes, handling sensor rotation and center-crop.
     */
    private val quadTexCoordArray = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    private val quadTexCoordBuffer: FloatBuffer = FloatBuffer.wrap(quadTexCoordArray)

    @Volatile private var viewportWidth = 0
    @Volatile private var viewportHeight = 0
    @Volatile private var lastDisplayRotation = -1
    @Volatile private var geometryDirty = true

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
            if (ok) {
                // Create the session on the GL thread (via requestRender) so it is
                // never accessed concurrently with session.update() / resume().
                sessionReadyCallback = onReady
                requestRender()
            } else if (msg != null) {
                hitListener.onSessionError(msg)
                mainHandler.post { onReady(false) }
            }
        }.start()
    }

    /** Pending onReady from [prepareAsync], invoked on the GL thread after session setup. */
    @Volatile private var sessionReadyCallback: ((Boolean) -> Unit)? = null

    /** True once [createSession] has run on this surface (success or failure). */
    @Volatile private var sessionCreationDone = false
    @Volatile private var sessionErrorShown = false
    @Volatile private var updateErrorShown = false

    @SuppressLint("MissingPermission") // caller grants CAMERA before preparing
    /** Must be called on the GL thread (onSurfaceCreated) or while the session is paused. */
    private fun createSession() {
        if (session != null) return
        sessionCreationDone = true
        try {
            val s = Session(context)
            val config = Config(s).apply {
                flashMode = Config.FlashMode.OFF
                depthMode = Config.DepthMode.DISABLED
                // ARCore fills the registered OES texture with the camera image
                // during update() (the default mode; set explicitly for clarity).
                textureUpdateMode = Config.TextureUpdateMode.BIND_TO_TEXTURE_EXTERNAL_OES
            }
            s.configure(config)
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

    /** Resumes the AR session. Only valid after the session exists (post-creation). */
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
        // Camera background resources live in this GL context; recreate them
        // whenever the context is (re)created, even if the session survived.
        createCameraBackgroundOnGlThread()
        // Session creation happens here: GL thread, before any session.update().
        if (session == null) createSession()
        session?.resume()
        sessionReadyCallback?.let { cb ->
            sessionReadyCallback = null
            val ok = session != null
            mainHandler.post { cb(ok) }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewportWidth = width
        viewportHeight = height
        geometryDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        val s = session
        if (s == null) {
            if (sessionCreationDone) {
                // Session creation failed earlier; paint a diagnostic so the user
                // sees why the camera is black instead of a silent black screen.
                if (!sessionErrorShown) {
                    sessionErrorShown = true
                    Log.e(TAG, "No AR session: onDrawFrame has no session")
                    mainHandler.post {
                        hitListener.onSessionError("AR session failed to start. Try restarting the app.")
                    }
                }
            }
            return
        }

        // Keep the session's display geometry in sync so background UV coords
        // (rotation/aspect) stay correct.
        updateDisplayGeometry(s)

        // ARCore requires the camera texture to be registered before update();
        // otherwise it throws TextureNotSetException. Setting it every frame
        // (like the official samples) also survives GL context recreation.
        if (cameraTextureId != 0) {
            s.setCameraTextureNames(intArrayOf(cameraTextureId))
        }

        val frame: Frame = try {
            s.update()
        } catch (e: Exception) {
            if (!updateErrorShown) {
                updateErrorShown = true
                Log.e(TAG, "session.update failed", e)
                mainHandler.post {
                    hitListener.onSessionError("AR session error: ${e.javaClass.simpleName}: ${e.message ?: "(no message)"}")
                }
            }
            return
        }

        // Draw the camera passthrough first; ARCore filled the OES texture
        // during update().
        drawCameraBackground(frame)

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

    // ---- camera background rendering ----------------------------------------

    /** Creates the OES texture and fullscreen-quad shader program. GL thread only. */
    private fun createCameraBackgroundOnGlThread() {
        // External OES texture that ARCore fills with the camera image.
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        cameraTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )

        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, CAMERA_VERTEX_SHADER)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, CAMERA_FRAGMENT_SHADER)
        if (vertexShader == 0 || fragmentShader == 0) {
            Log.e(TAG, "Camera background shader compilation failed")
            return
        }
        cameraProgram = GLES20.glCreateProgram()
        GLES20.glAttachShader(cameraProgram, vertexShader)
        GLES20.glAttachShader(cameraProgram, fragmentShader)
        GLES20.glLinkProgram(cameraProgram)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(cameraProgram, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            Log.e(TAG, "Camera background program link failed: ${GLES20.glGetProgramInfoLog(cameraProgram)}")
            GLES20.glDeleteProgram(cameraProgram)
            cameraProgram = 0
            return
        }
        aPositionLoc = GLES20.glGetAttribLocation(cameraProgram, "a_Position")
        aTexCoordLoc = GLES20.glGetAttribLocation(cameraProgram, "a_TexCoord")
        sTextureLoc = GLES20.glGetUniformLocation(cameraProgram, "sTexture")
        Log.i(TAG, "Camera background renderer ready (texture $cameraTextureId)")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    /** Draws the camera image (filled by ARCore during update()) as a fullscreen quad. */
    private fun drawCameraBackground(frame: Frame) {
        if (cameraTextureId == 0 || cameraProgram == 0) return
        if (frame.timestamp == 0L) {
            // Camera has not produced its first frame yet; drawing now could show
            // leftover data from a previous session.
            return
        }

        // If display rotation/size changed, re-query UV coords for the screen rect
        // (handles sensor rotation and center-crop to the screen aspect ratio).
        if (frame.hasDisplayGeometryChanged()) {
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quadCoordArray,
                Coordinates2d.TEXTURE_NORMALIZED, quadTexCoordArray
            )
        }
        quadCoordBuffer.position(0)
        quadTexCoordBuffer.position(0)

        // No depth test/write: the background quad has arbitrary depth and is
        // drawn first.
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glUseProgram(cameraProgram)
        GLES20.glUniform1i(sTextureLoc, 0)

        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, quadCoordBuffer)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexCoordBuffer)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)

        GLES20.glDepthMask(true)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
    }

    /** Keeps Session.setDisplayGeometry in sync with viewport size/rotation. */
    private fun updateDisplayGeometry(s: Session) {
        val w = viewportWidth
        val h = viewportHeight
        if (w <= 0 || h <= 0) return
        val rotation = currentDisplayRotation()
        if (geometryDirty || rotation != lastDisplayRotation) {
            s.setDisplayGeometry(rotation, w, h)
            lastDisplayRotation = rotation
            geometryDirty = false
        }
    }

    @Suppress("DEPRECATION") // Display.getRotation is the documented input for setDisplayGeometry
    private fun currentDisplayRotation(): Int {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display
        } else {
            (context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager)
                .defaultDisplay
        }
        return display.rotation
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

        // Fullscreen quad shader sampling the external OES camera texture
        // (same as the official ARCore samples' screenquad.vert/.frag).
        private const val CAMERA_VERTEX_SHADER = """
attribute vec4 a_Position;
attribute vec2 a_TexCoord;
varying vec2 v_TexCoord;
void main() {
   gl_Position = a_Position;
   v_TexCoord = a_TexCoord;
}
"""

        // NOTE: the #extension directive must be the very first line.
        private const val CAMERA_FRAGMENT_SHADER = """#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 v_TexCoord;
uniform samplerExternalOES sTexture;
void main() {
    gl_FragColor = texture2D(sTexture, v_TexCoord);
}
"""
    }
}
