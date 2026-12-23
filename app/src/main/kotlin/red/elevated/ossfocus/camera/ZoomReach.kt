package red.elevated.ossfocus.camera

/**
 * How far the zoom goes, and by what means. Three stretches: what the camera zooms to itself; past that its longest
 * lens opened as a camera of its own (which has its own digital zoom on top of its glass); past that the app
 * enlarges the picture itself.
 */
object ZoomReach {
    /** The settings: the camera's own range, as far as the longest lens goes, or up to a fixed factor. */
    const val CAMERA = "camera"
    const val LENS = "lens"

    /** The app enlarges by this much at most: beyond it nothing is left to look at. */
    const val MAX_ENLARGE = 8f

    /**
     * The top of the zoom range. [cameraTop]: what the camera zooms to itself. [lensTop]: what its longest lens
     * reaches as a camera of its own, 0 without one. [photo]: a picture the app can enlarge afterwards (a video is not).
     */
    fun top(cameraTop: Float, lensTop: Float, setting: String, photo: Boolean): Float {
        if (setting == CAMERA) return cameraTop
        val lens = maxOf(cameraTop, lensTop)
        if (setting == LENS || !photo) return lens
        val want = setting.toFloatOrNull() ?: return lens
        return minOf(want, lens * MAX_ENLARGE).coerceAtLeast(cameraTop)
    }

    /**
     * Is the longest lens to be on as a camera of its own at this zoom? Past the camera's own range, and once on
     * it stays until the zoom is clearly back inside ([onFar]), so that it does not flap at the border.
     */
    fun far(zoom: Float, cameraTop: Float, lensTop: Float, onFar: Boolean): Boolean =
        lensTop > cameraTop * 1.01f && (zoom > cameraTop * 1.0005f || (onFar && zoom >= cameraTop * 0.8f))

    /** What the app itself enlarges by at [zoom] on a camera that reaches [deviceTop]. 1 inside its range. */
    fun enlarge(zoom: Float, deviceTop: Float): Float = if (deviceTop > 0f && zoom > deviceTop * 1.001f) zoom / deviceTop else 1f

    /** A point of the enlarged view (0..1) in the picture the camera delivers. */
    fun toPicture(v: Float, enlarge: Float): Float = if (enlarge == 1f || enlarge <= 0f) v else (0.5f + (v - 0.5f) / enlarge).coerceIn(0f, 1f)
}
