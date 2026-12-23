package red.elevated.ossfocus.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import red.elevated.ossfocus.log.FLog
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Which way the phone is turned, at any moment of the last two seconds.
 *
 * Read from the rotation sensor that leaves the compass out (the gyroscope and the accelerometer alone): it does
 * not jump near metal, and a panorama only needs the turn since it began. Samples are kept with their own time
 * stamps, so a camera frame can ask for the moment it was exposed instead of the moment it arrived.
 */
internal class Motion(ctx: Context) : SensorEventListener {
    private val manager = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: manager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    /** Without a gyroscope the rotation sensor is made up from the compass, far too rough to place frames with. */
    val available: Boolean = sensor != null && manager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null

    val name: String get() = sensor?.name ?: "none"

    private val track = Track()
    private var thread: HandlerThread? = null
    private var users = 0

    /** Sensor time stamps are on the clock that counts through sleep, by the rules; this is what they are off by when a phone breaks them. */
    @Volatile private var clockOff = 0L
    private var offSeen = 0
    private var offLeast = Long.MAX_VALUE

    @Synchronized
    fun start() {
        val s = sensor ?: return
        if (users++ > 0) return
        track.clear()
        offSeen = 0
        offLeast = Long.MAX_VALUE
        clockOff = 0
        val t = HandlerThread("motion").also { it.start() }
        thread = t
        // 200 readings a second: a frame's own moment then lies within a few milliseconds of two of them.
        val ok = manager?.registerListener(this, s, 5000, Handler(t.looper)) == true
        FLog.i(TAG, "Rotation sensor '${s.name}' ${if (ok) "started" else "could not be started"}")
    }

    @Synchronized
    fun stop() {
        if (users == 0 || --users > 0) return
        manager?.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        if (v.size < 3) return
        val w = if (v.size >= 4) v[3] else sqrt((1f - v[0] * v[0] - v[1] * v[1] - v[2] * v[2]).coerceAtLeast(0f))
        // How late the reading arrives says which clock it is stamped with: a few milliseconds on the right one.
        if (offSeen < 200) {
            offSeen++
            offLeast = minOf(offLeast, SystemClock.elapsedRealtimeNanos() - e.timestamp)
            if (offSeen == 50 || offSeen == 200) {
                val off = if (offLeast in -5_000_000L..80_000_000L) 0L else offLeast
                if (off != clockOff) FLog.w(TAG, "Rotation sensor's clock is ${off / 1_000_000} ms off the system's, allowed for")
                clockOff = off
            }
        }
        track.add(e.timestamp + clockOff, v[0], v[1], v[2], w)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** Phone to world at [timeNs] on the clock that counts through sleep, or null before the first reading. */
    fun at(timeNs: Long): FloatArray? = track.at(timeNs)

    /** How fast the phone is turning, degrees a second, over the last 150 ms. */
    fun speed(): Float = track.speed()

    /** The time of the newest reading. */
    val newest: Long get() = track.newest

    /**
     * The readings themselves: a ring of the last [SIZE]. Apart from the sensor's thread, the camera's image thread
     * reads it, so everything is under one lock; it is held for a few arithmetic operations only.
     */
    class Track {
        private val times = LongArray(SIZE)
        private val quats = FloatArray(SIZE * 4)
        private var next = 0
        private var count = 0

        @Synchronized
        fun clear() {
            next = 0
            count = 0
        }

        @Synchronized
        fun add(timeNs: Long, x: Float, y: Float, z: Float, w: Float) {
            // A reading out of order would break the search below; sensors do not send them, a clock change might.
            if (count > 0 && timeNs <= times[(next + SIZE - 1) % SIZE]) return
            times[next] = timeNs
            val o = next * 4
            quats[o] = x
            quats[o + 1] = y
            quats[o + 2] = z
            quats[o + 3] = w
            next = (next + 1) % SIZE
            if (count < SIZE) count++
        }

        val newest: Long @Synchronized get() = if (count == 0) 0 else times[(next + SIZE - 1) % SIZE]

        private fun index(i: Int) = (next - count + i + 2 * SIZE) % SIZE

        /** The reading at [timeNs], between the two around it; the first or the last one outside what is kept. */
        @Synchronized
        fun quaternion(timeNs: Long): FloatArray? {
            if (count == 0) return null
            var lo = 0
            var hi = count - 1
            if (timeNs <= times[index(lo)]) return floatArrayOf(quats[index(lo) * 4], quats[index(lo) * 4 + 1], quats[index(lo) * 4 + 2], quats[index(lo) * 4 + 3])
            if (timeNs >= times[index(hi)]) return floatArrayOf(quats[index(hi) * 4], quats[index(hi) * 4 + 1], quats[index(hi) * 4 + 2], quats[index(hi) * 4 + 3])
            while (hi - lo > 1) {
                val mid = (lo + hi) / 2
                if (times[index(mid)] <= timeNs) lo = mid else hi = mid
            }
            val a = index(lo) * 4
            val b = index(hi) * 4
            val t = (timeNs - times[index(lo)]).toFloat() / (times[index(hi)] - times[index(lo)]).toFloat()
            // The same turn has two quaternions, one the negative of the other: take the near one.
            val sign = if (quats[a] * quats[b] + quats[a + 1] * quats[b + 1] + quats[a + 2] * quats[b + 2] + quats[a + 3] * quats[b + 3] < 0) -1f else 1f
            val q = FloatArray(4) { quats[a + it] * (1 - t) + sign * quats[b + it] * t }
            val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
            if (n < 1e-6f) return null
            for (i in 0..3) q[i] /= n
            return q
        }

        fun at(timeNs: Long): FloatArray? = quaternion(timeNs)?.let { PanoMath.fromQuaternion(it[0], it[1], it[2], it[3]) }

        /**
         * Degrees a second over the last 150 ms kept. From the turn between the two readings itself (its vector
         * part), not from how far their product is from 1: at the float precision of a sensor reading that
         * distance cannot tell a phone at rest from one turning at 3 degrees a second.
         */
        @Synchronized
        fun speed(): Float {
            if (count < 2) return 0f
            val last = index(count - 1)
            var first = last
            for (i in count - 2 downTo 0) {
                first = index(i)
                if (times[last] - times[first] >= 150_000_000L) break
            }
            val dt = (times[last] - times[first]) / 1e9f
            if (dt <= 0f) return 0f
            val a = first * 4
            val b = last * 4
            val ax = quats[a]
            val ay = quats[a + 1]
            val az = quats[a + 2]
            val aw = quats[a + 3]
            val bx = quats[b]
            val by = quats[b + 1]
            val bz = quats[b + 2]
            val bw = quats[b + 3]
            // conj(a) * b
            val w = aw * bw + ax * bx + ay * by + az * bz
            val x = aw * bx - bw * ax - (ay * bz - az * by)
            val y = aw * by - bw * ay - (az * bx - ax * bz)
            val z = aw * bz - bw * az - (ax * by - ay * bx)
            val angle = 2 * kotlin.math.atan2(sqrt(x * x + y * y + z * z), abs(w))
            return angle / PanoMath.DEG / dt
        }

        companion object {
            const val SIZE = 512
        }
    }

    companion object {
        private const val TAG = "motion"
    }
}
