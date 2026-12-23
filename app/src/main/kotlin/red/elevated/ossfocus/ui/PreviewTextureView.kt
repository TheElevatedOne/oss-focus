package red.elevated.ossfocus.ui

import android.content.Context
import android.view.TextureView
import red.elevated.ossfocus.camera.CameraController

/**
 * TextureView sets its buffer size to the view size on every layout, which would make the camera stream to
 * a size it does not support (stretched, soft viewfinder; rejected high-speed and extension sessions).
 * This one puts the camera's size back right away.
 */
class PreviewTextureView(ctx: Context, private val cam: CameraController) : TextureView(ctx) {
    private var look: FloatArray? = null
    private var lut: red.elevated.ossfocus.media.ViewLut? = null
    private var lutMatrix: FloatArray? = null

    /** A colour matrix drawn over the live picture (the chosen look), or null for the plain picture. */
    fun setLook(m: FloatArray?) {
        val old = look
        if (m === old || (m != null && old != null && m.contentEquals(old))) return
        look = m
        paint()
    }

    /**
     * A viewing table for the live picture only. Android 13 and later draw the table itself; before that the
     * colour matrix nearest to it stands in.
     */
    fun setViewLut(l: red.elevated.ossfocus.media.ViewLut?) {
        if (l === lut) return
        lut = l
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            setRenderEffect(l?.let { runCatching { LutEffect.of(it) }.getOrNull() })
        } else {
            lutMatrix = l?.matrix()
            paint()
        }
    }

    private fun paint() {
        val m = look ?: lutMatrix
        // TextureView honours the colour filter of its layer paint; it has to be a new Paint to be noticed.
        setLayerPaint(if (m == null) null else android.graphics.Paint().apply { colorFilter = android.graphics.ColorMatrixColorFilter(m) })
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        synchronized(cam.bufferLock) {
            super.onSizeChanged(w, h, oldw, oldh)
            val want = cam.bufferSize ?: return
            surfaceTexture?.setDefaultBufferSize(want.width, want.height)
        }
    }
}

/** The drawing of a [red.elevated.ossfocus.media.ViewLut] over a view, by the system's own shader language. */
@androidx.annotation.RequiresApi(33)
private object LutEffect {
    private const val SRC = """
        uniform shader content;
        uniform shader lut;
        uniform float n;
        half4 main(float2 xy) {
            half4 c = content.eval(xy);
            float3 p = clamp(float3(c.rgb), 0.0, 1.0) * (n - 1.0);
            float b0 = floor(p.b);
            float b1 = min(b0 + 1.0, n - 1.0);
            half3 lo = lut.eval(float2(b0 * n + p.r + 0.5, p.g + 0.5)).rgb;
            half3 hi = lut.eval(float2(b1 * n + p.r + 0.5, p.g + 0.5)).rgb;
            return half4(mix(lo, hi, half(p.b - b0)), c.a);
        }
    """

    fun of(l: red.elevated.ossfocus.media.ViewLut): android.graphics.RenderEffect {
        val shader = android.graphics.RuntimeShader(SRC)
        val table = android.graphics.BitmapShader(l.bitmap(), android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
        table.filterMode = android.graphics.BitmapShader.FILTER_MODE_LINEAR
        shader.setInputShader("lut", table)
        shader.setFloatUniform("n", l.n.toFloat())
        return android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content")
    }
}
