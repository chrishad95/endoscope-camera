package io.github.chrishad95.endoscopeviewer.record

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.github.chrishad95.endoscopeviewer.camera.VideoFormat
import io.github.chrishad95.endoscopeviewer.ui.ImageOrientation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Records the camera picture to an H.264 MP4 file (FR-5), with the same rotation / mirror / flip
 * as the preview and no audio.
 *
 * The camera draws each frame into [inputSurface] (a SurfaceTexture we own). On our own thread we
 * draw that texture, turned by [orientation], into the input surface of a MediaCodec H.264
 * encoder, and write the encoded frames into an MP4 with MediaMuxer. Rotation is baked into the
 * pixels, so every player shows the video the right way up.
 *
 * Use: [start], hand [inputSurface] to the camera, later remove it from the camera and [stop].
 * Each instance records one file.
 */
class VideoRecorder(
    private val source: VideoFormat,
    private val orientation: ImageOrientation,
) {
    /** Encoded size: the camera size, turned. */
    val outputWidth = if (orientation.swapsSides) source.height else source.width
    val outputHeight = if (orientation.swapsSides) source.width else source.height

    /** The surface the camera must draw into. Valid after [start]. */
    lateinit var inputSurface: Surface
        private set

    private val thread = HandlerThread("VideoRecorder").also { it.start() }
    private val handler = Handler(thread.looper)

    // Everything below is used only on [thread].
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var muxerStarted = false
    private var framesWritten = 0
    private var failure: Throwable? = null
    private var stopped = false
    private var startNs = 0L
    private val bufferInfo = MediaCodec.BufferInfo()

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    /** Sets up the encoder, the MP4 writer and OpenGL. [output] must be open for reading and writing. */
    suspend fun start(output: FileDescriptor) = onThread { setUp(output) }

    /**
     * Finishes the file and frees everything. Remove [inputSurface] from the camera first.
     * Returns the number of frames written; throws if recording failed or no frame arrived.
     */
    suspend fun stop(): Int = onThread { finish() }

    /** Runs [block] on the recorder thread. It still runs if the caller is cancelled. */
    private suspend fun <T> onThread(block: () -> T): T = suspendCancellableCoroutine { cont ->
        handler.post { cont.resumeWith(runCatching(block)) }
    }

    // ------------------------------------------------------------------ set-up

    private fun setUp(output: FileDescriptor) {
        try {
            val format = MediaFormat.createVideoFormat(MIME, outputWidth, outputHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate())
                setInteger(MediaFormat.KEY_FRAME_RATE, source.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val codec = MediaCodec.createEncoderByType(MIME)
            encoder = codec
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                throw IllegalStateException("This phone can't record video at ${outputWidth}x$outputHeight. Try another resolution in Settings.", e)
            }
            val codecInput = codec.createInputSurface()
            encoderSurface = codecInput
            codec.start()

            muxer = MediaMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            setUpEgl(codecInput)
            setUpGl()

            val st = SurfaceTexture(textureId)
            // The camera renders at its own frame size; we turn it when drawing.
            st.setDefaultBufferSize(source.width, source.height)
            st.setOnFrameAvailableListener({ onFrame() }, handler)
            surfaceTexture = st
            inputSurface = Surface(st)
            startNs = System.nanoTime()
        } catch (e: Exception) {
            release()
            releaseInput()
            throw e
        }
    }

    /** About 0.2 bits per pixel per frame: 1280x1024 at 30 fps is about 8 Mbit/s. */
    private fun bitRate() = (outputWidth.toLong() * outputHeight * source.fps / 5).coerceIn(1_000_000, 16_000_000).toInt()

    private fun setUpEgl(window: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1, // the surface feeds a video encoder
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) { "No suitable EGL config" }
        val config = configs[0]
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, window, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }
    }

    private fun setUpGl() {
        program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // The full-screen quad is turned like ImageOrientation: rotate clockwise as seen on
        // screen, then mirror / flip. GL's y axis points up, so a clockwise turn is a negative
        // angle. Matrix.*M post-multiplies, so the rotation (applied last here) acts first.
        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.scaleM(mvpMatrix, 0, if (orientation.mirror) -1f else 1f, if (orientation.flip) -1f else 1f, 1f)
        Matrix.rotateM(mvpMatrix, 0, -orientation.rotation.toFloat(), 0f, 0f, 1f)
    }

    // ------------------------------------------------------------------ per frame

    private fun onFrame() {
        val st = surfaceTexture ?: return
        if (stopped) return
        try {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
            drainEncoder(endOfStream = false)

            GLES20.glViewport(0, 0, outputWidth, outputHeight)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uMvp"), 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, texMatrix, 0)
            val pos = GLES20.glGetAttribLocation(program, "aPos")
            val texCoord = GLES20.glGetAttribLocation(program, "aTex")
            GLES20.glEnableVertexAttribArray(pos)
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, QUAD_POSITIONS)
            GLES20.glEnableVertexAttribArray(texCoord)
            GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, 0, QUAD_TEX_COORDS)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Timestamps start at zero when recording starts.
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, System.nanoTime() - startNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        } catch (e: Exception) {
            // Stop drawing; stop() reports the error.
            failure = e
            stopped = true
        }
    }

    /** Moves encoded frames from the encoder to the MP4 file. */
    private fun drainEncoder(endOfStream: Boolean) {
        val codec = encoder ?: return
        val mux = muxer ?: return
        if (endOfStream) codec.signalEndOfInputStream()
        var idleWaits = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    if (++idleWaits > 200) return // ~2 s without the end marker: give up waiting
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(!muxerStarted) { "Encoder format changed twice" }
                    track = mux.addTrack(codec.outputFormat)
                    mux.start()
                    muxerStarted = true
                }
                index >= 0 -> {
                    val data = codec.getOutputBuffer(index)
                    // Codec config (SPS/PPS) already went to the muxer through the output format.
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bufferInfo.size = 0
                    if (data != null && bufferInfo.size > 0 && muxerStarted) {
                        data.position(bufferInfo.offset)
                        data.limit(bufferInfo.offset + bufferInfo.size)
                        mux.writeSampleData(track, data, bufferInfo)
                        framesWritten++
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    // ------------------------------------------------------------------ finish

    private fun finish(): Int {
        stopped = true
        surfaceTexture?.setOnFrameAvailableListener(null)
        try {
            if (failure == null) drainEncoder(endOfStream = true)
            // MediaMuxer can't finish a file without any frames, so only stop it when it has some.
            if (muxerStarted && framesWritten > 0) muxer?.stop()
        } catch (e: Exception) {
            if (failure == null) failure = e
        } finally {
            release()
            // The camera may still be drawing into the input surface for a moment after it was
            // removed (removal happens on the camera's thread), so free it a little later.
            handler.postDelayed({ releaseInput() }, 500)
        }
        failure?.let { throw it }
        if (framesWritten == 0) throw IllegalStateException("No video frames arrived from the camera.")
        return framesWritten
    }

    private fun release() {
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { muxer?.release() }
        muxer = null
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (program != 0) GLES20.glDeleteProgram(program)
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        program = 0
        encoderSurface?.release()
        encoderSurface = null
    }

    private fun releaseInput() {
        if (this::inputSurface.isInitialized) inputSurface.release()
        surfaceTexture?.release()
        surfaceTexture = null
        thread.quitSafely()
    }

    // ------------------------------------------------------------------ GL helpers

    private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            throw IllegalStateException("GL program link failed: $log")
        }
        return p
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("GL shader compile failed: $log")
        }
        return shader
    }

    private companion object {
        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC // H.264
        const val EGL_RECORDABLE_ANDROID = 0x3142

        const val VERTEX_SHADER = """
            uniform mat4 uMvp;
            uniform mat4 uTex;
            attribute vec4 aPos;
            attribute vec4 aTex;
            varying vec2 vTex;
            void main() {
                gl_Position = uMvp * aPos;
                vTex = (uTex * aTex).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() {
                gl_FragColor = texture2D(sTex, vTex);
            }
        """

        // Full-viewport quad as a triangle strip, with matching texture coordinates.
        val QUAD_POSITIONS = floatBuffer(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val QUAD_TEX_COORDS = floatBuffer(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        fun floatBuffer(vararg values: Float) =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(values)
                position(0)
            }
    }
}
