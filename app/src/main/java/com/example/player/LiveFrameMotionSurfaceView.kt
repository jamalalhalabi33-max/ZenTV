package com.example.player

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.example.data.settings.LiveFrameMotionMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure, lock-free timing math for 60Hz VSync frame blending & motion-compensated interpolation.
 * Guarantees C0 continuity across source frame arrivals, clean stall clamping to the last crisp frame,
 * and automatic passthrough for native >= 56fps streams.
 */
internal class LiveFramePhaseEstimator {

    companion object {
        const val DEFAULT_INTERVAL_NS = 33_333_333L // ~30fps baseline
        const val MIN_VALID_PTS_DELTA_NS = 10_000_000L // 100fps cap
        const val MAX_VALID_PTS_DELTA_NS = 85_000_000L // ~12fps floor
        const val HIGH_FPS_BYPASS_THRESHOLD_NS = 17_800_000L // >= ~56fps passes through natively
    }

    var estimatedSourceIntervalNs: Long = DEFAULT_INTERVAL_NS
        private set

    private var lastSourcePtsNs: Long = Long.MIN_VALUE
    private var lastArrivalNs: Long = 0L
    var currFrameArrivalNs: Long = 0L
        private set
    var frameCount: Int = 0
        private set

    fun onFrameArrived(sourcePtsNs: Long, arrivalElapsedNs: Long) {
        frameCount++
        val isPtsReset = sourcePtsNs > 0L && lastSourcePtsNs > 0L && sourcePtsNs < lastSourcePtsNs - 50_000_000L
        val ptsDelta = if (!isPtsReset && sourcePtsNs > 0L && lastSourcePtsNs > 0L) {
            sourcePtsNs - lastSourcePtsNs
        } else {
            0L
        }
        val arrivalDelta = if (lastArrivalNs > 0L) {
            arrivalElapsedNs - lastArrivalNs
        } else {
            0L
        }

        val sampleDelta = when {
            ptsDelta in MIN_VALID_PTS_DELTA_NS..MAX_VALID_PTS_DELTA_NS -> ptsDelta
            arrivalDelta in MIN_VALID_PTS_DELTA_NS..MAX_VALID_PTS_DELTA_NS -> arrivalDelta
            else -> 0L
        }

        if (sampleDelta > 0L) {
            estimatedSourceIntervalNs = if (frameCount <= 2) {
                sampleDelta
            } else {
                (estimatedSourceIntervalNs * 7L + sampleDelta * 3L) / 10L
            }.coerceIn(MIN_VALID_PTS_DELTA_NS, MAX_VALID_PTS_DELTA_NS)
        }

        if (sourcePtsNs > 0L) {
            lastSourcePtsNs = sourcePtsNs
        }
        lastArrivalNs = arrivalElapsedNs
        currFrameArrivalNs = arrivalElapsedNs
    }

    fun shouldBypassForHighFps(): Boolean =
        frameCount >= 3 && estimatedSourceIntervalNs <= HIGH_FPS_BYPASS_THRESHOLD_NS

    fun computeAlpha(vsyncElapsedNs: Long): Float {
        if (frameCount < 2 || currFrameArrivalNs <= 0L || shouldBypassForHighFps()) {
            return 1.0f
        }
        val elapsed = (vsyncElapsedNs - currFrameArrivalNs).coerceAtLeast(0L)
        val interval = estimatedSourceIntervalNs.coerceAtLeast(1L)
        return (elapsed.toFloat() / interval.toFloat()).coerceIn(0f, 1f)
    }

    fun resetBuffersKeepInterval() {
        lastSourcePtsNs = Long.MIN_VALUE
        lastArrivalNs = 0L
        currFrameArrivalNs = 0L
        frameCount = 0
    }

    fun reset() {
        estimatedSourceIntervalNs = DEFAULT_INTERVAL_NS
        resetBuffersKeepInterval()
    }
}

/**
 * Shared OpenGL ES 2.0 motion pipeline powering Live TV/Matches ([LiveFrameMotionSurfaceView]).
 */
