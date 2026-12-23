package red.elevated.ossfocus.camera

/**
 * Zoom requests to the camera, one at a time. A finger on the slider gives a new value many times a second; a
 * camera that is handed every one of them works them off in turn and is still zooming after the finger has let
 * go. Here the newest value waits until the request before it has shown its first frame (or [waitMs] have gone
 * by), and what came in between is never sent.
 */
class ZoomPump(private val waitMs: Long = 80L) {
    private var flying = false
    private var held = false
    private var sentAt = 0L

    /** The zoom changed. True: tell the camera now. False: a request is still on its way, the newest value waits. */
    fun changed(now: Long): Boolean {
        if (flying && now - sentAt < waitMs) {
            held = true
            return false
        }
        flying = true
        held = false
        sentAt = now
        return true
    }

    /** The first frame of the request sent last is there. True: what waited goes out now. */
    fun arrived(now: Long): Boolean {
        flying = false
        return next(now)
    }

    /** No frame has told in time (a camera that reports none, a burst of many requests). True: send what waits. */
    fun due(now: Long): Boolean {
        if (!held || now - sentAt < waitMs) return false
        flying = false
        return next(now)
    }

    /** How long until [due] is worth asking, in ms; -1 when nothing waits. */
    fun wait(now: Long): Long = if (held) (sentAt + waitMs - now).coerceAtLeast(0L) else -1L

    /** A new session: nothing is on its way any more. */
    fun reset() {
        flying = false
        held = false
    }

    private fun next(now: Long): Boolean {
        if (!held) return false
        held = false
        flying = true
        sentAt = now
        return true
    }
}
