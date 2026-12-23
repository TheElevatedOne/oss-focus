package red.elevated.ossfocus.media

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import red.elevated.ossfocus.log.FLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Draws two camera pictures into one: on the screen, into a video encoder and, when asked, into a bitmap.
 *
 * Everything is laid out for the phone held upright; whoever uses the result turns it for the way the phone
 * is really held (the orientation of the video file, the rotation of the photo). The two pictures arrive
 * through the surfaces [start] hands out, and are cut to fill their place.
 */
class GlCompositor {
    private class Input {
        var texId = 0
        var texture: SurfaceTexture? = null
        var surface: Surface? = null

        /** Size of the picture as it stands upright. */
        var w = 1
        var h = 1
        val matrix = FloatArray(16)

        @Volatile var pending = false
        var frames = 0L
        var stamp = 0L
    }

    private val thread = HandlerThread("gl-dual").apply { start() }
    private val h = Handler(thread.looper)
    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var screen = EGL14.EGL_NO_SURFACE

    /** One picture alone: what the context rests on until the screen is free (a camera may still be streaming to it). */
    private var idle = EGL14.EGL_NO_SURFACE
    private var screenWanted: Surface? = null
    private var screenTries = 0
    private var encoder = EGL14.EGL_NO_SURFACE
    private var encW = 0
    private var encH = 0
    private var encTurned = false
    private var program = 0
    private var aPos = 0
    private var aLocal = 0
    private var uMvp = 0
    private var uTex = 0
    private var uCrop = 0
    private var uSize = 0
    private var uRadius = 0
    private var uBorder = 0
    private var uView = 0
    private var uShift = 0
    private var uPic = 0
    private var single = false
    private val inputs = arrayOf(Input(), Input())
    private var cw = 0
    private var ch = 0
    private var running = false
    private var drawn = 0L
    private var photoWanted: ((Bitmap?) -> Unit)? = null
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** [PIP]: the second picture small in a corner of the first. [SPLIT]: one above the other. */
    @Volatile var layout = PIP

    /** The two pictures change places. */
    @Volatile var swapped = false

    /** Corner of the small picture: 0 top left, 1 top right, 2 bottom right, 3 bottom left. */
    @Volatile var corner = 1

    /**
     * One picture alone: asked before every frame for the cut it is shown with, as (cosine and sine of the turn,
     * clockwise; how much closer; the middle of the cut, x and y down, 0..1). Null: the whole picture.
     */
    @Volatile var viewOf: (() -> FloatArray)? = null

    /** One picture alone: the encoder gets it the other way round, left to right (a front camera's mirror view undone). */
    @Volatile var mirrorEncoder = false

    /** Told on the drawing thread: frames shown so far of the first and the second picture. */
    @Volatile var onFrames: ((Long, Long) -> Unit)? = null

    /**
     * [screenSurface] shows the result, [canvas] is its size upright. [aSize] and [bSize] are the sizes the
     * cameras deliver; [aTurned] / [bTurned] say that the picture stands upright only after a quarter turn
     * (sensors mounted sideways, as in phones). [ready] gets the two surfaces for the cameras.
     */
    fun start(
        screenSurface: Surface, canvas: Size, aSize: Size, aTurned: Boolean, bSize: Size, bTurned: Boolean,
        ready: (Surface, Surface) -> Unit, failed: (Throwable) -> Unit,
    ) = h.post { begin(screenSurface, canvas, listOf(aSize to aTurned, bSize to bTurned), { ready(inputs[0].surface!!, inputs[1].surface!!) }, failed) }

    /**
     * One camera alone, shown and recorded through [viewOf]. Waits until the drawing is ready and returns the
     * surface for the camera, or null when it did not start.
     */
    fun startSingle(screenSurface: Surface, canvas: Size, size: Size, turned: Boolean): Surface? {
        val latch = CountDownLatch(1)
        var out: Surface? = null
        h.post {
            single = true
            screenWanted = screenSurface
            screenTries = 0
            begin(null, canvas, listOf(size to turned), { out = inputs[0].surface }, { })
            latch.countDown()
        }
        latch.await(2500, TimeUnit.MILLISECONDS)
        return out
    }