internal class LiveFrameGpuMotionPipeline(
    private val enableMotionInterpolation: Boolean,
    private val handler: Handler,
    private val onFrameSignal: () -> Unit,
    initialVideoW: Int = 1280,
    initialVideoH: Int = 720
) {
    companion object {
        private const val TAG = "LiveMotionPipeline"
        const val MV_WIDTH = 128
        const val MV_HEIGHT = 72
        private const val MAX_FBO_WIDTH = 1920
        private const val MAX_FBO_HEIGHT = 1080
    }

    var oesTexId: Int = 0
        private set
    var surfaceTexture: SurfaceTexture? = null
        private set
    var decoderSurface: Surface? = null
        private set

    val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    val quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                    1f, -1f, 1f, 0f,
                    -1f, 1f, 0f, 1f,
                    1f, 1f, 1f, 1f
                )
            )
            position(0)
        }

    var viewportW = 1280
    var viewportH = 720
    var videoW = initialVideoW.coerceAtLeast(16)
    var videoH = initialVideoH.coerceAtLeast(16)
    var fboW = 0
        private set
    var fboH = 0
        private set

    val frameTex = IntArray(2)
    private val frameFbo = IntArray(2)
    private val lumaTex = IntArray(2)
    private val lumaFbo = IntArray(2)
    var currIdx = 0
        private set
    var prevIdx = 1
        private set

    private var mvRawTex = 0
    private var mvRawFbo = 0
    var mvSmoothTex = 0
        private set
    private var mvSmoothFbo = 0

    private var progOesCopy = 0
    private var locOesStMatrix = -1
    private var locOesTex = -1

    private var progLumaDown = 0
    private var locLumaSrc = -1
    private var locLumaStep = -1

    private var progMotionEst = 0
    private var locEstPrev = -1
    private var locEstCurr = -1
    private var locEstAspect = -1

    private var progMvSmooth = 0
    private var locSmoothMv = -1
    private var locSmoothCurr = -1
    private var locSmoothStep = -1

    val phaseEstimator = LiveFramePhaseEstimator()
    private val pendingFrames = AtomicInteger(0)
    @Volatile
    private var destroyed = false

    fun initializeResources(onSurfaceCreated: (Surface) -> Unit) {
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)

        progOesCopy = buildProgram(LiveFrameMotionShaders.VERTEX_OES_SHADER, LiveFrameMotionShaders.FRAG_OES_COPY)
        locOesStMatrix = GLES20.glGetUniformLocation(progOesCopy, "uStMatrix")
        locOesTex = GLES20.glGetUniformLocation(progOesCopy, "uOesTex")

        if (enableMotionInterpolation) {
            progLumaDown = buildProgram(LiveFrameMotionShaders.VERTEX_STD_SHADER, LiveFrameMotionShaders.FRAG_LUMA_DOWNSAMPLE)
            locLumaSrc = GLES20.glGetUniformLocation(progLumaDown, "uSrcTex")
            locLumaStep = GLES20.glGetUniformLocation(progLumaDown, "uStep")

            progMotionEst = buildProgram(LiveFrameMotionShaders.VERTEX_STD_SHADER, LiveFrameMotionShaders.FRAG_MOTION_ESTIMATE)
            locEstPrev = GLES20.glGetUniformLocation(progMotionEst, "uPrevTex")
            locEstCurr = GLES20.glGetUniformLocation(progMotionEst, "uCurrTex")
            locEstAspect = GLES20.glGetUniformLocation(progMotionEst, "uAspect")

            progMvSmooth = buildProgram(LiveFrameMotionShaders.VERTEX_STD_SHADER, LiveFrameMotionShaders.FRAG_MV_BILATERAL_SMOOTH)
            locSmoothMv = GLES20.glGetUniformLocation(progMvSmooth, "uMvTex")
            locSmoothCurr = GLES20.glGetUniformLocation(progMvSmooth, "uCurrTex")
            locSmoothStep = GLES20.glGetUniformLocation(progMvSmooth, "uStep")
        }

        val texOut = IntArray(1)
        GLES20.glGenTextures(1, texOut, 0)
        oesTexId = texOut[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        val st = SurfaceTexture(oesTexId).apply {
            setDefaultBufferSize(videoW, videoH)
            setOnFrameAvailableListener({
                if (!destroyed) {
                    pendingFrames.incrementAndGet()
                    onFrameSignal()
                }
            }, handler)
        }
        surfaceTexture = st
        val surface = Surface(st)
        decoderSurface = surface

        ensureFbos(videoW, videoH)
        onSurfaceCreated(surface)
    }

    fun updateVideoSize(width: Int, height: Int) {
        if (destroyed) return
        videoW = width.coerceAtLeast(16)
        videoH = height.coerceAtLeast(16)
        runCatching { surfaceTexture?.setDefaultBufferSize(videoW, videoH) }
        ensureFbos(videoW, videoH)
    }

    fun updateViewport(width: Int, height: Int) {
        if (destroyed) return
        viewportW = width.coerceAtLeast(1)
        viewportH = height.coerceAtLeast(1)
        ensureFbos(videoW, videoH)
    }

    fun hasMorePendingFrames(): Boolean = pendingFrames.get() > 0

    fun processPendingFrames(): Boolean {
        val st = surfaceTexture ?: return false
        var processed = 0
        // Drain up to 2 queued buffers per VSync so bursts never leave stale buffers trapped in SurfaceTexture
        while (pendingFrames.get() > 0 && processed < 2) {
            pendingFrames.decrementAndGet()
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            ensureFbos(videoW, videoH)

            val arrivalNs = SystemClock.elapsedRealtimeNanos()
            phaseEstimator.onFrameArrived(st.timestamp, arrivalNs)

            val tmp = prevIdx
            prevIdx = currIdx
            currIdx = tmp

            copyOesToCurrentFbo()
            if (enableMotionInterpolation) {
                downsampleLumaToCurrentFbo()
            }
            processed++
        }

        if (processed > 0 && enableMotionInterpolation && phaseEstimator.frameCount >= 2 && !phaseEstimator.shouldBypassForHighFps()) {
            computeMotionVectors()
        }
        return processed > 0
    }

    private fun copyOesToCurrentFbo() {
        if (fboW <= 0 || fboH <= 0 || frameFbo[currIdx] == 0) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, frameFbo[currIdx])
        GLES20.glViewport(0, 0, fboW, fboH)
        GLES20.glUseProgram(progOesCopy)
        bindQuadAttributes(progOesCopy)
        GLES20.glUniformMatrix4fv(locOesStMatrix, 1, false, stMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniform1i(locOesTex, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun downsampleLumaToCurrentFbo() {
        if (lumaFbo[currIdx] == 0) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, lumaFbo[currIdx])
        GLES20.glViewport(0, 0, MV_WIDTH, MV_HEIGHT)
        GLES20.glUseProgram(progLumaDown)
        bindQuadAttributes(progLumaDown)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, frameTex[currIdx])
        GLES20.glUniform1i(locLumaSrc, 0)
        GLES20.glUniform2f(locLumaStep, 1f / MV_WIDTH.toFloat(), 1f / MV_HEIGHT.toFloat())
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun computeMotionVectors() {
        if (mvRawFbo == 0 || mvSmoothFbo == 0) return

        // Pass 1A: Bidirectional block matching on pre-filtered 128x72 luma+gradient textures
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mvRawFbo)
        GLES20.glViewport(0, 0, MV_WIDTH, MV_HEIGHT)
        GLES20.glUseProgram(progMotionEst)
        bindQuadAttributes(progMotionEst)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lumaTex[prevIdx])
        GLES20.glUniform1i(locEstPrev, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lumaTex[currIdx])
        GLES20.glUniform1i(locEstCurr, 1)
        GLES20.glUniform1f(locEstAspect, fboW.toFloat() / fboH.coerceAtLeast(1).toFloat())
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // Pass 1B: 8-neighbor outlier-rejecting bilateral smoothing -> 128x72 mvSmoothTex
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mvSmoothFbo)
        GLES20.glViewport(0, 0, MV_WIDTH, MV_HEIGHT)
        GLES20.glUseProgram(progMvSmooth)
        bindQuadAttributes(progMvSmooth)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mvRawTex)
        GLES20.glUniform1i(locSmoothMv, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lumaTex[currIdx])
        GLES20.glUniform1i(locSmoothCurr, 1)
        GLES20.glUniform2f(locSmoothStep, 1f / MV_WIDTH.toFloat(), 1f / MV_HEIGHT.toFloat())
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    fun ensureFbos(targetW: Int, targetH: Int) {
        val clampedW = targetW.coerceIn(64, minOf(MAX_FBO_WIDTH, viewportW.coerceAtLeast(targetW).coerceAtMost(MAX_FBO_WIDTH)))
        val clampedH = targetH.coerceIn(64, minOf(MAX_FBO_HEIGHT, viewportH.coerceAtLeast(targetH).coerceAtMost(MAX_FBO_HEIGHT)))
        if (clampedW == fboW && clampedH == fboH && frameFbo[0] != 0) return

        deleteFbos()
        phaseEstimator.resetBuffersKeepInterval()
        currIdx = 0
        prevIdx = 1
        fboW = clampedW
        fboH = clampedH

        GLES20.glGenTextures(2, frameTex, 0)
        GLES20.glGenFramebuffers(2, frameFbo, 0)
        for (i in 0..1) {
            initRgbaTextureAndFbo(frameTex[i], frameFbo[i], fboW, fboH)
        }

        if (enableMotionInterpolation) {
            GLES20.glGenTextures(2, lumaTex, 0)
            GLES20.glGenFramebuffers(2, lumaFbo, 0)
            for (i in 0..1) {
                initRgbaTextureAndFbo(lumaTex[i], lumaFbo[i], MV_WIDTH, MV_HEIGHT)
            }

            val mvTex = IntArray(2)
            val mvFbo = IntArray(2)
            GLES20.glGenTextures(2, mvTex, 0)
            GLES20.glGenFramebuffers(2, mvFbo, 0)
            mvRawTex = mvTex[0]
            mvSmoothTex = mvTex[1]
            mvRawFbo = mvFbo[0]
            mvSmoothFbo = mvFbo[1]
            initRgbaTextureAndFbo(mvRawTex, mvRawFbo, MV_WIDTH, MV_HEIGHT)
            initRgbaTextureAndFbo(mvSmoothTex, mvSmoothFbo, MV_WIDTH, MV_HEIGHT)
        }
    }

    private fun initRgbaTextureAndFbo(texId: Int, fboId: Int, width: Int, height: Int) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            width,
            height,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            null
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            texId,
            0
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "Framebuffer incomplete: status=$status (${width}x${height})")
        }
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    fun bindQuadAttributes(program: Int) {
        val aPos = GLES20.glGetAttribLocation(program, "aPos")
        val aTex = GLES20.glGetAttribLocation(program, "aTexCoord")
        quadBuffer.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        GLES20.glEnableVertexAttribArray(aPos)
        quadBuffer.position(2)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        GLES20.glEnableVertexAttribArray(aTex)
    }

    fun buildProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSource)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            val err = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw IllegalStateException("Program link error: $err")
        }
        return prog
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val err = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compile error: $err")
        }
        return shader
    }

    fun deleteFbos() {
        if (frameFbo[0] != 0 || frameFbo[1] != 0) {
            GLES20.glDeleteFramebuffers(2, frameFbo, 0)
            GLES20.glDeleteTextures(2, frameTex, 0)
            frameFbo[0] = 0
            frameFbo[1] = 0
            frameTex[0] = 0
            frameTex[1] = 0
        }
        if (lumaFbo[0] != 0 || lumaFbo[1] != 0) {
            GLES20.glDeleteFramebuffers(2, lumaFbo, 0)
            GLES20.glDeleteTextures(2, lumaTex, 0)
            lumaFbo[0] = 0
            lumaFbo[1] = 0
            lumaTex[0] = 0
            lumaTex[1] = 0
        }
        if (mvRawFbo != 0 || mvSmoothFbo != 0) {
            GLES20.glDeleteFramebuffers(2, intArrayOf(mvRawFbo, mvSmoothFbo), 0)
            GLES20.glDeleteTextures(2, intArrayOf(mvRawTex, mvSmoothTex), 0)
            mvRawFbo = 0
            mvSmoothFbo = 0
            mvRawTex = 0
            mvSmoothTex = 0
        }
        fboW = 0
        fboH = 0
    }

    fun releaseSurfaceResources() {
        destroyed = true
        pendingFrames.set(0)
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { decoderSurface?.release() }
        runCatching { surfaceTexture?.release() }
        decoderSurface = null
        surfaceTexture = null
        phaseEstimator.reset()
    }

    fun releaseGlObjects() {
        deleteFbos()
        if (oesTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
            oesTexId = 0
        }
        intArrayOf(progOesCopy, progLumaDown, progMotionEst, progMvSmooth).forEach { p ->
            if (p != 0) GLES20.glDeleteProgram(p)
        }
        progOesCopy = 0
        progLumaDown = 0
        progMotionEst = 0
        progMvSmooth = 0
    }
}

