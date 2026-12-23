package red.elevated.ossfocus.proc

import java.nio.ByteBuffer

/** JNI bridge to libfocusproc (src/main/cpp). All buffers must be direct. */
object NativeProc {
    val available: Boolean = try {
        System.loadLibrary("focusproc")
        true
    } catch (_: Throwable) {
        false
    }

    @JvmStatic
    external fun packNv21(
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer, w: Int, h: Int, yStride: Int, uvStride: Int, uvPixel: Int, out: ByteBuffer,
    ): Int

    /** Same-exposure stack. [sigma] is the expected noise in 8 bit units, [tone] 0..1 the shadow lift. */
    @JvmStatic
    external fun mergeNv21(frames: Array<ByteBuffer>, w: Int, h: Int, ref: Int, sigma: Float, tone: Float, out: ByteBuffer): Int

    /**
     * Super resolution: hand-held [frames] of [w] x [h] placed on a grid of twice the size. [out] takes the
     * NV21 picture of 2w x 2h. Frames on the same grid (a tripod) only clean the picture.
     * Returns the frames used (low byte) and the places between the pixels they filled (1..4, next byte),
     * or a negative error.
     */
    @JvmStatic
    external fun superNv21(frames: Array<ByteBuffer>, w: Int, h: Int, ref: Int, sigma: Float, out: ByteArray): Int

    /** Exposure fusion. [relExposure] is each frame's exposure relative to the reference frame (0.25, 1, 4 ...). */
    @JvmStatic
    external fun fuseNv21(frames: Array<ByteBuffer>, w: Int, h: Int, ref: Int, relExposure: FloatArray, out: ByteBuffer): Int

    /** Bayer stack of 16 bit little endian frames. Output values are multiplied by [outScale]. */
    @JvmStatic
    external fun mergeRaw16(
        frames: Array<ByteBuffer>, w: Int, h: Int, stride: Int, ref: Int, black: Int, white: Int,
        noiseS: Float, noiseO: Float, outScale: Int, out: ByteBuffer, outStride: Int,
    ): Int

    /**
     * Long exposure: folds an NV21 [frame] into [acc]; [n] frames are already in it. Mode 0 keeps the brightest
     * pixel ([acc] is NV21), mode 1 keeps a running mean ([acc] is twice the size, 16 bit samples).
     */
    /**
     * A stack that grows frame by frame (the same merge as [mergeNv21], but only sums are kept): begun with its
     * first NV21 frame, on which all later ones are laid. [sigma]: the noise of one frame. Returns 0 on failure.
     */
    @JvmStatic
    external fun stackBegin(frame: ByteBuffer, w: Int, h: Int, sigma: Float): Long

    /** One more frame; returns how many the stack holds now, negative on failure. */
    @JvmStatic
    external fun stackAdd(handle: Long, frame: ByteBuffer): Int

    /** The stack as it stands, as one NV21 frame; [tone] as for [mergeNv21]. May be asked for more than once. */
    @JvmStatic
    external fun stackFinish(handle: Long, out: ByteBuffer, tone: Float): Int

    @JvmStatic
    external fun stackFree(handle: Long)

    /**
     * A photo's NV21 pixels into [bitmap] (ARGB_8888, of the upright size): turned [rotation] degrees clockwise,
     * then mirrored. The colours a JPEG of the same samples would show, nothing compressed away. 0 when done.
     */
    @JvmStatic
    external fun nv21ToBitmap(nv21: ByteBuffer, w: Int, h: Int, bitmap: android.graphics.Bitmap, rotation: Int, mirror: Boolean): Int

    /** The same from pixels in an array. */
    @JvmStatic
    external fun nv21ArrayToBitmap(nv21: ByteArray, w: Int, h: Int, bitmap: android.graphics.Bitmap, rotation: Int, mirror: Boolean): Int

    /**
     * Copies one plane of [w] x [h] samples between two direct buffers, each with its own row and sample step.
     * 0 when done, negative when a buffer is too small for it.
     */
    @JvmStatic
    external fun copyPlane(src: ByteBuffer, srcRow: Int, srcPix: Int, dst: ByteBuffer, dstRow: Int, dstPix: Int, w: Int, h: Int): Int

    @JvmStatic
    external fun longAdd(acc: ByteBuffer, frame: ByteBuffer, w: Int, h: Int, mode: Int, n: Int): Int

