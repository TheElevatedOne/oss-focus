package red.elevated.ossfocus.camera

import org.junit.Assert.assertEquals
import org.junit.Test
import red.elevated.ossfocus.camera.RecordButton.Do

class RecordButtonTest {
    @Test
    fun aTapStartsAtThePressAndStaysOn() {
        val b = RecordButton()
        assertEquals(Do.START, b.down(recording = false, atOnce = true))
        b.began(true)
        assertEquals(Do.KEEP, b.up(recording = true, held = false))
        // The next tap ends it, and it does so on letting go, not on the press.
        assertEquals(Do.NOTHING, b.down(recording = true, atOnce = true))
        assertEquals(Do.STOP, b.up(recording = true, held = false))
    }

    @Test
    fun heldItFilmsUntilItIsLetGo() {
        val b = RecordButton()
        assertEquals(Do.START, b.down(recording = false, atOnce = true))
        b.began(true)
        assertEquals(Do.STOP, b.up(recording = true, held = true))
        // And again straight away: every press stands for itself.
        assertEquals(Do.START, b.down(recording = false, atOnce = true))
        b.began(true)
        assertEquals(Do.STOP, b.up(recording = true, held = true))
    }

    @Test
    fun aLongPressOnARunningRecordingEndsItToo() {
        val b = RecordButton()
        assertEquals(Do.NOTHING, b.down(recording = true, atOnce = true))
        assertEquals(Do.STOP, b.up(recording = true, held = true))
    }

    @Test
    fun whereNothingCanStartAtOnceItStartsOnLettingGo() {
        // Slow motion, time-lapse, or holding switched off.
        val b = RecordButton()
        assertEquals(Do.NOTHING, b.down(recording = false, atOnce = false))
        assertEquals(Do.START, b.up(recording = false, held = false))
        assertEquals(Do.NOTHING, b.down(recording = false, atOnce = false))
        assertEquals(Do.START, b.up(recording = false, held = true))
        // Running, it ends on letting go there as well.
        assertEquals(Do.NOTHING, b.down(recording = true, atOnce = false))
        assertEquals(Do.STOP, b.up(recording = true, held = false))
    }

    @Test
    fun aPressThatCouldNotStartDoesNotStartOnLettingGo() {
        // The viewfinder was not ready: whoever held the button and let go wants nothing recorded after that.
        val b = RecordButton()
        assertEquals(Do.START, b.down(recording = false, atOnce = true))
        b.began(false)
        assertEquals(Do.NOTHING, b.up(recording = false, held = true))
        // A recording that began at the press and ended by itself (card full) is not begun again either.
        assertEquals(Do.START, b.down(recording = false, atOnce = true))
        b.began(true)
        assertEquals(Do.NOTHING, b.up(recording = false, held = true))
    }

    @Test
    fun aPressOnARecordingThatEndedMeanwhileStartsNoNewOne() {
        // Let go too early, the clip ends a moment later by itself; a second press in that moment was meant to end it.
        val b = RecordButton()
        assertEquals(Do.NOTHING, b.down(recording = true, atOnce = true))
        assertEquals(Do.NOTHING, b.up(recording = false, held = false))
        // The press after that is an ordinary one again.
        assertEquals(Do.START, b.down(recording = false, atOnce = true))
    }

    @Test
    fun aClipIsNeverShorterThanAFileNeeds() {
        assertEquals(RecordButton.MIN_CLIP_MS, RecordButton.wait(0))
        assertEquals(RecordButton.MIN_CLIP_MS - 150, RecordButton.wait(150))
        assertEquals(0L, RecordButton.wait(RecordButton.MIN_CLIP_MS))
        assertEquals(0L, RecordButton.wait(60_000))
        // A clock that jumped must not hold a recording open for longer than that.
        assertEquals(RecordButton.MIN_CLIP_MS, RecordButton.wait(-5_000))
    }

    @Test
    fun slidingOffTheButtonZooms() {
        val dead = 30f
        val octave = 100f
        fun z(up: Float, start: Float = 1f) = RecordButton.slideZoom(start, up, dead, octave, 0.6f, 10f)
        // On the button and a little around it nothing changes.
        assertEquals(1f, z(0f), 1e-6f)
        assertEquals(1f, z(30f), 1e-6f)
        assertEquals(1f, z(-30f), 1e-6f)
        // Past that the zoom doubles with every "octave" of the way, without a jump at the edge.
        assertEquals(1f, z(30.01f), 1e-3f)
        assertEquals(2f, z(130f), 1e-4f)
        assertEquals(4f, z(230f), 1e-4f)
        assertEquals(10f, z(2000f), 1e-6f)
        // Away from the picture half the way does the same, down to the widest lens.
        assertEquals(0.707f, z(-55f), 2e-3f)
        assertEquals(0.6f, z(-500f), 1e-6f)
        // It goes from the zoom the hold began with.
        assertEquals(6f, z(130f, start = 3f), 1e-4f)
    }
}