/**
 * Lightweight OpenGL ES 2.0 SurfaceView for Live TV and Live Match streams.
 *
 * Supports two experimental modes (VOD is never routed here):
 * - FRAME_BLENDING: Blends consecutive decoded frames at 60Hz VSync: (1 - alpha) * F_{n-1} + alpha * F_n.
 * - FRAME_INTERPOLATION_60FPS: Performs pre-filtered 128x72 Luma+Gradient bidirectional optical flow +
 *   8-neighbor outlier-rejecting bilateral smoothing + photometric-guarded bidirectional warped synthesis
 *   so 24/25/30/40/50fps live channels render smoothly at 60fps without ghosting or tearing.
 */
class LiveFrameMotionSurfaceView(
    context: Context,
    private val mode: LiveFrameMotionMode,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onFallbackToStandardSurface: (String) -> Unit
) : SurfaceView(context), SurfaceHolder.Callback {

    companion object {
        private const val TAG = "LiveMotionSurface"
        internal const val MV_WIDTH = LiveFrameGpuMotionPipeline.MV_WIDTH
        internal const val MV_HEIGHT = LiveFrameGpuMotionPipeline.MV_HEIGHT
    }

    private var renderThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var glWorker: GlMotionWorker? = null

    @Volatile
    private var released = false

    @Volatile
    private var fallbackTriggered = false

    var inputSurface: Surface? = null
        private set

    init {
        isClickable = false
        isFocusable = false
        holder.setKeepScreenOn(true)
        holder.setFormat(PixelFormat.OPAQUE)
        holder.addCallback(this)
    }

    fun setVideoSize(width: Int, height: Int) {
        if (released || width <= 0 || height <= 0) return
        glHandler?.post {
            glWorker?.updateVideoSize(width, height)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (released) return
        startWorker(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (released || width <= 0 || height <= 0) return
        glHandler?.post {
            glWorker?.updateViewport(width, height)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopWorker()
    }

    fun release() {
        if (released) return
        released = true
        stopWorker()
    }

    private fun startWorker(holder: SurfaceHolder) {
        stopWorker()
        if (released) return

        val thread = HandlerThread("ZenLiveMotionGL").apply { start() }
        val handler = Handler(thread.looper)
        val worker = GlMotionWorker(
            holder = holder,
            mode = mode,
            handler = handler,
            onDecoderSurfaceCreated = { surface ->
                inputSurface = surface
                if (!released) {
                    post {
                        if (!released) {
                            onSurfaceReady(surface)
                        }
                    }
                }
            },
            onFatalGlError = { reason ->
                if (!released && !fallbackTriggered) {
                    fallbackTriggered = true
                    post {
                        if (!released) {
                            onFallbackToStandardSurface(reason)
                        }
                    }
                }
            }
        )
        renderThread = thread
        glHandler = handler
        glWorker = worker
        handler.post { worker.initialize() }
    }

    private fun stopWorker() {
        val worker = glWorker
        val handler = glHandler
        val thread = renderThread
        glWorker = null
        glHandler = null
        renderThread = null
        inputSurface = null

        if (worker != null && handler != null && thread != null) {
            val done = Object()
            var finished = false
            val posted = handler.post {
                runCatching { worker.destroy() }
                synchronized(done) {
                    finished = true
                    done.notifyAll()
                }
            }
            if (posted) {
                synchronized(done) {
                    val deadline = SystemClock.uptimeMillis() + 350L
                    while (!finished) {
                        val remaining = deadline - SystemClock.uptimeMillis()
                        if (remaining <= 0L) break
                        runCatching { done.wait(remaining) }
                    }
                }
            }
            runCatching { thread.quitSafely() }
        }
    }

    private class GlMotionWorker(
        private val holder: SurfaceHolder,
        private val mode: LiveFrameMotionMode,
        handler: Handler,
        private val onDecoderSurfaceCreated: (Surface) -> Unit,
        private val onFatalGlError: (String) -> Unit
    ) : Choreographer.FrameCallback {

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var choreographer: Choreographer? = null

        private val pipeline = LiveFrameGpuMotionPipeline(
            enableMotionInterpolation = (mode == LiveFrameMotionMode.FRAME_INTERPOLATION_60FPS),
            handler = handler,
            onFrameSignal = { scheduleVsync() }
        )

        private var progBlend = 0
        private var locBlendPrev = -1
        private var locBlendCurr = -1
        private var locBlendAlpha = -1

        private var progInterp = 0
        private var locInterpPrev = -1
        private var locInterpCurr = -1
        private var locInterpMv = -1
        private var locInterpAlpha = -1
        private var locInterpTexel = -1

        private var destroyed = false
        private var vsyncScheduled = false

        fun initialize() {
            if (destroyed) return
            try {
                initEgl()
                initOutputPrograms()

                val frame = holder.surfaceFrame
                if (frame != null && frame.width() > 0 && frame.height() > 0) {
                    pipeline.viewportW = frame.width()
                    pipeline.viewportH = frame.height()
                }
                pipeline.initializeResources { surface ->
                    choreographer = Choreographer.getInstance()
                    onDecoderSurfaceCreated(surface)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "GL initialization failed, falling back to standard surface: ${t.message}", t)
                destroy()
                onFatalGlError(t.message ?: "GL init failed")
            }
        }

        fun updateViewport(width: Int, height: Int) {
            if (destroyed) return
            pipeline.updateViewport(width, height)
            scheduleVsync()
        }

        fun updateVideoSize(width: Int, height: Int) {
            if (destroyed) return
            pipeline.updateVideoSize(width, height)
            scheduleVsync()
        }

        private fun scheduleVsync() {
            if (!destroyed && !vsyncScheduled) {
                vsyncScheduled = true
                choreographer?.postFrameCallback(this)
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            vsyncScheduled = false
            if (destroyed || eglDisplay === EGL14.EGL_NO_DISPLAY) return

            try {
                pipeline.processPendingFrames()

                if (pipeline.phaseEstimator.frameCount > 0) {
                    renderOutputFrame(SystemClock.elapsedRealtimeNanos())
                }

                if (pipeline.hasMorePendingFrames() ||
                    (pipeline.phaseEstimator.frameCount >= 2 &&
                        !pipeline.phaseEstimator.shouldBypassForHighFps() &&
                        pipeline.phaseEstimator.computeAlpha(SystemClock.elapsedRealtimeNanos()) < 1.0f)
                ) {
                    scheduleVsync()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "GL frame render warning: ${t.message}")
            }
        }

        private fun renderOutputFrame(nowNs: Long) {
            val pe = pipeline.phaseEstimator
            val alpha = pe.computeAlpha(nowNs)
            val prevTex = if (pe.frameCount >= 2) pipeline.frameTex[pipeline.prevIdx] else pipeline.frameTex[pipeline.currIdx]
            val currTex = pipeline.frameTex[pipeline.currIdx]

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, pipeline.viewportW, pipeline.viewportH)

            if (mode == LiveFrameMotionMode.FRAME_INTERPOLATION_60FPS &&
                pe.frameCount >= 2 &&
                !pe.shouldBypassForHighFps()
            ) {
                GLES20.glUseProgram(progInterp)
                pipeline.bindQuadAttributes(progInterp)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex)
                GLES20.glUniform1i(locInterpPrev, 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currTex)
                GLES20.glUniform1i(locInterpCurr, 1)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pipeline.mvSmoothTex)
                GLES20.glUniform1i(locInterpMv, 2)
                GLES20.glUniform1f(locInterpAlpha, alpha)
                GLES20.glUniform2f(
                    locInterpTexel,
                    1f / pipeline.fboW.coerceAtLeast(1).toFloat(),
                    1f / pipeline.fboH.coerceAtLeast(1).toFloat()
                )
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } else {
                GLES20.glUseProgram(progBlend)
                pipeline.bindQuadAttributes(progBlend)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex)
                GLES20.glUniform1i(locBlendPrev, 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currTex)
                GLES20.glUniform1i(locBlendCurr, 1)
                GLES20.glUniform1f(locBlendAlpha, alpha)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }

            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        private fun initOutputPrograms() {
            progBlend = pipeline.buildProgram(LiveFrameMotionShaders.VERTEX_STD_SHADER, LiveFrameMotionShaders.FRAG_FRAME_BLEND)
            locBlendPrev = GLES20.glGetUniformLocation(progBlend, "uPrevTex")
            locBlendCurr = GLES20.glGetUniformLocation(progBlend, "uCurrTex")
            locBlendAlpha = GLES20.glGetUniformLocation(progBlend, "uAlpha")

            if (mode == LiveFrameMotionMode.FRAME_INTERPOLATION_60FPS) {
                progInterp = pipeline.buildProgram(
                    LiveFrameMotionShaders.VERTEX_STD_SHADER,
                    LiveFrameMotionShaders.FRAG_MOTION_INTERPOLATE_SHARP
                )
                locInterpPrev = GLES20.glGetUniformLocation(progInterp, "uPrevTex")
                locInterpCurr = GLES20.glGetUniformLocation(progInterp, "uCurrTex")
                locInterpMv = GLES20.glGetUniformLocation(progInterp, "uMvTex")
                locInterpAlpha = GLES20.glGetUniformLocation(progInterp, "uAlpha")
                locInterpTexel = GLES20.glGetUniformLocation(progInterp, "uTexel")
            }
        }

        private fun initEgl() {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display === EGL14.EGL_NO_DISPLAY) throw IllegalStateException("No EGL display")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw IllegalStateException("eglInitialize failed")
            eglDisplay = display

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, numConfigs, 0) || configs[0] == null) {
                throw IllegalStateException("eglChooseConfig failed")
            }

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            val ctx = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (ctx === EGL14.EGL_NO_CONTEXT) throw IllegalStateException("eglCreateContext failed")
            eglContext = ctx

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            val surface = EGL14.eglCreateWindowSurface(display, configs[0], holder.surface, surfAttribs, 0)
            if (surface === EGL14.EGL_NO_SURFACE) throw IllegalStateException("eglCreateWindowSurface failed")
            eglSurface = surface

            if (!EGL14.eglMakeCurrent(display, surface, surface, ctx)) throw IllegalStateException("eglMakeCurrent failed")
            EGL14.eglSwapInterval(display, 1)
        }

        fun destroy() {
            if (destroyed) return
            destroyed = true
            vsyncScheduled = false
            choreographer?.removeFrameCallback(this)
            choreographer = null
            pipeline.releaseSurfaceResources()

            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    pipeline.releaseGlObjects()
                    if (progBlend != 0) GLES20.glDeleteProgram(progBlend)
                    if (progInterp != 0) GLES20.glDeleteProgram(progInterp)
                    progBlend = 0
                    progInterp = 0
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            }
            eglSurface = EGL14.EGL_NO_SURFACE
            eglContext = EGL14.EGL_NO_CONTEXT
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }
}

