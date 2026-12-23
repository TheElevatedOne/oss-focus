package red.elevated.ossfocus.camera

/**
 * The frame rate a session really delivers, from the sensor's own timestamps: the first frames are left out (a
 * session takes a few to settle), then the time [count] frames take is the answer. Half a second at 120 fps.
 */
class RateMeter(private val skip: Int = 10, private val count: Int = 40) {
    private var seen = 0
    private var first = 0L
    private var last = 0L

    /** Frames a second, 0 until it is known. */
    var fps = 0f
        private set

    val known: Boolean get() = fps > 0f

    fun reset() {
        seen = 0
        first = 0L
        last = 0L
        fps = 0f
    }

    /** A frame's sensor timestamp in ns. True the one time the rate becomes known. */
    fun frame(timestampNs: Long): Boolean {
        if (known || timestampNs <= last) return false
        last = timestampNs
        seen++
        if (seen <= skip) return false
        if (first == 0L) {
            first = timestampNs
            return false
        }
        if (seen - skip - 1 < count) return false
        fps = count * 1e9f / (timestampNs - first)
        return true
    }
}