    private fun begin(screenSurface: Surface?, canvas: Size, specs: List<Pair<Size, Boolean>>, ready: () -> Unit, failed: (Throwable) -> Unit) {
        try {
            cw = canvas.width
            ch = canvas.height
            initEgl(screenSurface)
            initProgram()
            for ((i, spec) in specs.withIndex()) {
                val input = inputs[i]
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                input.texId = ids[0]
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.texId)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                val (size, turned) = spec
                val t = SurfaceTexture(input.texId)
                t.setDefaultBufferSize(size.width, size.height)
                t.setOnFrameAvailableListener({
                    input.pending = true
                    h.removeCallbacks(draw)
                    h.post(draw)
                }, h)
                input.texture = t
                input.surface = Surface(t)
                input.w = if (turned) size.height else size.width
                input.h = if (turned) size.width else size.height
                android.opengl.Matrix.setIdentityM(input.matrix, 0)
                input.frames = 0
            }
            running = true
            drawn = 0
            FLog.i(TAG, "Compositor ready: canvas ${cw}x$ch, " + if (single) "one picture ${inputs[0].w}x${inputs[0].h}" else "pictures ${inputs[0].w}x${inputs[0].h} and ${inputs[1].w}x${inputs[1].h}")
            ready()
        } catch (t: Throwable) {
            FLog.e(TAG, "Compositor did not start", t)
            release()
            failed(t)
        }
    }

    /**
     * Frames also go into [surface] (a video encoder) of [w] x [h]. [turned]: the encoder's picture lies on its
     * side, as cameras deliver it: the upright canvas is drawn a quarter turn to the left. Null stops it.
     */
    fun setEncoder(surface: Surface?, w: Int = 0, h: Int = 0, turned: Boolean = false) = this.h.post {
        if (!running) return@post
        if (encoder != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, home(), home(), context)
            EGL14.eglDestroySurface(display, encoder)
            encoder = EGL14.EGL_NO_SURFACE
        }
        if (surface == null) return@post
        try {
            encoder = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (encoder == EGL14.EGL_NO_SURFACE) throw IllegalStateException("no surface for the encoder: EGL error ${EGL14.eglGetError()}")
            encW = w
            encH = h
            encTurned = turned
            FLog.i(TAG, "Encoder attached: ${w}x$h${if (turned) ", lying on its side" else ""}")
        } catch (t: Throwable) {
            FLog.e(TAG, "Encoder surface not usable", t)
            encoder = EGL14.EGL_NO_SURFACE
        }
    }

    /** Stops feeding the encoder and returns once the drawing has let go of its surface. */
    fun detachEncoder() {
        val latch = CountDownLatch(1)
        setEncoder(null)
        h.post { latch.countDown() }
        latch.await(800, TimeUnit.MILLISECONDS)
    }

    /** The next frame as a bitmap of the canvas size, upright; null when nothing could be read. */
    fun photo(done: (Bitmap?) -> Unit) = h.post {
        if (!running) {
            done(null)
            return@post
        }
        photoWanted = done
        // Drawn again at once from the pictures that are there, so a still scene gives a photo too.
        h.removeCallbacks(draw)
        drawFrame(force = true)
    }

    /**
     * Lets go of the screen and the encoder and stops drawing, but keeps the surface the camera streams into: a
     * camera that is still running into it must not find it gone. [stop] or [close] frees that later.
     */
    fun letGo() {
        val latch = CountDownLatch(1)
        h.post {
            releaseGl()
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
    }

    /** Stops drawing and frees everything; returns when that is done (or after a second). */
    fun stop() {
        val latch = CountDownLatch(1)
        h.post {
            release()
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
    }

    /** [stop], and the thread ends too: the compositor cannot be used again. */
    fun close() {
        stop()
        thread.quitSafely()
    }

    private val draw = Runnable { drawFrame(force = false) }

    private fun drawFrame(force: Boolean) {
        if (!running) return
        var fresh = false
        var mainFresh = false
        try {
            EGL14.eglMakeCurrent(display, home(), home(), context)
            for ((i, input) in inputs.withIndex()) {
                if (!input.pending) continue
                input.pending = false
                val t = input.texture ?: continue
                t.updateTexImage()
                t.getTransformMatrix(input.matrix)
                input.stamp = t.timestamp
                input.frames++
                fresh = true
                if (i == 0) mainFresh = true
            }
            if (!fresh && !force) return
            if (screen == EGL14.EGL_NO_SURFACE && !takeScreen()) {
                // Not shown yet, but an encoder that is attached still gets its frames.
                if (encoder != EGL14.EGL_NO_SURFACE && mainFresh) feedEncoder()
                return
            }
            // Nothing is shown before both pictures are there: half a view would flash up otherwise.
            if (inputs[0].frames == 0L || (!single && inputs[1].frames == 0L)) {
                photoWanted?.let { cb ->
                    photoWanted = null
                    cb(null)
                }
                return
            }
            render(cw, ch, IDENTITY)
            EGL14.eglSwapBuffers(display, screen)
            drawn++
            // The encoder gets one frame for every frame of the first camera: an even rhythm.
            if (encoder != EGL14.EGL_NO_SURFACE && mainFresh) feedEncoder()
            photoWanted?.let { cb ->
                photoWanted = null
                cb(runCatching { readBack() }.onFailure { FLog.w(TAG, "Photo could not be read back", it) }.getOrNull())
            }
            onFrames?.invoke(inputs[0].frames, inputs[1].frames)
        } catch (t: Throwable) {
            FLog.w(TAG, "Frame not drawn", t)
        }
    }

    private fun home() = if (screen != EGL14.EGL_NO_SURFACE) screen else idle

    private fun feedEncoder() {
        EGL14.eglMakeCurrent(display, encoder, encoder, context)
        render(encW, encH, if (!encTurned) IDENTITY else if (single && mirrorEncoder) QUARTER_LEFT_MIRRORED else QUARTER_LEFT)
        // The clock the sound runs on, not the sensor's own, which may count the time asleep as well.
        EGLExt.eglPresentationTimeANDROID(display, encoder, System.nanoTime())
        EGL14.eglSwapBuffers(display, encoder)
        EGL14.eglMakeCurrent(display, home(), home(), context)
    }

    /**
     * One picture alone: the screen is taken once nothing else draws to it. The session before may still be
     * streaming there when this one's first frames come, so it is tried again with the frames that follow.
     */
    private fun takeScreen(): Boolean {
        val want = screenWanted ?: return false
        if (screenTries > 240) return false
        screenTries++
        val s = EGL14.eglCreateWindowSurface(display, config, want, intArrayOf(EGL14.EGL_NONE), 0)
        if (s == EGL14.EGL_NO_SURFACE) {
            val err = EGL14.eglGetError()
            if (screenTries == 1 || screenTries == 240) FLog.d(TAG, "The viewfinder is not free for drawing yet (EGL error $err, try $screenTries)")
            return false
        }
        screen = s
        EGL14.eglMakeCurrent(display, screen, screen, context)
        FLog.i(TAG, "Drawing to the viewfinder from frame ${inputs[0].frames} on (try $screenTries)")
        return true
    }

    /** The whole canvas into the current target of [vw] x [vh]. */
    private fun render(vw: Int, vh: Int, mvp: FloatArray) {
        GLES20.glViewport(0, 0, vw, vh)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        if (single) {
            val v = viewOf?.invoke()
            if (v != null && v.size >= 5) {
                GLES20.glUniform3f(uView, v[0], v[1], 1f / v[2].coerceAtLeast(0.01f))
                GLES20.glUniform2f(uShift, v[3] - 0.5f, 0.5f - v[4])
            }
            place(inputs[0], 0f, 0f, cw.toFloat(), ch.toFloat(), 0f)
            GLES20.glUniform3f(uView, 1f, 0f, 1f)
            GLES20.glUniform2f(uShift, 0f, 0f)
            return
        }
        val main = if (swapped) inputs[1] else inputs[0]
        val small = if (swapped) inputs[0] else inputs[1]
        if (layout == SPLIT) {
            place(main, 0f, 0f, cw.toFloat(), ch / 2f, 0f)
            place(small, 0f, ch / 2f, cw.toFloat(), ch / 2f, 0f)
        } else {
            place(main, 0f, 0f, cw.toFloat(), ch.toFloat(), 0f)
            val iw = cw * 0.32f
            val ih = iw * small.h / small.w
            val m = cw * 0.04f
            val x = if (corner == 0 || corner == 3) m else cw - m - iw
            val y = if (corner == 0 || corner == 1) m else ch - m - ih
            place(small, x, y, iw, ih, iw * 0.09f)
        }
    }

    /** One picture into the rectangle [x], [y], [w], [h] of the canvas (y runs down), cut to fill it. */
    private fun place(input: Input, x: Float, y: Float, w: Float, h: Float, radius: Float) {
        val l = 2f * x / cw - 1f
        val r = 2f * (x + w) / cw - 1f
        val t = 1f - 2f * y / ch
        val b = 1f - 2f * (y + h) / ch
        quad.clear()
        quad.put(floatArrayOf(l, t, 0f, 0f, r, t, 1f, 0f, l, b, 0f, 1f, r, b, 1f, 1f))
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(aLocal, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aLocal)
        // The part of the picture that is seen, so that it fills the place without being squeezed.
        val s = maxOf(w / input.w, h / input.h)
        GLES20.glUniform2f(uCrop, w / (input.w * s), h / (input.h * s))
        GLES20.glUniform2f(uPic, input.w.toFloat(), input.h.toFloat())
        GLES20.glUniformMatrix4fv(uTex, 1, false, input.matrix, 0)
        GLES20.glUniform2f(uSize, w, h)
        GLES20.glUniform1f(uRadius, radius)
        GLES20.glUniform1f(uBorder, if (radius > 0f) maxOf(2f, cw / 360f) else 0f)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.texId)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** The canvas once more into a buffer of its own, read back as a bitmap. */
    private fun readBack(): Bitmap {
        val fbo = IntArray(1)
        val tex = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glGenTextures(1, tex, 0)
        try {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, cw, ch, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex[0], 0)
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) throw IllegalStateException("frame buffer not complete: $status")
            // Upside down on purpose: the rows are read from the bottom, a bitmap starts at the top.
            render(cw, ch, UPSIDE_DOWN)
            val buf = ByteBuffer.allocateDirect(cw * ch * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, cw, ch, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            buf.rewind()
            val bmp = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buf)
            return bmp
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, fbo, 0)
            GLES20.glDeleteTextures(1, tex, 0)
        }
    }

    private fun initEgl(screenSurface: Surface?) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("no EGL display")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw IllegalStateException("EGL does not start: error ${EGL14.eglGetError()}")
        val base = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1,
        )
        // Without a screen to begin with, a small buffer of its own has to do for the context to rest on.
        val attribs = if (screenSurface == null) base + intArrayOf(EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE) else base + intArrayOf(EGL14.EGL_NONE)
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) || n[0] < 1) throw IllegalStateException("no EGL configuration for recording")
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) throw IllegalStateException("no GL context: EGL error ${EGL14.eglGetError()}")
        if (screenSurface == null) {
            idle = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
            if (idle == EGL14.EGL_NO_SURFACE) throw IllegalStateException("no buffer to start drawing on: EGL error ${EGL14.eglGetError()}")
            if (!EGL14.eglMakeCurrent(display, idle, idle, context)) throw IllegalStateException("GL context not usable: EGL error ${EGL14.eglGetError()}")
            return
        }
        screen = EGL14.eglCreateWindowSurface(display, config, screenSurface, intArrayOf(EGL14.EGL_NONE), 0)
        if (screen == EGL14.EGL_NO_SURFACE) throw IllegalStateException("the viewfinder is not free for drawing: EGL error ${EGL14.eglGetError()}")
        if (!EGL14.eglMakeCurrent(display, screen, screen, context)) throw IllegalStateException("GL context not usable: EGL error ${EGL14.eglGetError()}")
    }

    private fun initProgram() {
        fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException("shader: " + GLES20.glGetShaderInfoLog(s))
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, VERTEX))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("program: " + GLES20.glGetProgramInfoLog(p))
        program = p
        aPos = GLES20.glGetAttribLocation(p, "aPos")
        aLocal = GLES20.glGetAttribLocation(p, "aLocal")
        uMvp = GLES20.glGetUniformLocation(p, "uMvp")
        uTex = GLES20.glGetUniformLocation(p, "uTex")
        uCrop = GLES20.glGetUniformLocation(p, "uCrop")
        uSize = GLES20.glGetUniformLocation(p, "uSize")
        uRadius = GLES20.glGetUniformLocation(p, "uRadius")
        uBorder = GLES20.glGetUniformLocation(p, "uBorder")
        uView = GLES20.glGetUniformLocation(p, "uView")
        uShift = GLES20.glGetUniformLocation(p, "uShift")
        uPic = GLES20.glGetUniformLocation(p, "uPic")
        GLES20.glUseProgram(p)
        GLES20.glUniform3f(uView, 1f, 0f, 1f)
        GLES20.glUniform2f(uShift, 0f, 0f)
        GLES20.glUniform2f(uPic, 1f, 1f)
    }

    private fun release() {
        releaseGl()
        for (input in inputs) {
            runCatching { input.surface?.release() }
            runCatching { input.texture?.release() }
            input.surface = null
            input.texture = null
            input.texId = 0
            input.pending = false
        }
        single = false
    }

    private fun releaseGl() {
        running = false
        photoWanted?.let { cb ->
            photoWanted = null
            cb(null)
        }
        h.removeCallbacks(draw)
        if (display != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                if (context != EGL14.EGL_NO_CONTEXT && home() != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(display, home(), home(), context)
                    if (program != 0) GLES20.glDeleteProgram(program)
                    GLES20.glDeleteTextures(2, intArrayOf(inputs[0].texId, inputs[1].texId), 0)
                }
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (encoder != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoder)
                if (screen != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, screen)
                if (idle != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, idle)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(display)
            }.onFailure { FLog.w(TAG, "GL not released cleanly", it) }
        }
        program = 0
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        screen = EGL14.EGL_NO_SURFACE
        idle = EGL14.EGL_NO_SURFACE
        screenWanted = null
        encoder = EGL14.EGL_NO_SURFACE
        config = null
    }

    companion object {
        private const val TAG = "gl"
        const val PIP = 0
        const val SPLIT = 1
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        // Column-major 4x4 matrices on the finished positions (-1..1).
        private val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        /** Top goes to the left: (x, y) -> (-y, x). */
        private val QUARTER_LEFT = floatArrayOf(0f, 1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        /** The same after left and right have changed places: (x, y) -> (-y, -x). */
        private val QUARTER_LEFT_MIRRORED = floatArrayOf(0f, -1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        private val UPSIDE_DOWN = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        private const val VERTEX = """
            attribute vec2 aPos;
            attribute vec2 aLocal;
            uniform mat4 uMvp;
            uniform mat4 uTex;
            uniform vec2 uCrop;
            uniform vec3 uView;
            uniform vec2 uShift;
            uniform vec2 uPic;
            varying vec2 vUv;
            varying vec2 vLocal;
            void main() {
                gl_Position = uMvp * vec4(aPos, 0.0, 1.0);
                vec2 uv = vec2(aLocal.x, 1.0 - aLocal.y);
                // In the picture's own pixels, so that a turn keeps shapes; then turned, brought closer and moved.
                vec2 q = (uv - 0.5) * uCrop * uPic;
                q = vec2(uView.x * q.x - uView.y * q.y, uView.y * q.x + uView.x * q.y) * uView.z;
                uv = q / uPic + 0.5 + uShift;
                vUv = (uTex * vec4(uv, 0.0, 1.0)).xy;
                vLocal = aLocal - 0.5;
            }
        """

        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTex;
            uniform vec2 uSize;
            uniform float uRadius;
            uniform float uBorder;
            varying vec2 vUv;
            varying vec2 vLocal;
            void main() {
                vec4 c = texture2D(sTex, vUv);
                if (uRadius > 0.0) {
                    vec2 d = abs(vLocal * uSize) - (uSize * 0.5 - uRadius);
                    float dist = length(max(d, 0.0)) + min(max(d.x, d.y), 0.0) - uRadius;
                    if (dist > 0.0) discard;
                    if (dist > -uBorder) c = vec4(1.0, 1.0, 1.0, 1.0);
                }
                gl_FragColor = c;
            }
        """
    }
}