    /** The running mean of [longAdd] as NV21 bytes. */
    @JvmStatic
    external fun longMean(acc: ByteBuffer, out: ByteBuffer, size: Int): Int

    /**
     * Panoramas laid on a sphere (panosphere.cpp). A canvas of [w] x [h] in projection [proj] (0 even angles,
     * 1 flat, 2 fisheye) with [f] pixels per radian, the first frame's direction at ([cx], [cy]). [wrap]: the
     * canvas goes all the way round. [keep]: how many of the first frames may be laid again once they have told
     * the true focal length; [lens]: what the focal length is multiplied by from the start. [keepAll]: every frame
     * is held for [panoSettle]. Returns 0 on failure.
     */
    @JvmStatic
    external fun panoBegin(proj: Int, w: Int, h: Int, f: Float, cx: Float, cy: Float, wrap: Boolean, keep: Int, lens: Float, keepAll: Boolean): Long

    /**
     * Lays all frames once more with the one focal length they agree on (a canvas begun with keepAll). Returns that
     * focal length's factor, or a negative number when nothing was laid again.
     */
    @JvmStatic
    external fun panoSettle(handle: Long): Float

    /**
     * One frame onto the canvas. [q] (nine numbers, row by row) turns a direction of the frame's camera (x right,
     * y down, z out of the lens) into the canvas' own. [info] gets eight numbers: nudge x, y (frame pixels) and
     * turn (degrees), the share of the frame that was on the canvas already, how sure the comparison was, the
     * focal length's factor from now on, 1 when the canvas was laid again, the lens error this frame measured.
     * Returns the number of frames on the canvas, or a negative number.
     */
    @JvmStatic
    external fun panoAdd(
        handle: Long, y: ByteBuffer, yStride: Int, u: ByteBuffer, v: ByteBuffer, uvStride: Int, uvPixel: Int, w: Int, h: Int, q: FloatArray,
        fx: Float, fy: Float, cx: Float, cy: Float, refine: Boolean, info: FloatArray?,
    ): Int

    /** The part of the canvas with picture ([inner]: the largest rectangle that is picture all over): left, top, right, bottom. 1 = found. */
    @JvmStatic
    external fun panoBounds(handle: Long, inner: Boolean, box: IntArray): Int

    /** A small ARGB picture of a part of the canvas; 0 where there is none yet. */
    @JvmStatic
    external fun panoPreview(handle: Long, out: IntArray, ow: Int, oh: Int, x0: Int, y0: Int, x1: Int, y1: Int): Int

    /** Fills [bitmap] (ARGB_8888) with the canvas from ([x0], [y0]), turned clockwise by [turn] degrees. */
    @JvmStatic
    external fun panoFinish(handle: Long, bitmap: android.graphics.Bitmap, x0: Int, y0: Int, turn: Int): Int

    @JvmStatic
    external fun panoFree(handle: Long)

    /**
     * Puts all frames the canvas has kept together at once (panostitch.inc): points matched between every pair of
     * overlapping frames, all directions, the focal length and the lens' bend solved together, brightness evened
     * out, the joins put where frames differ least, mixed in five bands. On a canvas [scale] times the size.
     * 0 when done. [info] (16): frames, pairs matched, points, how far apart they looked before and after (frame
     * pixels), focal length as a share of what was told, the lens' bend, the canvas' width, height, scale and
     * middle (x, y), the brightness step between overlapping frames before and after.
     */
    external fun panoCompose(handle: Long, scale: Float, info: FloatArray): Int

    /** [panoBounds] for the composed picture. */
    external fun panoComposeBounds(handle: Long, inner: Boolean, box: IntArray): Int

    /** The composed picture from ([x0], [y0]) on into [bitmap]. */
    external fun panoComposeFinish(handle: Long, bitmap: android.graphics.Bitmap, x0: Int, y0: Int): Int

    /** The brightness plane of a frame at an eighth of its size into [out] ((w / 8) * (h / 8) bytes), for [panoShift]. */
    @JvmStatic
    external fun panoSmall(y: ByteBuffer, yStride: Int, w: Int, h: Int, out: ByteBuffer): Int

    /**
     * How far the picture [b] lies from the picture [a] (two results of [panoSmall]): [out] gets the shift in their
     * pixels (x, y) and how sure it is (below 1.3: nothing to go by).
     */
    @JvmStatic
    external fun panoShift(a: ByteBuffer, b: ByteBuffer, sw: Int, sh: Int, out: FloatArray): Int
}
