package red.elevated.ossfocus.camera

import kotlin.math.pow

/**
 * The record button the way Instagram's works: a tap starts a recording and the next tap ends it; held down, it
 * films for as long as it is held. So that nothing of the moment is lost to the press, the recording begins when
 * the button goes down (where the mode can begin at once), and what the press was is decided when it comes up.
 *
 * Rules without a clock or a camera: the controller says what is true and does what comes back.
 */
class RecordButton {
    enum class Do { NOTHING, START, STOP, KEEP }

    private var tried = false
    private var started = false
    private var wasOn = false

    /** The button went down. [atOnce]: a recording can begin this instant in the mode that is on. */
    fun down(recording: Boolean, atOnce: Boolean): Do {
        wasOn = recording
        tried = !recording && atOnce
        started = false
        return if (tried) Do.START else Do.NOTHING
    }

    /** After a START from [down]: whether the recording really began. */
    fun began(ok: Boolean) {
        started = ok && tried
    }

    /** The button came up. [held]: it was down for longer than a tap. */
    fun up(recording: Boolean, held: Boolean): Do {
        val t = tried
        val s = started
        val w = wasOn
        tried = false
        started = false
        wasOn = false
        return when {
            // Nothing runs. Where the press could not start anything at once it starts on letting go, as record
            // buttons always did; a press that tried and failed, or one whose recording has ended meanwhile, does nothing.
            !recording -> if (t || w) Do.NOTHING else Do.START
            // A tap that began it: it stays on until the next one.
            s && !held -> Do.KEEP
            // Held, or a press on a recording that was running: letting go ends it.
            else -> Do.STOP
        }
    }

    companion object {
        /** A recording ends no sooner than this after it began: a file of a few frames often cannot be closed at all. */
        const val MIN_CLIP_MS = 600L

        /** How long a recording that has run for [ran] ms still has to run before it may end. */
        fun wait(ran: Long): Long = (MIN_CLIP_MS - ran).coerceIn(0L, MIN_CLIP_MS)

        /**
         * Zoom by sliding the finger off the held button. [up]: how far it has gone towards the picture from where
         * the hold began (negative: away from it), [dead]: the way that changes nothing, [octave]: the way that
         * doubles the zoom. Away from the picture there is little room, so half the way does the same there.
         */
        fun slideZoom(start: Float, up: Float, dead: Float, octave: Float, min: Float, max: Float): Float {
            val steps = when {
                up > dead -> (up - dead) / octave
                up < -dead -> (up + dead) / (octave / 2f)
                else -> 0f
            }
            return (start * 2f.pow(steps)).coerceIn(min, maxOf(min, max))
        }
    }
}