internal object LiveFrameMotionShaders {

    const val GLSL_PREAMBLE_HIGHP = """
        #ifdef GL_FRAGMENT_PRECISION_HIGH
        precision highp float;
        #else
        precision mediump float;
        #endif
    """

    const val VERTEX_OES_SHADER = """
        attribute vec4 aPos;
        attribute vec2 aTexCoord;
        uniform mat4 uStMatrix;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = aPos;
            vTexCoord = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """

    const val VERTEX_STD_SHADER = """
        attribute vec4 aPos;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = aPos;
            vTexCoord = aTexCoord;
        }
    """

    const val FRAG_OES_COPY = """
        #extension GL_OES_EGL_image_external : require
        $GLSL_PREAMBLE_HIGHP
        varying vec2 vTexCoord;
        uniform samplerExternalOES uOesTex;
        void main() {
            gl_FragColor = texture2D(uOesTex, vTexCoord);
        }
    """

    /**
     * Canonical Frame Blending synthesis function shared identically by Live Playback and Test Video.
     */
    const val GLSL_FUNC_FRAME_BLEND = """
        vec4 zenSampleFrameBlend(sampler2D prevTex, sampler2D currTex, vec2 uv, float alpha) {
            vec4 prevCol = texture2D(prevTex, uv);
            vec4 currCol = texture2D(currTex, uv);
            return mix(prevCol, currCol, alpha);
        }
    """

