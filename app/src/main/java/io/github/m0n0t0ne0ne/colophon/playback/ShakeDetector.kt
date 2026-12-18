package io.github.m0n0t0ne0ne.colophon.playback

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/** How hard a jolt must be, in g (a phone at rest reads 1), before it counts as a shake. */
enum class ShakeStrength(val label: String, val g: Float) {
    VeryLight("Very light", 1.8f),
    Light("Light", 2.3f),
    Medium("Medium", 2.8f),
    Firm("Firm", 3.4f),
    Hard("Hard", 4.0f);

    companion object {
        fun from(name: String?): ShakeStrength = entries.firstOrNull { it.name == name } ?: Medium
    }
}

/** What the shake test is showing: the force on the meter, and whether the last movement counted. */
data class ShakeTest(val force: Float = 1f, val counted: Boolean? = null) {
    /** The next reading. The meter jumps up at once and falls back slowly, so a brief peak can be seen. */
    fun next(reading: Float, settling: Boolean): ShakeTest = ShakeTest(
        maxOf(reading, force - METER_FALL_G, 1f),
        // The tail of a shake that counted is not a new, weaker movement.
        if (reading > MOVEMENT_G && !settling) false else counted,
    )

    private companion object {
        const val METER_FALL_G = 0.15f
        const val MOVEMENT_G = 1.5f
    }
}

/**
 * Calls [onShake] when a jolt passes [strength], with a cooldown so one shake fires once.
 * [strength] is read on every reading, so a change applies to a timer that is already running.
 */
class ShakeDetector(
    private val strength: () -> ShakeStrength,
    private val onReading: (force: Float, settling: Boolean) -> Unit = { _, _ -> },
    private val onShake: () -> Unit,
) : SensorEventListener {
    private var lastShakeAt: Long? = null

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(event: SensorEvent) {
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        onForce(sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH, System.currentTimeMillis())
    }

    fun onForce(force: Float, now: Long) {
        val settling = lastShakeAt?.let { now - it <= COOLDOWN_MS } == true
        onReading(force, settling)
        if (force > strength().g && !settling) {
            lastShakeAt = now
            onShake()
        }
    }

    private companion object {
        const val COOLDOWN_MS = 1000L
    }
}