    /**
     * Canonical 60fps Motion-Compensated Synthesis function shared identically by Live Playback and Test Video:
     * - 8-bit UNORM deadzone eliminates static sub-LSB scoreboard/watermark jitter
     * - Photometric consistency guard (goodWarp) blends any unaligned/occluded pixel smoothly to unwarped
     * - Same-frame high-pass contrast restore strictly bounded by real source samples [min(wPrev, wCurr), max(wPrev, wCurr)]
     */
    const val GLSL_FUNC_MOTION_INTERPOLATE = """
        const float MAX_MV = 0.045;

        vec3 zenSampleInterpolated(
            sampler2D prevTex,
            sampler2D currTex,
            sampler2D mvTex,
            vec2 uv,
            float alpha,
            vec2 texel
        ) {
            if (alpha >= 0.992) return texture2D(currTex, uv).rgb;
            if (alpha <= 0.008) return texture2D(prevTex, uv).rgb;

            vec4 mvSample = texture2D(mvTex, uv);
            vec2 v = (mvSample.xy - 0.5) * (2.0 * MAX_MV);
            float vMag = length(v);
            float deadzone = smoothstep(0.00055, 0.0016, vMag);
            vec2 activeV = v * (mvSample.z * deadzone);

            vec2 uvPrev = clamp(uv - activeV * alpha, 0.0, 1.0);
            vec2 uvCurr = clamp(uv + activeV * (1.0 - alpha), 0.0, 1.0);

            vec3 wPrev = texture2D(prevTex, uvPrev).rgb;
            vec3 wCurr = texture2D(currTex, uvCurr).rgb;
            vec3 rawPrev = texture2D(prevTex, uv).rgb;
            vec3 rawCurr = texture2D(currTex, uv).rgb;

            vec3 unwarped = mix(rawPrev, rawCurr, alpha);
            vec3 warped = mix(wPrev, wCurr, alpha);

            float warpDiff = length(wPrev - wCurr);
            float rawDiff = length(rawPrev - rawCurr);
            float goodWarp = (1.0 - smoothstep(0.055, 0.16, warpDiff))
                           * (1.0 - smoothstep(rawDiff * 0.90 + 0.02, rawDiff + 0.08, warpDiff));

            vec3 baseColor = mix(unwarped, warped, goodWarp);

            float midWeight = 4.0 * alpha * (1.0 - alpha) * goodWarp;
            vec3 n1 = texture2D(currTex, clamp(uvCurr + vec2(texel.x, 0.0), 0.0, 1.0)).rgb;
            vec3 n2 = texture2D(currTex, clamp(uvCurr - vec2(texel.x, 0.0), 0.0, 1.0)).rgb;
            vec3 n3 = texture2D(currTex, clamp(uvCurr + vec2(0.0, texel.y), 0.0, 1.0)).rgb;
            vec3 n4 = texture2D(currTex, clamp(uvCurr - vec2(0.0, texel.y), 0.0, 1.0)).rgb;

            vec3 blurNeighbors = 0.25 * (n1 + n2 + n3 + n4);
            vec3 detail = wCurr - blurNeighbors;
            vec3 minPair = min(wPrev, wCurr);
            vec3 maxPair = max(wPrev, wCurr);

            return clamp(baseColor + detail * (0.28 * midWeight), minPair, maxPair);
        }
    """

    const val FRAG_FRAME_BLEND = """
        $GLSL_PREAMBLE_HIGHP
        varying vec2 vTexCoord;
        uniform sampler2D uPrevTex;
        uniform sampler2D uCurrTex;
        uniform float uAlpha;
        $GLSL_FUNC_FRAME_BLEND
        void main() {
            gl_FragColor = zenSampleFrameBlend(uPrevTex, uCurrTex, vTexCoord, uAlpha);
        }
    """

    /**
     * 4-tap box-filtered 128x72 Luma + Spatial Gradient encoder.
     * Eliminates high-frequency aliasing & compression noise before optical flow matching.
     */
    const val FRAG_LUMA_DOWNSAMPLE = """
        $GLSL_PREAMBLE_HIGHP
        varying vec2 vTexCoord;
        uniform sampler2D uSrcTex;
        uniform vec2 uStep;

        const vec3 LUMA = vec3(0.299, 0.587, 0.114);

        void main() {
            vec2 hs = uStep * 0.35;
            float tl = dot(texture2D(uSrcTex, clamp(vTexCoord + vec2(-hs.x, -hs.y), 0.0, 1.0)).rgb, LUMA);
            float tr = dot(texture2D(uSrcTex, clamp(vTexCoord + vec2( hs.x, -hs.y), 0.0, 1.0)).rgb, LUMA);
            float bl = dot(texture2D(uSrcTex, clamp(vTexCoord + vec2(-hs.x,  hs.y), 0.0, 1.0)).rgb, LUMA);
            float br = dot(texture2D(uSrcTex, clamp(vTexCoord + vec2( hs.x,  hs.y), 0.0, 1.0)).rgb, LUMA);

            float avgLuma = (tl + tr + bl + br) * 0.25;
            float gx = ((tr + br) - (tl + bl)) * 0.5;
            float gy = ((bl + br) - (tl + tr)) * 0.5;

            gl_FragColor = vec4(avgLuma, clamp(gx * 2.0 + 0.5, 0.0, 1.0), clamp(gy * 2.0 + 0.5, 0.0, 1.0), 1.0);
        }
    """

    /**
     * Hierarchical multi-stage symmetric block-matching optical flow on 128x72 pre-filtered Luma+Gradient textures.
     * Includes length regularization against periodic stadium/crowd/stripe aliasing and static-lock hysteresis.
     */
    const val FRAG_MOTION_ESTIMATE = """
        $GLSL_PREAMBLE_HIGHP
        varying vec2 vTexCoord;
        uniform sampler2D uPrevTex;
        uniform sampler2D uCurrTex;
        uniform float uAspect;

        const float MAX_MV = 0.045;

        float featErr(vec2 pUV, vec2 cUV) {
            vec3 p = texture2D(uPrevTex, clamp(pUV, 0.0, 1.0)).rgb;
            vec3 c = texture2D(uCurrTex, clamp(cUV, 0.0, 1.0)).rgb;
            return abs(c.r - p.r) + 0.45 * (abs(c.g - p.g) + abs(c.b - p.b));
        }

        float sadSym(vec2 uv, vec2 v, float px, float py) {
            vec2 pUV = uv - v * 0.5;
            vec2 cUV = uv + v * 0.5;
            float e = featErr(pUV, cUV);
            e += featErr(pUV + vec2(px, 0.0), cUV + vec2(px, 0.0));
            e += featErr(pUV - vec2(px, 0.0), cUV - vec2(px, 0.0));
            e += featErr(pUV + vec2(0.0, py), cUV + vec2(0.0, py));
            e += featErr(pUV - vec2(0.0, py), cUV - vec2(0.0, py));
            return e * 0.2;
        }

        void main() {
            float px = 0.0078;
            float py = px * uAspect;

            float zeroErr = sadSym(vTexCoord, vec2(0.0), px, py);
            if (zeroErr < 0.014) {
                gl_FragColor = vec4(0.5, 0.5, 1.0, 1.0);
                return;
            }

            vec2 bestV = vec2(0.0);
            float bestRawErr = zeroErr;
            float bestScore = max(0.0, zeroErr * 0.72 - 0.007);

            // Stage 1A: Small motion 4-cardinals
            float r0x = 0.0075;
            float r0y = r0x * uAspect;
            for (int i = 0; i < 4; i++) {
                vec2 d0;
                if (i == 0) d0 = vec2(r0x, 0.0);
                else if (i == 1) d0 = vec2(-r0x, 0.0);
                else if (i == 2) d0 = vec2(0.0, r0y);
                else d0 = vec2(0.0, -r0y);
                float e = sadSym(vTexCoord, d0, px, py);
                float sc = e + length(d0) * 0.16;
                if (sc < bestScore) {
                    bestScore = sc;
                    bestRawErr = e;
                    bestV = d0;
                }
            }

            // Stage 1B: Medium 8-direction ring
            float rx = 0.018;
            float ry = rx * uAspect;
            for (int i = 0; i < 8; i++) {
                vec2 dir;
                if (i == 0) dir = vec2(rx, 0.0);
                else if (i == 1) dir = vec2(-rx, 0.0);
                else if (i == 2) dir = vec2(0.0, ry);
                else if (i == 3) dir = vec2(0.0, -ry);
                else if (i == 4) dir = vec2(rx * 0.72, ry * 0.72);
                else if (i == 5) dir = vec2(-rx * 0.72, ry * 0.72);
                else if (i == 6) dir = vec2(rx * 0.72, -ry * 0.72);
                else dir = vec2(-rx * 0.72, -ry * 0.72);

                float e = sadSym(vTexCoord, dir, px, py);
                float sc = e + length(dir) * 0.16;
                if (sc < bestScore) {
                    bestScore = sc;
                    bestRawErr = e;
                    bestV = dir;
                }
            }

            // Stage 1C: Fast horizontal camera pan candidates
            vec2 panR = vec2(0.034, 0.0);
            float ePanR = sadSym(vTexCoord, panR, px, py);
            float scPanR = ePanR + 0.034 * 0.16;
            if (scPanR < bestScore) { bestScore = scPanR; bestRawErr = ePanR; bestV = panR; }

            vec2 panL = vec2(-0.034, 0.0);
            float ePanL = sadSym(vTexCoord, panL, px, py);
            float scPanL = ePanL + 0.034 * 0.16;
            if (scPanL < bestScore) { bestScore = scPanL; bestRawErr = ePanL; bestV = panL; }

            // Stage 2: Medium refinement cross around bestV
            float r2x = 0.0055;
            float r2y = r2x * uAspect;
            for (int i = 0; i < 4; i++) {
                vec2 d2;
                if (i == 0) d2 = bestV + vec2(r2x, 0.0);
                else if (i == 1) d2 = bestV - vec2(r2x, 0.0);
                else if (i == 2) d2 = bestV + vec2(0.0, r2y);
                else d2 = bestV - vec2(0.0, r2y);
                float e = sadSym(vTexCoord, d2, px, py);
                float sc = e + length(d2) * 0.16;
                if (sc < bestScore) {
                    bestScore = sc;
                    bestRawErr = e;
                    bestV = d2;
                }
            }

            // Stage 3: Sub-block fine refinement cross
            float r3x = 0.0020;
            float r3y = r3x * uAspect;
            for (int i = 0; i < 4; i++) {
                vec2 d3;
                if (i == 0) d3 = bestV + vec2(r3x, 0.0);
                else if (i == 1) d3 = bestV - vec2(r3x, 0.0);
                else if (i == 2) d3 = bestV + vec2(0.0, r3y);
                else d3 = bestV - vec2(0.0, r3y);
                float e = sadSym(vTexCoord, d3, px, py);
                float sc = e + length(d3) * 0.16;
                if (sc < bestScore) {
                    bestScore = sc;
                    bestRawErr = e;
                    bestV = d3;
                }
            }

            // Confidence + scene-cut / occlusion guard
            float conf;
            if (dot(bestV, bestV) < 0.0000001) {
                conf = 1.0 - smoothstep(0.06, 0.22, zeroErr);
            } else {
                float relGain = clamp((zeroErr - bestRawErr) / max(zeroErr, 0.02), 0.0, 1.0);
                conf = (1.0 - smoothstep(0.035, 0.14, bestRawErr)) * smoothstep(0.15, 0.42, relGain);
            }
            if (zeroErr > 0.22 && bestRawErr > 0.13) {
                bestV = vec2(0.0);
                conf = 0.0;
            }

            vec2 enc = clamp(bestV / (2.0 * MAX_MV) + 0.5, 0.0, 1.0);
            gl_FragColor = vec4(enc.x, enc.y, conf, 1.0);
        }
    """

    /**
     * 8-neighbor edge-aware bilateral + outlier-rejecting vector smoother on the 128x72 MV grid.
     */
    const val FRAG_MV_BILATERAL_SMOOTH = """
        $GLSL_PREAMBLE_HIGHP
        varying vec2 vTexCoord;
        uniform sampler2D uMvTex;
        uniform sampler2D uCurrTex;
        uniform vec2 uStep;

        void main() {
            float cLuma = texture2D(uCurrTex, vTexCoord).r;
            vec4 cMv = texture2D(uMvTex, vTexCoord);

            vec2 sumNbrV = vec2(0.0);
            float sumNbrW = 0.0001;
            float sumNbrConf = 0.0;

            for (int i = 0; i < 8; i++) {
                vec2 off;
                if (i == 0) off = vec2(uStep.x, 0.0);
                else if (i == 1) off = vec2(-uStep.x, 0.0);
                else if (i == 2) off = vec2(0.0, uStep.y);
                else if (i == 3) off = vec2(0.0, -uStep.y);
                else if (i == 4) off = vec2(uStep.x, uStep.y);
                else if (i == 5) off = vec2(-uStep.x, uStep.y);
                else if (i == 6) off = vec2(uStep.x, -uStep.y);
                else off = vec2(-uStep.x, -uStep.y);

                vec2 nUV = clamp(vTexCoord + off, 0.0, 1.0);
                vec4 nMv = texture2D(uMvTex, nUV);
                float nLuma = texture2D(uCurrTex, nUV).r;
                float edgeW = exp(-abs(cLuma - nLuma) * 16.0);
                float distW = (i < 4) ? 1.0 : 0.7;
                float w = edgeW * distW * (nMv.z + 0.05);
                sumNbrV += nMv.xy * w;
                sumNbrW += w;
                sumNbrConf += nMv.z * distW;
            }

            vec2 avgNbrV = sumNbrV / sumNbrW;
            float avgNbrConf = clamp(sumNbrConf / 6.8, 0.0, 1.0);

            float diff = length(cMv.xy - avgNbrV);
            float outlierBlend = smoothstep(0.08, 0.22, diff);
            vec2 smoothV = mix(cMv.xy * 0.45 + avgNbrV * 0.55, avgNbrV, outlierBlend);
            float finalConf = clamp(cMv.z * (1.0 - 0.5 * outlierBlend) * 0.55 + avgNbrConf * 0.45, 0.0, 1.0);
            gl_FragColor = vec4(smoothV.x, smoothV.y, finalConf, 1.0);
        }
    """

    const val FRAG_MOTION_INTERPOLATE_SHARP = """
        $GLSL_PREAMBLE_HIGHP
        varying vec2 vTexCoord;
        uniform sampler2D uPrevTex;
        uniform sampler2D uCurrTex;
        uniform sampler2D uMvTex;
        uniform float uAlpha;
        uniform vec2 uTexel;
        $GLSL_FUNC_MOTION_INTERPOLATE
        void main() {
            gl_FragColor = vec4(
                zenSampleInterpolated(uPrevTex, uCurrTex, uMvTex, vTexCoord, uAlpha, uTexel),
                1.0
            );
        }
    """
}
